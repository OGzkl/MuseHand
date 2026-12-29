// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/** Optional post-action assertion evaluated on-device to eliminate an extra round-trip verification turn. */
internal data class Expectation(
    val text: String? = null,
    val gone: String? = null,
    val pkg: String? = null,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val control: ControlGoal? = null,
) {
    fun isEmpty(): Boolean = control == null && text == null && gone == null && pkg == null
    companion object {
        const val DEFAULT_TIMEOUT_MS = 3_000L
        private const val MIN_TIMEOUT_MS = 500L
        private const val MAX_TIMEOUT_MS = 10_000L

        fun from(p: Params): Expectation? {
            val text = p.string("expect_text")?.trim()?.ifEmpty { null }
            val gone = p.string("expect_gone")?.trim()?.ifEmpty { null }
            val pkg = p.string("expect_package")?.trim()?.ifEmpty { null }
            if (text == null && gone == null && pkg == null) return null
            val timeoutMs = p.number("expect_timeout_s")?.takeIf { it.isFinite() }
                ?.let { (it * 1000.0).toLong().coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS) }
                ?: DEFAULT_TIMEOUT_MS
            return Expectation(text, gone, pkg, timeoutMs)
        }
    }
}
