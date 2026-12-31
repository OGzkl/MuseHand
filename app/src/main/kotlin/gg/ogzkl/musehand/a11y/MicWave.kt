package gg.ogzkl.musehand.a11y

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SweepGradient
import android.os.SystemClock
import gg.ogzkl.musehand.ui.motion.MotionTokens
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

internal class MicWave {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val line = FloatArray(40 * 4)
    private val x = FloatArray(40) { cos(it * PI / 20).toFloat() }
    private val y = FloatArray(40) { sin(it * PI / 20).toFloat() }
    private var level = 0f
    private var lastFrameMs = 0L

    internal val currentLevel: Float get() = level

    fun reset() {
        level = 0f
        lastFrameMs = 0L
    }

    /** Advances time-based exponential smoothing so visual response is invariant across 25/60/120 Hz (P1-04). */
    internal fun step(input: Float, frameTimeMs: Long): Float {
        val dt = if (lastFrameMs == 0L) 16L else (frameTimeMs - lastFrameMs).coerceIn(1L, 120L)
        lastFrameMs = frameTimeMs
        level = smooth(level, input, dt)
        return level
    }

    fun draw(canvas: Canvas, radius: Float, input: Float, frameTimeMs: Long = SystemClock.uptimeMillis()) {
        step(input, frameTimeMs)
        if (ink.shader == null) {
            val blue = Color.rgb(46, 192, 224)
            ink.shader = SweepGradient(0f, 0f, intArrayOf(blue, Color.rgb(108, 92, 233),
                Color.rgb(242, 103, 162), blue), null)
        }
        val phase = frameTimeMs % 1800 * (2 * PI / 1800)
        val inner = radius * .74f
        for (i in x.indices) {
            val crest = .5f + .5f * sin(i * PI / 4 - phase).toFloat()
            val outer = radius * (.78f + .035f * crest + level * (.04f + .10f * crest))
            val p = i * 4
            line[p] = x[i] * inner
            line[p + 1] = y[i] * inner
            line[p + 2] = x[i] * outer
            line[p + 3] = y[i] * outer
        }
        ink.strokeWidth = radius * .065f
        canvas.save()
        canvas.translate(radius, radius)
        canvas.drawLines(line, ink)
        canvas.restore()
    }

    companion object {
        internal fun smooth(current: Float, target: Float, dtMs: Long): Float {
            val dt = dtMs.coerceIn(1L, 120L).toFloat()
            val tau = if (target > current) MotionTokens.MIC_WAVE_ATTACK_TAU_MS else MotionTokens.MIC_WAVE_RELEASE_TAU_MS
            val alpha = (1.0 - exp((-dt / tau).toDouble())).toFloat().coerceIn(0f, 1f)
            return current + (target - current) * alpha
        }
    }
}
