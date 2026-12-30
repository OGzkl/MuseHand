// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/**
 * Shared snapshot observation record with before/after capture telemetry so [Settle] and [PlanExecutor]
 * enforce identical consistency, freshness, and safety checks before reusing any captured screen.
 */
data class ObservedSnapshot(
    val snap: ScreenSnapshot,
    val readStart: Long,
    val readEnd: Long,
    val eventBefore: Long,
    val eventAfter: Long,
    val pkg: String?,
    val visible: Set<String>,
    val windowBefore: Int,
    val windowAfter: Int,
    val rotationBefore: Int,
    val rotationAfter: Int,
    val touchBefore: Long,
    val touchAfter: Long,
    val structural: Int,
) {
    val readMs: Long get() = (readEnd - readStart).coerceAtLeast(0L)

    fun isConsistent(): Boolean =
        eventBefore == eventAfter &&
            windowBefore == windowAfter &&
            rotationBefore == rotationAfter &&
            touchBefore == touchAfter

    fun isReusable(phone: PhoneActions, now: Long, maxAgeMs: Long = MAX_REUSE_AGE_MS): Boolean {
        if (!isConsistent() || snap.activeWindow != null && snap.activeWindow != windowAfter) return false
        if (snap.dynamicSurface() && now-readEnd > 180L) return false
        if (phone.lastEventMs() != eventAfter) return false
        if (now - readEnd !in 0L..maxAgeMs) return false
        if (phone.activePackage() != pkg || phone.windowId() != windowAfter ||
            phone.rotation() != rotationAfter || phone.touchEpoch() != touchAfter ||
            phone.visiblePackages() != visible) return false
        if (snap.incomplete || snap.protectedContent || snap.isLoading() ||
            ScreenSafety.risky(snap.items) || snap.items.any { it.password }) return false
        return true
    }

    companion object {
        const val MAX_REUSE_AGE_MS = 450L

        suspend fun capture(
            phone: PhoneActions,
            clock: Clock,
            reader: suspend () -> ScreenSnapshot? = phone::snapshot,
        ): ObservedSnapshot? {
            val eventBefore = phone.lastEventMs()
            val winBefore = phone.windowId()
            val rotBefore = phone.rotation()
            val touchBefore = phone.touchEpoch()
            val readStart = clock.nowMs()
            val snap = reader() ?: return null
            val readEnd = clock.nowMs()
            val eventAfter = phone.lastEventMs()
            val winAfter = phone.windowId()
            val rotAfter = phone.rotation()
            val touchAfter = phone.touchEpoch()
            return ObservedSnapshot(
                snap = snap,
                readStart = readStart,
                readEnd = readEnd,
                eventBefore = eventBefore,
                eventAfter = eventAfter,
                pkg = snap.packageName,
                visible = snap.visiblePackages,
                windowBefore = winBefore,
                windowAfter = winAfter,
                rotationBefore = rotBefore,
                rotationAfter = rotAfter,
                touchBefore = touchBefore,
                touchAfter = touchAfter,
                structural = TreeSignature.structural(snap),
            )
        }
    }
}
