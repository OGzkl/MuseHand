// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.cue

/**
 * Unified per-task state machine decoupling dialogue reply state from device task state (#01-#04).
 *
 * Invariants:
 * - Events for a task are serialized under one lock.
 * - Active tool calls are tracked per unique callKey (no bare integer drift).
 * - Stale turn replies / completions cannot overwrite a newer turn of the same task.
 * - WAITING_USER is resumable (isTerminal = false) and rejected by [commitTerminal].
 * - Each task emits at most one business terminal state via [commitTerminal].
 */
class TaskStateMachine {
    enum class State {
        IDLE, WAITING_REPLY, EXECUTING, WAITING_USER, VERIFYING,
        CONFIRMED_DONE, PARTIAL, UNVERIFIED, FAILED, INTERRUPTED,
    }

    enum class CallPhase { QUEUED, EXECUTING, AWAITING_REPLY }

    data class CallTrack(
        val callKey: String,
        val isJob: Boolean,
        var phase: CallPhase,
        val startedAtMs: Long,
        var executedAtMs: Long = 0L,
        var ok: Boolean = false,
        var producedEvidence: Boolean = false,
        var attemptedUnknown: Boolean = false,
    )

    data class Snapshot(
        val taskId: Long,
        val state: State,
        val dialogueDone: Boolean,
        val replyCount: Int,
        val activeTools: Int,
        val hasDeviceWork: Boolean,
        val lastToolAtMs: Long,
        val lastEvidenceAtMs: Long,
        val lastReplyAtMs: Long,
        val explicitComplete: Boolean,
        val quietTurn: Boolean,
        val terminalReason: String?,
        val turnId: Long = 0L,
        val subscriptionCapped: Boolean = false,
        val lostReplyCount: Int = 0,
    )

    data class Decision(
        val state: State,
        val reason: String,
        val shouldFinishNow: Boolean,
        val isTerminal: Boolean = state != State.WAITING_USER,
    )

