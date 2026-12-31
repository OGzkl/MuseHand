// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/** Time for commands; tests use a virtual one. Milliseconds on a monotonic clock. */
interface Clock {
    fun nowMs(): Long
    suspend fun sleep(ms: Long)
}

/** What the phone can do right now, for `device.health` and the not-ready guard. */
data class Readiness(
    val accessibility: Boolean,
    val sdkInt: Int,
    val screenshotSupported: Boolean,
    val imeAccess: Boolean,
    val shizukuActive: Boolean = false,
)

enum class GlobalAction { BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, POWER_DIALOG, LOCK_SCREEN, TAKE_SCREENSHOT }

sealed class TapKind {
    data object Single : TapKind()
    data object Double : TapKind()
    data class Long(val ms: Int) : TapKind()
}

/** An installed app as its launcher icon shows it. */
data class LauncherApp(val label: String, val packageName: String)

sealed class Screenshot {
    sealed class Frame(val width: Int, val height: Int, val captures: Int) : Screenshot()
    class Local(width: Int, height: Int, captures: Int) : Frame(width, height, captures)
    class Jpeg(val bytes: ByteArray, width: Int, height: Int,
        val encodes: Int = 1, captures: Int = 1) : Frame(width, height, captures)
    /** [reason]: `api_level`, `secure_window`, `rate_limited`, `failed`. */
    data class Unavailable(val reason: String) : Screenshot()
}

/** The field that has input focus. [text] is "" while it shows its hint; a selection of -1 means unknown. */
data class TextField(
    val text: String,
    val selectionStart: Int,
    val selectionEnd: Int,
    val password: Boolean = false,
    val ref: Any? = null,
    val className: String? = null,
    /** Valid only for comparing the result of an earlier write. */
    val readOnlyRebound: Boolean = false,
    /** True when rich-text child paragraphs could not be read cleanly; never overwrite unknown content. */
    val incomplete: Boolean = false,
    /** True when the widget supports multi-line text editing (Enter may insert a newline rather than submit). */
    val multiLine: Boolean = false,
    /** Optional view resource ID for semantic submit vs newline classification. Never exported. */
    val resourceId: String? = null,
    /** Optional IME Enter action label (e.g. "Search", "Send", "Next") from ACTION_IME_ENTER. */
    val imeActionLabel: String? = null,
    /** Optional hint/placeholder text for semantic classification. */
    val hint: String? = null,
)

/**
 * The Android side of every command, in dp. Implemented by the app over its accessibility service (optionally
 * accelerated via Shizuku), and by fakes in tests. Every call returns false or null instead of throwing when the
 * phone cannot do it.
 */
internal fun ScrollEvidence.record(d: InputDiagnostics?) {
    deltaX?.let { d?.mark("scroll_delta_x", it) }
    deltaY?.let { d?.mark("scroll_delta_y", it) }
    if (fromIndex >= 0 && toIndex >= fromIndex && itemCount > toIndex) {
        d?.mark("scroll_first", fromIndex)
        d?.mark("scroll_last", toIndex)
        d?.mark("scroll_count", itemCount)
    }
}

data class ScrollEvidence(val pkg: String, val window: Int, val time: Long, val y: Int, val maxY: Int,
    val x: Int = -1, val maxX: Int = -1, val deltaX: Int? = null, val deltaY: Int? = null,
    val fromIndex: Int = -1, val toIndex: Int = -1, val itemCount: Int = -1)

interface PhoneActions {
    val diagnostics: InputDiagnostics? get() = null
    val taskAdvice: TaskAdvice? get() = null
    fun scrollEvidence(): ScrollEvidence? = null
    fun messageSequence(): Long = 0
    fun messagesAfter(pkg: String, sequence: Long): List<String> = emptyList()
    /** Visual feedback only. Call after input guards, never for queueing or observation. */
    fun controlLight(active: Boolean, immediate: Boolean = false) {}
    val imageDelivery: ImageDelivery get() = ImageDelivery.COMPAT
    val speed: ActionSpeed get() = ActionSpeed.STABLE
    /** True when system animations are scaled to 0 during the current task, allowing tighter settle windows. */
    val animationsDisabled: Boolean get() = false
    /** True when the soft keyboard is suppressed during the current task, avoiding IME connection churn on focus. */
    val keyboardSuppressed: Boolean get() = false
    /** When true, reverts VisualFrame/tap freshness checks to strict event-timestamp equality. */
    val strictFreshness: Boolean get() = false
    /** Numeric-only accessibility event counters (never contains package names or screen text). */
    fun eventMetrics(): Map<String, Long> = emptyMap()
    fun readiness(): Readiness

