// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y

import android.accessibilityservice.AccessibilityService
import gg.ogzkl.musehand.museHand
import android.graphics.Bitmap
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Build
import android.os.SystemClock
import android.view.Display
import androidx.annotation.RequiresApi
import gg.ogzkl.musehand.core.command.Screenshot
import gg.ogzkl.musehand.core.command.ShotRequest
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine

/** Screenshots through the accessibility service (Android 11+), targeting the 540 px short-side sweet spot. */
class Screenshotter(private val service: AccessibilityService) {
    private val vision by lazy { NativeVision(service) }
    private val executor = Dispatchers.Default.asExecutor()
    @Volatile private var lastShotUptimeMs = 0L
    private val gpuLock = Any()
    private var gpuPool: GpuDownscaler? = null

    private class GpuDownscaler(val w: Int, val h: Int) {
        val reader: ImageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val renderer: HardwareRenderer = HardwareRenderer().apply { setSurface(reader.surface) }
        val node: RenderNode = RenderNode("MuseHandDownscale").apply { setPosition(0, 0, w, h) }
        val paint: Paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val dstRect: Rect = Rect(0, 0, w, h)
        var packed: ByteBuffer? = null
        var rowBytes: ByteArray? = null

        init {
            renderer.setContentRoot(node)
        }

        fun close() {
            runCatching { renderer.destroy() }
            runCatching { reader.close() }
            packed = null
            rowBytes = null
        }
    }

    fun release() {
        synchronized(gpuLock) {
            gpuPool?.close()
            gpuPool = null
        }
    }

    suspend fun jpeg(request: ShotRequest): Screenshot = kotlinx.coroutines.coroutineScope {
        if (request.vision?.ocr == true && request.valid() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            launch(Dispatchers.Default) { vision.prepareOcr() }
        capture(request)
    }

    private suspend fun capture(request: ShotRequest): Screenshot {
        var attempts = 1
        if (!request.valid()) return Screenshot.Unavailable("screen_changed")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return Screenshot.Unavailable("api_level")
        // Respect Android's 333 ms takeScreenshot rate limit proactively instead of failing and sleeping 400 ms.
        val waitMs = MIN_INTERVAL_MS - (SystemClock.uptimeMillis() - lastShotUptimeMs)
        if (lastShotUptimeMs > 0L && waitMs > 0L) {
            delay(waitMs)
            if (!request.valid()) return Screenshot.Unavailable("screen_changed")
        }
        if (service is PilotAccessibilityService && service.museHand.preparationMode()==gg.ogzkl.musehand.core.command.PrepMode.AUTO &&
            request.vision==null && request.crop==null && vision.constrained()) request.reduceResolution=true
        val gpuDownscale = request.crop == null && request.vision?.ocr != true
        var shot = take(gpuDownscale)
        // Fallback retry if another call or OS jitter still triggered rate limiting.
        if (shot is Shot.Failed && shot.code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            val retryWait = (MIN_INTERVAL_MS - (SystemClock.uptimeMillis() - lastShotUptimeMs)).coerceIn(80L, RETRY_MS)
            delay(retryWait)
            if (!request.valid()) return Screenshot.Unavailable("screen_changed")
            attempts++
            shot = take(gpuDownscale)
        }
        return when (shot) {
            is Shot.Taken -> process(shot.bitmap, request, attempts)
            is Shot.Failed -> Screenshot.Unavailable(reason(shot.code))
        }
    }

    private suspend fun process(image: Bitmap, request: ShotRequest, attempts: Int): Screenshot {
        var owned = true
        try {
            if (request.crop != null) {
                val roi = gg.ogzkl.musehand.core.command.OcrRegion.parse(request.crop, image.width, image.height)
                    ?: return Screenshot.Unavailable("invalid_region")
                val width = roi.right - roi.left
                val height = roi.bottom - roi.top
                val density = DisplayInfo(service).density().toDouble()
                request.cropDp = gg.ogzkl.musehand.core.command.ScreenItem("", roi.left / density,
                    roi.top / density, roi.right / density, roi.bottom / density)
                val cropped = Bitmap.createBitmap(image, roi.left, roi.top, width, height)
                if (cropped === image) owned = false
                return FrameEncoder.encode(cropped, request, attempts)
            }
            val v = request.vision
            if (v != null) {
                val error = vision.analyze(image, v, request.valid, takeOwnership = !v.encode) { owned = false }
                if (error != null) return Screenshot.Unavailable(error)
                if (!request.valid()) return Screenshot.Unavailable("screen_changed")
                if (!v.encode) return Screenshot.Local(v.width, v.height, attempts)
            }
            owned = false
            return FrameEncoder.encode(image, request, attempts)
        } finally {
            if (owned && !image.isRecycled) image.recycle()
        }
    }

    private sealed class Shot {
        class Taken(val bitmap: Bitmap) : Shot()
        class Failed(val code: Int) : Shot()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun take(gpuDownscale: Boolean): Shot = suspendCancellableCoroutine { cont ->
        val window=fullScreenWindow()
        val callback = object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                lastShotUptimeMs = SystemClock.uptimeMillis()
                val buffer = result.hardwareBuffer
                val software = try {
                    if (!cont.isActive) return
                    if (window!=null && (window!=fullScreenWindow() || buffer.width!=window.width || buffer.height!=window.height)) {
                        cont.resume(Shot.Failed(-2)) { _,_,_-> }
                        return
                    }
                    val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                    try {
                        if (hardware == null) null
                        else (if (gpuDownscale) downscaleOnGpu(hardware, buffer) else null)
                            ?: hardware.copy(Bitmap.Config.ARGB_8888, false)
                    } finally {
                        hardware?.recycle()
                    }
                } catch (_: RuntimeException) {
                    null
                } finally {
                    buffer.close()
                }
                val value: Shot = if (software != null) Shot.Taken(software) else Shot.Failed(-1)
                cont.resume(value) { _, lost, _ -> (lost as? Shot.Taken)?.bitmap?.recycle() }
            }

            override fun onFailure(errorCode: Int) {
                if (cont.isActive) cont.resume(Shot.Failed(errorCode))
            }
        }
        if (Build.VERSION.SDK_INT>=34 && window!=null) service.takeScreenshotOfWindow(window.id,executor,callback)
        else service.takeScreenshot(Display.DEFAULT_DISPLAY,executor,callback)
    }

