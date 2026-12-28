// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.InvocationTracker
import gg.ogzkl.musehand.core.plan.PilotPlan
import gg.ogzkl.musehand.core.plan.StructuredPlan
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Version146Test {
    @Test
    fun structuredPlanEnforcesUnifiedConstraintsUnknownKeysAndWhitespace() = runTest {
        // Typo key like "expect_txt" must be rejected instead of silently running an unguarded tap.
        assertFailsWith<IllegalArgumentException> {
            StructuredPlan.parse("""[{"action":"tap","label":"提交","expect_txt":"成功"}]""")
        }
        // Unknown root key rejected.
        assertFailsWith<IllegalArgumentException> {
            StructuredPlan.parse("""{"steps":[{"action":"home"}],"extra":true}""")
        }
        // Too many alternatives (>4), overly long label (>40), control chars, wait < 0.2 rejected up front.
        assertFailsWith<IllegalArgumentException> {
            StructuredPlan.parse("""[{"action":"tap","labels":["a","b","c","d","e"]}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            StructuredPlan.parse("""[{"action":"tap","label":"${"字".repeat(41)}"}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            StructuredPlan.parse("""[{"action":"type","text":"hello\nworld"}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            StructuredPlan.parse("""[{"action":"wait","seconds":0.1}]""")
        }
        // Preserves exact leading/trailing spaces in typed text and supports general ensure goals.
        val parsed = StructuredPlan.parse("""[{"action":"type","text":"  keep spaces  "},{"action":"ensure","control":"电池","goal":"电池用量"}]""")
        assertEquals(PilotPlan.Step.Type("  keep spaces  "), parsed.steps[0])
        assertEquals(PilotPlan.Step.Ensure("电池", "电池用量"), parsed.steps[1])

        // Invalid trailing step fails BEFORE step 0 runs.
        val clock = FakeClock()
        val phone = FakePhone(clock).apply { show("首页" to (100.0 to 100.0)) }
        val res = PhoneDispatcher(phone, clock).handle("phone.run", buildJsonObject {
            put("plan", """[{"action":"home"},{"action":"wait","seconds":99}]""")
        })
        assertEquals(JsonPrimitive(false), res["ok"])
        assertTrue(phone.globals.isEmpty(), "must reject invalid plan before executing step 0")
    }

    @Test
    fun operationsMarksReplyLostAndReturnsVerifyOnlyOnUnknownAttempt() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply {
            speed = ActionSpeed.FAST
            show("发送" to (100.0 to 100.0), "下一步" to (100.0 to 220.0))
        }
        var failTap = false
        val flaky = object : PhoneActions by phone {
            override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String? {
                if (failTap) return null
                return phone.tap(x, y, kind, target)
            }
        }
        val dispatcher = PhoneDispatcher(flaky, clock)
        val ok = dispatcher.handle("phone.tap", buildJsonObject {
            put("label", "发送")
            put("operation_id", "op-send-1")
        })
        assertEquals(JsonPrimitive(true), ok["ok"])
        dispatcher.markReplyLost("local", "op-send-1")

        val query = dispatcher.handle("phone.operation", buildJsonObject { put("operation_id", "op-send-1") })
        assertEquals(JsonPrimitive(true), query["ok"])
        val summary = query["payload"]!!.jsonObject
        assertEquals(JsonPrimitive(true), summary["reply_lost"])
        assertEquals(JsonPrimitive("verify_only_do_not_resubmit"), summary["next"])

        // Dispatched-then-failed attempt must never re-execute on replay and must advise verify_only.
        failTap = true
        val failed = dispatcher.handle("phone.tap", buildJsonObject {
            put("label", "下一步")
            put("operation_id", "op-fail-2")
        })
        assertEquals(JsonPrimitive(false), failed["ok"])
        failTap = false
        val replay = dispatcher.handle("phone.tap", buildJsonObject {
            put("label", "下一步")
            put("operation_id", "op-fail-2")
        })
        assertEquals(JsonPrimitive(false), replay["ok"])
        assertEquals(JsonPrimitive("verify_only_do_not_resubmit"), replay["payload"]!!.jsonObject["next"])
    }

    @Test
    fun readPolicyDistinguishesDifferentCoordTapsAndDifferentFailures() {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply { speed = ActionSpeed.FAST }
        val prep = Preparation(mode = { PrepMode.AUTO }, allowed = { true }, warm = {}, report = { _, _, _ -> })
        val policy = ReadPolicy(phone, clock, prep)

        val errMissing = ActionResults.fail("tap failed: the touch could not be delivered")
        // Two taps at completely different (x, y) coordinates must NOT merge into same-target OCR trigger.
        val r1 = policy.finished("phone.tap", errMissing, true, buildJsonObject { put("x", 40); put("y", 40) })
        val r2 = policy.finished("phone.tap", errMissing, true, buildJsonObject { put("x", 300); put("y", 600) })
        assertNull(r1["payload"]?.jsonObject?.get("reobserve"))
        assertNull(r2["payload"]?.jsonObject?.get("reobserve"))

        // Same coordinate cell (300/16 == 302/16 == 18) + same failure category triggers OCR reobserve on 2nd miss.
        val r3 = policy.finished("phone.tap", errMissing, true, buildJsonObject { put("x", 302); put("y", 602) })
        assertTrue(r3["payload"]?.jsonObject?.containsKey("reobserve") == true)

        // Two different failure categories on same label must NOT coalesce.
        policy.reset()
        val errStale = ActionResults.fail("stale observation")
        policy.finished("phone.tap", errStale, true, buildJsonObject { put("label", "提交") })
        val rDiff = policy.finished("phone.tap", errMissing, true, buildJsonObject { put("label", "提交") })
        assertNull(rDiff["payload"]?.jsonObject?.get("reobserve"))
    }

    @Test
    fun homeCommandInvalidatesStaleHomeCacheOnContradiction() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply {
            speed = ActionSpeed.FAST
            pkg = "com.shop"
            show("商品" to (100.0 to 100.0))
        }
        var cachedHomes = setOf("com.old.launcher")
        var invalidated = 0
        val adapter = object : PhoneActions by phone {
            override fun homePackages(): Set<String> = cachedHomes
            override fun invalidateHomeCache() {
                invalidated++
                cachedHomes = setOf("com.new.launcher")
            }
            override suspend fun global(action: GlobalAction): Boolean {
                if (action == GlobalAction.HOME) {
                    phone.pkg = "com.new.launcher"
                    phone.show("桌面" to (100.0 to 100.0))
                    phone.changed()
                    return true
                }
                return phone.global(action)
            }
        }
        val res = PhoneDispatcher(adapter, clock).handle("phone.home", buildJsonObject {})
        assertEquals(JsonPrimitive(true), res["ok"])
        assertEquals(1, invalidated)
        assertEquals(JsonPrimitive("verified"), res["payload"]!!.jsonObject["outcome"])
    }

    @Test
    fun invocationTrackerCountsCompletedShortCalls() {
        val tracker = InvocationTracker()
        assertEquals(0L, tracker.started.get())
        assertEquals(0L, tracker.completed.get())
        tracker.begin()
        assertEquals(1, tracker.active.get())
        tracker.end()
        assertEquals(0, tracker.active.get())
        assertEquals(1L, tracker.started.get())
        assertEquals(1L, tracker.completed.get())
        assertFalse(tracker.active.get() != 0)
    }
}
