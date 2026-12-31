// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y

import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.core.command.ScreenSafety
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import gg.ogzkl.musehand.core.command.Clock
import gg.ogzkl.musehand.core.command.GlobalAction
import gg.ogzkl.musehand.core.command.KeyAction
import gg.ogzkl.musehand.core.command.LauncherApp
import gg.ogzkl.musehand.core.command.PhoneActions
import gg.ogzkl.musehand.core.command.Point
import gg.ogzkl.musehand.core.command.Readiness
import gg.ogzkl.musehand.core.command.ScreenItem
import gg.ogzkl.musehand.core.command.ScreenSnapshot
import gg.ogzkl.musehand.core.command.Screenshot
import gg.ogzkl.musehand.core.command.ScrollPick
import gg.ogzkl.musehand.core.command.TapKind
import gg.ogzkl.musehand.core.command.TextField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

object AndroidClock : Clock {
    override fun nowMs() = SystemClock.uptimeMillis()
    override suspend fun sleep(ms: Long) = delay(ms)
}

/**
 * core's [PhoneActions] over the accessibility service. Every call finds the service afresh: the owner may turn it
 * off at any time, and then calls answer "not possible" instead of failing.
 */
class AccessibilityPhone(context: Context) : PhoneActions {
    private val lightOwner = Any()
    override fun controlLight(active: Boolean, immediate: Boolean) {
        service?.edgeLight?.signal(lightOwner, active, immediate)
    }
    override val taskAdvice get() = (app as? gg.ogzkl.musehand.MuseHandApp)?.journal?.advice
    override val diagnostics = gg.ogzkl.musehand.core.command.InputDiagnostics()
    override val imageDelivery get() = (app as gg.ogzkl.musehand.MuseHandApp).prefs.imageDelivery.value
    override val speed get() = (app as gg.ogzkl.musehand.MuseHandApp).prefs.actionSpeed.value
    override val keyboardSuppressed get() = service?.keyboardHidden == true
    private val app = context.applicationContext
    private val display = DisplayInfo(app)
    private val launcher = AppLauncher(app)
    private var screenshotter: Pair<AccessibilityService, Screenshotter>? = null
    private val memory = DeviceMemory(app, ::packageVersion)

    internal fun shouldPreferGesture(pkg: String?, role: String?, resourceId: String? = null, within: String? = null) =
        memory.shouldPreferGesture(pkg, role, resourceId, within)

    override fun recordTapOutcome(pkg: String?, role: String?, via: String, effective: Boolean) {
        recordTapOutcome(pkg, role, via, effective, null, null)
    }

    override fun recordTapOutcome(pkg: String?, role: String?, via: String, effective: Boolean, resourceId: String?, within: String?) =
        memory.recordTapOutcome(pkg, role, via, effective, resourceId, within)

    /** Shared strict live-node identity/window/bounds/text validation used by both Accessibility and Shizuku tap backends. */
    internal fun verifyLiveNode(
        node: AccessibilityNodeInfo,
        target: ScreenItem,
        x: Double,
        y: Double,
        state: PilotAccessibilityService.WindowState,
    ): String? {
        if (!node.isVisibleToUser || !node.isEnabled ||
            VisibleArea.offscreen(node) || node.isEditable != target.editable || node.isClickable != target.clickable ||
            (target.role != null && node.className?.toString()?.substringAfterLast('.')?.take(64) != target.role) ||
            node.collectionItemInfo?.let { info ->
                (info.rowIndex >= 0 && target.row != info.rowIndex) ||
                    (info.columnIndex >= 0 && target.column != info.columnIndex)
            } == true ||
            node.privateData || node.windowId != state.activeWindowId || node.windowId != target.windowId ||
            node.packageName?.toString() != target.app || target.app != state.activePackage ||
            (target.resourceId != null && node.viewIdResourceName != target.resourceId)) return "identity_changed"
        val density = display.density()
        val box = android.graphics.Rect().also(node::getBoundsInScreen)
        if (!box.contains((x * density).toInt(), (y * density).toInt())) return "bounds_changed"
        val text = when {
            target.hint -> node.hintText ?: node.text
            !node.isShowingHintText && !node.text.isNullOrBlank() -> node.text
            else -> node.contentDescription
        }
        if (text?.toString().orEmpty().trim() != target.text) return "label_changed"
        return null
    }

    internal fun freshWindowStateForTap(): PilotAccessibilityService.WindowState? {
        val s = service ?: return null
        val t0 = SystemClock.uptimeMillis()
        val state = s.freshWindowState()
        diagnostics.mark("window_refresh_ms", (SystemClock.uptimeMillis() - t0).coerceAtLeast(0L))
        return state
    }

