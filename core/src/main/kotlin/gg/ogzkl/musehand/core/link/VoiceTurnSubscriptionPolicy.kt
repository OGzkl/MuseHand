// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

/** Explicit subscription need communicated from dialogue / task state into [VoiceTurn] (#27). */
enum class SubscriptionNeed {
    /** Plain chat with no pending device work: close promptly on the 1.2s short window. */
    NONE,
    /** First reply arrived, waiting for a delayed tool call (2-5s) before any invocation started. */
    PRE_TOOL_WAIT,
    /** Device tools are actively running or expected to continue: exempt from 60s reply timeout up to hard cap. */
    ACTIVE_WORK,
    /** Tools ran previously and modeled goal evidence is still incomplete. */
    PENDING_EVIDENCE,
}

/**
 * Pure decision policy governing how long `/chat/subscribe` stays open (#27).
 *
 * Key guarantees:
 * - Plain text chat (`NONE`) closes strictly on the 1.2s quiet window.
 * - `PRE_TOOL_WAIT` provides a bounded 8s grace window after the first reply without requiring `hadInvocations`.
 * - Active tool execution (`busy == true`) is NOT cut off by `REPLY_TIMEOUT_MS (60s)` up to `ACTIVE_WORK_HARD_CAP_MS (120s)`.
 * - Reaching the hard cap emits `subscription_cap_reached`.
 */
object VoiceTurnSubscriptionPolicy {
    const val REPLY_TIMEOUT_MS = 60_000L
    const val TEXT_ONLY_SETTLE_MS = 1_200L
    const val ACTION_REPLY_SETTLE_MS = 1_600L
    const val SETTLE_AFTER_REPLY_MS = 4_000L
    const val PRE_TOOL_GRACE_MS = 8_000L
    const val PENDING_GOAL_MS = 11_000L
    const val ACTIVE_WORK_HARD_CAP_MS = 120_000L
    const val DELTA_STALL_MS = 8_000L
    const val POLL_MS = 200L

    data class State(
        val beganMs: Long,
        val nowMs: Long,
        val lastReplyMs: Long?,
        val lastBusyMs: Long?,
        val replyCount: Int,
        val turnComplete: Boolean,
        val busy: Boolean,
        val hadInvocations: Boolean,
        val need: SubscriptionNeed,
        val finalObservation: Boolean = false,
        val streamingDeltaActive: Boolean = false,
        val lastDeltaMs: Long? = null,
    )

    sealed class Action {
        data class Wait(val waitMs: Long, val extended: Boolean = false) : Action()
        data class Stop(val reason: String, val capped: Boolean = false) : Action()
    }

    /** The task notification can outlive its last tool. Only live calls justify ACTIVE_WORK. */
    fun need(activeCalls: Int, started: Boolean, pendingIntent: Boolean, missingEvidence: Boolean): SubscriptionNeed = when {
        activeCalls > 0 -> SubscriptionNeed.ACTIVE_WORK
        !started && (pendingIntent || missingEvidence) -> SubscriptionNeed.PRE_TOOL_WAIT
        started && missingEvidence -> SubscriptionNeed.PENDING_EVIDENCE
        else -> SubscriptionNeed.NONE
    }

