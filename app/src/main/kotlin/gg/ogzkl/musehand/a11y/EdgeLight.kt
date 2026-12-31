package gg.ogzkl.musehand.a11y

import android.content.Context
import android.graphics.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as Params
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.ui.motion.MotionEasing
import gg.ogzkl.musehand.ui.motion.MotionTokens
import gg.ogzkl.musehand.ui.perf.UiPerfMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.sin

/** One main-thread window shared by local navigation and link actions. */
internal class EdgeLight(private val service: PilotAccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private val lifetime = LightLifetime()
    private var view: EdgeBand? = null
    private var suppressed = 0
    private val remove = Runnable { clear() }
    private val windows get() = service.getSystemService(WindowManager::class.java)

    /** Called on the main thread with the same takeover state as the working avatar. */
    fun setWorking(active: Boolean) {
        if (active == lifetime.working) return
        if (!active) return clear()
        lifetime.working = true
        show()
    }

    fun signal(source: Any, active: Boolean, immediate: Boolean) {
        main.post {
            if (!active) {
                if (!lifetime.shouldRelease(source, immediate)) return@post
                if (immediate) removeWindow() else {
                    main.removeCallbacks(remove)
                    view?.release()
                    main.postDelayed(remove, 600)
                }
                return@post
            }
            if (PilotAccessibilityService.current !== service || service.museHand.prefs.policy.value.paused ||
                !service.museHand.prefs.agreed.value) return@post
            lifetime.owner = source
            show()
        }
    }

    private fun show() {
        main.removeCallbacks(remove)
        val band = view ?: EdgeBand(service).also {
            if (suppressed > 0) it.alpha = 0f
            if (runCatching { windows.addView(it, params()) }.isFailure) return
            view = it
        }
        band.pulse()
    }

    /** Hide all MuseHand overlays by alpha without changing active windows or rebuilding overlays during full-display capture. */
    suspend fun <T> withoutGlow(block: suspend () -> T): T = withContext(Dispatchers.Main.immediate) {
        suppressed++
        try {
            var anyVisible = false
            view?.let { band ->
                if (band.alpha > 0f && !band.isVisuallyGone()) anyVisible = true
                band.alpha = 0f
            }
            if (service.cursor.setCaptureHidden(true)) anyVisible = true
            if (service.companionFace?.setCaptureHidden(true) == true) anyVisible = true
            if (anyVisible) {
                val traceId = UiPerfMonitor.beginAsync("Capture.hide")
                try {
                    awaitFrames(2)
                } finally {
                    UiPerfMonitor.endAsync(traceId)
                }
            }
            block()
        } finally {
            if (--suppressed == 0) {
                view?.alpha = 1f
                service.cursor.setCaptureHidden(false)
                service.companionFace?.setCaptureHidden(false)
            }
        }
    }

    /** Wait up to [frames] VSync commits so SurfaceFlinger latches the transparent overlay (16-33 ms vs fixed 50 ms). */
    private suspend fun awaitFrames(frames: Int) {
        withTimeoutOrNull(45L) {
            repeat(frames) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val choreographer = Choreographer.getInstance()
                    val callback = Choreographer.FrameCallback { if (cont.isActive) cont.resume(Unit) }
                    choreographer.postFrameCallback(callback)
                    cont.invokeOnCancellation { choreographer.removeFrameCallback(callback) }
                }
            }
        }
    }

    fun clear() {
        lifetime.working = false
        removeWindow()
    }

    private fun removeWindow() {
        main.removeCallbacks(remove)
        lifetime.owner = null
        view?.let {
            it.alpha = 0f
            runCatching { windows.removeViewImmediate(it) }
        }
        view = null
    }

    companion object {
        fun params() = Params(Params.MATCH_PARENT, Params.MATCH_PARENT, Params.TYPE_ACCESSIBILITY_OVERLAY,
            Params.FLAG_NOT_TOUCHABLE or Params.FLAG_NOT_FOCUSABLE or Params.FLAG_NOT_TOUCH_MODAL or
                Params.FLAG_LAYOUT_IN_SCREEN or Params.FLAG_LAYOUT_NO_LIMITS or Params.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "MuseHand.EdgeLight"
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = Params.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = Params.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }
}

internal class LightLifetime {
    var working = false
    var owner: Any? = null

    // An owner prompt can interrupt even before the first physical input.
    fun shouldRelease(source: Any, immediate: Boolean): Boolean =
        if (immediate) source === owner || (working && owner == null)
        else !working && source === owner
}

