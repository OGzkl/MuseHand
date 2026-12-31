package gg.ogzkl.musehand.a11y

import android.graphics.BitmapFactory
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import gg.ogzkl.musehand.core.command.ScreenItem
import gg.ogzkl.musehand.core.command.Screenshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** The async recognizer owns its input until ML Kit finishes, even on cancellation. */
internal object LocalOcr {
    private val permits = java.util.concurrent.Semaphore(2)
    private val handler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var receipt: ((Boolean) -> Unit)? = null
    private fun settle(consumed: Boolean) {
        val notify = receipt
        receipt = null
        runCatching { notify?.invoke(consumed) }
    }
    private var preloaded = false
    private var lastAttempt: Long? = null
    private var warm: TextRecognizer? = null
    private val close = Runnable { synchronized(this) {
        settle(false)
        warm?.close()
        warm = null
    } }
    /** Immediately closes the warm ML Kit recognizer under OS memory trim to prevent LMKD kills of target apps. */
    fun trimMemory() = synchronized(this) {
        handler.removeCallbacks(close)
        settle(false)
        warm?.close()
        warm = null
    }

    /** Initialize lazily in parallel with screenshot acquisition, without feeding dummy images. */
    @Synchronized fun prepare(callback: ((Boolean) -> Unit)? = null): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (permits.availablePermits() == 0 || warm != null || lastAttempt?.let { now - it in 0..29999L } == true) return false
        lastAttempt = now
        return runCatching { release(acquire()); preloaded = true; receipt = callback }.isSuccess
    }

    @Synchronized private fun acquire(source: (String) -> Unit = {}): TextRecognizer {
        val cached = warm
        settle(cached != null && preloaded)
        source(if (cached == null) "cold" else if (preloaded) "preloaded" else "recognizer")
        preloaded = false
        warm = null
        handler.removeCallbacks(close)
        return cached ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }
    @Synchronized private fun release(client: TextRecognizer) {
        settle(false)
        warm?.close()
        warm = client
        preloaded = false
        handler.removeCallbacks(close)
        handler.postDelayed(close, 15000L)
    }
    suspend fun read(image: Screenshot.Jpeg, region: gg.ogzkl.musehand.core.command.OcrRegion): List<ScreenItem>? = withContext(Dispatchers.Default) {
        if (region.left != 0 || region.top != 0 || region.right != image.width || region.bottom != image.height) {
            val roi = runCatching {
                @Suppress("DEPRECATION")
                val decoder = android.graphics.BitmapRegionDecoder.newInstance(image.bytes,0,image.bytes.size,false)
                    ?: return@runCatching null
                try {
                    if (decoder.width != image.width || decoder.height != image.height) return@runCatching null
                    decoder.decodeRegion(android.graphics.Rect(region.left,region.top,region.right,region.bottom),null)
                } finally { decoder.recycle() }
            }.getOrNull()
            if (roi != null) return@withContext recognize(roi,region,reuse=true)
        }
        val full = BitmapFactory.decodeByteArray(image.bytes, 0, image.bytes.size) ?: return@withContext null
        if (full.width != image.width || full.height != image.height) {
            full.recycle()
            return@withContext null
        }
        val bitmap = android.graphics.Bitmap.createBitmap(full, region.left, region.top,
            region.right - region.left, region.bottom - region.top)
        if (bitmap !== full) full.recycle()
        recognize(bitmap, region, reuse = true)
    }

    suspend fun native(
        full: android.graphics.Bitmap,
        region: gg.ogzkl.musehand.core.command.OcrRegion,
        takeOwnership: Boolean = false,
        onConsumed: () -> Unit = {},
        source: (String) -> Unit = {},
    ): List<ScreenItem>? {
        val crop = android.graphics.Bitmap.createBitmap(full, region.left, region.top,
            region.right - region.left, region.bottom - region.top)
        val input = if (crop === full) {
            if (takeOwnership) {
                onConsumed()
                full
            } else {
                full.copy(android.graphics.Bitmap.Config.ARGB_8888, false) ?: return null
            }
        } else {
            crop
        }
        return recognize(input, region, reuse = true, source = source)
    }

    private suspend fun recognize(bitmap: android.graphics.Bitmap,
        region: gg.ogzkl.musehand.core.command.OcrRegion, reuse: Boolean = false, source: (String) -> Unit = {}): List<ScreenItem>? {
        if (!permits.tryAcquire()) { bitmap.recycle(); return null }
        return withTimeoutOrNull(6000L) {
            suspendCancellableCoroutine { continuation ->
                try {
                    val client = if (reuse) acquire(source) else TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                    try {
                        client.process(InputImage.fromBitmap(bitmap, 0)).addOnCompleteListener { task ->
                            val lines = if (!task.isSuccessful) null else task.result.textBlocks.asSequence()
                                .flatMap { it.lines.asSequence() }.mapNotNull { line ->
                                    val box = line.boundingBox ?: return@mapNotNull null
                                    if (box.isEmpty || line.text.isBlank()) return@mapNotNull null
                                    region.line(line.text, box.left, box.top, box.right, box.bottom)
                                }.take(40).toList()
                            if (reuse && task.isSuccessful && continuation.isActive) release(client) else client.close()
                            bitmap.recycle()
                            permits.release()
                            continuation.resume(lines)
                        }
                    } catch (e: Exception) {
                        client.close()
                        throw e
                    }
                } catch (_: Exception) {
                    bitmap.recycle()
                    permits.release()
                    continuation.resume(null)
                }
            }
        }
    }
}
