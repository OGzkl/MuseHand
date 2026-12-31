package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

/** Only the user's task may supply an argument. UI strings never become executable input. */
internal class BatchAdvice {
    private var query: String? = null
    private var querySource: String? = null
    private var submitAuthorized = true
    private var verifyResultRequested = true
    private var note = false
    private var values: Pair<String, String>? = null
    private val cooldowns = CooldownBook()
    var submitted: String? = null
    private var scope = ""
    private var priorRole: String? = null
    private var retryPending = false

    fun shadow(s: ScreenSnapshot, state: String?, phone: PhoneActions, now: Long, search: Boolean, swipe: Boolean, live: Boolean) {
        val trial = BatchAdvice().also {
            it.query = query; it.querySource = querySource; it.note = note; it.values = values
            it.submitAuthorized = submitAuthorized; it.verifyResultRequested = verifyResultRequested
            it.submitted = submitted; it.scope = scope; it.cooldowns.copyFrom(cooldowns)
        }
        val scratch = InputDiagnostics()
        val probe = object : PhoneActions by phone { override val diagnostics = scratch }
        val out = mutableMapOf<String, JsonElement>()
        trial.offer(s, state, out, probe, now, search, swipe, live)
        phone.diagnostics?.mark(
            "plan_shadow",
            out.keys.firstOrNull { it in AdviceArbiter.ADVICE_FIELDS } ?: scratch.snapshot()["batch_skip"] ?: "none",
        )
    }

    fun retry() {
        if (cooldowns.removeMatching { it.contains("/same_page/") || it.contains("/cross_page/") }) retryPending = true
    }

    fun clearCooldowns() = cooldowns.clear()

    fun reset() {
        values = null; query = null; querySource = null
        submitAuthorized = true; verifyResultRequested = true
        note = false; submitted = null; scope = ""; priorRole = null; retryPending = false
        cooldowns.clear()
    }

    fun currentQuery(): String? = query
    fun isSubmitAuthorized(): Boolean = submitAuthorized
    fun isVerifyResultRequested(): Boolean = verifyResultRequested

    fun goal(text: String, continuing: Boolean = false): Boolean {
        val prevSubmit = submitAuthorized
        val prevVerify = verifyResultRequested
        val isPivot = Regex("改搜|改成|换成|改为|取消|算了|不用了|重新搜|instead|cancel", RegexOption.IGNORE_CASE).containsMatchIn(text)
        if (!continuing || text.length > 2048 || hardUnsafe.containsMatchIn(text) || isPivot) reset()
        if (text.length > 2048) return false
        val task = text.trim()
        if (Regex("笔记|备忘录|notes?", RegexOption.IGNORE_CASE).containsMatchIn(task)) note = true
        if (note && !hardUnsafe.containsMatchIn(task)) {
            val pair = Regex("""标题[：:]\s*([^，,\n]{1,80})[，,\n]\s*正文[：:]\s*([^\r\n]{1,1800})$""").find(task)
            if (pair != null && !task.contains('\n') && !task.contains('\r')) values = pair.groupValues[1].trim() to pair.groupValues[2]
        }
        val forbidSubmit = SubmitGuard.isNoSubmit(task)
        val revokeSubmit = SubmitGuard.isRevokeNoSubmit(task)
        val effectiveSubmit = when {
            !continuing -> !forbidSubmit
            forbidSubmit -> false
            revokeSubmit -> true
            else -> prevSubmit
        }
        if (hardUnsafe.containsMatchIn(task)) {
            if (!continuing) { query = null; querySource = null }
            submitAuthorized = effectiveSubmit
            return false
        }
        val match = verb.find(task) ?: (if (forbidSubmit) typeVerb.find(task) else null) ?: run {
            submitAuthorized = effectiveSubmit
            if (continuing && revokeSubmit && !prevSubmit) {
                verifyResultRequested = !simpleSubmitOnly.containsMatchIn(task)
                clearCooldowns()
            } else if (forbidSubmit) {
                verifyResultRequested = false; clearCooldowns()
            } else if (continuing && isPivot) {
                verifyResultRequested = if (!submitAuthorized) false else prevVerify
            }
            return query != null
        }
        query = null; querySource = null; submitted = null; clearCooldowns(); retryPending = false
        val tail = task.substring(match.range.last + 1).trim().removePrefix("一下").removePrefix("一搜").trim()
        val title = tail.replaceFirst(Regex("^(?:电影|电视剧|纪录片|歌曲|小说)(?=.{2,}的(?:介绍|剧情简介)|[《“\"])"), "").trim()
        val objectText = title.removePrefix("联系人").trim()
        val extracted = if (Regex("[》”]\\s*(?:和|与|、|以及|或者)").containsMatchIn(objectText)) null
        else if (quoted.containsMatchIn(objectText)) extractExplicitQuery(objectText)
        else QueryBoundary.subject(objectText)?.let(::extractExplicitQuery)
        if (extracted != null) {
            query = extracted; querySource = "user_goal"; submitted = null
        }
        submitAuthorized = effectiveSubmit
        verifyResultRequested = if (!submitAuthorized) false else !simpleSubmitOnly.containsMatchIn(task)
        return true
    }

