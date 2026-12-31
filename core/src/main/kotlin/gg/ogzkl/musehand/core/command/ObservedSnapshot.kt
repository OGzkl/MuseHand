// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import java.util.concurrent.atomic.AtomicLong

enum class SnapshotSource { FRESH_READ, PREVIEW_CACHE, SETTLED_ACTION }

/**
 * Shared snapshot observation record with before/after capture telemetry so [Settle], [PlanExecutor],
 * and [PageObserver] enforce identical consistency, freshness, and role separation (read / verify / write).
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
    val sampleId: Long = nextSampleId(),
    val pageVersion: Long = 0L,
    val generation: Long = 0L,
    val inputEpochBefore: Long = 0L,
    val inputEpochAfter: Long = 0L,
    val source: SnapshotSource = SnapshotSource.FRESH_READ,
    val detached: Boolean = false,
) {
    val readMs: Long get() = (readEnd - readStart).coerceAtLeast(0L)

    fun isConsistent(): Boolean =
        eventBefore == eventAfter &&
            windowBefore == windowAfter &&
            rotationBefore == rotationAfter &&
            touchBefore == touchAfter &&
            inputEpochBefore == inputEpochAfter &&
            snap.packageName == pkg &&
            !snap.incomplete

    /** Core live-context validity shared by read cache and live action authorization (#20). */
    private fun hasValidLiveContext(phone: PhoneActions, now: Long, maxAgeMs: Long): Boolean {
        if (!isConsistent() || snap.activeWindow != null && snap.activeWindow != windowAfter) return false
        if (snap.dynamicSurface() && now - readEnd > 180L) return false
        if (phone.lastEventMs() != eventAfter) return false
        if (now - readEnd !in 0L..maxAgeMs) return false
        if (phone.activePackage() != pkg || phone.windowId() != windowAfter ||
            phone.rotation() != rotationAfter || phone.touchEpoch() != touchAfter ||
            phone.inputEpoch() != inputEpochAfter || phone.visiblePackages() != visible) return false
        if (snap.incomplete || snap.protectedContent || snap.isLoading() ||
            ScreenSafety.risky(snap.items) || snap.items.any { it.password }) return false
        return true
    }

    /** Read-only reuse check: excludes extended body (> MAX_CHARS) from generic cache reuse (#20). */
    fun canReuseForRead(phone: PhoneActions, now: Long, maxAgeMs: Long = MAX_REUSE_AGE_MS): Boolean =
        hasValidLiveContext(phone, now, maxAgeMs) && snap.items.none { it.text.length > ScreenItems.MAX_CHARS }

    /** Backwards-compatible alias for read-only reuse. */
    fun isReusable(phone: PhoneActions, now: Long, maxAgeMs: Long = MAX_REUSE_AGE_MS): Boolean =
        canReuseForRead(phone, now, maxAgeMs)

    /** Post-action verification: forbids cached previews and requires a fresh sample captured after the action. */
    fun canVerifyAction(
        phone: PhoneActions,
        now: Long,
        actionInputEpoch: Long,
        preActionSampleId: Long? = null,
        actionAtMs: Long = 0L,
        maxAgeMs: Long = MAX_REUSE_AGE_MS,
    ): Boolean {
        if (source == SnapshotSource.PREVIEW_CACHE) return false
        if (preActionSampleId != null && sampleId == preActionSampleId) return false
        if (inputEpochAfter < actionInputEpoch || readEnd < actionAtMs) return false
        if (!isConsistent() || snap.activeWindow != null && snap.activeWindow != windowAfter) return false
        if (now - readEnd !in 0L..maxAgeMs) return false
        if (phone.activePackage() != pkg || phone.windowId() != windowAfter ||
            phone.rotation() != rotationAfter || phone.touchEpoch() != touchAfter ||
            phone.inputEpoch() != inputEpochAfter || phone.visiblePackages() != visible) return false
        if (snap.incomplete || snap.protectedContent || snap.isLoading()) return false
        return true
    }

    /** Live action authorization: fresh attached read; permits extended body text on the live screen (#20). */
    fun canAuthorizeWrite(phone: PhoneActions, now: Long, maxAgeMs: Long = MAX_WRITE_AGE_MS): Boolean =
        !detached && source == SnapshotSource.FRESH_READ && hasValidLiveContext(phone, now, maxAgeMs)

    fun isDistinctSampleFrom(other: ObservedSnapshot?): Boolean =
        other == null || sampleId != other.sampleId

    companion object {
        const val MAX_REUSE_AGE_MS = 450L
        const val MAX_WRITE_AGE_MS = 200L
        private val sampleSeq = AtomicLong(0L)

        fun nextSampleId(): Long = sampleSeq.incrementAndGet()

        suspend fun capture(
            phone: PhoneActions,
            clock: Clock,
            reader: suspend () -> ScreenSnapshot? = phone::snapshot,
        ): ObservedSnapshot? {
            val eventBefore = phone.lastEventMs()
            val winBefore = phone.windowId()
            val rotBefore = phone.rotation()
            val touchBefore = phone.touchEpoch()
            val inputBefore = phone.inputEpoch()
            val readStart = clock.nowMs()
            val snap = reader() ?: return null
            val readEnd = clock.nowMs()
            val eventAfter = phone.lastEventMs()
            val winAfter = phone.windowId()
            val rotAfter = phone.rotation()
            val touchAfter = phone.touchEpoch()
            val inputAfter = phone.inputEpoch()
            val observed = (phone as? PageObserver)?.latestObservation()?.takeIf { it.snap === snap }
            val source = observed?.source ?: SnapshotSource.FRESH_READ
            val detached = observed?.detached ?: (source == SnapshotSource.PREVIEW_CACHE)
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
                sampleId = observed?.sampleId ?: nextSampleId(),
                pageVersion = observed?.pageVersion ?: 0L,
                generation = observed?.generation ?: 0L,
                inputEpochBefore = inputBefore,
                inputEpochAfter = inputAfter,
                source = source,
                detached = detached,
            )
        }
    }
}