package gg.ogzkl.musehand.core.command

/** A one-use structural key, never a retained Android node, query or focus authorization. */
internal class PreparedEditor(item: ScreenItem, phone: PhoneActions, private val at: Long) {
    private val pkg = item.app
    private val window = item.windowId
    private val id = item.resourceId
    private val role = item.role
    private val bounds = listOf(item.left, item.top, item.right, item.bottom)
    private val touch = phone.touchEpoch()
    private val rotation = phone.rotation()
    fun valid(phone: PhoneActions, now: Long) = now - at in 0..5000L && phone.touchEpoch() == touch &&
        rotation == phone.rotation() && phone.activePackage() == pkg && phone.windowId() == window
    fun matches(n: ScreenItem) = n.resourceId == id && n.app == pkg && n.windowId == window && n.role == role &&
        bounds == listOf(n.left, n.top, n.right, n.bottom)
}

/** One invocation only. A search label authorizes finding the editor, never inventing its text. */
internal class LocalSearch(private val phone: PhoneActions, private val clock: Clock) {
    data class Editor(
        val item: ScreenItem,
        val field: TextField,
        val pkg: String,
        val window: Int,
        val touch: Long,
        val rotation: Int = 0,
        val inputEpoch: Long = 0L,
        val acquiredAt: Long = 0L,
    )

    enum class ReplacePolicy { FORBID_NON_EMPTY, CLEAR_AND_REPLACE, APPEND_OR_EDIT }

    data class WriteOutcome(
        val verified: Boolean,
        val skippedWrite: Boolean,
        val field: TextField?,
        val method: TypeMethod?,
        val readbackMs: Long,
        val reason: String? = null,
    )

    private val d get() = phone.diagnostics

    internal fun safe(s: ScreenSnapshot, pkg: String): Boolean =
        s.packageName == pkg && phone.activePackage() == pkg && !s.incomplete && !s.protectedContent &&
            !s.visualFallbackSuggested && !s.isLoading() && !SearchRegion.rating(s) &&
            !ScreenSafety.privateWindow(s.visiblePackages, pkg) && !ScreenSafety.risky(s.items) &&
            s.items.none { it.password || it.guardedClick || it.dialogPart != null }

    suspend fun acquire(
        shown: ScreenSnapshot,
        limit: Long = 1800L,
        check: () -> Unit = {},
        deadlineMs: Long = Long.MAX_VALUE,
    ): Editor? {
        val pkg = shown.packageName ?: return null
        val acquireStart = clock.nowMs()
        val clampedLimit = limit.coerceIn(0L, 1800L)
        val limitEnd = if (Long.MAX_VALUE - acquireStart < clampedLimit) Long.MAX_VALUE else acquireStart + clampedLimit
        val hardUntil = minOf(deadlineMs, limitEnd)
        val touch = phone.touchEpoch()
        val rotation = phone.rotation()
        val origin = phone.windowId()
        fun reject(reason: String): Editor? {
            d?.mark("local_stop", reason)
            return null
        }
        if (!safe(shown, pkg) || origin < 0) return reject("unsafe")
        if (limit <= 0L || hardUntil <= acquireStart) return reject("budget_exhausted")
        val entry = SearchRegion.entry(shown, origin) ?: return reject("no_entry")
        d?.mark("local_stage", "entry")
        check()
        val entryStart = clock.nowMs()
        if (!entry.editable) {
            if (hardUntil <= clock.nowMs()) return reject("budget_exhausted")
            if (shown.items.any { it.editable && it.focused } ||
                SearchRegion.center(shown, origin, entry.centerX, entry.centerY) != entry ||
                phone.windowId() != origin || phone.activePackage() != pkg ||
                phone.touchEpoch() != touch || phone.rotation() != rotation
            ) return reject("ambiguous_entry")
            if (phone.tap(entry.centerX, entry.centerY, TapKind.Single, entry) == null) return reject("tap")
            d?.mark("local_entry_tapped", true)
        }
        val entryDone = clock.nowMs()
        d?.mark("local_entry_ms", (entryDone - entryStart).coerceAtLeast(0L))
        var requested = false
        while (clock.nowMs() <= hardUntil) {
            check()
            if (phone.touchEpoch() != touch || phone.activePackage() != pkg || rotation != phone.rotation()) {
                return reject("context")
            }
            val window = phone.windowId()
            val event = phone.lastEventMs()
            val s = phone.snapshot()
            if (s != null && (s.packageName != pkg || s.protectedContent || s.items.any { it.password || it.dialogPart != null } ||
                    ScreenSafety.privateWindow(s.visiblePackages, pkg) || ScreenSafety.risky(s.items))
            ) return reject("guard")
            if (s != null && safe(s, pkg) && window >= 0 && window == phone.windowId() && event == phone.lastEventMs()) {
                val editors = s.items.filter { it.editable && it.enabled }
                if (editors.size > 1) return reject("ambiguous_editor")
                val item = editors.singleOrNull()
                if (item != null && item.app == pkg && item.windowId == window && item.ref != null &&
                    SearchRegion.editor(item, s) && ScreenSafety.yellowAction(item) == null
                ) {
                    val field = phone.focusedField()
                    if (field != null && !field.password && phone.matchesFocus(item, field) &&
                        phone.windowId() == window && phone.activePackage() == pkg &&
                        phone.touchEpoch() == touch && phone.rotation() == rotation
                    ) {
                        val focusedAt = clock.nowMs()
                        d?.mark("local_window_changed", origin != window)
                        d?.mark("local_focus_ms", (focusedAt - entryDone).coerceAtLeast(0L))
                        d?.mark("local_acquire_ms", (focusedAt - acquireStart).coerceAtLeast(0L))
                        d?.mark("local_stage", "focused")
                        return Editor(item, field, pkg, window, touch, rotation, phone.inputEpoch(), focusedAt)
                    }
                    if (!requested && field == null && item.safeFocus(pkg, window)) {
                        requested = true
                        check()
                        if (phone.requestFocus(item)) continue
                    }
                }
            }
            val left = hardUntil - clock.nowMs()
            if (left <= 0L) break
            phone.awaitChange(clock, phone.lastEventMs(), minOf(left, 90L))
        }
        return reject("focus_timeout")
    }