    private fun extractExplicitQuery(title: String): String? {
        if (title.isEmpty()) return null
        val fromQuote = quoted.find(title)?.groupValues?.get(1)
        val fromNamed = if (fromQuote == null) named.matchEntire(title)?.groupValues?.get(1) else null
        val fromBare = if (fromQuote == null && fromNamed == null) {
            val clipped = bareTailStop.split(title, limit = 2).first().trim()
                .trim('"', '\'', '“', '”', '《', '》', '。', '！', '？', '?', '!', ',', '，', ';', '；')
            if (clipped.isNotEmpty() && !multiTarget.containsMatchIn(clipped) &&
                !genericWord.matches(clipped) && !vagueBare.containsMatchIn(clipped)) clipped else null
        } else null
        val raw = (fromQuote ?: fromNamed ?: fromBare)?.trim() ?: return null
        if (raw.length !in 2..36 || !raw.any(Char::isLetterOrDigit) || raw.none(Char::isLetter) ||
            raw.any { it.code < 32 } || multiTarget.containsMatchIn(raw)) return null
        return raw
    }

    private val salt = java.util.UUID.randomUUID().toString()
    private fun paramDigest(value: String) = AdviceSignature.typed(value, salt).take(12)

    private fun isLiveSearchEditor(bar: ScreenItem): Boolean {
        if (!bar.editable) return false
        val id = bar.resourceId?.lowercase() ?: return false
        return "instant" in id || "live_search" in id || "auto_search" in id
    }

