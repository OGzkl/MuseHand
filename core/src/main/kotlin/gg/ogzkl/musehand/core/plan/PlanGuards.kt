// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import gg.ogzkl.musehand.core.plan.RunReport.Reason

internal object PlanGuards {
    enum class OptTapOutcome(val skipped: Boolean, val detail: String) {
        EXECUTED(false, "executed"),
        SKIPPED_ABSENT(true, "skipped_absent"),
        SKIPPED_RISKY(true, "skipped_risky"),
        SKIPPED_NO_SCREEN(true, "skipped_no_screen"),
    }

    internal data class ResolvedTap(val fresh: ScreenSnapshot, val target: ScreenItem, val window: Int)

    suspend fun optTap(
        phone: PhoneActions,
        clock: Clock,
        owner: () -> OwnerPolicy,
        labels: List<String>,
        next: Step?,
        check: () -> Unit,
        snapshot: suspend () -> ScreenSnapshot?,
        remaining: () -> Long = { Settle.CAP_MS },
        beforeTap: (ScreenSnapshot, Int) -> Unit = { _, _ -> },
    ): OptTapOutcome {
        check()
        val snap = snapshot() ?: return OptTapOutcome.SKIPPED_NO_SCREEN
        val window = phone.windowId()
        val beforePkg = snap.packageName
        val target = when (val resolved = TargetResolver.resolveLabels(snap, labels, phone.activePackage(), window)) {
            is TargetResolver.Result.Hit -> resolved.item
            TargetResolver.Result.PolicyBlocked -> throw PlanExecutor.Stop(Reason.POLICY)
            else -> return OptTapOutcome.SKIPPED_ABSENT
        }
        if (ScreenSafety.yellowAction(target) != null) return OptTapOutcome.SKIPPED_RISKY
        beforeTap(snap, window)
        val start = clock.nowMs()
        if (phone.tap(target.centerX, target.centerY, TapKind.Single, target) == null) {
            throw PlanExecutor.Stop(Reason.INPUT_FAILED)
        }
        Settle.waitForQuiet(phone, clock, start, maxWaitMs = remaining())
        guardAppSwitch(phone, owner, beforePkg, next)
        return OptTapOutcome.EXECUTED
    }

    fun guardAppSwitch(phone: PhoneActions, owner: () -> OwnerPolicy, beforePkg: String?, next: Step?) {
        if (beforePkg == null || next is Step.Home || next is Step.Open || next is Step.OpenPage || next is Step.OpenUri || next is Step.Back) return
        val policy = owner()
        if (policy.paused || policy.blocksAny(phone.visiblePackages())) return
        val afterPkg = phone.activePackage() ?: return
        if (ActionFeedback.isUnexpectedAppSwitch(beforePkg, afterPkg, phone.homePackages())) {
            throw PlanExecutor.Stop(Reason.UNEXPECTED_APP_SWITCH)
        }
    }

    fun recordIdentityAmbiguity(phone: PhoneActions, checks: PlanChecks, verdict: IdentityVerdict) {
        if (verdict !is IdentityVerdict.Ambiguous) return
        phone.diagnostics?.mark("identity_ambiguous_reason", verdict.reason)
        phone.diagnostics?.mark("identity_candidate_count", verdict.candidates.size)
        if (verdict.sections.isNotEmpty()) {
            phone.diagnostics?.mark("identity_sections", verdict.sections.joinToString(","))
        }
        checks.recordAmbiguousCandidates(verdict.candidates.mapNotNull { c ->
            listOfNotNull(c.section, c.disambiguator).joinToString(" · ").takeIf { it.isNotEmpty() }
        })
    }