    /** Monotonic time of the latest window, content or scroll event: the settle wait watches it. */
    fun lastStructuralMs(): Long = lastEventMs()
    fun lastEventMs(): Long
    /** Wake on a new event or the deadline. Timeouts preserve polling on quiet screens. */
    suspend fun awaitChange(clock: Clock, after: Long, timeoutMs: Long) = clock.sleep(timeoutMs)

    /** The whole display in dp, without reading any window. */
    fun displaySizeDp(): Point

    /** The app of the active window, without reading its content. */
    fun transientMessages(pkg: String): List<String> = emptyList()
    fun matchesFocus(item: ScreenItem, field: TextField): Boolean = item.ref != null && item.ref == field.ref
    fun activePackage(): String?
    /** Package-only verification. Never authorize capture or input with this weaker signal. */
    fun foregroundMatches(pkg: String): Boolean = activePackage() == pkg

    /** The apps of every window on the screen (split screen, dialogs over an app), without reading their content. */
    fun visiblePackages(): Set<String>

    fun preview():ScreenSnapshot? = null
    suspend fun snapshot(): ScreenSnapshot?
    /** Fresh local read, bypassing speculative observations while the owner is in control. */
    suspend fun ownerSnapshot(): ScreenSnapshot? = snapshot()
    fun ownerDecision(): OwnerDecision = OwnerDecision.NONE

    /** Returns how the tap went out (`click_action` or `gesture`), or null when it could not be delivered. */
    suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String?

    /** Session-local feedback so repeated silent `click_action` no-ops on a control family can route straight to physical touch. */
    fun recordTapOutcome(pkg: String?, role: String?, via: String, effective: Boolean) {}

    /** Fine-grained tap feedback carrying optional resourceId and container context for tighter strike learning. */
    fun recordTapOutcome(pkg: String?, role: String?, via: String, effective: Boolean, resourceId: String?, within: String?) {
        recordTapOutcome(pkg, role, via, effective)
    }

    suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, durationMs: Long, fling: Boolean = false): Boolean

    suspend fun global(action: GlobalAction): Boolean

    /** Scrolls the largest scrollable view; false when there is none or it would not move. */
    suspend fun scroll(forward: Boolean): Boolean
    fun touchEpoch(): Long = 0
    fun inputEpoch(): Long = 0
    fun navigationMemory(version:Long, save:String?=null):String? = null
    fun packageVersion(pkg: String): Long? = null
    suspend fun moveList(pkg: String, window: Int, path: String, touch: Long, down: Boolean, amount: Float): Boolean = false
    suspend fun scrollList(window: Int, path: String, touch: Long): Boolean = false

    suspend fun launcherApps(): List<LauncherApp>

    suspend fun launch(app: LauncherApp): Boolean

    /** Tier-0 zero-read bypass: opens an allow-listed Android Settings page directly via system Intent. */
    suspend fun openRoute(route: DirectRoute, uri: String): Boolean = false
    fun trustedDestination(page:SystemPage, pkg:String?):Boolean = pkg==page.pkg
    suspend fun openPage(page: SystemPage): Boolean = false

    /** Packages of the default launcher (Home). */
    fun homePackages(): Set<String>
    /** Forces a fresh launcher resolution when the active home package contradicts the cached set. */
    fun invalidateHomeCache() {}

    suspend fun screenshot(request: ShotRequest): Screenshot
    suspend fun recognize(image: Screenshot.Jpeg, region: OcrRegion): List<ScreenItem>? = null
    fun rotation(): Int = 0
    fun windowId(): Int = 0

    suspend fun requestFocus(item: ScreenItem): Boolean = false
    suspend fun focusedField(): TextField?

    /** The same field read again, or null when it went away. */
    suspend fun reread(field: TextField): TextField?

    suspend fun setText(field: TextField, value: String, caret: Int): Boolean

    suspend fun paste(field: TextField, text: String, replaceAll: Boolean): Boolean

    /** Through the accessibility input method (Android 13+). */
    suspend fun imeCommit(field: TextField, text: String, replaceAll: Boolean): Boolean

    /** Returns how Enter went out, or null when the field takes no Enter. */
    suspend fun enter(field: TextField): String?

    /** Returns how the key went out, or null when this phone cannot press it. */
    suspend fun key(action: KeyAction, field: TextField?): String?

    /**
     * Blocking on-device owner confirmation for yellow-tier irreversible actions (external messages, publish, delete, order).
     * Returns true if approved, false if declined/timed out, or null when no interactive confirmation UI is available.
     */
    suspend fun confirmAction(label: String, packageName: String?): Boolean? = null
    suspend fun confirmAction(label: String, packageName: String?, summary: String?): Boolean? = confirmAction(label, packageName)

    /** Read-only Guide / Show Mode: draws a click-through pulsing ring and optional hint at dp coordinates without injecting input. */
    fun guide(x: Double, y: Double, hint: String? = null, durationMs: Long = 5000L): Boolean = false
}