    private val lock = Any()
    private var taskId: Long = 0L
    private var turnId: Long = 0L
    private var state: State = State.IDLE
    private var dialogueDone = false
    private var replyCount = 0
    private val calls = LinkedHashMap<String, CallTrack>()
    private val legacyStack = ArrayDeque<String>()
    private var legacySeq = 0L
    private var hasDeviceWork = false
    private var lastToolAtMs = 0L
    private var lastEvidenceAtMs = 0L
    private var lastReplyAtMs = 0L
    private var explicitComplete = false
    private var quietTurn = false
    private var subscriptionCapped = false
    private var lostReplyCount = 0
    private val unknownCalls = mutableSetOf<String>()
    private val resolvedEarly = mutableSetOf<String>()
    fun resolveWrite(key: String) = synchronized(lock) {
        unknownCalls.remove(key)
        if (key in calls) resolvedEarly.add(key)
    }
    private var terminalEmitted = false
    private var terminalReason: String? = null

    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            taskId, state, dialogueDone, replyCount, calls.size, hasDeviceWork,
            lastToolAtMs, lastEvidenceAtMs, lastReplyAtMs, explicitComplete, quietTurn,
            terminalReason, turnId, subscriptionCapped, lostReplyCount,
        )
    }

    fun startTask(id: Long, nowMs: Long, turnId: Long = 1L): Snapshot = synchronized(lock) {
        taskId = id; this.turnId = turnId; state = State.WAITING_REPLY
        dialogueDone = false; replyCount = 0; calls.clear(); legacyStack.clear()
        hasDeviceWork = false; lastToolAtMs = 0L; lastEvidenceAtMs = 0L; lastReplyAtMs = 0L
        explicitComplete = false; quietTurn = false; subscriptionCapped = false
        lostReplyCount = 0; unknownCalls.clear(); resolvedEarly.clear(); terminalEmitted = false; terminalReason = null
        snapshot()
    }

    /** Continues the same [taskId] with a fresh [turnId], clearing stale turn flags (#01). */
    fun startTurn(taskId: Long, turnId: Long, nowMs: Long): Snapshot = synchronized(lock) {
        if (this.taskId != taskId || terminalEmitted) return@synchronized startTask(taskId, nowMs, turnId)
        this.turnId = turnId
        // No wire callback of the previous turn can settle a call in this turn.
        calls.clear()
        legacyStack.clear()
        lastToolAtMs = 0L
        lastReplyAtMs = 0L
        state = State.WAITING_REPLY
        dialogueDone = false; explicitComplete = false; quietTurn = false; subscriptionCapped = false
        snapshot()
    }

    fun onReply(id: Long, nowMs: Long, waitingUser: Boolean, turnId: Long = 0L): Snapshot = synchronized(lock) {
        if (id != taskId || terminalEmitted || isStaleTurn(turnId)) return@synchronized snapshot()
        replyCount++; lastReplyAtMs = nowMs
        if (waitingUser && calls.isEmpty()) state = State.WAITING_USER
        else if (!hasDeviceWork && calls.isEmpty()) state = State.WAITING_REPLY
        snapshot()
    }

    fun onDialogueDone(
        id: Long,
        explicitComplete: Boolean,
        quietTurn: Boolean,
        waitingUser: Boolean,
        turnId: Long = 0L,
        subscriptionCapped: Boolean = false,
    ): Snapshot = synchronized(lock) {
        if (id != taskId || terminalEmitted || isStaleTurn(turnId)) return@synchronized snapshot()
        dialogueDone = true
        this.explicitComplete = this.explicitComplete || explicitComplete
        this.quietTurn = this.quietTurn || quietTurn
        this.subscriptionCapped = this.subscriptionCapped || subscriptionCapped
        if (waitingUser && calls.isEmpty()) state = State.WAITING_USER
        else if (hasDeviceWork && calls.isEmpty()) state = State.VERIFYING
        snapshot()
    }

    fun onCallQueued(callKey: String, nowMs: Long, isJob: Boolean): Snapshot = synchronized(lock) {
        if (terminalEmitted) return@synchronized snapshot()
        calls.putIfAbsent(callKey, CallTrack(callKey, isJob, CallPhase.QUEUED, nowMs))
        if (isJob) hasDeviceWork = true
        lastToolAtMs = maxOf(lastToolAtMs, nowMs); explicitComplete = false; quietTurn = false
        state = State.EXECUTING
        snapshot()
    }

    fun onCallExecuting(callKey: String, nowMs: Long, isJob: Boolean): Snapshot = synchronized(lock) {
        if (terminalEmitted) return@synchronized snapshot()
        val existing = calls[callKey]
        if (existing != null) existing.phase = CallPhase.EXECUTING
        else calls[callKey] = CallTrack(callKey, isJob, CallPhase.EXECUTING, nowMs)
        if (isJob) hasDeviceWork = true
        lastToolAtMs = maxOf(lastToolAtMs, nowMs); explicitComplete = false; quietTurn = false
        state = State.EXECUTING
        snapshot()
    }

    fun onCallExecuted(
        callKey: String,
        nowMs: Long,
        ok: Boolean,
        producedEvidence: Boolean,
        awaitReply: Boolean = false,
    ): Snapshot = synchronized(lock) {
        if (terminalEmitted) return@synchronized snapshot()
        val track = calls[callKey] ?: return@synchronized snapshot()
        lastToolAtMs = maxOf(lastToolAtMs, nowMs)
        if (ok && producedEvidence) lastEvidenceAtMs = maxOf(lastEvidenceAtMs, nowMs)
        track.executedAtMs = nowMs
        track.ok = ok
        track.producedEvidence = producedEvidence
        if (awaitReply) track.phase = CallPhase.AWAITING_REPLY else calls.remove(callKey)
        state = if (calls.isNotEmpty()) State.EXECUTING else if (hasDeviceWork) State.VERIFYING else state
        snapshot()
    }

    fun onCallReplySettled(
        callKey: String,
        nowMs: Long,
        replyQueued: Boolean,
        attemptedUnknown: Boolean = false,
    ): Snapshot = synchronized(lock) {
        if (terminalEmitted) return@synchronized snapshot()
        calls.remove(callKey) ?: return@synchronized snapshot()
        if (!replyQueued) lostReplyCount++
        if (!resolvedEarly.remove(callKey) && attemptedUnknown) unknownCalls.add(callKey)
        lastToolAtMs = maxOf(lastToolAtMs, nowMs)
        state = if (calls.isNotEmpty()) State.EXECUTING else if (hasDeviceWork) State.VERIFYING else state
        snapshot()
    }

    /** Backwards-compatible wrapper mapped onto [onCallExecuting]. */
    fun onToolStarted(nowMs: Long, isJob: Boolean): Snapshot = synchronized(lock) {
        val key = "legacy-${++legacySeq}"; legacyStack.addLast(key)
        onCallExecuting(key, nowMs, isJob)
    }

    /** Backwards-compatible wrapper mapped onto [onCallExecuted]. */
    fun onToolFinished(nowMs: Long, ok: Boolean, producedEvidence: Boolean): Snapshot = synchronized(lock) {
        val key = legacyStack.removeLastOrNull() ?: "legacy-missing"
        onCallExecuted(key, nowMs, ok, producedEvidence, awaitReply = false)
    }

    fun onEvidence(nowMs: Long): Snapshot = synchronized(lock) {
        if (!terminalEmitted) lastEvidenceAtMs = maxOf(lastEvidenceAtMs, nowMs)
        snapshot()
    }

    fun activeCallKeys(): Set<String> = synchronized(lock) { calls.keys.toSet() }

    /**
     * Evaluates the unified evidence timeline (#03, #04):
     * - Returns null whenever any call (QUEUED, EXECUTING, or AWAITING_REPLY) is still pending.
     * - WAITING_USER returns a resumable non-terminal [Decision] (`isTerminal = false`).
     * - Fast close requires verified + complete evidence + no missing/conflicted/unknown goals + no lost reply.
     * - Deadline fallback never fabricates CONFIRMED_DONE when goals are missing, unverified,
     *   modeled-but-incomplete, conflicted/unknown, or replies were lost.
     */
    fun evaluateClose(
        nowMs: Long,
        readOnly: Boolean,
        verified: Boolean,
        evidenceComplete: Boolean,
        hasMissingGoals: Boolean,
        waitingUser: Boolean,
        lastToolOk: Boolean,
        softDeadlineMs: Long = SOFT_DEADLINE_MS,
        hardCapMs: Long = HARD_CAP_MS,
        hasModeledGoals: Boolean = evidenceComplete || hasMissingGoals,
        hasConflictedOrUnknown: Boolean = false,
        hasLostReply: Boolean = false,
        allowFastEvidenceClose: Boolean = true,
    ): Decision? = synchronized(lock) {
        if (terminalEmitted || calls.isNotEmpty() || !hasDeviceWork) return@synchronized null
        if (waitingUser && dialogueDone) {
            return@synchronized Decision(State.WAITING_USER, "WAITING_INPUT", shouldFinishNow = true, isTerminal = false)
        }
        val effectiveLostReply = hasLostReply || lostReplyCount > 0
        val effectiveConflicted = hasConflictedOrUnknown || unknownCalls.isNotEmpty()
        val anchor = maxOf(lastToolAtMs, lastEvidenceAtMs)
        val sinceAnchor = (nowMs - anchor).coerceAtLeast(0L)
        val sinceReply = if (lastReplyAtMs > 0L) (nowMs - lastReplyAtMs).coerceAtLeast(0L) else Long.MAX_VALUE

        val fastEvidenceEligible = evidenceComplete && allowFastEvidenceClose
        if (lastToolOk && verified && !hasMissingGoals && !effectiveConflicted && !effectiveLostReply &&
            (fastEvidenceEligible || (readOnly && !hasModeledGoals))
        ) {
            if (explicitComplete && sinceAnchor >= FAST_COMPLETE_MS) {
                return@synchronized Decision(State.CONFIRMED_DONE, "DONE", shouldFinishNow = true, isTerminal = true)
            }
            val quietWindow = when {
                evidenceComplete -> FAST_QUIET_MS
                readOnly -> READ_ONLY_QUIET_MS
                else -> VERIFIED_QUIET_MS
            }
            if (quietTurn && sinceAnchor >= quietWindow && (lastReplyAtMs == 0L || sinceReply >= REPLY_GRACE_MS)) {
                return@synchronized Decision(State.CONFIRMED_DONE, "DONE", shouldFinishNow = true, isTerminal = true)
            }
        }

        if (hasMissingGoals && sinceAnchor < softDeadlineMs && !explicitComplete) return@synchronized null
        if (!dialogueDone && sinceAnchor < hardCapMs) return@synchronized null
        if (dialogueDone && sinceAnchor < softDeadlineMs && !explicitComplete) return@synchronized null

        val targetState = when {
            !lastToolOk -> State.FAILED
            hasMissingGoals -> State.PARTIAL
            effectiveConflicted || effectiveLostReply -> State.UNVERIFIED
            !verified -> State.UNVERIFIED
            hasModeledGoals && !evidenceComplete -> State.UNVERIFIED
            else -> State.CONFIRMED_DONE
        }
        val reason = when (targetState) {
            State.CONFIRMED_DONE -> "DONE"
            State.PARTIAL -> "PARTIAL"
            State.UNVERIFIED -> "UNVERIFIED"
            else -> "FAILED"
        }
        Decision(targetState, reason, shouldFinishNow = true, isTerminal = true)
    }

    /** Records the single terminal business state for the active task; rejects WAITING_USER and duplicates. */
    fun commitTerminal(nextState: State, reason: String): Boolean = synchronized(lock) {
        if (nextState !in TERMINAL_STATES || terminalEmitted) return@synchronized false
        terminalEmitted = true; state = nextState; terminalReason = reason
        calls.clear(); legacyStack.clear()
        true
    }

    fun reset(): Unit = synchronized(lock) {
        startTask(0L, 0L, 0L)
        state = State.IDLE
    }

    private fun isStaleTurn(incomingTurnId: Long): Boolean =
        incomingTurnId != 0L && this.turnId != 0L && incomingTurnId != this.turnId

    companion object {
        const val FAST_COMPLETE_MS = 500L
        const val FAST_QUIET_MS = 1_200L
        const val READ_ONLY_QUIET_MS = 1_500L
        const val VERIFIED_QUIET_MS = 1_800L
        const val REPLY_GRACE_MS = 600L
        const val SOFT_DEADLINE_MS = 6_000L
        const val HARD_CAP_MS = 12_000L
        private val TERMINAL_STATES = setOf(
            State.CONFIRMED_DONE, State.PARTIAL, State.UNVERIFIED, State.FAILED, State.INTERRUPTED,
        )
    }
}
