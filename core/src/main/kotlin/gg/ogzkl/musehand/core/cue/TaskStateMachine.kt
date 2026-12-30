// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.cue

/**
 * Unified per-task state machine decoupling dialogue reply state from device task state (#09)
 * and merging task finish timing into one evidence-driven timeline (#11).
 *
 * Invariants:
 * - Events for a task are serialized under one lock.
 * - Chat ACK / reply alone never promotes a task to CONFIRMED_DONE.
 * - Regardless of arrival order (reply, tool start/end, pause, complete), each task emits at most
 *   one business terminal state.
 */
class TaskStateMachine {
    enum class State {
        IDLE,
        WAITING_REPLY,
        EXECUTING,
        WAITING_USER,
        VERIFYING,
        CONFIRMED_DONE,
        PARTIAL,
        UNVERIFIED,
        FAILED,
        INTERRUPTED,
    }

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
    )

    data class Decision(
        val state: State,
        val reason: String,
        val shouldFinishNow: Boolean,
    )

    private val lock = Any()
    private var taskId: Long = 0L
    private var state: State = State.IDLE
    private var dialogueDone = false
    private var replyCount = 0
    private var activeTools = 0
    private var hasDeviceWork = false
    private var lastToolAtMs = 0L
    private var lastEvidenceAtMs = 0L
    private var lastReplyAtMs = 0L
    private var explicitComplete = false
    private var quietTurn = false
    private var terminalEmitted = false
    private var terminalReason: String? = null

    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            taskId, state, dialogueDone, replyCount, activeTools, hasDeviceWork,
            lastToolAtMs, lastEvidenceAtMs, lastReplyAtMs, explicitComplete, quietTurn, terminalReason,
        )
    }

    fun startTask(id: Long, nowMs: Long): Snapshot = synchronized(lock) {
        taskId = id
        state = State.WAITING_REPLY
        dialogueDone = false
        replyCount = 0
        activeTools = 0
        hasDeviceWork = false
        lastToolAtMs = 0L
        lastEvidenceAtMs = 0L
        lastReplyAtMs = 0L
        explicitComplete = false
        quietTurn = false
        terminalEmitted = false
        terminalReason = null
        snapshot()
    }

    fun onReply(id: Long, nowMs: Long, waitingUser: Boolean): Snapshot = synchronized(lock) {
        if (id != taskId || terminalEmitted) return@synchronized snapshot()
        replyCount++
        lastReplyAtMs = nowMs
        if (waitingUser && activeTools == 0) {
            state = State.WAITING_USER
        } else if (!hasDeviceWork && activeTools == 0) {
            state = State.WAITING_REPLY
        }
        snapshot()
    }

    fun onDialogueDone(id: Long, explicitComplete: Boolean, quietTurn: Boolean, waitingUser: Boolean): Snapshot = synchronized(lock) {
        if (id != taskId || terminalEmitted) return@synchronized snapshot()
        dialogueDone = true
        this.explicitComplete = this.explicitComplete || explicitComplete
        this.quietTurn = this.quietTurn || quietTurn
        if (waitingUser && activeTools == 0) {
            state = State.WAITING_USER
        } else if (hasDeviceWork && activeTools == 0) {
            state = State.VERIFYING
        }
        snapshot()
    }

    fun onToolStarted(nowMs: Long, isJob: Boolean): Snapshot = synchronized(lock) {
        if (terminalEmitted) return@synchronized snapshot()
        activeTools++
        if (isJob) hasDeviceWork = true
        lastToolAtMs = nowMs
        explicitComplete = false
        quietTurn = false
        state = State.EXECUTING
        snapshot()
    }

    fun onToolFinished(nowMs: Long, ok: Boolean, producedEvidence: Boolean): Snapshot = synchronized(lock) {
        if (terminalEmitted) return@synchronized snapshot()
        activeTools = (activeTools - 1).coerceAtLeast(0)
        lastToolAtMs = nowMs
        if (ok && producedEvidence) lastEvidenceAtMs = nowMs
        state = if (activeTools > 0) State.EXECUTING else State.VERIFYING
        snapshot()
    }

    fun onEvidence(nowMs: Long): Snapshot = synchronized(lock) {
        if (!terminalEmitted) lastEvidenceAtMs = maxOf(lastEvidenceAtMs, nowMs)
        snapshot()
    }

    /**
     * Evaluates the unified evidence timeline (#11):
     * - Fast close (0.5s on explicit complete, 1.2–1.8s on quiet turn) ONLY when evidence confirms
     *   completion and no goals are missing.
     * - Never upgrades missing-evidence or unverified tasks to CONFIRMED_DONE just because a timer expired.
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
    ): Decision? = synchronized(lock) {
        if (terminalEmitted || activeTools > 0 || !hasDeviceWork) return@synchronized null
        if (waitingUser && dialogueDone) {
            return@synchronized Decision(State.WAITING_USER, "WAITING_INPUT", true)
        }
        val anchor = maxOf(lastToolAtMs, lastEvidenceAtMs)
        val sinceAnchor = (nowMs - anchor).coerceAtLeast(0L)
        val sinceReply = if (lastReplyAtMs > 0L) (nowMs - lastReplyAtMs).coerceAtLeast(0L) else Long.MAX_VALUE

        // Fast evidence-backed completion path (0.5s - 1.8s).
        if (lastToolOk && verified && !hasMissingGoals && (evidenceComplete || readOnly)) {
            if (explicitComplete && sinceAnchor >= FAST_COMPLETE_MS) {
                return@synchronized Decision(State.CONFIRMED_DONE, "DONE", true)
            }
            val quietWindow = if (evidenceComplete) FAST_QUIET_MS else if (readOnly) READ_ONLY_QUIET_MS else VERIFIED_QUIET_MS
            if (quietTurn && sinceAnchor >= quietWindow && (lastReplyAtMs == 0L || sinceReply >= REPLY_GRACE_MS)) {
                return@synchronized Decision(State.CONFIRMED_DONE, "DONE", true)
            }
        }

        // Wait up to softDeadline when dialogue is still active or goals are missing.
        if (hasMissingGoals && sinceAnchor < softDeadlineMs && !explicitComplete) return@synchronized null
        if (!dialogueDone && sinceAnchor < hardCapMs) return@synchronized null
        if (dialogueDone && sinceAnchor < softDeadlineMs && !explicitComplete) return@synchronized null

        // Time budget exhausted: resolve honestly based on evidence (never fabricate DONE).
        val targetState = when {
            !lastToolOk -> State.FAILED
            hasMissingGoals -> State.PARTIAL
            !verified -> State.UNVERIFIED
            else -> State.CONFIRMED_DONE
        }
        val reason = when (targetState) {
            State.CONFIRMED_DONE -> "DONE"
            State.PARTIAL -> "PARTIAL"
            State.UNVERIFIED -> "UNVERIFIED"
            else -> "FAILED"
        }
        Decision(targetState, reason, true)
    }

    /** Records the single terminal business state for the active task; returns false if already emitted. */
    fun commitTerminal(nextState: State, reason: String): Boolean = synchronized(lock) {
        if (terminalEmitted) return@synchronized false
        terminalEmitted = true
        state = nextState
        terminalReason = reason
        activeTools = 0
        true
    }

    fun reset(): Unit = synchronized(lock) {
        state = State.IDLE
        activeTools = 0
        hasDeviceWork = false
        terminalEmitted = false
        terminalReason = null
    }

    companion object {
        const val FAST_COMPLETE_MS = 500L
        const val FAST_QUIET_MS = 1_200L
        const val READ_ONLY_QUIET_MS = 1_500L
        const val VERIFIED_QUIET_MS = 1_800L
        const val REPLY_GRACE_MS = 600L
        const val SOFT_DEADLINE_MS = 6_000L
        const val HARD_CAP_MS = 12_000L
    }
}
