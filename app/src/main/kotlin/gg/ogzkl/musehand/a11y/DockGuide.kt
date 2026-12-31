package gg.ogzkl.musehand.a11y

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.ui.motion.MotionEasing
import gg.ogzkl.musehand.ui.motion.MotionTokens
import kotlin.math.abs
import kotlin.math.sin

internal enum class DockSwipe {
    OPEN, HIDE;

    companion object {
        fun resolve(dx: Float, dy: Float, threshold: Float): DockSwipe? = when {
            abs(dy) < threshold || abs(dx) >= abs(dy) -> null
            dy < 0 -> OPEN
            else -> HIDE
        }
    }
}

/** Drawn inside the avatar window. The original pointer stream stays with the ball (P1-02, P1-06). */
internal class DockGuide(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        isFakeBoldText = true
    }
    private val open = context.getString(R.string.dock_open)
    private val hide = context.getString(R.string.dock_hide)
    private val started = SystemClock.uptimeMillis()
    private val animateArrows = MotionEasing.shouldAnimate()
    private val ticker = OverlayTicker(
        onTick = {
            invalidate()
            shouldTick()
        },
        minIntervalMs = { MotionTokens.OVERLAY_ACTIVE_INTERVAL_MS },
    )

    var selectedAction: DockSwipe? = null
        set(value) {
            if (field == value) return
            field = value
            syncTicker()
            invalidate()
        }

    /** Continuous signed swipe progress in [-1f, 1f]: negative pulls toward OPEN, positive pulls toward HIDE (P1-06). */
    var dragProgress: Float = 0f
        set(value) {
            val clamped = value.coerceIn(-1f, 1f)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    internal val isTickerRunning: Boolean get() = ticker.isRunning

    private fun shouldTick(): Boolean {
        if (!animateArrows || !isAttachedToWindow || visibility != VISIBLE || alpha <= 0f) return false
        val fadingIn = SystemClock.uptimeMillis() - started < MotionTokens.DOCK_GUIDE_FADE_MS
        return fadingIn || selectedAction == null
    }

    private fun syncTicker() {
        if (shouldTick()) ticker.start() else ticker.stop()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncTicker()
    }

    override fun onDetachedFromWindow() {
        ticker.stop()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val elapsed = SystemClock.uptimeMillis() - started
        val fade = if (!animateArrows) 1f else (elapsed / MotionTokens.DOCK_GUIDE_FADE_MS.toFloat()).coerceIn(0f, 1f)
        val offset = if (animateArrows && selectedAction == null)
            sin(elapsed * .008).toFloat() * 2 * d else 0f
        row(canvas, DockSwipe.OPEN, open, height * .265f, -1f, offset, fade)
        row(canvas, DockSwipe.HIDE, hide, height * .735f, 1f, offset, fade)
        syncTicker()
    }

    private fun row(canvas: Canvas, action: DockSwipe, text: String, y: Float, dir: Float, offset: Float, fade: Float) {
        val chosen = selectedAction == action
        val pull = if (chosen) 1f else (if (action == DockSwipe.OPEN) -dragProgress else dragProgress).coerceIn(0f, 1f)
        val accent = if (action == DockSwipe.OPEN) 0xff3866ce.toInt() else 0xffbd324c.toInt()
        val r = (18f + 2f * pull) * d
        val inset = (6f - 3f * pull) * d
        ink.color = blendColor(0xeb202337.toInt(), accent, if (chosen) 1f else pull * 0.55f)
        ink.alpha = (ink.alpha * fade).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(inset, y - r, width - inset, y + r, r, r, ink)
        val idleArrow = if (action == DockSwipe.OPEN) 0xff96dbff.toInt() else 0xffffa6b5.toInt()
        ink.color = blendColor(idleArrow, Color.WHITE, pull)
        ink.alpha = (255 * fade).toInt().coerceIn(0, 255)
        ink.strokeWidth = 2.2f * d
        val x = 24 * d
        val pullShift = dir * (2.5f * d * pull)
        val tip = y + dir * (4 * d + offset) + pullShift
        canvas.drawLine(x - 5 * d, tip - dir * 5 * d, x, tip, ink)
        canvas.drawLine(x + 5 * d, tip - dir * 5 * d, x, tip, ink)
        ink.color = Color.WHITE
        ink.alpha = (255 * fade).toInt().coerceIn(0, 255)
        ink.textSize = 13 * d
        val available = (width - 50 * d).coerceAtLeast(1f)
        ink.textSize *= (available / ink.measureText(text)).coerceAtMost(1f)
        canvas.drawText(text, 37 * d, y - (ink.ascent() + ink.descent()) / 2, ink)
    }

    private companion object {
        fun blendColor(from: Int, to: Int, ratio: Float): Int {
            val t = ratio.coerceIn(0f, 1f)
            val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).toInt()
            val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt()
            val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt()
            val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
            return Color.argb(a, r, g, b)
        }
    }
}
