package gg.ogzkl.musehand.ui

import android.content.Context
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import gg.ogzkl.musehand.ui.motion.MotionEasing
import gg.ogzkl.musehand.ui.motion.MotionTokens
import gg.ogzkl.musehand.ui.perf.UiPerfMonitor
import java.io.File
import java.util.concurrent.Executors

/** Video stays transparent until its first frame. Never request audio focus or keep the display awake (P1-07, P1-08). */
internal class MotionView(context: Context, private val loop: Boolean = false,
    private val onFinished: () -> Unit = {},
    private val onStarted: (File) -> Unit = {}) : TextureView(context), TextureView.SurfaceTextureListener {
    private var clip: File? = null
    private var player: MediaPlayer? = null
    private var visible = false
    private var retries = 0
    private var prepareStartNs = 0L
    private val retry = Runnable { play() }

    private fun playbackFailed() {
        release()
        if (loop && visible && retries < 3) {
            postDelayed(retry, 250L shl retries++)
        }
    }

    init {
        alpha = 0f
        isOpaque = false
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setOval(0, 0, width, height)
        }
        clipToOutline = true
        surfaceTextureListener = this
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun show(file: File?) {
        if (clip == file) return
        release()
        clip = file
        retries = 0
        play()
    }

    private fun release() {
        removeCallbacks(retry)
        animate().cancel()
        alpha = 0f
        val old = player
        player = null
        prepareStartNs = 0L
        if (old != null) {
            runCatching {
                old.setOnCompletionListener(null)
                old.setOnErrorListener(null)
                old.setOnPreparedListener(null)
                old.setOnInfoListener(null)
                old.setSurface(null)
            }
            // P1-07: Offload blocking MediaPlayer.release() Binder IPC off the UI thread.
            releaseExecutor.execute {
                UiPerfMonitor.trace("Avatar.release") {
                    runCatching { old.release() }
                }
            }
        }
    }

    private fun play() {
        val file = clip ?: return
        if (!visible || player != null || !MotionEasing.shouldAnimate()) return
        val texture = surfaceTexture ?: return
        try {
            val mp = MediaPlayer()
            player = mp
            prepareStartNs = SystemClock.elapsedRealtimeNanos()
            val surface = Surface(texture)
            try { mp.setSurface(surface) } finally { surface.release() }
            mp.setVolume(0f, 0f)
            mp.isLooping = loop
            mp.setOnCompletionListener {
                if (!loop && player === it) {
                    val ended = it
                    animate().alpha(0f).setDuration(MotionTokens.VIDEO_END_FADE_MS.toLong()).withEndAction {
                        if (player === ended) {
                            release()
                            onFinished()
                        }
                    }.start()
                }
            }
            mp.setOnErrorListener { p, _, _ ->
                if (player === p) playbackFailed()
                true
            }
            mp.setOnPreparedListener {
                if (player === it) {
                    if (prepareStartNs > 0L) {
                        val ms = ((SystemClock.elapsedRealtimeNanos() - prepareStartNs) / 1_000_000L).coerceAtLeast(0L)
                        UiPerfMonitor.recordDuration("Avatar.prepare", ms)
                    }
                    try { it.start() } catch (_: IllegalStateException) { playbackFailed() }
                }
            }
            mp.setOnInfoListener { p, what, _ ->
                if (p === player && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    if (prepareStartNs > 0L) {
                        val ms = ((SystemClock.elapsedRealtimeNanos() - prepareStartNs) / 1_000_000L).coerceAtLeast(0L)
                        UiPerfMonitor.recordDuration("Avatar.firstFrame", ms)
                    }
                    if (loop) alpha = 1f
                    else animate().alpha(1f).setDuration(MotionTokens.VIDEO_REVEAL_MS.toLong())
                        .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator()).start()
                    onStarted(file)
                    if (gg.ogzkl.musehand.BuildConfig.DEBUG)
                        android.util.Log.i("MHMotion", "render " + file.name.substringBefore('-') +
                            if (parent is gg.ogzkl.musehand.a11y.MuseCompanion) " overlay" else " chat")
                }
                false
            }
            mp.setDataSource(file.path)
            mp.prepareAsync()
        } catch (_: Exception) { playbackFailed() }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        if (visible) play() else release()
    }

    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) = play()
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) = Unit
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) = Unit
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
        release()
        return true
    }
    override fun onDetachedFromWindow() {
        visible = false
        release()
        super.onDetachedFromWindow()
    }

    private companion object {
        val releaseExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "mh-player-release").apply { isDaemon = true }
        }
    }
}
