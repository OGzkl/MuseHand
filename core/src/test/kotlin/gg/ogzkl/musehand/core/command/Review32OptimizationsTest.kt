// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.cue.TaskStateMachine
import gg.ogzkl.musehand.core.link.InvocationContext
import gg.ogzkl.musehand.core.link.PreopenQueue
import gg.ogzkl.musehand.core.link.SideStreams
import gg.ogzkl.musehand.core.muse.CollectionProgress
import gg.ogzkl.musehand.core.muse.MuseBodyChunk
import gg.ogzkl.musehand.core.muse.MuseServiceFrame
import gg.ogzkl.musehand.core.plan.PlanSearch
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonObject

/** Deterministic replayable regression suite for MuseHand 15.12 32-item review (#32). */
class Review32OptimizationsTest {

    @Test
    fun sideStreamsCloseAllWakesActiveListenersImmediately() {
        val streams = SideStreams()
        var closed = 0
        streams.listen(7L, onFrame = {}, onClose = { closed++ })
        streams.closeAll()
        assertEquals(1, closed)
        streams.closeAll()
        assertEquals(1, closed)
    }

    @Test
    fun invocationContextFinishOnceGuaranteesSingleTerminalState() {
        var calls = 0
        val ctx = InvocationContext(1L, 10L) { _, _ -> calls++ }
        ctx.attempted = true
        ctx.finishOnce(JsonObject(emptyMap()), sent = false, state = "attempted_unknown")
        ctx.finishOnce(JsonObject(emptyMap()), sent = true, state = "completed_queued")
        assertEquals(1, calls)
        assertEquals("attempted_unknown", ctx.terminalState)
    }

    @Test
    fun preopenQueuePreservesFifoOrderDuringDrainAndBoundsMemory() {
        val status = CompletableDeferred<Int>()
        val q = PreopenQueue(status, maxFrames = 4, maxBytes = 1024)
        fun bodyFrame(s: String) = MuseServiceFrame(
            1L, MuseServiceFrame.Payload.Body(MuseBodyChunk(s.encodeToByteArray(), false))
        )
        q.deliver(bodyFrame("part1"))
        q.deliver(bodyFrame("part2"))
        val delivered = mutableListOf<String>()
        var injected = false
        val ok = q.attach({ frame ->
            val txt = (frame.payload as MuseServiceFrame.Payload.Body).chunk.data.decodeToString()
            delivered += txt
            if (!injected) {
                injected = true
                // Arriving concurrently while draining: must NOT overtake part2!
                q.deliver(bodyFrame("part3"))
            }
        })
        assertTrue(ok)
        assertEquals(listOf("part1", "part2", "part3"), delivered)

        // Overflow closes preopen cleanly.
        val status2 = CompletableDeferred<Int>()
        var overflowCalled = false
        val q2 = PreopenQueue(status2, onOverflow = { overflowCalled = true }, maxFrames = 2, maxBytes = 256)
        q2.deliver(bodyFrame("a"))
        q2.deliver(bodyFrame("b"))
        q2.deliver(bodyFrame("c"))
        assertTrue(overflowCalled)
        assertTrue(q2.overflowed)
        assertFalse(q2.isOpen)
    }

    @Test
    fun textInsertCommittedRejectsUnchangedFieldContainingSubstring() {
        val before = TextField("星空", 2, 2, password = false, ref = "n1")
        val edit = TextInsert.apply(before, "星空", clear = false)
        // IME returned true without modifying field: old contains("星空") would falsely pass!
        val unchanged = before.copy()
        assertFalse(TextInsert.committed(TypeMethod.IME, edit, "星空", unchanged, before = before, clear = false, exactWhole = false))
        assertFalse(TextInsert.committed(TypeMethod.PASTE, edit, "星空", unchanged, before = before, clear = false, exactWhole = true))
        // Exact full match on search box succeeds.
        val exactSearch = TextInsert.Edit("星际穿越", 4)
        assertTrue(TextInsert.committed(TypeMethod.IME, exactSearch, "星际穿越", TextField("星际穿越", 4, 4, false, "n1"), before = before, clear = true, exactWhole = true))
    }

    @Test
    fun collectionProgressFlagsZeroCollectedWhenIntentActiveButIgnoresOrdinalLookup() {
        val collect = CollectionProgress()
        collect.goal("请帮我收集豆瓣前10部高分电影")
        assertEquals(10, collect.target)
        assertTrue(collect.hasCollectionIntent)
        assertTrue(collect.isMissing(), "0 collected MUST still be missing")

        val ordinal = CollectionProgress()
        ordinal.goal("请打开第10项看看详情")
        assertNull(ordinal.target)
        assertFalse(ordinal.hasCollectionIntent)
        assertFalse(ordinal.isMissing())
    }

