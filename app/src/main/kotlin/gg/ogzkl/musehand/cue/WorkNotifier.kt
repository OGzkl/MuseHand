// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.cue

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import gg.ogzkl.musehand.DevicePhase
import gg.ogzkl.musehand.Finish
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.TaskUiPhase
import gg.ogzkl.musehand.core.command.CommandListener
import gg.ogzkl.musehand.core.command.CommandTrace
import gg.ogzkl.musehand.core.cue.FactKind
import gg.ogzkl.musehand.core.cue.FinishNotice
import gg.ogzkl.musehand.core.cue.TaskStateMachine
import gg.ogzkl.musehand.core.cue.WorkCue
import gg.ogzkl.musehand.core.link.InvocationContext
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.talk.SpeechMode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * "Muse is working..." while Muse acts on the phone, then a short notice with a sound when it has finished (#02, #03).
 *
 * Guarantees:
 * - Active calls are tracked by unique callKey in [activeCalls] (including `phone.screen` as non-job).
 * - End callbacks are strictly idempotent via [AtomicBoolean].
 * - [tick] and [stopped] share [TaskStateMachine.commitTerminal] as the single terminal latch.
 * - Notification payload is frozen inside [lock] before emitting UI/system notifications outside [lock].
 */
class WorkNotifier(private val context: Context) : CommandListener {
    private data class FrozenNotice(
        val waiting: Boolean,
        val ok: Boolean,
        val title: String,
        val body: String,
        val silent: Boolean,
        val appInFront: Boolean,
        val canNotify: Boolean,
        val maySound: Boolean,
    )

    var onProgress: (String) -> Unit = {}
    private val lock = Any()
    private val callSeq = AtomicLong(0L)
    private val activeCalls = LinkedHashMap<String, Boolean>()
    // Context objects are instance-unique even on reconnect or reuse of a wire invokeId.
    private val receipts = java.util.IdentityHashMap<InvocationContext, String>()
    private val independent = LinkedHashMap<String, Boolean>()
    private var cue = WorkCue()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val status = context.museHand.status
    private val journal = context.museHand.journal
    private val outcome = StepOutcome()
    private var readOnly = false
    private var lastToolOk = true
    private var replyLostCount = 0
    private val pendingWrites = mutableMapOf<String,String>()
    private var lastReplyText: String? = null
    private var lastNotice: Triple<String, Int, Int>? = null
    private var noticeAt = 0L

    init {
        status.working.value = false
        publishPhase()
    }

    private fun publishPhase() {
        status.working.value = cue.isWorking || independent.values.any { it }
        status.devicePhase.value = when {
            activeCalls.isEmpty() && independent.isEmpty() -> DevicePhase.IDLE
            activeCalls.values.none { it } && independent.values.none { it } -> DevicePhase.READING
            else -> DevicePhase.EXECUTING
        }
        status.taskPhase.value = when {
            activeCalls.values.any { it } -> TaskUiPhase.EXECUTING
            cue.isWorking -> TaskUiPhase.VERIFYING
            status.taskPhase.value == TaskUiPhase.EXECUTING -> TaskUiPhase.VERIFYING
            else -> status.taskPhase.value
        }
    }

    private fun begin(callKey: String, command: String) {
        val isJob = WorkCue.isJob(command)
        journal.commandStarted()
        activeCalls[callKey] = isJob
        status.quietTurn.value = false
        status.turnComplete.value = false
        val nowMs = SystemClock.uptimeMillis()
        if (!isJob) {
            cue.invoked()
            if (cue.isWorking) journal.stateMachine.onCallExecuting(callKey, nowMs, isJob = false)
            publishPhase()
            return
        }
        val began = cue.begin(now()) == WorkCue.Event.Began
        if (began) {
            lastNotice = null
            noticeAt = 0L
            readOnly = true
            lastToolOk = true
            replyLostCount = 0
            pendingWrites.clear()
            lastReplyText = null
            outcome.reset()
            gg.ogzkl.musehand.a11y.PilotAccessibilityService.current?.messages?.clear()
            status.trace.tasks.begin(nowMs)
            // Switch directly from the dock before begin() clears its visibility.
            status.working.value = true
            status.pendingMuse.clear()
            journal.begin()
        }
        journal.stateMachine.onCallExecuting(callKey, nowMs, isJob = true)
        publishPhase()
        if (began && canNotify()) {
            manager.cancel(Notifications.ID_RESULT)
            manager.notify(Notifications.ID_WORK, Notifications.working(context))
        }
    }

    override fun progress(command: String, index: Int, total: Int): Unit = synchronized(lock) {
        val remote = InvocationContext.current.get()
        if (remote != null && !journal.owns(remote)) return@synchronized
        onProgress(command)
        if (total > 0) context.museHand.evaluation.step(command, index, total)
        if (cue.isWorking && WorkCue.isJob(command) && canNotify()) {
            val key = Triple(command, index, total)
            val now = SystemClock.uptimeMillis()
            if (lastNotice == key && now - noticeAt < 750) return@synchronized
            lastNotice = key
            noticeAt = now
            manager.notify(Notifications.ID_WORK, Notifications.working(context, command, index, total))
        }
    }

    override fun admit(command: String, target: Int): (CommandTrace.Entry?) -> Unit = synchronized(lock) {
        val remoteCtx = InvocationContext.current.get()
        val callKey = "call-" + callSeq.incrementAndGet()
        val doneOnce = AtomicBoolean(false)
        if (remoteCtx != null && !journal.owns(remoteCtx)) {
            // Independent calls own only their physical work indicator. They have no local dialogue.
            independent[callKey] = WorkCue.isJob(command)
            publishPhase()
            return@synchronized independentEnd@{
                if (!doneOnce.compareAndSet(false, true)) return@independentEnd
                synchronized(lock) {
                    independent.remove(callKey)
                    publishPhase()
                }
            }
        }
        val identity = journal.currentIdentity
        journal.noteListReached = false
        begin(callKey, command)
        if (remoteCtx != null) receipts[remoteCtx] = callKey
        val owner = cue
        return@synchronized finish@{ entry ->
            if (!doneOnce.compareAndSet(false, true)) return@finish
            synchronized(lock) {
                activeCalls.remove(callKey)
                publishPhase()
                if (cue === owner && identity == journal.currentIdentity) {
                    val isJob = WorkCue.isJob(command)
                    readOnly = readOnly && entry != null && entry.ok && !entry.loopWarning && !entry.unverified &&
                        (command == "phone.screen" || entry.optimization["passive_check"] == "true")
                    val lastTool = now()
                    val nowMs = SystemClock.uptimeMillis()
                    var producedEvidence = false
                    if (entry?.ok == true && cue.isWorking) {
                        journal.noteListReached = entry.optimization["stage_tail_evidence"] == "ENABLED" && !entry.unverified && command == "phone.back" && entry.optimization["note_candidate_visible"] == "true" &&
                            entry.optimization["note_stage"] == "draft_edited" && journal.missing() == setOf("note")
                        if (command == "phone.screen") {
                            val sig = entry.optimization["result_signal"]
                            if (sig != null && journal.observeFact(sig, FactKind.RESULT_VISIBLE, "screen")) {
                                producedEvidence = true
                            }
                        }
                        if (entry.optimization["note_titles_present"] == "true" &&
                            journal.observeFact("note_read", FactKind.RESULT_VISIBLE, "titles")
                        ) {
                            producedEvidence = true
                        }
                        // #04: Only persisted note proof satisfies "note"; editor draft readback never does.
                        if ((entry.optimization["note_content_reobserved"] == "true" ||
                                entry.optimization["note_stage"] == "persisted") &&
                            journal.observeFact("note", FactKind.PERSISTED, "persisted")
                        ) {
                            producedEvidence = true
                        }
                        if (entry.optimization["search_open_verified"] == "true" &&
                            journal.searchOpened(entry.optimization["search_open_query_digest"])
                        ) producedEvidence = true
                        if (!journal.hasModeledGoals() && (entry.goalVerified || entry.optimization["expect_matched"] == "true")) {
                            producedEvidence = true
                        }
                    }
                    entry?.optimization?.get("pending_write_id")?.let { pendingWrites[it] = callKey }
                    if (command in setOf("phone.screen","phone.wait") && entry?.ok == true) entry.optimization["resolved_write_id"]?.let { token ->
                        pendingWrites.remove(token)?.let { original ->
                            outcome.confirmWrite(token)
                            journal.stateMachine.resolveWrite(original)
                        }
                    }
                    if (isJob) {
                        lastToolOk = entry?.ok == true
                        outcome.note(command, target, entry)
                        cue.end(lastTool, entry?.ok == true)
                    } else if (cue.isWorking) {
                        cue.observed(lastTool)
                    }
                    val awaitReply = remoteCtx != null && receipts.containsKey(remoteCtx)
                    journal.stateMachine.onCallExecuted(callKey, nowMs, entry?.ok == true, producedEvidence, awaitReply)
                }
            }
        }
    }

    /** Settles wire reply delivery for a remote invocation independently of logging (#02, #06). */
    fun onReplySettled(context: InvocationContext, replyQueued: Boolean, attemptedUnknown: Boolean = false) = synchronized(lock) {
        val callKey = receipts.remove(context) ?: return@synchronized
        if (!journal.owns(context) || callKey !in journal.stateMachine.activeCallKeys()) return@synchronized
        if (!replyQueued) replyLostCount++
        journal.stateMachine.onCallReplySettled(callKey, SystemClock.uptimeMillis(), replyQueued, attemptedUnknown)
        publishPhase()
    }

    fun replied(text: String) = synchronized(lock) {
        lastReplyText = text
        cue.replied(now(), text)
    }

    /** Called about twice a second by the link service. */
    fun tick() {
        val notice = synchronized(lock) {
            if (journal.listening || activeCalls.isNotEmpty() || !cue.isWorking || status.textInFlight.value) {
                return@synchronized null
            }
            val waiting = journal.waiting.value != null && journal.awaiting()
            val missing = journal.missing()
            val verified = outcome.resolve(true) in setOf(TaskEnd.DONE, TaskEnd.RECOVERED) && missing.isEmpty()
            val nowMs = SystemClock.uptimeMillis()
            val decision = journal.stateMachine.evaluateClose(
                nowMs = nowMs,
                readOnly = readOnly,
                verified = verified,
                evidenceComplete = journal.proven(),
                hasMissingGoals = missing.isNotEmpty(),
                waitingUser = waiting,
                lastToolOk = lastToolOk,
                hasModeledGoals = journal.hasModeledGoals(),
                hasConflictedOrUnknown = journal.hasConflictedOrUnknown(),
                hasLostReply = replyLostCount > 0,
                allowFastEvidenceClose = journal.allowFastEvidenceFinish(),
            )

            // Fallback compatibility only if cue was driven directly without stateMachine job tracking.
            val fallbackEvent = if (decision == null && !journal.stateMachine.snapshot().hasDeviceWork) {
                cue.finishTurn(
                    now(), activeCalls.size, status.talk.value, status.textInFlight.value,
                    status.turnComplete.value, status.quietTurn.value, readOnly,
                    verified, journal.proven() && journal.allowFastEvidenceFinish(), strictVerified = true,
                ) as? WorkCue.Event.Finished
            } else null

            if (decision == null && fallbackEvent == null) return@synchronized null

            val resolved = outcome.resolve(if (decision != null) lastToolOk else fallbackEvent!!.ok)
            val reason = when {
                decision != null && !decision.isTerminal -> TaskEnd.WAITING_INPUT
                resolved !in setOf(TaskEnd.BLOCKED, TaskEnd.TIMEOUT) && waiting -> TaskEnd.WAITING_INPUT
                decision?.state == TaskStateMachine.State.PARTIAL -> TaskEnd.PARTIAL
                decision?.state == TaskStateMachine.State.UNVERIFIED ->
                    if (resolved in setOf(TaskEnd.BLOCKED, TaskEnd.TIMEOUT, TaskEnd.FAILED)) resolved else TaskEnd.UNVERIFIED
                decision?.state == TaskStateMachine.State.FAILED ->
                    if (resolved in setOf(TaskEnd.BLOCKED, TaskEnd.TIMEOUT)) resolved else TaskEnd.FAILED
                resolved in setOf(TaskEnd.DONE, TaskEnd.RECOVERED, TaskEnd.UNVERIFIED) && missing.isNotEmpty() -> TaskEnd.PARTIAL
                else -> resolved
            }

            if (reason == TaskEnd.WAITING_INPUT) {
                status.trace.tasks.pauseForReply()
                context.museHand.evaluation.decision(
                    reason.name, resolved.name, outcome.pendingCount, outcome.unmetCount,
                    missing, status.turnComplete.value, status.quietTurn.value,
                    evidenceSummary = journal.evidenceSummary(), replyLostCount = replyLostCount,
                )
                journal.finish(TaskEnd.WAITING_INPUT)
                cue = WorkCue()
                status.working.value = independent.values.any { it }
                status.taskPhase.value = TaskUiPhase.WAITING_USER
                lastNotice = null
                manager.cancel(Notifications.ID_WORK)
                return@synchronized FrozenNotice(
                    waiting = true,
                    ok = false,
                    title = context.getString(R.string.result_reply_title),
                    body = journal.message(TaskEnd.WAITING_INPUT),
                    silent = true,
                    appInFront = status.appInFront.value,
                    canNotify = canNotify(),
                    maySound = false,
                )
            }

            val smState = when (reason) {
                TaskEnd.DONE, TaskEnd.RECOVERED -> TaskStateMachine.State.CONFIRMED_DONE
                TaskEnd.PARTIAL -> TaskStateMachine.State.PARTIAL
                TaskEnd.UNVERIFIED -> TaskStateMachine.State.UNVERIFIED
                TaskEnd.STOP, TaskEnd.PAUSE, TaskEnd.HANDOFF, TaskEnd.EXIT, TaskEnd.LOST, TaskEnd.INTERRUPTED ->
                    TaskStateMachine.State.INTERRUPTED
                else -> TaskStateMachine.State.FAILED
            }
            // Single terminal latch: if another path already committed terminal, abort cleanly.
            if (!journal.stateMachine.commitTerminal(smState, reason.name)) return@synchronized null

            val success = reason == TaskEnd.DONE || reason == TaskEnd.RECOVERED
            status.trace.tasks.finish(nowMs, success)
            context.museHand.evaluation.decision(
                reason.name, resolved.name, outcome.pendingCount, outcome.unmetCount,
                missing, status.turnComplete.value, status.quietTurn.value,
                evidenceSummary = journal.evidenceSummary(), replyLostCount = replyLostCount,
            )
            journal.finish(reason)
            cue = WorkCue()
            status.working.value = independent.values.any { it }
            status.taskPhase.value = TaskUiPhase.ENDED
            lastNotice = null
            manager.cancel(Notifications.ID_WORK)

            val replyText = (fallbackEvent?.reply ?: lastReplyText).takeIf { success }
            val (title, body) = if (reason == TaskEnd.UNVERIFIED || reason == TaskEnd.PARTIAL) {
                context.getString(R.string.result_reply_title) to journal.message(reason)
            } else {
                when (val content = FinishNotice.content(success, replyText)) {
                    is FinishNotice.Content.Reply -> context.getString(R.string.result_reply_title) to content.message
                    is FinishNotice.Content.Mark -> if (content.ok) {
                        context.getString(R.string.result_done) to context.getString(R.string.result_done_body)
                    } else {
                        context.getString(R.string.result_stopped) to context.getString(R.string.result_stopped_body)
                    }
                }
            }
            FrozenNotice(
                waiting = false,
                ok = success,
                title = title,
                body = body,
                silent = context.museHand.prefs.speechMode.value == SpeechMode.SILENT,
                appInFront = status.appInFront.value,
                canNotify = canNotify(),
                maySound = WorkCue.maySound(status.talk.value),
            )
        } ?: return

        if (notice.waiting) {
            if (!notice.appInFront && notice.canNotify) {
                manager.notify(Notifications.ID_RESULT, Notifications.result(context, notice.title, notice.body, true))
            }
            return
        }
        if (!notice.maySound) return
        if (notice.appInFront || !notice.canNotify) {
            status.banner.value = Finish(notice.ok, notice.title, notice.body)
            if (!notice.silent) Tones.finished()
        } else {
            manager.notify(Notifications.ID_RESULT, Notifications.result(context, notice.title, notice.body, notice.silent))
        }
    }

    /** The owner pressed Stop / Pause / Lost: synchronizes through the same single terminal latch (#03). */
    internal fun stopped(reason: TaskEnd = TaskEnd.STOP) = synchronized(lock) {
        status.pendingMuse.clear()
        if (cue.isWorking && journal.stateMachine.commitTerminal(TaskStateMachine.State.INTERRUPTED, reason.name)) {
            context.museHand.evaluation.decision(
                reason.name, outcome.resolve(false).name, outcome.pendingCount,
                outcome.unmetCount, journal.missing(), status.turnComplete.value, status.quietTurn.value,
                evidenceSummary = journal.evidenceSummary(), replyLostCount = replyLostCount,
                protectiveStop = reason in setOf(TaskEnd.HANDOFF, TaskEnd.PAUSE, TaskEnd.STOP),
            )
            status.trace.tasks.finish(SystemClock.uptimeMillis(), false, interrupted = true)
            journal.finish(reason)
        }
        journal.listening = false
        activeCalls.clear()
        independent.clear()
        receipts.clear()
        publishPhase()
        status.turnComplete.value = false
        cue = WorkCue()
        status.working.value = false
        status.taskPhase.value = TaskUiPhase.ENDED
        lastNotice = null
        manager.cancel(Notifications.ID_WORK)
    }

    internal fun activeCallCount(): Int = synchronized(lock) { activeCalls.size + independent.size }

    private fun canNotify() = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun now() = SystemClock.uptimeMillis() / 1000.0
}
