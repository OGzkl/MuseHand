// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.cue.TaskStateMachine
import gg.ogzkl.musehand.core.link.SubscriptionNeed
import gg.ogzkl.musehand.core.link.VoiceTurnSubscriptionPolicy
import gg.ogzkl.musehand.core.muse.MuseChatAck
import gg.ogzkl.musehand.core.muse.MuseChatRow
import gg.ogzkl.musehand.core.muse.MuseChatTurn
import gg.ogzkl.musehand.core.plan.PlanExecutor
import gg.ogzkl.musehand.core.plan.PlanForm
import gg.ogzkl.musehand.core.plan.PlanSearch
import gg.ogzkl.musehand.core.plan.QueryContext
import gg.ogzkl.musehand.core.plan.RunReport
import gg.ogzkl.musehand.core.plan.SearchResultEval
import gg.ogzkl.musehand.core.plan.StructuredPlan
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlin.test.*

/** Locks down all 8 P0/P1 audit counterexamples, 7 subtractions, and control-group fidelity. */
class CoreAuditRegressionTest {
    private fun body(len: Int) = "楚门的世界讲述了一个人从小生活在摄影棚里的故事。".repeat((len / 20) + 2).take(len)

    @Test
    fun p0_1_and_p0_2_planFormLongBodyFirstAndSameResourceIdClearedTitle() = runBlocking {
        val clock = FakeClock(1_000L)
        // P0-1: 201 and 425-char body written FIRST, then title; arranged snapshot clips tree text to 200 chars -> must still PASS!
        for (len in listOf(200, 201, 425)) {
            val text = body(len)
            val fullTexts = mutableMapOf<Any, String>()
            val base = FakePhone(clock).apply { pkg = "com.miui.notes" }
            val titleItem = ScreenItem("", 20.0, 100.0, 360.0, 150.0, editable = true, ref = "ref-title", resourceId = "id/note_title", app = base.pkg, windowId = 1)
            val bodyItem = ScreenItem("", 20.0, 200.0, 360.0, 520.0, editable = true, ref = "ref-body", resourceId = "id/note_body", app = base.pkg, windowId = 1)
            val phone = object : PhoneActions by base {
                override suspend fun snapshot(): ScreenSnapshot {
                    val raw = listOf(
                        titleItem.copy(text = fullTexts["ref-title"].orEmpty()),
                        bodyItem.copy(text = fullTexts["ref-body"].orEmpty()),
                    )
                    return ScreenSnapshot(400.0, 800.0, ScreenItems.arrange(raw, 400.0, 800.0, full = true), base.pkg, activeWindow = 1)
                }
                override suspend fun requestFocus(item: ScreenItem): Boolean {
                    base.field = TextField(fullTexts[item.ref].orEmpty(), 0, 0, ref = item.ref)
                    return true
                }
                override suspend fun setText(field: TextField, value: String, caret: Int): Boolean {
                    fullTexts[field.ref!!] = value
                    base.field = field.copy(text = value, selectionStart = caret, selectionEnd = caret)
                    return true
                }
                override suspend fun reread(field: TextField): TextField =
                    field.copy(text = fullTexts[field.ref].orEmpty())
            }
            val form = PlanForm(phone, clock, TextTyper(phone, clock))
            val s0 = phone.snapshot()
            assertTrue(form.write(s0, listOf(s0.items[1]), text, 5_000L) {}, "body len=$len should write first")
            val s1 = phone.snapshot()
            assertTrue(form.write(s1, listOf(s1.items[0]), "楚门", 5_000L) {}, "title after body len=$len must NOT falsely trigger prior_field_changed")
        }

        // P0-2: Two distinct fields share the SAME resourceId; writing field 2 clears field 1 -> MUST be blocked!
        val clearedTexts = mutableMapOf<Any, String>()
        val base2 = FakePhone(clock).apply { pkg = "com.miui.notes" }
        val sharedTitle = ScreenItem("", 20.0, 100.0, 360.0, 150.0, editable = true, ref = "ref-a", resourceId = "id/editor", placeholder = "标题", app = base2.pkg, windowId = 1)
        val sharedBody = ScreenItem("", 20.0, 200.0, 360.0, 520.0, editable = true, ref = "ref-b", resourceId = "id/editor", placeholder = "正文", app = base2.pkg, windowId = 1)
        val phone2 = object : PhoneActions by base2 {
            override suspend fun snapshot(): ScreenSnapshot = ScreenSnapshot(
                400.0, 800.0,
                listOf(sharedTitle.copy(text = clearedTexts["ref-a"].orEmpty()), sharedBody.copy(text = clearedTexts["ref-b"].orEmpty())),
                base2.pkg, activeWindow = 1,
            )
            override suspend fun requestFocus(item: ScreenItem): Boolean {
                base2.field = TextField(clearedTexts[item.ref].orEmpty(), 0, 0, ref = item.ref)
                return true
            }
            override suspend fun setText(field: TextField, value: String, caret: Int): Boolean {
                clearedTexts[field.ref!!] = value
                if (field.ref == "ref-b") clearedTexts["ref-a"] = "" // Simulate app clearing title on second write!
                base2.field = field.copy(text = value, selectionStart = caret, selectionEnd = caret)
                return true
            }
            override suspend fun reread(field: TextField): TextField = field.copy(text = clearedTexts[field.ref].orEmpty())
        }
        val form2 = PlanForm(phone2, clock, TextTyper(phone2, clock))
        assertTrue(form2.write(phone2.snapshot(), listOf(sharedTitle), "标题一", 5_000L) {})
        val ex = assertFailsWith<PlanExecutor.Stop> {
            form2.write(phone2.snapshot(), listOf(sharedBody), body(50), 5_000L) {}
        }
        assertEquals(RunReport.Reason.INPUT_FAILED, ex.reason)
    }

