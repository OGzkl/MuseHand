// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PilotPlan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class CommandDispatchSafetyTest {

    @Test
    fun commandGateCancelWakesNextWaiterAndCancellationNeverLeaksOccupied() = runTest {
        val gate = CommandGate()
        val first = gate.reserve(5_000L)
        val second = gate.reserve(5_000L)
        val third = gate.reserve(5_000L)

        assertTrue(gate.enter(first))
        assertTrue(gate.isOccupied)

        // Cancel second before it ever enters; third should wake as soon as first leaves.
        gate.cancel(second)
        val thirdJob = async { gate.enter(third) }
        gate.leave()
        assertTrue(thirdJob.await())
        assertTrue(gate.isOccupied)
        gate.leave()
        assertFalse(gate.isOccupied)

        // Entering with an already-cancelled coroutine throws CancellationException and does NOT occupy gate.
        val fourth = gate.reserve(5_000L)
        var cancelledCaught = false
        val job = launch {
            cancel()
            try {
                gate.enter(fourth)
            } catch (_: CancellationException) {
                cancelledCaught = true
            }
        }
        job.join()
        assertTrue(cancelledCaught)
        assertFalse(gate.isOccupied)
        assertEquals(0, gate.waiting)
    }

    @Test
    fun executionPermitChecksAllSafetyConditionsAndRunsIsolatedCleanup() {
        val base = PermitState(
            paused = false, touchEpoch = 5L, touchAtStart = 5L,
            steeringVersion = 2L, steeringAtStart = 2L,
            screenLocked = false, museConnected = true,
            generation = 1L, epoch = 1L, coroutineActive = true,
        )
        assertEquals(PermitVerdict.Allowed, ExecutionPermit.checkBeforeInput(base))
        assertEquals("owner_paused", (ExecutionPermit.checkBeforeInput(base.copy(paused = true)) as PermitVerdict.Denied).reason)
        val touchDenied = ExecutionPermit.checkBeforeInput(base.copy(touchEpoch = 6L)) as PermitVerdict.Denied
        assertEquals("owner_touch", touchDenied.reason)
        assertTrue(touchDenied.requiresHuman)
        assertEquals("screen_locked", (ExecutionPermit.checkBeforeInput(base.copy(screenLocked = true)) as PermitVerdict.Denied).reason)
        assertEquals("muse_disconnected", (ExecutionPermit.checkBeforeInput(base.copy(museConnected = false)) as PermitVerdict.Denied).reason)
        assertEquals("owner_steered", (ExecutionPermit.checkBeforeInput(base.copy(steeringVersion = 3L)) as PermitVerdict.Denied).reason)
        assertEquals("generation_changed", (ExecutionPermit.checkBeforeInput(base.copy(generation = 2L)) as PermitVerdict.Denied).reason)
        assertEquals("coroutine_cancelled", (ExecutionPermit.checkBeforeInput(base.copy(coroutineActive = false)) as PermitVerdict.Denied).reason)

        var gateLeft = false
        ExecutionPermit.runIsolatedCleanup(
            { error("light cleanup crashed") },
            { error("cache cleanup crashed") },
            { gateLeft = true },
        )
        assertTrue(gateLeft)
    }

    @Test
    fun dispatcherReleasesGateOnInitFailureScreenLockAndMuseGone() = runTest {
        val clock = FakeClock()
        val fake = FakePhone(clock)
        val gate = CommandGate()
        var failListenerOnce = true
        val flakyListener = object : CommandListener {
            override fun admit(command: String, target: Int): (CommandTrace.Entry?) -> Unit {
                if (failListenerOnce) {
                    failListenerOnce = false
                    throw IllegalStateException("listener boom")
                }
                return {}
            }
        }
        val dispatcher = PhoneDispatcher(fake, clock, gate = gate, listener = flakyListener)
        val thrown = runCatching { dispatcher.handle("phone.screen", JsonObject(emptyMap())) }.exceptionOrNull()
        assertNotNull(thrown)
        assertFalse(gate.isOccupied)
        assertEquals(0, gate.waiting)

        // Screen lock revokes permit immediately and blocks execution cleanly without leaking gate.
        dispatcher.onScreenLocked()
        val lockedRes = dispatcher.handle("phone.back", JsonObject(emptyMap()))
        assertEquals(JsonPrimitive(false), lockedRes["ok"])
        assertFalse(gate.isOccupied)
        dispatcher.onScreenUnlocked()

        // museGone cancels active execution and releases gate.
        val entered = CompletableDeferred<Unit>()
        val blocker = CompletableDeferred<Unit>()
        val blockingPhone = object : PhoneActions by fake {
            override suspend fun snapshot(): ScreenSnapshot {
                entered.complete(Unit)
                blocker.await()
                return fake.snapshot()
            }
        }
        val liveGate = CommandGate()
        val liveDisp = PhoneDispatcher(blockingPhone, clock, gate = liveGate)
        val runningJob = async { liveDisp.handle("phone.screen", JsonObject(emptyMap())) }
        entered.await()
        liveDisp.museGone()
        val cancelledRes = runningJob.await()
        assertEquals(JsonPrimitive(false), cancelledRes["ok"])
        assertFalse(liveGate.isOccupied)
    }

    @Test
    fun operationsCanonicalizesNestedJsonIsolatesAutoIdsAcrossConnectionsAndProtectsPendingEntries() {
        val stored = linkedMapOf<Pair<String, String>, HighRiskOpRecord>()
        val store = object : HighRiskOperationStore {
            override fun record(record: HighRiskOpRecord) { stored[record.scope to record.id] = record }
            override fun lookup(scope: String, id: String): HighRiskOpRecord? = stored[scope to id]
        }
        val ops = Operations(highRiskStore = store, nowMs = { 1_000L })

        // Nested JsonObject canonicalization: different key order -> identical digest -> replay ok!
        val p1 = buildJsonObject {
            put("operation_id", "op-nested")
            put("nested", buildJsonObject { put("b", 2); put("a", 1) })
        }
        val p2 = buildJsonObject {
            put("nested", buildJsonObject { put("a", 1); put("b", 2) })
            put("operation_id", "op-nested")
        }
        var rejected: JsonObject? = null
        val e1 = ops.begin("s1", "phone.tap", p1, IdSource.EXPLICIT, connectionGeneration = 1L, highRisk = true) { rejected = it }
        assertNotNull(e1)
        e1.attempted = true
        e1.finish(buildJsonObject { put("ok", true); put("payload", buildJsonObject { put("outcome", "verified") }) })
        assertNull(ops.begin("s1", "phone.tap", p2, IdSource.EXPLICIT, connectionGeneration = 2L) { rejected = it })
        assertEquals(JsonPrimitive(true), rejected!!["ok"])
        assertEquals(JsonPrimitive(true), rejected!!["payload"]!!.jsonObject["replayed"])

        // Explicit unknown operation across reconnect returns verify_only_do_not_resubmit.
        val unknownParams = buildJsonObject { put("operation_id", "op-unk") }
        val u = ops.begin("s1", "phone.tap", unknownParams, IdSource.EXPLICIT, connectionGeneration = 1L, highRisk = true) { rejected = it }
        assertNotNull(u)
        u.attempted = true
        ops.markReplyLost("s1", "op-unk")
        assertNull(ops.begin("s1", "phone.tap", unknownParams, IdSource.EXPLICIT, connectionGeneration = 2L) { rejected = it })
        assertEquals("verify_only_do_not_resubmit", rejected!!["payload"]!!.jsonObject["next"]?.jsonPrimitive?.content)

        // CONNECTION_SCOPED auto ID does NOT reuse across connection generations.
        val autoParams = buildJsonObject { put("operation_id", "link-auto-1") }
        val a1 = ops.begin("s1", "phone.tap", autoParams, IdSource.CONNECTION_SCOPED, connectionGeneration = 10L) { rejected = it }
        assertNotNull(a1)
        a1.finish(buildJsonObject { put("ok", true); put("payload", buildJsonObject { put("outcome", "verified") }) })
        val a2 = ops.begin("s1", "phone.tap", autoParams, IdSource.CONNECTION_SCOPED, connectionGeneration = 11L) { rejected = it }
        assertNotNull(a2)
        assertEquals(11L, a2.connectionGeneration)

        // Tiered eviction protects in_flight and unknown/replyLost entries at capacity 256.
        val opsCap = Operations(nowMs = { 2_000L })
        val protectedOp = opsCap.begin("s1", "phone.tap", buildJsonObject { put("operation_id", "op-prot") }, IdSource.EXPLICIT, 1L) {}!!
        protectedOp.attempted = true
        opsCap.markReplyLost("s1", "op-prot")
        for (i in 1..260) {
            val item = opsCap.begin("s1", "phone.tap", buildJsonObject { put("operation_id", "op-$i") }, IdSource.EXPLICIT, 1L) {}
            assertNotNull(item)
            item.finish(buildJsonObject { put("ok", true); put("payload", buildJsonObject { put("outcome", "verified") }) })
        }
        assertEquals(Operations.MAX_ENTRIES, opsCap.size())
        // Protected replyLost entry MUST still exist and be recognized as reply_lost!
        var checkRes: JsonObject? = null
        opsCap.begin("s1", "phone.operation", buildJsonObject { put("operation_id", "op-prot") }, IdSource.EXPLICIT, 1L) { checkRes = it }
        assertEquals(JsonPrimitive(true), checkRes!!["payload"]!!.jsonObject["reply_lost"])
    }

    @Test
    fun tailKeyAndPlanVerificationEnforceStrictReadOnlySeeTailAndResumeRules() {
        val ops = Operations()
        assertNull(ops.tailKey(emptyList()))
        assertNull(ops.tailKey(listOf(PilotPlan.Step.Wait(1.0))))
        assertNotNull(ops.tailKey(listOf(PilotPlan.Step.Wait(1.0), PilotPlan.Step.See(listOf("价格")))))

        val clock = FakeClock()
        val fake = FakePhone(clock).apply { pkg = "com.app.shop" }
        val entry = ops.begin("s", "phone.run", buildJsonObject { put("operation_id", "p1") }) {}!!
        entry.pkg = "com.app.shop"
        entry.window = fake.windowId()
        entry.checkpoint = Triple(1L, fake.touchEpoch(), 1_000L)

        val validPlan = PilotPlan(listOf(PilotPlan.Step.Open(listOf("Shop")), PilotPlan.Step.Wait(1.0), PilotPlan.Step.See(listOf("结果"))))
        assertTrue(PlanVerification.verifyResume(fake, entry, validPlan, offset = 1, generation = 1L, nowMs = 30_000L).allowed)
        assertFalse(PlanVerification.verifyResume(fake, entry, validPlan, offset = 1, generation = 2L, nowMs = 30_000L).allowed)
        assertFalse(PlanVerification.verifyResume(fake, entry, validPlan, offset = 1, generation = 1L, nowMs = 70_000L).allowed)

        val nonSeeTail = PilotPlan(listOf(PilotPlan.Step.Open(listOf("Shop")), PilotPlan.Step.Wait(1.0)))
        assertFalse(PlanVerification.verifyResume(fake, entry, nonSeeTail, offset = 1, generation = 1L, nowMs = 5_000L).allowed)
        assertFalse(PlanVerification.canResume(fake, entry, nonSeeTail, offset = 1))
    }
}
