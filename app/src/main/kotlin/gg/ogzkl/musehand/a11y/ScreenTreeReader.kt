// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import gg.ogzkl.musehand.a11y.VisibleArea
import android.graphics.Region
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import gg.ogzkl.musehand.core.command.ScreenItem
import gg.ogzkl.musehand.core.command.ScreenItems
import gg.ogzkl.musehand.core.command.ScreenSnapshot

/**
 * Reads the visible windows' accessibility trees into screen texts with their boxes in dp (DESIGN.md 7.2).
 * Password fields are never read; texts under a window that covers them (a dialog, the notification shade) are
 * left out, as they are not visible.
 */
class ScreenTreeReader(
    private val service: AccessibilityService,
    private val display: DisplayInfo,
    private val diagnostics: gg.ogzkl.musehand.core.command.InputDiagnostics? = null,
    private val yieldRead: (() -> Boolean)? = null,
) {
    private fun checkBudget() {
        if (yieldRead?.invoke() == true) throw InterruptedException("speculative tree superseded")
    }
    fun read(): ScreenSnapshot {
        val experimental = Build.VERSION.SDK_INT >= 33 &&
            (service.application as? gg.ogzkl.musehand.MuseHandApp)?.evaluation?.subtreeExperiment() == true
        var rootMs = 0L
        val density = display.density().toDouble()
        val sizePx = display.sizePx()
        val widthDp = sizePx.x / density
        val heightDp = sizePx.y / density
        val screenAreaPx = sizePx.x.toLong() * sizePx.y.toLong()
        val raw = mutableListOf<ScreenItem>()
        val coveredRegion = Region()
        val packages = mutableSetOf<String>()
        var keyboard = false
        var incomplete = false
        var active: String? = null
        var activeWindowId = -1
        var largeVisualSurface = false
        var surfaceBounds: Rect? = null
        var contentTextCount = 0
        var pruned=0
        var visited=0
        var systemBarsSkipped = 0
        val contentTopPx = (sizePx.y * 0.12).toInt()
        val contentBottomPx = (sizePx.y * 0.88).toInt()
        // Topmost first, so each window knows what lies above it.
        for (window in (if (Build.VERSION.SDK_INT >= 30) service.windowsOnAllDisplays[android.view.Display.DEFAULT_DISPLAY].orEmpty()
            else service.windows).sortedByDescending { it.layer }) {
            when (window.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> {
                    // Its keys are not read, but what lies under them is hidden all the same.
                    keyboard = true
                    coveredRegion.op(VisibleArea.window(window), Region.Op.UNION)
                    continue
                }
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> continue
            }
            val region = VisibleArea.window(window)
            val visibleArea = Region(region)
            visibleArea.op(Rect(0, 0, sizePx.x, sizePx.y), Region.Op.INTERSECT)
            if (!visibleArea.op(coveredRegion, Region.Op.DIFFERENCE)) continue
            coveredRegion.op(region, Region.Op.UNION)
            val bounds = visibleArea.bounds
            checkBudget()
            val rootStart = android.os.SystemClock.uptimeMillis()
            val root = if (experimental && Build.VERSION.SDK_INT >= 33)
                runCatching { window.getRoot(AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_BREADTH_FIRST) }.getOrNull() ?: window.root
            else window.root
            rootMs += android.os.SystemClock.uptimeMillis() - rootStart
            if (root == null) { if (TreeContract.required(window)) incomplete = true
                continue
            }
            val app = root.packageName?.toString()?.also(packages::add)
            if (window.isActive) {
                active = app
                activeWindowId = window.id
            }
            // Safe multi-condition pruning for inactive SystemUI edge bars (top status bar / bottom nav bar).
            // Occlusion (coveredRegion) and visiblePackages are already recorded above; dialogs/shades are never pruned.
            if (TreeContract.edgeBar(window,app,active,bounds,sizePx.y)) { systemBarsSkipped++; continue }
            val budget = intArrayOf(MAX_NODES)
            val scope = Scope(bounds, visibleArea, app, density, screenAreaPx, contentTopPx, contentBottomPx)
            collect(root, scope, raw, budget)
            pruned+=scope.pruned
            visited+=scope.visited
            if (budget[0] < 0) incomplete = true
            if (scope.largeVisualSurface && !largeVisualSurface) {
                largeVisualSurface = true
                surfaceBounds = scope.surfaceBounds
            }
            contentTextCount += scope.contentTextCount
        }
        if (active == null || activeWindowId < 0) {
            val activeRoot = service.rootInActiveWindow
            if (activeRoot != null) {
                if (active == null) active = activeRoot.packageName?.toString()
                if (activeWindowId < 0) activeWindowId = activeRoot.windowId
            }
        }
        if (active != null) packages += active
        if (active == null || activeWindowId < 0) incomplete = true
        diagnostics?.mark("tree_root_ms", rootMs)
        diagnostics?.mark("tree_prefetch_breadth", experimental)
        diagnostics?.mark("tree_visited",visited)
        diagnostics?.mark("tree_pruned",pruned)
        if (systemBarsSkipped > 0) diagnostics?.mark("system_bars_skipped", systemBarsSkipped)
        (service as? PilotAccessibilityService)?.updateWindowState(active, activeWindowId, packages.toSet())
        val protected = ScreenItems.protected(raw)
        val visualFallback = !protected && largeVisualSurface && contentTextCount <= 2
        return ScreenSnapshot(
            width = widthDp,
            height = heightDp,
            items = ScreenItems.arrange(raw.filterNot { TreeContract.notification(it.app,active,it.windowId,activeWindowId,it.editable,it.text) },
                widthDp, heightDp, full = true, diagnostics = diagnostics),
            packageName = active,
            activeWindow = activeWindowId.takeIf { it >= 0 },
            keyboardVisible = keyboard,
            visiblePackages = packages,
            protectedContent = protected,
            incomplete = incomplete,
            visualFallbackSuggested = visualFallback,
            visualRegion = surfaceBounds?.let { VisibleArea.normalized(it, sizePx.x, sizePx.y) },
        )
    }

    /** The window being read: its bounds, the windows above it, its app and cached display metrics. */
    private class Scope(
        val window: Rect,
        var area: Region,
        val app: String?,
        val density: Double,
        val screenAreaPx: Long,
        val contentTopPx: Int,
        val contentBottomPx: Int,
    ) {
        var pruned=0
        var visited=0
        val idPrefix: String? = app?.let { "$it:id/" }
        var largeVisualSurface = false
        var surfaceBounds: Rect? = null
        var contentTextCount = 0
    }

    private fun collect(
        node: AccessibilityNodeInfo,
        scope: Scope,
        out: MutableList<ScreenItem>,
        budget: IntArray,
        parentId: String? = null,
        row: Int? = null,
        list: String? = null,
        path: String = "root",
        depth: Int = 0,
        inheritedColumn: Int? = null,
    ) {
        checkBudget()
        if (depth > 80) { budget[0] = -1; return }
        if (budget[0]-- <= 0) return
        if (VisibleArea.offscreen(node)) return
        val visible = node.isVisibleToUser
        val scrollable = node.isScrollable
        if (!visible && depth > 1 && !scrollable) return
        val box = Rect().also(node::getBoundsInScreen)
        if (!box.isEmpty && !Rect.intersects(box, scope.window)) return
        scope.visited++
        val excluded = box.isEmpty || scope.area.quickReject(box)
        // Only scroll containers clip their children to this box.
        if (scope.area.isEmpty || excluded && (node.childCount==0 || scrollable && !box.isEmpty)) {
            scope.pruned++
            return
        }
        val collectionItem = node.collectionItemInfo
        val rowIndex = collectionItem?.rowIndex?.takeIf { it >= 0 } ?: row
        val columnIndex = collectionItem?.columnIndex?.takeIf { it >= 0 }
        val rawResId = node.viewIdResourceName
        val resId = rawResId?.takeIf { scope.idPrefix != null && it.startsWith(scope.idPrefix) && it.length <= 120 }
        val container = if (scrollable) path else list
        if (visible && !excluded) {
            val role = node.className?.toString()?.substringAfterLast('.')?.take(64)
            var preClipped: Rect? = null
            if (!scope.largeVisualSurface && (role in VISUAL_SURFACE_ROLES ||
                    (node.childCount == 0 && !node.privateData && node.text.isNullOrBlank() &&
                        node.contentDescription.isNullOrBlank())) && scope.screenAreaPx > 0) {
                val clipped = Rect(box)
                if (VisibleArea.clip(clipped, scope.area)) {
                    preClipped = clipped
                    val area = clipped.width().toLong() * clipped.height().toLong()
                    if (area * 100 >= scope.screenAreaPx * 25) {
                        scope.largeVisualSurface = true
                        scope.surfaceBounds = clipped
                    }
                }
            }
            item(node, scope, box, role, resId, rowIndex, columnIndex, scrollable, preClipped)?.let {
                if (it.text.isNotBlank() && box.centerY() in scope.contentTopPx..scope.contentBottomPx) {
                    scope.contentTextCount++
                }
                out.add(it.copy(within = if (it.password) null else parentId, row = rowIndex, listKey = list,
                    listColumn = columnIndex ?: inheritedColumn,
                    dialogPart = TreeContract.dialog(rawResId)))
            }
        }
        if (visible && !excluded && node.privateData) return
        val parentArea = scope.area
        val viewport = if (scrollable && !box.isEmpty) Region(parentArea).apply {
            op(box, Region.Op.INTERSECT)
        } else parentArea
        VisibleArea.children(node, viewport, budget) { i, child, area ->
            scope.area = area
            collect(child, scope, out, budget, resId ?: parentId, rowIndex, container, "$path/$i", depth + 1, if (scrollable) null else columnIndex ?: inheritedColumn)
        }
        scope.area = parentArea
    }

    private fun item(
        node: AccessibilityNodeInfo,
        scope: Scope,
        bounds: Rect,
        role: String?,
        resourceId: String?,
        row: Int?,
        column: Int?,
        scrollable: Boolean,
        preClipped: Rect? = null,
    ): ScreenItem? {
        val window = scope.window
        if (bounds.isEmpty || preClipped == null && scope.area.quickReject(bounds)) return null
        val password = node.privateData
        val showingHint = node.isShowingHintText
        val rawText = if (password) "" else node.text?.toString().orEmpty()
        val own = if (showingHint) "" else rawText
        val hintText = if (password) "" else node.hintText?.toString().orEmpty()
        val descText = if (password) "" else node.contentDescription?.toString().orEmpty()
        val editable = node.isEditable
        val clickable = node.isClickable
        val (text, hint) = when {
            password -> ScreenItems.PASSWORD_TEXT to false
            own.isNotBlank() -> own to false
            editable && (showingHint || hintText.isNotBlank()) -> (hintText.ifBlank { rawText }) to true
            else -> descText to false
        }
        if (text.isBlank() && !editable && !clickable) return null
        val box = if (preClipped != null) Rect(preClipped) else Rect(bounds).also {
            if (!it.intersect(window) || !VisibleArea.clip(it, scope.area)) return null
        }
        if (preClipped != null && !box.intersect(window)) return null
        val d = scope.density
        return ScreenItem(
            text = text,
            left = box.left / d,
            top = box.top / d,
            right = box.right / d,
            bottom = box.bottom / d,
            editable = editable,
            focused = node.isFocused,
            checked = isChecked(node),
            selected = node.isSelected,
            hint = hint,
            password = password,
            windowId = node.windowId,
            role = role,
            enabled = node.isEnabled,
            clickable = clickable,
            scrollable = scrollable,
            description = if (password) null else descText.takeIf { it.isNotEmpty() }?.take(160),
            placeholder = if (password) null else hintText.takeIf { it.isNotBlank() }?.take(160),
            row = row,
            column = column,
            ref = node,
            nodeIdentity = if (!password && Build.VERSION.SDK_INT >= 33) node.uniqueId else null,
            app = scope.app,
            resourceId = if (password) null else resourceId,
        )
    }

    private fun isChecked(node: AccessibilityNodeInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 36) node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
        else @Suppress("DEPRECATION") node.isChecked

    private companion object {
        /** Bounds the walk of a pathological tree (a huge list); real screens have a few hundred nodes. */
        const val MAX_NODES = 4_000
        val VISUAL_SURFACE_ROLES = setOf("SurfaceView", "TextureView", "GLSurfaceView", "FlutterView", "WebView", "UnityPlayer")
    }
}
