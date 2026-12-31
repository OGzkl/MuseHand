package gg.ogzkl.musehand.a11y

import android.app.KeyguardManager
import gg.ogzkl.musehand.ui.MainActivity
import gg.ogzkl.musehand.ui.theme.AdaptiveLayout
import gg.ogzkl.musehand.talk.TalkTrigger
import gg.ogzkl.musehand.AppStatus
import android.accessibilityservice.AccessibilityServiceInfo
import android.widget.Toast
import android.content.*
import android.graphics.*
import android.os.PowerManager
import android.os.SystemClock
import android.view.*
import android.view.WindowManager.LayoutParams as Params
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.core.cue.TalkPhase
import gg.ogzkl.musehand.link.MuseLinkService
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.ui.motion.MotionEasing
import gg.ogzkl.musehand.ui.motion.MotionTokens
import gg.ogzkl.musehand.ui.perf.UiPerfMonitor
import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal class MuseCompanion(
    private val service: PilotAccessibilityService,
    private val linked: () -> Boolean = { service.museHand.pairing.paired.value && MuseLinkService.running.value &&
        service.museHand.status.link.value == AppStatus.Link.Ready },
) : android.widget.FrameLayout(service) {
    private val video = gg.ogzkl.musehand.ui.MotionView(service, loop = true)
    init {
        setWillNotDraw(false)
        addView(video, LayoutParams(1, 1, Gravity.CENTER))
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val size = (minOf(measuredWidth, measuredHeight) * .86f).toInt()
        val exact = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
        video.measure(exact, exact)
    }
    private val app = service.museHand
    private val wm = service.getSystemService(WindowManager::class.java)
    private val display = DisplayInfo(service)
    private val position = service.getSharedPreferences("avatar_position", Context.MODE_PRIVATE)
    private var fx = position.getFloat("x", 1f)
    private var fy = position.getFloat("y", .23f)
    private val flagsBase = Params.FLAG_NOT_FOCUSABLE or Params.FLAG_NOT_TOUCH_MODAL or Params.FLAG_HARDWARE_ACCELERATED
    private val params = Params(0, 0, Params.TYPE_ACCESSIBILITY_OVERLAY, flagsBase, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        title = "MuseHand avatar"
    }
    private val scope = MainScope()
    private val screen = MutableStateFlow(true)
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            screen.value = intent.action != Intent.ACTION_SCREEN_OFF &&
                !service.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        }
    }

    fun start() {
        scope.launch { app.motion.overlay.collect { video.show(it) } }
        scope.launch { app.pairing.portrait.face.collect { invalidate() } }
        screen.value = service.getSystemService(PowerManager::class.java).isInteractive &&
            !service.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        service.registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        })
        val visibility = combine(app.prefs.agreed, app.pairing.paired, MuseLinkService.running,
            screen, app.status.appInFront) { _, _, _, _, _ -> Unit }
        val control = combine(app.prefs.policy, app.status.workDisplay, app.journal.dock, app.status.talk) { _, _, _, _ -> Unit }
        scope.launch {
            combine(visibility, control, app.status.link) { _, _, _ -> Unit }
                .collect { refresh() }
        }
    }

    fun stop() {
        service.edgeLight.setWorking(false)
        filterKeys(false)
        scope.cancel()
        service.unregisterReceiver(receiver)
        hide()
    }

    fun setCaptureHidden(hidden: Boolean): Boolean {
        if (parent == null) return false
        val wasVisible = alpha > 0f
        alpha = if (hidden) 0f else 1f
        syncTicker()
        return wasVisible
    }

    fun hide() {
        cancelScheduledLayoutWork()
        ticker.stop()
        removeCallbacks(longPress)
        guide?.let { removeView(it) }
        guide = null
        touching = false
        moving = false
        resetCommittedLayout()
        if (parent != null) wm.removeViewImmediate(this)
    }

    private var paused = false
    private var working = false
    private var listening = false
    private var portraitSize = 0
    private val wave = MicWave()
    @Volatile private var touching = false
    private val shortcut = VolumeShortcut()
    private val busy get() = app.status.working.value
    internal val ownerTouching get() = touching
    private var filtering = false

    // P1-02: VSync-aligned animation ticker (60 fps listening wave, 30 fps working pulse, zero idle wakeups).
    private val ticker = OverlayTicker(
        onTick = {
            invalidate()
            shouldTick()
        },
        minIntervalMs = {
            if (listening) MotionTokens.OVERLAY_ACTIVE_INTERVAL_MS else MotionTokens.OVERLAY_STEADY_INTERVAL_MS
        },
    )

    private fun shouldTick(): Boolean =
        isAttachedToWindow && parent != null && alpha > 0f && (listening || (working && MotionEasing.shouldAnimate()))

    private fun syncTicker() {
        if (shouldTick()) ticker.start() else ticker.stop()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncTicker()
    }

    override fun onDetachedFromWindow() {
        cancelScheduledLayoutWork()
        ticker.stop()
        super.onDetachedFromWindow()
    }

    // P1-03: Coalesce drag WindowManager updates to at most one commit per display frame + skip no-op updates.
    private var lastCommittedX = Int.MIN_VALUE
    private var lastCommittedY = Int.MIN_VALUE
    private var lastCommittedW = Int.MIN_VALUE
    private var lastCommittedH = Int.MIN_VALUE
    private var lastCommittedFlags = Int.MIN_VALUE
    private var layoutCommitPending = false
    private var snapActive = false
    private var snapStartX = 0
    private var snapTargetX = 0
    private var snapStartMs = 0L

    private val frameLayoutCommit = Choreographer.FrameCallback {
        layoutCommitPending = false
        commitLayoutIfChanged()
    }

    private val snapCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!snapActive || parent == null || moving || touching || working) {
                snapActive = false
                return
            }
            val nowMs = frameTimeNanos / 1_000_000L
            val t = ((nowMs - snapStartMs).toFloat() / MotionTokens.DOCK_SNAP_MS.toFloat()).coerceIn(0f, 1f)
            val eased = 1f - (1f - t) * (1f - t) * (1f - t)
            params.x = snapStartX + ((snapTargetX - snapStartX) * eased).toInt()
            commitLayoutIfChanged()
            if (t < 1f) {
                runCatching { Choreographer.getInstance().postFrameCallback(this) }
                    .onFailure { snapActive = false }
            } else {
                snapActive = false
            }
        }
    }

    private fun resetCommittedLayout() {
        lastCommittedX = Int.MIN_VALUE
        lastCommittedY = Int.MIN_VALUE
        lastCommittedW = Int.MIN_VALUE
        lastCommittedH = Int.MIN_VALUE
        lastCommittedFlags = Int.MIN_VALUE
    }

    private fun cancelScheduledLayoutWork() {
        if (layoutCommitPending) {
            layoutCommitPending = false
            runCatching { Choreographer.getInstance().removeFrameCallback(frameLayoutCommit) }
        }
        if (snapActive) {
            snapActive = false
            runCatching { Choreographer.getInstance().removeFrameCallback(snapCallback) }
        }
    }

    private fun commitLayoutIfChanged() {
        if (parent == null) return
        if (params.x == lastCommittedX && params.y == lastCommittedY &&
            params.width == lastCommittedW && params.height == lastCommittedH &&
            params.flags == lastCommittedFlags
        ) return
        lastCommittedX = params.x
        lastCommittedY = params.y
        lastCommittedW = params.width
        lastCommittedH = params.height
        lastCommittedFlags = params.flags
        wm.updateViewLayout(this, params)
        UiPerfMonitor.increment("Overlay.commit")
    }

    private fun scheduleLayoutCommit() {
        if (parent == null || layoutCommitPending) return
        layoutCommitPending = true
        runCatching { Choreographer.getInstance().postFrameCallback(frameLayoutCommit) }
            .onFailure {
                layoutCommitPending = false
                commitLayoutIfChanged()
            }
    }

    private fun startEdgeSnap(fromX: Int, targetX: Int) {
        if (fromX == targetX || !MotionEasing.shouldAnimate() || parent == null) {
            params.x = targetX
            commitLayoutIfChanged()
            return
        }
        cancelScheduledLayoutWork()
        snapActive = true
        snapStartX = fromX
        snapTargetX = targetX
        snapStartMs = SystemClock.uptimeMillis()
        params.x = fromX
        runCatching { Choreographer.getInstance().postFrameCallback(snapCallback) }
            .onFailure {
                snapActive = false
                params.x = targetX
                commitLayoutIfChanged()
            }
    }

    private fun filterKeys(enable: Boolean) {
        if (filtering == enable) return
        shortcut.reset()
        val info = service.serviceInfo ?: return
        val mask = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        info.flags = if (enable) info.flags or mask else info.flags and mask.inv()
        try {
            service.serviceInfo = info
            filtering = enable
        } catch (_: SecurityException) {
            // An unavailable key shortcut must not break the touch control.
            filtering = false
        }
    }

    fun handleKey(event: KeyEvent) {
        if (!filtering || event.action != KeyEvent.ACTION_DOWN) return
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) shortcut.reset()
        else if (shortcut.down(event.eventTime, event.repeatCount)) takeOver()
    }

    private fun takeOver() {
        if (!app.status.showingWork || !linked() || app.prefs.policy.value.paused) return
        app.prefs.setPaused(true)
        if (!busy) MuseLinkService.instance?.talk?.cancelCurrent()
        app.actionGate.expireAll()
        service.edgeLight.clear()
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        refresh()
        Toast.makeText(service, "已停止操作，现在由你控制", Toast.LENGTH_SHORT).show()
    }

    internal fun update(enabled: Boolean, phase: TalkPhase, working: Boolean) {
        screen.value = enabled
        app.status.talk.value = phase
        app.status.working.value = working
        refresh()
    }

    private fun refresh() {
        paused = app.prefs.policy.value.paused
        val enabled = screen.value && app.prefs.agreed.value && linked()
        val wasWorking = working
        working = enabled && app.status.showingWork && !paused
        if (wasWorking != working) service.edgeLight.setWorking(working)
        listening = enabled && !working && !paused && app.status.talk.value == TalkPhase.LISTENING
        if (!listening) wave.reset()
        // The overlay observes only the initial outside down. It never intercepts the app's gesture.
        params.flags = if (working) flagsBase or Params.FLAG_WATCH_OUTSIDE_TOUCH else flagsBase
        filterKeys(working)
        // Foreground visibility only affects the avatar, not takeover keys or task lighting.
        if (app.status.appInFront.value || !enabled || (!working && !app.journal.dock.value)) return hide()
        if (wasWorking != working) {
            held = touching
            moving = false
            removeCallbacks(longPress)
            endSwipe()
        }
        contentDescription = service.getString(when {
            working -> R.string.avatar_takeover
            paused -> R.string.avatar_paused
            else -> R.string.dock_hint
        })
        place()
        if (parent == null) {
            try {
                wm.addView(this, params)
                lastCommittedX = params.x
                lastCommittedY = params.y
                lastCommittedW = params.width
                lastCommittedH = params.height
                lastCommittedFlags = params.flags
            } catch (_: WindowManager.BadTokenException) {
                return // The service can lose its overlay token during unbind.
            }
        }
        hintIfNeeded()
        syncTicker()
        invalidate()
    }

    private fun hintIfNeeded() {
        if (!working && !position.getBoolean("dock_swipe_hint", false)) {
            position.edit().putBoolean("dock_swipe_hint", true).apply()
            Toast.makeText(service, R.string.dock_hint, Toast.LENGTH_SHORT).show()
        }
        if (working && !position.getBoolean("voice_correct_hint", false)) {
            position.edit().putBoolean("voice_correct_hint", true).apply()
            Toast.makeText(service, R.string.voice_correct_hint, Toast.LENGTH_LONG).show()
        }
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun travelHeight(height: Int) =
        (height - params.height - minOf(dp(112), height / 4)).coerceAtLeast(1)

    private var ballSize = 0
    private var ballTop = 0
    private fun place(dx: Float = 0f, dy: Float = 0f, deferCommit: Boolean = false) {
        if (!deferCommit) cancelScheduledLayoutWork()
        val size = display.sizePx()
        val shortSide = minOf(size.x, size.y) / resources.displayMetrics.density
        portraitSize = dp(AdaptiveLayout.overlayDp(shortSide, working))
        params.width = if (listening) (portraitSize * 1.36f).toInt() else portraitSize
        params.height = params.width
        val w = (size.x - params.width - dp(16)).coerceAtLeast(1)
        val h = travelHeight(size.y)
        fx = (fx + dx / w).coerceIn(0f, 1f)
        fy = (fy + dy / h).coerceIn(0f, 1f)
        params.x = if (working || moving) dp(8) + (fx * w).toInt() else if (fx < .5f) 0 else size.x - params.width
        params.y = dp(8) + (fy * h).toInt()
        ballSize = params.width
        ballTop = 0
        guide?.let {
            ballTop = minOf(params.y, (it.layoutParams.height - ballSize).coerceAtLeast(0) / 2)
            params.y -= ballTop
            params.width += it.layoutParams.width
            params.height = maxOf(ballSize, it.layoutParams.height)
            if (fx >= .5f) params.x -= it.layoutParams.width
        }
        if (parent != null) {
            if (deferCommit) scheduleLayoutCommit() else commitLayoutIfChanged()
        }
    }

    override fun onConfigurationChanged(config: android.content.res.Configuration) {
        super.onConfigurationChanged(config)
        cancelScheduledLayoutWork()
        DisplayInfo.Cache.invalidate()
        endSwipe()
        place()
    }

    private var x0 = 0f
    private var y0 = 0f
    private var moving = false
    private val slop = ViewConfiguration.get(service).scaledTouchSlop
    private var held = false

    /** Check the actual window after relayout, including system bar offsets. */
    suspend fun makeRoom(x: Float, y: Float, endX: Float, endY: Float): Boolean {
        if (app.status.showingWork != working || paused != app.prefs.policy.value.paused) refresh()
        if (paused || touching) return false
        if (parent == null) return true
        val loc = IntArray(2)
        fun hits(left: Int, top: Int) = crossesAvatar(x, y, endX, endY, left, top,
            params.width, params.height, dp(8))
        repeat(8) {
            if (touching || paused || !scope.isActive) return false
            if (parent == null) return true
            if (isAttachedToWindow && isLaidOut && !isLayoutRequested && width == params.width) {
                getLocationOnScreen(loc)
                if (!hits(loc[0], loc[1])) return true
                val size = display.sizePx()
                val dx = loc[0] - params.x
                val dy = loc[1] - params.y
                val candidates = listOf(1f - fx to fy, 0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f)
                val next = candidates.firstOrNull { (u, v) ->
                    !hits(dx + dp(8) + (u * (size.x - params.width - dp(16))).toInt(),
                        dy + dp(8) + (v * travelHeight(size.y)).toInt())
                } ?: return false
                fx = next.first
                fy = next.second
                place()
            }
            delay(20)
        }
        return false
    }

    init {
        setOnClickListener {
            when {
                working -> takeOver()
                paused && canSwipe() -> openApp()
                listening -> TalkTrigger.finishListeningNow()
                app.status.talk.value == TalkPhase.SENDING -> Unit
                linked() && !busy -> TalkTrigger.press(service)
            }
        }
        setOnLongClickListener {
            if (working && busy) {
                held = true
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                val link = MuseLinkService.instance
                if (!linked() || paused || !MuseLinkService.micReady.value || link?.talk?.correctByVoice() != true) {
                    takeOver()
                    Toast.makeText(service, R.string.voice_correct_unavailable, Toast.LENGTH_SHORT).show()
                }
                true
            } else if (!touching || !canSwipe()) false else {
                held = true
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                val hint = DockGuide(service)
                guide = hint
                val room = (display.sizePx().x - ballSize).coerceAtLeast(1)
                addView(hint, LayoutParams(minOf(dp(158), room), dp(92),
                    Gravity.CENTER_VERTICAL or (if (fx < .5f) Gravity.RIGHT else Gravity.LEFT)))
                place()
                invalidate()
                true
            }
        }
    }

    private var guide: DockGuide? = null
    private val longPress = Runnable {
        if (touching && !held && !moving && isAttachedToWindow) performLongClick()
    }

    private fun openApp() {
        service.startActivity(Intent(service, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }

    private fun canSwipe() = !app.status.appInFront.value && !working && !busy && screen.value && linked() &&
        app.prefs.agreed.value && app.journal.dock.value

    private fun endSwipe(action: DockSwipe? = null) {
        val hint = guide ?: return
        guide = null
        removeView(hint)
        place()
        invalidate()
        if (!canSwipe()) return
        when (action) {
            DockSwipe.OPEN -> openApp()
            DockSwipe.HIDE -> { app.journal.dock.value = false; refresh() }
            null -> Unit
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            if (working && busy && event.deviceId > 0 && event.device?.isVirtual == false &&
                event.isFromSource(android.view.InputDevice.SOURCE_TOUCHSCREEN)) service.externalTouch()
            return false
        }
        touching = event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelScheduledLayoutWork()
                x0 = event.rawX
                y0 = event.rawY
                moving = false
                held = false
                postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (event.actionMasked == MotionEvent.ACTION_UP) removeCallbacks(longPress)
                val dx = event.rawX - x0
                val dy = event.rawY - y0
                if (held) {
                    guide?.let {
                        val threshold = minOf(dp(36).toFloat(), y0 * .65f).coerceAtLeast(slop.toFloat())
                        val action = DockSwipe.resolve(dx, dy, threshold)
                        if (it.selectedAction != action && action != null)
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        it.selectedAction = action
                        it.dragProgress = if (abs(dx) >= abs(dy) && abs(dx) > slop) 0f else (dy / threshold).coerceIn(-1f, 1f)
                        if (event.actionMasked == MotionEvent.ACTION_UP) endSwipe(action)
                    }
                    return true
                }
                if (moving || dx * dx + dy * dy > slop * slop) {
                    removeCallbacks(longPress)
                    moving = true
                    place(dx, dy, deferCommit = event.actionMasked == MotionEvent.ACTION_MOVE)
                    x0 = event.rawX
                    y0 = event.rawY
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    if (moving) {
                        val releaseX = params.x
                        moving = false
                        if (!working) {
                            place(deferCommit = true)
                            val targetX = params.x
                            startEdgeSnap(releaseX, targetX)
                        } else {
                            place()
                        }
                        position.edit().putFloat("x", fx).putFloat("y", fy).apply()
                    } else performClick()
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                cancelScheduledLayoutWork()
                removeCallbacks(longPress)
                endSwipe()
                moving = false
                held = true
            }
        }
        return true
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bounds = RectF()
    private val clip = Path()

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        translateBall(canvas)
        drawPortrait(canvas)
        canvas.restore()
    }

    private fun translateBall(canvas: Canvas) {
        if (guide != null) canvas.translate(if (fx < .5f) 0f else (width - ballSize).toFloat(), ballTop.toFloat())
    }

    private fun drawPortrait(canvas: Canvas) {
        val side = ballSize.toFloat()
        val r = (if (listening) portraitSize.toFloat() else side) * .43f
        val c = side / 2
        val face = app.pairing.portrait.face.value
        paint.color = Color.WHITE
        canvas.drawCircle(c, c, r + dp(2), paint)
        paint.color = Color.rgb(245, 215, 180)
        canvas.drawCircle(c, c, r, paint)
        if (face != null) {
            val scale = 2 * r / maxOf(face.width, face.height)
            val w = face.width * scale / 2
            val h = face.height * scale / 2
            bounds.set(c - w, c - h, c + w, c + h)
            clip.reset()
            clip.addCircle(c, c, r, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clip)
            canvas.drawBitmap(face, null, bounds, paint)
            canvas.restore()
        } else {
            paint.color = Color.rgb(65, 43, 32)
            canvas.drawCircle(c - r * .34f, c, r * .09f, paint)
            canvas.drawCircle(c + r * .34f, c, r * .09f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = r * .06f
            canvas.drawArc(c-r*.2f, c+r*.08f, c+r*.2f, c+r*.32f, 15f, 150f, false, paint)
            paint.style = Paint.Style.FILL
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        canvas.save()
        translateBall(canvas)
        drawIndicators(canvas)
        canvas.restore()
    }

    private fun drawIndicators(canvas: Canvas) {
        val side = ballSize.toFloat()
        val c = side / 2
        if (!working) {
            if (listening) {
                wave.draw(canvas, c, app.status.micLevel, SystemClock.uptimeMillis())
            }
            if (paused) {
                paint.color = 0xffb45a00.toInt()
                canvas.drawCircle(side * .8f, side * .8f, side * .13f, paint)
                paint.color = Color.WHITE
                for (x in listOf(.75f, .82f))
                    canvas.drawRect(side * x, side * .74f, side * (x + .035f), side * .86f, paint)
            }
            syncTicker()
            return
        }
        val accent = 0xffcd283e.toInt()
        paint.color = accent
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = side * .04f
        paint.alpha = if (MotionEasing.shouldAnimate()) {
            170 + (80 * kotlin.math.sin(SystemClock.uptimeMillis() * .005)).toInt()
        } else 220
        canvas.drawCircle(c, c, side * .46f, paint)
        paint.style = Paint.Style.FILL
        val b = side * .8f
        val s = side * .064f
        paint.color = Color.WHITE
        canvas.drawCircle(b, b, s * 2.6f, paint)
        paint.color = accent
        canvas.drawCircle(b, b, s * 2.2f, paint)
        paint.color = Color.WHITE
        canvas.drawRoundRect(b - s, b - s, b + s, b + s, s * .2f, s * .2f, paint)
        syncTicker()
    }
}
