// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import java.text.Normalizer
import java.util.Locale

/** Comparing screen texts with labels Muse names, as the iPhone does. */
object ScreenText {
    /**
     * Case, width and spacing folded (the iPhone's `.caseInsensitive, .widthInsensitive` and collapsed spaces).
     * Only the half/full-width forms are normalised, so circled digits and the like stay as they are.
     */
    fun fold(text: String): String {
        if (text.isEmpty()) return ""
        val out = StringBuilder(text.length)
        var needSpace = false
        for (i in text.indices) {
            val c = text[i]
            if (c.code in 0xFF00..0xFFEF || c == '　') {
                val norm = Normalizer.normalize(c.toString(), Normalizer.Form.NFKC)
                for (j in norm.indices) {
                    val nc = norm[j]
                    if (isSpace(nc)) {
                        if (out.isNotEmpty()) needSpace = true
                    } else {
                        if (needSpace) { out.append(' '); needSpace = false }
                        out.append(nc)
                    }
                }
            } else if (isSpace(c)) {
                if (out.isNotEmpty()) needSpace = true
            } else {
                if (needSpace) { out.append(' '); needSpace = false }
                out.append(c)
            }
        }
        return if (out.isEmpty()) "" else out.toString().lowercase(Locale.ROOT)
    }

    private fun isSpace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C'

    /** Exact (folded) matches first; only when there is none, texts containing the label. */
    fun matches(items: List<ScreenItem>, label: String): List<ScreenItem> {
        val wanted = fold(label)
        if (wanted.isEmpty()) return emptyList()
        val exact = items.filter { fold(it.text) == wanted }
        return exact.ifEmpty { items.filter { fold(it.text).contains(wanted) } }
    }

    /** Exact (folded) matches of any of [labels]; plans never act on a partial match. */
    fun exactMatches(items: List<ScreenItem>, labels: List<String>): List<ScreenItem> {
        val wanted = labels.map(::fold).filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return emptyList()
        return items.filter { fold(it.text) in wanted }
    }

    /** Single-command on-demand text normalization cache; cleared when the command ends. */
    class FoldCache(private val enabled: Boolean = true) {
        private val map = HashMap<String, String>(64)

        fun fold(text: String): String {
            if (!enabled) return ScreenText.fold(text)
            return map.getOrPut(text) { ScreenText.fold(text) }
        }

        fun exactMatches(items: List<ScreenItem>, labels: List<String>): List<ScreenItem> {
            if (!enabled) return ScreenText.exactMatches(items, labels)
            val wanted = labels.map(::fold).filter { it.isNotEmpty() }.toSet()
            if (wanted.isEmpty()) return emptyList()
            return items.filter { fold(it.text) in wanted }
        }

        fun clear() = map.clear()
    }
}