    suspend fun resolveTap(
        phone: PhoneActions,
        ahead: PlanLookahead,
        checks: PlanChecks,
        labels: List<String>,
        needsIdentity: Boolean,
        loadBudget: Long,
        matchedEvent: () -> Long,
        search: PlanSearch,
        waitFor: suspend (Long, Boolean, (ScreenSnapshot) -> Boolean) -> ScreenSnapshot?,
    ): ResolvedTap {
        val lookup = PlanLookup(phone, ahead, labels)
        var rebound: ScreenItem? = null
        fun candidates(s: ScreenSnapshot): List<ScreenItem> {
            val matches = search.rebind(s, labels, checks)
            rebound = matches?.singleOrNull()
            return matches ?: lookup.candidates(s)
        }
        var found = emptyList<ScreenItem>()
        val shown = waitFor(loadBudget, true) { snap ->
            candidates(snap).also { found = it }.isNotEmpty()
        } ?: throw PlanExecutor.Stop(Reason.LABEL_NOT_FOUND)
        val window = phone.windowId()
        val shownEvent = matchedEvent()
        val spots = found.map { it.centerX.toInt() to it.centerY.toInt() }.distinct()
        if (spots.size > 1) {
            if (needsIdentity) recordIdentityAmbiguity(phone, checks, SearchIdentity.assess(shown, found))
            throw PlanExecutor.Stop(Reason.LABEL_AMBIGUOUS)
        }
        val fresh = if (phone.lastEventMs() == shownEvent && phone.windowId() == window &&
            phone.activePackage() == shown.packageName
        ) shown else waitFor(minOf(600L, loadBudget), false) {
            if (it.packageName != shown.packageName) throw PlanExecutor.Stop(Reason.POLICY)
            candidates(it).isNotEmpty()
        } ?: throw PlanExecutor.Stop(Reason.LABEL_NOT_FOUND)
        if (fresh.packageName != shown.packageName || window != phone.windowId()) throw PlanExecutor.Stop(Reason.POLICY)
        val target = (rebound ?: lookup.semantic)?.also {
            if (!TargetResolver.isTargetValid(it, fresh, phone.activePackage(), window, allowPassword = false) ||
                matchedEvent() != phone.lastEventMs()
            ) throw PlanExecutor.Stop(Reason.POLICY)
        } ?: when (val resolved = TargetResolver.resolveLabels(fresh, labels, phone.activePackage(), window)) {
            is TargetResolver.Result.Hit -> resolved.item
            TargetResolver.Result.Missing -> throw PlanExecutor.Stop(Reason.LABEL_NOT_FOUND)
            is TargetResolver.Result.Ambiguous -> {
                if (needsIdentity) recordIdentityAmbiguity(phone, checks, SearchIdentity.assess(fresh, lookup.candidates(fresh)))
                throw PlanExecutor.Stop(Reason.LABEL_AMBIGUOUS)
            }
            TargetResolver.Result.PolicyBlocked -> throw PlanExecutor.Stop(Reason.POLICY)
        }
        if (phone.strictFreshness && matchedEvent() != phone.lastEventMs()) throw PlanExecutor.Stop(Reason.POLICY)
        if (needsIdentity) {
            val verdict = SearchIdentity.assess(fresh, listOf(target), phone.taskAdvice?.contactSearchRequested() == true)
            if (verdict is IdentityVerdict.Ambiguous) {
                recordIdentityAmbiguity(phone, checks, verdict)
                throw PlanExecutor.Stop(Reason.LABEL_AMBIGUOUS)
            }
        }
        return ResolvedTap(fresh, target, window)
    }