    @Test
    fun p0_3_notePersistenceVerifiesClippedLongBodyViaPreClippingDigest() {
        for (len in listOf(200, 201, 425)) {
            val text = body(len)
            val np = NotePersistence()
            np.recordDraft("com.miui.notes", text, 100L, false)
            np.recordSubmitAction("com.miui.notes", "保存", 200L)
            val raw = listOf(ScreenItem(text, 20.0, 120.0, 380.0, 620.0, app = "com.miui.notes", windowId = 2))
            val arranged = ScreenItems.arrange(raw, 400.0, 800.0, full = true)
            val snap = ScreenSnapshot(400.0, 800.0, arranged, "com.miui.notes", activeWindow = 2)
            assertEquals(NotePersistence.Stage.PERSISTED, np.verifyScreen(snap, 300L, InputDiagnostics()), "len=$len must reach PERSISTED through ScreenItems.arrange")
            // Altered single character MUST NOT pass!
            val altered = ScreenItems.arrange(listOf(ScreenItem(text.dropLast(1) + "改", 20.0, 120.0, 380.0, 620.0, app = "com.miui.notes", windowId = 2)), 400.0, 800.0, full = true)
            val np2 = NotePersistence()
            np2.recordDraft("com.miui.notes", text, 100L, false)
            np2.recordSubmitAction("com.miui.notes", "保存", 200L)
            assertEquals(NotePersistence.Stage.SUBMITTED, np2.verifyScreen(ScreenSnapshot(400.0, 800.0, altered, "com.miui.notes", activeWindow = 2), 300L, InputDiagnostics()))
        }
    }