/** Transparent centre, soft inward bloom and two opposing highlights at constant perimeter speed. */
internal class EdgeBand(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private val outline = Path()
    private val segment = Path()
    private val track = PathMeasure()
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val widths = floatArrayOf(29f, 22f, 16f, 11f, 7f, 4.5f, 2.6f)
    private val scaledWidths = FloatArray(widths.size) { widths[it] * dp }
    private val highlightWidths = FloatArray(5) { (3.5f - .34f * (it + 1)) * dp }
    private val opacity = intArrayOf(8, 13, 20, 30, 48, 84, 245)
    private val start = SystemClock.uptimeMillis()
    private var beat = start
    private var end = 0L
    private var animate = MotionEasing.shouldAnimate()
    private var gradient: Shader? = null
    private val ticker = OverlayTicker(
        onTick = {
            invalidate()
            shouldTick()
        },
        minIntervalMs = { MotionTokens.OVERLAY_STEADY_INTERVAL_MS },
    )

    internal val isTickerRunning: Boolean get() = ticker.isRunning

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        isFocusable = false
        isClickable = false
    }

    private fun shouldTick(): Boolean =
        animate && isAttachedToWindow && visibility == VISIBLE && alpha > 0f && !isVisuallyGone() && track.length > 0f

    private fun syncTicker() {
        if (shouldTick()) ticker.start() else ticker.stop()
    }

    fun isVisuallyGone(): Boolean =
        animate && end != 0L && SystemClock.uptimeMillis() >= end + 320L

    fun pulse() {
        beat = SystemClock.uptimeMillis()
        end = 0L
        animate = MotionEasing.shouldAnimate()
        syncTicker()
        invalidate()
    }

    fun release() {
        end = maxOf(SystemClock.uptimeMillis() + 120, beat + 240)
        syncTicker()
        invalidate()
    }

    override fun setAlpha(alpha: Float) {
        super.setAlpha(alpha)
        syncTicker()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncTicker()
    }

    override fun onDetachedFromWindow() {
        ticker.stop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncTicker()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        rebuild(w, h)
    }

    override fun onApplyWindowInsets(insets: android.view.WindowInsets): android.view.WindowInsets {
        rebuild(width, height)
        return super.onApplyWindowInsets(insets)
    }

    private fun rebuild(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val inset = 1.65f * dp
        val radii = FloatArray(8) { i ->
            val radius = if (Build.VERSION.SDK_INT >= 31) rootWindowInsets?.getRoundedCorner(i / 2)?.radius else null
            ((radius?.toFloat() ?: (25f * dp)) - inset).coerceAtLeast(6f * dp)
        }
        outline.rewind()
        outline.addRoundRect(RectF(inset, inset, w - inset, h - inset), radii, Path.Direction.CW)
        track.setPath(outline, true)
        gradient = SweepGradient(w / 2f, h / 2f, intArrayOf(
            0xff51eeff.toInt(), 0xff408aff.toInt(), 0xffa779ff.toInt(), 0xff6355ff.toInt(),
            0xff47dfff.toInt(), 0xff32f0d6.toInt(), 0xff51eeff.toInt()), null)
        syncTicker()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (alpha <= 0f || track.length <= 0f) {
            ticker.stop()
            return
        }
        val now = SystemClock.uptimeMillis()
        val gain = if (!animate) 1f else if (end == 0L) 1f else (1f - (now - end) / 320f).coerceIn(0f, 1f)
        if (gain <= 0f) {
            ticker.stop()
            return
        }
        val phase = ((now - start) % 4200L) / 4200f
        val energy = if (!animate) 1f else .86f + .06f * sin(phase * 12.56637f) +
            .08f * (1f - (now - beat) / 420f).coerceAtLeast(0f)
        ink.shader = gradient
        for (i in scaledWidths.indices) {
            ink.strokeWidth = scaledWidths[i]
            ink.alpha = (opacity[i] * gain * energy).toInt()
            canvas.drawPath(outline, ink)
        }
        if (!animate) {
            ticker.stop()
            return
        }
        ink.shader = null
        ink.color = Color.WHITE
        val length = track.length
        for (side in 0..1) {
            val head = ((phase + side * .5f) % 1f) * length
            for (i in 1..5) {
                val tail = head - length * (.165f - .027f * i)
                segment.rewind()
                if (tail < 0) track.getSegment(length + tail, length, segment, true)
                track.getSegment(maxOf(0f, tail), head, segment, true)
                ink.strokeWidth = highlightWidths[i - 1]
                ink.alpha = ((15 + 11 * i) * gain).toInt()
                canvas.drawPath(segment, ink)
            }
        }
        syncTicker()
    }
}