    fun offer(
        s: ScreenSnapshot, state: String?, out: MutableMap<String, JsonElement>, phone: PhoneActions, now: Long,
        search: Boolean, explicitSwipeRequired: Boolean = false, liveSearchVerify: Boolean = false,
        onCommit: (((Boolean) -> Unit) -> Unit)? = null,
    ): Boolean {
        val d = phone.diagnostics
        fun skip(reason: String): Boolean { d?.mark("batch_skip", reason); return false }
        if (s.packageName == null || s.packageName != phone.activePackage() || s.isLoading() ||
            s.incomplete || s.protectedContent || s.visualFallbackSuggested ||
            ScreenSafety.privateWindow(s.visiblePackages, s.packageName) || ScreenSafety.risky(s.items) ||
            s.items.any { it.password || it.guardedClick || it.dialogPart != null } || SearchRegion.rating(s))
            return skip("unsafe_context")
        val window = phone.windowId()
        if (window < 0) return skip("no_window")
        val current = "${s.packageName}/$window"
        if (current != scope) {
            d?.mark("batch_transition", if (scope.isEmpty()) "initial" else if (scope.substringBefore('/') == s.packageName) "window" else "app")
            scope = current; retryPending = false; priorRole = null
        }
        val roles = FormFields.roles(s, window)
        if (note && roles.isEmpty()) d?.mark("form_skip", "roles_unavailable")
        if (note && roles.isNotEmpty()) d?.mark("form_roles", roles.size)
        if (note && roles.size == 1 && s.items.count { it.editable } == 1) {
            val role = roles.single()
            val changed = priorRole != null && priorRole != role
            priorRole = role
            d?.mark("form_stage", if (changed) "switched" else role.substringAfter(' '))
            out["form_state"] = buildJsonObject {
                put("visible_field", role); put("verify_before_next", true)
                put("batch_when", "both editable fields visible and values known")
            }
            return skip("single_field")
        }
        if (roles.size >= 2 && note && s.items.none { it.editable && !it.hint && it.text.isNotBlank() }) {
            d?.mark("batch_opportunity", "form")
            val fields = values
            d?.mark("form_advice", if (fields == null) "roles_only" else "explicit_values")
            if (fields != null && roles == listOf("note title", "note body")) {
                val fills = buildJsonArray {
                    for ((label, text) in roles.zip(listOf(fields.first, fields.second))) add(buildJsonObject {
                        put("action", "fill"); put("label", label); put("text", text)
                    })
                }
                return recommend(fills, "form_fill", "${s.packageName}/$window/form/${paramDigest(fields.first + "|" + fields.second)}", now, out, d, onCommit = onCommit)
            }
            val labelKey = "$current/labels"
            if (cooldowns.isCoolingDown(labelKey, now)) { d?.mark("batch_skip", "cooldown"); return true }
            out["batch_hint"] = buildJsonObject {
                put("command", "phone.run"); put("only_if_requested", true)
                put("fill_labels", JsonArray(roles.map(::JsonPrimitive)))
                put("requires_known_values", true); put("actions", "fill,fill"); put("use_when", "both values known; verify each field")
            }
            cooldowns.stage(labelKey, now, onCommit)
            return true
        }
        if (note && roles.size >= 2) d?.mark("form_skip", "occupied")
        if (submitted == s.packageName && search) {
            if (state != null) out["search_submitted"] = JsonPrimitive(true)
            return skip("already_submitted")
        }
        if (submitted != null && submitted != s.packageName) return skip("other_app")
        if (!search || state !in setOf("entry_ready", "editor_focused", "editor_unfocused")) {
            if (search) d?.mark("batch_skip", "unknown_page")
            return false
        }
        val bar = SearchRegion.entry(s, window) ?: return skip("no_unique_entry")
        if (bar.editable && (!bar.hint && bar.text.isNotBlank() || !SearchRegion.editor(bar, s))) return skip("nonempty_or_unknown")
        val stage = if (bar.editable) "same_page" else "cross_page"
        d?.mark("batch_opportunity", stage)
        val word = query ?: return skip("query_uncertain")
        if (s.items.any { it.editable && it != bar }) return skip("other_editor")
        if (s.items.any { it.editable && it.password }) return skip("unsafe_argument")
        val digest = paramDigest(word)
        val useTypeHint = !submitAuthorized || !verifyResultRequested || explicitSwipeRequired
        val liveOnly = isLiveSearchEditor(bar)
        val enterFlag = submitAuthorized && !liveOnly
        val modeTag = if (useTypeHint) (if (enterFlag) "type_submit" else "type_fill") else if (liveOnly) "live_plan" else "search_plan"
        val key = "${s.packageName}/$window/$stage/$modeTag/$digest"
        if (cooldowns.isCoolingDown(key, now)) { d?.mark("batch_skip", "cooldown"); return true }
        if (retryPending) { d?.mark("batch_retry", true); retryPending = false }
        if (useTypeHint) {
            out["search_hint"] = buildJsonObject {
                put("command", "phone.type"); put("label", "search box"); put("enter", enterFlag)
                put("only_if_requested", true); put("param_digest", digest)
                put("use_when", if (!enterFlag) "fill query only without submitting" else "shortest single-step search submit")
            }
            d?.mark("hint_kind", if (!enterFlag) "search_type_only" else "search_type_submit")
            d?.mark("hint_param_digest", AdviceSignature.typed(word, "search box", enterFlag))
            d?.mark("argument_source", querySource ?: "user_goal")
            cooldowns.stage(key, now, onCommit)
            return true
        }
        if (liveOnly && !liveSearchVerify) return skip("live_verify_disabled")
        val plan = buildJsonArray {
            add(buildJsonObject { put("action", "fill"); put("label", "search box"); put("text", word) })
            if (!liveOnly) add(buildJsonObject { put("action", "enter") })
            add(buildJsonObject { put("action", "see"); put("label", word) })
        }
        return recommend(plan, if (liveOnly) "live_search_fill" else "search_fill", key, now, out, d, digest, onCommit)
    }