    @Test
    fun p0_4_p1_1_and_p1_2_truncationHonestyBudgetPriorityAndLiveWriteAuth() {
        val clock = FakeClock(1_000L)
        val diag = InputDiagnostics().apply { mark("body_requested", true) }
        val phone = FakePhone(clock).apply { pkg = "com.douban.frodo" }
        val heading = ScreenItem("剧情简介", 20.0, 120.0, 180.0, 150.0, app = phone.pkg, windowId = 1)
        val longBody = ScreenItem(body(425), 20.0, 160.0, 380.0, 420.0, app = phone.pkg, windowId = 1)

        // P0-4: 1501 clipped to 1500 AND ordinary 425 clipped to 200 MUST set JSON truncated=true!
        val over1500 = ScreenItems.arrange(listOf(heading, longBody.copy(text = body(1501))), 400.0, 800.0, full = true, diagnostics = diag)
        val out1501 = mutableMapOf<String, JsonElement>()
        screenRows(ScreenSnapshot(400.0, 800.0, over1500, phone.pkg, activeWindow = 1), false, false, null, diag, out1501)
        assertEquals(JsonPrimitive(true), out1501["truncated"])

        val plain425 = ScreenItems.arrange(listOf(longBody), 400.0, 800.0, full = true, diagnostics = InputDiagnostics())
        val outPlain = mutableMapOf<String, JsonElement>()
        screenRows(ScreenSnapshot(400.0, 800.0, plain425, phone.pkg, activeWindow = 1), false, false, null, null, outPlain)
        assertEquals(JsonPrimitive(true), outPlain["truncated"])

        // P1-2: 303 nodes (301 clickables + heading + 425 body) MUST keep body inside the 300-row JSON output!
        val clickables = (1..301).map { i ->
            ScreenItem("按钮$i", 10.0, 430.0 + (i % 10) * 30.0, 120.0, 455.0 + (i % 10) * 30.0, clickable = true, app = phone.pkg, windowId = 1)
        }
        val d303 = InputDiagnostics().apply { mark("body_requested", true) }
        val arranged303 = ScreenItems.arrange(listOf(heading, longBody) + clickables, 400.0, 800.0, full = true, diagnostics = d303)
        val out303 = mutableMapOf<String, JsonElement>()
        screenRows(ScreenSnapshot(400.0, 800.0, arranged303, phone.pkg, activeWindow = 1), false, false, null, d303, out303)
        val sentTexts = out303["texts"]!!.jsonArray.toString()
        assertTrue(longBody.text in sentTexts, "425-char target body must NOT be evicted by 301 clickables")
        assertEquals("true", d303.snapshot()["body_in_reply"])

        // P1-1: ObservedSnapshot.canAuthorizeWrite allows live 201/425/1500-char body while canReuseForRead still excludes it from generic cache!
        for (len in listOf(200, 201, 425, 1500)) {
            val snap = ScreenSnapshot(400.0, 800.0, listOf(longBody.copy(text = body(len), ref = "live-node")), phone.pkg, activeWindow = 1)
            val obs = ObservedSnapshot(snap, 995L, 995L, phone.lastEventMs(), phone.lastEventMs(), phone.pkg, phone.visiblePackages(), 1, 1, 0, 0, 0L, 0L, 1, source = SnapshotSource.FRESH_READ, detached = false)
            assertTrue(obs.canAuthorizeWrite(phone, 1_000L), "live write auth must pass for len=$len")
            assertEquals(len <= 200, obs.canReuseForRead(phone, 1_000L))
        }
    }