    suspend fun confirmed(
        e: Editor,
        text: String,
        allowSpaceNormalization: Boolean = false,
        requireSafeSnapshot: Boolean = false,
    ): TextField? {
        if (e.pkg != phone.activePackage() || e.window != phone.windowId() ||
            e.touch != phone.touchEpoch() || e.rotation != phone.rotation()
        ) return null
        val current = phone.focusedField() ?: return null
        if (current.password || !phone.matchesFocus(e.item, current)) return null
        if (e.field.ref != null && current.ref != e.field.ref) return null
        val (matched, normalized) = SearchEditGuard.matchesExpected(current.text, text, allowSpaceNormalization)
        if (!matched) return null
        if (requireSafeSnapshot) {
            val snap = phone.snapshot() ?: return null
            if (!safe(snap, e.pkg) || (snap.activeWindow != null && snap.activeWindow != e.window)) return null
            if (e.pkg != phone.activePackage() || e.window != phone.windowId() ||
                e.touch != phone.touchEpoch() || e.rotation != phone.rotation()
            ) return null
        }
        if (normalized) d?.mark("query_readback_normalized", true)
        return current
    }

    suspend fun writeAndConfirm(
        e: Editor,
        text: String,
        typer: TextTyper,
        methods: List<TypeMethod>,
        replacePolicy: ReplacePolicy = ReplacePolicy.FORBID_NON_EMPTY,
        exactWhole: Boolean = true,
        allowSpaceNormalization: Boolean = false,
        check: () -> Unit = {},
    ): WriteOutcome {
        check()
        if (phone.activePackage() != e.pkg || phone.windowId() != e.window ||
            phone.touchEpoch() != e.touch || phone.rotation() != e.rotation
        ) return WriteOutcome(false, false, null, null, 0L, "context_changed")
        val current = phone.focusedField()
        if (current == null || current.password || !phone.matchesFocus(e.item, current) ||
            (e.field.ref != null && current.ref != e.field.ref)
        ) return WriteOutcome(false, false, null, null, 0L, "focus_changed")

        val expectedTarget = if (replacePolicy == ReplacePolicy.APPEND_OR_EDIT) {
            TextInsert.apply(current, text, false).value
        } else text

        if (replacePolicy != ReplacePolicy.APPEND_OR_EDIT &&
            SearchEditGuard.matchesExpected(current.text, text, allowSpaceNormalization).first
        ) {
            val verified = confirmed(e, text, allowSpaceNormalization)
            if (verified != null) {
                d?.mark("local_skip_write", true)
                d?.mark("fill_verified", true)
                d?.mark("fill_readback_ms", 0L)
                d?.mark("local_stage", "filled")
                return WriteOutcome(true, true, verified, null, 0L)
            }
        }
        if (replacePolicy == ReplacePolicy.FORBID_NON_EMPTY && current.text.isNotEmpty()) {
            return WriteOutcome(false, false, current, null, 0L, "non_empty")
        }
        val clear = replacePolicy == ReplacePolicy.CLEAR_AND_REPLACE
        val writeStart = clock.nowMs()
        val outcome = typer.type(current, text, methods, clear = clear, exactWhole = exactWhole)
        if (!outcome.committed) {
            val elapsed = (clock.nowMs() - writeStart).coerceAtLeast(0L)
            d?.mark("fill_verified", false)
            d?.mark("fill_readback_ms", elapsed)
            return WriteOutcome(false, false, null, outcome.method, elapsed, outcome.stage ?: "write_failed")
        }
        check()
        val verified = confirmed(e, expectedTarget, allowSpaceNormalization)
        val readbackMs = (clock.nowMs() - writeStart).coerceAtLeast(0L)
        d?.mark("fill_verified", verified != null)
        d?.mark("fill_readback_ms", readbackMs)
        if (verified == null) {
            return WriteOutcome(false, false, null, outcome.method, readbackMs, "readback_mismatch")
        }
        d?.mark("local_stage", "filled")
        return WriteOutcome(true, false, verified, outcome.method, readbackMs)
    }
}