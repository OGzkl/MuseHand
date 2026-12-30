// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import gg.ogzkl.musehand.core.plan.RunReport.Reason

/**
 * Runs a plan step by step on Android, checking each on the screen before the next (the iPhone's PlanExecutor,
 * with accessibility actions instead of a pointer). "verified" only when the plan's last action was confirmed:
 * HOME and OPEN check themselves, SEE checks what came before it.
 */
class PlanExecutor(
    private val phone: PhoneActions,
    private val clock: Clock,
    /** Checked before every step and every look at the screen: a pause or a blocked app on screen stops the plan. */
    private val owner: () -> OwnerPolicy = { OwnerPolicy() },
    private val typer: TextTyper = TextTyper(phone, clock),
    private val tuning: Tuning = Tuning(),
    private val onStep: (Int, PilotPlan.Step) -> Unit = { _, _ -> },
    private val preparation: gg.ogzkl.musehand.core.command.Preparation? = null,
    private val onCompleted: (Int, Int?) -> Unit = { _, _ -> },
    private val onSearchContext: (SearchCheckpoint?) -> Unit = {},
) {
    data class Tuning(
        /** How long a page may take to show a label a TAP names. */
        val loadMs: Long = 3_000,
        /** How long a SEE waits for its label (a page that loads its content after opening). */
        val seeMs: Long = 6_000,
        /** How long an app may take to come to the front after launch. */
        val openMs: Long = 8_000,
        val pollMs: Long = 150,
    )

    internal class Stop(val reason: Reason) : Exception(reason.wire)

    @Volatile private var cancelled = false
    private var deadlineMs = Long.MAX_VALUE
    /** The screen before the last unconfirmed action; a SEE must find the label on a screen that differs from it. */
    private var baseline: Int? = null; private var unchecked = false
    private var stepSkipped = false; private var stepDetail: String? = null
    private var settledSee: ObservedSnapshot? = null
    private val form=PlanForm(phone,clock,typer)
    private val search=PlanSearch(phone,clock,typer)
    private val ahead = gg.ogzkl.musehand.core.command.PlanLookahead(preparation)
    private val foldCache = ScreenText.FoldCache(preparation?.textCacheEnabled() ?: true)
    private val visited = mutableSetOf<Triple<Int, Int, Int>>()

    internal var memory = VerificationMemory()
    internal lateinit var checks: PlanChecks
    private val path=StaticPath(phone,clock)
    private var readOnlyTail = false

    fun cancel() { cancelled = true }

    suspend fun run(plan: PilotPlan, deadlineMs: Long, startAt: Int = 0, resumeBaseline: Int? = null, resumeSearch: SearchCheckpoint? = null): RunReport {
        this.deadlineMs = deadlineMs
        checks = PlanChecks(phone, clock, preparation, memory, ::check, ::snapshot)
        visited.clear(); form.reset(); search.reset(); search.restoreContext(resumeSearch)
        baseline = resumeBaseline
        unchecked = false
        settledSee = null
        val done = mutableListOf<RunReport.StepResult>()
        try {
            plan.steps.forEachIndexed { index, step ->
                if (index < startAt) return@forEachIndexed
                if (step !is Step.See) settledSee = null
                val started = clock.nowMs(); stepSkipped = false; stepDetail = null
                val reason = try {
                    check()
                    if(index==startAt) path.start(plan)
                    path.before(index)
                    onStep(index + 1, step)
                    if (step!=Step.Enter) search.clear()
                    if (step !is Step.Fill && step !is Step.See && step !is Step.Wait) form.reset()
                    ahead.advance(plan.steps, index)
                    preparation?.begin(step)
                    checks.before(step)
                    readOnlyTail = plan.steps.drop(index+1).all { it is Step.See || it is Step.Wait ||
                        it is Step.WaitUntil || it is Step.OpenPage && it.page in setOf(SystemPage.DISPLAY,SystemPage.SOUND) }
                    perform(step, plan.steps.getOrNull(index + 1))
                    Reason.OK
                } catch (stop: Stop) {
                    stop.reason
                }
                done += RunReport.StepResult(index, reason, clock.nowMs() - started, stepSkipped, stepDetail)
                if (reason == Reason.OK) preparation?.latency(clock.nowMs() - started, step)
                if (reason != Reason.OK) return RunReport(RunReport.Outcome.NOT_VERIFIED, reason, index, done)
                onSearchContext(search.exportContext()); onCompleted(index + 1, baseline)
            }
            if (unchecked) return RunReport(RunReport.Outcome.NOT_VERIFIED, Reason.NOTHING_CHECKED, null, done)
            return RunReport(RunReport.Outcome.VERIFIED, Reason.OK, null, done)
        } finally {
            settledSee = null
            search.reset()
            foldCache.clear()
        }
    }
    private suspend fun perform(step: Step, next: Step?) {
        when (step) {
            Step.Home -> home()
            is Step.Open -> open(step.names)
            is Step.OpenPage -> openPage(step.page)
            is Step.OpenUri -> openUri(step.route, step.uri)
            is Step.Tap -> tap(step.labels, next)
            is Step.OptTap -> PlanGuards.optTap(phone, clock, owner, step.labels, next, ::check, ::snapshot).let { o ->
                stepSkipped = o.skipped; stepDetail = o.detail; if (!o.skipped) unchecked = true
            }
            is Step.See -> see(step.labels)
            is Step.ExpectGone -> expectGone(step.labels)
            is Step.Ensure -> ensurePage(step)
            Step.Back -> stroke { phone.global(GlobalAction.BACK) }
            is Step.Scroll -> stroke { scroll(step.direction) }
            is Step.ScrollUntil -> scrollUntil(step.labels)
            is Step.Wait -> clock.sleep(minOf((step.seconds * 1000).toLong(), remaining()))
            is Step.WaitUntil -> see(step.labels, true)
            is Step.Type -> act(verified = true) {
                val field = typer.focused() ?: throw Stop(Reason.INPUT_FAILED)
                typer.type(field, step.text, TypeMethod.chain(null, phone.readiness().imeAccess)!!, clear = false).committed
            }
            is Step.Fill -> fill(step.labels, step.text, next)
            Step.Enter -> act { search.enter(path.active) }
        }
    }
    private suspend fun home() {
        val start = clock.nowMs()
        if (!phone.global(GlobalAction.HOME)) throw Stop(Reason.INPUT_FAILED)
        verifyWindow(start, tuning.loadMs, Reason.HOME_NOT_REACHED, phone.homePackages()::contains); confirmed()
    }
    private suspend fun open(names: List<String>) {
        val apps = phone.launcherApps()
        val app = names.firstNotNullOfOrNull { (AppMatcher.match(apps, it) as? AppMatcher.Result.Found)?.app } ?: throw Stop(Reason.APP_NOT_FOUND)
        if (app.packageName in owner().blockedPackages) throw Stop(Reason.POLICY)
        val start = clock.nowMs()
        if (!phone.launch(app)) throw Stop(Reason.APP_NOT_OPENED)
        verifyWindow(start, tuning.openMs, Reason.APP_NOT_OPENED) { it == app.packageName }; checks.launched = app.packageName; confirmed()
    }
    private suspend fun openPage(page: SystemPage) {
        if (page.pkg in owner().blockedPackages) throw Stop(Reason.POLICY)
        val start = clock.nowMs()
        if (!phone.openPage(page)) throw Stop(Reason.APP_NOT_OPENED)
        verifyWindow(start, tuning.openMs, Reason.APP_NOT_OPENED) { phone.trustedDestination(page, it) }; confirmed()
    }
    private suspend fun openUri(route: DirectRoute, uri: String) {
        if (route.pkg in owner().blockedPackages) throw Stop(Reason.POLICY)
        val start = clock.nowMs()
        if (!phone.openRoute(route, uri)) throw Stop(Reason.APP_NOT_OPENED)
        verifyWindow(start, tuning.openMs, Reason.APP_NOT_OPENED) { it == route.pkg }; confirmed()
    }
    private suspend fun fill(labels: List<String>, text: String, next: Step?) {
        var found = emptyList<ScreenItem>(); var local=false
        val shown = waitFor(tuning.loadMs) { snap ->
            found=form.candidates(snap,labels,ahead.match(snap,labels,phone.activePackage()))
            local=search.eligible(labels,snap,found); local || found.isNotEmpty()
        } ?: throw Stop(Reason.LABEL_NOT_FOUND)
        baseline = TreeSignature.of(shown)
        if(local) { form.reset();search.fill(shown,text,remaining(),::check); path.recordVerifiedFillFast(next) }
        else if(form.write(shown,found,text,remaining(),::check)) { path.recordVerifiedFillFast(next); confirmed();return }
        else if(path.active) path.stop("unverified_field")
        else fillTarget(phone, clock, typer, text, shown, found, phone.windowId(), tuning.pollMs, ::remaining, ::check)
        unchecked = true
    }

    /** Navigation only. A goal that was already present never triggers another tap. */
    private suspend fun ensurePage(step: Step.Ensure) {
        if (unchecked) throw Stop(Reason.NOTHING_CHECKED)
        val pkg = phone.activePackage() ?: throw Stop(Reason.APP_NOT_OPENED)
        val goal = listOf(step.goal)
        val controls = listOf(step.control)
        fun matches(s: ScreenSnapshot, labels: List<String>): List<gg.ogzkl.musehand.core.command.ScreenItem> {
            if (s.packageName != pkg || phone.activePackage() != pkg || s.items.any { it.password })
                throw Stop(Reason.POLICY)
            return ahead.match(s, labels, pkg).filter {
                !it.editable && (it.app == null || it.app == pkg)
            }.distinctBy { it.centerX to it.centerY }
        }
        val window = phone.windowId()
        val shown = waitFor(tuning.loadMs) {
            matches(it, goal).isNotEmpty() || matches(it, controls).isNotEmpty()
        } ?: throw Stop(Reason.LABEL_NOT_FOUND)
        if (matches(shown, goal).isEmpty()) {
            val hit = matches(shown, controls).singleOrNull() ?: throw Stop(Reason.LABEL_AMBIGUOUS)
            check()
            val fresh = snapshot() ?: throw Stop(Reason.LABEL_NOT_FOUND)
            if (matches(fresh, goal).isEmpty()) {
                val target = matches(fresh, controls).singleOrNull() ?: throw Stop(Reason.LABEL_AMBIGUOUS)
                if (phone.windowId() != window || hit.copy(ref = null) != target.copy(ref = null))
                    throw Stop(Reason.NO_EFFECT)
                val key = Triple(TreeSignature.of(fresh), target.centerX.toInt(), target.centerY.toInt())
                if (!visited.add(key)) throw Stop(Reason.NO_EFFECT)
                check()
                phone.tap(target.centerX, target.centerY, TapKind.Single, target) ?: throw Stop(Reason.INPUT_FAILED)
            }
        }
        var lastWindow: Int? = null
        waitFor(tuning.seeMs) { snap ->
            val id = phone.windowId()
            val present = matches(snap, goal).size == 1 && id >= 0
            val stable = present && lastWindow == id
            lastWindow = if (present) id else null
            stable
        } ?: throw Stop(Reason.NOT_SEEN)
        confirmed()
    }
    private suspend fun tap(labels: List<String>, next: Step?) {
        val lookup=PlanLookup(phone,ahead,labels)
        val expected = next as? Step.See
        var found = emptyList<gg.ogzkl.musehand.core.command.ScreenItem>()
        val shown = waitFor(tuning.loadMs, stableMiss=true) { snap -> lookup.candidates(snap).also { found = it }.isNotEmpty() }
            ?: throw Stop(Reason.LABEL_NOT_FOUND)
        val window = phone.windowId()
        val shownEvent = matchedEvent
        val spots = found.map { it.centerX.toInt() to it.centerY.toInt() }.distinct()
        if (spots.size > 1) throw Stop(Reason.LABEL_AMBIGUOUS)
        val fresh = if (phone.lastEventMs() == shownEvent && phone.windowId() == window &&
            phone.activePackage() == shown.packageName) {
            shown
        } else {
            waitFor(minOf(600L, tuning.loadMs)) {
                if (it.packageName != shown.packageName) throw Stop(Reason.POLICY)
                lookup.candidates(it).isNotEmpty()
            } ?: throw Stop(Reason.LABEL_NOT_FOUND)
        }
        if (fresh.packageName != shown.packageName) throw Stop(Reason.POLICY)
        if (window != phone.windowId()) throw Stop(Reason.POLICY)
        val target = lookup.semantic?.also {
            if (!TargetResolver.isTargetValid(it,fresh,phone.activePackage(),window,allowPassword=false) || matchedEvent!=phone.lastEventMs()) throw Stop(Reason.POLICY)
        } ?: when (val resolved = TargetResolver.resolveLabels(fresh, labels, phone.activePackage(), window)) {
            is TargetResolver.Result.Hit -> resolved.item
            TargetResolver.Result.Missing -> throw Stop(Reason.LABEL_NOT_FOUND)
            is TargetResolver.Result.Ambiguous -> throw Stop(Reason.LABEL_AMBIGUOUS)
            TargetResolver.Result.PolicyBlocked -> throw Stop(Reason.POLICY)
        }
        if (phone.strictFreshness && matchedEvent!=phone.lastEventMs()) throw Stop(Reason.POLICY)
        path.confirm(fresh,target,next)
        val signature = TreeSignature.of(fresh)
        if (!visited.add(Triple(signature, target.centerX.toInt(), target.centerY.toInt()))) throw Stop(Reason.NO_EFFECT)
        baseline = signature
        check()
        val start = clock.nowMs()
        phone.tap(target.centerX, target.centerY, TapKind.Single, target) ?: throw Stop(Reason.INPUT_FAILED)
        if(path.active && remaining()<=150) throw Stop(Reason.DEADLINE)
        if(path.active && path.ready(fresh,next,window,start,::check,::snapshot)) {
            PlanGuards.guardAppSwitch(phone,owner,fresh.packageName,next)
            unchecked=true
            return
        }
        var stableObserved: ObservedSnapshot? = null
        if (expected != null && (phone.speed != ActionSpeed.STABLE || (preparation?.depth() ?: 0) > 0)) {
            val quiet = minOf(phone.speed.quietMs, remaining())
            if (quiet > 0 && phone.lastEventMs() <= start) phone.awaitChange(clock, start, quiet)
            if (phone.lastEventMs() <= start) {
                val obs = ObservedSnapshot.capture(phone, clock, ::snapshot)
                PlanGuards.guardAppSwitch(phone, owner, fresh.packageName, next)
                if (obs != null && obs.isReusable(phone, clock.nowMs()) &&
                    TreeSignature.of(obs.snap) != baseline &&
                    ahead.match(obs.snap, expected.labels, phone.activePackage(), foldCache).isNotEmpty()) {
                    settledSee = obs
                    unchecked = true
                    return
                }
            }
        }
        Settle.waitForQuiet(phone, clock, start, beforeStructural = TreeSignature.structural(fresh), onObserved = { stableObserved = it })
        PlanGuards.guardAppSwitch(phone, owner, fresh.packageName, next)
        val obs = stableObserved
        if (expected != null && obs != null && obs.isReusable(phone, clock.nowMs()) &&
            TreeSignature.of(obs.snap) != baseline && ahead.match(obs.snap, expected.labels, phone.activePackage(), foldCache).isNotEmpty()) {
            settledSee = obs
        }
        unchecked = true
    }
    private suspend fun scrollUntil(labels: List<String>) {
        scrollUntilTarget(phone, clock, labels, MAX_SCROLL_UNTIL, ::check, ::snapshot) { scroll(PilotPlan.Direction.DOWN) }
        confirmed()
    }
    private suspend fun see(labels: List<String>, waiting: Boolean = false) {
        val interval = when (phone.speed) { ActionSpeed.STABLE -> tuning.pollMs; ActionSpeed.BALANCED -> minOf(tuning.pollMs,100L); ActionSpeed.FAST -> minOf(tuning.pollMs,75L) }
        val requireStable = (!waiting && baseline != null) || search.exportContext() != null || readOnlyTail
        checks.verify(labels, if (waiting) null else baseline, minOf(tuning.seeMs,remaining()), interval,
            settledSee.also { settledSee = null }, readOnlyTail && !unchecked && !waiting, requireStable) {
            search.result(it,labels) ?: ahead.match(it, labels, phone.activePackage(), foldCache).isNotEmpty()
        }
        search.reset(); confirmed()
    }
    private suspend fun expectGone(labels: List<String>) {
        waitFor(minOf(tuning.seeMs, remaining())) { it.canVerifyGone(phone) && ahead.match(it, labels, phone.activePackage(), foldCache).isEmpty() } ?: throw Stop(Reason.NOT_SEEN)
        confirmed()
    }

    /** BACK and SCROLL: the screen must change, or the stroke did nothing. */
    private suspend fun stroke(action: suspend () -> Boolean) {
        val before = snapshot()?.let(TreeSignature::of); val start = clock.nowMs()
        if (!action()) throw Stop(Reason.NO_EFFECT)
        Settle.waitForQuiet(phone, clock, start)
        if (before != null && snapshot()?.let(TreeSignature::of) == before) throw Stop(Reason.NO_EFFECT)
        baseline = before; unchecked = true
    }
    private suspend fun act(verified: Boolean = false, action: suspend () -> Boolean) {
        baseline = snapshot()?.let(TreeSignature::of); val start = clock.nowMs()
        if (!action()) throw Stop(Reason.INPUT_FAILED)
        Settle.waitForQuiet(phone, clock, start, verified); unchecked = true
    }
    private suspend fun scroll(direction: PilotPlan.Direction): Boolean {
        val forward = direction == PilotPlan.Direction.DOWN
        if (phone.scroll(forward)) return true
        val snap = snapshot() ?: return false
        val (from, to) = SwipeGeometry.direction(if (forward) "down" else "up", snap.width, snap.height) ?: return false
        return phone.swipe(from.x, from.y, to.x, to.y, SwipeGeometry.durationMs(null))
    }
    private suspend fun verifyWindow(start: Long, timeout: Long, failure: Reason, matches: (String) -> Boolean) =
        verifyTargetWindow(phone, clock, start, timeout, tuning.pollMs, failure, ::remaining, ::check, matches)
    private fun confirmed() { baseline = null; unchecked = false }
    private var matchedEvent = 0L
    private suspend fun waitFor(ms: Long, stableMiss:Boolean=false, test: (ScreenSnapshot) -> Boolean): ScreenSnapshot? {
        return pollPlan(phone,clock,tuning,preparation,::check,::snapshot,
            { matchedEvent=it },minOf(ms,remaining()),stableMiss,test)
    }
    private fun remaining() = (deadlineMs - clock.nowMs()).coerceAtLeast(0)
    private fun check() {
        if (cancelled) throw Stop(Reason.CANCELLED)
        if (clock.nowMs() >= deadlineMs) throw Stop(Reason.DEADLINE)
        allowed(phone.visiblePackages())
    }
    /** The screen, unless the owner paused or a blocked app shows on it: then the plan stops before reading it. */
    private suspend fun snapshot(): ScreenSnapshot? = phone.snapshot()?.also {
        allowed(it.visiblePackages)
        if (it.incomplete || it.protectedContent) throw Stop(Reason.POLICY)
    }
    private fun allowed(visible: Set<String>) {
        val policy = owner(); if (policy.paused || policy.blocksAny(visible)) throw Stop(Reason.POLICY)
    }
    private companion object { const val MAX_SCROLL_UNTIL = 8 }
}
