// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui.perf

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import gg.ogzkl.musehand.BuildConfig
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight, privacy-safe UI performance monitor and frame telemetry collector (P0-01).
 *
 * Records ONLY anonymous stage names, numeric durations, and frame percentiles.
 * Never logs speech, drafts, tokens, chat text, or installed package lists.
 */
object UiPerfMonitor {
    private const val TAG = "MHPerf"
    private const val MAX_SAMPLES_PER_SLICE = 128
    private const val MAX_FRAME_SAMPLES = 256
    private const val JANK_THRESHOLD_NS = 16_666_667L
    private const val SLOW_UI_THRESHOLD_NS = 12_000_000L

    data class SliceStats(
        val name: String,
        val count: Int,
        val lastMs: Long,
        val p50Ms: Long,
        val p95Ms: Long,
        val maxMs: Long,
    )

    data class FrameStats(
        val totalFrames: Long,
        val jankFrames: Long,
        val slowUiFrames: Long,
        val p50Ms: Double,
        val p95Ms: Double,
        val p99Ms: Double,
        val maxMs: Double,
    ) {
        val jankRatePercent: Double
            get() = if (totalFrames == 0L) 0.0 else jankFrames * 100.0 / totalFrames
    }

    data class Snapshot(
        val frames: FrameStats,
        val slices: Map<String, SliceStats>,
        val counters: Map<String, Long>,
    )

    private class RingLong(private val cap: Int) {
        private val buf = LongArray(cap)
        private var size = 0
        private var cursor = 0
        private var total = 0
        private var last = 0L

        @Synchronized fun add(value: Long) {
            buf[cursor] = value
            cursor = (cursor + 1) % cap
            if (size < cap) size++
            total++
            last = value
        }

        @Synchronized fun stats(name: String): SliceStats {
            if (size == 0) return SliceStats(name, 0, 0L, 0L, 0L, 0L)
            val copy = buf.copyOf(size)
            copy.sort()
            return SliceStats(
                name = name,
                count = total,
                lastMs = last,
                p50Ms = copy[(size - 1) / 2],
                p95Ms = copy[((size * 95 + 99) / 100 - 1).coerceIn(0, size - 1)],
                maxMs = copy[size - 1],
            )
        }

        @Synchronized fun frameStats(totalCount: Long, jankCount: Long, slowUiCount: Long): FrameStats {
            if (size == 0) return FrameStats(totalCount, jankCount, slowUiCount, 0.0, 0.0, 0.0, 0.0)
            val copy = buf.copyOf(size)
            copy.sort()
            fun nsToMs(ns: Long) = ns / 1_000_000.0
            return FrameStats(
                totalFrames = totalCount,
                jankFrames = jankCount,
                slowUiFrames = slowUiCount,
                p50Ms = nsToMs(copy[(size - 1) / 2]),
                p95Ms = nsToMs(copy[((size * 95 + 99) / 100 - 1).coerceIn(0, size - 1)]),
                p99Ms = nsToMs(copy[((size * 99 + 99) / 100 - 1).coerceIn(0, size - 1)]),
                maxMs = nsToMs(copy[size - 1]),
            )
        }

        @Synchronized fun clear() {
            size = 0
            cursor = 0
            total = 0
            last = 0L
        }
    }

    private val slices = ConcurrentHashMap<String, RingLong>()
    private val counters = ConcurrentHashMap<String, AtomicLong>()
    private val asyncStarts = ConcurrentHashMap<Int, Pair<String, Long>>()
    private val asyncIds = AtomicInteger(1)

    private val frameDurationsNs = RingLong(MAX_FRAME_SAMPLES)
    private val totalFrames = AtomicLong(0L)
    private val jankFrames = AtomicLong(0L)
    private val slowUiFrames = AtomicLong(0L)

    @Volatile private var metricsHandler: Handler? = null

    private fun ensureMetricsHandler(): Handler {
        metricsHandler?.let { return it }
        synchronized(this) {
            metricsHandler?.let { return it }
            val thread = HandlerThread("mh-frame-metrics").apply { start() }
            return Handler(thread.looper).also { metricsHandler = it }
        }
    }

