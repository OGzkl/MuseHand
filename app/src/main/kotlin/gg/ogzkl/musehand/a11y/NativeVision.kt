package gg.ogzkl.musehand.a11y

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.*
import gg.ogzkl.musehand.core.command.*
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Collections
import java.util.WeakHashMap

internal class NativeVision(private val context: Context) {
    @Volatile private var glyphs: GlyphModel? = null
    @Synchronized private fun model() = glyphs ?: context.assets.open("ui-glyphs.bin").buffered()
        .use { GlyphModel(DataInputStream(it)) }.also { glyphs = it }
    private val handler = Handler(Looper.getMainLooper())
    private class Cached(val scope: String, val region: OcrRegion, val hash: ByteArray,
        val lines: List<ScreenItem>, val time: Long)
    @Volatile private var recent: Cached? = null
    private val purge = Runnable { recent = null }

    init {
        synchronized(instances) { instances[this] = Unit }
    }

    @Synchronized fun trimMemory() {
        glyphs = null
        handler.removeCallbacks(purge)
        recent = null
    }

    private var nextForecast = 0L
    private var forecastHot = false

    @Synchronized private fun thermalForecast(power: PowerManager): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (now >= nextForecast) {
            nextForecast = now + 10_000L
            val headroom = runCatching { power.getThermalHeadroom(THERMAL_FORECAST_SEC) }.getOrNull()
            if (headroom != null && headroom.isFinite()) forecastHot = headroom >= THERMAL_HEADROOM_THRESHOLD
        }
        return forecastHot
    }

    internal fun constrained(): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        val manager = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        val headroomHot = thermalForecast(power)
        return manager.isLowRamDevice || memory.lowMemory || power.isPowerSaveMode || !power.isInteractive ||
            headroomHot ||
            (Build.VERSION.SDK_INT >= 29 && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE)
    }

    fun prepareOcr() {
        if (!constrained()) LocalOcr.prepare()
    }

    suspend fun analyze(image: Bitmap, v: VisionRequest, valid: () -> Boolean): String? =
        analyze(image, v, valid, takeOwnership = false, onConsumed = {})

    suspend fun analyze(
        image: Bitmap,
        v: VisionRequest,
        valid: () -> Boolean,
        takeOwnership: Boolean,
        onConsumed: () -> Unit,
    ): String? {
        val start = SystemClock.elapsedRealtime()
        v.width = image.width
        v.height = image.height
        if (!valid()) return "screen_changed"
        v.reduced = constrained()
        if (v.inspect) {
            v.grid = grid(image, highDetail = v.highDetail && (!v.reduced || v.scope=="local_check"))
            if (!v.reduced && v.targets.isNotEmpty()) v.icons = model().candidates(image, v)
        }
        if (v.ocr) {
            val region = OcrRegion.parse(v.region, image.width, image.height) ?: return "invalid_ocr_region"
            if (v.reduced && (region.right - region.left).toLong() * (region.bottom - region.top) > 480000)
                return "power_or_memory_limit"
            val cacheable = !v.reduced && v.scope.isNotBlank()
            val hashStart = SystemClock.elapsedRealtime()
            val digest = if (cacheable) fingerprint(image, region) else null
            v.digestMs = SystemClock.elapsedRealtime()-hashStart
            val hit = recent?.takeIf { digest != null && it.scope == v.scope && it.region == region &&
                start - it.time in 0..3000 && digest.contentEquals(it.hash) }
            if (!valid()) return "screen_changed"
            v.reused = hit != null
            if (hit != null) v.ocrSource = "pixels"
            val recognizeStart = SystemClock.elapsedRealtime()
            val lines = hit?.lines ?: LocalOcr.native(image, region, source = { v.ocrSource = it }, takeOwnership = takeOwnership && !v.encode, onConsumed = onConsumed)
            if (!valid()) return "screen_changed"
            v.recognizeMs = SystemClock.elapsedRealtime()-recognizeStart
            if (lines != null && ScreenSafety.risky(lines)) {
                recent = null
                return "protected_content"
            }
            v.lines = lines
            if (hit == null && digest != null && lines != null) {
                recent = Cached(v.scope, region, digest, lines, SystemClock.elapsedRealtime())
                handler.removeCallbacks(purge)
                handler.postDelayed(purge, 3000)
            }
        }
        v.elapsed = SystemClock.elapsedRealtime() - start
        return null
    }

    companion object {
        private const val THERMAL_FORECAST_SEC = 10
        private const val THERMAL_HEADROOM_THRESHOLD = 0.80f
        private val instances = Collections.synchronizedMap(WeakHashMap<NativeVision, Unit>())

        fun trimMemoryAll() {
            val snapshot = synchronized(instances) { instances.keys.toList() }
            snapshot.forEach { it.trimMemory() }
        }
        /** Exact ROI digest, bounded scratch space even for full frames. */
        fun fingerprint(image: Bitmap, region: OcrRegion): ByteArray {
            val sha = MessageDigest.getInstance("SHA-256")
            val width = region.right - region.left
            val height = region.bottom - region.top
            val rows = minOf(height, maxOf(1, 32768 / width))
            val buffer = IntArray(width * rows)
            val bytes = ByteBuffer.allocate(maxOf(16,buffer.size * 4)).order(ByteOrder.nativeOrder())
            bytes.putInt(region.left).putInt(region.top).putInt(width).putInt(height)
            sha.update(bytes.array(),0,16)
            bytes.clear()
            val ints = bytes.asIntBuffer()
            for (y in region.top until region.bottom step rows) {
                val n = minOf(rows, region.bottom - y)
                image.getPixels(buffer,0,width,region.left,y,width,n)
                ints.clear()
                ints.put(buffer,0,width*n)
                sha.update(bytes.array(),0,width*n*4)
            }
            return sha.digest()
        }

        fun grid(image: Bitmap, highDetail: Boolean = false): IntArray {
            if (highDetail) {
                // High-detail 64x96 + 4x4 box average for visual stability checks, weak-semantic pages, and explicit compare.
                val small = Bitmap.createScaledBitmap(image, 64, 96, true)
                val data = IntArray(64 * 96)
                small.getPixels(data, 0, 64, 0, 0, 64, 96)
                if (small !== image) small.recycle()
                return IntArray(384) { i ->
                    var r = 0; var g = 0; var b = 0
                    val origin = (i shr 4) * 256 + (i and 15) * 4
                    for (y in 0..3) {
                        val row = origin + y * 64
                        for (x in 0..3) {
                            val c = data[row + x]
                            r += c shr 16 and 255
                            g += c shr 8 and 255
                            b += c and 255
                        }
                    }
                    ((r shr 4) shl 16) or ((g shr 4) shl 8) or (b shr 4)
                }
            }
            // Low-cost 32x48 + 2x2 box average for routine/thermal-constrained pages.
            val small = Bitmap.createScaledBitmap(image, 32, 48, true)
            val data = IntArray(32 * 48)
            small.getPixels(data, 0, 32, 0, 0, 32, 48)
            if (small !== image) small.recycle()
            return IntArray(384) { i ->
                val origin = (i shr 4) * 64 + (i and 15) * 2
                val c0 = data[origin]
                val c1 = data[origin + 1]
                val c2 = data[origin + 32]
                val c3 = data[origin + 33]
                val r = ((c0 shr 16 and 255) + (c1 shr 16 and 255) + (c2 shr 16 and 255) + (c3 shr 16 and 255)) shr 2
                val g = ((c0 shr 8 and 255) + (c1 shr 8 and 255) + (c2 shr 8 and 255) + (c3 shr 8 and 255)) shr 2
                val b = ((c0 and 255) + (c1 and 255) + (c2 and 255) + (c3 and 255)) shr 2
                (r shl 16) or (g shl 8) or b
            }
        }
    }
}
