package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

/** Candidate advice item evaluated by [AdviceArbiter] so each response emits at most one recommendation (#25). */
internal data class AdviceCandidate(
    val field: String,
    val kind: String,
    val payload: JsonElement,
    val priority: Int,
    val netBenefitMs: Long = 0L,
    val dedupKey: String,
    val isSimplePrimitive: Boolean = false,
    val sparseSamples: Boolean = false,
    val safe: Boolean = true,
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
                .thenByDescending { if (it.isSimplePrimitive) 1 else 0 }
        ).first()
    }

    fun stripConflicting(out: MutableMap<String, JsonElement>, keepField: String) {
        for (field in ADVICE_FIELDS) {
            if (field != keepField) out.remove(field)
        }
    }
}

/** Dispatcher-local suppression and unified single-advice arbitration. Keep all recovery and safety fields intact. */
internal class PlanHintWindow(private val clock: Clock) {
    private val costs = AdviceCosts()
    private var previousKey: String? = null
    private var previousPayload: JsonElement? = null
    private var issued = 0L
    private var stagedKey: String? = null
    private var stagedPayload: JsonElement? = null
    private var stagedAt = 0L

    fun commitDelivery(enqueued: Boolean) {
        if (enqueued && stagedKey != null) {
            previousKey = stagedKey
            previousPayload = stagedPayload
            issued = stagedAt
        }
        stagedKey = null
        stagedPayload = null
        stagedAt = 0L
    }

    fun completed(command: String, arrived: Long, end: Long, phone: PhoneActions, ok: Boolean) {
        if (gg.ogzkl.musehand.core.link.InvocationContext.current.get() == null) commitDelivery(ok)
        costs.completed(command, arrived, end, phone.activePackage(), phone.diagnostics, ok)
    }

    fun reset() {
        costs.reset()
        previousKey = null
        previousPayload = null
        issued = 0L
        stagedKey = null
        stagedPayload = null
        stagedAt = 0L
    }

    fun afterAction(s: ScreenSnapshot, out: MutableMap<String, JsonElement>, policy: OwnerPolicy, phone: PhoneActions, opened: Boolean) {
        if ("outcome" !in out) attach(s, out, policy, phone)
        else if (out["outcome"] == JsonPrimitive("verified")) {
            if (opened || phone.taskAdvice?.canPrepareSearch() == true && SearchRegion.entry(s, phone.windowId())?.editable == true) {
                attach(s, out, policy, phone)
            } else if (!policy.paused && !policy.guideOnly && !policy.blocksAny(s.visiblePackages) && "next_resource_id" !in out) {
                val staging = mutableMapOf<String, JsonElement>()
                if (phone.taskAdvice?.batch(s, null, staging, phone, clock.nowMs()) == true) {
                    applyStaged(s, staging, out, phone, priority = 90)
                }
            }
        }
    }

