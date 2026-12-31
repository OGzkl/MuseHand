package gg.ogzkl.musehand.core.command

/** Bound to a single immutable observation. A copy, even with the same window, starts cold. */
internal class AdviceIndex(private val s: ScreenSnapshot) {
    @Volatile var prepared = false
    @Volatile var costUs = 0L
    val nodes by lazy { s.evidence() }
    val readOnlyNodes by lazy { nodes.map { if (it.ref == null) it else it.copy(ref = null) } }
    val labels by lazy { nodes.groupBy { it.text } }
    val listNodes by lazy { nodes.filter { it.listKey != null && !it.editable && it.text.isNotBlank() } }
    val search by lazy { s.activeWindow?.let { SearchRegion.find(s, it) } }
}

fun ScreenSnapshot.prepareAdvice(): Boolean {
    if (activeWindow == null || packageName == null || items.size !in 1..400 || incomplete ||
        protectedContent || visualFallbackSuggested || isLoading() || ScreenSafety.privateWindow(visiblePackages, packageName) ||
        ScreenSafety.risky(items) || items.any { it.password || it.guardedClick || it.dialogPart != null }) return false
    val start = System.nanoTime()
    index.labels
    index.listNodes
    index.search
    index.costUs = (System.nanoTime() - start) / 1000
    index.prepared = true
    return true
}

/** Restrict positive evidence without hiding other windows from the safety checks.
 * Legacy single-window readers may provide no ownership metadata at all. */
internal fun ScreenSnapshot.evidence(pkg: String? = packageName, window: Int? = activeWindow): List<ScreenItem> {
    if (pkg != null && packageName != null && pkg != packageName ||
        activeWindow != null && window != null && window != activeWindow) return emptyList()
    val owner = pkg ?: packageName
    val knownApps = items.any { it.app != null } || visiblePackages.size > 1
    val knownWindows = items.any { it.windowId != null }
    val id = window?.takeIf { it >= 0 } ?: activeWindow
    if (owner == null && knownApps || id == null && knownWindows &&
        items.filter { it.app == owner }.mapNotNull { it.windowId }.distinct().size > 1) return emptyList()
    return items.filter { item ->
        (!knownApps || item.app != null && item.app == owner) &&
            (!knownWindows || item.windowId != null && (id == null || id == item.windowId))
    }
}

/** Detached read-only evidence for display, advice, and search inspection (never retains node refs). */
internal fun ScreenSnapshot.readEvidence(pkg: String? = packageName, window: Int? = activeWindow): List<ScreenItem> {
    if (pkg == packageName && (window == null || window == activeWindow)) return index.readOnlyNodes
    return evidence(pkg, window).map { if (it.ref == null) it else it.copy(ref = null) }
}

/** Strict evidence for post-action verification: requires complete, non-risky foreground window. */
internal fun ScreenSnapshot.verifyEvidence(
    phone: PhoneActions,
    pkg: String? = packageName,
    window: Int? = phone.windowId(),
): List<ScreenItem> {
    if (incomplete || protectedContent || isLoading() || visualFallbackSuggested) return emptyList()
    val activePkg = pkg ?: packageName ?: return emptyList()
    if (packageName != activePkg || phone.activePackage() != activePkg) return emptyList()
    if (ScreenSafety.privateWindow(visiblePackages, activePkg) || ScreenSafety.risky(items)) return emptyList()
    val win = window?.takeIf { it >= 0 } ?: activeWindow
    if (win != null && activeWindow != null && win != activeWindow) return emptyList()
    return evidence(activePkg, win)
}

/** True only when a node still carries an actionable handle bound to the active app and window. */
internal fun ScreenItem.isLiveWriteTarget(pkg: String?, window: Int): Boolean =
    enabled && !password && !guardedClick && dialogPart == null &&
        (app == null || app == pkg) &&
        (windowId == null || windowId == window) &&
        ref != null

internal fun ScreenSnapshot.canVerifyGone(phone: PhoneActions): Boolean =
    !incomplete && !protectedContent && items.none { it.dialogPart != null } && !isLoading() && !visualFallbackSuggested &&
        packageName != null && packageName == phone.activePackage() && !keyboardVisible &&
        (visiblePackages.isEmpty() || packageName !in phone.visiblePackages() || visiblePackages == phone.visiblePackages()) &&
        !ScreenSafety.privateWindow(visiblePackages, packageName) &&
        !ScreenSafety.risky(items) &&
        items.none { it.app == packageName && it.windowId != null && it.windowId != phone.windowId() } &&
        evidence(packageName, phone.windowId()).isNotEmpty()