// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.plan
import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import gg.ogzkl.musehand.core.plan.RunReport.Reason
/**
 * Runs a plan step by step on Android, checking each on the screen before the next.
 * "verified" only when every required action obligation in the plan has been satisfied.
 */
class PlanExecutor(
    private val phone: PhoneActions,
    private val clock: Clock,
    private val owner: () -> OwnerPolicy = { OwnerPolicy() },
    private val typer: TextTyper = TextTyper(phone, clock),
    private val tuning: Tuning = Tuning(),
    private val onStep: (Int, PilotPlan.Step) -> Unit = { _, _ -> },
    private val preparation: Preparation? = null,
    private val onCompleted: (Int, Int?) -> Unit = { _, _ -> },
    private val onSearchContext: (SearchCheckpoint?) -> Unit = {},
) {
    data class Tuning(
        val loadMs: Long = 3_000,
        val seeMs: Long = 6_000,
        val openMs: Long = 8_000,
        val pollMs: Long = 150,
    )
    internal class Stop(val reason: Reason) : Exception(reason.wire)
    @Volatile private var cancelled = false
    private var deadlineMs = Long.MAX_VALUE
    private var baseline: Int? = null
    private var stepSkipped = false
    private var stepDetail: String? = null
    private var settledSee: ObservedSnapshot? = null
    private var transitionOrigin: TransitionOrigin? = null
    private var openingDigest: String? = null
    internal var checkpoint: PlanCheckpoint? = null
        private set
    private val obligations = PlanObligations()
    private val form = PlanForm(phone, clock, typer)
    private val search = PlanSearch(phone, clock, typer)
    private val ahead = PlanLookahead(preparation)
    private val foldCache = ScreenText.FoldCache(preparation?.textCacheEnabled() ?: true)
    private val visited = mutableSetOf<Triple<Int, Int, Int>>()
    internal var memory = VerificationMemory()
    internal lateinit var checks: PlanChecks
    private val path = StaticPath(phone, clock)
    private var readOnlyTail = false
    fun cancel() { cancelled = true }
    suspend fun run(
        plan: PilotPlan,
        deadlineMs: Long,
        startAt: Int = 0,
        resumeBaseline: Int? = null,
        resumeSearch: SearchCheckpoint? = null,
    ): RunReport = run(plan, deadlineMs, startAt, resumeBaseline, resumeSearch, PlanValidator.annotate(plan))
    internal suspend fun run(
        plan: PilotPlan,
        deadlineMs: Long,
        startAt: Int = 0,
        resumeBaseline: Int? = null,
        resumeSearch: SearchCheckpoint? = null,
        constraints: List<StepConstraint>,
        resume: PlanCheckpoint? = null,
    ): RunReport {
        this.deadlineMs = deadlineMs
        val stepConstraints = if (constraints.size == plan.steps.size) constraints else PlanValidator.annotate(plan)
        checks = PlanChecks(phone, clock, preparation, memory, ::check, ::snapshot)
        visited.clear(); form.reset(); search.reset(); search.restoreContext(resumeSearch, resume?.query)
        obligations.reset(resume); ahead.resetPage()
        baseline = resumeBaseline; settledSee = null; transitionOrigin = resume?.transition
        openingDigest = resume?.openingDigest
        checkpoint = resume
        val done = mutableListOf<RunReport.StepResult>()
        try {
            plan.steps.forEachIndexed { index, step ->
                if (index < startAt) return@forEachIndexed
                if (step !is Step.See) settledSee = null
                val started = clock.nowMs(); stepSkipped = false; stepDetail = null
                val constraint = stepConstraints[index]
                val reason = try {
                    check()
                    if (index == startAt) path.start(plan, stepConstraints)
                    path.before(index)
                    onStep(index + 1, step)
                    search.onStepBoundary(step, constraint)
                    val keepForm = step is Step.Fill || step is Step.See || step is Step.Wait ||
                        obligations.hasPendingFormSave() ||
                        (step is Step.Tap && form.hasWrittenFields() && PlanObligations.isSaveAction(step.labels))
                    if (!keepForm) form.reset()
                    ahead.advance(plan.steps, index)
                    preparation?.begin(step)
                    checks.before(step)
                    readOnlyTail = plan.steps.drop(index + 1).all {
                        it is Step.See || it is Step.Wait || it is Step.WaitUntil ||
                            (it is Step.OpenPage && it.page in setOf(SystemPage.DISPLAY, SystemPage.SOUND))
                    }
                    perform(index, step, constraint, plan.steps.getOrNull(index + 1))
                    Reason.OK
                } catch (stop: Stop) { stop.reason }
                done += RunReport.StepResult(index, reason, clock.nowMs() - started, stepSkipped, stepDetail)
                if (reason == Reason.OK) preparation?.latency(clock.nowMs() - started, step)
                if (reason != Reason.OK) preparation?.censored(reason.wire, clock.nowMs() - started)
                if (reason != Reason.OK) return RunReport(RunReport.Outcome.NOT_VERIFIED, reason, index, done)
                checkpoint = PlanCheckpoint(obligations.pending(), obligations.currentSegment, transitionOrigin,
                    search.currentQuery(), openingDigest, phone.rotation(), phone.inputEpoch())
                onSearchContext(search.exportContext()); onCompleted(index + 1, baseline)
            }
            if (obligations.hasUnsatisfied()) {
                phone.diagnostics?.mark("plan_pending_steps", obligations.pending().joinToString(",") { (it.stepIndex + 1).toString() })
                return RunReport(RunReport.Outcome.NOT_VERIFIED, Reason.NOTHING_CHECKED, null, done)
            }
            return RunReport(RunReport.Outcome.VERIFIED, Reason.OK, null, done)
        } finally {
            settledSee = null; transitionOrigin = null; search.reset(); foldCache.clear()
        }
    }
    private suspend fun perform(index: Int, step: Step, constraint: StepConstraint, next: Step?) {
        when (step) {
            Step.Home -> navigation.home()
            is Step.Open -> navigation.open(step.names)
            is Step.OpenPage -> navigation.openPage(step.page)
            is Step.OpenUri -> navigation.openUri(step.route, step.uri)
            is Step.Tap -> tap(index, step.labels, constraint, next)
            is Step.OptTap -> PlanGuards.optTap(phone, clock, owner, step.labels, next, ::check, ::snapshot, ::remaining) { snap, win ->
                baseline = TreeSignature.of(snap)
                obligations.record(index, ObligationKind.ACTION_EFFECT, snap, win)
            }.let { o ->
                stepSkipped = o.skipped; stepDetail = o.detail
                if (!o.skipped) {
                    val after = snapshot()
                    if (after != null && after.canVerifyGone(phone) && TargetResolver.matchSelectors(after, step.labels).isEmpty() &&
                        obligations.satisfyByGone(after, phone.windowId(), step.labels)) baseline = null
                }
            }
            is Step.See -> see(step.labels)
            is Step.ExpectGone -> expectGone(step.labels)
            is Step.Ensure -> ensurePage(step)
            Step.Back -> { ahead.resetPage(); stroke(index, step) { phone.global(GlobalAction.BACK) } }
            is Step.Scroll -> stroke(index, step) { scroll(step.direction) }
            is Step.ScrollUntil -> scrollUntil(step.labels)
            is Step.Wait -> {
                val wait = checkNotNull(constraint.explicitWaitMs)
                if (wait > remaining()) throw Stop(Reason.DEADLINE)
                clock.sleep(wait)
                if (cancelled) throw Stop(Reason.CANCELLED)
                if (clock.nowMs() > deadlineMs) throw Stop(Reason.DEADLINE)
            }
            is Step.WaitUntil -> see(step.labels, true)
            is Step.Type -> act(index, step, verified = true) {
                val field = typer.focused() ?: throw Stop(Reason.INPUT_FAILED)
                typer.type(field, step.text, TypeMethod.chain(null, phone.readiness().imeAccess)!!, clear = false).committed
            }
            is Step.Fill -> fill(index, step.labels, step.text)
            Step.Enter -> act(
                index, step,
                obligationKind = if (constraint.requiresSearchBinding) ObligationKind.SEARCH_RESULT else ObligationKind.ACTION_EFFECT,
            ) { search.enter(constraint.requiresSearchBinding) }
        }
    }
    private val navigation = PlanNavigation(phone, clock, owner, tuning, ::remaining, ::check, ::navigateComplete) { checks.launched = it }
    private fun navigateComplete(step: Step, start: Long) {
        preparation?.recordWaitSample(step, PageDynamics.OTHER, (clock.nowMs() - start).coerceAtLeast(1L))
        ahead.resetPage(); transitionOrigin = null; openingDigest = null; baseline = null; obligations.nextSegment()
    }
    private suspend fun fill(index: Int, labels: List<String>, text: String) {
        var found = emptyList<ScreenItem>(); var local = false
        val step = Step.Fill(labels, text)
        val shown = waitFor(stageBudget(step, null, tuning.loadMs)) { snap ->
            found = form.candidates(snap, labels, ahead.match(snap, labels, phone.activePackage()))
            local = search.eligible(labels, snap, found); local || found.isNotEmpty()
        } ?: throw Stop(Reason.LABEL_NOT_FOUND)
        baseline = TreeSignature.of(shown)
        if (local) {
            form.reset(); search.fill(shown, text, remaining(), ::check, deadlineMs)
        } else if (form.write(shown, found, text, remaining(), ::check)) {
            baseline = null; return
        } else if (path.active) path.stop("unverified_field")
        else fillTarget(phone, clock, typer, text, shown, found, phone.windowId(), tuning.pollMs, ::remaining, ::check)
        // All FILL paths have independently verified the complete field or insertion delta.
    }
    private suspend fun ensurePage(step: Step.Ensure) {
        if (obligations.hasUnsatisfiedInCurrentSegment()) throw Stop(Reason.NOTHING_CHECKED)
        PlanGuards.ensurePage(
            phone, ahead, step, visited,
            stageBudget(step, null, tuning.loadMs), stageBudget(step, null, tuning.seeMs),
            ::check, ::snapshot,
        ) { ms, test -> waitFor(ms, false, test) }
        baseline = null; transitionOrigin = null
    }
    private suspend fun tap(index: Int, labels: List<String>, constraint: StepConstraint, next: Step?) {
        val step = Step.Tap(labels)
        val needsIdentity = constraint.requiresIdentityCheck || search.hasActiveQuery()
        val (fresh, target, window) = PlanGuards.resolveTap(
            phone, ahead, checks, labels, needsIdentity, stageBudget(step, null, tuning.loadMs),
            { matchedEvent }, search,
        ) { ms, stableMiss, test -> waitFor(ms, stableMiss, test) }
        if (transitionOrigin == null) obligations.verifyIntermediateTarget(fresh, target, window)
        val query = search.currentQuery()
        val isResult = query != null && search.evaluateResult(fresh, labels) == SearchResultEval.MATCHED
        if (isResult) obligations.satisfyBySee(fresh, window, labels, true)
        path.confirm(fresh, target, next)
        val signature = TreeSignature.of(fresh)
        if (!visited.add(Triple(signature, target.centerX.toInt(), target.centerY.toInt()))) throw Stop(Reason.NO_EFFECT)
        val isFormSave = form.hasWrittenFields() && PlanObligations.isSaveAction(labels)
        if (search.hasActiveQuery() && labels.any { ScreenText.fold(it) in setOf("搜索", "查找", "search", "検索") } &&
            phone.taskAdvice?.isSubmitForbidden(fresh.packageName, search.currentQuery()?.query) == true
        ) {
            phone.diagnostics?.mark("local_stop", "submit_forbidden_by_user")
            throw Stop(Reason.POLICY)
        }
        baseline = signature; check()
        val start = clock.nowMs()
        phone.tap(target.centerX, target.centerY, TapKind.Single, target) ?: throw Stop(Reason.INPUT_FAILED)
        if (isFormSave) phone.taskAdvice?.noteSubmitAction(fresh.packageName, labels.firstOrNull(), clock.nowMs(), phone.diagnostics)
        if (needsIdentity) {
            transitionOrigin = TransitionOrigin(fresh.packageName, window, TreeSignature.structural(fresh), signature, RegionTargetKey.of(target, fresh.packageName, window))
        }
        val obKind = if (isFormSave) ObligationKind.FORM_SAVED else ObligationKind.ACTION_EFFECT
        openingDigest = if (isResult) planDigest(SearchEditGuard.normalizeSpaces(checkNotNull(query).query)) else null
        search.reset()
        obligations.record(index, obKind, fresh, window, form.writtenFields().map { it.text }, target)
        if (path.active && remaining() <= 150) throw Stop(Reason.DEADLINE)
        if (path.active && path.ready(fresh, next, window, start, ::check, ::snapshot, ::remaining)) {
            PlanGuards.guardAppSwitch(phone, owner, fresh.packageName, next)
            return
        }
        settledSee = PlanGuards.settleAfterTap(
            phone, clock, owner, ahead, foldCache, preparation, fresh, step, next, baseline,
            start, stageBudget(step, fresh, Settle.CAP_MS), ::remaining, ::snapshot,
        )
    }
    private suspend fun scrollUntil(labels: List<String>) {
        scrollUntilTarget(phone, clock, labels, MAX_SCROLL_UNTIL, ::check, ::snapshot, ::remaining) { scroll(PilotPlan.Direction.DOWN) }
        baseline = null
    }
    private suspend fun see(labels: List<String>, waiting: Boolean = false) {
        val step = if (waiting) Step.WaitUntil(labels) else Step.See(labels)
        val start = clock.nowMs()
        val interval = when (phone.speed) { ActionSpeed.STABLE -> tuning.pollMs; ActionSpeed.BALANCED -> minOf(tuning.pollMs, 100L); ActionSpeed.FAST -> minOf(tuning.pollMs, 75L) }
        val requireStable = (!waiting && baseline != null) || search.exportContext() != null || readOnlyTail
        val pageDyn = settledSee?.snap?.let(PageDynamics::classify) ?: PageDynamics.OTHER
        val soft = preparation?.stageBudgetMs(step, pageDyn, tuning.seeMs, remaining())
        checks.verify(labels, if (waiting) null else baseline, minOf(remaining(), tuning.seeMs), interval,
            settledSee.also { settledSee = null }, readOnlyTail && !obligations.hasUnsatisfiedInCurrentSegment() && !waiting,
            requireStable, if (waiting) null else transitionOrigin, soft, baseline != null) { snap ->
            val sr = search.result(snap, labels)
            if (sr != null) sr
            else {
                val hits = ahead.match(snap, labels, phone.activePackage(), foldCache)
                if (search.hasActiveQuery()) hits.any { !it.isActiveInput() } else hits.isNotEmpty()
            }
        }
        val verifiedObs = checks.lastVerified
        preparation?.recordWaitSample(step, pageDyn, (clock.nowMs() - start).coerceAtLeast(1L))
        val searchMatched = search.hasActiveQuery() && verifiedObs != null &&
            search.evaluateResult(verifiedObs.snap, labels) == SearchResultEval.MATCHED
        if (verifiedObs == null) throw Stop(Reason.NOT_SEEN)
        if (searchMatched) search.remember(verifiedObs.snap, labels)
        val transitioned = transitionOrigin?.let {
            SearchIdentity.hasTransitioned(it, verifiedObs, labels, phone.activePackage())
        }
        val proven = transitioned != false && obligations.satisfyBySee(
            verifiedObs.snap, verifiedObs.windowAfter, labels, searchMatched, transitioned == true, phone.diagnostics)
        if (proven && transitioned == true) openingDigest?.let {
            phone.diagnostics?.mark("search_open_verified", true)
            phone.diagnostics?.mark("search_open_query_digest", it)
        }
        if (!obligations.hasPendingFormSave() && form.hasWrittenFields()) form.reset()
        if (proven || !obligations.hasUnsatisfiedInCurrentSegment()) {
            transitionOrigin = null; openingDigest = null; baseline = null
        }
    }
    private suspend fun expectGone(labels: List<String>) {
        val snap = waitFor(stageBudget(Step.ExpectGone(labels), null, tuning.seeMs)) {
            it.canVerifyGone(phone) && ahead.match(it, labels, phone.activePackage(), foldCache).isEmpty()
        } ?: throw Stop(Reason.NOT_SEEN)
        if (transitionOrigin != null || !obligations.satisfyByGone(snap, phone.windowId(), labels)) return
        if (!obligations.hasPendingFormSave() && form.hasWrittenFields()) form.reset()
        transitionOrigin = null; baseline = null
    }
    private suspend fun stroke(index: Int, step: Step, action: suspend () -> Boolean) {
        val window = phone.windowId(); val beforeSnap = snapshot(); val before = beforeSnap?.let(TreeSignature::of); val start = clock.nowMs()
        if (!action()) throw Stop(Reason.NO_EFFECT)
        Settle.waitForQuiet(phone, clock, start, maxWaitMs = stageBudget(step, beforeSnap, Settle.CAP_MS))
        val after = snapshot()
        val unchanged = before != null && after?.let(TreeSignature::of) == before
        if (step is Step.Scroll && phone.taskAdvice?.swipePolicy()?.intent == SwipeIntent.REQUIRED) {
            phone.diagnostics?.mark("step_" + (index + 1) + "_scroll", when {
                after == null || before == null -> "unknown"
                unchanged -> "unchanged"
                else -> "changed"
            })
            if (beforeSnap == null || after == null || beforeSnap.packageName != after.packageName || phone.windowId() != window)
                throw Stop(Reason.POLICY)
            // A requested gesture may be repeated on unchanged content. A later SEE must still prove its target.
            val direction = if (step.direction == PilotPlan.Direction.DOWN) "down" else "up"
            if (!Movement.confirmStep(phone, beforeSnap, after, direction, start)) throw Stop(Reason.NO_EFFECT)
            baseline = before
            return
        }
        if (unchanged) throw Stop(Reason.NO_EFFECT)
        baseline = before; obligations.record(index, ObligationKind.ACTION_EFFECT, beforeSnap, window)
    }
    private suspend fun act(
        index: Int, step: Step, verified: Boolean = false,
        obligationKind: ObligationKind = ObligationKind.ACTION_EFFECT,
        action: suspend () -> Boolean,
    ) {
        val window = phone.windowId(); val beforeSnap = snapshot(); baseline = beforeSnap?.let(TreeSignature::of); val start = clock.nowMs()
        if (!action()) throw Stop(Reason.INPUT_FAILED)
        Settle.waitForQuiet(phone, clock, start, verified, maxWaitMs = stageBudget(step, beforeSnap, Settle.CAP_MS))
        if (!verified) obligations.record(index, obligationKind, beforeSnap, window)
    }
    private suspend fun scroll(direction: PilotPlan.Direction): Boolean {
        val forward = direction == PilotPlan.Direction.DOWN
        if (phone.scroll(forward)) return true
        val snap = snapshot() ?: return false
        val (from, to) = SwipeGeometry.direction(if (forward) "down" else "up", snap.width, snap.height) ?: return false
        return phone.swipe(from.x, from.y, to.x, to.y, SwipeGeometry.durationMs(null))
    }

    private fun stageBudget(step: Step, snap: ScreenSnapshot?, defaultMs: Long): Long = minOf(defaultMs, remaining())
    private var matchedEvent = 0L
    private suspend fun waitFor(ms: Long, stableMiss: Boolean = false, test: (ScreenSnapshot) -> Boolean): ScreenSnapshot? =
        pollPlan(phone, clock, tuning, preparation, ::check, ::snapshot, { matchedEvent = it }, minOf(ms, remaining()), stableMiss, test)
    private fun remaining() = (deadlineMs - clock.nowMs()).coerceAtLeast(0)
    private fun check() {
        if (cancelled) throw Stop(Reason.CANCELLED)
        if (clock.nowMs() >= deadlineMs) throw Stop(Reason.DEADLINE)
        allowed(phone.visiblePackages())
    }
    private suspend fun snapshot(): ScreenSnapshot? = phone.snapshot()?.also {
        allowed(it.visiblePackages); if (it.incomplete || it.protectedContent) throw Stop(Reason.POLICY)
    }
    private fun allowed(visible: Set<String>) { val p = owner(); if (p.paused || p.blocksAny(visible)) throw Stop(Reason.POLICY) }
    private companion object { const val MAX_SCROLL_UNTIL = 8 }
}