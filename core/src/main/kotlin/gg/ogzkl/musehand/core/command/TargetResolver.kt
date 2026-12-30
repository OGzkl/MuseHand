// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/**
 * Shared target resolution, safety validation and fast focus-arrival logic used across
 * `ActionCommands.tap`, `PlanExecutor.tap` and `fillTarget` so all three execution paths enforce identical rules.
 */
internal object TargetResolver {
    sealed class Result {
        data class Hit(val item: ScreenItem) : Result()
        data object Missing : Result()
        data class Ambiguous(val candidates: List<ScreenItem>) : Result()
        data object PolicyBlocked : Result()
    }

    /** Matches exact text labels or `id:<resource_id>` selectors within [activePackage]. */
    fun matchSelectors(
        snap: ScreenSnapshot,
        selectors: List<String>,
        activePackage: String? = snap.packageName,
    ): List<ScreenItem> {
        val scoped = snap.evidence(activePackage)
        val idSelectors = selectors.filter { it.startsWith("id:") }
        if (idSelectors.isEmpty()) return ScreenText.exactMatches(scoped, selectors)
        val textSelectors = selectors.filterNot { it.startsWith("id:") }
        val pkg = activePackage ?: snap.packageName
        val normalizedIds = idSelectors.mapNotNull { raw ->
            val body = raw.removePrefix("id:").trim()
            when {
                body.isEmpty() -> null
                ":id/" in body -> body
                body.startsWith("id/") && pkg != null -> "$pkg:$body"
                pkg != null -> "$pkg:id/$body"
                else -> body
            }
        }.toSet()
        val idHits = if (normalizedIds.isEmpty()) emptyList() else scoped.filter { item ->
            !item.password && item.enabled && item.resourceId != null &&
                (pkg == null || item.app == pkg) && item.resourceId in normalizedIds
        }
        val textHits = if (textSelectors.isEmpty()) emptyList() else ScreenText.exactMatches(scoped, textSelectors)
        if (idHits.isEmpty()) return textHits
        if (textHits.isEmpty()) return idHits
        val seen = HashSet<Int>(idHits.size + textHits.size)
        return buildList(idHits.size + textHits.size) {
            for (item in idHits + textHits) if (seen.add(System.identityHashCode(item))) add(item)
        }
    }

    /** Resolves exact [labels] or `id:` selectors on [snap], deduplicating by dp center and enforcing window/app/enabled/password checks. */
    fun resolveLabels(
        snap: ScreenSnapshot,
        labels: List<String>,
        activePackage: String?,
        windowId: Int,
    ): Result {
        val matches = matchSelectors(snap, labels, activePackage)
            .filter { it.windowId == null || it.windowId == windowId }
            .distinctBy { it.centerX.toInt() to it.centerY.toInt() }
        if (matches.isEmpty()) return Result.Missing
        if (matches.size > 1) return Result.Ambiguous(matches)
        val target = matches.single()
        return if (isTargetValid(target, snap, activePackage, windowId)) Result.Hit(target) else Result.PolicyBlocked
    }

    /** Verifies a resolved [target] belongs to the active, enabled, non-password control in [windowId]. */
    fun isTargetValid(
        target: ScreenItem,
        snap: ScreenSnapshot,
        activePackage: String?,
        windowId: Int,
        allowPassword: Boolean = false,
    ): Boolean {
        if (snap.activeWindow != null && snap.activeWindow != windowId) return false
        if (!allowPassword && target.password) return false
        if (!target.enabled) return false
        if (activePackage != null && activePackage != snap.packageName) return false
        if (target.windowId != null && target.windowId != windowId) return false
        if (target.app != null && target.app != snap.packageName) return false
        return true
    }

    /** Event-driven fast wait for input focus to arrive or switch after tapping an editable field. */
    suspend fun awaitFocusArrival(
        phone: PhoneActions,
        clock: Clock,
        beforeFocus: TextField?,
        beforeEpoch: Long,
        maxWaitMs: Long,
        pollMs: Long = 50L,
    ) {
        if (maxWaitMs <= 0) return
        val until = clock.nowMs() + maxWaitMs
        while (true) {
            val arrived = if (beforeFocus == null) {
                phone.focusedField() != null
            } else {
                phone.inputEpoch() != beforeEpoch || phone.focusedField()?.ref != beforeFocus.ref
            }
            if (arrived) return
            val left = until - clock.nowMs()
            if (left <= 0) return
            val seen = phone.lastEventMs()
            phone.awaitChange(clock, seen, minOf(pollMs, left))
        }
    }
}