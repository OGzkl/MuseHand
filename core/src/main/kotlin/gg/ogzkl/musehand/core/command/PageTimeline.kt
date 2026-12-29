// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

/** Local only. Historical records never retain node handles, labels or pixels. */
data class PageState(
    val version: Long,
    val change: String,
    val nodes: Int,
    val changed: Int,
    val stable: Boolean,
    val loading: Boolean,
    val popup: Boolean,
    val keyboard: Boolean,
    val ttl: Long,
    val at: Long,
    val metadataReason: String? = null,
)

interface PageObserver {
    /** A pre-input sample must never be published as the result of this action. */
    fun inputStarting() {}
    fun forget()
    fun completed(command: String, ok: Boolean, attempted: Boolean, needsFollowup: Boolean = false)
    fun accepts(target: ScreenItem?): Boolean
}

/** True only for password fields or editable fields currently focused or holding non-hint user input. */
fun ScreenItem.isActiveInput(): Boolean =
    password || (editable && (focused || (!hint && text.isNotEmpty())))

class PageTimeline {
    private var version = 0L
    private var previous: ScreenSnapshot? = null
    private var window = -1
    private var first = 0L
    private val history = ArrayDeque<PageState>()
    val current get() = history.lastOrNull()
    fun recent() = history.toList()
    fun invalidate() {
        previous = null
        window = -1
    }
    fun reset() {
        invalidate()
        version = 0
        history.clear()
    }

    private fun benignSystemUi(item: ScreenItem, activePkg: String?, activeWindowId: Int): Boolean =
        item.app == "com.android.systemui" && activePkg != "com.android.systemui" &&
            item.windowId != activeWindowId && !item.editable && !item.password

    // Share only identical, detached nodes. A fresh full read is authoritative for removal and order.
    fun record(s: ScreenSnapshot, id: Int, now: Long, interrupted: Boolean = false): PageState {
        val old = previous
        val popup = s.items.any { it.dialogPart != null }
        val loading = s.isLoading()
        val sensitiveReason = when {
            s.incomplete -> "incomplete"
            s.protectedContent -> "protected_content"
            s.packageName == null -> "no_package"
            ScreenSafety.privateWindow(s.visiblePackages, s.packageName) -> "private_window"
            ScreenSafety.risky(s.items) -> "risky_text"
            else -> null
        }
        val sensitive = sensitiveReason != null
        val metadataReason = sensitiveReason ?: when {
            s.keyboardVisible -> "keyboard_visible"
            s.items.isEmpty() -> "empty_items"
            s.items.size > 400 -> "too_many_items"
            s.items.any { it.password } -> "password_field"
            s.items.any { it.editable && it.focused } -> "focused_input"
            s.items.any { it.editable && !it.hint && it.text.isNotEmpty() } -> "filled_input"
            s.items.any { it.app == null } -> "null_app_node"
            s.items.any { it.app != s.packageName && !benignSystemUi(it, s.packageName, id) } -> "foreign_app_node"
            else -> null
        }
        val structuralOnly = metadataReason != null
        val sameWindow = old != null && id == window && old.packageName == s.packageName &&
            old.width == s.width && old.height == s.height && old.visiblePackages == s.visiblePackages
        val prior = old?.items.takeIf { sameWindow }.orEmpty()
        val activeItems = if (structuralOnly) emptyList() else s.items.filter { !benignSystemUi(it, s.packageName, id) }
        var changed = (prior.size - activeItems.size).coerceAtLeast(0)
        val detached = if (structuralOnly) null else s.copy(items = activeItems.mapIndexed { i, node ->
            val clean = node.copy(ref = null)
            prior.getOrNull(i)?.takeIf { it == clean } ?: clean.also { changed++ }
        })
        val change = when {
            sensitive -> "protected"
            structuralOnly -> "metadata"
            !sameWindow -> "window"
            prior.size != activeItems.size -> "structure"
            changed == 0 && old == detached -> "unchanged"
            changed in 1..(activeItems.size / 4) -> "local"
            else -> "content"
        }
        if (change != "unchanged") version++
        if (interrupted || change != "unchanged") first = now
        val stable = change == "unchanged" && now - first >= 120 && !loading && !popup && !s.visualFallbackSuggested
        val ttl = when {
            !stable -> 0L
            activeItems.any { it.scrollable || it.listKey != null } -> 650L
            s.packageName == "com.android.settings" -> 3000L
            else -> 1200L
        }
        previous = detached
        window = id
        val state = PageState(
            version = version,
            change = change,
            nodes = if (sensitive) 0 else activeItems.size,
            changed = if (structuralOnly) 0 else changed,
            stable = stable,
            loading = loading,
            popup = popup,
            keyboard = s.keyboardVisible,
            ttl = ttl,
            at = now,
            metadataReason = metadataReason,
        )
        if (history.size == 32) history.removeFirst()
        history.addLast(state)
        return state
    }
}
