// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import gg.ogzkl.musehand.link.MuseLinkService
import gg.ogzkl.musehand.cue.TaskEnd
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.talk.TalkActivity
import gg.ogzkl.musehand.talk.TalkTrigger
import gg.ogzkl.musehand.core.command.TransientMessages
import gg.ogzkl.musehand.core.command.ScreenSafety

/**
 * MuseHand's hands and eyes on Android. It watches for payment windows, times the settle wait and handles gestures; reading and acting happen in [AccessibilityPhone] when a Muse command asks for it.
 */
class PilotAccessibilityService : AccessibilityService() {
    @Volatile internal var lastScroll: gg.ogzkl.musehand.core.command.ScrollEvidence? = null
    internal val messages = TransientMessages()

    private fun captureHint(event: AccessibilityEvent, pkg: String, toast: Boolean) {
        if (current !== this || pkg == SYSTEM_UI_PACKAGE || pkg == packageName || event.isPassword) return
        val app = museHand
        if (!app.status.working.value || !app.prefs.agreed.value) return
        val state = windowState ?: return
        val policy = app.prefs.policy.value
        if (state.activePackage != pkg || policy.paused || pkg in policy.blockedPackages ||
            policy.blocksAny(state.visiblePackages) || ScreenSafety.privateWindow(state.visiblePackages, pkg) ||
            pkg == currentImePackage()) return
        val text = if (toast) {
            if (event.className?.toString() != "android.widget.Toast" ||
                event.parcelableData is android.app.Notification) return
            event.text.singleOrNull()?.toString()
        } else {
            if (event.windowId != state.activeWindowId ||
                event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT == 0) return
            val node = event.source ?: return
            try {
                if (node.liveRegion == android.view.View.ACCESSIBILITY_LIVE_REGION_NONE || node.isEditable ||
                    node.privateData || !node.isVisibleToUser || node.packageName?.toString() != pkg) return
                node.text?.toString()
            } finally {
                node.recycle()
            }
        }
        if (text != null) messages.add(pkg, text, event.eventTime)
    }

    internal data class WindowState(
        val activePackage: String?,
        val activeWindowId: Int,
        val visiblePackages: Set<String>,
        val capturedAtMs: Long,
    )

