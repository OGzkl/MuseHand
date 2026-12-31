package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.PilotPlan.Step

internal data class QueryContext(
    val pkg: String,
    val query: String,
    val submitted: Boolean = false,
    val editorBounds: List<Double> = emptyList(),
    val editorResourceId: String? = null,
    val actionEpoch: Long = 0L,
    val preQueryItemKeys: Set<String> = emptySet(),
)

internal data class SubmitBinding(
    val editor: LocalSearch.Editor,
    val text: String,
)

internal enum class SearchResultEval {
    MATCHED,
    LOADING,
    EMPTY_RESULT,
    ECHO_OR_SUGGESTION_ONLY,
    UNSAFE,
    NOT_APPLICABLE,
}

/** Separates query context, submit binding, and result evaluation (#11, #12, #13, #15). */
internal class PlanSearch(
    private val phone: PhoneActions,
    private val clock: Clock,
    private val typer: TextTyper,
) {
    private val flow = LocalSearch(phone, clock)
    private var submitBinding: SubmitBinding? = null
    private var queryContext: QueryContext? = null

    // A SEE can pin a business identity, never a live node or coordinates for dispatch.
    private data class ResultKey(val key: RegionTargetKey, val section: String?, val subtitle: String?)
    private var observed: List<ResultKey>? = null
    private fun key(s: ScreenSnapshot, item: ScreenItem): ResultKey {
        val c = SearchIdentity.resolveCandidate(s, item)
        return ResultKey(RegionTargetKey.of(item, s.packageName, phone.windowId()), c.section, c.disambiguator)
    }

    fun remember(s: ScreenSnapshot, labels: List<String>) {
        observed = resultItems(s, labels)?.map { key(s, it) }
    }

    fun rebind(s: ScreenSnapshot, labels: List<String>, checks: PlanChecks): List<ScreenItem>? {
        val found = resultItems(s, labels) ?: return null
        if (found.isEmpty()) return found
        val verdict = SearchIdentity.assess(s, found, phone.taskAdvice?.contactSearchRequested() == true)
        if (verdict is IdentityVerdict.Ambiguous) {
            PlanGuards.recordIdentityAmbiguity(phone, checks, verdict)
            throw PlanExecutor.Stop(RunReport.Reason.LABEL_AMBIGUOUS)
        }
        val candidate = (verdict as IdentityVerdict.Unique).candidate.item
        val live = key(s, candidate)
        val previous = observed
        if (previous != null && (previous.size != 1 || previous.none {
                it.key.sameCandidate(live.key) && it.section == live.section && it.subtitle == live.subtitle
            })) {
            phone.diagnostics?.mark("identity_ambiguous_reason", "candidate_changed")
            throw PlanExecutor.Stop(RunReport.Reason.LABEL_AMBIGUOUS)
        }
        if (!RegionStability.unoccluded(s, candidate)) throw PlanExecutor.Stop(RunReport.Reason.POLICY)
        return listOf(candidate)
    }

    internal fun evaluateWithCandidates(s: ScreenSnapshot, labels: List<String>): Pair<SearchResultEval, List<ScreenItem>> {
        val ctx = queryContext ?: return SearchResultEval.NOT_APPLICABLE to emptyList()
        return evaluateSnapshot(phone, s, ctx, labels)
    }

    internal fun resultItems(s: ScreenSnapshot, labels: List<String>): List<ScreenItem>? {
        val ctx = queryContext ?: return null
        val (eval, found) = evaluateSnapshot(phone, s, ctx, labels)
        if (eval == SearchResultEval.NOT_APPLICABLE) return null
        return if (eval == SearchResultEval.MATCHED) found else emptyList()
    }

    fun reset() {
        queryContext = null
        observed = null
        clear()
    }

    fun clear() {
        submitBinding = null
    }

    fun hasActiveQuery(): Boolean = queryContext != null
    fun hasSubmitBinding(): Boolean = submitBinding != null
    fun currentQuery(): QueryContext? = queryContext

    fun exportContext(): SearchCheckpoint? = queryContext?.let { SearchCheckpoint(it.pkg, it.query) }
    fun restoreContext(ctx: SearchCheckpoint?, saved: QueryContext? = null) {
        queryContext = saved ?: ctx?.let { QueryContext(it.pkg, it.query, submitted = true) }
    }

    /** Preserves submit binding across read-only Wait/See/WaitUntil; clears on mutating steps (#13). */
    fun onStepBoundary(step: Step, constraint: StepConstraint) {
        when (step) {
            is Step.Wait, is Step.See, is Step.WaitUntil, Step.Enter -> Unit
            Step.Home, is Step.Open, is Step.OpenPage, is Step.OpenUri, Step.Back -> reset()
            else -> {
                clear()
                if (step is Step.Fill && !SearchRegion.entryLabel(step.labels)) queryContext = null
            }
        }
    }

    fun evaluateResult(s: ScreenSnapshot, labels: List<String>): SearchResultEval {
        val ctx = queryContext ?: return SearchResultEval.NOT_APPLICABLE
        return evaluateSnapshot(phone, s, ctx, labels).first
    }

    fun result(s: ScreenSnapshot, labels: List<String>): Boolean? {
        val eval = evaluateResult(s, labels)
        if (eval != SearchResultEval.NOT_APPLICABLE) {
            phone.diagnostics?.mark("search_result_eval", eval.name.lowercase())
        }
        return when (eval) {
            SearchResultEval.MATCHED -> true
            SearchResultEval.NOT_APPLICABLE -> null
            SearchResultEval.LOADING,
            SearchResultEval.EMPTY_RESULT,
            SearchResultEval.ECHO_OR_SUGGESTION_ONLY,
            SearchResultEval.UNSAFE -> false
        }
    }

    fun candidates(s: ScreenSnapshot, found: List<ScreenItem>): List<SearchCandidate> =
        found.map { SearchIdentity.resolveCandidate(s, it) }

    fun eligible(labels: List<String>, s: ScreenSnapshot, found: List<ScreenItem>): Boolean {
        if (!SearchRegion.entryLabel(labels) || phone.taskAdvice?.feature("local_search") == false) return false
        val bar = SearchRegion.entry(s, phone.windowId()) ?: return false
        return found.all {
            it == bar || (!it.clickable && !it.editable && it.app == bar.app &&
                it.centerX in bar.left..bar.right && it.centerY in bar.top..bar.bottom)
        }
    }

    suspend fun fill(
        s: ScreenSnapshot,
        text: String,
        remaining: Long,
        check: () -> Unit,
        deadlineMs: Long = Long.MAX_VALUE,
    ) {
        phone.diagnostics?.mark("local_flow", "plan")
        val preKeys = capturePreQueryKeys(s)
        val e = flow.acquire(s, remaining, check, deadlineMs)
            ?: throw PlanExecutor.Stop(RunReport.Reason.INPUT_FAILED)
        val methods = TypeMethod.chain(null, phone.readiness().imeAccess)!!
        val out = flow.writeAndConfirm(
            e = e, text = text, typer = typer, methods = methods,
            replacePolicy = LocalSearch.ReplacePolicy.FORBID_NON_EMPTY,
            exactWhole = true, allowSpaceNormalization = false, check = check,
        )
        if (!out.verified) throw PlanExecutor.Stop(RunReport.Reason.INPUT_FAILED)
        phone.taskAdvice?.filledQuery(e.pkg, text, e.window, clock.nowMs(), e.item.resourceId)
        observed = null
        submitBinding = SubmitBinding(e, text)
        queryContext = QueryContext(
            pkg = e.pkg,
            query = text,
            submitted = false,
            editorBounds = listOf(e.item.left, e.item.top, e.item.right, e.item.bottom),
            editorResourceId = e.item.resourceId,
            actionEpoch = phone.inputEpoch(),
            preQueryItemKeys = preKeys,
        )
    }

    suspend fun enter(requiresBinding: Boolean = false): Boolean {
        val forbiddenPkg = submitBinding?.editor?.pkg ?: queryContext?.pkg ?: phone.activePackage()
        val forbiddenWord = submitBinding?.text ?: queryContext?.query
        val focusedForGuard = if (submitBinding != null) null else typer.focused()
        val verdict = SubmitGuard.checkEnter(phone, focusedForGuard, snap = null, query = forbiddenWord, pkg = forbiddenPkg)
        if (verdict is SubmitVerdict.Blocked) {
            SubmitGuard.recordBlocked(phone, verdict)
            return false
        }
        if (requiresBinding && submitBinding == null) {
            phone.diagnostics?.mark("local_stop", "binding_lost")
            phone.diagnostics?.mark("local_stage", "submit_blocked")
            return false
        }
        val binding = submitBinding
        if (binding != null) {
            submitBinding = null
            val field = flow.confirmed(
                binding.editor, binding.text,
                allowSpaceNormalization = true,
                requireSafeSnapshot = true,
            )
            if (field == null) {
                phone.diagnostics?.mark("local_stop", "focus_drift")
                phone.diagnostics?.mark("local_stage", "submit_blocked")
                return false
            }
            val confirmedVerdict = SubmitGuard.checkEnter(phone, field, snap = null, query = binding.text, pkg = binding.editor.pkg)
            if (confirmedVerdict is SubmitVerdict.Blocked) {
                SubmitGuard.recordBlocked(phone, confirmedVerdict)
                return false
            }
            val ok = phone.enter(field) != null
            phone.diagnostics?.mark("local_stage", if (ok) "submitted" else "submit_blocked")
            if (ok) {
                observed = null
                queryContext = (queryContext ?: QueryContext(binding.editor.pkg, binding.text))
                    .copy(submitted = true, actionEpoch = phone.inputEpoch())
                phone.taskAdvice?.committedQuery(binding.editor.pkg, binding.text, clock.nowMs())
            }
            return ok
        }
        val field = focusedForGuard ?: throw PlanExecutor.Stop(RunReport.Reason.INPUT_FAILED)
        return phone.enter(field) != null
    }

    private fun capturePreQueryKeys(s: ScreenSnapshot): Set<String> =
        s.items.asSequence()
            .filter { !it.editable && !it.password && it.text.isNotBlank() && it.app == s.packageName }
            .map(::itemKey)
            .toSet()

    internal companion object {
        fun evaluateSnapshot(
            phone: PhoneActions,
            s: ScreenSnapshot,
            ctx: QueryContext,
            labels: List<String>,
        ): Pair<SearchResultEval, List<ScreenItem>> {
            val word = ctx.query
            val normWord = SearchEditGuard.normalizeSpaces(word)
            val relevant = labels.filter { matchesQueryLabel(it, word, normWord) }
            if (relevant.isEmpty()) return SearchResultEval.NOT_APPLICABLE to emptyList()
            if (s.packageName != ctx.pkg || phone.activePackage() != ctx.pkg ||
                s.incomplete || s.protectedContent || s.visualFallbackSuggested ||
                ScreenSafety.privateWindow(s.visiblePackages, ctx.pkg) || ScreenSafety.risky(s.items) ||
                s.items.any { it.dialogPart != null || it.guardedClick || it.password }
            ) return SearchResultEval.UNSAFE to emptyList()
            if (s.isLoading()) return SearchResultEval.LOADING to emptyList()
            val window = phone.windowId()
            val broad = relevant.any { SearchEditGuard.normalizeSpaces(it).equals(normWord, true) }
            val matched = s.items.filter { n ->
                isGenuineResultCandidate(n, s, ctx, window) &&
                    matchesQueryLabel(n.text, word, normWord) &&
                    (broad || relevant.any { n.text.equals(it, true) })
            }
            if (matched.isNotEmpty()) return SearchResultEval.MATCHED to matched
            val emptyShown = s.items.any { n ->
                !n.editable && !n.password && !n.hint && n.app == ctx.pkg &&
                    (n.windowId == null || n.windowId == window) &&
                    emptyResultPhrases.any { phrase -> n.text.trim().lowercase().contains(phrase) }
            }
            return (if (emptyShown) SearchResultEval.EMPTY_RESULT else SearchResultEval.ECHO_OR_SUGGESTION_ONLY) to emptyList()
        }

        private fun isGenuineResultCandidate(
            n: ScreenItem,
            s: ScreenSnapshot,
            ctx: QueryContext,
            window: Int,
        ): Boolean {
            if (n.app != ctx.pkg || (n.windowId != null && n.windowId != window)) return false
            if (n.editable || n.hint || n.password) return false
            if (n.centerY <= s.height * 0.14) return false
            if (!(n.clickable || n.listKey != null || n.row != null)) return false
            val idLow = n.resourceId?.lowercase().orEmpty()
            if (excludedResourceTokens.any { it in idLow }) return false
            if (ctx.editorResourceId != null && n.resourceId == ctx.editorResourceId && n.centerY <= s.height * 0.28) return false
            if (ctx.editorBounds.size == 4) {
                val (el, et, er, eb) = ctx.editorBounds
                if (n.left < er && n.right > el && n.top < eb && n.bottom > et) return false
            }
            // Region-level exclusion: reject candidate only if its OWN nearest section header is history/suggestion!
            val section = SearchIdentity.resolveCandidate(s, n).section?.trim()?.lowercase()
            if (section != null && section in historyOrSuggestionHeaders) return false
            if (itemKey(n) in ctx.preQueryItemKeys) return false
            return true
        }

        private fun matchesQueryLabel(text: String, word: String, normWord: String): Boolean =
            text.equals(word, ignoreCase = true) ||
                text.startsWith("$word (", ignoreCase = true) ||
                text.startsWith("$word ·", ignoreCase = true) ||
                text.startsWith("$word（", ignoreCase = true) ||
                SearchEditGuard.normalizeSpaces(text).equals(normWord, ignoreCase = true)

        private fun itemKey(n: ScreenItem): String {
            val fold = ScreenText.fold(n.text)
            val id = n.resourceId.orEmpty()
            val list = n.listKey.orEmpty()
            return if (id.isNotEmpty() || list.isNotEmpty() || n.row != null) {
                "$fold|$id|$list|${n.row ?: -1}"
            } else {
                "$fold|${n.role.orEmpty()}|${n.within.orEmpty()}"
            }
        }
        val historyOrSuggestionHeaders = setOf(
            "搜索历史", "历史", "search history", "最近搜索", "历史搜索",
            "recent searches", "热门搜索", "猜你想搜", "大家都在搜", "搜索建议", "相关搜索",
        )
        val emptyResultPhrases = listOf(
            "无结果", "没有找到", "未找到", "暂无结果", "暂无相关", "没有相关", "无相关结果",
            "no results", "nothing found", "no matching", "検索結果がありません",
        )
        val excludedResourceTokens = listOf("hint", "suggest", "history", "autocomplete", "auto_complete", "search_input", "search_edit", "search_src_text")
    }
}