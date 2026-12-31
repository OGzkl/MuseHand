package gg.ogzkl.musehand.core.command
import kotlinx.serialization.json.*
/** Local hints only. Never dispatch input, change the request, or promote observations to proof. */
class TaskAdvice(
    private val enabled: (String) -> Boolean = { true },
    private val stageProvider: ((String) -> RolloutStage)? = null,
    private val onShadowDiff: ((capability: String, baseline: String, candidate: String) -> Unit)? = null,
) {
    constructor(enabled: (String) -> Boolean) : this(enabled, null, null)
    @Synchronized fun explicitQuery(): String? = batches.currentQuery()
    @Synchronized internal fun currentSearch(pkg: String?, now: Long) = submitted?.takeIf { searching && pkg == submittedPkg && now - submittedAt in 0..30000L }
    private var contacts = false
    @Synchronized internal fun contactSearchRequested() = contacts
    @Synchronized internal fun verifiedListScope(pkg: String, window: Int, path: String, now: Long) =
        FilterVerifier.scope(filterEvidence, filters, rating, sortEpoch, pkg, window, path, now)
    private var target = 0
    internal val pendingWrite = PendingWrite(); private val evidence = GoalEvidence()
    fun hasPendingWrites(): Boolean = pendingWrite.pendingCount() > 0
    private var swipePolicy = SwipePolicy()
    private var rating = false; private var writing = false; private var collecting = false; private var active = false; private var returning = false; private var stage = "opening"; private var cmd = ""; private var goalAt = 0L; private var scope = ""
    private var filterEvidence: FilterEvidence? = null; private var sortEpoch = 0L; private var sawDefaultFilter = false
    private var prior = emptySet<String>(); private var gaps = 0; private var swipes = 0
    private val seen = mutableSetOf<String>(); private val limitCooldowns = CooldownBook()
    private var filters = emptySet<String>()
    private val batches = BatchAdvice(); private var searching = false; private var prepared: PreparedEditor? = null
    private var submitted: String? = null; private var submittedAt = 0L; private var submittedPkg: String? = null
    private var filledText: String? = null; private var filledPkg: String? = null; private var filledWindow = -1; private var filledAt = 0L
    private var intent: NoteIntent? = null; private var sourcePackage: String? = null; private var collected = emptySet<String>()
    private val notePersistence = NotePersistence(); private var unverifiedPlan: String? = null; private var planTime = 0L
    private var goalRev = 0L; private var retryRev = 0L
    private val submitState = SubmitConstraintState()

    private fun capabilityStage(cap: String): RolloutStage =
        if (!enabled(cap)) RolloutStage.OFF else (stageProvider?.invoke(cap) ?: RolloutStage.ENABLED).let { if (it == RolloutStage.ENABLED && !enabled("apply_$cap")) RolloutStage.SHADOW_COMPARE else it }
    internal fun adaptive() = enabled("adaptive_list")
    internal fun feature(key: String) = enabled(key)
    @Synchronized internal fun isActive(): Boolean = active; @Synchronized internal fun swipePolicy(): SwipePolicy = swipePolicy
    @Synchronized internal fun filterEvidence(): FilterEvidence? = filterEvidence; @Synchronized internal fun filledQueryText(): String? = filledText
    @Synchronized internal fun goalRevision(): Long = goalRev; @Synchronized internal fun retryRevision(): Long = retryRev
    @Synchronized internal fun constraint(): SubmitConstraint = submitState.constraint
    @Synchronized internal fun bindTask(taskId: Long, turnId: Long = 0L) = submitState.bindTask(taskId, turnId)
    @Synchronized internal fun recordDeclinedAction(pkg: String?, windowId: Int, label: String, summaryDigest: String?) = submitState.declined.record(pkg, windowId, label, summaryDigest, goalRev)
    @Synchronized internal fun isActionDeclined(pkg: String?, windowId: Int, label: String, summaryDigest: String?): Boolean = active && submitState.declined.isDeclined(pkg, windowId, label, summaryDigest, goalRev)
    @Synchronized internal fun clearDeclined() = submitState.declined.clear(); @Synchronized internal fun hasFilledQueryIn(pkg: String?): Boolean = active && filledPkg != null && (pkg == null || filledPkg == pkg)
    private fun explicitSwipeLegacyBlock(): Boolean = swipePolicy.intent == SwipeIntent.REQUIRED
    private fun allowsSearchStage(): Boolean {
        if (!active || !searching || !enabled("task_advice")) return false
        return when (capabilityStage("explicit_swipe_policy")) {
            RolloutStage.ENABLED -> true
            RolloutStage.SHADOW_COMPARE -> { if (explicitSwipeLegacyBlock()) onShadowDiff?.invoke("explicit_swipe_policy", "blocked", "search_allowed"); !explicitSwipeLegacyBlock() }
            RolloutStage.OFF -> !explicitSwipeLegacyBlock()
        }
    }
    @Synchronized internal fun batch(
        s: ScreenSnapshot, state: String?, out: MutableMap<String, JsonElement>, phone: PhoneActions, now: Long,
        onCommit: (((Boolean) -> Unit) -> Unit)? = null,
    ): Boolean {
        if (!active || !enabled("task_advice") || !enabled("batch_hint") || !enabled("stage_batch")) return false
        val swipeStage = capabilityStage("explicit_swipe_policy")
        if (swipeStage != RolloutStage.ENABLED && explicitSwipeLegacyBlock()) {
            if (swipeStage == RolloutStage.SHADOW_COMPARE) onShadowDiff?.invoke("explicit_swipe_policy", "batch_blocked", "batch_allowed")
            return false
        }
        if (capabilityStage("single_advice") != RolloutStage.ENABLED || capabilityStage("plan_advice") != RolloutStage.ENABLED) {
            if (capabilityStage("single_advice") == RolloutStage.SHADOW_COMPARE && batches.currentQuery() != null) onShadowDiff?.invoke("single_advice", "suppressed", "query_available")
            if (capabilityStage("plan_advice") == RolloutStage.SHADOW_COMPARE) batches.shadow(s, state, phone, now, canPrepareSearch(), explicitSwipeLegacyBlock(), feature("live_search_verify"))
            return false
        }
        return batches.offer(s, state, out, phone, now, canPrepareSearch(), swipePolicy.intent == SwipeIntent.REQUIRED, feature("live_search_verify"), onCommit)
    }
    @Synchronized internal fun retrySearch() { if (canPrepareSearch()) { batches.retry(); retryRev++ } }
    @Synchronized internal fun takeEditor(): PreparedEditor? { val value = prepared; prepared = null; return value?.takeIf { canPrepareSearch() } }
    @Synchronized internal fun canPrepareSearch(): Boolean = allowsSearchStage() && enabled("local_search")
    @Synchronized internal fun isSubmitForbidden(pkg: String?, query: String? = null): Boolean = submitState.isSubmitForbidden(active, filledPkg, batches.currentQuery(), pkg, query)
    @Synchronized internal fun evaluateEnterSubmit(pkg: String?, windowId: Int, query: String?, field: TextField?, effect: ActionEffect): SubmitVerdict = submitState.evaluateEnter(active, goalRev, filledPkg, batches.currentQuery(), pkg, query, effect)
    @Synchronized internal fun evaluateTapSubmit(pkg: String?, windowId: Int, effect: ActionEffect, snap: ScreenSnapshot?): SubmitVerdict = submitState.evaluateTap(active, filledPkg, batches.currentQuery(), pkg, effect, snap)
    @Synchronized internal fun filledQuery(pkg: String?, text: String, window: Int, now: Long, fieldKey: String? = null) {
        if (active && pkg != null && text.length in 1..128) {
            if (searching || submitState.constraint.forbidden) { filledText = text; filledPkg = pkg; filledWindow = window; filledAt = now }
            submitState.onFilled(pkg, text, window, fieldKey)
        }
    }
    @Synchronized internal fun committedQuery(pkg: String?, text: String, now: Long) {
        if (active && searching && pkg != null && text.length in 1..128) {
            batches.submitted = pkg; submitted = text; submittedAt = now; submittedPkg = pkg; filledText = null
        }
    }
    @Synchronized internal fun recordGesture(direction: String, delivered: Boolean, d: InputDiagnostics?) { if (active) swipePolicy = swipePolicy.afterGesture(cmd, direction, delivered, d) }
    @Synchronized internal fun confirmPage(progress: Boolean, d: InputDiagnostics?) { swipePolicy = swipePolicy.confirmPage(progress, d) }
    @Synchronized internal fun recordSwipeStop(reason: String, d: InputDiagnostics? = null) { if (reason.isNotBlank()) { swipePolicy = swipePolicy.copy(stopReason = reason); d?.mark("swipe_stop_reason", reason) } }
    @Synchronized internal fun searchFeedback(s: ScreenSnapshot, phone: PhoneActions, now: Long): String? {
        if (!active || !enabled("task_advice") || s.incomplete || s.protectedContent || s.items.any { it.password } || ScreenSafety.risky(s.items)) return null
        val swipeStage = capabilityStage("explicit_swipe_policy")
        if (swipeStage != RolloutStage.ENABLED && explicitSwipeLegacyBlock()) {
            if (swipeStage == RolloutStage.SHADOW_COMPARE) onShadowDiff?.invoke("explicit_swipe_policy", "feedback_blocked", "feedback_allowed")
            return null
        }
        val pkg = s.packageName ?: return null
        if (SearchRegion.rating(s)) return "rating_dialog"
        if (s.items.any { it.dialogPart != null || it.guardedClick } || ScreenSafety.privateWindow(s.visiblePackages, pkg)) return null
        if (!searching || (submittedPkg != null && submittedPkg != pkg)) return null
        val win = phone.windowId()
        val bar = SearchRegion.entry(s, win)
        val input = s.items.singleOrNull { it.app == pkg && it.windowId == win && it.editable && it.enabled && it.centerY < s.height * .25 && it == bar }
        if (now - submittedAt !in 0..30000L) submitted = null
        if (now - filledAt !in 0..30000L) filledText = null
        val query = submitted?.takeIf { submittedPkg == pkg }
        val status = when {
            input != null && input.focused -> "editor_focused"
            input != null -> "editor_unfocused"
            query != null && s.items.any { it.app == pkg && it.windowId == win && it.centerY < s.height * .2 && !it.hint &&
                it.resourceId?.contains("hint", ignoreCase = true) != true && it.text.trim() == query } -> "query_visible"
            query != null -> "verify_query"
            bar != null -> "entry_not_editor"
            else -> return null
        }
        phone.diagnostics?.mark("search_state", status)
        if (canPrepareSearch() && cmd in setOf("phone.tap", "phone.screen", "phone.open") && input != null && input == bar && SearchRegion.editor(input, s) &&
            s.items.count { it.editable && it.enabled } == 1 && !s.visualFallbackSuggested && !s.isLoading()) {
            prepared = PreparedEditor(input, phone, now)
            phone.diagnostics?.mark("local_prepared", if (input.focused) "focused" else "located")
        }
        if (enabled("local_search") && bar != null && status == "entry_not_editor" && !bar.editable &&
            SearchRegion.center(s, win, bar.centerX, bar.centerY) == bar) {
            phone.diagnostics?.mark("local_ready", true)
            return "entry_ready"
        }
        return status
    }
    @Synchronized internal fun listEvidence(pkg: String, fields: List<String>, gaps: Int, uncertain: Int, d: InputDiagnostics?) {
        if (!active || !collecting || !enabled("task_advice")) return
        val titles = fields.map { CardModel.identity(it) }.filter { it.length >= 4 }.distinct()
        d?.mark("list_semantic_distinct", titles.size)
        if (intent?.readOnly != true) return
        if (pkg != sourcePackage) collected = emptySet()
        sourcePackage = pkg; collected = (collected + titles).take(500).toSet()
        d?.mark("list_observed_total", collected.size); d?.mark("list_overlap_uncertain", gaps > 0 || uncertain > 0)
    }
    @Synchronized internal fun note(pkg: String?, text: String, d: InputDiagnostics?, now: Long, isTitle: Boolean = false) {
        if (!active || pkg == null) return
        if (!writing && !notePersistence.isNoteApp(pkg)) return
        val lines = text.take(32000).lineSequence().map { it.trim() }.filter { it.length >= 6 }.take(501).toList()
        val numbered = lines.mapNotNull { Regex("""^\s*(\d{1,3})[.、)）:：\s]+(.+)""").matchEntire(it) }
        val ranks = numbered.map { it.groupValues[1].toInt() }
        d?.mark("note_numbered", ranks.size)
        d?.mark("note_count_match", target > 0 && ranks == (1..target).toList() && numbered.map { it.groupValues[2].trim() }.distinct().size == target)
        if (!isTitle) evidence.compare(text, d)
        notePersistence.recordDraft(pkg, text, now, isTitle); d?.mark("note_stage", notePersistence.stage.wire)
    }
    @Synchronized internal fun noteSubmitAction(pkg: String?, label: String?, now: Long, d: InputDiagnostics?) {
        if (!active) return
        notePersistence.recordSubmitAction(pkg, label, now)
        if (notePersistence.stage != NotePersistence.Stage.NONE) d?.mark("note_stage", notePersistence.stage.wire)
    }
    @Synchronized internal fun result(command: String, body: JsonObject?, pkg: String?, now: Long, d: InputDiagnostics?) {
        if (!active || !enabled("task_advice")) return
        if (command == "phone.swipe" && body != null) {
            val boundary = body["boundary_confirmed"] == JsonPrimitive(true) || body["scroll_boundary"] == JsonPrimitive(true)
            val reason = (body["reason"] as? JsonPrimitive)?.contentOrNull
            when {
                reason in setOf("human_required", "owner_declined", "unexpected_app_switch", "steering_interrupted") -> recordSwipeStop(reason!!, d)
                boundary -> recordSwipeStop("scroll_boundary", d)
            }
        }
        if (command == "phone.screen" && body != null && pkg != null && pkg != sourcePackage &&
            pkg in setOf("com.miui.notes", "com.google.android.keep", "com.huawei.notepad", "com.android.notes", "com.samsung.android.app.notes"))
            intent?.let { NoteEvidence.check(body, target, collected, it, d) }
        if (command == "phone.run" && body?.get("reason") == JsonPrimitive("nothingChecked")) {
            unverifiedPlan = pkg; planTime = now
        } else if (command == "phone.screen" && pkg != null && pkg == unverifiedPlan && now - planTime in 0..30000L) {
            d?.mark("plan_followup_read", true)
        } else if (command != "phone.screen") unverifiedPlan = null
    }
    @Synchronized internal fun readback(s: ScreenSnapshot, now: Long, d: InputDiagnostics?) {
        if (!active || s.incomplete || s.protectedContent || s.items.any { it.password || it.dialogPart != null }) return
        if (!evidence.observe(s, d)) return
        notePersistence.observePreEditList(s); notePersistence.verifyScreen(s, now, d)
    }
    @Synchronized fun reset() {
        evidence.reset(); pendingWrite.clear(); batches.reset(); contacts = false
        prepared = null; searching = false; submitted = null; submittedPkg = null
        filledText = null; filledPkg = null; filledWindow = -1; filledAt = 0L
        intent = null; sourcePackage = null; collected = emptySet(); notePersistence.reset(); unverifiedPlan = null
        target = 0; swipePolicy = SwipePolicy(); rating = false; writing = false; collecting = false; active = false; returning = false
        filters = emptySet(); stage = "opening"; cmd = ""; sortEpoch = 0L; sawDefaultFilter = false
        submitState.reset(); goalRev++; clearPage()
    }
    private fun clearPage() { filterEvidence = null; scope = ""; prior = emptySet(); gaps = 0; swipes = 0; seen.clear(); limitCooldowns.clear() }
    @Synchronized fun goal(text: String, count: Int?, continuing: Boolean = false) {
        pendingWrite.clear(); active = true; prepared = null; goalRev++
        val priorQuery = batches.currentQuery()
        searching = batches.goal(text, continuing); evidence.capture(text, batches.currentQuery())
        submitState.onGoal(text, continuing, goalRev, batches.currentQuery())
        if (!continuing || !searching || priorQuery != batches.currentQuery() || Regex("联系人|好友|群聊|电影").containsMatchIn(text)) {
            contacts = searching && Regex("联系人|好友|contacts?", RegexOption.IGNORE_CASE).containsMatchIn(text)
            submitted = null; submittedPkg = null; filledText = null; filledPkg = null; filledWindow = -1; filledAt = 0L
        }
        if (!continuing) {
            clearPage(); notePersistence.reset(); intent = null; collected = emptySet(); sourcePackage = null
            filters = emptySet(); rating = false; writing = false; collecting = false; target = 0
        }
        goalAt = System.nanoTime(); target = count ?: target
        NoteIntent.parse(text)?.let { intent = it }
        swipePolicy = SwipePolicyParser.parse(text, swipePolicy, continuing)
        rating = rating || Regex("评分|高分|rating|score", RegexOption.IGNORE_CASE).containsMatchIn(text)
        collecting = collecting || target > 1 || Regex("收集|采集|整理|比价|榜单|排名|collect|ranking|compare", RegexOption.IGNORE_CASE).containsMatchIn(text)
        writing = writing || Regex("记录|笔记|便签|备忘录|note", RegexOption.IGNORE_CASE).containsMatchIn(text)
        filters = filters + FilterVerifier.REGION_WORDS.filter { it in text } + FilterVerifier.extractCustomFilters(text)
    }
    @Synchronized fun begin(command: String, d: InputDiagnostics?, params: JsonObject = JsonObject(emptyMap())) {
        if (active && System.nanoTime() - goalAt > 900_000_000_000L) reset()
        if (swipePolicy.pendingPage) swipePolicy = swipePolicy.confirmPage(false, d)
        if (command !in setOf("phone.screen", "phone.wait")) pendingWrite.clear()
        cmd = command; evidence.publish(d, active, ::capabilityStage)
        if (command != "phone.type" && command != "phone.screen") prepared = null
        if (!active || !enabled("task_advice")) return
        if (command in setOf("phone.open", "phone.back", "phone.tap", "phone.home", "phone.run")) { sortEpoch++; clearPage() }
        if (command == "phone.swipe") {
            val from = (params["from_y"] as? JsonPrimitive)?.doubleOrNull
            val to = (params["to_y"] as? JsonPrimitive)?.doubleOrNull
            val up = if (from != null && to != null) from < to else params["direction"] == JsonPrimitive("up")
            if (up != returning) { prior = emptySet(); swipes = 0; limitCooldowns.clear() }
            returning = up; d?.mark("swipe_requested", true)
        } else if (command != "phone.screen") returning = false
        stage = when {
            command == "phone.type" -> "writing"; command == "phone.read_list" -> "collecting"
            command == "phone.open" -> "opening"; stage == "writing" && command == "phone.screen" -> "verifying"
            command == "phone.tap" -> "navigating"; else -> stage
        }
        d?.apply {
            mark("task_stage", stage); mark("explicit_swipe", swipePolicy.intent == SwipeIntent.REQUIRED)
            mark("swipe_intent", swipePolicy.intent.name.lowercase())
            swipePolicy.requestedCount?.let { mark("requested_swipes", it) }
            if (swipePolicy.executedCount > 0 || swipePolicy.requestedCount != null) mark("executed_swipes", swipePolicy.executedCount)
            swipePolicy.remainingCount?.let { mark("remaining_swipes", it) }
            swipePolicy.stopReason?.let { mark("swipe_stop_reason", it) }
            mark("target_items", target); mark("destination_note", writing)
            if (submitState.constraint.forbidden) mark("submit_constraint_rev", submitState.constraint.revision)
        }
        intent?.let { d?.mark("note_intent", it.name.lowercase()) }
    }
    @Synchronized internal fun attach(
        s: ScreenSnapshot, out: MutableMap<String, JsonElement>, policy: OwnerPolicy, phone: PhoneActions, now: Long,
        onCommit: (((Boolean) -> Unit) -> Unit)? = null,
    ): Boolean {
        if (!active || !enabled("task_advice") || cmd !in setOf("phone.screen", "phone.tap", "phone.swipe", "phone.open")) return false
        val d = phone.diagnostics; val blocksSwipe = swipePolicy.blocksAutoCollection
        fun skip(reason: String): Boolean { d?.mark("recommendation_skip", reason); return collecting || blocksSwipe }
        if (swipePolicy.intent == SwipeIntent.FORBIDDEN) return skip("swipe_forbidden")
        if (swipePolicy.intent == SwipeIntent.REQUIRED && !collecting) return skip("explicit_swipes")
        if (returning && collecting) return skip("returning_to_start")
        val pkg = s.packageName ?: return skip("package")
        if (!PlanHint.safe(s, policy) || s.items.any { it.password || it.guardedClick } || !pkg.matches(Regex("[A-Za-z0-9_.]+"))) return skip("unsafe_or_incomplete")
        val window = phone.windowId()
        if (phone.activePackage() != pkg || s.activeWindow != null && s.activeWindow != window) return skip("window_changed")
        val nodes = s.items.filter { it.app == pkg && it.windowId == window && !it.editable && it.text.isNotBlank() }
        val labels = nodes.groupingBy { it.text }.eachCount()
        if (FilterVerifier.isMenuOpen(nodes)) { filterEvidence = null; return skip("sort_menu_open") }
        val items = if (s.activeWindow == window) s.index.listNodes.filter { it.app == pkg && it.windowId == window } else nodes.filter { it.listKey != null }
        val paths = items.mapNotNull { it.listKey }.distinct(); val path = paths.singleOrNull() ?: ListTarget.choose(items, s, null)
        val id = "$pkg/$window/$path"; val needFilter = filters.isNotEmpty() || rating
        val strictEv = if (needFilter) FilterVerifier.verify(pkg, window, path, s.height, nodes, filters, rating, sortEpoch, now, sawDefaultFilter) else null
        val inherited = needFilter && strictEv == null && FilterVerifier.canInherit(filterEvidence, cmd, pkg, window, path, s.height, nodes, sortEpoch, now)
        val legacyOk = filters.all { labels[it] == 1 } && (!rating || FilterVerifier.RATING_SORT_LABELS.any { labels[it] == 1 })
        val filterOk = when (capabilityStage("filter_verify")) {
            RolloutStage.ENABLED -> !needFilter || strictEv != null || inherited
            RolloutStage.SHADOW_COMPARE -> {
                val cand = !needFilter || strictEv != null || inherited; val base = !needFilter || legacyOk || inherited
                if (cand != base) onShadowDiff?.invoke("filter_verify", base.toString(), cand.toString())
                base
            }
            RolloutStage.OFF -> !needFilter || strictEv != null || inherited
        }
        sawDefaultFilter = FilterVerifier.hasDefaultTrigger(nodes)
        if (needFilter && strictEv == null && !inherited) { filterEvidence = null; if (filterOk) return skip("filters_unconfirmed") }
        if (collecting && !filterOk) {
            if (blocksSwipe) return skip(if (swipePolicy.intent == SwipeIntent.REQUIRED) "explicit_swipes" else "swipe_ambiguous")
            stage = "filtering"; d?.mark("task_stage", stage)
            val err = FilterVerifier.offerFilterPlan(s, pkg, window, nodes, labels, rating, filters, enabled("batch_hint"),
                limited = { limitCooldowns.isCoolingDown(it, now) }, d = d, out = out, onEmit = { limitCooldowns.stage(it, now, onCommit) })
            return if (err == null && "plan_hint" in out) true else skip(err ?: "filters_unconfirmed")
        }
        if (!collecting) return false
        d?.mark("container_count", paths.size)
        if (id != scope) { clearPage(); scope = id }
        if (strictEv != null) filterEvidence = strictEv else if (inherited) d?.mark("filter_reused", true)
        val cards = if (path == null) nodes else items.filter { it.listKey == path }
        d?.mark("identity_source", if (rating) "ranked_content" else "row")
        val anchors = FilterVerifier.selectAnchors(s, nodes, cards, rating)
        d?.mark("structural_fallback", path == null); d?.mark("visible_cards", anchors.size); d?.mark("row_metadata", anchors.isNotEmpty() && anchors.all { it.row != null })
        if (anchors.isEmpty()) return skip("weak_structure")
        if (anchors.size > 1 && anchors.map { it.row }.distinct().size == 1 && anchors.first().row != null) return skip("single_row")
        val keys = anchors.map { stableIdentity(it.text, enabled("semantic_cards")) }.filter { it.isNotBlank() }.toSet()
        if (keys.isEmpty() || keys.size != anchors.size) return skip("ambiguous_cards")
        if (cmd == "phone.swipe" && keys != prior) swipes++
        val overlap = prior.intersect(keys).size; if (prior.isNotEmpty() && overlap == 0) gaps++
        val added = keys.count { it !in seen }; seen.addAll(keys.take((500 - seen.size).coerceAtLeast(0))); prior = keys
        if (intent?.readOnly == true) { sourcePackage = pkg; collected = seen.toSet() }
        stage = "collecting"
        d?.apply {
            mark("task_stage", stage); mark("observed_unique", seen.size); mark("new_items", added)
            mark("overlap_items", overlap); mark("possible_gaps", gaps); mark("changed_swipes", swipes)
            mark("container_confidence", if (path == null) "inferred" else "structural")
        }
        if (enabled("swipe_progress") && swipes > 0) out["collection_progress"] = buildJsonObject {
            put("observed_unique", seen.size); put("new_items", added); put("coverage_verified", false)
            if (target > 0) { put("target", target); put("remaining", (target - seen.size).coerceAtLeast(0)) }
        }
        if (blocksSwipe) return skip(if (swipePolicy.intent == SwipeIntent.REQUIRED) "explicit_swipes" else "swipe_ambiguous")
        if (path == null || path.length > 512 || !path.matches(Regex("root(/[0-9]+)*"))) return skip("no_unique_container")
        if (keys.size < 2) return skip("single_card")
        if (capabilityStage("unique_collection") != RolloutStage.ENABLED) {
            if (capabilityStage("unique_collection") == RolloutStage.SHADOW_COMPARE) onShadowDiff?.invoke("unique_collection", "suppressed", "eligible")
            return skip("collection_disabled")
        }
        if (target > 0 && seen.size >= target) return skip("count_needs_verification")
        d?.mark("collection_eligible", true)
        if (!enabled("collection_hint")) return skip("collection_disabled")
        val collectionKey = "$scope/$target/" + (swipes >= 2) + "/" + (gaps > 0)
        if (limitCooldowns.isCoolingDown(collectionKey, now)) return skip("deduplicated")
        val n = if (target > 0) (if (gaps > 0) target else target - seen.size + keys.size).coerceIn(1, 160) else 20
        val moves = ((n + anchors.size - 2) / (anchors.size - 1)).coerceIn(1, 12)
        out["collection_hint"] = buildJsonObject {
            put("command", "phone.read_list"); put("only_if_requested", true); put("verify_list_start", true); put("visible_unique", keys.size)
            if (target > 0) put("remaining", (target - seen.size).coerceAtLeast(0))
            if (gaps > 0) put("coverage_uncertain", true)
            put("reason", if (swipes >= 2) "repeated_browsing" else "multi_page_collection")
            put("params", buildJsonObject {
                put("package", pkg); put("container", path); put("direction", "down")
                put("max_items", n); put("max_scrolls", moves); put("timeout_ms", (2000 + 1500 * moves).coerceAtMost(20000))
            })
        }
        d?.mark("collection_hint", true); limitCooldowns.stage(collectionKey, now, onCommit)
        return true
    }
    internal companion object { fun stableIdentity(text: String, semantic: Boolean): String = CardModel.identity(text, semantic) }
}
