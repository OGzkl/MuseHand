// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y

import android.graphics.Bitmap
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderNode
import android.media.ImageReader
import android.os.Build
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer

internal class FrameScaler {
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

    @RequiresApi(Build.VERSION_CODES.Q)
    fun scale(hardware: Bitmap, dstW: Int, dstH: Int): Bitmap? {
        return synchronized(gpuLock) {
            runCatching {
                val pool = gpuPool?.takeIf { it.w == dstW && it.h == dstH } ?: run {
                    gpuPool?.close()
                    GpuDownscaler(dstW, dstH).also { gpuPool = it }
                }
                val canvas = pool.node.beginRecording(dstW, dstH)
                canvas.drawBitmap(hardware, null, pool.dstRect, pool.paint)
                pool.node.endRecording()
                check(pool.renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()==0)
                val image = pool.reader.acquireLatestImage() ?: return@runCatching null
                try {
                    val plane = image.planes[0]
                    val pixelStride = plane.pixelStride
                    check(pixelStride==4)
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
}
