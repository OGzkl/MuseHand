// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.a11y

import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

internal object VisibleArea {
    fun window(info: AccessibilityWindowInfo): Region {
        val bounds = Rect().also(info::getBoundsInScreen)
        if (Build.VERSION.SDK_INT < 30) return Region(bounds)
        return Region().also(info::getRegionInScreen).takeUnless { it.isEmpty } ?: Region(bounds)
    }

    fun normalized(box: Rect, width: Int, height: Int) = listOf(
        box.left.toDouble() / width, box.top.toDouble() / height,
        box.right.toDouble() / width, box.bottom.toDouble() / height,
    ).joinToString(",")

    fun offscreen(node: AccessibilityNodeInfo) = node.extras.getBoolean("offscreen", false)

    // A bounding rectangle can put the tap in a hole. Keep one contiguous, reachable rectangle.
    fun clip(box: Rect, area: Region): Boolean {
        if (box.isEmpty || area.quickReject(box)) return false
        if (area.quickContains(box)) return true
        if (area.isRect) return box.intersect(area.bounds)
        val remaining = Region(area)
        if (!remaining.op(box, Region.Op.INTERSECT)) return false
        val iterator = RegionIterator(remaining)
        val piece = Rect()
        var best = 0L
        while (iterator.next(piece)) {
            val size = piece.width().toLong() * piece.height()
            if (size > best) {
                box.set(piece)
                best = size
            }
        }
        return best > 0
    }

    // Equal drawing orders are common in virtual hierarchies. Never infer opacity from index alone.
    fun children(parent: AccessibilityNodeInfo, area: Region, budget: IntArray,
                 visit: (Int, AccessibilityNodeInfo, Region) -> Unit) {
        val count = parent.childCount
        if (count == 0) return
        if (count > budget[0] || count > 512) { budget[0] = -1; return }
        if (count == 1) {
            val child = parent.getChild(0) ?: return
            if (budget[0] <= 0) { budget[0] = -1; return }
            visit(0, child, area)
            return
        }
        val indices = IntArray(count)
        val nodes = arrayOfNulls<AccessibilityNodeInfo>(count)
        val orders = IntArray(count)
        var n = 0
        var sameOrder = true
        var firstOrder = 0
        for (i in 0 until count) {
            val child = parent.getChild(i) ?: continue
            val order = child.drawingOrder
            if (n == 0) firstOrder = order else if (order != firstOrder) sameOrder = false
            indices[n] = i
            nodes[n] = child
            orders[n] = order
            n++
        }
        if (n == 0) return
        if (sameOrder) {
            for (k in 0 until n) {
                if (budget[0] <= 0) { budget[0] = -1; return }
                visit(indices[k], nodes[k]!!, area)
            }
            return
        }
        val order = (0 until n).sortedByDescending { orders[it] }
        var open = area
        val rect = Rect()
        var pos = 0
        while (pos < n) {
            val layerOrder = orders[order[pos]]
            var end = pos + 1
            while (end < n && orders[order[end]] == layerOrder) end++
            for (k in pos until end) {
                if (budget[0] <= 0) { budget[0] = -1; return }
                val slot = order[k]
                visit(indices[slot], nodes[slot]!!, open)
            }
            // Skip occlusion subtraction on the bottom-most layer since no lower siblings remain.
            if (end == n) break
            for (k in pos until end) {
                val child = nodes[order[k]]!!
                if (!child.isVisibleToUser || offscreen(child) ||
                    !(child.isClickable || child.isLongClickable || child.isEditable || child.isScrollable)) continue
                if (open === area) open = Region(area)
                child.getBoundsInScreen(rect)
                open.op(rect, Region.Op.DIFFERENCE)
            }
            if (open.isEmpty) break
            pos = end
        }
    }
}