    /** Measures a synchronous section on the calling thread and emits a systrace section. */
    inline fun <T> trace(name: String, block: () -> T): T {
        val start = SystemClock.elapsedRealtimeNanos()
        Trace.beginSection("MH.$name")
        return try {
            block()
        } finally {
            Trace.endSection()
            val ms = ((SystemClock.elapsedRealtimeNanos() - start) / 1_000_000L).coerceAtLeast(0L)
            recordDuration(name, ms)
        }
    }

    fun beginAsync(name: String): Int {
        val id = asyncIds.getAndIncrement()
        val now = SystemClock.elapsedRealtimeNanos()
        asyncStarts[id] = name to now
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { Trace.beginAsyncSection("MH.$name", id) }
        }
        return id
    }

    fun endAsync(id: Int) {
        val entry = asyncStarts.remove(id) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { Trace.endAsyncSection("MH.${entry.first}", id) }
        }
        val ms = ((SystemClock.elapsedRealtimeNanos() - entry.second) / 1_000_000L).coerceAtLeast(0L)
        recordDuration(entry.first, ms)
    }

    suspend inline fun <T> traceAsync(name: String, block: () -> T): T {
        val id = beginAsync(name)
        return try {
            block()
        } finally {
            endAsync(id)
        }
    }

    fun recordDuration(name: String, durationMs: Long) {
        val clamped = durationMs.coerceAtLeast(0L)
        slices.getOrPut(name) { RingLong(MAX_SAMPLES_PER_SLICE) }.add(clamped)
        if (BuildConfig.DEBUG && clamped >= 16L) {
            Log.d(TAG, "slice=$name ms=$clamped")
        }
    }

    fun increment(counter: String, delta: Long = 1L) {
        counters.getOrPut(counter) { AtomicLong(0L) }.addAndGet(delta)
    }

    fun recordFrame(totalDurationNs: Long, uiDurationNs: Long = totalDurationNs, deadlineNs: Long = JANK_THRESHOLD_NS) {
        if (totalDurationNs <= 0L) return
        totalFrames.incrementAndGet()
        frameDurationsNs.add(totalDurationNs)
        val isJank = totalDurationNs > deadlineNs
        if (isJank) jankFrames.incrementAndGet()
        if (uiDurationNs > SLOW_UI_THRESHOLD_NS) slowUiFrames.incrementAndGet()
        if (BuildConfig.DEBUG && totalDurationNs >= 50_000_000L) {
            Log.i(TAG, "slow_frame total_ms=${totalDurationNs / 1_000_000} ui_ms=${uiDurationNs / 1_000_000}")
        }
    }

    private val attachedWindows = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Activity, AutoCloseable>())

    /** Attaches a live [Window.OnFrameMetricsAvailableListener] on [activity] and returns a detach handle. */
    fun attachWindow(activity: Activity): AutoCloseable {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return AutoCloseable { }
        detachWindow(activity)
        val window = activity.window ?: return AutoCloseable { }
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropCount ->
            val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val ui = metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION) +
                metrics.getMetric(FrameMetrics.ANIMATION_DURATION) +
                metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION) +
                metrics.getMetric(FrameMetrics.DRAW_DURATION)
            val deadline = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                metrics.getMetric(FrameMetrics.DEADLINE).takeIf { it > 0L } ?: JANK_THRESHOLD_NS
            } else JANK_THRESHOLD_NS
            recordFrame(total, ui, deadline)
            if (dropCount > 0) increment("frame_drops", dropCount.toLong())
        }
        return try {
            window.addOnFrameMetricsAvailableListener(listener, ensureMetricsHandler())
            val handle = AutoCloseable {
                runCatching { window.removeOnFrameMetricsAvailableListener(listener) }
            }
            attachedWindows[activity] = handle
            handle
        } catch (_: Throwable) {
            AutoCloseable { }
        }
    }

    fun detachWindow(activity: Activity) {
        attachedWindows.remove(activity)?.let { runCatching { it.close() } }
    }

    fun snapshot(): Snapshot = Snapshot(
        frames = frameDurationsNs.frameStats(totalFrames.get(), jankFrames.get(), slowUiFrames.get()),
        slices = slices.mapValues { (k, v) -> v.stats(k) },
        counters = counters.mapValues { it.value.get() },
    )

    fun reset() {
        slices.clear()
        counters.clear()
        asyncStarts.clear()
        frameDurationsNs.clear()
        totalFrames.set(0L)
        jankFrames.set(0L)
        slowUiFrames.set(0L)
    }
}