    private val service: PilotAccessibilityService? get() = PilotAccessibilityService.current

    override fun readiness() = Readiness(
        accessibility = service != null,
        sdkInt = Build.VERSION.SDK_INT,
        screenshotSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
        imeAccess = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
    )

    override val strictFreshness: Boolean get() = (app as gg.ogzkl.musehand.MuseHandApp).prefs.strictFreshness.value
    override fun eventMetrics(): Map<String, Long> = service?.eventMetricsSnapshot().orEmpty()
    override fun lastStructuralMs() = service?.lastStructuralMs ?: lastEventMs()
    override fun lastEventMs() = service?.lastEventMs ?: 0L
    override fun ownerDecision() = service?.actionGuard?.decision ?: gg.ogzkl.musehand.core.command.OwnerDecision.NONE
    override suspend fun ownerSnapshot() = snapshot()
    override suspend fun awaitChange(clock: Clock, after: Long, timeoutMs: Long) {
        val events = service?.changes ?: return clock.sleep(timeoutMs)
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { events.first { it > after } }
    }
    override fun displaySizeDp(): Point = display.sizeDp()
    override fun matchesFocus(item: ScreenItem, field: TextField): Boolean =
        item.ref != null && service?.let { TextEntry(it).current(field) } == item.ref
    override fun scrollEvidence() = service?.lastScroll
    override fun messageSequence() = service?.messages?.sequence ?: 0L
    override fun messagesAfter(pkg: String, sequence: Long) =
        service?.messages?.read(pkg, SystemClock.uptimeMillis(), sequence).orEmpty()
    override fun transientMessages(pkg: String) = service?.messages?.read(pkg, SystemClock.uptimeMillis()).orEmpty()
    override fun activePackage(): String? = service?.cachedWindowState()?.activePackage
    override fun foregroundMatches(pkg: String) = service?.foregroundMatches(pkg) == true

    override fun visiblePackages(): Set<String> = service?.cachedWindowState()?.visiblePackages ?: emptySet()

    internal suspend fun speculative(yieldRead: () -> Boolean): ScreenSnapshot? = withContext(Dispatchers.Default) {
        service?.let { runCatching { ScreenTreeReader(it, display, null, yieldRead).read() }.getOrNull() }
            ?.takeIf { it.items.isNotEmpty() && !it.visualFallbackSuggested && !yieldRead() }
    }

    override suspend fun snapshot(): ScreenSnapshot? = withContext(Dispatchers.Default) {
        service?.let {
            diagnostics.mark("periodic_events_total",it.periodicEvents())
            android.os.Trace.beginSection("MuseHand.tree")
            try { runCatching { ScreenTreeReader(it, display, diagnostics).read() }.getOrNull() }
            finally { android.os.Trace.endSection() }
        }
    }

    override suspend fun requestFocus(item: ScreenItem): Boolean {
        val service = service ?: return false
        val node = item.ref as? AccessibilityNodeInfo ?: return false
        val epoch = diagnostics.inputGeneration ?: service.museHand.actionGate.generation
        val touch = touchEpoch()
        val state = service.freshWindowState()
        if (!node.refresh() || !node.isVisibleToUser || VisibleArea.offscreen(node) || !node.isEditable ||
            !node.isEnabled || node.privateData || node.isFocused || node.windowId != state.activeWindowId ||
            item.windowId != node.windowId || item.app != state.activePackage || node.packageName?.toString() != item.app ||
            item.resourceId != node.viewIdResourceName || (!node.isShowingHintText && !node.text.isNullOrEmpty()) ||
            epoch != service.museHand.actionGate.generation || touch != touchEpoch() ||
            service.museHand.prefs.policy.value.paused || service.companionFace?.ownerTouching == true) return false
        diagnostics.mark("dispatch_ms", SystemClock.uptimeMillis())
        return node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }

