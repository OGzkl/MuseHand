// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.RunReport.Outcome
import gg.ogzkl.musehand.core.plan.RunReport.Reason
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class PlanEvidenceRegressionTest {
    private val clock = FakeClock()
    private val base = FakePhone(clock)
    private val diagnostics = InputDiagnostics()
    private val advice = TaskAdvice()
    private var rows = listOf("星空")
    private val editor = ScreenItem("", 20.0, 30.0, 360.0, 80.0,
        editable = true, focused = true, resourceId = "app:id/search_input",
        ref = "search_ref", app = base.pkg, windowId = 1)
    private val phone = object : PhoneActions by base {
        override val diagnostics = this@PlanEvidenceRegressionTest.diagnostics
        override val taskAdvice = advice
        override suspend fun enter(field: TextField): String {
            val via = base.enter(field)
            base.items = mutableListOf(editor.copy(text = "星空"))
            rows.forEachIndexed { i, text ->
                base.items += ScreenItem(text, 20.0, 220.0 + i * 60, 340.0, 280.0 + i * 60,
                    clickable = true, listKey = "res", row = i, app = base.pkg, windowId = 1)
            }
            base.changed()
            return via
        }
    }
    private fun configure() {
        base.taps.clear()
        base.items = mutableListOf(editor)
        base.field = TextField("", 0, 0, ref = "search_ref")
        base.onTap = { _, y ->
            if (y > 200) {
                base.field = null
                base.show("Detail" to (130.0 to 110.0))
            }
        }
    }
    private val plan = StructuredPlan.parse("""[
        {"action":"fill","label":"搜索框","text":"星空"},
        {"action":"enter"},{"action":"see","label":"星空"},
        {"action":"tap","label":"星空"},{"action":"see","label":"Detail"}
    ]""")

    @Test fun queryAndSuffixBindToLiveRowInsteadOfEditor() = runTest {
        for (title in listOf("星空", "星空 (2011)")) {
            configure()
            rows = listOf(title)
            val report = PlanExecutor(phone, clock).run(plan, clock.now + 30_000)
            assertEquals(Outcome.VERIFIED, report.outcome, report.toString())
            assertEquals(1, base.taps.size)
            assertEquals("true", diagnostics.snapshot()["search_open_verified"])
            assertEquals(planDigest("星空"), diagnostics.snapshot()["search_open_query_digest"])
        }
    }

    @Test fun ambiguityChangedCandidateAndWrongCategoryNeverClick() = runTest {
        configure()
        rows = listOf("星空", "星空 (2011)")
        assertEquals(Reason.LABEL_AMBIGUOUS, PlanExecutor(phone, clock).run(plan, clock.now + 30_000).reason)
        assertTrue(base.taps.isEmpty())
        configure()
        rows = listOf("星空")
        val drift = PlanExecutor(phone, clock, onStep = { index, _ ->
            if (index == 4) base.items[1] = base.items[1].copy(text = "星空 (2011)")
        })
        assertEquals(Reason.LABEL_AMBIGUOUS, drift.run(plan, clock.now + 30_000).reason)
        assertTrue(base.taps.isEmpty())
        configure()
        advice.goal("搜索联系人星空并打开", null)
        rows = listOf("群聊", "星空")
        assertEquals(Reason.LABEL_AMBIGUOUS, PlanExecutor(phone, clock).run(plan, clock.now + 30_000).reason)
        assertTrue(base.taps.isEmpty())
    }

    private suspend fun runPlan(steps: String, budget: Long = 30_000) =
        PlanExecutor(phone, clock).run(PlanText.parse("ADVPILOT 1;" + steps + ";END"), clock.now + budget)

    @Test fun waitingAndInitialAbsenceDoNotProveUnrelatedTap() = runTest {
        base.show("Confirm" to (100.0 to 100.0), "Cancel" to (110.0 to 200.0))
        assertEquals(Reason.NOTHING_CHECKED, runPlan("TAP Confirm;WAIT_UNTIL Cancel").reason)
        assertEquals(Reason.NOTHING_CHECKED, runPlan("TAP Confirm;EXPECT_GONE Missing").reason)
        assertEquals(Outcome.VERIFIED, runPlan("EXPECT_GONE Missing").outcome)
        assertEquals(Reason.DEADLINE, runPlan("WAIT 1", 120).reason)
        base.onTap = { _, _ -> base.show("Done" to (100.0 to 100.0)) }
        assertEquals(Outcome.VERIFIED, runPlan("TAP Confirm;WAIT_UNTIL Done").outcome)
    }

    @Test fun readOnlyRecoveryCarriesTransitionAndNeverReplaysInput() = runTest {
        configure()
        base.onTap = { _, _ -> }
        val dispatcher = PhoneDispatcher(phone, clock)
        val text = """[{"action":"fill","label":"搜索框","text":"星空"},{"action":"enter"},{"action":"see","label":"星空"},{"action":"tap","label":"星空"},{"action":"see","label":"Detail"}]"""
        suspend fun attempt(id: String, prior: String? = null) = dispatcher.handle("phone.run", buildJsonObject {
            put("plan", text)
            put("operation_id", id)
            prior?.let { put("resume_from", it) }
        })["ok"]
        assertEquals(JsonPrimitive(false), attempt("first"))
        base.items += ScreenItem("Detail", 20.0, 500.0, 350.0, 550.0, app = base.pkg, windowId = 1)
        base.changed()
        assertEquals(JsonPrimitive(false), attempt("still-row", "first"))
        base.show("Detail" to (130.0 to 110.0))
        assertEquals(JsonPrimitive(true), attempt("actual", "first"))
        assertEquals(1, base.enterSent)
        assertEquals(1, base.taps.size)
    }

    @Test fun gestureDeliveryAndPageProgressAreDistinct() = runTest {
        var moved = false
        var calls = 0
        base.items = mutableListOf("A", "B").mapIndexed { i, label ->
            ScreenItem(label, 0.0, 350.0 + i * 80, 200.0, 400.0 + i * 80, app = base.pkg)
        }.toMutableList()
        val checked = CheckedInputs(object : PhoneActions by phone {
            override suspend fun scroll(forward: Boolean): Boolean {
                calls++
                return !moved || base.scroll(forward)
            }
        }) {}
        suspend fun scrollTwice(text: String): RunReport {
            advice.goal(text, null)
            advice.begin("phone.run", diagnostics)
            return PlanExecutor(checked, clock).run(PlanText.parse("ADVPILOT 1;SCROLL DOWN;SCROLL DOWN;END"), clock.now + 30_000)
        }
        assertEquals(Outcome.VERIFIED, scrollTwice("下滑两次").outcome)
        assertFalse(checked.scroll(true))
        assertEquals(2, calls)
        assertEquals(Reason.NO_EFFECT, scrollTwice("下滑两页").reason)
        assertEquals(2, advice.swipePolicy().remainingCount)
        assertEquals(3, calls)
        moved = true
        assertEquals(Outcome.VERIFIED, scrollTwice("向下滑动2屏").outcome)
        assertEquals(0, advice.swipePolicy().remainingCount)
        assertEquals(5, calls)
        advice.goal("下滑两次再上滑一次", null)
        assertFalse(checked.scroll(false))
        assertEquals(5, calls)
        assertNull(SwipePolicyParser.parse("下滑查看10条电影").requestedCount)
    }

    @Test fun unicodeGraphemeLimitsIncludeCombiningKanaAndEmoji() {
        for (unit in listOf("ｶﾞ", "é", "👩‍💻", "🇨🇳")) {
            for (size in 39..41) {
                val word = unit.repeat(size)
                assertEquals(size, PlanChars.length(word))
                assertEquals(size <= 40, runCatching {
                    PlanText.parse("ADVPILOT 1;SEE " + word + ";END")
                }.isSuccess)
            }
        }
    }
}
