package gg.ogzkl.musehand.core.command

/** Keep raw node handles intact. Only use a unique, spatially contained label. */
internal object TabStrip {
    private val tabId = Regex("tab[_-]?(layout|strip|bar)|navigation[_-]?bar|segmented|bottom[_-]?nav", RegexOption.IGNORE_CASE)
    fun isTab(n: ScreenItem) = n.role == "Tab" || tabId.containsMatchIn(n.within.orEmpty()) ||
        tabId.containsMatchIn(n.resourceId.orEmpty())

    fun cells(s: ScreenSnapshot): List<ScreenItem> {
        if (s.protectedContent || s.incomplete || s.keyboardVisible || s.items.any { it.dialogPart != null }) return emptyList()
        val tabs = s.items.filter { it.app == s.packageName && it.windowId != null && it.enabled &&
            !it.password && !it.editable && !it.guardedClick && !it.scrollable &&
            (it.clickable || it.selected) && it.width in 12.0..s.width/2 && it.height in 10.0..96.0 && isTab(it) }
        if (tabs.size !in 2..40) return emptyList()
        return tabs.filterNot { label -> !label.clickable && tabs.any { it.clickable && it.windowId == label.windowId &&
            label.left >= it.left && label.right <= it.right && label.top >= it.top && label.bottom <= it.bottom } }
            .filter { t -> tabs.any { it.windowId == t.windowId && it.within == t.within &&
            kotlin.math.abs(it.centerY - t.centerY) < 6 && (it.right <= t.left || t.right <= it.left) } }
            .map { t ->
                if (t.text.isNotBlank()) t else {
                    val label = s.items.singleOrNull { it.app == t.app && it.windowId == t.windowId &&
                        !it.password && !it.editable && !it.clickable && it.text.isNotBlank() &&
                        it.left >= t.left && it.right <= t.right && it.top >= t.top && it.bottom <= t.bottom }
                    if (label == null) t else t.copy(text = label.text, selected = t.selected || label.selected)
                }
            }
    }

    fun label(s: ScreenSnapshot, raw: ScreenItem): String? {
        if (!isTab(raw) || !raw.clickable || raw.column == null) return null
        return cells(s).singleOrNull { it.windowId == raw.windowId && it.column == raw.column &&
            it.within == raw.within && it.left == raw.left && it.top == raw.top && it.right == raw.right &&
            it.bottom == raw.bottom }?.text?.takeIf { it.isNotBlank() && " · " !in it }
    }

    fun inspect(s: ScreenSnapshot, diagnostics: InputDiagnostics?): String? {
        val cells = cells(s)
        if (cells.isEmpty()) return null
        diagnostics?.mark("tab_cells", cells.size)
        diagnostics?.mark("tab_named", cells.count { it.text.isNotBlank() })
        diagnostics?.mark("tab_selected", cells.count { it.selected })
        val blank = cells.filter { it.text.isBlank() || " · " in it.text }
        if (blank.size < 2 || s.height <= 0) return null
        val top = (blank.minOf { it.top } - 3).coerceAtLeast(0.0) / s.height
        val bottom = (blank.maxOf { it.bottom } + 3).coerceAtMost(s.height) / s.height
        return if (bottom - top in 0.01..0.22) "0,$top,1,$bottom" else null
    }

    data class Attempt(val cell: ScreenItem, val pkg: String?, val at: Long, val touch: Long)
    fun verify(attempt: Attempt, after: ScreenSnapshot?): String {
        val t = attempt.cell
        if (after == null || after.packageName != attempt.pkg || after.isLoading() || t.text.isBlank()) return "unknown"
        val selected = cells(after).singleOrNull { it.selected && it.windowId == t.windowId &&
            it.within == t.within && kotlin.math.abs(it.centerY - t.centerY) < 6 && it.text.isNotBlank() } ?: return "unknown"
        return if (selected.text == t.text) "selected" else "different"
    }
}

internal class TabOcrBudget {
    private var lastKey = ""
    private var lastAt = Long.MIN_VALUE
    fun allow(key: String, now: Long): Boolean {
        if (key == lastKey && now - lastAt in 0..4999L) return false
        lastKey = key
        lastAt = now
        return true
    }
}

internal class TabHistory {
    private var lastMiss: TabStrip.Attempt? = null
    fun track(snap: ScreenSnapshot, goal: Point, window: Int, start: Long, phone: PhoneActions): (ScreenSnapshot?) -> String? {
        val tab = TabStrip.cells(snap).singleOrNull {
            goal.x in it.left..it.right && goal.y in it.top..it.bottom && it.windowId == window
        }
        val touch = phone.touchEpoch()
        return { after ->
            if (tab != null) {
                val attempt = TabStrip.Attempt(tab.copy(ref = null), snap.packageName, start, touch)
                val prior = lastMiss
                val repeated = prior != null && prior.cell == attempt.cell && prior.touch == touch &&
                    prior.pkg == attempt.pkg && start - prior.at in 0..15_000L
                val outcome = TabStrip.verify(attempt, after)
                phone.diagnostics?.mark("tab_result", outcome)
                if (repeated) phone.diagnostics?.mark("tab_repeat", true)
                lastMiss = if (outcome == "different") attempt else null
                outcome
            } else null
        }
    }

}
