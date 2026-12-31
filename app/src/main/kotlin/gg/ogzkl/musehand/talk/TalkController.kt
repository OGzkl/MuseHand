// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.talk

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.TaskUiPhase
import gg.ogzkl.musehand.core.cue.TalkPhase
import gg.ogzkl.musehand.core.cue.TalkPress
import gg.ogzkl.musehand.core.cue.TurnIdentity
import gg.ogzkl.musehand.core.link.GadgetSession
import gg.ogzkl.musehand.core.link.SubscriptionNeed
import gg.ogzkl.musehand.core.link.VoiceTurn
import gg.ogzkl.musehand.core.link.VoiceTurnSubscriptionPolicy
import gg.ogzkl.musehand.cue.Tones
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.ui.perf.UiPerfMonitor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A spoken turn with Muse, started by any talk trigger: listen, send the note over the gadget's own session, speak
 * the replies (DESIGN.md 8.3). Every turn freezes its own [TurnIdentity] (#01) and drives [SubscriptionNeed] (#27).
 */
class TalkController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val session: () -> GadgetSession?,
    private val nodeId: () -> String?,
    private val onReply: (String) -> Unit,
    private val invalidate: () -> Unit = {},
    private val onSteer: () -> Unit = invalidate,
    private val prepareListening: suspend () -> Unit = {},
    private val prepareSending: suspend () -> Unit = {},
    private val onTaskChanged: (Long) -> Unit = {},
    private val pairingScope: () -> String = { "" },
) {
    private val status = context.museHand.status
    private val recorder = VoiceRecorder(context) { status.micLevel = it }
    private val narration = SmartSpeech(context, scope)
    private val speechMode = context.museHand.prefs.speechMode
    internal fun onProgress(command: String) = narration.progress(command)
    internal fun stopNarration() = narration.start(null)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val listenFocus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
        .build()
    private val turns = AtomicInteger(0)
    private var turn: Job? = null

    /** Maps live dialogue & device state into bounded subscription policy (#27). */
    internal fun subscriptionNeed(id: Int, identity: TurnIdentity): SubscriptionNeed {
        val app = context.museHand
        if (turns.get() != id || app.prefs.policy.value.paused || app.journal.awaiting()) {
            return SubscriptionNeed.NONE
        }
        if (identity.turnId != app.journal.currentTurnId) return SubscriptionNeed.NONE
        val task = app.journal.stateMachine.snapshot()
        if (task.turnId != identity.turnId || task.terminalReason != null) return SubscriptionNeed.NONE
        return VoiceTurnSubscriptionPolicy.need(
            task.activeTools, task.lastToolAtMs > 0L,
            app.journal.hasPendingDeviceIntent(), app.journal.missing().isNotEmpty(),
        )
    }

    private fun pendingWork(id: Int, identity: TurnIdentity): Boolean =
        subscriptionNeed(id, identity) != SubscriptionNeed.NONE

    /** True when no further tool, pending write, or queued reply can produce missing evidence (#14, #16). */
    internal fun hasNoFurtherEvidenceSource(id: Int, identity: TurnIdentity): Boolean {
        val app = context.museHand
        if (turns.get() != id || identity != app.journal.currentIdentity) return true
        if (app.journal.noteListReached) return true
        val task = app.journal.stateMachine.snapshot()
        return task.turnId == identity.turnId &&
            task.activeTools == 0 &&
            app.actionGate.waiting == 0 &&
            app.journal.advice?.hasPendingWrites() != true &&
            task.lastToolAtMs > 0L &&
            task.lastReplyAtMs >= task.lastToolAtMs
    }

    private fun milestone(id: Int, identity: TurnIdentity, token: Long, phase: String, cappedFlag: AtomicBoolean) {
        if (turns.get() != id || identity != context.museHand.journal.currentIdentity) return
        val app = context.museHand
        if (phase == "subscription_extended") {
            app.journal.listening = true
            app.status.awaitingNextTool.value = true
            app.evaluation.milestone(token,"draft_editable")
        }
        if (phase in setOf("subscription_closed","subscription_resumed","subscription_start"))
            app.status.awaitingNextTool.value = false
        if (phase == "subscription_closed") app.journal.listening = false
        if (phase == "quiet_window") app.status.quietTurn.value = true
        if (phase == "bound_complete") app.status.turnComplete.value = true
        if (phase == "subscription_cap_reached") {
            cappedFlag.set(true)
            app.status.taskPhase.value = TaskUiPhase.SUBSCRIPTION_CAPPED
        }
        app.evaluation.milestone(token, phase)
    }

    private fun receive(id: Int, identity: TurnIdentity, token: Long, raw: String) {
        if (turns.get() != id || identity != context.museHand.journal.currentIdentity) return
        val app = context.museHand
        if (!app.pairing.paired.value || !app.prefs.agreed.value) return
        val prompt = gg.ogzkl.musehand.core.muse.Interaction.parse(raw)
        val text = prompt.text.ifBlank { context.getString(R.string.widget_manual) }
        app.journal.reply(prompt, identity.turnId)
        app.journal.stateMachine.onReply(identity.taskId, SystemClock.uptimeMillis(), prompt.kind != null, identity.turnId)
        app.evaluation.utterance(token, text, true)
        if (prompt.kind != null) app.evaluation.interaction(token, prompt)
        app.chat.add(text)
        onReply(text)
        narration.reply(id, text)
        phase(id, TalkPhase.ANSWERING)
    }

    private fun finishDialogue(id: Int, identity: TurnIdentity, token: Long, result: String, subscriptionCapped: Boolean) {
        val app = context.museHand
        if (turns.get() != id || identity != app.journal.currentIdentity) return
        val waiting = result == "DONE" && app.journal.closeDialogue(identity.turnId)
        app.journal.stateMachine.onDialogueDone(
            id = identity.taskId,
            explicitComplete = status.turnComplete.value,
            quietTurn = status.quietTurn.value,
            waitingUser = waiting,
            turnId = identity.turnId,
            subscriptionCapped = subscriptionCapped,
        )
        if (waiting) {
            status.taskPhase.value = TaskUiPhase.WAITING_USER
        } else if (subscriptionCapped) {
            status.taskPhase.value = TaskUiPhase.SUBSCRIPTION_CAPPED
        } else if (!status.working.value && status.taskPhase.value == TaskUiPhase.WAITING_MUSE) {
            status.taskPhase.value = TaskUiPhase.ENDED
        }
        app.evaluation.complete(token, if (waiting) "WAITING_INPUT" else result)
    }

    @Synchronized fun sendText(): Boolean {
        val app = context.museHand
        val draft = status.draft.value
        val message = draft.trim()
        val live = session() ?: return false
        val node = nodeId() ?: return false
        if (message.isEmpty() || !live.isRegistered || app.prefs.policy.value.paused ||
            !app.prefs.agreed.value || status.working.value || turn?.isActive == true ||
            status.talk.value != TalkPhase.IDLE
        ) return false
        val triggerUptime = SystemClock.uptimeMillis()
        val triggerElapsed = SystemClock.elapsedRealtime()
        val id = turns.incrementAndGet()
        status.textInFlight.value = true
        status.draft.compareAndSet(draft, "")
        status.taskPhase.value = TaskUiPhase.WAITING_MUSE
        phase(id, TalkPhase.SENDING)
        app.chat.add(message, mine = true)
        scope.launch { runCatching { if (turns.get() == id && !app.prefs.policy.value.paused) prepareSending() } }
        launchTurn(id) { displayToken ->
            var accepted = false
            val identity = UiPerfMonitor.trace("Chat.submit") {
                val created = app.journal.startDialogue(pairingScope(), live.connectionGeneration)
                if (!created.continuing) onTaskChanged(created.taskId)
                app.journal.goals(message, created.continuing)
                created
            }
            val evaluation = app.evaluation.submit(message, identity.continuing, triggerUptime, triggerElapsed, identity.taskId)
            val capped = AtomicBoolean(false)
            var outcome = "FAILED"
            try {
                val chat = app.prefs.voiceChat() ?: return@launchTurn tell(R.string.text_failed)
                status.trace.tasks.submit(SystemClock.uptimeMillis(), id)
                val result = awaitTurn {
                    VoiceTurn(
                        session = live,
                        onHeard = {},
                        onReply = reply@{ answer ->
                            if (turns.get() != id) return@reply
                            receive(id, identity, evaluation, answer)
                        },
                        keepListening = { pendingWork(id, identity) },
                        milestone = { milestone(id, identity, evaluation, it, capped) },
                        onAccepted = accepted@{
                            if (turns.get() != id) return@accepted
                            accepted = true
                            status.pendingMuse.accept(displayToken)
                            phase(id, TalkPhase.THINKING)
                        },
                        finalObservation = { hasNoFurtherEvidenceSource(id, identity) },
                        subscriptionNeed = { subscriptionNeed(id, identity) },
                    ).runText(chat, node, message)
                }
                outcome = when (result) {
                    null -> "TIMEOUT"
                    is VoiceTurn.Outcome.Replied -> "DONE"
                    is VoiceTurn.Outcome.NoReply -> "NO_REPLY"
                    else -> "FAILED"
                }
                if (result == null || result is VoiceTurn.Outcome.NoReply) timeout()
                else if (result !is VoiceTurn.Outcome.Replied) tell(R.string.text_failed)
                else narration.finish(id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                outcome = "INTERRUPTED"
                throw e
            } catch (_: Exception) {
                tell(R.string.text_failed)
            } finally {
                finishDialogue(id, identity, evaluation, outcome, capped.get())
                if (!accepted && outcome != "INTERRUPTED" && app.pairing.paired.value && app.prefs.agreed.value) {
                    status.draft.compareAndSet("", draft)
                    if (outcome != "TIMEOUT") app.chat.add(context.getString(R.string.text_failed), notice = true)
                }
            }
        }
        return true
    }

    /** Explicit work interruption only. Do not turn a late long press into a fresh recording. */
    @Synchronized internal fun correctByVoice(): Boolean {
        val app = context.museHand
        if (!status.working.value || !app.prefs.agreed.value || app.prefs.policy.value.paused ||
            session()?.isRegistered != true || !recorder.permitted()
        ) return false
        startTurn(steering = true)
        return true
    }

    @Synchronized fun press() {
        if (status.textInFlight.value) return
        when (TalkPress.action(status.talk.value)) {
            TalkPress.Action.SEND_NOW -> recorder.finishNow()
            TalkPress.Action.START_LISTENING, TalkPress.Action.NEW_TURN -> startTurn()
        }
    }

    @Synchronized fun finishListeningNow() {
        val current = status.talk.value
        if (current == TalkPhase.LISTENING || current == TalkPhase.PREPARING) recorder.finishNow()
    }

    @Synchronized private fun phase(id: Int, next: TalkPhase) {
        if (turns.get() == id) status.talk.value = next
    }

    private fun launchTurn(id: Int, block: suspend (Any) -> Unit) {
        val displayToken = status.pendingMuse.begin()
        narration.start(id)
        context.museHand.journal.listening = false
        status.awaitingNextTool.value = false
        status.quietTurn.value = false
        status.turnComplete.value = false
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { block(displayToken) }
        turn = job
        job.invokeOnCompletion {
            status.pendingMuse.finish(displayToken)
            status.trace.tasks.endTurn(id)
            synchronized(this) {
                if (turn === job) {
                    if (it == null) narration.finish(id) else narration.discard(id)
                    turns.compareAndSet(id, id + 1)
                    context.museHand.journal.listening = false
                    turn = null
                    status.talk.value = TalkPhase.IDLE
                    status.textInFlight.value = false
                }
            }
        }
        job.start()
    }

    @Synchronized fun cancelCurrent() {
        status.pendingMuse.clear()
        if (turn?.isActive == true) invalidate()
        turns.incrementAndGet()
        turn?.cancel()
        narration.start(null)
    }

    // Keep the same receiver alive during active device work. Never submit the turn twice.
    private suspend fun <T> awaitTurn(block: suspend () -> T): T? = coroutineScope {
        val pending = async { block() }
        try {
            val result = withTimeoutOrNull(TURN_LIMIT_MS) { pending.await() }
            if (result != null || !status.working.value) result
            else {
                context.museHand.evaluation.lifecycle("active_turn_grace")
                withTimeoutOrNull(60_000L) { pending.await() }
            }
        } finally {
            pending.cancel()
        }
    }

    private fun timeout() {
        if (!status.working.value) invalidate()
        val app = context.museHand
        if (app.prefs.agreed.value && app.pairing.paired.value)
            app.chat.add(context.getString(R.string.turn_timeout), notice = true)
        tell(R.string.turn_timeout)
    }

    fun shutdown() {
        cancelCurrent()
        narration.shutdown()
    }

    @Synchronized internal fun beginHold(release: kotlinx.coroutines.CompletableDeferred<Boolean>) {
        if (release.isCompleted || status.textInFlight.value || status.working.value ||
            status.talk.value != TalkPhase.IDLE || context.museHand.prefs.policy.value.paused) return
        startTurn(hold = release)
    }

    private fun startTurn(steering: Boolean = false, hold: kotlinx.coroutines.CompletableDeferred<Boolean>? = null) {
        val id = turns.incrementAndGet()
        if (steering || status.working.value) onSteer()
        else if (turn?.isActive == true) invalidate()
        turn?.cancel()
        if (steering) status.textInFlight.value = false
        recorder.prepare()
        hold?.invokeOnCompletion {
            synchronized(this) { if (turns.get() == id) recorder.finishNow() }
        }
        phase(id, TalkPhase.PREPARING)
        launchTurn(id) { displayToken ->
            try {
                runTurn(id, displayToken, hold)
            } finally {
                audio.abandonAudioFocusRequest(listenFocus)
            }
        }
    }

    private suspend fun runTurn(id: Int, displayToken: Any, hold: kotlinx.coroutines.Deferred<Boolean>?) {
        phase(id, TalkPhase.PREPARING)
        if (!recorder.permitted()) return tell(R.string.talk_no_mic)
        val app = context.museHand
        val epoch = app.actionGate.generation
        fun valid() = id == turns.get() && !app.prefs.policy.value.paused && app.prefs.agreed.value &&
            epoch == app.actionGate.generation
        if (!valid()) return
        audio.requestAudioFocus(listenFocus)
        if (speechMode.value != SpeechMode.SILENT) Tones.listen()
        phase(id, TalkPhase.LISTENING)
        val listenStart = SystemClock.uptimeMillis()
        val warmChat = app.prefs.voiceChat()
        val preopened = java.util.concurrent.atomic.AtomicReference<VoiceTurn.Preopened?>(null)
        val warm = scope.launch {
            runCatching { if (valid()) prepareListening() }
            runCatching {
                val s = session()
                if (valid() && s != null && s.isRegistered && warmChat != null) {
                    val opened = VoiceTurn.preopen(s, warmChat)
                    if (opened != null) {
                        if (valid()) preopened.getAndSet(opened)?.close("replaced")
                        else opened.close("turn invalidated")
                    }
                }
            }
        }
        var preheat: Job? = null
        val note = try {
            recorder.record(held = hold != null) {
                if (app.evaluation.capabilityEnabled("tail_preheat")) {
                    preheat = scope.launch { runCatching { if (valid()) prepareSending() } }
                }
            }.also { recorded ->
                if (recorded != null && hold != null) {
                    audio.abandonAudioFocusRequest(listenFocus)
                    if (!hold.await()) {
                        recorded.pcm.fill(0)
                        preheat?.cancel()
                        preopened.getAndSet(null)?.close("hold cancelled")
                        return
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            warm.cancel()
            preopened.getAndSet(null)?.let { p -> scope.launch { p.close("recording cancelled") } }
            throw e
        } finally {
            warm.cancel()
        }
        if (note == null) {
            preopened.getAndSet(null)?.close("no mic")
            return tell(R.string.talk_no_mic)
        }
        val listenEnd = SystemClock.uptimeMillis()
        audio.abandonAudioFocusRequest(listenFocus)
        if (!note.heardSpeech) {
            preopened.getAndSet(null)?.close("nothing heard")
            return tell(R.string.talk_nothing_heard)
        }
        phase(id, TalkPhase.SENDING)
        status.taskPhase.value = TaskUiPhase.WAITING_MUSE
        if (preheat?.isActive != true && preheat?.isCompleted != true) {
            scope.launch { runCatching { if (valid()) prepareSending() } }
        }
        val transcriptId = java.util.UUID.randomUUID().toString()
        if (!valid()) {
            preopened.getAndSet(null)?.close("invalid before send")
            return
        }

        val live = withTimeoutOrNull(CONNECT_WAIT_MS) {
            while (session()?.isRegistered != true) delay(POLL_MS)
            session()
        }
        val node = nodeId()
        if (live == null || node == null) {
            preopened.getAndSet(null)?.close("not connected")
            return tell(R.string.talk_not_connected)
        }
        val chat = warmChat ?: app.prefs.voiceChat() ?: run {
            preopened.getAndSet(null)?.close("no chat")
            return tell(R.string.talk_failed)
        }
        if (!valid()) {
            preopened.getAndSet(null)?.close("invalid before run")
            return
        }
        val opened = preopened.getAndSet(null)
        val handoff = opened?.takeIf { it.session === live && it.chat == chat }
        if (handoff == null) opened?.close("session changed")
        status.trace.tasks.submit(SystemClock.uptimeMillis(), id)
        val identity = app.journal.startDialogue(pairingScope(), live.connectionGeneration)
        if (!identity.continuing) onTaskChanged(identity.taskId)
        val evaluation = app.evaluation.submit(
            null, identity.continuing, listenStart,
            SystemClock.elapsedRealtime() - (SystemClock.uptimeMillis() - listenStart),
            identity.taskId,
        )
        app.evaluation.voiceTiming(evaluation, listenStart, listenEnd)
        val capped = AtomicBoolean(false)
        var result = "INTERRUPTED"
        val outcome = try {
            awaitTurn {
                VoiceTurn(
                    session = live,
                    keepListening = { pendingWork(id, identity) },
                    milestone = { milestone(id, identity, evaluation, it, capped) },
                    finalObservation = { identity == app.journal.currentIdentity && app.journal.noteListReached },
                    onAccepted = {
                        if (valid() && identity == app.journal.currentIdentity) status.pendingMuse.accept(displayToken)
                    },
                    subscriptionNeed = { subscriptionNeed(id, identity) },
                    onHeard = heard@{ heard ->
                        if (!valid()) return@heard
                        app.evaluation.utterance(evaluation, heard, false)
                        app.journal.goals(heard, identity.continuing)
                        app.chat.add(heard, mine = true, id = transcriptId)
                        if (turns.get() == id && status.talk.value == TalkPhase.SENDING) phase(id, TalkPhase.THINKING)
                    },
                    onReply = reply@{ text ->
                        if (!valid()) return@reply
                        receive(id, identity, evaluation, text)
                    },
                ).run(chat, node, note.pcm, handoff)
            }.also {
                result = when (it) {
                    null -> "TIMEOUT"
                    is VoiceTurn.Outcome.Replied -> "DONE"
                    is VoiceTurn.Outcome.NoReply -> "NO_REPLY"
                    else -> "FAILED"
                }
            }
        } finally {
            handoff?.close("turn finished")
            finishDialogue(id, identity, evaluation, result, capped.get())
        }
        if (!valid()) return
        if (outcome == null || outcome is VoiceTurn.Outcome.NoReply) return timeout()
        if (outcome is VoiceTurn.Outcome.Failed) tell(R.string.talk_failed)
        if (outcome is VoiceTurn.Outcome.Replied) narration.finish(id)
    }

    private fun tell(message: Int) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    }

    private companion object {
        const val TURN_LIMIT_MS = 125_000L
        const val CONNECT_WAIT_MS = 10_000L
        const val POLL_MS = 200L
    }
}
