// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.talk

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import gg.ogzkl.musehand.core.muse.MuseVoiceNote
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.core.muse.VoiceEndDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** One spoken note: 16 kHz mono PCM until the speaker goes quiet, the length limit, or [finishNow]. */
class VoiceRecorder(private val context: Context, private val onLevel: (Float) -> Unit = {}) {
    class Note(val pcm: ShortArray, val heardSpeech: Boolean)

    @Volatile private var finish = false

    // Reset before publishing LISTENING so a second tap survives IO dispatch.
    fun prepare() { finish = false }

    fun finishNow() {
        finish = true
    }

    fun permitted() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Null when the microphone could not be opened (no permission, or another app holds it). */
    @SuppressLint("MissingPermission")
    suspend fun record(held: Boolean = false, onTail: () -> Unit = {}): Note? = withContext(Dispatchers.IO) {
        if (!permitted()) return@withContext null
        val rate = MuseVoiceNote.RATE
        val block = rate / 10
        val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = runCatching {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, block * 2 * 4))
        }.getOrNull() ?: return@withContext null
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return@withContext null
        }
        val noiseSuppressor = runCatching {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true } else null
        }.getOrNull()
        val pause = context.museHand.prefs.speechPause.value
        val detector = VoiceEndDetector(rate, pause.quietSeconds, pause.resumedSeconds)
        val kept = ArrayList<ShortArray>()
        var skip = rate * SKIP_MS / 1000
        var totalSamples = 0
        var speechDetectedAt = -1
        var warmed=false
        try {
            recorder.startRecording()
            val buffer = ShortArray(block)
            while (currentCoroutineContext().isActive && !finish) {
                val n = recorder.read(buffer, 0, block)
                if (n <= 0) break
                var chunk = buffer.copyOf(n)
                if (skip > 0) {
                    val drop = minOf(skip, n)
                    skip -= drop
                    chunk = chunk.copyOfRange(drop, n)
                    if (chunk.isEmpty()) continue
                }
                kept += chunk
                totalSamples += chunk.size
                val done = detector.feed(chunk)
                onLevel(detector.inputLevel)
                if (speechDetectedAt < 0 && detector.heardSpeech) speechDetectedAt = totalSamples
                if (!warmed && !done && detector.heardSpeech &&
                    detector.trailingSilence >= rate*(pause.quietSeconds-0.45).coerceAtLeast(0.6)) {
                    warmed=true
                    onTail()
                }
                if (done && (!held || totalSamples >= rate * VoiceEndDetector.MAX_SECONDS)) break
            }
        } finally {
            onLevel(0f)
            runCatching { noiseSuppressor?.release() }
            runCatching { recorder.stop() }
            recorder.release()
        }
        // Trim dead leading/trailing room silence to shrink WAV upload size while preserving 150 ms speech margins.
        val leadMargin = rate * LEAD_MARGIN_MS / 1000
        val speechStart = if (speechDetectedAt > 0) (speechDetectedAt - rate / 5 - leadMargin).coerceAtLeast(0) else 0
        val tailTrim = (detector.trailingSilence - rate / 6).coerceAtLeast(0)
        val keptSamples = (totalSamples - speechStart - tailTrim).coerceAtLeast(0)
        val pcm = ShortArray(keptSamples)
        var seen = 0
        var at = 0
        for (chunk in kept) {
            if (at == pcm.size) break
            val chunkEnd = seen + chunk.size
            if (chunkEnd > speechStart) {
                val from = (speechStart - seen).coerceAtLeast(0)
                val count = minOf(chunk.size - from, pcm.size - at)
                chunk.copyInto(pcm, at, from, from + count)
                at += count
            }
            seen = chunkEnd
        }
        Note(pcm, detector.heardSpeech || (finish && pcm.isNotEmpty()))
    }

    private companion object {
        /** Drops the start tone from the note (the iPhone drops 0.4 s; Android's tone is shorter). */
        const val SKIP_MS = 300
        const val LEAD_MARGIN_MS = 150
    }
}
