// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y

import android.os.SystemClock
import android.view.Choreographer

/**
 * VSync-aligned animation ticker shared by floating companion, mic wave, dock guide, and edge light (P1-02).
 *
 * Aligns redraws to Choreographer frames instead of fixed `postInvalidateDelayed`, with configurable
 * target frame interval (e.g. 33 ms for steady 30 fps glow/pulse, 16 ms for responsive 60 fps audio/gesture),
 * and immediately stops scheduling when inactive or hidden.
 */
internal class OverlayTicker(
    private val onTick: (frameTimeMs: Long) -> Boolean,
    private val minIntervalMs: () -> Long = { 33L },
) {
    private var running = false
    private var lastTickMs = 0L

    private val callback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val nowMs = frameTimeNanos / 1_000_000L
            val interval = minIntervalMs().coerceAtLeast(0L)
            if (lastTickMs == 0L || nowMs - lastTickMs >= interval - 2L) {
                lastTickMs = nowMs
                val keepGoing = onTick(nowMs)
                if (!keepGoing) {
                    running = false
                    return
                }
            }
            if (running) {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    val isRunning: Boolean get() = running

    fun start() {
        if (running) return
        running = true
        lastTickMs = 0L
        runCatching { Choreographer.getInstance().postFrameCallback(callback) }
            .onFailure { running = false }
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { Choreographer.getInstance().removeFrameCallback(callback) }
    }

    fun nowMs(): Long = SystemClock.uptimeMillis()
}