    @Test
    fun taskStateMachineEmitsSingleTerminalAndFastClosesOnlyWithEvidence() {
        val sm = TaskStateMachine()
        sm.startTask(1L, 0L)
        sm.onReply(1L, 500L, waitingUser = false)
        assertNotEquals(TaskStateMachine.State.CONFIRMED_DONE, sm.snapshot().state)

        sm.onToolStarted(600L, isJob = true)
        sm.onToolFinished(900L, ok = true, producedEvidence = true)
        sm.onDialogueDone(1L, explicitComplete = true, quietTurn = false, waitingUser = false)
        val fast = sm.evaluateClose(
            nowMs = 1500L, readOnly = false, verified = true,
            evidenceComplete = true, hasMissingGoals = false, waitingUser = false, lastToolOk = true,
        )
        assertNotNull(fast)
        assertEquals(TaskStateMachine.State.CONFIRMED_DONE, fast.state)
        assertTrue(sm.commitTerminal(fast.state, fast.reason))
        assertFalse(sm.commitTerminal(TaskStateMachine.State.PARTIAL, "PARTIAL"))

        // Missing goals never fabricate DONE even after deadline.
        val sm2 = TaskStateMachine()
        sm2.startTask(2L, 0L)
        sm2.onToolStarted(100L, isJob = true)
        sm2.onToolFinished(400L, ok = true, producedEvidence = false)
        sm2.onDialogueDone(2L, explicitComplete = false, quietTurn = true, waitingUser = false)
        val late = sm2.evaluateClose(
            nowMs = 15_000L, readOnly = false, verified = true,
            evidenceComplete = false, hasMissingGoals = true, waitingUser = false, lastToolOk = true,
        )
        assertNotNull(late)
        assertEquals(TaskStateMachine.State.PARTIAL, late.state)
    }

    @Test
    fun notePersistenceSeparatesDraftFromPersistedAndSupportsSingleLine() {
        val np = NotePersistence()
        assertTrue(np.isNoteApp("com.miui.notes"))
        np.recordDraft("com.miui.notes", "明天买牛奶", nowMs = 1000L)
        assertEquals(NotePersistence.Stage.DRAFT_EDITED, np.stage)

        // Still inside editor -> MUST NOT be persisted!
        val editingSnap = ScreenSnapshot(
            width = 360.0, height = 800.0, packageName = "com.miui.notes",
            items = listOf(ScreenItem("明天买牛奶", 10.0, 100.0, 350.0, 200.0, editable = true, focused = true, app = "com.miui.notes")),
        )
        assertEquals(NotePersistence.Stage.DRAFT_EDITED, np.verifyScreen(editingSnap, 2000L, null))

        // After clicking save & viewing non-editable persisted content -> PERSISTED!
        np.recordSubmitAction("com.miui.notes", "保存", 2500L)
        assertEquals(NotePersistence.Stage.SUBMITTED, np.stage)
        val savedSnap = ScreenSnapshot(
            width = 360.0, height = 800.0, packageName = "com.miui.notes",
            items = listOf(ScreenItem("明天买牛奶", 10.0, 100.0, 350.0, 200.0, editable = false, app = "com.miui.notes")),
        )
        assertEquals(NotePersistence.Stage.PERSISTED, np.verifyScreen(savedSnap, 3000L, null))

        // Title-only match without body MUST NOT mark persisted.
        val np2 = NotePersistence()
        np2.recordDraft("com.miui.notes", "电影笔记", nowMs = 1000L, isTitleField = true)
        np2.recordDraft("com.miui.notes", "星际穿越导演诺兰评分9.4", nowMs = 1200L, isTitleField = false)
        val titleOnlySnap = ScreenSnapshot(
            width = 360.0, height = 800.0, packageName = "com.miui.notes",
            items = listOf(ScreenItem("电影笔记", 10.0, 100.0, 350.0, 140.0, editable = false, app = "com.miui.notes")),
        )
        assertNotEquals(NotePersistence.Stage.PERSISTED, np2.verifyScreen(titleOnlySnap, 2000L, null))
    }

    @Test
    fun pageQueriesOverlapNeverDropsUnknownNewLeadingCard() {
        val old = listOf("A", "B", "C")
        val nextWithNewFirst = listOf("X", "B", "C", "D")
        // Legacy overlap() must NOT return 3 (which would drop X)!
        assertNull(PageQueries.overlap(old, nextWithNewFirst))
        val analyzed = PageQueries.analyzeOverlap(old, nextWithNewFirst)
        assertNotNull(analyzed)
        assertEquals(1, analyzed.unknownPrefix)
        assertEquals(2, analyzed.matched)
        assertTrue(analyzed.uncertain)

        // Proven sticky header [H,A,B] -> [H,B,C] still cleanly skips sticky H + matched B.
        val stickyOld = listOf("H", "A", "B")
        val stickyNext = listOf("H", "A", "B", "C")
        val stickyRes = PageQueries.analyzeOverlap(stickyOld, stickyNext)
        assertNotNull(stickyRes)
        assertEquals(0, stickyRes.unknownPrefix)
        assertFalse(stickyRes.uncertain)
    }