    /** Navigation only. A goal that was already present never triggers another tap. */
    suspend fun ensurePage(
        phone: PhoneActions,
        ahead: PlanLookahead,
        step: Step.Ensure,
        visited: MutableSet<Triple<Int, Int, Int>>,
        loadBudget: Long,
        seeBudget: Long,
        check: () -> Unit,
        snapshot: suspend () -> ScreenSnapshot?,
        waitFor: suspend (Long, (ScreenSnapshot) -> Boolean) -> ScreenSnapshot?,
    ) {
        val pkg = phone.activePackage() ?: throw PlanExecutor.Stop(Reason.APP_NOT_OPENED)
        val goal = listOf(step.goal)
        val controls = listOf(step.control)
        fun matches(s: ScreenSnapshot, labels: List<String>): List<ScreenItem> {
            if (s.packageName != pkg || phone.activePackage() != pkg || s.items.any { it.password }) {
                throw PlanExecutor.Stop(Reason.POLICY)
            }
            return ahead.match(s, labels, pkg).filter { !it.editable && (it.app == null || it.app == pkg) }
                .distinctBy { it.centerX to it.centerY }
        }
        val window = phone.windowId()
        val shown = waitFor(loadBudget) { matches(it, goal).isNotEmpty() || matches(it, controls).isNotEmpty() }
            ?: throw PlanExecutor.Stop(Reason.LABEL_NOT_FOUND)
        if (matches(shown, goal).isEmpty()) {
            val hit = matches(shown, controls).singleOrNull() ?: throw PlanExecutor.Stop(Reason.LABEL_AMBIGUOUS)
            check()
            val fresh = snapshot() ?: throw PlanExecutor.Stop(Reason.LABEL_NOT_FOUND)
            if (matches(fresh, goal).isEmpty()) {
                val target = matches(fresh, controls).singleOrNull() ?: throw PlanExecutor.Stop(Reason.LABEL_AMBIGUOUS)
                if (phone.windowId() != window || hit.copy(ref = null) != target.copy(ref = null)) {
                    throw PlanExecutor.Stop(Reason.NO_EFFECT)
                }
                if (!visited.add(Triple(TreeSignature.of(fresh), target.centerX.toInt(), target.centerY.toInt()))) {
                    throw PlanExecutor.Stop(Reason.NO_EFFECT)
                }
                check()
                phone.tap(target.centerX, target.centerY, TapKind.Single, target)
                    ?: throw PlanExecutor.Stop(Reason.INPUT_FAILED)
            }
        }
        var lastWindow: Int? = null
        waitFor(seeBudget) { snap ->
            val id = phone.windowId()
            val present = matches(snap, goal).size == 1 && id >= 0
            val stable = present && lastWindow == id
            lastWindow = if (present) id else null
            stable
        } ?: throw PlanExecutor.Stop(Reason.NOT_SEEN)
    }

    suspend fun settleAfterTap(
        phone: PhoneActions,
        clock: Clock,
        owner: () -> OwnerPolicy,
        ahead: PlanLookahead,
        foldCache: ScreenText.FoldCache,
        preparation: Preparation?,
        fresh: ScreenSnapshot,
        step: Step.Tap,
        next: Step?,
        baseline: Int?,
        start: Long,
        budgetMs: Long,
        remaining: () -> Long,
        snapshot: suspend () -> ScreenSnapshot?,
    ): ObservedSnapshot? {
        val expected = next as? Step.See
        var stableObserved: ObservedSnapshot? = null
        if (expected != null && (phone.speed != ActionSpeed.STABLE || (preparation?.depth() ?: 0) > 0)) {
            val quiet = minOf(phone.speed.quietMs, remaining())
            if (quiet > 0 && phone.lastEventMs() <= start) phone.awaitChange(clock, start, quiet)
            if (phone.lastEventMs() <= start) {
                val obs = ObservedSnapshot.capture(phone, clock, snapshot)
                guardAppSwitch(phone, owner, fresh.packageName, next)
                if (obs != null && obs.isReusable(phone, clock.nowMs()) && TreeSignature.of(obs.snap) != baseline &&
                    ahead.match(obs.snap, expected.labels, phone.activePackage(), foldCache).isNotEmpty()
                ) return obs
            }
        }
        val pageDyn = PageDynamics.classify(fresh)
        Settle.waitForQuiet(
            phone, clock, start,
            beforeStructural = TreeSignature.structural(fresh),
            onObserved = { stableObserved = it },
            maxWaitMs = budgetMs,
        )
        preparation?.recordWaitSample(step, pageDyn, (clock.nowMs() - start).coerceAtLeast(1L))
        guardAppSwitch(phone, owner, fresh.packageName, next)
        val obs = stableObserved
        return if (expected != null && obs != null && obs.isReusable(phone, clock.nowMs()) &&
            TreeSignature.of(obs.snap) != baseline &&
            ahead.match(obs.snap, expected.labels, phone.activePackage(), foldCache).isNotEmpty()
        ) obs else null
    }
}
