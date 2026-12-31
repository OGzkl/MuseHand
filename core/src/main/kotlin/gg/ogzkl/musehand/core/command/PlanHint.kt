package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.InvocationContext
import kotlinx.serialization.json.*

/** Candidate advice item evaluated by [AdviceArbiter] so each response emits at most one recommendation (#25). */
internal data class AdviceCandidate(
    val field: String, val kind: String, val payload: JsonElement, val priority: Int,
    val netBenefitMs: Long = 0L, val dedupKey: String, val isSimplePrimitive: Boolean = false,
    val sparseSamples: Boolean = false, val safe: Boolean = true,
)

/** Unified single-recommendation arbiter: safety gate -> net benefit & simplicity ranking -> max 1 hint. */
internal object AdviceArbiter {
    val ADVICE_FIELDS = setOf("plan_hint", "batch_hint", "collection_hint", "search_hint")

    fun select(candidates: List<AdviceCandidate>): AdviceCandidate? {
        val eligible = candidates.filter { it.safe && it.field in ADVICE_FIELDS && it.netBenefitMs >= 0L }
        if (eligible.isEmpty()) return null
        return eligible.sortedWith(
            compareByDescending<AdviceCandidate> { it.priority }
                .thenByDescending { if (it.sparseSamples) (if (it.isSimplePrimitive) 1 else 0) else 0 }
                .thenByDescending { it.netBenefitMs }
                .thenByDescending { if (it.isSimplePrimitive) 1 else 0 },
        ).first()
    }

    fun stripConflicting(out: MutableMap<String, JsonElement>, keepField: String) {
        for (field in ADVICE_FIELDS) if (field != keepField) out.remove(field)
    }
}

/** Dispatcher-local suppression and unified single-advice arbitration with deferred delivery commit. */
internal class PlanHintWindow(private val clock: Clock) {
    private data class CommittedOffer(val payload: JsonElement, val issuedAtMs: Long, val offerId: Long)
    private data class PendingOffer(
        val offerId: Long, val dedupKey: String, val field: String, val payload: JsonElement,
        val stagedAtMs: Long, val resetEpoch: Long, val goalRev: Long, val ctxTaskId: Long,
        val extraCommits: List<(Boolean) -> Unit>,
    )
    private data class DropStreak(val count: Int, val lastAtMs: Long)

    private val costs = AdviceCosts()
    private val committed = LinkedHashMap<String, CommittedOffer>()
    private val pending = LinkedHashMap<Long, PendingOffer>()
    private val dropStreaks = LinkedHashMap<String, DropStreak>()
    private var nextOfferId = 1L; private var resetEpoch = 0L
    private var lastGoalRev = -1L; private var lastRetryRev = -1L

    @Synchronized fun commitDelivery(enqueued: Boolean) {
        val snapshot = pending.values.toList(); pending.clear()
        snapshot.forEach { applySettlement(it, delivered = enqueued, stale = false, dropped = !enqueued) }
    }

    fun completed(command: String, arrived: Long, end: Long, phone: PhoneActions, ok: Boolean) {
        if (InvocationContext.current.get() == null) commitDelivery(ok)
        costs.completed(command, arrived, end, phone.activePackage(), phone.diagnostics, ok)
    }

    @Synchronized fun reset() {
        resetEpoch++; costs.reset(); committed.clear(); dropStreaks.clear()
        val stalePending = pending.values.toList(); pending.clear()
        stalePending.forEach { offer -> offer.extraCommits.forEach { it(false) } }
        lastGoalRev = -1L; lastRetryRev = -1L
    }

    @Synchronized private fun syncRevisions(phone: PhoneActions) {
        val advice = phone.taskAdvice ?: return
        val gRev = advice.goalRevision()
        if (lastGoalRev != -1L && gRev != lastGoalRev) { committed.clear(); dropStreaks.clear() }
        lastGoalRev = gRev
        val rRev = advice.retryRevision()
        if (lastRetryRev != -1L && rRev != lastRetryRev) {
            committed.keys.removeAll { it.contains("/plan_hint/") || it.contains("/search_hint/") }
            dropStreaks.clear()
        }
        lastRetryRev = rRev
    }

    @Synchronized private fun prune(now: Long) {
        committed.entries.removeIf { (_, e) -> now - e.issuedAtMs !in 0L until COOLDOWN_MS }
        pending.entries.removeIf { (_, o) ->
            val expired = now - o.stagedAtMs !in 0L until PENDING_TTL_MS
            if (expired) { o.extraCommits.forEach { it(false) }; costs.confirmOffer(o.offerId, false) }
            expired
        }
        dropStreaks.entries.removeIf { (_, s) -> now - s.lastAtMs !in 0L until DROP_WINDOW_MS }
    }

