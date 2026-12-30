// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.cue

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import gg.ogzkl.musehand.DevicePhase
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import gg.ogzkl.musehand.Finish
import gg.ogzkl.musehand.talk.SpeechMode
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.core.command.CommandListener
import gg.ogzkl.musehand.core.command.CommandTrace
import gg.ogzkl.musehand.core.cue.FinishNotice
import gg.ogzkl.musehand.core.cue.WorkCue
import gg.ogzkl.musehand.museHand

/**
 * "Muse is working…" while Muse acts on the phone, then a short notice with a sound when it has finished: Muse's
 * own last words, or "Done ✓" / "Stopped ✕" (DESIGN.md 9). In front of MuseHand itself, an in-app banner instead.
 */
class WorkNotifier(private val context: Context) : CommandListener {
    var onProgress: (String) -> Unit = {}
    private var cue = WorkCue()
    private var atWork = 0
    private var reads = 0

    private fun publishPhase() {
        status.devicePhase.value = when {
            atWork == 0 -> DevicePhase.IDLE
            reads == atWork -> DevicePhase.READING
            else -> DevicePhase.EXECUTING
        }
    }
    private val lock = Any()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val status = context.museHand.status
    private val journal = context.museHand.journal
    private val outcome = StepOutcome()
    private var readOnly = false

    init {
        // A restarted service has a new cue even if the process survived.
        status.working.value = false
        publishPhase()
    }

    private fun begin(command: String) {
        journal.commandStarted()
        atWork++
        if (command == "phone.screen") reads++
        publishPhase()
        status.quietTurn.value = false
        status.turnComplete.value = false
        if (!WorkCue.isJob(command)) {
            cue.invoked()
            return
        }
        journal.stateMachine.onToolStarted(SystemClock.uptimeMillis(), isJob = true)
        val began = cue.begin(now()) == WorkCue.Event.Began
        if (began) {
            lastNotice=null
            noticeAt=0L
            readOnly = true
            outcome.reset()
            gg.ogzkl.musehand.a11y.PilotAccessibilityService.current?.messages?.clear()
            status.trace.tasks.begin(SystemClock.uptimeMillis())
            journal.begin()
        }
        status.working.value = true
        if (began && canNotify()) {
            manager.cancel(Notifications.ID_RESULT)
            manager.notify(Notifications.ID_WORK, Notifications.working(context))
        }
    }

    private var lastNotice: Triple<String, Int, Int>? = null
    private var noticeAt = 0L

    override fun progress(command: String, index: Int, total: Int): Unit = synchronized(lock) {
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
        begin(command)
        val owner = cue
        return@synchronized { entry ->
            synchronized(lock) {
                if (cue === owner) {
                    atWork--
                    if (command == "phone.screen") reads--
                    publishPhase()
                    readOnly = readOnly && entry != null && entry.ok && !entry.loopWarning && !entry.unverified &&
                        (command == "phone.screen" || entry.optimization["passive_check"] == "true")
                    val lastTool = now()
                    var producedEvidence = false
                    if (entry?.ok == true && cue.isWorking) {
                        if (command == "phone.screen") {
                            val sig = entry.optimization["result_signal"]
                            if (sig != null) { journal.observe(sig); producedEvidence = true }
                        }
                        if (entry.optimization["note_titles_present"] == "true") {
                            journal.observe("note_read"); producedEvidence = true
                        }
                        // #13: Only persisted note proof (not mere editor typing readback) satisfies "note".
                        if (entry.optimization["note_content_reobserved"] == "true" ||
                            entry.optimization["note_stage"] == "persisted") {
                            journal.observe("note"); producedEvidence = true
                        }
                        if (entry.goalVerified || entry.optimization["expect_matched"] == "true") producedEvidence = true
                    }
                    journal.stateMachine.onToolFinished(SystemClock.uptimeMillis(), entry?.ok == true, producedEvidence)
                    if (WorkCue.isJob(command)) {
                        outcome.note(command, target, entry)
                        cue.end(lastTool, entry?.ok == true)
                    } else if (cue.isWorking) cue.observed(lastTool)
                }
            }
        }
    }

    fun replied(text: String) = synchronized(lock) { cue.replied(now(), text) }