    fun evaluate(s: State): Action {
        val elapsedTotal = (s.nowMs - s.beganMs).coerceAtLeast(0L)
        if (elapsedTotal >= ACTIVE_WORK_HARD_CAP_MS) {
            return Action.Stop("subscription_cap_reached", capped = true)
        }

        // Active device tool invocation: never cut off by the 60s reply timeout while under hard cap.
        if (s.busy) {
            val leftToCap = (ACTIVE_WORK_HARD_CAP_MS - elapsedTotal).coerceAtLeast(1L)
            return Action.Wait(minOf(POLL_MS, leftToCap), extended = elapsedTotal >= REPLY_TIMEOUT_MS)
        }

        // In-flight own streaming delta: do not close early while text is actively arriving (#16).
        if (s.streamingDeltaActive) {
            val deltaAnchor = s.lastDeltaMs ?: s.lastReplyMs ?: s.beganMs
            val stallElapsed = (s.nowMs - deltaAnchor).coerceAtLeast(0L)
            if (stallElapsed < DELTA_STALL_MS) {
                val left = minOf(DELTA_STALL_MS - stallElapsed, ACTIVE_WORK_HARD_CAP_MS - elapsedTotal)
                return Action.Wait(minOf(POLL_MS, left.coerceAtLeast(1L)))
            }
        }

        val last = s.lastReplyMs
        if (last == null) {
            val remaining = REPLY_TIMEOUT_MS - elapsedTotal
            if (remaining <= 0L) return Action.Stop("no_reply")
            return Action.Wait(minOf(POLL_MS, remaining))
        }

        // Bound completion can stop immediately unless we are explicitly waiting for a delayed first tool.
        if (s.turnComplete && (s.need != SubscriptionNeed.PRE_TOOL_WAIT || s.hadInvocations)) {
            return Action.Stop("bound_complete")
        }

        val settleWindow = when {
            s.replyCount > 1 -> SETTLE_AFTER_REPLY_MS
            s.hadInvocations -> ACTION_REPLY_SETTLE_MS
            else -> TEXT_ONLY_SETTLE_MS
        }
        val anchor = maxOf(last, s.lastBusyMs ?: last)
        val idleSince = (s.nowMs - anchor).coerceAtLeast(0L)
        val sinceLastReply = (s.nowMs - last).coerceAtLeast(0L)
        val remaining = minOf(REPLY_TIMEOUT_MS - sinceLastReply, settleWindow - idleSince)

        if (remaining > 0L) {
            return Action.Wait(minOf(POLL_MS, remaining))
        }

        // Settle window elapsed while not busy: decide whether bounded extension applies.
        return when (s.need) {
            SubscriptionNeed.NONE -> Action.Stop("quiet_window")

            SubscriptionNeed.PRE_TOOL_WAIT -> {
                if (!s.hadInvocations && sinceLastReply < PRE_TOOL_GRACE_MS) {
                    val left = PRE_TOOL_GRACE_MS - sinceLastReply
                    Action.Wait(minOf(POLL_MS, left), extended = true)
                } else {
                    Action.Stop("quiet_window")
                }
            }

            SubscriptionNeed.ACTIVE_WORK -> {
                val sinceBusy = (s.nowMs - (s.lastBusyMs ?: last)).coerceAtLeast(0L)
                if (sinceBusy < PENDING_GOAL_MS && elapsedTotal < ACTIVE_WORK_HARD_CAP_MS) {
                    val left = minOf(PENDING_GOAL_MS - sinceBusy, ACTIVE_WORK_HARD_CAP_MS - elapsedTotal)
                    Action.Wait(minOf(POLL_MS, left), extended = true)
                } else {
                    Action.Stop("quiet_window")
                }
            }

            SubscriptionNeed.PENDING_EVIDENCE -> {
                if (s.finalObservation && last >= (s.lastBusyMs ?: last)) return Action.Stop("quiet_window")
                val sinceBusy = (s.nowMs - (s.lastBusyMs ?: last)).coerceAtLeast(0L)
                if (s.hadInvocations && sinceLastReply < REPLY_TIMEOUT_MS &&
                    elapsedTotal < ACTIVE_WORK_HARD_CAP_MS && sinceBusy < PENDING_GOAL_MS
                ) {
                    val left = minOf(PENDING_GOAL_MS - sinceBusy, REPLY_TIMEOUT_MS - sinceLastReply)
                    Action.Wait(minOf(POLL_MS, left), extended = true)
                } else {
                    Action.Stop("quiet_window")
                }
            }
        }
    }
}
