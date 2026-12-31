// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

import gg.ogzkl.musehand.core.muse.MuseControlFraming
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class InvocationReceiptTest {

    @Test
    fun safetyHooksRunOnceEvenWhenAuditThrows() {
        var safetyCalls = 0
        var auditCalls = 0
        val ctx = InvocationContext(id = 7L, batch = 0L)
            .addSafetyHook { _, _, _ -> safetyCalls++ }
            .attachAudit { _, _, _ ->
                auditCalls++
                throw IllegalStateException("audit db full")
            }

        ctx.attempted = true
        ctx.finishOnce(LinkResult.error("cancelled"), sent = false, state = "attempted_unknown")
        ctx.finishOnce(LinkResult.ok(JsonObject(emptyMap())), sent = true, state = "completed_queued")

        assertEquals(1, safetyCalls)
        assertEquals(1, auditCalls)
        assertFalse(ctx.replyQueued)
        assertEquals("attempted_unknown", ctx.executionState)
        assertEquals("attempted_unknown", ctx.terminalState)
    }

    @Test
    fun runnerAlwaysBuildsContextSettlesLedgerForNullCommandGuideAndThrowingAudit() = runTest {
        val ledger = InvocationLedger()
        val tracker = InvocationTracker()
        val settled = mutableListOf<Triple<String, Boolean, String>>()

        // 1. command == null with audit == null
        InvocationRunner.launch(
            invokes = this, invocations = tracker, invokeId = "inv-null", command = null,
            params = JsonObject(emptyMap()), invocationScope = "sc", connectionGeneration = 5L,
            guide = "guide", audit = null, onInvoke = { _, _ -> LinkResult.ok(JsonObject(emptyMap())) },
            sendResult = { _, msg, r -> r?.invoke(msg, true) },
            ledger = ledger,
            onSettled = { ctx, _, sent -> settled += Triple(ctx.invokeId, sent, ctx.executionState) },
        )

        // 2. device.guide with throwing audit
        InvocationRunner.launch(
            invokes = this, invocations = tracker, invokeId = "inv-guide", command = "device.guide",
            params = JsonObject(emptyMap()), invocationScope = "sc", connectionGeneration = 5L,
            guide = "# Guide",
            audit = { _, _ -> throw RuntimeException("audit crashed") },
            onInvoke = { _, _ -> LinkResult.ok(JsonObject(emptyMap())) },
            sendResult = { _, msg, r -> r?.invoke(msg, true) },
            ledger = ledger,
            onSettled = { ctx, _, sent -> settled += Triple(ctx.invokeId, sent, ctx.executionState) },
        )

        // 3. Normal mutation marks idGenerated=true when operation_id omitted, false when explicit
        val generatedFlags = mutableMapOf<String, Boolean>()
        InvocationRunner.launch(
            invokes = this, invocations = tracker, invokeId = "inv-auto", command = "phone.tap",
            params = JsonObject(emptyMap()), invocationScope = "sc", connectionGeneration = 5L,
            guide = "", audit = null,
            onInvoke = { _, _ -> LinkResult.ok(buildJsonObject { put("outcome", "verified") }) },
            sendResult = { _, msg, r -> r?.invoke(msg, true) },
            ledger = ledger,
            onContextCreated = { ctx, _, _ -> generatedFlags[ctx.invokeId] = ctx.idGenerated },
            onSettled = { ctx, _, sent -> settled += Triple(ctx.invokeId, sent, ctx.executionState) },
        )
        InvocationRunner.launch(
            invokes = this, invocations = tracker, invokeId = "inv-exp", command = "phone.tap",
            params = buildJsonObject { put("operation_id", "explicit-1") },
            invocationScope = "sc", connectionGeneration = 5L,
            guide = "", audit = null,
            onInvoke = { _, _ -> LinkResult.ok(buildJsonObject { put("outcome", "verified") }) },
            sendResult = { _, msg, r -> r?.invoke(msg, true) },
            ledger = ledger,
            onContextCreated = { ctx, _, _ -> generatedFlags[ctx.invokeId] = ctx.idGenerated },
            onSettled = { ctx, _, sent -> settled += Triple(ctx.invokeId, sent, ctx.executionState) },
        )

        advanceUntilIdle()
        assertEquals(0, ledger.pendingCount(5L))
        assertEquals(4L, ledger.settledTotal())
        assertEquals(true, generatedFlags["inv-auto"])
        assertEquals(false, generatedFlags["inv-exp"])
        assertTrue(settled.any { it.first == "inv-null" && it.second && it.third == "not_executed" })
        assertTrue(settled.any { it.first == "inv-guide" && it.second && it.third == "delivered" })
        assertTrue(settled.any { it.first == "inv-auto" && it.second && it.third == "verified" })
    }

    @Test
    fun cancellationDistinguishesNotExecutedFromAttemptedUnknownAndRecordsTrim() = runTest {
        val ledger = InvocationLedger()
        val tracker = InvocationTracker()
        val states = mutableMapOf<String, String>()

        // Cancel before input attempt -> not_executed
        val scope1 = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        val started1 = CompletableDeferred<Unit>()
        InvocationRunner.launch(
            invokes = scope1, invocations = tracker, invokeId = "inv-c1", command = "phone.tap",
            params = JsonObject(emptyMap()), invocationScope = "sc", connectionGeneration = 9L,
            guide = "", audit = null,
            onInvoke = { _, _ ->
                started1.complete(Unit)
                CompletableDeferred<JsonObject>().await()
            },
            sendResult = { _, msg, r -> r?.invoke(msg, true) },
            ledger = ledger,
            onSettled = { ctx, _, _ -> states[ctx.invokeId] = ctx.executionState },
        )
        started1.await()
        scope1.cancel()
        advanceUntilIdle()
        assertEquals("not_executed", states["inv-c1"])

        // Cancel after input attempt -> attempted_unknown
        val scope2 = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        val started2 = CompletableDeferred<Unit>()
        InvocationRunner.launch(
            invokes = scope2, invocations = tracker, invokeId = "inv-c2", command = "phone.tap",
            params = JsonObject(emptyMap()), invocationScope = "sc", connectionGeneration = 9L,
            guide = "", audit = null,
            onInvoke = { _, _ ->
                InvocationContext.current.get()?.attempted = true
                started2.complete(Unit)
                CompletableDeferred<JsonObject>().await()
            },
            sendResult = { _, msg, r -> r?.invoke(msg, true) },
            ledger = ledger,
            onSettled = { ctx, _, _ -> states[ctx.invokeId] = ctx.executionState },
        )
        started2.await()
        scope2.cancel()
        advanceUntilIdle()
        assertEquals("attempted_unknown", states["inv-c2"])
        assertEquals(0, ledger.pendingCount(9L))

        // Trim detection: image_omitted & hints_omitted
        val ctxImg = InvocationContext(1L, 0L)
        val bigRaw = LinkResult.ok(buildJsonObject {
            put("data_base64", "A".repeat(MuseControlFraming.MAX_CONTROL_MESSAGE_BYTES))
        })
        val fittedImg = LinkResult.fitted("i1", bigRaw)
        InvocationRunner.recordTrimIfNeeded(ctxImg, "i1", bigRaw, fittedImg)
        assertTrue(ctxImg.trimmed)
        assertEquals("exceeded_256kb_budget", ctxImg.trimReason)
        assertTrue(ctxImg.rawBytes > MuseControlFraming.MAX_CONTROL_MESSAGE_BYTES)

        val ctxHint = InvocationContext(2L, 0L)
        val hintPayload = LinkResult.ok(buildJsonObject { put("hints_omitted", true) })
        InvocationRunner.recordTrimIfNeeded(ctxHint, "i2", hintPayload, LinkResult.fitted("i2", hintPayload))
        assertTrue(ctxHint.trimmed)
        assertEquals("hints_omitted", ctxHint.trimReason)
        assertNotNull(ctxHint.trimReason)
    }
}