    @Synchronized private fun settleOffer(offerId: Long, ctx: InvocationContext, result: JsonObject, sent: Boolean, currentGoalRev: Long) {
        val offer = pending.remove(offerId) ?: return
        val stale = offer.resetEpoch != resetEpoch || offer.goalRev != currentGoalRev ||
            (offer.ctxTaskId > 0L && ctx.taskId > 0L && ctx.taskId != offer.ctxTaskId)
        val payload = result["payload"] as? JsonObject
        val trimmed = ctx.trimReason in setOf("hints_omitted", "exceeded_256kb_budget") ||
            (payload != null && ("hints_omitted" in payload || payload[offer.field] != offer.payload)) ||
            (payload == null && result["ok"] == JsonPrimitive(false) &&
                (result["error"] as? JsonPrimitive)?.content?.contains("budget", ignoreCase = true) == true)
        applySettlement(offer, delivered = !stale && sent && !trimmed, stale = stale, dropped = !stale && !sent)
    }

    private fun applySettlement(offer: PendingOffer, delivered: Boolean, stale: Boolean, dropped: Boolean) {
        if (delivered) {
            val existing = committed[offer.dedupKey]
            if (existing == null || existing.offerId <= offer.offerId) {
                committed.remove(offer.dedupKey)
                committed[offer.dedupKey] = CommittedOffer(offer.payload, offer.stagedAtMs, offer.offerId)
                while (committed.size > MAX_ENTRIES) committed.remove(committed.keys.first())
            }
            dropStreaks.remove(offer.dedupKey)
            offer.extraCommits.forEach { it(true) }
            costs.confirmOffer(offer.offerId, true)
        } else {
            offer.extraCommits.forEach { it(false) }
            costs.confirmOffer(offer.offerId, false)
            if (dropped) {
                val now = clock.nowMs(); val prev = dropStreaks[offer.dedupKey]
                val count = if (prev != null && now - prev.lastAtMs in 0L until DROP_WINDOW_MS) prev.count + 1 else 1
                dropStreaks[offer.dedupKey] = DropStreak(count, now)
            }
        }
    }

    fun afterAction(s: ScreenSnapshot, out: MutableMap<String, JsonElement>, policy: OwnerPolicy, phone: PhoneActions, opened: Boolean) {
        if ("outcome" !in out) attach(s, out, policy, phone)
        else if (out["outcome"] == JsonPrimitive("verified")) {
            if (opened || phone.taskAdvice?.canPrepareSearch() == true && SearchRegion.entry(s, phone.windowId())?.editable == true) {
                attach(s, out, policy, phone)
            } else if (!policy.paused && !policy.guideOnly && !policy.blocksAny(s.visiblePackages) && "next_resource_id" !in out) {
                syncRevisions(phone)
                val staging = mutableMapOf<String, JsonElement>()
                val extraCommits = mutableListOf<(Boolean) -> Unit>()
                if (phone.taskAdvice?.batch(s, null, staging, phone, clock.nowMs()) { extraCommits += it } == true) {
                    applyStaged(s, staging, out, phone, priority = 90, extraCommits = extraCommits)
                } else extraCommits.forEach { it(false) }
            }
        }
    }