    // Only identity transforms are safe with the existing full-display coordinate contract.
    private data class Window(val id:Int,val width:Int,val height:Int,val rotation:Int)
    internal fun canCaptureWindowDirectly(): Boolean = fullScreenWindow() != null

    private fun fullScreenWindow():Window? {
        if (Build.VERSION.SDK_INT<34 || service !is PilotAccessibilityService ||
            service.museHand.preparationMode() !in setOf(gg.ogzkl.musehand.core.command.PrepMode.AUTO,gg.ogzkl.musehand.core.command.PrepMode.L2)) return null
        return runCatching {
            val windows=service.windows
            val target=windows.singleOrNull { it.type==android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                ?: return null
            if (!target.isActive || target.displayId!=Display.DEFAULT_DISPLAY ||
                windows.any { it.type==android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                    (it.id!=target.id && it.type!=android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                        it.layer>target.layer && (it.isFocused || it.isActive)) }) return null
            val rect=Rect().also(target::getBoundsInScreen)
            val display=DisplayInfo(service)
            val px=display.sizePx()
            if (rect!=Rect(0,0,px.x,px.y)) return null
            Window(target.id,px.x,px.y,display.rotation())
        }.getOrNull()
    }

    /**
     * Downscales the hardware buffer to the 540 px short-side target directly on the GPU via [HardwareRenderer]
     * before CPU readback, cutting UBWC detiling + DDR readback traffic by ~4x-9x on FHD+/QHD+ displays.
     * Falls back cleanly to standard software copy if the device driver declines offscreen rendering.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun downscaleOnGpu(hardware: Bitmap, buffer: HardwareBuffer): Bitmap? {
        val srcW = buffer.width
        val srcH = buffer.height
        val (dstW, dstH) = FrameEncoder.targetSize(srcW, srcH, ShotRequest.CAPTURE_SIDE)
        if (dstW >= srcW && dstH >= srcH) return null
        return synchronized(gpuLock) {
            runCatching {
                val pool = gpuPool?.takeIf { it.w == dstW && it.h == dstH } ?: run {
                    gpuPool?.close()
                    GpuDownscaler(dstW, dstH).also { gpuPool = it }
                }
                val canvas = pool.node.beginRecording(dstW, dstH)
                canvas.drawBitmap(hardware, null, pool.dstRect, pool.paint)
                pool.node.endRecording()
                pool.renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
                val image = pool.reader.acquireLatestImage() ?: return@runCatching null
                try {
                    val plane = image.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * dstW
                    val out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
                    val srcBuf = plane.buffer
                    srcBuf.rewind()
                    if (rowPadding == 0) {
                        out.copyPixelsFromBuffer(srcBuf)
                    } else {
                        val packed = pool.packed ?: ByteBuffer.allocateDirect(dstW * dstH * 4).also { pool.packed = it }
                        val rowBytes = pool.rowBytes ?: ByteArray(dstW * 4).also { pool.rowBytes = it }
                        packed.clear()
                        for (y in 0 until dstH) {
                            srcBuf.position(y * rowStride)
                            srcBuf.get(rowBytes, 0, dstW * 4)
                            packed.put(rowBytes)
                        }
                        packed.rewind()
                        out.copyPixelsFromBuffer(packed)
                    }
                    out
                } finally {
                    image.close()
                }
            }.onFailure {
                gpuPool?.close()
                gpuPool = null
            }.getOrNull()
        }
    }

    private fun reason(code: Int): String = when (code) {
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "rate_limited"
        SECURE_WINDOW -> "secure_window"
        -2 -> "screen_changed"
        else -> "failed"
    }

    private companion object {
        const val MIN_INTERVAL_MS = 340L
        const val RETRY_MS = 350L
        /** Android 14 refuses capture of a FLAG_SECURE window. */
        const val SECURE_WINDOW = 6
    }
}

