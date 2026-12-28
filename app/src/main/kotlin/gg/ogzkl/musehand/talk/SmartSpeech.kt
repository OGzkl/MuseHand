package gg.ogzkl.musehand.talk

import android.content.Context
import gg.ogzkl.musehand.cue.Notifications
import gg.ogzkl.musehand.museHand
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop

/** The wake channel may coalesce signals. The FIFO preserves every event, including repeated actions. */
internal class SpeechQueue {
    data class Item(val epoch: Long, val text: String, val progress: Boolean)
    private var epoch = 0L
    private var active: Int? = null
    private var replies = TurnSpeech()
    private val pending = ArrayDeque<Item>()
    private var step = 0

    @Synchronized fun reset(id: Int?) {
        epoch++
        active = id
        pending.clear()
        replies = TurnSpeech()
        step = 0
    }
    @Synchronized fun changed() = reset(active)
    @Synchronized fun generation() = epoch
    @Synchronized fun discard(id: Int) {
        if (active == id) reset(null)
    }
    @Synchronized fun progress(mode: SpeechMode, label: (Int) -> String) {
        if (active == null || mode != SpeechMode.ALL) return
        pending.addLast(Item(epoch, label(++step), true))
    }
    @Synchronized fun reply(id: Int, mode: SpeechMode, text: String) {
        if (active != id) return
        val line = replies.reply(mode, text.trim()) ?: return
        pending.addLast(Item(epoch, line, false))
    }
    @Synchronized fun finish(id: Int, mode: SpeechMode) {
        if (active != id) return
        active = null
        replies.finish(mode)?.let { pending.addLast(Item(epoch, it, false)) }
    }
    @Synchronized fun take(): Item? = pending.removeFirstOrNull()
    @Synchronized fun valid(item: Item) = item.epoch == epoch
}

internal class SmartSpeech(private val context: Context, scope: CoroutineScope) {
    private val app = context.museHand
    private val mode get() = app.prefs.speechMode.value
    private val queue = SpeechQueue()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val speaker = ReplySpeaker(context)
    private fun allowed() = !app.prefs.policy.value.paused && app.prefs.agreed.value && app.pairing.paired.value
    private val watcher = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        combine(app.prefs.speechMode, app.prefs.policy, app.prefs.agreed, app.pairing.paired) { m,p,a,b ->
            m to (!p.paused && a && b)
        }.distinctUntilChanged().drop(1).collect { (_, ok) ->
            if (ok) queue.changed() else queue.reset(null)
            wake.trySend(Unit)
        }
    }
    private val worker = scope.launch(Dispatchers.Default) {
        var playingEpoch = 0L
        for (signal in wake) {
            while (isActive) {
                val epoch = queue.generation()
                if (epoch != playingEpoch) {
                    runCatching { speaker.stop() }
                    playingEpoch = epoch
                }
                val item = queue.take() ?: break
                if (item.epoch != playingEpoch) {
                    runCatching { speaker.stop() }
                    playingEpoch = item.epoch
                }
                try {
                    speaker.speak(item.text) {
                        allowed() && mode != SpeechMode.SILENT &&
                            (!item.progress || mode == SpeechMode.ALL) && queue.valid(item)
                    }
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) {
                      android.util.Log.w("MuseSpeech", "worker error=${e.javaClass.simpleName}")
                      runCatching { speaker.stop() }
                  }
            }
        }
    }
    fun start(id: Int?) {
        queue.reset(id)
        wake.trySend(Unit)
    }
    fun progress(command: String) {
        if (mode != SpeechMode.ALL || !allowed() || command == "phone.run") return
        queue.progress(mode) { number ->
            context.getString(gg.ogzkl.musehand.R.string.speech_step, number, Notifications.actionLabel(context, command))
        }
        wake.trySend(Unit)
    }
    fun reply(id: Int, text: String) {
        queue.reply(id, mode, text)
        wake.trySend(Unit)
    }
    fun finish(id: Int) {
        queue.finish(id, mode)
        wake.trySend(Unit)
    }
    fun discard(id: Int) = queue.discard(id)
    fun shutdown() {
        watcher.cancel()
        worker.cancel()
        queue.reset(null)
        speaker.shutdown()
    }
}