    fun attach(s: ScreenSnapshot, out: MutableMap<String, JsonElement>, policy: OwnerPolicy, phone: PhoneActions) {
        if (policy.paused || policy.guideOnly || policy.blocksAny(s.visiblePackages)) return
        if ("next_resource_id" in out || AdviceArbiter.ADVICE_FIELDS.any { it in out }) return
        syncRevisions(phone)
        val now = clock.nowMs()
        val phase = phone.taskAdvice?.searchFeedback(s, phone, now)
        val query = phone.taskAdvice?.currentSearch(s.packageName, now)
        if (query != null && phase != null && phase != "rating_dialog" && s.packageName != null) {
            val (eval, found) = gg.ogzkl.musehand.core.plan.PlanSearch.evaluateSnapshot(
                phone, s, gg.ogzkl.musehand.core.plan.QueryContext(s.packageName, query, submitted = true), listOf(query),
            )
            phone.diagnostics?.mark("search_result_eval", eval.name.lowercase())
            phone.diagnostics?.mark("search_candidates", found.size)
            if (found.isNotEmpty()) {
                out["search_submitted"] = JsonPrimitive(true); out["search_state"] = JsonPrimitive("query_visible"); return
            }
        }
        val batchStaging = mutableMapOf<String, JsonElement>()
        val batchCommits = mutableListOf<(Boolean) -> Unit>()
        if (phone.taskAdvice?.batch(s, phase, batchStaging, phone, now) { batchCommits += it } == true) {
            if (phase == "editor_focused") out["search_state"] = JsonPrimitive(phase)
            applyStaged(s, batchStaging, out, phone, priority = 100, extraCommits = batchCommits); return
        }
        batchCommits.forEach { it(false) }
        batchStaging["form_state"]?.let { out["form_state"] = it }
        batchStaging["search_submitted"]?.let { out["search_submitted"] = it }

        phase?.let { state ->
            out["search_state"] = JsonPrimitive(state)
            if (state == "entry_ready") {
                out["search_state"] = JsonPrimitive("entry_not_editor")
                val hint = buildJsonObject {
                    put("command", "phone.type"); put("label", "search box")
                    put("only_if_requested", true); put("requires_explicit_query", true)
                }
                emitSingle(
                    AdviceCandidate("search_hint", "search_entry_ready", hint, 90, 100L, "${s.packageName}/${phone.windowId()}/entry_ready", true),
                    out, phone, now,
                )
                return
            }
            if (state == "rating_dialog" || state.startsWith("editor_") || state == "verify_query") return
        }

        val taskStaging = mutableMapOf<String, JsonElement>()
        val taskCommits = mutableListOf<(Boolean) -> Unit>()
        val attached = phone.taskAdvice?.attach(s, taskStaging, policy, phone, now) { taskCommits += it } == true
        taskStaging["collection_progress"]?.let { out["collection_progress"] = it }
        if (attached) { applyStaged(s, taskStaging, out, phone, priority = 80, extraCommits = taskCommits); return }
        taskCommits.forEach { it(false) }
        if (phone.taskAdvice?.feature("batch_hint") == false || phone.taskAdvice?.swipePolicy()?.intent == SwipeIntent.FORBIDDEN) return

        val fallbackStaging = mutableMapOf<String, JsonElement>()
        PlanHint.attach(s, fallbackStaging, policy)
        val hint = fallbackStaging["plan_hint"] ?: return
        phone.diagnostics?.mark("hint_kind", "known_checks"); phone.diagnostics?.mark("run_eligible", true)
        emitSingle(
            AdviceCandidate("plan_hint", "known_checks", hint, 40, 10L, "${s.packageName}/${phone.windowId()}/${TreeSignature.structural(s)}/known_checks", false),
            out, phone, now,
        )
    }

    private fun applyStaged(
        s: ScreenSnapshot, staging: Map<String, JsonElement>, out: MutableMap<String, JsonElement>,
        phone: PhoneActions, priority: Int, extraCommits: List<(Boolean) -> Unit> = emptyList(),
    ) {
        val candidates = AdviceArbiter.ADVICE_FIELDS.mapNotNull { field ->
            val payload = staging[field] ?: return@mapNotNull null
            val simple = field == "search_hint"
            AdviceCandidate(field, field, payload, priority, if (simple) 120L else 100L,
                "${s.packageName}/${phone.windowId()}/$field/${payload.toString().hashCode()}", simple)
        }
        val winner = AdviceArbiter.select(candidates) ?: run { extraCommits.forEach { it(false) }; return }
        phone.diagnostics?.mark("advice_candidates_count", candidates.size)
        emitSingle(winner, out, phone, clock.nowMs(), extraCommits)
    }