internal object FrameEncoder {
    fun targetSize(width: Int, height: Int, maxSide: Int): Pair<Int, Int> {
        val shortCap = maxSide.toDouble() * ShotRequest.TARGET_SHORT_SIDE / ShotRequest.CAPTURE_SIDE
        val ratio = minOf(
            1.0,
            maxSide.toDouble() / maxOf(width, height),
            shortCap / minOf(width, height),
        )
        if (ratio >= 1.0) return width to height
        return (width * ratio).toInt().coerceAtLeast(1) to (height * ratio).toInt().coerceAtLeast(1)
    }

    suspend fun encode(bitmap: Bitmap, request: ShotRequest, attempts: Int): Screenshot {
        var scaled = bitmap
        var annotated: Bitmap? = null
        var side = 0
        val context = currentCoroutineContext()
        return try {
            val out = ByteArrayOutputStream()
            request.fit(attempts) { maxSide, quality ->
                context.ensureActive()
                if (side != maxSide) {
                    if (annotated != null && annotated !== scaled && annotated !== bitmap) annotated?.recycle()
                    annotated = null
                    if (scaled !== bitmap) scaled.recycle()
                    val (w, h) = if (request.crop == null) targetSize(bitmap.width, bitmap.height, maxSide)
                    else {
                        val scale = minOf(1.0, minOf(1080, maxSide).toDouble() / maxOf(bitmap.width, bitmap.height))
                        (bitmap.width * scale).toInt().coerceAtLeast(1) to (bitmap.height * scale).toInt().coerceAtLeast(1)
                    }
                    scaled = if (w == bitmap.width && h == bitmap.height) bitmap
                    else Bitmap.createScaledBitmap(bitmap, w, h, true)
                    side = maxSide
                    val viewport = request.viewportDp
                    if (request.marks.isNotEmpty() && viewport != null && request.crop == null) {
                        annotated = drawMarks(scaled, request.marks, viewport)
                    }
                }
                val target = annotated ?: scaled
                out.reset()
                if (!target.compress(Bitmap.CompressFormat.JPEG, (quality * 100).toInt().coerceIn(1, 100), out))
                    Screenshot.Unavailable("encode_failed")
                else Screenshot.Jpeg(out.toByteArray(), target.width, target.height)
            }
        } finally {
            if (annotated != null && annotated !== scaled && annotated !== bitmap && !annotated!!.isRecycled) annotated!!.recycle()
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
        }
    }

    /** Draws minimal Set-of-Mark numbered corner tags on a copy of the JPEG frame without mutating the source bitmap. */
    private fun drawMarks(src: Bitmap, marks: List<gg.ogzkl.musehand.core.command.ScreenItem>, viewportDp: gg.ogzkl.musehand.core.command.Point): Bitmap {
        if (viewportDp.x <= 0 || viewportDp.y <= 0) return src
        val copy = src.copy(Bitmap.Config.ARGB_8888, true) ?: return src
        val canvas = android.graphics.Canvas(copy)
        val sx = copy.width.toFloat() / viewportDp.x.toFloat()
        val sy = copy.height.toFloat() / viewportDp.y.toFloat()
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFF3B30.toInt()
            style = Paint.Style.STROKE
            strokeWidth = maxOf(1.5f, copy.width / 360f)
        }
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xDD111111.toInt()
            style = Paint.Style.FILL
        }
        val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = maxOf(11f, copy.width / 42f)
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val pad = stroke.strokeWidth * 2f
        val fm = fg.fontMetrics
        marks.forEachIndexed { i, item ->
            val l = (item.left.toFloat() * sx).coerceIn(0f, copy.width - 1f)
            val t = (item.top.toFloat() * sy).coerceIn(0f, copy.height - 1f)
            val r = (item.right.toFloat() * sx).coerceIn(l + 1f, copy.width.toFloat())
            val b = (item.bottom.toFloat() * sy).coerceIn(t + 1f, copy.height.toFloat())
            canvas.drawRect(l, t, r, b, stroke)
            val label = "${i + 1}"
            val tw = fg.measureText(label) + pad * 2.5f
            val th = (fm.descent - fm.ascent) + pad
            val bx = l.coerceAtMost(copy.width - tw)
            val by = (t - th).coerceAtLeast(0f)
            canvas.drawRect(bx, by, bx + tw, by + th, bg)
            canvas.drawText(label, bx + tw / 2f, by + pad / 2f - fm.ascent, fg)
        }
        return copy
    }
}
