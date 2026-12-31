// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.cue

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TaskStateMachineTrackATest {

    @Test
    fun startTurnReusesTaskIdRotatesTurnIdAndRejectsStaleTurnEvents() {
        val sm = TaskStateMachine()
        sm.startTask(id = 10L, nowMs = 100L, turnId = 1L)
        sm.onToolStarted(120L, isJob = true)
        sm.onToolFinished(150L, ok = true, producedEvidence = false)
        sm.onReply(10L, 200L, waitingUser = true, turnId = 1L)
        sm.onDialogueDone(10L, explicitComplete = true, quietTurn = true, waitingUser = true, turnId = 1L, subscriptionCapped = true)

        val waitDecision = sm.evaluateClose(
            nowMs = 300L, readOnly = false, verified = false, evidenceComplete = false,
            hasMissingGoals = true, waitingUser = true, lastToolOk = true,
        )
        assertNotNull(waitDecision)
        assertEquals(TaskStateMachine.State.WAITING_USER, waitDecision.state)
        assertFalse(waitDecision.isTerminal)
        assertFalse(sm.commitTerminal(TaskStateMachine.State.WAITING_USER, "WAITING_INPUT"))

        // Continue same task with fresh turnId=2: clears stale dialogue flags.
        val resumed = sm.startTurn(taskId = 10L, turnId = 2L, nowMs = 400L)
        assertEquals(10L, resumed.taskId)
        assertEquals(2L, resumed.turnId)
        assertFalse(resumed.dialogueDone)
        assertFalse(resumed.explicitComplete)
        assertFalse(resumed.quietTurn)
        assertFalse(resumed.subscriptionCapped)

        // Late reply / dialogueDone from stale turnId=1 must be ignored.
        val afterStaleReply = sm.onReply(10L, 450L, waitingUser = true, turnId = 1L)
        assertEquals(1, afterStaleReply.replyCount)
        val afterStaleDone = sm.onDialogueDone(10L, explicitComplete = true, quietTurn = true, waitingUser = false, turnId = 1L)
        assertFalse(afterStaleDone.dialogueDone)
        assertFalse(afterStaleDone.explicitComplete)

        // Current turnId=2 events apply and commit cleanly.
        sm.onEvidence(500L)
        sm.onDialogueDone(10L, explicitComplete = true, quietTurn = false, waitingUser = false, turnId = 2L)
        val done = sm.evaluateClose(
            nowMs = 1_100L, readOnly = false, verified = true, evidenceComplete = true,
            hasMissingGoals = false, waitingUser = false, lastToolOk = true,
        )
        assertNotNull(done)
        assertEquals(TaskStateMachine.State.CONFIRMED_DONE, done.state)
        assertTrue(done.isTerminal)
        assertTrue(sm.commitTerminal(done.state, done.reason))
        assertFalse(sm.commitTerminal(TaskStateMachine.State.FAILED, "FAILED"))
    }

    @Test
    fun pairedCallsBlockCloseWhileQueuedExecutingOrAwaitingReply() {
        val sm = TaskStateMachine()
        sm.startTask(id = 20L, nowMs = 0L, turnId = 1L)
        sm.onCallQueued("inv-1", 100L, isJob = true)
        assertEquals(1, sm.snapshot().activeTools)
        assertNull(sm.evaluateClose(10_000L, false, true, true, false, false, true))

        sm.onCallExecuting("inv-1", 120L, isJob = true)
        sm.onCallExecuting("inv-screen", 130L, isJob = false)
        assertEquals(2, sm.snapshot().activeTools)

        sm.onCallExecuted("inv-screen", 140L, ok = true, producedEvidence = false, awaitReply = false)
        assertEquals(1, sm.snapshot().activeTools)

        // Executed but still awaiting reply wire settlement -> evaluateClose must remain null.
        sm.onCallExecuted("inv-1", 200L, ok = true, producedEvidence = true, awaitReply = true)
        assertEquals(1, sm.snapshot().activeTools)
        sm.onDialogueDone(20L, explicitComplete = true, quietTurn = false, waitingUser = false, turnId = 1L)
        assertNull(sm.evaluateClose(2_000L, false, true, true, false, false, true))

        // Reply settled cleanly -> now eligible to close; duplicate settlement is idempotent.
        sm.onCallReplySettled("inv-1", 250L, replyQueued = true)
        sm.onCallReplySettled("inv-1", 260L, replyQueued = true)
        assertEquals(0, sm.snapshot().activeTools)
        val decision = sm.evaluateClose(1_000L, false, true, true, false, false, true)
        assertNotNull(decision)
        assertEquals(TaskStateMachine.State.CONFIRMED_DONE, decision.state)
    }

    @Test
    fun deadlineFallbackNeverFabricatesDoneOnIncompleteEvidenceConflictOrLostReply() {
        // 1. Modeled goals without complete evidence -> UNVERIFIED
        val smIncomplete = TaskStateMachine().apply {
            startTask(31L, 0L)
            onCallExecuting("c1", 100L, isJob = true)
            onCallExecuted("c1", 200L, ok = true, producedEvidence = false)
            onDialogueDone(31L, explicitComplete = false, quietTurn = true, waitingUser = false)
        }
        val d1 = smIncomplete.evaluateClose(
            nowMs = 20_000L, readOnly = false, verified = true, evidenceComplete = false,
            hasMissingGoals = false, waitingUser = false, lastToolOk = true, hasModeledGoals = true,
        )
        assertEquals(TaskStateMachine.State.UNVERIFIED, d1?.state)

        // 2. Lost reply -> UNVERIFIED even when verified=true & evidenceComplete=true
        val smLost = TaskStateMachine().apply {
            startTask(32L, 0L)
            onCallExecuting("c2", 100L, isJob = true)
            onCallExecuted("c2", 200L, ok = true, producedEvidence = true, awaitReply = true)
            onCallReplySettled("c2", 250L, replyQueued = false)
            onDialogueDone(32L, explicitComplete = true, quietTurn = false, waitingUser = false)
        }
        val d2 = smLost.evaluateClose(
            nowMs = 20_000L, readOnly = false, verified = true, evidenceComplete = true,
            hasMissingGoals = false, waitingUser = false, lastToolOk = true,
        )
        assertEquals(TaskStateMachine.State.UNVERIFIED, d2?.state)

        // 3. Conflicted evidence -> UNVERIFIED
        val smConflict = TaskStateMachine().apply {
            startTask(33L, 0L)
            onToolStarted(100L, isJob = true)
            onToolFinished(200L, ok = true, producedEvidence = true)
            onDialogueDone(33L, explicitComplete = true, quietTurn = false, waitingUser = false)
        }
        val d3 = smConflict.evaluateClose(
            nowMs = 20_000L, readOnly = false, verified = true, evidenceComplete = true,
            hasMissingGoals = false, waitingUser = false, lastToolOk = true, hasConflictedOrUnknown = true,
        )
        assertEquals(TaskStateMachine.State.UNVERIFIED, d3?.state)
    }

    @Test
    fun workCueStrictReadOnlyRequiresVerifiedAndGoalLedgerSeparatesPersistedProof() {
        val cue = WorkCue().apply { begin(0.0); end(1.0, true); replied(2.0, "ok") }
        // Under strictVerified=true, unverified read-only turn must NOT fast-close.
        assertNull(
            cue.finishTurn(
                time = 3.0, active = 0, phase = TalkPhase.IDLE, sending = false,
                complete = true, quietTurn = false, readOnly = true, verified = false,
                evidenceComplete = false, strictVerified = true,
            )
        )
        assertNotNull(
            cue.finishTurn(
                time = 3.0, active = 0, phase = TalkPhase.IDLE, sending = false,
                complete = true, quietTurn = false, readOnly = true, verified = true,
                evidenceComplete = false, strictVerified = true,
            )
        )

        val ledger = GoalEvidenceLedger()
        // Empty ledger (no modeled goals) MUST NOT report complete.
        assertFalse(ledger.hasModeledGoals())
        assertFalse(ledger.isComplete())

        ledger.require("note", setOf(FactKind.PERSISTED))
        assertTrue(ledger.hasModeledGoals())
        assertFalse(ledger.recordFact("note", FactKind.PAGE_OPENED, 100L))
        assertFalse(ledger.recordFact("note", FactKind.INPUT_VERIFIED, 150L))
        assertEquals(GoalStatus.REQUIRED, ledger.statusOf("note"))
        assertFalse(ledger.isComplete())

        assertTrue(ledger.recordFact("note", FactKind.PERSISTED, 200L))
        assertEquals(GoalStatus.VERIFIED, ledger.statusOf("note"))
        assertTrue(ledger.isComplete())

        // Conflict cannot be erased by later normal fact.
        ledger.markConflict("note", 250L, "mismatch")
        assertFalse(ledger.recordFact("note", FactKind.PERSISTED, 300L))
        assertTrue(ledger.hasConflictedOrUnknown())
        assertFalse(ledger.isComplete())
    }
}
