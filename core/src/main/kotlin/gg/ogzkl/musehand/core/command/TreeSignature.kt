// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import kotlin.math.roundToInt

/** A fingerprint of what is on the screen, to tell whether an action changed it. */
object TreeSignature {
    private val volatileStandalone = Regex("""\d{1,2}:\d{2}(:\d{2})?|\d+(\.\d+)?\s*(%|s|ms|秒|KB/s|MB/s|B/s)""")

    /** Folds standalone ticking clocks, countdowns, percentages and transfer rates without blurring labels like "Step 1". */
    fun foldDynamic(text: String): String {
        if (text.isEmpty()) return text
        var hasDigit = false
        for (i in 0 until text.length) {
            if (text[i] in '0'..'9') {
                hasDigit = true
                break
            }
        }
        if (!hasDigit) return text
        val trimmed = text.trim()
        return if (volatileStandalone.matches(trimmed)) "<#>" else text
    }

    // Contents and folded structure have distinct uses. Never use a digest as a control identity.
    fun of(snapshot: ScreenSnapshot) = combine(content(snapshot), snapshot)
    fun structural(snapshot: ScreenSnapshot) = combine(layout(snapshot), snapshot)
    private fun combine(base:Int, s:ScreenSnapshot):Int =
        31 * (31 * base + s.identity.interaction.hashCode()) + s.identity.safety.hashCode()

    private fun boolHash(b: Boolean): Int = if (b) 1231 else 1237

    /** Zero-allocation rolling hash matching `List.hashCode()` bit-for-bit. */
    internal fun content(snapshot: ScreenSnapshot): Int {
        var outer = 1
        for (it in snapshot.items) {
            var h = 1
            h = 31 * h + it.text.hashCode()
            h = 31 * h + it.left.roundToInt()
            h = 31 * h + it.top.roundToInt()
            h = 31 * h + it.right.roundToInt()
            h = 31 * h + it.bottom.roundToInt()
            h = 31 * h + boolHash(it.checked)
            h = 31 * h + boolHash(it.selected)
            h = 31 * h + boolHash(it.focused)
            outer = 31 * outer + h
        }
        return outer * 31 + (snapshot.packageName?.hashCode() ?: 0)
    }

    /** Layout + static semantics signature resilient to ticking clocks, video timers and progress counters. */
    internal fun layout(snapshot: ScreenSnapshot): Int {
        var outer = 1
        for (it in snapshot.items) {
            var h = 1
            h = 31 * h + foldDynamic(it.text).hashCode()
            h = 31 * h + it.left.roundToInt()
            h = 31 * h + it.top.roundToInt()
            h = 31 * h + it.right.roundToInt()
            h = 31 * h + it.bottom.roundToInt()
            h = 31 * h + boolHash(it.checked)
            h = 31 * h + boolHash(it.selected)
            h = 31 * h + boolHash(it.focused)
            h = 31 * h + boolHash(it.editable)
            h = 31 * h + boolHash(it.clickable)
            h = 31 * h + (it.role?.hashCode() ?: 0)
            h = 31 * h + (it.row ?: 0)
            h = 31 * h + (it.column ?: 0)
            outer = 31 * outer + h
        }
        return outer * 31 + (snapshot.packageName?.hashCode() ?: 0)
    }
}
