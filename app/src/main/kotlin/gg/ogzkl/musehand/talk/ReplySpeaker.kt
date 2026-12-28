// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.talk

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import gg.ogzkl.musehand.core.cue.FinishNotice
import java.util.Locale
import android.util.Log
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Speaks Muse's replies with the phone's text-to-speech (Muse answers gadgets in text). */
class ReplySpeaker(private val context: Context) {
    private var engine: Engine? = null
    private var closed = false
    private var pending: Pending? = null
    private class Pending(val id: String) {
        val result = CompletableDeferred<String>()
    }
    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
        .build()

    private inner class Engine {
        val ready = CompletableDeferred<Boolean>()
        val tts = TextToSpeech(context) { status ->
            Log.i(TAG, "init status=$status")
            ready.complete(status == TextToSpeech.SUCCESS)
        }.apply {
            setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) { Log.i(TAG, "start $id") }
                override fun onDone(id: String?) = finished(id, "done")
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) = finished(id, "error")
                override fun onError(id: String?, code: Int) = finished(id, "error=$code")
                override fun onStop(id: String?, interrupted: Boolean) = finished(id, "stop")
            })
        }
    }

    @Synchronized private fun acquire(): Engine? {
        if (closed) return null
        return engine ?: Engine().also { engine = it }
    }

    private fun release(current: Engine) {
        synchronized(this) {
            if (engine !== current) return
            engine = null
        }
        runCatching { current.tts.shutdown() }
    }

    suspend fun speak(reply: String, valid: () -> Boolean) {
        val text = FinishNotice.speakable(reply).trim()
        val limit = TextToSpeech.getMaxSpeechInputLength()
        var start = 0
        while (start < text.length && valid()) {
            var end = minOf(start + limit, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            val part = text.substring(start, end)
            if (part.isNotBlank()) deliver(part, valid)
            start = end
        }
    }

    // Only the speech worker waits. Phone operations continue independently.
    private suspend fun deliver(text: String, valid: () -> Boolean) {
        repeat(2) {
            if (!valid()) return
            val current = acquire() ?: return
            if (withTimeoutOrNull(6000L) { current.ready.await() } != true) {
                Log.w(TAG, "init failed or timed out")
                release(current)
                return@repeat
            }
            val item = play(current, text, valid) ?: return
            val outcome = withTimeoutOrNull(12000L + 600L * text.length) {
                while (!item.result.isCompleted && valid()) {
                    withTimeoutOrNull(100L) { item.result.await() }
                }
                if (item.result.isCompleted) item.result.await() else "cancel"
            }
            when (outcome) {
                "done", "stop" -> return
                "cancel", null -> {
                    Log.w(TAG, "${outcome ?: "timeout"} ${item.id}")
                    stop()
                    if (outcome == null) release(current)
                    return
                }
                else -> release(current)
            }
        }
        Log.w(TAG, "retry exhausted")
    }

    @Synchronized private fun play(current: Engine, text: String, valid: () -> Boolean): Pending? {
        if (engine !== current || !valid()) return null
        val tts = current.tts
        val focusResult = audio.requestAudioFocus(focus)
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) Log.w(TAG, "focus=$focusResult")
        _speaking.value = true
        val item = Pending("reply-${System.nanoTime()}")
        pending = item
        val language = when {
            JAPANESE.containsMatchIn(text) -> Locale.JAPANESE
            text.any { it in '\u4e00'..'\u9fff' } -> Locale.getDefault().takeIf { it.language == "ja" } ?: Locale.CHINESE
            else -> Locale.getDefault()
        }
        val lang = tts.setLanguage(language)
        if (lang < 0) Log.w(TAG, "language status=$lang")
        tts.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
        Log.i(TAG, "submit ${item.id}")
        if (tts.speak(text, TextToSpeech.QUEUE_ADD, null, item.id) == TextToSpeech.ERROR) {
            finished(item.id, "rejected")
        }
        return item
    }

    @Synchronized fun stop() {
        val item = pending ?: return
        finished(item.id, "stop")
        engine?.tts?.stop()
    }

    fun shutdown() {
        val current = synchronized(this) {
            closed = true
            engine
        }
        try { stop() } finally { current?.let { release(it) } }
    }

    @Synchronized private fun finished(id: String?, outcome: String) {
        val item = pending ?: return
        if (id != item.id) return
        pending = null
        Log.i(TAG, "$outcome $id")
        item.result.complete(outcome)
        idle()
    }

    private fun idle() {
        _speaking.value = false
        audio.abandonAudioFocusRequest(focus)
    }

    private companion object {
        const val TAG = "MuseSpeech"
        val JAPANESE = Regex("[\\u3040-\\u30ff]")
    }
}
