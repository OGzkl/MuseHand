// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.RunReport.Outcome
import gg.ogzkl.musehand.core.plan.RunReport.Reason
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class SearchAndFormTrackBTest {
    private val pkg = "com.chat.app"

    private fun searchEditor(window: Int = 1, text: String = "") = ScreenItem(
        text, 20.0, 30.0, 360.0, 80.0,
        editable = true, focused = true, resourceId = "app:id/search_input",
        ref = "search_ref", app = pkg, windowId = window,
    )

    @Test
    fun liveSearchSeparatesEchoLoadingEmptyAndKeyboardVisibleResult() = runBlocking {
        val clock = FakeClock(1_000L)
        val base = FakePhone(clock).apply { this.pkg = this@SearchAndFormTrackBTest.pkg }
        val diag = InputDiagnostics()
        val phone = object : PhoneActions by base { override val diagnostics: InputDiagnostics = diag }
        val editor = searchEditor(1)
        val stalePreItem = ScreenItem("星空", 20.0, 300.0, 340.0, 360.0, clickable = true, listKey = "feed", row = 0, app = pkg, windowId = 1)
        base.items = mutableListOf(editor, stalePreItem)
        base.field = TextField("", 0, 0, ref = "search_ref")

        val ps = PlanSearch(phone, clock, TextTyper(phone, clock))
        ps.fill(base.snapshot(), "星空", 1800L, {})

        // Echo inside editor + pre-query stale item must NOT pass (#12).
        val echoAndStale = ScreenSnapshot(
            400.0, 800.0, packageName = pkg, keyboardVisible = true, activeWindow = 1,
            items = listOf(editor.copy(text = "星空"), stalePreItem),
        )
        assertEquals(SearchResultEval.ECHO_OR_SUGGESTION_ONLY, ps.evaluateResult(echoAndStale, listOf("星空")))
        assertEquals(false, ps.result(echoAndStale, listOf("星空")))

        // Loading vs EmptyResult clearly distinguished (#12).
        val loadingSnap = echoAndStale.copy(
            items = echoAndStale.items + ScreenItem("", 180.0, 400.0, 220.0, 440.0, role = "ProgressBar", app = pkg, windowId = 1),
        )
        assertEquals(SearchResultEval.LOADING, ps.evaluateResult(loadingSnap, listOf("星空")))

        val emptySnap = echoAndStale.copy(
            items = listOf(editor.copy(text = "星空"), ScreenItem("没有找到相关结果", 40.0, 300.0, 320.0, 340.0, app = pkg, windowId = 1)),
        )
        assertEquals(SearchResultEval.EMPTY_RESULT, ps.evaluateResult(emptySnap, listOf("星空")))

        // Real result visible even while keyboard is still open -> MATCHED (#12)!
        val liveResultSnap = ScreenSnapshot(
            400.0, 800.0, packageName = pkg, keyboardVisible = true, activeWindow = 1,
            items = listOf(
                editor.copy(text = "星空"),
                ScreenItem("星空 (2011)", 20.0, 200.0, 340.0, 260.0, clickable = true, listKey = "results", row = 0, app = pkg, windowId = 1),
            ),
        )
        assertEquals(SearchResultEval.MATCHED, ps.evaluateResult(liveResultSnap, listOf("星空")))
        assertEquals(true, ps.result(liveResultSnap, listOf("星空")))

        // End-to-end live search FILL -> SEE must NOT match editor echo via generic ahead.match (#12).
        base.items = mutableListOf(editor)
        base.field = TextField("", 0, 0, ref = "search_ref")
        base.transform = { v -> base.items[0] = editor.copy(text = v); v }
        val livePlan = StructuredPlan.parse("""[{"action":"fill","label":"搜索框","text":"星空"},{"action":"see","label":"星空"}]""")
        val echoOnlyReport = PlanExecutor(phone, clock, tuning = PlanExecutor.Tuning(seeMs = 400L)).run(livePlan, clock.now + 10_000L)
        assertEquals(Reason.NOT_SEEN, echoOnlyReport.reason)
    }

    @Test
    fun fillWaitEnterPreservesBindingInDynamicAndStaticAndBlocksFocusDrift() = runBlocking {
        for (mode in listOf("dynamic", "static")) {
            val clock = FakeClock(1_000L)
            val base = FakePhone(clock).apply { this.pkg = this@SearchAndFormTrackBTest.pkg }
            val diag = InputDiagnostics()
            var touchVal = 0L
            val phone = object : PhoneActions by base {
                override val diagnostics: InputDiagnostics = diag
                override fun touchEpoch(): Long = touchVal
            }
            val editor = searchEditor(1)
            base.items = mutableListOf(editor)
            base.field = TextField("", 0, 0, ref = "search_ref")
            val plan = StructuredPlan.parse(
                """{"mode":"$mode","steps":[
                    {"action":"fill","label":"搜索框","text":"星空"},
                    {"action":"wait","seconds":0.3},
                    {"action":"enter"},
                    {"action":"see","label":"星空"}
                ]}""".trimIndent(),
            )

            // Valid FILL -> WAIT -> ENTER -> SEE succeeds in BOTH dynamic & static (#13).
            val phoneWithResult = object : PhoneActions by phone {
                override suspend fun enter(field: TextField): String {
                    val res = base.enter(field)
                    base.items = mutableListOf(
                        editor.copy(text = "星空"),
                        ScreenItem("星空 (2011)", 20.0, 220.0, 340.0, 280.0, clickable = true, listKey = "res", row = 0, app = pkg, windowId = 1),
                    )
                    base.changed()
                    return res
                }
            }
            val ok = PlanExecutor(phoneWithResult, clock).run(plan, clock.now + 30_000L)
            assertEquals(Outcome.VERIFIED, ok.outcome, "mode=$mode failed: $ok")
            assertEquals(1, base.enterSent)

            // Focus drift during WAIT (touchEpoch changed) rejects ENTER with focus_drift (#13).
            diag.reset()
            base.enterSent = 0
            base.items = mutableListOf(editor)
            base.field = TextField("", 0, 0, ref = "search_ref")
            val drifted = PlanExecutor(phone, clock, onStep = { stepNo, _ ->
                if (stepNo == 3) touchVal++
            }).run(plan, clock.now + 30_000L)
            assertEquals(Reason.INPUT_FAILED, drifted.reason)
            assertEquals(0, base.enterSent)
            assertEquals("focus_drift", diag.snapshot()["local_stop"])
        }

        // Lost binding rejects blind enter with binding_lost even in DYNAMIC (#13).
        val clock = FakeClock(1_000L)
        val base = FakePhone(clock).apply { this.pkg = this@SearchAndFormTrackBTest.pkg }
        val diag = InputDiagnostics()
        val phone = object : PhoneActions by base { override val diagnostics: InputDiagnostics = diag }
        base.field = TextField("星空", 2, 2, ref = "search_ref")
        val ps = PlanSearch(phone, clock, TextTyper(phone, clock))
        assertFalse(ps.enter(requiresBinding = true))
        assertEquals("binding_lost", diag.snapshot()["local_stop"])
        assertEquals(0, base.enterSent)
        // Standalone ENTER (requiresBinding = false) still works.
        assertTrue(ps.enter(requiresBinding = false))
        assertEquals(1, base.enterSent)
    }

    @Test
    fun searchIdentityDetectsAmbiguityAndVerifiesRealBusinessTransition() = runBlocking {
        val clock = FakeClock(1_000L)
        val base = FakePhone(clock).apply { this.pkg = this@SearchAndFormTrackBTest.pkg }
        val diag = InputDiagnostics()
        val phone = object : PhoneActions by base { override val diagnostics: InputDiagnostics = diag }
        val editor = searchEditor(1, "张三")

        // 1. Cross-section ambiguity (联系人 + 群聊) -> LABEL_AMBIGUOUS.
        val crossSection = ScreenSnapshot(
            400.0, 800.0, packageName = pkg, activeWindow = 1,
            items = listOf(
                editor,
                ScreenItem("联系人", 20.0, 120.0, 200.0, 150.0, app = pkg, windowId = 1),
                ScreenItem("张三", 20.0, 160.0, 220.0, 210.0, clickable = true, listKey = "search", row = 0, app = pkg, windowId = 1),
                ScreenItem("群聊", 20.0, 240.0, 200.0, 270.0, app = pkg, windowId = 1),
                ScreenItem("张三", 20.0, 280.0, 220.0, 330.0, clickable = true, listKey = "search", row = 1, app = pkg, windowId = 1),
            ),
        )
        val vCross = SearchIdentity.assess(crossSection, crossSection.items.filter { it.text == "张三" && !it.editable })
        assertTrue(vCross is IdentityVerdict.Ambiguous)
        assertEquals("cross_section_ambiguity", vCross.reason)
        assertEquals(listOf("联系人", "群聊"), vCross.sections)

        // 2. Chat history only -> LABEL_AMBIGUOUS (#15).
        val historyOnly = ScreenSnapshot(
            400.0, 800.0, packageName = pkg, activeWindow = 1,
            items = listOf(
                editor,
                ScreenItem("聊天记录", 20.0, 120.0, 200.0, 150.0, app = pkg, windowId = 1),
                ScreenItem("张三", 20.0, 160.0, 220.0, 210.0, clickable = true, listKey = "search", row = 0, app = pkg, windowId = 1),
            ),
        )
        val vHist = SearchIdentity.assess(historyOnly, historyOnly.items.filter { it.text == "张三" && !it.editable })
        assertTrue(vHist is IdentityVerdict.Ambiguous)
        assertEquals("chat_history_only", vHist.reason)

        // 3. Truncated candidates ("查看更多联系人") -> LABEL_AMBIGUOUS (#15).
        val truncated = ScreenSnapshot(
            400.0, 800.0, packageName = pkg, activeWindow = 1,
            items = listOf(
                editor,
                ScreenItem("联系人", 20.0, 120.0, 200.0, 150.0, app = pkg, windowId = 1),
                ScreenItem("张三", 20.0, 160.0, 220.0, 210.0, clickable = true, listKey = "search", row = 0, app = pkg, windowId = 1),
                ScreenItem("查看更多联系人", 20.0, 220.0, 240.0, 260.0, clickable = true, app = pkg, windowId = 1),
            ),
        )
        val vTrunc = SearchIdentity.assess(truncated, truncated.items.filter { it.text == "张三" && !it.editable })
        assertTrue(vTrunc is IdentityVerdict.Ambiguous)
        assertEquals("truncated_candidates", vTrunc.reason)

        // 4. TransitionOrigin blocks same-row false hit, accepts real chat header transition (#15).
        val contactRow = ScreenItem("张三", 20.0, 160.0, 220.0, 210.0, clickable = true, listKey = "search", row = 0, app = pkg, windowId = 1)
        val searchPage = ScreenSnapshot(
            400.0, 800.0, packageName = pkg, activeWindow = 1,
            items = listOf(editor, ScreenItem("联系人", 20.0, 120.0, 200.0, 150.0, app = pkg, windowId = 1), contactRow),
        )
        val origin = TransitionOrigin(pkg, 1, TreeSignature.structural(searchPage), TreeSignature.of(searchPage), RegionTargetKey.of(contactRow, pkg, 1))
        val stillSameRow = ObservedSnapshot(
            snap = searchPage.copy(items = searchPage.items + ScreenItem("badge", 300.0, 160.0, 350.0, 200.0, app = pkg, windowId = 1)),
            readStart = 1100L, readEnd = 1110L, eventBefore = 1000L, eventAfter = 1000L,
            pkg = pkg, visible = setOf(pkg), windowBefore = 1, windowAfter = 1,
            rotationBefore = 0, rotationAfter = 0, touchBefore = 0L, touchAfter = 0L,
            structural = TreeSignature.structural(searchPage) + 1,
        )
        assertFalse(SearchIdentity.hasTransitioned(origin, stillSameRow, listOf("张三"), pkg))

        val chatPageSnap = ScreenSnapshot(
            400.0, 800.0, packageName = pkg, activeWindow = 1,
            items = listOf(ScreenItem("张三", 120.0, 20.0, 280.0, 60.0, app = pkg, windowId = 1)),
        )
        val transitionedObs = stillSameRow.copy(snap = chatPageSnap, structural = TreeSignature.structural(chatPageSnap))
        assertTrue(SearchIdentity.hasTransitioned(origin, transitionedObs, listOf("张三"), pkg))
    }

    @Test
    fun planFormCrossChecksPriorFieldsAndFillTargetVerifiesFocusAndReadback() = runBlocking {
        val clock = FakeClock(1_000L)
        val base = FakePhone(clock).apply { this.pkg = "com.notes.app" }
        val diag = InputDiagnostics()
        val phone = object : PhoneActions by base { override val diagnostics: InputDiagnostics = diag }
        val title = ScreenItem("", 20.0, 100.0, 360.0, 150.0, editable = true, ref = "title", resourceId = "id/title", app = base.pkg, windowId = 1)
        val body = ScreenItem("", 20.0, 200.0, 360.0, 380.0, editable = true, ref = "body", resourceId = "id/body", app = base.pkg, windowId = 1)
        base.items = mutableListOf(title, body)
        base.onTap = { _, y -> base.field = TextField("", 0, 0, ref = if (y < 180.0) "title" else "body") }
        // Mirror write #1 into tree, then wipe field #1 when field #2 is written!
        base.transform = { value ->
            if (base.field?.ref == "title") {
                base.items[0] = title.copy(text = value)
            } else {
                base.items[0] = title.copy(text = "")
                base.items[1] = body.copy(text = value)
            }
            value
        }
        val plan = StructuredPlan.parse(
            """[{"action":"fill","label":"note title","text":"标题"},{"action":"fill","label":"note body","text":"正文"}]""",
        )
        val report = PlanExecutor(phone, clock).run(plan, clock.now + 30_000L)
        assertEquals(Reason.INPUT_FAILED, report.reason)
        assertEquals("prior_field_changed", diag.snapshot()["batch_stop"])

        // FillTarget checks matchesFocus and marks fill_verified (#11).
        diag.reset()
        val fieldItem = ScreenItem("备注", 20.0, 300.0, 300.0, 360.0, editable = true, ref = "memo", app = base.pkg, windowId = 1)
        base.items = mutableListOf(fieldItem)
        base.field = null
        base.transform = { it }
        base.onTap = { _, _ -> base.field = TextField("", 0, 0, ref = "wrong_ref") }
        val driftStop = assertFailsWith<PlanExecutor.Stop> {
            fillTarget(phone, clock, TextTyper(phone, clock), "hello", base.snapshot(), listOf(fieldItem), 1, 50L, { 2_000L }, {})
        }
        assertEquals(Reason.POLICY, driftStop.reason)

        base.onTap = { _, _ -> base.field = TextField("", 0, 0, ref = "memo") }
        fillTarget(phone, clock, TextTyper(phone, clock), "hello", base.snapshot(), listOf(fieldItem), 1, 50L, { 2_000L }, {})
        assertEquals("true", diag.snapshot()["fill_verified"])
        assertNotNull(diag.snapshot()["fill_readback_ms"])
    }
}