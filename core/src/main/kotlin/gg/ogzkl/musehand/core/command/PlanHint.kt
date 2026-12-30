package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

/** Dispatcher-local suppression only. Keep all recovery and safety fields on every response. */
internal class PlanHintWindow(private val clock: Clock) {
    private var previous: Pair<String?, JsonElement>? = null
    private var issued = 0L

    fun reset() { previous = null }

    fun afterAction(s:ScreenSnapshot, out:MutableMap<String,JsonElement>, policy:OwnerPolicy, phone:PhoneActions, opened:Boolean) {
        if ("outcome" !in out) attach(s,out,policy,phone)
        else if (out["outcome"]==JsonPrimitive("verified")) {
            if(opened || phone.taskAdvice?.canPrepareSearch()==true && SearchRegion.entry(s,phone.windowId())?.editable==true) attach(s,out,policy,phone)
            else if(!policy.paused && !policy.guideOnly && !policy.blocksAny(s.visiblePackages))
                phone.taskAdvice?.batch(s,null,out,phone,clock.nowMs())
        }
    }

    fun attach(s: ScreenSnapshot, out: MutableMap<String, JsonElement>, policy: OwnerPolicy, phone: PhoneActions) {
        if(policy.paused || policy.guideOnly || policy.blocksAny(s.visiblePackages)) return
        val phase=phone.taskAdvice?.searchFeedback(s,phone,clock.nowMs())
        if(phone.taskAdvice?.batch(s,phase,out,phone,clock.nowMs())==true) {
            if(phase=="editor_focused") out["search_state"]=JsonPrimitive(phase)
            return
        }
        phase?.let { state ->
                out["search_state"]=JsonPrimitive(state)
                if(state=="entry_ready") {
                    out["search_state"]=JsonPrimitive("entry_not_editor")
                    out["search_hint"]=buildJsonObject {
                        put("command","phone.type")
                        put("label","search box")
                        put("only_if_requested",true)
                        put("requires_explicit_query",true)
                    }
                    return
                }
                if(state=="rating_dialog" || state.startsWith("editor_") || state=="verify_query") return
            }
        if (phone.taskAdvice?.attach(s,out,policy,phone,clock.nowMs()) == true) return
        if (phone.taskAdvice?.feature("batch_hint")==false) return
        PlanHint.attach(s, out, policy)
        val hint = out["plan_hint"] ?: return
        phone.diagnostics?.mark("hint_kind","known_checks")
        phone.diagnostics?.mark("run_eligible",true)
        val key = "${s.packageName}/${phone.windowId()}/${TreeSignature.structural(s)}" to hint
        val now = clock.nowMs()
        if (previous == key && now - issued in 0L until 12_000L) {
            out.remove("plan_hint")
            phone.diagnostics?.mark("hint_deduplicated", true)
        } else {
            previous = key
            issued = now
        }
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
        if (!safe(s,policy)) return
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
