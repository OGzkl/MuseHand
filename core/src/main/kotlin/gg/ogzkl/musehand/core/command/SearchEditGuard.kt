// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/**
 * Unified search-box recognition, duplicate-input guard, and pre-Enter readback verification
 * shared across label, non-editable search entry ref, and direct editable search box ref paths.
 */
internal object SearchEditGuard {
    /** True when [item] is the verified unique search input box on [snap] in [window]. */
    fun isUniqueSearchBox(snap: ScreenSnapshot?, item: ScreenItem?, window: Int): Boolean {
        if (snap == null || item == null || !item.editable || item.password) return false
        if (snap.incomplete || snap.protectedContent) return false
        val entry = SearchRegion.entry(snap, window)
        if (entry != null && (entry == item || (entry.ref != null && entry.ref == item.ref))) return true
        // Also recognize a single editable search-styled box in the top search band.
        val topSearchBoxes = snap.items.filter { n ->
            n.editable && !n.password && n.windowId == window &&
                n.centerY <= snap.height * 0.24 &&
                (SearchRegion.entryLabel(listOfNotNull(n.text.takeIf { it.isNotBlank() }, n.description)) ||
                    n.resourceId?.let { id ->
                        id.contains("search", ignoreCase = true) || id.contains("query", ignoreCase = true)
                    } == true)
        }
        return topSearchBoxes.size == 1 &&
            (topSearchBoxes.single() == item || (topSearchBoxes.single().ref != null && topSearchBoxes.single().ref == item.ref))
    }

    /** Normalized whitespace comparison for explainable minor formatting (e.g. collapsed spaces). */
    fun normalizeSpaces(text: String): String =
        text.trim().replace(Regex("\\s+"), " ")

    /**
     * Evaluates whether [actual] matches [expected] for search/submit readback.
     * Returns pair of (matched, explainableNormalized).
     */
    fun matchesExpected(actual: String, expected: String, allowSpaceNormalization: Boolean = false): Pair<Boolean, Boolean> {
        if (actual == expected) return true to false
        if (allowSpaceNormalization && normalizeSpaces(actual) == normalizeSpaces(expected)) return true to true
        return false to false
    }

    /**
     * Validates non-search IME/paste edits using before-text, selection range and expected delta
     * instead of loose `after.text.contains(typed)` (which falsely passes when original text already
     * contained `typed`).
     */
    fun verifiedDelta(before: TextField, expected: TextInsert.Edit, typed: String, after: TextField, clear: Boolean): Boolean {
        if (after.password) return after.text.isEmpty() || after.text.length >= expected.value.length
        if (after.text == expected.value) return true
        if (clear) return normalizeSpaces(after.text) == normalizeSpaces(expected.value)
        // For non-clear IME/paste: require actual text change consistent with inserting `typed`.
        val prev = before.text
        val cur = after.text
        if (cur == prev) return false
        val selEnd = if (before.selectionEnd in 0..prev.length) before.selectionEnd else prev.length
        val selStart = if (before.selectionStart in 0..selEnd) before.selectionStart else selEnd
        val removedLen = selEnd - selStart
        val expectedMinLen = (prev.length - removedLen + typed.length).coerceAtLeast(typed.length)
        if (cur.length < expectedMinLen && normalizeSpaces(cur) != normalizeSpaces(expected.value)) return false
        val prevCount = countOccurrences(prev, typed)
        val curCount = countOccurrences(cur, typed)
        return curCount > prevCount || (removedLen > 0 && cur.contains(typed) && cur != prev)
    }

    private fun countOccurrences(haystack: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var idx = 0
        while (true) {
            val found = haystack.indexOf(needle, idx)
            if (found < 0) return count
            count++
            idx = found + needle.length
        }
    }
}