    @Test
    fun confirmSnapshotDetectsAmountDriftButIgnoresBenignTimerTick() {
        val btn = ScreenItem("提交订单", 100.0, 700.0, 260.0, 760.0, clickable = true, app = "com.shop", windowId = 5)
        val snap1 = ScreenSnapshot(
            360.0, 800.0, packageName = "com.shop", activeWindow = 5,
            items = listOf(
                ScreenItem("实付金额 ¥99.00", 20.0, 200.0, 300.0, 240.0, app = "com.shop", windowId = 5),
                ScreenItem("剩余 14:59", 20.0, 260.0, 200.0, 290.0, app = "com.shop", windowId = 5),
                btn,
            ),
        )
        val before = ConfirmSnapshot.extract(snap1, btn, 5)
        // Benign countdown change only -> OK.
        val snapTimerTick = snap1.copy(items = listOf(
            ScreenItem("实付金额 ¥99.00", 20.0, 200.0, 300.0, 240.0, app = "com.shop", windowId = 5),
            ScreenItem("剩余 14:58", 20.0, 260.0, 200.0, 290.0, app = "com.shop", windowId = 5),
            btn,
        ))
        assertNull(ConfirmSnapshot.verifyUnchanged(before, snapTimerTick, 5))

        // Amount changed while button stayed identical -> MUST abort!
        val snapAmountChanged = snap1.copy(items = listOf(
            ScreenItem("实付金额 ¥999.00", 20.0, 200.0, 300.0, 240.0, app = "com.shop", windowId = 5),
            ScreenItem("剩余 14:58", 20.0, 260.0, 200.0, 290.0, app = "com.shop", windowId = 5),
            btn,
        ))
        assertEquals("business_content_changed", ConfirmSnapshot.verifyUnchanged(before, snapAmountChanged, 5))
    }

    @Test
    fun batchAdviceExtractsBareQueryRejectsNegationAndPreservesSlotOnContinue() {
        val ba = BatchAdvice()
        assertTrue(ba.goal("帮我搜索星空"))
        assertEquals("星空", ba.currentQuery())

        // Follow-up clarification without new search verb preserves existing query!
        ba.goal("预算500以内，高分优先", continuing = true)
        assertEquals("星空", ba.currentQuery())

        // Negation & multi-target must NOT fabricate a query.
        assertFalse(ba.goal("不要搜索星空"))
        assertNull(ba.currentQuery())

        ba.goal("搜索星空以及星际穿越")
        assertNull(ba.currentQuery())
    }

    @Test
    fun searchProbeRecoveryOnlyRestoresTransitionNotTimeoutOrTouch() {
        val okProbe = SearchProbeResult(null, stable = true, focusedReady = true, sameWindowSafe = true, ownerTouched = false)
        assertTrue(ActionRecovery.resolveSettledAfterProbe(false, "loading", okProbe, false, null))
        assertFalse(ActionRecovery.resolveSettledAfterProbe(false, "timeout", okProbe, false, null))
        assertFalse(ActionRecovery.resolveSettledAfterProbe(false, "loading", okProbe, ownerTouchChanged = true, null))
    }

    @Test
    fun planSearchRestoresCheckpointContextForReadOnlyResume() {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply { pkg = "com.douban.frodo" }
        val win = phone.windowId()
        val ps = PlanSearch(phone, clock, TextTyper(phone, clock))
        ps.restoreContext(SearchCheckpoint("com.douban.frodo", "星空"))

        // History page must be rejected even when "星空" appears.
        val historyPage = ScreenSnapshot(
            360.0, 800.0, packageName = "com.douban.frodo", activeWindow = win,
            items = listOf(
                ScreenItem("搜索历史", 10.0, 120.0, 200.0, 150.0, app = "com.douban.frodo", windowId = win),
                ScreenItem("星空", 10.0, 180.0, 200.0, 220.0, clickable = true, app = "com.douban.frodo", windowId = win),
            ),
        )
        assertEquals(false, ps.result(historyPage, listOf("星空")))

        // Genuine result row succeeds.
        val resultPage = ScreenSnapshot(
            360.0, 800.0, packageName = "com.douban.frodo", activeWindow = win,
            items = listOf(
                ScreenItem("星空 (2011)", 10.0, 220.0, 320.0, 280.0, clickable = true, app = "com.douban.frodo", windowId = win),
            ),
        )
        assertEquals(true, ps.result(resultPage, listOf("星空")))
    }
}
