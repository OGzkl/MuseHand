// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/** Spatial layout helpers for [ScreenItems]: row collapsing, repeat deduplication, and reading-order sort. */
internal object ScreenLayout {
    fun collapseRows(items: List<ScreenItem>): List<ScreenItem> {
        if (items.size <= 1) return items
        data class RowGroupKey(val windowId: Int?, val app: String?, val listKey: String, val row: Int, val column: Int?)
        val groupIndices = linkedMapOf<RowGroupKey, MutableList<Int>>()
        for (i in items.indices) {
            val it = items[i]
            if (!it.password && !it.editable && !it.focused && it.listKey != null && it.row != null) {
                groupIndices.getOrPut(RowGroupKey(it.windowId, it.app, it.listKey, it.row, it.column ?: it.listColumn)) { mutableListOf() }.add(i)
            }
        }
        val mergedByFirst = hashMapOf<Int, ScreenItem>()
        val dropped = hashSetOf<Int>()
        for (indices in groupIndices.values) {
            if (indices.size <= 1) continue
            val group = indices.map { items[it] }
            if (group.any { it.text.length > ScreenItems.MAX_CHARS } || group.count { it.clickable } > 1) continue
            if (group.all { it.column == null && it.listColumn == null } &&
                group.count { it.text.isNotBlank() } >= 3 &&
                group.maxOf { it.top } < group.minOf { it.bottom } &&
                group.maxOf { it.left } >= group.minOf { it.right }) continue
            val parts = group.mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }.distinct()
            if (parts.isEmpty()) continue
            val primary = group.firstOrNull { it.clickable } ?: group.first()
            mergedByFirst[indices.first()] = primary.copy(
                text = ScreenItems.shortened(parts.joinToString(" · ")),
                left = group.minOf { it.left },
                top = group.minOf { it.top },
                right = group.maxOf { it.right },
                bottom = group.maxOf { it.bottom },
                clickable = group.any { it.clickable },
                checked = group.any { it.checked },
                selected = group.any { it.selected },
                enabled = primary.enabled,
            )
            for (k in 1 until indices.size) dropped.add(indices[k])
        }
        val afterList = items.indices.mapNotNull { i ->
            if (i in dropped) null else mergedByFirst[i] ?: items[i]
        }
        val parentOf = findContainingParents(afterList)
        for (i in parentOf.indices) if (parentOf[i] >= 0 && (afterList[i].text.length > ScreenItems.MAX_CHARS || afterList[parentOf[i]].text.length > ScreenItems.MAX_CHARS)) parentOf[i] = -1
        var anyAbsorbed = false
        val extraLabels = hashMapOf<Int, MutableList<String>>()
        val absorbedChildren = hashMapOf<Int, MutableList<ScreenItem>>()
        for (i in afterList.indices) {
            val containerIdx = parentOf[i]
            if (containerIdx < 0) continue
            anyAbsorbed = true
            val child = afterList[i]
            extraLabels.getOrPut(containerIdx) { mutableListOf() }.add(child.text)
            absorbedChildren.getOrPut(containerIdx) { mutableListOf() }.add(child)
        }
        if (!anyAbsorbed) return afterList
        return afterList.indices.mapNotNull { i ->
            if (parentOf[i] >= 0) return@mapNotNull null
            val item = afterList[i]
            val extras = extraLabels[i] ?: return@mapNotNull item
            val combined = (listOfNotNull(item.text.takeIf(String::isNotBlank)) + extras).distinct()
            val mergedText = ScreenItems.shortened(combined.joinToString(" · "))
            val children = absorbedChildren[i].orEmpty()
            val largeEmptyContainer = item.text.isBlank() && children.isNotEmpty() &&
                (item.height > 110.0 || item.width * item.height > 28_000.0)
            if (largeEmptyContainer) {
                val anchor = children.first()
                item.copy(
                    text = mergedText,
                    left = anchor.left,
                    top = anchor.top,
                    right = anchor.right,
                    bottom = anchor.bottom,
                )
            } else {
                item.copy(text = mergedText, selected = item.selected || (TabStrip.isTab(item) && children.any { it.selected }))
            }
        }
    }

    /**
     * Finds the smallest-area clickable parent containing each pure-display label (tie-break by earliest index).
     * Adapts strategy by scale: direct scan on tiny pages, vertical sweep-line on typical lists, and horizontal
     * strip bucketing + sweep-line on dense multi-column / overlapping feeds.
     */
    private fun findContainingParents(items: List<ScreenItem>): IntArray {
        val parentOf = IntArray(items.size) { -1 }
        data class ScopeKey(val windowId: Int?, val app: String?)
        val parentsByScope = hashMapOf<ScopeKey, MutableList<Int>>()
        val childrenByScope = hashMapOf<ScopeKey, MutableList<Int>>()
        for (i in items.indices) {
            val it = items[i]
            if (it.clickable && !it.password && !it.editable) {
                parentsByScope.getOrPut(ScopeKey(it.windowId, it.app)) { mutableListOf() }.add(i)
            }
            if (!it.password && !it.editable && !it.focused && !it.clickable && !it.scrollable && it.text.isNotBlank()) {
                childrenByScope.getOrPut(ScopeKey(it.windowId, it.app)) { mutableListOf() }.add(i)
            }
        }
        for ((scope, children) in childrenByScope) {
            val parents = parentsByScope[scope] ?: continue
            if (parents.size > BUCKET_THRESHOLD && children.size > BUCKET_THRESHOLD) {
                assignWithHorizontalStrips(items, parents, children, parentOf)
            } else {
                assignSweepOrDirect(items, parents, children, parentOf)
            }
        }
        return parentOf
    }

    private fun assignWithHorizontalStrips(
        items: List<ScreenItem>,
        parents: List<Int>,
        children: List<Int>,
        parentOf: IntArray,
    ) {
        var minX = Double.MAX_VALUE
        var maxX = -Double.MAX_VALUE
        for (ci in children) {
            val x = items[ci].left
            if (x < minX) minX = x
            if (x > maxX) maxX = x
        }
        val span = maxX - minX
        if (span <= 1.0) {
            assignSweepOrDirect(items, parents.toMutableList(), children.toMutableList(), parentOf)
            return
        }
        val stripParents = Array(HORIZ_STRIPS) { mutableListOf<Int>() }
        val stripChildren = Array(HORIZ_STRIPS) { mutableListOf<Int>() }
        fun stripOf(x: Double): Int = (((x - minX) / span) * HORIZ_STRIPS).toInt().coerceIn(0, HORIZ_STRIPS - 1)
        for (ci in children) {
            stripChildren[stripOf(items[ci].left)].add(ci)
        }
        for (pi in parents) {
            val p = items[pi]
            if (p.right < minX || p.left > maxX) continue
            val lo = stripOf(p.left)
            val hi = stripOf(p.right)
            for (s in lo..hi) stripParents[s].add(pi)
        }
        for (s in 0 until HORIZ_STRIPS) {
            val sc = stripChildren[s]
            val sp = stripParents[s]
            if (sc.isEmpty() || sp.isEmpty()) continue
            assignSweepOrDirect(items, sp, sc, parentOf)
        }
    }

    private fun assignSweepOrDirect(
        items: List<ScreenItem>,
        parents: MutableList<Int>,
        children: MutableList<Int>,
        parentOf: IntArray,
    ) {
        if (parents.size <= SMALL_SCAN_LIMIT || children.size <= SMALL_SCAN_LIMIT) {
            for (ci in children) {
                val child = items[ci]
                var bestIdx = -1
                var bestArea = Double.MAX_VALUE
                for (pi in parents) {
                    if (pi == ci) continue
                    val parent = items[pi]
                    if (parent.left <= child.left && parent.top <= child.top &&
                        parent.right >= child.right && parent.bottom >= child.bottom) {
                        val area = parent.width * parent.height
                        if (area < bestArea || (area == bestArea && pi < bestIdx)) {
                            bestArea = area
                            bestIdx = pi
                        }
                    }
                }
                if (bestIdx >= 0) parentOf[ci] = bestIdx
            }
            return
        }
        parents.sortBy { items[it].top }
        children.sortBy { items[it].top }
        val active = IntArray(parents.size)
        var activeSize = 0
        var pIdx = 0
        for (ci in children) {
            val child = items[ci]
            while (pIdx < parents.size && items[parents[pIdx]].top <= child.top) {
                val pi = parents[pIdx++]
                if (items[pi].bottom >= child.top) active[activeSize++] = pi
            }
            var write = 0
            var bestIdx = -1
            var bestArea = Double.MAX_VALUE
            for (k in 0 until activeSize) {
                val pi = active[k]
                val parent = items[pi]
                if (parent.bottom < child.top) continue
                active[write++] = pi
                if (pi == ci || parent.bottom < child.bottom || parent.left > child.left || parent.right < child.right) continue
                val area = parent.width * parent.height
                if (area < bestArea || (area == bestArea && pi < bestIdx)) {
                    bestArea = area
                    bestIdx = pi
                }
            }
            activeSize = write
            if (bestIdx >= 0) parentOf[ci] = bestIdx
        }
    }

    private const val SMALL_SCAN_LIMIT = 8
    private const val BUCKET_THRESHOLD = 24
    private const val HORIZ_STRIPS = 8

    /** A container repeating a text inside its own box adds nothing: the innermost box stays (first one on a tie). */
    fun withoutRepeats(items: List<ScreenItem>): List<ScreenItem> {
        if (items.size <= 1) return items
        data class RepeatKey(val text: String, val windowId: Int?, val resourceId: String?, val row: Int?, val editable: Boolean)
        val groups = hashMapOf<RepeatKey, MutableList<Int>>()
        for (i in items.indices) {
            val it = items[i]
            if (it.text.isBlank()) continue
            groups.getOrPut(RepeatKey(it.text, it.windowId, it.resourceId, it.row, it.editable)) { mutableListOf() }.add(i)
        }
        val drop = BooleanArray(items.size)
        for (group in groups.values) {
            if (group.size <= 1) continue
            val sorted = group.size > 4
            if (sorted) group.sortBy { items[it].top }
            for (a in group.indices) {
                val i = group[a]
                val outer = items[i]
                var start = if (sorted) lowerBoundTop(items, group, outer.top) else 0
                while (start < group.size) {
                    val j = group[start++]
                    val inner = items[j]
                    if (sorted && inner.top > outer.bottom) break
                    if (j != i && outer.left <= inner.left && outer.top <= inner.top &&
                        outer.right >= inner.right && outer.bottom >= inner.bottom &&
                        (inner.width < outer.width || inner.height < outer.height || j < i)) {
                        drop[i] = true
                        break
                    }
                }
            }
        }
        return items.filterIndexed { i, _ -> !drop[i] }
    }

    private fun lowerBoundTop(items: List<ScreenItem>, group: List<Int>, top: Double): Int {
        var lo = 0
        var hi = group.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (items[group[mid]].top < top) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /**
     * Top to bottom, then left to right within a row. Rows are formed by walking down from the topmost text, so
     * the order is total (a pairwise "close enough" comparison is not transitive and breaks sorting).
     */
    fun ordered(items: List<ScreenItem>, height: Double): List<ScreenItem> {
        val band = height * ScreenItems.ROW_SHARE
        val byY = items.sortedWith(compareBy<ScreenItem> { it.centerY }.thenBy { it.centerX })
        val rows = mutableListOf<MutableList<ScreenItem>>()
        for (item in byY) {
            val row = rows.lastOrNull()
            if (row != null && item.centerY - row.first().centerY <= band) row += item else rows += mutableListOf(item)
        }
        return rows.flatMap { row -> row.sortedBy { it.centerX } }
    }
}
