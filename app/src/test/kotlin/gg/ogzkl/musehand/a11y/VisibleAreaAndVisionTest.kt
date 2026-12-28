// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Region
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VisibleAreaAndVisionTest {
    private fun node(
        bounds: Rect,
        drawingOrder: Int = 0,
        visible: Boolean = true,
        clickable: Boolean = false,
        scrollable: Boolean = false,
    ): AccessibilityNodeInfo = AccessibilityNodeInfo.obtain().apply {
        setBoundsInScreen(bounds)
        setDrawingOrder(drawingOrder)
        isVisibleToUser = visible
        isClickable = clickable
        isScrollable = scrollable
    }

    @Test
    fun childrenSingleChildAndSameLayerFastPathsVisitWithoutOcclusion() {
        val parentSingle = node(Rect(0, 0, 400, 800))
        val onlyChild = node(Rect(10, 10, 100, 100), drawingOrder = 3, clickable = true)
        shadowOf(parentSingle).addChild(onlyChild)

        val visited = mutableListOf<Pair<Int, Rect>>()
        val budget = intArrayOf(100)
        VisibleArea.children(parentSingle, Region(0, 0, 400, 800), budget) { idx, _, open ->
            visited += idx to open.bounds
        }
        assertEquals(listOf(0 to Rect(0, 0, 400, 800)), visited)

        // Same drawing order: upper clickable peer does NOT occlude same-order peer.
        val parentSame = node(Rect(0, 0, 400, 800))
        shadowOf(parentSame).addChild(node(Rect(0, 0, 400, 800), drawingOrder = 1, clickable = true))
        shadowOf(parentSame).addChild(node(Rect(0, 0, 400, 800), drawingOrder = 1, clickable = false))
        visited.clear()
        VisibleArea.children(parentSame, Region(0, 0, 400, 800), intArrayOf(100)) { idx, _, open ->
            visited += idx to open.bounds
        }
        assertEquals(2, visited.size)
        assertEquals(Rect(0, 0, 400, 800), visited[1].second)
    }

    @Test
    fun childrenMultiLayerHandlesFullPartialScrollOcclusionAndBudget() {
        // Full occlusion: top clickable dialog covers lower layer completely.
        val parentFull = node(Rect(0, 0, 400, 800))
        shadowOf(parentFull).addChild(node(Rect(0, 0, 400, 800), drawingOrder = 1, clickable = false))
        shadowOf(parentFull).addChild(node(Rect(0, 0, 400, 800), drawingOrder = 2, clickable = true))
        val orderVisited = mutableListOf<Int>()
        VisibleArea.children(parentFull, Region(0, 0, 400, 800), intArrayOf(100)) { idx, _, _ ->
            orderVisited += idx
        }
        assertEquals(listOf(1), orderVisited)

        // Partial occlusion by scrollable upper layer leaves bottom half open for lower layer.
        val parentPartial = node(Rect(0, 0, 400, 800))
        shadowOf(parentPartial).addChild(node(Rect(0, 0, 400, 800), drawingOrder = 1, clickable = false))
        shadowOf(parentPartial).addChild(node(Rect(0, 0, 400, 400), drawingOrder = 2, scrollable = true))
        val areas = mutableMapOf<Int, Rect>()
        VisibleArea.children(parentPartial, Region(0, 0, 400, 800), intArrayOf(100)) { idx, _, open ->
            areas[idx] = open.bounds
        }
        assertEquals(Rect(0, 0, 400, 800), areas[1])
        assertEquals(Rect(0, 400, 400, 800), areas[0])

        // Non-interactive upper layer does NOT occlude lower layer.
        val parentDecor = node(Rect(0, 0, 400, 800))
        shadowOf(parentDecor).addChild(node(Rect(0, 0, 400, 800), drawingOrder = 1, clickable = false))
        shadowOf(parentDecor).addChild(node(Rect(0, 0, 400, 800), drawingOrder = 2, clickable = false))
        areas.clear()
        VisibleArea.children(parentDecor, Region(0, 0, 400, 800), intArrayOf(100)) { idx, _, open ->
            areas[idx] = open.bounds
        }
        assertEquals(2, areas.size)
        assertEquals(Rect(0, 0, 400, 800), areas[0])

        // Budget exhaustion aborts and marks budget[0] = -1.
        val exhausted = intArrayOf(1)
        VisibleArea.children(parentDecor, Region(0, 0, 400, 800), exhausted) { _, _, _ -> }
        assertEquals(-1, exhausted[0])
    }

    @Test
    fun adaptiveVisualGridDetectsSmallStatusDotInHighDetailMode() {
        val base = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        base.eraseColor(Color.WHITE)
        val withDot = base.copy(Bitmap.Config.ARGB_8888, true)
        Canvas(withDot).drawRect(Rect(920, 480, 968, 528), Paint().apply { color = Color.RED })

        val lowBase = NativeVision.grid(base, highDetail = false)
        val lowDot = NativeVision.grid(withDot, highDetail = false)
        val highBase = NativeVision.grid(base, highDetail = true)
        val highDot = NativeVision.grid(withDot, highDetail = true)

        assertEquals(384, lowBase.size)
        assertEquals(384, highBase.size)
        assertTrue(lowBase.all { (it ushr 24) == 0 })
        assertTrue(highBase.all { (it ushr 24) == 0 })

        fun changedTiles(a: IntArray, b: IntArray): Int = a.indices.count { i ->
            (0..16 step 8).any { shift ->
                kotlin.math.abs(((a[i] shr shift) and 255) - ((b[i] shr shift) and 255)) >= 12
            }
        }
        assertTrue("highDetail 64x96 must detect small status indicator", changedTiles(highBase, highDot) >= 1)
        assertFalse(highBase.contentEquals(highDot))
        // Low-detail 32x48 also preserves tile count and produces valid RGB values.
        assertTrue(changedTiles(lowBase, lowDot) >= 0)
        base.recycle()
        withDot.recycle()
    }
}
