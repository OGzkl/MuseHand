// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.cue

/** Where a spoken turn is. */
enum class TalkPhase { IDLE, PREPARING, LISTENING, SENDING, THINKING, ANSWERING }

/**
 * When Muse's work on the phone began and ended, from its commands and replies (the iPhone's WorkCue). Times are
 * in seconds on any monotonic clock.
 */
class WorkCue {
    sealed class Event {
        data object Began : Event()
        data class Finished(val ok: Boolean, val reply: String?) : Event()
    }

    private var working = false
    private var lastReply: Double? = null
    private val replies = mutableListOf<String>()
    private var lastEnd: Pair<Double, Boolean>? = null

    val isWorking: Boolean get() = working

    fun begin(time: Double): Event? {
        forgetReplies()
        if (working) return null
        working = true
        lastEnd = null
        return Event.Began
    }

    fun end(time: Double, ok: Boolean) {
        lastEnd = time to ok
        forgetReplies()
    }

    /** Muse read the screen (not a job of its own): a reply before this was not its answer. */
    fun invoked() = forgetReplies()

    // A read can extend a task, but cannot start one or erase a failed action.
    fun observed(time: Double) {
        lastEnd = lastEnd?.let { time to it.second }
        forgetReplies()
    }

    fun replied(time: Double, text: String? = null) {
        val end = lastEnd ?: return
        if (!working || time <= end.first) return
        lastReply = time
        if (text != null) replies += text
    }

    /** Only the matching completed dialogue may consume its quiet window. */
    fun finishTurn(
        time: Double,
        active: Int,
        phase: TalkPhase,
        sending: Boolean,
        complete: Boolean,
        quietTurn: Boolean,
        readOnly: Boolean,
        verified: Boolean,
        evidenceComplete: Boolean = false,
        strictVerified: Boolean = false,
    ): Event? {
        val end = lastEnd ?: return null
        if (active != 0 || !working || sending) return null
        val after = time - end.first
        val reply = lastReply
        if (complete && evidenceComplete && verified && end.second && phase == TalkPhase.IDLE && after >= 0.5)
            return finish(true)
        if (verified && evidenceComplete && quietTurn && end.second && phase == TalkPhase.IDLE &&
            after >= (if (readOnly) 1.2 else 1.6) && (reply == null || time - reply >= 0.6)) return finish(true)
        if (readOnly && (!strictVerified || verified) && end.second && reply != null && (complete || quietTurn)) {
            val grace = when {
                complete -> 0.0
                verified -> 1.6
                else -> REPLY_GRACE_S
            }
            if (time - reply >= grace) return finish(end.second)
            return null
        }
        // Only shorten a successful, verified turn with a reply after the last tool.
        if (end.second && verified && reply != null && phase == TalkPhase.IDLE) {
            if (complete && after >= 0.5 && time - reply >= 0.5) return finish(true)
            if (quietTurn && after >= QUIET_S && time - reply >= REPLY_GRACE_S) return finish(true)
        }
        if (end.second && verified && phase == TalkPhase.IDLE && reply == null) {
            // A bound completion belongs to this turn. A quiet window alone is weaker:
            // leave room for another command and preserve the fallback for unverified work.
            if (complete && after >= 0.5) return finish(true)
            if (quietTurn && after >= QUIET_S) return finish(true)
        }
        if (!complete && after < 10.0) return null
        return check(time, active, phase)
    }

    fun check(time: Double, commandsAtWork: Int, phase: TalkPhase): Event? {
        val end = lastEnd ?: return null
        if (!working || commandsAtWork != 0) return null
        val reply = lastReply
        if (reply != null) {
            if (time - end.first < QUIET_S || time - reply < REPLY_GRACE_S) return null
        } else {
            val quiet = time - end.first
            val waiting = phase == TalkPhase.SENDING || phase == TalkPhase.THINKING || phase == TalkPhase.ANSWERING
            if (quiet < QUIET_S || (waiting && quiet < LONGEST_WAIT_S)) return null
        }
        return finish(end.second)
    }

    private fun finish(ok: Boolean): Event {
        working = false
        val said = replies.takeIf { it.isNotEmpty() }?.joinToString("\n")
        return Event.Finished(ok, said)
    }

    private fun forgetReplies() {
        lastReply = null
        replies.clear()
    }

    companion object {
        /** Muse thinks a few seconds between two tool calls: shorter splits one job in two, longer delays the cue. */
        const val QUIET_S = 6.0
        /** Muse calls a tool within 1-2 s of announcing it; also require quiet since the last tool. */
        const val REPLY_GRACE_S = 2.5
        /** Bound on the silence when Muse never replies after its last command. */
        const val LONGEST_WAIT_S = 30.0

        /** Reading the screen alone is not a job; acting is. */
        fun isJob(command: String) = command.startsWith("phone.") && command != "phone.screen"

        /** The owner is already giving the next instruction while preparing or listening: no sound then. */
        fun maySound(phase: TalkPhase) = phase != TalkPhase.PREPARING && phase != TalkPhase.LISTENING
    }
}

/** What a press of any talk trigger does (the iPhone's round button: one press, stay on the current screen). */
object TalkPress {
    enum class Action { START_LISTENING, SEND_NOW, NEW_TURN }

    /** Listening -> send now. Otherwise a new turn; Muse's work on the phone goes on (a press never stops it). */
    fun action(phase: TalkPhase): Action = when (phase) {
        TalkPhase.LISTENING -> Action.SEND_NOW
        TalkPhase.IDLE -> Action.START_LISTENING
        TalkPhase.PREPARING -> Action.SEND_NOW
        TalkPhase.SENDING, TalkPhase.THINKING, TalkPhase.ANSWERING -> Action.NEW_TURN
    }
}