    @Test
    fun p0_5_p1_7_p1_8_streamingIsolationRegionSearchEarlyWakeAndSubmitForbid() = runBlocking {
        // P0-5: Unrelated message start/done must NOT block own turn_complete!
        val turn = MuseChatTurn()
        turn.acknowledged(MuseChatAck("note-1", "parent-0"))
        assertEquals("完成", turn.accept(MuseChatRow(event = "message.assistant", messageId = "m1", replyTo = "note-1", text = "完成", ready = true, turnComplete = false)))
        turn.accept(MuseChatRow(event = "delta.message_start", messageId = "other-9", replyTo = "other-turn"))
        turn.accept(MuseChatRow(event = "delta.message_done", messageId = "other-9", replyTo = "other-turn", text = "噪音"))
        turn.accept(MuseChatRow(event = "turn_complete", messageId = "tc", replyTo = "note-1", ready = true, turnComplete = true))
        assertTrue(turn.complete)
        assertFalse(turn.hasPendingDelta)

        // In-flight own streaming delta prevents premature quiet-window stop in VoiceTurnSubscriptionPolicy!
        val waitAction = VoiceTurnSubscriptionPolicy.evaluate(VoiceTurnSubscriptionPolicy.State(
            beganMs = 0L, nowMs = 5_000L, lastReplyMs = 1_000L, lastBusyMs = null, replyCount = 1,
            turnComplete = false, busy = false, hadInvocations = false, need = SubscriptionNeed.NONE,
            streamingDeltaActive = true, lastDeltaMs = 4_500L,
        ))
        assertTrue(waitAction is VoiceTurnSubscriptionPolicy.Action.Wait)

        // P1-7: Separate "搜索历史" section below genuine result MUST NOT reject genuine result!
        val clock = FakeClock(1_000L)
        val phone = FakePhone(clock).apply { pkg = "com.douban.frodo" }
        val resultItem = ScreenItem("楚门的世界", 20.0, 220.0, 360.0, 280.0, clickable = true, listKey = "results", row = 0, app = phone.pkg, windowId = 1)
        val historyHeader = ScreenItem("搜索历史", 20.0, 500.0, 160.0, 540.0, app = phone.pkg, windowId = 1)
        val historyItem = ScreenItem("楚门的世界", 20.0, 550.0, 200.0, 590.0, clickable = true, app = phone.pkg, windowId = 1)
        val ctx = QueryContext(phone.pkg!!, "楚门的世界", submitted = true)
        val (evalBoth, foundBoth) = PlanSearch.evaluateSnapshot(phone, ScreenSnapshot(400.0, 800.0, listOf(resultItem, historyHeader, historyItem), phone.pkg, activeWindow = 1), ctx, listOf("楚门的世界"))
        assertEquals(SearchResultEval.MATCHED, evalBoth)
        assertEquals(listOf(resultItem), foundBoth)

        // P1-8: TextTyper wakes on event at 651ms instead of sleeping all the way to 1000ms!
        val longText = body(425)
        var eventTime = 0L
        val echoReadyAt = 651L
        val typerClock = FakeClock(0L)
        val typerBase = FakePhone(typerClock)
        val typerPhone = object : PhoneActions by typerBase {
            override fun lastEventMs() = eventTime
            override suspend fun awaitChange(clock: Clock, after: Long, timeoutMs: Long) {
                val target = typerClock.now + timeoutMs
                if (echoReadyAt in (typerClock.now + 1)..target) {
                    typerClock.now = echoReadyAt
                    eventTime = echoReadyAt
                } else {
                    typerClock.now = target
                }
            }
            override suspend fun imeCommit(field: TextField, text: String, replaceAll: Boolean) = true
            override suspend fun reread(field: TextField): TextField =
                if (typerClock.now >= echoReadyAt) field.copy(text = longText) else field.copy(text = "")
        }
        val outcome = TextTyper(typerPhone, typerClock).type(TextField("", 0, 0, ref = "ed"), longText, listOf(TypeMethod.IME), clear = true, exactWhole = true, deadline = 2_000L)
        assertTrue(outcome.committed)
        assertNotNull(outcome.field)
        assertTrue(typerClock.now < 700L, "Expected early verify near 651ms, got ${typerClock.now}ms")

        // #02: "只输入张三，不要提交" blocks PlanSearch.enter() at execution layer!
        val advice = TaskAdvice()
        advice.goal("在搜索框只输入张三，不要提交", null)
        val blockedDiag = InputDiagnostics()
        val blockedBase = FakePhone(clock).apply { pkg = "com.demo.app" }
        val blockedPhone = object : PhoneActions by blockedBase {
            override val taskAdvice: TaskAdvice = advice
            override val diagnostics: InputDiagnostics = blockedDiag
        }
        assertFalse(PlanSearch(blockedPhone, clock, TextTyper(blockedPhone, clock)).enter(requiresBinding = false))
        assertEquals("submit_forbidden_by_user", blockedDiag.snapshot()["local_stop"])

        // #30 & Subtraction #5: AdviceSignature distinguishes plans with vs without ENTER!
        val withEnter = StructuredPlan.parse("""[{"action":"fill","label":"search box","text":"张三"},{"action":"enter"},{"action":"see","label":"张三"}]""")
        val noEnter = StructuredPlan.parse("""[{"action":"fill","label":"search box","text":"张三"},{"action":"see","label":"张三"}]""")
        assertNotEquals(AdviceSignature.arguments(withEnter), AdviceSignature.arguments(noEnter))

        // #32: Disabling allowFastEvidenceClose MUST NOT turn a proven task into UNVERIFIED!
        val sm = TaskStateMachine()
        sm.startTask(1L, 0L)
        sm.onCallQueued("c1", isJob = true, nowMs = 10L)
        sm.onCallExecuted("c1", 100L, ok = true, producedEvidence = true, awaitReply = false)
        sm.onDialogueDone(1L, explicitComplete = false, quietTurn = true, waitingUser = false)
        assertNull(sm.evaluateClose(1_000L, readOnly = false, verified = true, evidenceComplete = true, hasMissingGoals = false, waitingUser = false, lastToolOk = true, allowFastEvidenceClose = false))
        val finalDecision = sm.evaluateClose(15_000L, readOnly = false, verified = true, evidenceComplete = true, hasMissingGoals = false, waitingUser = false, lastToolOk = true, allowFastEvidenceClose = false)
        assertEquals(TaskStateMachine.State.CONFIRMED_DONE, finalDecision?.state)
    }
}