    override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String? {
        diagnostics.mark("tap_backend", "accessibility")
        fun reject(reason: String): String? { diagnostics.mark("tap_reason", reason); return null }
        val s = service ?: return reject("offline")
        val epoch = diagnostics.inputGeneration ?: s.museHand.actionGate.generation
        val touch = touchEpoch()
        val orientation = rotation()
        fun valid() = epoch == s.museHand.actionGate.generation && touch == touchEpoch() &&
            orientation == rotation() && !s.museHand.prefs.policy.value.paused && service === s &&
            s.companionFace?.ownerTouching != true && (target == null ||
                (target.app == activePackage() && target.windowId == windowId()))
        var resolved = target?.ref as? AccessibilityNodeInfo
        if (target != null && resolved?.refresh() == false) {
            if (target.guardedClick || target.password || !valid()) return reject("node_stale")
            val event = lastEventMs()
            val live = snapshot() ?: return reject("refresh_failed")
            if (ScreenSafety.yellowAction(target) != null || ScreenSafety.risky(live.items) ||
                ScreenSafety.privateWindow(live.visiblePackages, live.packageName) ||
                s.museHand.prefs.policy.value.blocksAny(live.visiblePackages) ||
                live.incomplete || live.protectedContent || live.packageName != target.app ||
                live.items.any { it.password } || event != lastEventMs() || !valid()) return reject("unstable")
            resolved = live.items.singleOrNull { it.copy(ref = null) == target.copy(ref = null) }?.ref as? AccessibilityNodeInfo
                ?: return reject("no_unique_match")
            if (!resolved.refresh()) return reject("node_stale")
            diagnostics.mark("tap_rematched", true)
        }
        val node = resolved
        if (target != null) {
            val revalStart = SystemClock.uptimeMillis()
            val state = freshWindowStateForTap() ?: return reject("offline")
            diagnostics.mark("tap_window", state.activeWindowId)
            if (node == null) return reject("node_stale")
            if (Build.VERSION.SDK_INT >= 33 && target.nodeIdentity != null && node.uniqueId != target.nodeIdentity)
                return reject("identity_changed")
            verifyLiveNode(node, target, x, y, state)?.let { return reject(it) }
            diagnostics.mark("tap_revalidation_ms", (SystemClock.uptimeMillis() - revalStart).coerceAtLeast(0L))
            if (target.guardedClick) {
                diagnostics.mark("tap_reason", "control_changed")
                if (target.dialogPart!=null) {
                    if (node.viewIdResourceName!=target.dialogPart) return null
                } else if (!node.isCheckable || (Build.VERSION.SDK_INT>=36 &&
                    node.checked !in setOf(AccessibilityNodeInfo.CHECKED_STATE_TRUE,AccessibilityNodeInfo.CHECKED_STATE_FALSE)) ||
                    node.isChecked!=target.checked) return null
                if (!valid()) return reject("cancelled")
                diagnostics.mark("tap_backend", "control")
                diagnostics.mark("dispatch_ms", SystemClock.uptimeMillis())
                val ok = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                diagnostics.dispatched(SystemClock.uptimeMillis())
                diagnostics.mark("tap_accepted", ok)
                return if (ok) { diagnostics.mark("tap_reason", "accepted"); "node" } else reject("rejected")
            }
        }
        if (!valid()) return reject("cancelled")
        val preferGesture = target != null && !target.guardedClick && ScreenSafety.yellowAction(target) == null &&
            shouldPreferGesture(target.app ?: activePackage(), target.role, target.resourceId, target.within)
        if (preferGesture) diagnostics.mark("tap_learned_gesture", true)
        return GestureDriver(s, display).tap(x, y, kind, node, diagnostics, ::valid, preferGesture)
    }