    /** Called about twice a second by the link service. */
    fun tick() {
        val event = synchronized(lock) {
            if (journal.listening) return
            val waiting = journal.waiting.value != null && journal.awaiting()
            val result = if (waiting && atWork == 0 && cue.isWorking && !status.textInFlight.value &&
                status.talk.value == gg.ogzkl.musehand.core.cue.TalkPhase.IDLE) {
                cue = WorkCue()
                WorkCue.Event.Finished(false,null)
            } else cue.finishTurn(now(), atWork, status.talk.value, status.textInFlight.value,
                status.turnComplete.value, status.quietTurn.value, readOnly, outcome.resolve(true) in setOf(TaskEnd.DONE,TaskEnd.RECOVERED) && journal.missing().isEmpty(), journal.proven())
                as? WorkCue.Event.Finished ?: return
            val resolved = outcome.resolve(result.ok)
            val reason = if (resolved !in setOf(TaskEnd.BLOCKED,TaskEnd.TIMEOUT) && waiting)
                TaskEnd.WAITING_INPUT
            else if (resolved in setOf(TaskEnd.DONE, TaskEnd.RECOVERED, TaskEnd.UNVERIFIED) &&
                journal.missing().isNotEmpty()) TaskEnd.PARTIAL else resolved
            val success = reason == TaskEnd.DONE || reason == TaskEnd.RECOVERED
            if (reason == TaskEnd.WAITING_INPUT) status.trace.tasks.pauseForReply()
            else status.trace.tasks.finish(SystemClock.uptimeMillis(), success)
            context.museHand.evaluation.decision(reason.name,resolved.name,outcome.pendingCount,outcome.unmetCount,
                journal.missing(),status.turnComplete.value,status.quietTurn.value)
            val smState = when (reason) {
                TaskEnd.DONE, TaskEnd.RECOVERED -> gg.ogzkl.musehand.core.cue.TaskStateMachine.State.CONFIRMED_DONE
                TaskEnd.WAITING_INPUT -> gg.ogzkl.musehand.core.cue.TaskStateMachine.State.WAITING_USER
                TaskEnd.PARTIAL -> gg.ogzkl.musehand.core.cue.TaskStateMachine.State.PARTIAL
                TaskEnd.UNVERIFIED -> gg.ogzkl.musehand.core.cue.TaskStateMachine.State.UNVERIFIED
                else -> gg.ogzkl.musehand.core.cue.TaskStateMachine.State.FAILED
            }
            if (reason != TaskEnd.WAITING_INPUT) journal.stateMachine.commitTerminal(smState, reason.name)
            journal.finish(reason)
            status.working.value = false
            lastNotice = null
            manager.cancel(Notifications.ID_WORK)
            result.copy(ok = success, reply = result.reply.takeIf { success })
        }
        if (journal.end.value == TaskEnd.WAITING_INPUT) {
            if (!status.appInFront.value && canNotify()) manager.notify(Notifications.ID_RESULT,
                Notifications.result(context, context.getString(R.string.result_reply_title), journal.message(TaskEnd.WAITING_INPUT), true))
            return
        }
        if (!WorkCue.maySound(status.talk.value)) return
        val end = journal.end.value
        val (title, body) = if (end == TaskEnd.UNVERIFIED || end == TaskEnd.PARTIAL)
            context.getString(R.string.result_reply_title) to journal.message(end)
        else when (val content = FinishNotice.content(event.ok, event.reply)) {
            is FinishNotice.Content.Reply -> context.getString(R.string.result_reply_title) to content.message
            is FinishNotice.Content.Mark -> if (content.ok) {
                context.getString(R.string.result_done) to context.getString(R.string.result_done_body)
            } else {
                context.getString(R.string.result_stopped) to context.getString(R.string.result_stopped_body)
            }
        }
        val silent = context.museHand.prefs.speechMode.value == SpeechMode.SILENT
        if (status.appInFront.value || !canNotify()) {
            status.banner.value = Finish(event.ok, title, body)
            if (!silent) Tones.finished()
        } else {
            manager.notify(Notifications.ID_RESULT, Notifications.result(context, title, body, silent))
        }
    }

    /** The owner pressed Stop: the working notice goes at once. */
    internal fun stopped(reason: TaskEnd = TaskEnd.STOP) = synchronized(lock) {
        if (cue.isWorking) {
            context.museHand.evaluation.decision(reason.name,outcome.resolve(false).name,outcome.pendingCount,
                outcome.unmetCount,journal.missing(),status.turnComplete.value,status.quietTurn.value)
            status.trace.tasks.finish(SystemClock.uptimeMillis(), false, interrupted = true)
            journal.stateMachine.commitTerminal(gg.ogzkl.musehand.core.cue.TaskStateMachine.State.INTERRUPTED, reason.name)
            journal.finish(reason)
        }
        journal.listening=false
        atWork = 0
        reads = 0
        publishPhase()
        status.turnComplete.value = false
        cue = WorkCue()
        status.working.value = false
        lastNotice = null
        manager.cancel(Notifications.ID_WORK)
    }

    private fun canNotify() = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun now() = SystemClock.uptimeMillis() / 1000.0
}