    // Suppress only predicted synthetic starts. Physical outside-downs use the overlay independently.
    @Volatile internal var expectedGestureStarts = 0
    @Volatile private var gestureStart = 0L
    @Volatile internal var gestureDeadline = 0L
    internal fun expectGesture(count: Int = 1) {
        gestureStart = SystemClock.uptimeMillis()
        gestureDeadline = gestureStart + if (count > 1) 300 else 120
        expectedGestureStarts = count
    }
    internal fun externalTouch() {
        // The companion also receives ACTION_OUTSIDE during owner confirmation.
        if (actionGuard.active) return
        expectedGestureStarts = 0
        messages.clear()
        touchEpoch++
        if (museHand.status.working.value && !museHand.prefs.policy.value.paused) {
            MuseLinkService.instance?.ownerTouched()
            if (!museHand.prefs.policy.value.guideOnly) android.widget.Toast.makeText(this, gg.ogzkl.musehand.R.string.end_handoff, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    @Volatile var touchEpoch = 0L
        private set
    @Volatile var inputEpoch = 0L
        private set
    val cursor = MuseCursor(this)
    internal val edgeLight by lazy { EdgeLight(this) }
    internal val actionGuard by lazy { ActionGuardOverlay(this) }
    @Volatile internal var companionFace: MuseCompanion? = null
        private set
    internal val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
    @Volatile var lastStructuralMs: Long = 0
        private set
    @Volatile var lastEventMs: Long = 0
        private set
    @Volatile private var windowState: WindowState? = null
    @Volatile private var cachedImePackage: String? = null
    private val periodic = PeriodicClock()
    private val periodicCount = AtomicLong()
    private val totalEvents = AtomicLong(0L)
    private val ignoredEvents = AtomicLong(0L)
    private val systemUiEvents = AtomicLong(0L)
    private val eventCounts = ConcurrentHashMap<String, AtomicLong>()

    internal fun periodicEvents() = periodicCount.get()
    internal fun eventMetricsSnapshot(): Map<String, Long> = mapOf(
        "total" to totalEvents.get(),
        "ignored" to ignoredEvents.get(),
        "systemui" to systemUiEvents.get(),
    )

    internal fun eventCountsByPackage(): Map<String, Long> =
        eventCounts.entries.associate { it.key to it.value.get() }

    internal fun resetEventMetrics() {
        periodicCount.set(0L)
        totalEvents.set(0L)
        ignoredEvents.set(0L)
        systemUiEvents.set(0L)
        eventCounts.clear()
    }

    private fun currentImePackage(): String? = cachedImePackage ?: runCatching {
        Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.substringBefore('/')
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()?.also { cachedImePackage = it }

    private data class WindowHint(val id: Int, val pkg: String, val at: Long)
    @Volatile private var windowHint: WindowHint? = null

    internal fun foregroundMatches(pkg: String): Boolean {
        cachedWindowState().activePackage?.let { return it == pkg }
        // Some Settings panels expose a window event but no readable accessibility root.
        val hint = windowHint ?: return false
        if (hint.pkg != pkg || SystemClock.uptimeMillis() - hint.at !in 0L..8_000L) return false
        return windows.any { it.id == hint.id && it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
    }

    internal fun cachedWindowState(): WindowState {
        val now = SystemClock.uptimeMillis()
        windowState?.takeIf { now - it.capturedAtMs in 0L..WINDOW_CACHE_TTL_MS }?.let { return it }
        return freshWindowState()
    }

    internal fun freshWindowState(): WindowState {
        val visible = mutableSetOf<String>()
        var activePkg: String? = null
        var activeWin = -1
        for (w in runCatching { windows }.getOrDefault(emptyList())) {
            if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val pkg = w.root?.packageName?.toString()
            if (pkg != null) visible += pkg
            if (w.isActive) {
                activePkg = pkg
                activeWin = w.id
            }
        }
        if (activeWin < 0 || activePkg == null) {
            val root = runCatching { rootInActiveWindow }.getOrNull()
            if (root != null) {
                if (activeWin < 0) activeWin = root.windowId
                if (activePkg == null) activePkg = root.packageName?.toString()
            }
        }
        if (activePkg != null) visible += activePkg
        return WindowState(activePkg, activeWin, visible, SystemClock.uptimeMillis()).also { windowState = it }
    }

    internal fun updateWindowState(activePackage: String?, activeWindowId: Int, visiblePackages: Set<String>) {
        windowState = WindowState(activePackage, activeWindowId, visiblePackages, SystemClock.uptimeMillis())
    }

    private var previousKeyboardMode: Int? = null
    @Volatile internal var keyboardHidden: Boolean = false
        private set

    internal fun suppressKeyboard(hide: Boolean) {
        val controller = softKeyboardController
        if (hide && previousKeyboardMode == null) {
            val old = controller.showMode
            if (old == SHOW_MODE_HIDDEN) {
                keyboardHidden = true
            } else if (controller.setShowMode(SHOW_MODE_HIDDEN)) {
                previousKeyboardMode = old
                keyboardHidden = true
            }
        } else if (!hide) {
            keyboardHidden = false
            val old = previousKeyboardMode ?: return
            if (controller.showMode != SHOW_MODE_HIDDEN || controller.setShowMode(old)) previousKeyboardMode = null
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        android.util.Log.i("MuseLifecycle","access_connected")
        PaymentStop.dismiss(this)
        AppLauncher.invalidateHomeCache()
        windowState = null
        current = this
        stoppedByPayment = false
        connected.value = true
        museHand.evaluation.lifecycle("access_connected")
        companionFace?.stop()
        companionFace = MuseCompanion(this).also { it.start() }
        lastEventMs = SystemClock.uptimeMillis()
        // Accessibility services are started by the system after a reboot and may start the link from the background.
        val prefs = museHand.prefs
        if (prefs.agreed.value && prefs.shouldRun && !MuseLinkService.running.value && !MuseLinkService.start(this, withMicrophone = false)) {
            // Android refused the background start: an accessibility service may open an activity, and the
            // invisible TalkActivity starts the link from the foreground.
            runCatching {
                startActivity(TalkTrigger.intent(this).putExtra(TalkActivity.EXTRA_START_ONLY, true))
            }
        }
    }

    override fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        companionFace?.handleKey(event)
        return false // Preserve system volume handling.
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val type = event?.eventType ?: return
        val pkg = event.packageName?.toString()
        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            if (!actionGuard.active) return
            actionGuard.permissionClick(event, pkg)
        }
        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            if (pkg != null && event.className?.toString() == "android.widget.Toast") captureHint(event, pkg, true)
            return
        }
        if (pkg != null && type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) captureHint(event, pkg, false)
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && event.windowId >= 0 && pkg != null) {
            windowHint = WindowHint(event.windowId, pkg, event.eventTime)
        }
        totalEvents.incrementAndGet()
        if (pkg != null) eventCounts.computeIfAbsent(pkg) { AtomicLong(0L) }.incrementAndGet()
        val isSystemUi = pkg == SYSTEM_UI_PACKAGE
        if (isSystemUi) systemUiEvents.incrementAndGet()
        if (type == AccessibilityEvent.TYPE_VIEW_SCROLLED && pkg != null) {
            lastScroll = gg.ogzkl.musehand.core.command.ScrollEvidence(pkg, event.windowId,
                event.eventTime, event.scrollY, event.maxScrollY, event.scrollX, event.maxScrollX,
                if (android.os.Build.VERSION.SDK_INT >= 28) event.scrollDeltaX else null,
                if (android.os.Build.VERSION.SDK_INT >= 28) event.scrollDeltaY else null,
                event.fromIndex, event.toIndex, event.itemCount)
        }
        if (type == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
            if (actionGuard.active) { /* owner interacting with the yellow-tier confirmation overlay */ }
            else if (expectedGestureStarts > 0 && event.eventTime in gestureStart..gestureDeadline && SystemClock.uptimeMillis() <= gestureDeadline) expectedGestureStarts--
            else externalTouch()
        }
        if (type == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
            type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) inputEpoch++
        val isWindowTransition = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        val priorState = windowState
        if (isWindowTransition) {
            windowState = null
            cachedImePackage = null
        }
        val isSelf = pkg == packageName
        val isImeNoise = !isWindowTransition && pkg != null && pkg == currentImePackage()
        val isSystemUiNoise = isSystemUi && !isWindowTransition
        val isUnrelatedBackground = !isWindowTransition && pkg != null &&
            priorState != null && priorState.visiblePackages.isNotEmpty() && pkg !in priorState.visiblePackages
        if (isSelf || isImeNoise || isSystemUiNoise || isUnrelatedBackground) {
            ignoredEvents.incrementAndGet()
        } else {
            val now = SystemClock.uptimeMillis()
            // Cosmetic events still invalidate every observation, ref and image.
            val cosmetic = type==AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                event.contentChangeTypes==AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT &&
                event.className?.toString() in setOf("android.widget.ProgressBar","android.widget.Chronometer","android.widget.TextClock")
            val tick = !cosmetic && type==AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                event.contentChangeTypes==AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT &&
                event.text.size==1 && event.text[0].length in 4..8 && ':' in event.text[0] &&
                museHand.evaluation.capabilityEnabled("dynamic_quiet") && runCatching {
                    val source=event.source ?: return@runCatching false
                    try {
                        val id=source.viewIdResourceName ?: return@runCatching false
                        if(source.isClickable || source.isEditable || source.privateData || source.isFocused ||
                            source.isCheckable || source.className!="android.widget.TextView") return@runCatching false
                        val box=android.graphics.Rect().also(source::getBoundsInScreen)
                        periodic.update("${event.windowId}:$id:$box",event.text[0].toString(),now)
                    } finally { source.recycle() }
                }.getOrDefault(false)
            if(tick) periodicCount.incrementAndGet()
            if (!cosmetic && !tick) lastStructuralMs=now
            lastEventMs = now
            changes.value = now
        }
        if (current !== this || !PaymentStop.matches(type, event.packageName, event.className)) return
        // Preserve shouldRun so the owner can restart the link by re-enabling accessibility.
        MuseLinkService.instance?.interruptTask(TaskEnd.PAYMENT)
        stoppedByPayment = true
        disableSelf()
        clear()
        stopService(Intent(this, MuseLinkService::class.java))
        runCatching { PaymentStop.remind(this) }
    }

    override fun onInterrupt() {
        actionGuard.dismiss()
        edgeLight.clear()
        cursor.clear()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clear()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clear()
        super.onDestroy()
    }

    private fun clear() {
        messages.clear()
        runCatching { suppressKeyboard(false) }
        windowState = null
        actionGuard.dismiss()
        edgeLight.clear()
        companionFace?.stop()
        companionFace = null
        cursor.clear()
        if (current === this) {
            android.util.Log.i("MuseLifecycle","access_detached payment=$stoppedByPayment")
            MuseLinkService.instance?.interruptTask(TaskEnd.ACCESS)
            current = null
            connected.value = false
            museHand.evaluation.lifecycle("access_detached")
        }
    }

    companion object {
        private const val WINDOW_CACHE_TTL_MS = 500L
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        internal val connected = kotlinx.coroutines.flow.MutableStateFlow(false)
        @Volatile internal var stoppedByPayment = false
        /** The connected service, or null while the owner has it turned off. */
        @Volatile var current: PilotAccessibilityService? = null
            private set
    }
}