    fun attach(s: ScreenSnapshot, out: MutableMap<String, JsonElement>, policy: OwnerPolicy, phone: PhoneActions) {
        if (policy.paused || policy.guideOnly || policy.blocksAny(s.visiblePackages)) return
        // Never stack extra advice when navigation already emitted an actionable route suggestion.
        if ("next_resource_id" in out) return
        if (AdviceArbiter.ADVICE_FIELDS.any { it in out }) return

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
                out["search_submitted"] = JsonPrimitive(true)
                out["search_state"] = JsonPrimitive("query_visible")
                return
            }
        }
        val batchStaging = mutableMapOf<String, JsonElement>()
        if (phone.taskAdvice?.batch(s, phase, batchStaging, phone, now) == true) {
            if (phase == "editor_focused") out["search_state"] = JsonPrimitive(phase)
            applyStaged(s, batchStaging, out, phone, priority = 100)
            return
        }
        // Preserve non-advice status telemetry (form_state / search_submitted) if produced by batch.
        batchStaging["form_state"]?.let { out["form_state"] = it }
        batchStaging["search_submitted"]?.let { out["search_submitted"] = it }

        phase?.let { state ->
            out["search_state"] = JsonPrimitive(state)
            if (state == "entry_ready") {
                out["search_state"] = JsonPrimitive("entry_not_editor")
                val hint = buildJsonObject {
                    put("command", "phone.type")
                    put("label", "search box")
                    put("only_if_requested", true)
                    put("requires_explicit_query", true)
                }
                emitSingle(
                    AdviceCandidate(
                        field = "search_hint",
                        kind = "search_entry_ready",
                        payload = hint,
                        priority = 90,
                        netBenefitMs = 100L,
                        dedupKey = "${s.packageName}/${phone.windowId()}/entry_ready",
                        isSimplePrimitive = true,
                    ),
                    out, phone, now,
                )
                return
            }
            if (state == "rating_dialog" || state.startsWith("editor_") || state == "verify_query") return
        }

        val taskStaging = mutableMapOf<String, JsonElement>()
        val attached = phone.taskAdvice?.attach(s, taskStaging, policy, phone, now) == true
        taskStaging["collection_progress"]?.let { out["collection_progress"] = it }
        if (attached) {
            applyStaged(s, taskStaging, out, phone, priority = 80)
            return
        }
        if (phone.taskAdvice?.feature("batch_hint") == false) return
        if (phone.taskAdvice?.swipePolicy()?.intent == SwipeIntent.FORBIDDEN) return

        val fallbackStaging = mutableMapOf<String, JsonElement>()
        PlanHint.attach(s, fallbackStaging, policy)
        val hint = fallbackStaging["plan_hint"] ?: return
        phone.diagnostics?.mark("hint_kind", "known_checks")
        phone.diagnostics?.mark("run_eligible", true)
        emitSingle(
            AdviceCandidate(
                field = "plan_hint",
                kind = "known_checks",
                payload = hint,
                priority = 40,
                netBenefitMs = 10L,
                dedupKey = "${s.packageName}/${phone.windowId()}/${TreeSignature.structural(s)}/known_checks",
                isSimplePrimitive = false,
            ),
            out, phone, now,
        )
    }

    private fun applyStaged(
        s: ScreenSnapshot,
        staging: Map<String, JsonElement>,
        out: MutableMap<String, JsonElement>,
        phone: PhoneActions,
        priority: Int,
    ) {
        val candidates = AdviceArbiter.ADVICE_FIELDS.mapNotNull { field ->
            val payload = staging[field] ?: return@mapNotNull null
            val isSimple = field == "search_hint"
            AdviceCandidate(
                field = field,
                kind = field,
                payload = payload,
                priority = priority,
                netBenefitMs = if (isSimple) 120L else 100L,
                dedupKey = "${s.packageName}/${phone.windowId()}/$field/${payload.toString().hashCode()}",
                isSimplePrimitive = isSimple,
            )
        }
        val winner = AdviceArbiter.select(candidates) ?: return
        phone.diagnostics?.mark("advice_candidates_count", candidates.size)
        emitSingle(winner, out, phone, clock.nowMs())
    }

    private fun emitSingle(
        candidate: AdviceCandidate,
        out: MutableMap<String, JsonElement>,
        phone: PhoneActions,
        now: Long,
    ) {
        if (phone.diagnostics?.enabled("plan_advice") == false && candidate.field in setOf("batch_hint","plan_hint")) {
            if (phone.diagnostics?.shadow("plan_advice") == true) phone.diagnostics?.mark("plan_shadow_fallback",candidate.field)
            return
        }
        val estimate = costs.estimate(phone.activePackage(), candidate.field)
        if (estimate != null) {
            phone.diagnostics?.mark("advice_estimated_ms", estimate)
            if (!candidate.isSimplePrimitive && estimate < 0) phone.diagnostics?.mark("advice_shadow_negative", true)
        }
        if (previousKey == candidate.dedupKey && previousPayload == candidate.payload && now - issued in 0L until COOLDOWN_MS) {
            phone.diagnostics?.mark("hint_deduplicated", true)
            return
        }
        AdviceArbiter.stripConflicting(out, candidate.field)
        out[candidate.field] = candidate.payload
        costs.issued(candidate.field, phone.diagnostics?.snapshot()?.get("hint_param_digest"))
        val ctx = gg.ogzkl.musehand.core.link.InvocationContext.current.get()
        if (ctx != null) {
            stagedKey = candidate.dedupKey
            stagedPayload = candidate.payload
            stagedAt = now
            ctx.addSafetyHook { c, _, sent -> commitDelivery(sent && c.trimReason != "hints_omitted") }
        } else {
            previousKey = candidate.dedupKey
            previousPayload = candidate.payload
            issued = now
        }
        phone.diagnostics?.mark("advice_arbitrated_kind", candidate.kind)
    }

    private companion object {
        const val COOLDOWN_MS = 12_000L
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
            put("command", "phone.run")
            put("only_if_requested", true)
            put("plan", JsonArray(labels.map { label -> buildJsonObject {
                put("action", "see")
                put("label", label)
            } }).toString())
        }
    }
}