    @Synchronized private fun emitSingle(
        candidate: AdviceCandidate, out: MutableMap<String, JsonElement>, phone: PhoneActions,
        now: Long, extraCommits: List<(Boolean) -> Unit> = emptyList(),
    ) {
        prune(now)
        if (phone.diagnostics?.enabled("plan_advice") == false && candidate.field in setOf("batch_hint", "plan_hint")) {
            if (phone.diagnostics?.shadow("plan_advice") == true) phone.diagnostics?.mark("plan_shadow_fallback", candidate.field)
            extraCommits.forEach { it(false) }; return
        }
        costs.estimate(phone.activePackage(), candidate.field)?.let { estimate ->
            phone.diagnostics?.mark("advice_estimated_ms", estimate)
            if (!candidate.isSimplePrimitive && estimate < 0) phone.diagnostics?.mark("advice_shadow_negative", true)
        }
        val prev = committed[candidate.dedupKey]
        if ((prev != null && prev.payload == candidate.payload && now - prev.issuedAtMs in 0L until COOLDOWN_MS) ||
            pending.values.any { it.dedupKey == candidate.dedupKey && it.payload == candidate.payload }) {
            phone.diagnostics?.mark("hint_deduplicated", true); extraCommits.forEach { it(false) }; return
        }
        val streak = dropStreaks[candidate.dedupKey]
        if (streak != null && streak.count >= DROP_STREAK_LIMIT && now - streak.lastAtMs in 0L until DROP_BACKOFF_MS) {
            phone.diagnostics?.mark("hint_rate_limited", true); extraCommits.forEach { it(false) }; return
        }
        AdviceArbiter.stripConflicting(out, candidate.field)
        out[candidate.field] = candidate.payload
        val digest = phone.diagnostics?.snapshot()?.get("hint_param_digest")
        val ctx = InvocationContext.current.get()
        val offerId = nextOfferId++
        if (ctx != null) {
            pending[offerId] = PendingOffer(offerId, candidate.dedupKey, candidate.field, candidate.payload, now,
                resetEpoch, phone.taskAdvice?.goalRevision() ?: 0L, ctx.taskId, extraCommits)
            while (pending.size > MAX_ENTRIES) {
                pending.remove(pending.keys.first())?.let { d -> d.extraCommits.forEach { it(false) }; costs.confirmOffer(d.offerId, false) }
            }
            costs.issued(candidate.field, digest, offerId, pendingDelivery = true)
            ctx.addSafetyHook { c, result, sent -> settleOffer(offerId, c, result, sent, phone.taskAdvice?.goalRevision() ?: 0L) }
            phone.diagnostics?.mark("advice_staged", true)
        } else {
            committed.remove(candidate.dedupKey)
            committed[candidate.dedupKey] = CommittedOffer(candidate.payload, now, offerId)
            while (committed.size > MAX_ENTRIES) committed.remove(committed.keys.first())
            extraCommits.forEach { it(true) }
            costs.issued(candidate.field, digest, offerId, pendingDelivery = false)
        }
        phone.diagnostics?.mark("advice_arbitrated_kind", candidate.kind)
    }

    private companion object {
        const val COOLDOWN_MS = 12_000L; const val PENDING_TTL_MS = 15_000L
        const val DROP_WINDOW_MS = 3_000L; const val DROP_BACKOFF_MS = 2_000L
        const val DROP_STREAK_LIMIT = 3; const val MAX_ENTRIES = 64
    }
}

/** Fixed vocabulary only. Never turn untrusted screen text into executable instructions. */
internal object PlanHint {
    private val settings = listOf("声音与振动", "音量调节", "深色模式", "亮度", "屏幕亮度", "护眼模式", "字体大小", "屏幕刷新率", "自动旋转屏幕",
        "蓝牙", "显示与亮度", "声音与振动", "更多设置", "Dark theme", "Brightness level", "Font size")
    private val navigation = listOf("热榜", "推荐", "热门", "关注", "Trending", "Following", "搜索", "首页", "外卖", "搜索框", "书架", "分类", "发现", "排行榜", "电影", "音乐", "笔记", "Search", "Home", "Library", "Categories", "Discover")

    fun safe(s: ScreenSnapshot, policy: OwnerPolicy) = !(policy.guideOnly || policy.paused || policy.blocksAny(s.visiblePackages) || s.packageName == null ||
        s.incomplete || s.protectedContent || s.visualFallbackSuggested || s.keyboardVisible || s.isLoading() ||
        s.items.any { it.isActiveInput() || it.dialogPart != null || ScreenSafety.yellowAction(it) != null } ||
        ScreenSafety.privateWindow(s.visiblePackages, s.packageName) || ScreenSafety.risky(s.items))

    fun attach(s: ScreenSnapshot, out: MutableMap<String, JsonElement>, policy: OwnerPolicy) {
        if (!safe(s, policy)) return
        val words = if (s.packageName == "com.android.settings") settings else CommerceEvidence.words(s.packageName) + navigation
        val labels = words.asSequence().distinct().filter { word ->
            s.index.labels[word]?.singleOrNull()?.let { it.app == s.packageName && it.enabled && !it.editable } == true
        }.take(2).toList()
        if (labels.size != 2) return
        out["plan_hint"] = buildJsonObject {
            put("command", "phone.run"); put("only_if_requested", true)
            put("plan", JsonArray(labels.map { label -> buildJsonObject { put("action", "see"); put("label", label) } }).toString())
        }
    }
}