    override suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, durationMs: Long, fling: Boolean): Boolean {
        val s = service ?: return false
        return GestureDriver(s, display).swipe(fromX, fromY, toX, toY, durationMs, fling)
    }

    override suspend fun global(action: GlobalAction): Boolean = service?.performGlobalAction(GlobalKeys.id(action) ?: return false) == true

    override fun touchEpoch() = service?.touchEpoch ?: -1L
    override fun inputEpoch() = service?.inputEpoch ?: 0L
    override fun navigationMemory(version: Long, save: String?): String? = memory.navigationMemory(version, save)

    override fun packageVersion(pkg: String): Long? = runCatching {
        val info = service?.packageManager?.getPackageInfo(pkg,0) ?: return null
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }.getOrNull()

    override suspend fun scrollList(window: Int, path: String, touch: Long) =
        moveList("com.android.settings",window,path,touch,true,.75f)

    override suspend fun moveList(pkg: String, window: Int, path: String, touch: Long, down: Boolean, amount: Float): Boolean {
        val s = service ?: return false
        var node = s.rootInActiveWindow ?: return false
        fun stop(reason:String):Boolean { diagnostics.mark("node_status",reason); return false }
        diagnostics.mark("backend_actual","node")
        for (part in path.split('/').drop(1)) node = node.getChild(part.toIntOrNull() ?: return stop("bad_path")) ?: return stop("path_changed")
        val state = s.freshWindowState()
        if (!node.refresh() || !node.isScrollable || !node.isVisibleToUser || VisibleArea.offscreen(node) || sideways(node) ||
            node.windowId != window || state.activeWindowId != window || node.packageName?.toString() != pkg || activePackage() != pkg ||
            touchEpoch() != touch) return stop("node_stale")
        val direction = if (down) AccessibilityAction.ACTION_SCROLL_DOWN.id else AccessibilityAction.ACTION_SCROLL_UP.id
        val action = if (node.actionList.any { it.id == direction }) direction else
            if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val ids=node.actionList.map { it.id }
        val forward=AccessibilityAction.ACTION_SCROLL_DOWN.id in ids || AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in ids
        val backward=AccessibilityAction.ACTION_SCROLL_UP.id in ids || AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in ids
        diagnostics.mark("forward",forward)
        diagnostics.mark("backward",backward)
        if (action !in ids && (forward || backward)) return stop("direction_unavailable")
        fun send(args:android.os.Bundle?=null):Boolean {
            val ok=node.performAction(action,args)
            diagnostics.mark("node_status",if(ok) "accepted" else "rejected")
            diagnostics.outcome("node",ok,SystemClock.uptimeMillis())
            return ok
        }
        if (Build.VERSION.SDK_INT >= 35 && node.isGranularScrollingSupported) {
            val args = android.os.Bundle().apply {
                putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_SCROLL_AMOUNT_FLOAT, amount)
            }
            diagnostics.mark("granular",true)
            return send(args)
        }
        diagnostics.mark("granular",false)
        // Prefer the node action. Only use a bounded gesture when no semantic action exists.
        if(action in ids || !diagnostics.usable("gesture",SystemClock.uptimeMillis())) return send()
        val rect=Rect().also(node::getBoundsInScreen)
        val displaySize=display.sizePx()
        if(!rect.intersect(0,0,displaySize.x,displaySize.y) || rect.height()<180 || rect.width()<96)
            return stop("unsafe_bounds")
        val density=display.density().toDouble()
        val center=rect.exactCenterY()/density
        val x=rect.exactCenterX()/density
        val span=(if(down) 1 else -1)*rect.height()*amount.coerceIn(.35f,.70f)/(2*density)
        if(window!=windowId() || activePackage()!=pkg || touchEpoch()!=touch) return stop("node_stale")
        diagnostics.mark("backend_actual","bounded_gesture")
        val accepted=GestureDriver(s,display).swipe(x,center+span,x,center-span,300,false)
        diagnostics.outcome("gesture",accepted,SystemClock.uptimeMillis())
        return accepted
    }

    override suspend fun scroll(forward: Boolean): Boolean = withContext(Dispatchers.Default) {
        val s = service ?: return@withContext false
        val node = verticalScrollable(s) ?: return@withContext false
        val direct = if (forward) AccessibilityAction.ACTION_SCROLL_DOWN else AccessibilityAction.ACTION_SCROLL_UP
        if (node.actionList.any { it.id == direct.id }) return@withContext node.performAction(direct.id)
        node.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
    }

    override suspend fun launcherApps(): List<LauncherApp> = withContext(Dispatchers.Default) {
        diagnostics.mark("app_functions",runCatching { launcher.functionAccess() }.getOrDefault("unavailable"))
        launcher.apps()
    }
    override suspend fun launch(app: LauncherApp): Boolean = AppLauncher(service ?: return false).launch(app)
    override suspend fun openRoute(route: gg.ogzkl.musehand.core.command.DirectRoute, uri: String): Boolean =
        AppLauncher(service ?: return false).openRoute(route, uri)
    override fun trustedDestination(page: gg.ogzkl.musehand.core.command.SystemPage, pkg:String?):Boolean {
        if (pkg==page.pkg) return true
        if (pkg!="com.miui.securitycenter" || page.wire !in setOf("storage","apps","battery")) return false
        return runCatching {
            val flags=app.packageManager.getApplicationInfo(pkg,0).flags
            flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or
                android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)!=0
        }.getOrDefault(false)
    }
    override suspend fun openPage(page: gg.ogzkl.musehand.core.command.SystemPage): Boolean = AppLauncher(service ?: return false).openSystemPage(page)
    override fun homePackages(): Set<String> {
        val t0 = SystemClock.uptimeMillis()
        val (pkgs, hit) = launcher.homePackagesDetailed()
        diagnostics.mark("home_cache_hit", hit)
        diagnostics.mark("home_lookup_ms", (SystemClock.uptimeMillis() - t0).coerceAtLeast(0L))
        return pkgs
    }

    override fun invalidateHomeCache() = launcher.invalidateHomeCache()

    override fun rotation() = display.rotation()
    override fun windowId() = service?.cachedWindowState()?.activeWindowId ?: -1

    override suspend fun recognize(image: Screenshot.Jpeg, region: gg.ogzkl.musehand.core.command.OcrRegion) =
        LocalOcr.read(image, region)

    override suspend fun screenshot(request: gg.ogzkl.musehand.core.command.ShotRequest): Screenshot {
        val s = service ?: return Screenshot.Unavailable("accessibility_off")
        val shooter = screenshotter?.takeIf { it.first === s }?.second ?: run { screenshotter?.second?.release(); Screenshotter(s).also { screenshotter = s to it } }
        if (shooter.canCaptureWindowDirectly()) return withContext(Dispatchers.Default) { shooter.jpeg(request) }
        return s.edgeLight.withoutGlow { withContext(Dispatchers.Default) { shooter.jpeg(request) } }
    }

    override fun guide(x: Double, y: Double, hint: String?, durationMs: Long): Boolean {
        val s = service ?: return false
        s.cursor.guide(display.toPx(x), display.toPx(y), hint, durationMs)
        return true
    }

    override suspend fun focusedField(): TextField? = service?.let { TextEntry(it).focused() }
    override suspend fun reread(field: TextField): TextField? = service?.let { TextEntry(it, diagnostics).reread(field) }
    override suspend fun setText(field: TextField, value: String, caret: Int) = service?.let { TextEntry(it, diagnostics).setText(field, value, caret) } == true
    override suspend fun paste(field: TextField, text: String, replaceAll: Boolean) = service?.let { TextEntry(it, diagnostics).paste(field, text, replaceAll) } == true
    override suspend fun imeCommit(field: TextField, text: String, replaceAll: Boolean) =
        service?.let { TextEntry(it, diagnostics).imeCommit(field, text, replaceAll) } == true

    override suspend fun enter(field: TextField): String? = service?.let { TextEntry(it, diagnostics).enter(field) }

    override suspend fun key(action: KeyAction, field: TextField?): String? {
        val s = service ?: return null
        return GlobalKeys.press(s, TextEntry(s, diagnostics), action, field)
    }

    override suspend fun confirmAction(label: String, packageName: String?): Boolean? =
        confirmAction(label, packageName, null)

    override suspend fun confirmAction(label: String, packageName: String?, summary: String?): Boolean? {
        val s = service ?: return false
        val appName = packageName?.let { pkg ->
            runCatching {
                val info = app.packageManager.getApplicationInfo(pkg, 0)
                app.packageManager.getApplicationLabel(info).toString()
            }.getOrNull()
        } ?: packageName
        val began = SystemClock.uptimeMillis()
        return try { s.actionGuard.confirm(label, appName, summary) }
        finally { diagnostics.mark("guard_wait_ms", SystemClock.uptimeMillis()-began) }
    }

    private fun verticalScrollable(s: AccessibilityService): AccessibilityNodeInfo? {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val candidates = mutableListOf<ScrollPick.Candidate>()
        fun walk(node: AccessibilityNodeInfo, budget: IntArray) {
            if (budget[0]-- <= 0) return
            if (node.isScrollable && node.isVisibleToUser) {
                val r = Rect().also(node::getBoundsInScreen)
                nodes += node
                candidates += ScrollPick.Candidate(r.width() * r.height(), sideways(node), upDown(node))
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, budget) }
        }
        s.rootInActiveWindow?.let { walk(it, intArrayOf(4_000)) }
        return ScrollPick.vertical(candidates)?.let(nodes::get)
    }

    private fun upDown(node: AccessibilityNodeInfo): Boolean {
        val ids = node.actionList.map { it.id }
        val paging = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            listOf(AccessibilityAction.ACTION_PAGE_UP.id, AccessibilityAction.ACTION_PAGE_DOWN.id)
        } else {
            emptyList()
        }
        return (listOf(AccessibilityAction.ACTION_SCROLL_UP.id, AccessibilityAction.ACTION_SCROLL_DOWN.id) + paging).any { it in ids }
    }

    private fun sideways(node: AccessibilityNodeInfo): Boolean {
        val ids = node.actionList.map { it.id }
        val paging = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            listOf(AccessibilityAction.ACTION_PAGE_LEFT.id, AccessibilityAction.ACTION_PAGE_RIGHT.id)
        } else {
            emptyList()
        }
        val oneRow = node.collectionInfo?.let { it.rowCount == 1 && it.columnCount > 1 } == true
        return oneRow || (listOf(AccessibilityAction.ACTION_SCROLL_LEFT.id, AccessibilityAction.ACTION_SCROLL_RIGHT.id) + paging).any { it in ids }
    }
}
