package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.RunReport.Reason

/** Only read-side checks can recover locally. No dispatch of taps, input or navigation (#15, #19). */
internal class PlanChecks(
    private val phone: PhoneActions,
    private val clock: Clock,
    private val prep: Preparation?,
    private val memory: VerificationMemory,
    private val guard: () -> Unit,
    private val read: suspend () -> ScreenSnapshot?,
) {
    var launched: String? = null
    fun proof(labels: List<String>): ObservedSnapshot? {
        guard()
        val obs = cached ?: return null
        return obs.takeIf { it.pkg == launched && cachedPage?.safe == true &&
            CommerceEvidence.covers(it.snap, it.windowAfter, labels) && it.isReusable(phone, clock.nowMs()) }
    }

    private var window = CheckWindow()
    var stableRead: ObservedSnapshot? = null
        private set
    var lastVerified: ObservedSnapshot? = null
        private set
    fun independent(plan: PilotPlan) = window.evidence(plan, phone, clock.nowMs())
    var treeState: String? = null
        private set

    private var panel: SystemPage? = null
    private var cached: ObservedSnapshot? = null
    private var cachedPage: SemanticPage? = null
    private var recovered = 0
    private var reused = 0
    private var roiAttempted = false
    var candidates: List<String> = emptyList()
        private set
    var kind: String? = null
        private set

    fun recordAmbiguousCandidates(items: List<String>) {
        candidates = items.take(4)
    }

    fun before(step: PilotPlan.Step) {
        window = CheckWindow()
        stableRead = null
        lastVerified = null
        treeState = null
        candidates = emptyList()
        kind = null
        if (step !is PilotPlan.Step.See && step !is PilotPlan.Step.WaitUntil) {
            if (step !is PilotPlan.Step.Wait) launched = null
            cached = null
            cachedPage = null
            if (step !is PilotPlan.Step.Wait) panel = (step as? PilotPlan.Step.OpenPage)?.page
        }
    }

    suspend fun verify(
        labels: List<String>,
        baseline: Int?,
        limit: Long,
        interval: Long,
        previous: ObservedSnapshot?,
        allowRecovery: Boolean,
        requireStable: Boolean = baseline != null,
        transitionOrigin: TransitionOrigin? = null,
        softBudgetMs: Long? = null,
        postAction: Boolean = baseline != null,
        exact: (ScreenSnapshot) -> Boolean,
    ) {
        val start = clock.nowMs()
        val touch = phone.touchEpoch()
        val actionEpoch = phone.inputEpoch()
        var last: ObservedSnapshot? = null
        var stableSince = start
        var samples = 0
        var regionFirstObs: ObservedSnapshot? = null
        var regionFirstKey: RegionTargetKey? = null
        var attempts = 0
        var recoveryStart: Long? = null
        var proposed = previous ?: cached
        val diagnostics = phone.diagnostics
        val adaptive = allowRecovery && baseline == null && labels.isNotEmpty() &&
            labels.all { it in CommerceEvidence.words(launched) }
        var scans = 0
        while (true) {
            guard()
            if (phone.touchEpoch() != touch) throw PlanExecutor.Stop(Reason.CANCELLED)
            val seen = phone.lastEventMs()
            candidates = emptyList()
            val reuse = proposed?.takeIf {
                (baseline == null || it.source != SnapshotSource.PREVIEW_CACHE) &&
                    it.isReusable(phone, clock.nowMs())
            }
            proposed = null
            val observation = reuse ?: ObservedSnapshot.capture(phone, clock, read)
            guard()
            val now = clock.nowMs()
            if (touch != phone.touchEpoch()) throw PlanExecutor.Stop(Reason.CANCELLED)
            if (observation != null) {
                val snap = observation.snap
                val fresh = observation.isReusable(phone, now) &&
                    (!postAction || observation.canVerifyAction(phone, now, actionEpoch))
                val changed = baseline == null || TreeSignature.of(snap) != baseline
                val panelRequired = panel == SystemPage.SOUND || panel == SystemPage.DISPLAY
                val page = if (reuse === cached && reuse != null && cachedPage != null) cachedPage!!
                    else SemanticPage(snap, observation.windowAfter)
                kind = page.kind.name
                diagnostics?.mark("semantic_page", page.kind.name)
                val appMatches = snap.packageName == phone.activePackage() && observation.windowAfter == phone.windowId() &&
                    (launched == null || launched == snap.packageName) &&
                    (snap.activeWindow == null || snap.activeWindow == observation.windowAfter)
                val agrees = !panelRequired || phone.trustedDestination(panel!!, snap.packageName ?: "") && (snap.packageName != "com.android.settings" ||
                    page.identifies(panel) || page.kind !in setOf(SemanticPage.Kind.SOUND, SemanticPage.Kind.DISPLAY))
                val transitioned = transitionOrigin == null ||
                    SearchIdentity.hasTransitioned(transitionOrigin, observation, labels, phone.activePackage())
                val rawHit = appMatches && agrees && changed && exact(snap) && !snap.isLoading() && !snap.incomplete && !snap.protectedContent
                if (rawHit && !transitioned) diagnostics?.mark("see_stage", "same_source_row")
                val hit = rawHit && transitioned
                val dynamicPage = snap.dynamicSurface() ||
                    PageDynamics.classify(snap) in setOf(PageDynamics.COUNTDOWN, PageDynamics.CAROUSEL)
                val localStable = if (hit && !fresh && dynamicPage && RegionStability.pageSafe(observation, phone)) {
                    val regionTarget = resolveRegionCandidate(snap, labels, phone.activePackage())
                    if (regionTarget != null && RegionStability.unoccluded(snap, regionTarget)) {
                        val curKey = RegionTargetKey.of(regionTarget, observation.pkg, observation.windowAfter)
                        val prevObs = regionFirstObs
                        val prevKey = regionFirstKey
                        if (prevObs != null && prevKey != null &&
                            RegionStability.pairStable(prevObs, observation, prevKey, curKey, phone)
                        ) {
                            diagnostics?.mark("region_stable", true)
                            true
                        } else {
                            regionFirstObs = observation
                            regionFirstKey = curKey
                            false
                        }
                    } else {
                        regionFirstObs = null
                        regionFirstKey = null
                        false
                    }
                } else {
                    if (!hit || !RegionStability.pageSafe(observation, phone)) {
                        regionFirstObs = null
                        regionFirstKey = null
                    }
                    false
                }
                val stabilityOk = when {
                    panelRequired -> fresh
                    requireStable || postAction -> fresh || localStable
                    else -> fresh || localStable ||
                        (!dynamicPage && observation.windowBefore == observation.windowAfter)
                }
                if (hit && !stabilityOk) diagnostics?.mark("see_stage", "label_seen")
                val strict = hit && stabilityOk
                val consistent = appMatches && fresh && page.safe && snap.packageName == phone.activePackage()
                val prior = last
                if (consistent && prior != null && observation.isDistinctSampleFrom(prior) && prior.structural == observation.structural &&
                    prior.windowAfter == observation.windowAfter && prior.rotationAfter == observation.rotationAfter &&
                    prior.visible == observation.visible && prior.pkg == observation.pkg &&
                    prior.eventAfter == observation.eventAfter
                ) samples++ else {
                    samples = 1
                    stableSince = now
                }
                last = observation.takeIf { consistent }
                val stable = samples >= 2 && prior != null && now - prior.readEnd >= 50
                val eligible = !strict && allowRecovery && consistent && changed && page.identifies(panel) &&
                    baseline == null && attempts < 2 && now - (recoveryStart ?: now) <= 2500
                val rule = if (eligible) page.resolve(labels) else null
                val known = rule != null && memory.known(page, observation, rule) && now - seen >= 250
                val candidate = rule != null && (stable || known)
                if (candidate) {
                    if (recoveryStart == null) recoveryStart = now
                    diagnostics?.mark("recovery_attempts", ++attempts)
                }
                val matched = candidate && (known || prior != null &&
                    SemanticPage(prior.snap, prior.windowAfter).resolve(labels) == rule)
                if (strict || matched && observation.isReusable(phone, clock.nowMs())) {
                    diagnostics?.mark("see_stage", if (baseline != null) "action_completed" else "target_appeared")
                    if (matched) {
                        diagnostics?.mark("semantic_rule", rule)
                        diagnostics?.mark("semantic_recovered", ++recovered)
                        diagnostics?.mark("experience_hit", known)
                    }
                    if (reuse != null) diagnostics?.mark("check_reuse", ++reused)
                    cached = observation.takeIf { consistent }
                    cachedPage = page.takeIf { consistent }
                    lastVerified = observation
                    if (consistent) memory.record(page, observation, now - start, rule)
                    return
                }
                if (consistent && reuse == null) {
                    candidates = page.candidates(labels)
                    if (rule == null && allowRecovery && page.staticPanel && page.identifies(panel) && samples >= 3 &&
                        now - stableSince >= memory.limit(page, observation) && baseline == null &&
                        labels.none { it.startsWith("id:") }
                    ) {
                        diagnostics?.mark("early_absence", true)
                        break
                    }
                }
                if (adaptive && reuse == null) {
                    scans++
                    if (appMatches && fresh && CommerceEvidence.readable(snap, observation.windowAfter)) {
                        val stableMissing = window.sample(observation, now)
                        treeState = window.state
                        diagnostics?.mark("tree_state", window.state)
                        if (stableMissing && now - start >= 1800) {
                            stableRead = observation
                            diagnostics?.mark("early_absence", true)
                            break
                        }
                    } else {
                        window = CheckWindow()
                        treeState = if (snap.isLoading()) "loading" else "unavailable"
                    }
                }
                val sparse = adaptive && scans >= 2 && treeState in setOf("empty_tree", "sparse_tree")
                val region = snap.visualRegion ?: if (sparse) "0,0.65,1,1" else null
                if (!roiAttempted && allowRecovery && baseline == null && fresh && appMatches &&
                    (snap.visualFallbackSuggested || sparse) &&
                    region != null && now - start in 350..1800 && prep?.smartVision() == true &&
                    phone.readiness().screenshotSupported && !snap.keyboardVisible && !ScreenSafety.privateWindow(snap.visiblePackages, snap.packageName) &&
                    snap.items.none { it.dialogPart != null || it.isActiveInput() || ScreenSafety.yellowAction(it) != null }
                ) {
                    roiAttempted = true
                    val request = VisionRequest(true, region, false, false, emptyList(), Point(snap.width, snap.height),
                        "plan/${snap.packageName}/${observation.windowAfter}/${observation.rotationAfter}/${diagnostics?.inputGeneration}")
                    diagnostics?.mark("plan_ocr_attempt", true)
                    val shot = kotlinx.coroutines.withTimeoutOrNull(minOf(1000L, limit - (now - start))) {
                        phone.screenshot(ShotRequest(.78, 0, request) {
                            observation.isReusable(phone, clock.nowMs(), 1500) && prep.smartVision()
                        })
                    }
                    guard()
                    request.recordOcr(diagnostics)
                    val lines = request.lines.orEmpty()
                    if (ScreenSafety.risky(lines)) throw HumanRequired("visual_risk")
                    if (shot is Screenshot.Local && observation.isReusable(phone, clock.nowMs(), 1500)) {
                        candidates = labels.filter { word -> !word.startsWith("id:") && lines.count { it.text == word } == 1 }.take(3)
                        diagnostics?.mark("plan_roi_candidates", candidates.size)
                        if (candidates.isNotEmpty()) break
                    }
                }
            } else {
                window = CheckWindow()
                last = null
                regionFirstObs = null
                regionFirstKey = null
            }
            val left = limit - (clock.nowMs() - start)
            if (left <= 0) break
            if (reuse != null) continue
            val cost = observation?.readMs ?: 0
            val gap = maxOf(prep?.interval(interval, observation?.snap?.items?.size ?: 0, samples) ?: interval, (cost / 2).coerceAtMost(300))
            val backoff = if (adaptive) maxOf(gap, (scans * 100L).coerceAtMost(600L)) else gap
            val beforeWait = clock.nowMs()
            val recheck = softBudgetMs?.minus(now - start)?.takeIf { it > 0 } ?: left
            phone.awaitChange(clock, seen, minOf(left, backoff, recheck))
            if (adaptive && scans >= 2) {
                val rest = minOf(left, backoff / 2) - (clock.nowMs() - beforeWait)
                if (rest > 0) clock.sleep(rest)
            }
        }
        throw PlanExecutor.Stop(Reason.NOT_SEEN)
    }

    private fun resolveRegionCandidate(
        snap: ScreenSnapshot,
        labels: List<String>,
        activePackage: String?,
    ): ScreenItem? {
        val direct = if (labels.any { it.startsWith("id:") }) {
            TargetResolver.matchSelectors(snap, labels, activePackage)
        } else {
            ScreenText.exactMatches(snap.readEvidence(activePackage), labels)
        }
        if (direct.size == 1) return direct.single()
        if (direct.size > 1) return null
        val singleLabel = labels.singleOrNull()?.takeUnless { it.startsWith("id:") } ?: return null
        return snap.readEvidence(activePackage).filter {
            !it.editable && !it.hint && !it.password &&
                (it.text.startsWith("$singleLabel (", true) ||
                    it.text.startsWith("$singleLabel ·", true) ||
                    it.text.startsWith("$singleLabel（", true))
        }.singleOrNull()
    }
}