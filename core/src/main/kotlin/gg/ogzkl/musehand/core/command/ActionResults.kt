// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command
import gg.ogzkl.musehand.core.link.LinkResult
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
internal class ActionResults(
    private val phone: PhoneActions,
    private val clock: Clock,
    private val owner: () -> OwnerPolicy,
    private val frames: VisualFrame? = null,
    private val history: DeltaHistory? = null,
    private val onSettle: (Long) -> Unit = {},
) {
    suspend fun readable(): ScreenSnapshot? = phone.snapshot()?.let(::filtered)
    private fun filtered(value: ScreenSnapshot): ScreenSnapshot = owner().readable(value).let { snap ->
        if (snap.protectedContent || ScreenItems.protected(snap.items))
            snap.copy(items = snap.items.filter { it.password }.map {
                it.copy(text = ScreenItems.PASSWORD_TEXT, resourceId = null)
            }, protectedContent = true)
        else snap
    }
    internal fun missingLabel(s: ScreenSnapshot, original: ReadStamp?, start: Long, label: String?, candidates: List<ScreenItem>, simple: Boolean): JsonObject {
        val failure = NavigationRegion.missing(label, candidates)
        if (!simple || label == null || frames == null || "payload" in failure || original == null ||
            s.isLoading() || s.protectedContent || s.incomplete || ScreenSafety.risky(s.items) ||
            s.items.size !in 1..60 || s.keyboardVisible || s.visualFallbackSuggested || owner().guideOnly ||
            s.items.any { it.isActiveInput() || it.app != s.packageName || it.windowId != original.window ||
                ScreenSafety.yellowAction(it) != null } || ScreenSafety.privateWindow(s.visiblePackages,s.packageName) ||
            clock.nowMs()-start !in 0L..450L || original != ReadStamp.of(phone)) return failure
        val texts = ScreenItems.toJson(s.items,height=s.height,compact=true,pkg=s.packageName)
        if (texts.toString().length > 5000 || clock.nowMs()-start !in 0L..450L || original != ReadStamp.of(phone)) return failure
        val id = frames.observe(s) ?: return failure
        phone.diagnostics?.mark("recovery_screen", true)
        return fail("label not found on screen",mapOf("observation_id" to JsonPrimitive(id), "texts" to texts,
            "width" to JsonPrimitive(s.width.toInt()), "height" to JsonPrimitive(s.height.toInt()),
            "next" to JsonPrimitive("replan_from_returned_screen"), "repeat_input" to JsonPrimitive(false)))
    }
    val feedback = ActionFeedback()
    val hints = PlanHintWindow(clock)
    var messageStart = 0L
    private val dslHistory = DslHistory(clock)
    val navigation = LocalNavigation(phone)
    val regions = RegionHistory()
    private fun Expectation.accepts(s: ScreenSnapshot) =
        s.packageName==phone.activePackage() && (pkg==null || pkg==s.packageName) && control?.matches(s)!=false &&
        (text==null || ScreenText.exactMatches(s.evidence(s.packageName,phone.windowId()),listOf(text)).isNotEmpty()) &&
        (gone==null || s.canVerifyGone(phone) && ScreenText.exactMatches(s.items,listOf(gone)).isEmpty())
    var compiled: PreparedExpectation? = null
    var foldCache: ScreenText.FoldCache? = null
    var response = Params(JsonObject(emptyMap()))
    fun clearDsl() = dslHistory.clear()
    fun attachDsl(snap: ScreenSnapshot, out: MutableMap<String, JsonElement>, p: Params) {
        val refs = ScreenDsl.attach(snap, out, p.string("prefer")?.take(100),
            p.int("row_limit") ?: ScreenItems.MAX_ITEMS)
        frames?.bind(refs)
        out["compact"] = JsonPrimitive(true)
        snap.packageName?.let { out["package"] = JsonPrimitive(it) }
    }
    fun finishDsl(p: Params, state: VisualFrame.State?, out: MutableMap<String, JsonElement>) {
        history?.clear()
        if (state != null && frames != null && frames.valid(state)) dslHistory.update(p, frames.key(state), out)
        else clearDsl()
    }
    data class Signature(val tree: Int, val state: VisualFrame.State?, val anchors:List<Movement.Anchor> = emptyList())
    fun signatureOf(snap: ScreenSnapshot): Signature {
        val state = frames?.state(snap)
        return Signature(state?.tree ?: TreeSignature.of(snap), state)
    }
    suspend fun signature() = frames?.cachedSignature()?.let { Signature(it.tree, it) } ?: readable()?.let(::signatureOf)
    suspend fun signatureWithAnchors(): Signature? =
        frames?.cachedSignatureWithAnchors()?.let { (state, anchors) -> Signature(state.tree, state, anchors) }
            ?: readable()?.let { signatureOf(it).copy(anchors = Movement.anchors(it)) }
    fun attachToasts(snap: ScreenSnapshot, out: MutableMap<String, JsonElement>, action: Boolean = false) {
        val pkg = snap.packageName ?: return
        val policy = owner()
        if (snap.protectedContent || snap.incomplete || policy.paused || policy.blocksAny(snap.visiblePackages) ||
            pkg in policy.blockedPackages || ScreenSafety.privateWindow(snap.visiblePackages, pkg) ||
            ScreenSafety.risky(snap.items) || phone.activePackage() != pkg) return
        if (action) {
            val fresh = phone.messagesAfter(pkg, messageStart)
            if (fresh.isNotEmpty()) out["new_toasts"] = kotlinx.serialization.json.JsonArray(fresh.map(::JsonPrimitive))
        }
        val messages = phone.transientMessages(pkg)
        if (messages.isNotEmpty()) out["toasts"] = kotlinx.serialization.json.JsonArray(messages.map(::JsonPrimitive))
    }
    suspend fun finish(
        startMs: Long,
        before: Signature?,
        fields: Map<String, JsonElement> = emptyMap(),
        fixedMs: Long? = null,
        verified: Boolean = false,
        error: String? = null,
        expect: Expectation? = null,
        scrollDirection: String? = null,
        skipSettle: Boolean = false,
        target: ScreenItem? = null,
        proof: ObservedSnapshot? = null, checks: List<String> = emptyList(),
        deferPackage: String? = null, onNavigation: ((ScreenSnapshot?) -> String?)? = null,
        initialSnap: ScreenSnapshot? = null, initialEventAt: Long = 0L,
    ): JsonObject {
        val payload = LinkedHashMap(fields)
        val settleStart = clock.nowMs()
        var settled: Boolean; var unstableReason: String? = null
        var snap: ScreenSnapshot?
        if (expect != null && !expect.isEmpty() && error == null) {
            val outcome = awaitExpectation(expect)
            payload["expect_matched"] = JsonPrimitive(outcome.matched)
            if (outcome.matched) {
                val fastReceipt = response.string("receipt") == "auto" && outcome.snapshot != null &&
                    !outcome.snapshot.isLoading() && phone.activePackage() == outcome.snapshot.packageName &&
                    phone.lastEventMs() <= outcome.atMs
                if (fastReceipt) {
                    settled = true
                    snap = outcome.snapshot
                } else {
                    var probe: ObservedSnapshot? = null
                    settled = Settle.waitForQuiet(phone, clock, startMs, verified = true,
                        onObserved = { probe = it },
                        expectedNavigation = expect.text?.takeIf { expect.control == null && expect.gone == null })
                    snap = probe?.takeIf { it.isReusable(phone, clock.nowMs()) }?.snap?.let(::filtered)
                        ?: outcome.snapshot?.takeIf { phone.activePackage() == it.packageName && phone.lastEventMs() <= outcome.atMs }
                        ?: readable()
                }
            } else {
                settled = clock.nowMs() - phone.lastEventMs() >= phone.speed.quietMs
                snap = outcome.snapshot?.takeIf { it.packageName == phone.activePackage() &&
                    phone.lastEventMs() <= outcome.atMs } ?: readable()
            }
        } else if (error != null && proof != null && proof.isReusable(phone,clock.nowMs())) {
            snap = filtered(proof.snap)
            settled = true
            payload["stable_read_reused"] = JsonPrimitive(true)
        } else if (error == null && fixedMs == null && initialSnap != null &&
            initialSnap.packageName == phone.activePackage() && phone.lastEventMs() == initialEventAt &&
            !initialSnap.incomplete && !initialSnap.protectedContent && !initialSnap.isLoading()
        ) {
            settled = true; snap = filtered(initialSnap)
            payload["stable_read_reused"] = JsonPrimitive(true); phone.diagnostics?.mark("launch_sample_reused", true)
        } else if (skipSettle && error == null) {
            settled = true; snap = proof?.takeIf { it.isReusable(phone, clock.nowMs()) }?.snap?.let(::filtered) ?: readable()
        } else {
            var stable: ScreenSnapshot? = null
            settled = if (fixedMs != null) { clock.sleep(fixedMs); clock.nowMs() - phone.lastEventMs() >= Settle.QUIET_MS }
            else Settle.waitForQuiet(phone, clock, startMs, verified, before?.state?.structural,
                scroll = scrollDirection != null, launching = fields.containsKey("opened")) { stable = it }
            val readT0 = clock.nowMs()
            snap = stable?.let(::filtered) ?: readable().also { phone.diagnostics?.mark("result_read_ms", (clock.nowMs() - readT0).coerceAtLeast(0L)) }
            if (stable != null) payload["stable_read_reused"] = JsonPrimitive(true)
        }
        // A quiet skeleton is not ready. Await a single change, within the original cap.
        val splash = phone.diagnostics?.enabled("content_wait") != false && (deferPackage != null || fields.containsKey("tapped_x")) && ContentReadiness.pending(snap, deferPackage != null)
        if (expect == null && fixedMs == null && error == null && (snap?.isLoading() == true || splash)) {
            val left = minOf(startMs + Settle.CAP_MS, phone.diagnostics?.responseDeadline ?: Long.MAX_VALUE) - clock.nowMs()
            val seen = phone.lastEventMs()
            if (left > 0) phone.awaitChange(clock, seen, minOf(left, if (splash) ContentReadiness.budget(phone) else phone.speed.firstMs))
            if (phone.lastEventMs() != seen || splash && left > 0 && (fields.containsKey("tapped_x") || snap?.items?.isNotEmpty() == true)) {
                if (splash) phone.diagnostics?.mark("launch_refresh",true)
                var finalProbe: ObservedSnapshot? = null
                settled = Settle.waitForQuiet(phone, clock, startMs, verified = true, onObserved = { finalProbe = it })
                payload.remove("stable_read_reused")
                snap = finalProbe?.takeIf { it.isReusable(phone,clock.nowMs()) }?.snap?.let(::filtered)?.also {
                    payload["stable_read_reused"] = JsonPrimitive(true)
                } ?: readable()
            }
            if (snap?.isLoading() == true) { settled = false; unstableReason = if (splash) "splash" else "loading" }
        } else if (!settled) unstableReason = "timeout"
        if (deferPackage != null && expect == null && settled && snap != null && error == null) {
            val deferred = PopupPolicy.afterLaunch(phone, clock, deferPackage, snap) {
                owner().let { it.deferUpdates && !it.paused && !it.guideOnly && !it.blocksAny(phone.visiblePackages() + deferPackage) }
            }
            if (deferred != null) {
                if (phone.activePackage() != deferPackage) return fail("foreground changed after launch")
                snap = deferred.snapshot?.let(::filtered); settled = deferred.verified
                if (!settled) unstableReason = "popup"; payload.remove("stable_read_reused")
            }
        }
        if(expect==null && fixedMs==null && error==null && !skipSettle && snap!=null) searchProbe(phone,clock,startMs,snap,target,deferPackage,owner,::readable)?.let { probe ->
            snap = probe.snap; settled = ActionRecovery.resolveSettledAfterProbe(settled, unstableReason, probe, probe.ownerTouched, phone.diagnostics); payload.remove("stable_read_reused")
        }
        if (expect?.gone != null && (snap == null || !expect.accepts(snap) ||
            (expect.pkg == null && before?.state != null && before.state.pkg != snap.packageName)))
            payload["expect_matched"] = JsonPrimitive(false)
        if (expect?.text != null && snap != null && !expect.accepts(snap))
            payload["expect_matched"] = JsonPrimitive(false)
        if (expect?.control!=null && (snap==null || !settled || !expect.accepts(snap)))
            payload["expect_matched"]=JsonPrimitive(false)
        onSettle((clock.nowMs() - settleStart).coerceAtLeast(0))
        val selection = onNavigation?.invoke(snap.takeIf { settled })
        val dsl = response.string("format") == "dsl" && snap != null && frames != null && !snap.protectedContent
        val texts = if (!dsl) {
            clearDsl()
            val rows = ScreenItems.collapseRows(snap?.items.orEmpty())
            ScreenItems.toJson(rows, height = snap?.height ?: 0.0, compact = true, pkg = snap?.packageName, collapsed = true, diagnostics = phone.diagnostics).also {
                payload["texts"] = it
                if (snap != null && (snap.incomplete || it.size < rows.size || rows.any { row -> row.textClipped })) payload["truncated"] = JsonPrimitive(true)
            }
        } else null
        payload["settled"] = JsonPrimitive(settled)
        if (before != null && snap != null) payload["screen_changed"] = JsonPrimitive(TreeSignature.of(snap) != before.tree)
        if (snap?.keyboardVisible == true) payload["keyboard_visible"] = JsonPrimitive(true)
        val state = snap?.let { frames?.state(it) }
        val loading = ContentReadiness.diagnose(snap, target, phone, deferPackage != null)
        if (loading) { settled = false; payload["settled"] = JsonPrimitive(false); payload["page_state"] = JsonPrimitive("loading") }
        val boundary = scrollDirection != null && state != null && before?.state?.sameStructure(state) == true &&
            settled && !loading && phone.scrollEvidence()?.let {
                it.time > startMs && it.window == state.window && it.pkg == state.pkg && it.maxY > 0 &&
                    ((scrollDirection == "down" && it.y == it.maxY) || (scrollDirection == "up" && it.y == 0))
            } == true
        navigation.learn(response,before?.state,state,snap,
            settled && error==null && snap!=null && expect?.accepts(snap)==true && payload["expect_matched"]==JsonPrimitive(true) &&
                payload["confirmed_pointer"]==JsonPrimitive(true),payload)
        PageIntentResolver.annotate(phone,snap,payload,settled)
        if (scrollDirection!=null) {
            val progress = settled && snap != null && state != null && before?.state?.pkg == state.pkg &&
                before.state.window == state.window && Movement.advanced(before.anchors, snap, scrollDirection, startMs, phone)
            phone.taskAdvice?.confirmPage(progress, phone.diagnostics)
            val evidence=phone.scrollEvidence()
            if (evidence != null && state != null && evidence.time > startMs && evidence.pkg == state.pkg && evidence.window == state.window)
                evidence.record(phone.diagnostics)
            val effect=when {
                boundary -> "boundary"
                !settled || snap==null || snap.incomplete || state==null -> "unknown"
                evidence!=null && evidence.time>startMs && evidence.pkg==state.pkg && evidence.window==state.window -> "scroll_event"
                before?.state?.sameStructure(state)==false -> "structure_changed"
                else -> "no_change"
            }
            phone.diagnostics?.mark("scroll_effect",effect); if (boundary) phone.taskAdvice?.recordSwipeStop("scroll_boundary", phone.diagnostics)
        }
        feedback.record(before?.state, state, payload, error != null, loading, boundary, phone::homePackages, expect?.pkg)
        val tapVia = (fields["via"] as? JsonPrimitive)?.content
        val learnable = phone.diagnostics?.snapshot()?.get("expand_effect") != "folded" && selection != "different" && target != null && !target.guardedClick && ScreenSafety.yellowAction(target) == null
        if (error == null && tapVia != null && settled && !loading && before?.state != null && !feedback.wasSubmit() && learnable) {
            val eff = (payload["effect"] as? JsonPrimitive)?.content
            val report = when (eff) {
                "no_observed_change" -> false
                "page_changed", "expect_matched", "input_committed" -> true
                else -> null
            }
            if (report != null) {
                if (target.resourceId != null || target.within != null) {
                    phone.recordTapOutcome(before.state.pkg, target.role, tapVia, report, target.resourceId, target.within)
                } else {
                    phone.recordTapOutcome(before.state.pkg, target.role, tapVia, report)
                }
            }
        }
        if (selection == "different" || payload["expect_matched"] == JsonPrimitive(false) || "loop_warning" in payload) {
            payload["next"] = JsonPrimitive(when {
                payload["next"] == JsonPrimitive("verify_only_do_not_resubmit") || payload["committed"] == JsonPrimitive(true) -> "verify_only_do_not_resubmit"
                loading -> "wait_for_content"
                snap == null || snap.incomplete -> "observe_again"
                snap.visualFallbackSuggested || snap.items.isEmpty() -> "inspect_with_local_ocr"
                else -> "replan_from_returned_screen"
            })
        }
        if (snap != null && frames != null) {
            attachToasts(snap, payload, action = true)
            val obsId = if (state != null) frames.observe(snap) else null
            if (obsId != null) { payload["observation_id"] = JsonPrimitive(obsId); if (settled && !loading && !snap.incomplete && !snap.protectedContent) phone.diagnostics?.mark("action_screen_reusable", true) }
            if (dsl) {
                payload["tree_complete"] = JsonPrimitive(!snap.incomplete)
                attachDsl(snap, payload, response)
                frames.attachFocus(snap, payload)
                finishDsl(response, state, payload)
            } else if (obsId != null && texts != null) {
                frames.attachFocus(snap, payload)
                history?.record(frames.key(state), obsId, texts)
            } else history?.clear()
        }
        if (proof != null && snap != null && settled && error == null && !loading && state != null &&
            frames?.valid(state) == true && proof.isReusable(phone,clock.nowMs()) &&
            CommerceEvidence.compact(snap,proof.windowAfter,checks,payload)) {
            frames.clear()
            history?.clear()
        }
        if (response.string("receipt")=="auto" && !dsl && error==null && settled && !loading &&
            snap!=null && !snap.incomplete && payload["expect_matched"]==JsonPrimitive(true) &&
            !snap.protectedContent && state!=null && frames?.valid(state)==true &&
            expect!=null && expect.accepts(snap)) {
            payload.keys.removeAll(setOf("texts","observation_id","truncated","focused_ref"))
            payload["receipt"]=JsonPrimitive("verified")
            frames.clear()
            history?.clear()
        }
        if (error == null && settled && snap != null && state != null && frames?.valid(state, true) == true &&
            "receipt" !in payload && "next" !in payload) hints.afterAction(snap,payload,owner(),phone,"opened" in fields)
        if (error == null && !loading && snap != null && !owner().deferUpdates &&
            ("opened" in fields || checks.isNotEmpty()) && CommerceEvidence.state(snap,phone.windowId()) == "readable")
            phone.diagnostics?.mark("passive_check",true)
        val body = JsonObject(payload)
        return if (error == null) LinkResult.ok(body) else LinkResult.error(error, body)
    }
    private data class ExpectOutcome(val matched: Boolean, val snapshot: ScreenSnapshot?, val atMs: Long)
    private suspend fun awaitExpectation(expect: Expectation): ExpectOutcome {
        val until = clock.nowMs() + expect.timeoutMs
        var lastSnap: ScreenSnapshot? = null
        var readAt = Long.MIN_VALUE
        while (true) {
            val policy = owner()
            if (policy.paused || !phone.readiness().accessibility || policy.blocksAny(phone.visiblePackages())) {
                return ExpectOutcome(false, lastSnap, readAt)
            }
            val pkgOk = expect.pkg == null || phone.activePackage() == expect.pkg ||
                (expect.control == null && expect.text == null && expect.gone == null && phone.foregroundMatches(expect.pkg))
            if (pkgOk) {
                readAt = clock.nowMs()
                if (expect.control == null && expect.text == null && expect.gone == null) {
                    val s = readable()
                    return ExpectOutcome(true, s, readAt)
                }
                val s = readable()
                lastSnap = s
                if (s != null && !s.incomplete && s.packageName == phone.activePackage() &&
                    (expect.gone == null || s.canVerifyGone(phone))) {
                    val items = s.evidence(s.packageName, phone.windowId())
                    val prepared = if (expect.control == null) compiled?.check(expect, items) { foldCache?.fold(it) ?: ScreenText.fold(it) } else null
                    if (prepared == true) return ExpectOutcome(true,s,readAt)
                    if (prepared == null) {
                        val fc = foldCache
                        val textOk = expect.text == null || (fc?.exactMatches(items, listOf(expect.text)) ?: ScreenText.exactMatches(items, listOf(expect.text))).isNotEmpty()
                        val goneOk = expect.gone == null || (fc?.exactMatches(items, listOf(expect.gone)) ?: ScreenText.exactMatches(items, listOf(expect.gone))).isEmpty()
                        if (textOk && goneOk && expect.control?.matches(s) != false) return ExpectOutcome(true, s, readAt)
                    }
                }
            }
            val left = until - clock.nowMs()
            if (left <= 0) return ExpectOutcome(false, lastSnap, readAt)
            val seen = phone.lastEventMs()
            phone.awaitChange(clock, seen, minOf(100L, left))
        }
    }
    companion object {
        fun fail(message: String, payload: Map<String, JsonElement>? = null): JsonObject =
            LinkResult.error(message, payload?.let(::JsonObject))
    }
}
