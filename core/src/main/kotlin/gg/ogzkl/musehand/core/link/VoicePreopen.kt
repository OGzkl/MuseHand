// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

import gg.ogzkl.musehand.core.muse.MuseServiceFrame
import gg.ogzkl.musehand.core.muse.MuseServiceFrame.Payload
import java.util.ArrayDeque
import kotlinx.coroutines.CompletableDeferred

/**
 * Serial FIFO buffer for a pre-opened `/chat/subscribe` stream:
 * - Guarantees buffered frames are drained strictly before newly arriving frames (no overtaking).
 * - Enforces bounded frame count and total payload bytes; overflows close the preopen cleanly so the
 *   caller falls back to a fresh subscribe without resending the user's audio.
 * - Propagates underlying connection closure immediately so waiting turns never stall to timeout.
 */
internal class PreopenQueue(
    private val status: CompletableDeferred<Int>,
    private val onOverflow: () -> Unit = {},
    private val maxFrames: Int = MAX_BUFFERED_FRAMES,
    private val maxBytes: Int = MAX_BUFFERED_BYTES,
) {
    private enum class Mode { BUFFERING, DRAINING, LIVE, CLOSED }

    private val lock = Any()
    private val buffered = ArrayDeque<MuseServiceFrame>()
    private var bufferedBytes = 0
    private var mode = Mode.BUFFERING
    private var sink: ((MuseServiceFrame) -> Unit)? = null
    private var closeSink: (() -> Unit)? = null
    @Volatile var overflowed = false
        private set

    val isOpen: Boolean get() = synchronized(lock) { mode != Mode.CLOSED }

    fun deliver(frame: MuseServiceFrame) {
        var overflowNow = false
        val direct = synchronized(lock) {
            if (mode == Mode.CLOSED) return
            when (val p = frame.payload) {
                is Payload.Response -> status.complete(p.response.status)
                is Payload.Reset -> status.complete(0)
                else -> Unit
            }
            when (mode) {
                Mode.LIVE -> sink
                Mode.BUFFERING, Mode.DRAINING -> {
                    val bytes = frameBytes(frame)
                    if (buffered.size + 1 > maxFrames || bufferedBytes + bytes > maxBytes) {
                        overflowed = true
                        mode = Mode.CLOSED
                        buffered.clear()
                        bufferedBytes = 0
                        status.complete(0)
                        overflowNow = true
                        null
                    } else {
                        buffered.addLast(frame)
                        bufferedBytes += bytes
                        null
                    }
                }
                Mode.CLOSED -> null
            }
        }
        if (overflowNow) {
            onOverflow()
            return
        }
        direct?.invoke(frame)
    }

    fun attach(handler: (MuseServiceFrame) -> Unit, onClose: () -> Unit = {}): Boolean {
        synchronized(lock) {
            if (mode != Mode.BUFFERING) return false
            sink = handler
            closeSink = onClose
            mode = Mode.DRAINING
        }
        while (true) {
            val next = synchronized(lock) {
                if (mode == Mode.CLOSED) return false
                if (buffered.isEmpty()) {
                    mode = Mode.LIVE
                    return true
                }
                val f = buffered.removeFirst()
                bufferedBytes = (bufferedBytes - frameBytes(f)).coerceAtLeast(0)
                f
            }
            handler(next)
        }
    }

    fun onSessionClosed() {
        val notify = synchronized(lock) {
            if (mode == Mode.CLOSED) return
            mode = Mode.CLOSED
            buffered.clear()
            bufferedBytes = 0
            status.complete(0)
            closeSink
        }
        notify?.invoke()
    }

    /** Marks closed; returns true only if never attached to a live turn (caller should send Reset). */
    fun closeUnused(): Boolean = synchronized(lock) {
        if (mode == Mode.CLOSED) false else {
            val unattached = sink == null
            mode = Mode.CLOSED
            buffered.clear()
            bufferedBytes = 0
            status.complete(0)
            unattached
        }
    }

    private fun frameBytes(frame: MuseServiceFrame): Int = when (val p = frame.payload) {
        is Payload.Response -> p.response.body.size + 64
        is Payload.Body -> p.chunk.data.size + 32
        else -> 32
    }

    companion object {
        const val MAX_BUFFERED_FRAMES = 256
        const val MAX_BUFFERED_BYTES = 512 * 1024
    }
}
