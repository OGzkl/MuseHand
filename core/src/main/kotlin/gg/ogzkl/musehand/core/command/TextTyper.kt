// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/**
 * Puts text into the focused field and checks that the field reads it back (DESIGN.md 6.3). Shared by
 * phone.type and the plan's TYPE step.
 */
class TextTyper(private val phone: PhoneActions, private val clock: Clock) {
    /**
     * [stage] is set when not committed: insert (no method took the text) or erify (it did not read back).
     * [maskedPassword]: set_text was skipped because the field is a filled password field.
     */
    data class Outcome(
        val method: TypeMethod?,
        val committed: Boolean,
        val stage: String? = null,
        val maskedPassword: Boolean = false,
        val field: TextField? = null,
    )

    private val preferredFallback = object : LinkedHashMap<String, TypeMethod>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TypeMethod>?): Boolean = size > MAX_CACHED_APPS
    }

    /** The field with input focus, waiting briefly (event-driven) for focus to arrive after a tap. */
    suspend fun focused(waitMs: Long = FOCUS_WAIT_MS): TextField? {
        val until = clock.nowMs() + waitMs
        while (true) {
            val seen = phone.lastEventMs()
            phone.focusedField()?.let { return it }
            val left = until - clock.nowMs()
            if (left <= 0) return null
            phone.awaitChange(clock, seen, minOf(POLL_MS, left))
        }
    }

    suspend fun type(start: TextField, text: String, methods: List<TypeMethod>, clear: Boolean, exactWhole: Boolean = false, deadline: Long = Long.MAX_VALUE): Outcome {
        if (start.readOnlyRebound) return Outcome(null, false, "focus")
        if (start.incomplete && !clear) return Outcome(null, false, "incomplete_before")
        var field = start
        val touch = phone.touchEpoch()
        val rotation = phone.rotation()
        val window = phone.windowId()
        val pkg = phone.activePackage()
        fun sameWindow() = phone.touchEpoch() == touch && phone.rotation() == rotation && phone.windowId() == window && phone.activePackage() == pkg
        val key = pkg?.let { "$it/${start.className}/$clear/${TypeMethod.IME in methods}" }
        val preferIme = !clear || listOf("Compose", "WebView", "Flutter").any {
            start.className?.contains(it, ignoreCase = true) == true
        }
        val ordered = orderMethods(key, methods, preferIme)
        var applied: TypeMethod? = null
        var masked = false
        for (method in ordered) {
            if (!sameWindow()) return Outcome(applied, false, "focus")
            if (method == TypeMethod.SET_TEXT && !clear && !TextInsert.canRewrite(field)) {
                masked = true
                continue
            }
            val edit = TextInsert.apply(field, text, clear)
            if (clock.nowMs() >= deadline) return Outcome(null,false,"insert")
            val d = phone.diagnostics
            d?.mark("write_state","prepared")
            d?.mark("write_method",method.wire)
            if (!field.password) {
                d?.mark("write_before_units", field.text.length)
                d?.mark("write_selection_start",field.selectionStart)
                d?.mark("write_selection_end",field.selectionEnd)
                d?.mark("write_bytes",text.toByteArray().size)
                d?.mark("write_codepoints",text.codePointCount(0,text.length))
            }
            val ok = when (method) {
                TypeMethod.SET_TEXT -> phone.setText(field, edit.value, edit.caret)
                TypeMethod.PASTE -> phone.paste(field, text, clear)
                TypeMethod.IME -> phone.imeCommit(field, text, clear)
            }
            if (!ok) {
                d?.mark("write_state","rejected")
                continue
            }
            applied = method
            d?.mark("write_state","unverified")
            val after = readBack(field, method, edit, text, clear, exactWhole, deadline)
            if (after == null || !sameWindow() || after.ref != field.ref) return Outcome(method, false, "focus")
            if (TextInsert.committed(method, edit, text, after, before = field, clear = clear, exactWhole = exactWhole)) {
                if (key != null && methods.size > 1) synchronized(preferredFallback) { preferredFallback[key] = method }
                d?.mark("write_state", "verified")
                return Outcome(method, true, field = after)
            }
            // Only the legacy, deterministically case-formatted short field may be restored.
            // Never replay uncertain delivery, a delayed echo, an append or a changed target.
            if (after.readOnlyRebound || method != TypeMethod.SET_TEXT || exactWhole || clear || field.password ||
                edit.value.length !in 1..80 || edit.value.any { it.code !in 32..126 } ||
                after.text == field.text || after.text != edit.value.uppercase() ||
                after.selectionEnd != edit.caret || after.selectionStart != edit.caret ||
                phone.reread(field) != after || !sameWindow() || clock.nowMs() >= deadline)
                return Outcome(method,false,"verify")
            d?.mark("write_recovery","confirmed_case_transform")
            if (!phone.setText(field, field.text, field.selectionEnd.coerceIn(0,field.text.length)))
                return Outcome(method,false,"verify")
            field = phone.reread(field) ?: return Outcome(method,false,"verify")
            if (!sameWindow() || field != start) return Outcome(method,false,"verify")
        }
        return Outcome(applied, false, if (applied == null) "insert" else "verify", maskedPassword = masked && applied == null)
    }

    private fun orderMethods(pkg: String?, methods: List<TypeMethod>, preferIme: Boolean): List<TypeMethod> {
        if (methods.size <= 1) return methods
        val learned = pkg?.let { synchronized(preferredFallback) { preferredFallback[it] } }
            ?: if (preferIme) TypeMethod.IME else return methods
        if (learned !in methods || methods.first() == learned) return methods
        return listOf(learned) + methods.filter { it != learned }
    }

    /** Fields update a moment after the action; wake early on accessibility events before sleeping the full gap. */
    private suspend fun readBack(
        field: TextField,
        method: TypeMethod,
        edit: TextInsert.Edit,
        text: String,
        clear: Boolean,
        exactWhole: Boolean, deadline: Long,
    ): TextField? {
        var last: TextField? = null
        val start = clock.nowMs()
        val long = phone.diagnostics?.enabled("write_sampling") != false && !field.password && (text.length > 200 || '\n' in text)
        if (phone.diagnostics?.shadow("write_sampling") == true)
            phone.diagnostics?.mark("write_shadow_timed",!field.password && (text.length > 200 || '\n' in text))
        val samples = if (long) longArrayOf(0, 80, 180, 350, 650, 1000) else LongArray(VERIFY_READS + 1) { it * VERIFY_GAP_MS }
        var reads = 0
        val maxReads = if (long) 12 else VERIFY_READS + 2
        var lastReadAt = -100L
        suspend fun probe(): TextField? {
            reads++
            lastReadAt = clock.nowMs()
            val cur = phone.reread(field) ?: return null
            if (cur.password != field.password || cur.ref != field.ref) return null
            last = cur
            if (!field.password && !cur.password) phone.diagnostics?.apply {
                mark("write_read_count", reads)
                mark("write_expected_units", edit.value.length)
                mark("write_actual_units", cur.text.length)
                mark("write_match", WriteProof.mismatch(cur.text, edit.value))
                mark("write_read_ms", clock.nowMs() - start)
            }
            return cur
        }
        for ((attempt, at) in samples.withIndex()) {
            if (attempt > 0) {
                val targetTime = minOf(start + at, deadline)
                while (clock.nowMs() < targetTime) {
                    val left = targetTime - clock.nowMs()
                    val seen = phone.lastEventMs()
                    phone.awaitChange(clock, seen, left)
                    if (clock.nowMs() >= targetTime || reads >= maxReads) break
                    if (phone.lastEventMs() != seen) {
                        val sinceLast = clock.nowMs() - lastReadAt
                        if (sinceLast < 25L && clock.nowMs() + (25L - sinceLast) < targetTime) {
                            clock.sleep(25L - sinceLast)
                        }
                        val cur = probe()
                        if (cur != null && TextInsert.committed(method, edit, text, cur, before = field, clear = clear, exactWhole = exactWhole)) {
                            return cur
                        }
                    }
                }
            }
            if (attempt > 0 && clock.nowMs() > deadline && reads > 0) break
            if (reads >= maxReads) break
            val cur = probe()
            if (cur == null) {
                if (long && attempt < samples.lastIndex) continue
                return null
            }
            if (TextInsert.committed(method, edit, text, cur, before = field, clear = clear, exactWhole = exactWhole)) return cur
        }
        return last
    }

    companion object {
        const val FOCUS_WAIT_MS = 1_000L
        const val POLL_MS = 100L
        /** An immediate read and 3 retries up to 120 ms apart: wakes immediately on text-change events. */
        const val VERIFY_READS = 3
        const val VERIFY_GAP_MS = 120L
        private const val MAX_CACHED_APPS = 32
    }
}