    private fun recommend(
        plan: JsonArray, kind: String, key: String, now: Long, out: MutableMap<String, JsonElement>,
        d: InputDiagnostics?, digest: String = "", onCommit: (((Boolean) -> Unit) -> Unit)? = null,
    ): Boolean {
        if (cooldowns.isCoolingDown(key, now)) { d?.mark("batch_skip", "cooldown"); return true }
        val samePage = key.contains("/same_page/")
        val hasTap = plan.any { (it as? JsonObject)?.get("action")?.jsonPrimitive?.contentOrNull == "tap" }
        val encoded = if (hasTap && samePage) buildJsonObject { put("mode", "static"); put("steps", plan) }.toString() else plan.toString()
        if (runCatching { parseDevicePlan(encoded) }.isFailure) { d?.mark("batch_skip", "invalid"); return false }
        val actions = when (kind) { "live_search_fill" -> "fill,see"; "search_fill" -> "fill,enter,see"; else -> "fill,fill" }
        out["plan_hint"] = buildJsonObject {
            put("command", "phone.run"); put("only_if_requested", true); put("plan", encoded)
            put("actions", actions); put("use_when", "goal and values match; run once instead of separate calls")
            if (samePage) put("separate_tap_required", false)
            if (digest.isNotEmpty()) put("param_digest", digest)
        }
        d?.mark("run_eligible", true); d?.mark("hint_kind", kind)
        AdviceSignature.plan(encoded)?.let { d?.mark("hint_param_digest", it) }
        d?.mark("argument_source", querySource ?: "user_goal")
        cooldowns.stage(key, now, onCommit)
        return true
    }

    private companion object {
        val verb = Regex("改搜|重新搜|帮我搜索|帮我找一下|搜索(?![框栏条])|搜一下|搜一搜|帮我搜|找到|帮我找|查找|查一下|search for|search|検索", RegexOption.IGNORE_CASE)
        val typeVerb = Regex("只输入|仅输入|先输入|输入|填入|填写|type|enter text", RegexOption.IGNORE_CASE)
        val simpleSubmitOnly = Regex("只搜一下即可|搜一下即可|直接提交|输入并回车|直接回车搜索|只提交|submit only|just submit", RegexOption.IGNORE_CASE)
        val vagueBare = Regex("^(?:一些|几个|几部|几条|好看的|好听的|好玩的|推荐的|热门的|附近的|最新的|便宜的|最好的|高分的|什么|哪些)")
        val quoted = Regex("""^[《“"]([^》”"]{2,36})[》”"]""")
        val named = Regex("""^([\p{L}\p{N}· ]{2,36}?)(?:电影的介绍|的电影介绍|的剧情简介|的歌|这部电影|的介绍)(?:放到|写入|保存|记录|，|,|$).*""")
        val bareTailStop = Regex("""(?:不要提交|别提交|不要搜索提交|别按回车|不按回车|不要发送|别发送|即可|就行|放到|写入|保存|记录|看看|查看|并打开|并点击|并进入|并且|并把|然后|再把|，|,|。|;|；|\s+and\s+|\s+then\s+)""", RegexOption.IGNORE_CASE)
        val multiTarget = Regex("""(?:以及|或者|还有|分别|多个|两个|顺便|\s+or\s+|、|/|&)""", RegexOption.IGNORE_CASE)
        val genericWord = Regex("""^(?:电影|视频|东西|内容|结果|信息|资料|推荐|榜单|页面|商品|价格|路线|这个|那个)$""")
        val hardUnsafe = Regex("不要搜|不想搜|别搜|别查|无需搜|不要找|别找|密码|验证码|身份证|银行卡|do not search|don't search", RegexOption.IGNORE_CASE)
    }
}
