package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

/** Only the user's task may supply an argument. UI strings never become executable input. */
internal class BatchAdvice {
    private var query:String?=null
    private var note=false
    private var values:Pair<String,String>?=null
    private var offered=""
    private var issued=0L
    var submitted:String?=null
    private var scope=""
    private var priorRole:String?=null
    private var retryPending=false
    fun retry() { if(offered.endsWith("/same_page") || offered.endsWith("/cross_page")) { offered="";retryPending=true } }
    fun reset() { values=null;query=null;note=false;submitted=null;scope="";retryPending=false;offered="";issued=0L }
    fun goal(text:String):Boolean {
        reset()
        if(text.length>2048) return false
        val task=text
        note=Regex("笔记|备忘录|notes?",RegexOption.IGNORE_CASE).containsMatchIn(task)
        if(note && !unsafe.containsMatchIn(task)) {
            val pair=Regex("""标题[：:]\s*([^，,\n]{1,80})[，,\n]\s*正文[：:]\s*([^\r\n]{1,1800})$""").find(task)
            if(pair!=null && !task.contains('\n') && !task.contains('\r')) values=pair.groupValues[1].trim() to pair.groupValues[2]
        }
        val match=verb.find(task) ?: return false
        val tail=task.substring(match.range.last+1).trim().removePrefix("一下").trim()
        val title=tail.replaceFirst(Regex("^(?:电影|电视剧|纪录片|歌曲|小说)(?=.{2,}的(?:介绍|剧情简介)|[《“])"),"").trim()
        val value=quoted.find(title)?.groupValues?.get(1) ?: named.matchEntire(title)?.groupValues?.get(1)
        if(value!=null && !unsafe.containsMatchIn(task) && !value.contains("以及") &&
            !value.contains("然后") && !value.contains("或者") && value.none { it.code<32 })
            query=value.trim().takeIf { it.length in 2..36 && it.any(Char::isLetter) }
        return true
    }

    fun offer(s:ScreenSnapshot,state:String?,out:MutableMap<String,JsonElement>,phone:PhoneActions,
              now:Long,search:Boolean):Boolean {
        val d=phone.diagnostics
        fun skip(reason:String):Boolean { d?.mark("batch_skip",reason); return false }
        if(s.packageName==null || s.packageName!=phone.activePackage() || s.isLoading() ||
            s.incomplete || s.protectedContent || s.visualFallbackSuggested ||
            ScreenSafety.privateWindow(s.visiblePackages,s.packageName) || ScreenSafety.risky(s.items) ||
            s.items.any { it.password || it.guardedClick || it.dialogPart!=null } || SearchRegion.rating(s))
            return skip("unsafe_context")
        val window=phone.windowId()
        if(window<0) return skip("no_window")
        val current="${s.packageName}/$window"
        if(current!=scope) {
            d?.mark("batch_transition",if(scope.isEmpty()) "initial" else if(scope.substringBefore('/')==s.packageName) "window" else "app")
            scope=current;offered="";retryPending=false;priorRole=null
        }
        val roles=FormFields.roles(s,window)
        if(note && roles.isNotEmpty()) d?.mark("form_roles",roles.size)
        if(note && roles.size==1 && s.items.count { it.editable }==1) {
            val role=roles.single()
            val changed=priorRole!=null && priorRole!=role
            priorRole=role
            d?.mark("form_stage",if(changed) "switched" else role.substringAfter(' '))
            out["form_state"]=buildJsonObject {
                put("visible_field",role)
                put("verify_before_next",true)
                put("batch_when","both editable fields visible and values known")
            }
            return skip("single_field")
        }
        if(roles.size>=2 && note && s.items.none { it.editable && !it.hint && it.text.isNotBlank() }) {
            d?.mark("batch_opportunity","form")
            val fields=values
            if(fields!=null && roles==listOf("note title","note body")) {
                val fills=buildJsonArray {
                    for((label,text) in roles.zip(listOf(fields.first,fields.second))) add(buildJsonObject {
                        put("action","fill");put("label",label);put("text",text)
                    })
                }
                return recommend(fills,"form_fill","${s.packageName}/$window/form",now,out,d)
            }
            val labelKey="$current/labels"
            if(offered==labelKey && now-issued in 0..11999) { d?.mark("batch_skip","cooldown");return true }
            offered=labelKey;issued=now
            out["batch_hint"]=buildJsonObject {
                put("command","phone.run");put("only_if_requested",true)
                put("fill_labels",JsonArray(roles.map(::JsonPrimitive)))
                put("requires_known_values",true);put("actions","fill,fill");put("use_when","both values known; verify each field")
            }
            return true
        }
        if(submitted==s.packageName && search) {
            if(state!=null) out["search_submitted"]=JsonPrimitive(true)
            return skip("already_submitted")
        }
        if(submitted!=null && submitted!=s.packageName) return skip("other_app")
        if(!search || state !in setOf("entry_ready","editor_focused","editor_unfocused")) {
            if(search) d?.mark("batch_skip","unknown_page")
            return false
        }
        val bar=SearchRegion.entry(s,window) ?: return skip("no_unique_entry")
        if(bar.editable && (!bar.hint && bar.text.isNotBlank() || !SearchRegion.editor(bar,s))) return skip("nonempty_or_unknown")
        val stage=if(bar.editable) "same_page" else "cross_page"
        d?.mark("batch_opportunity",stage)
        val word=query ?: return skip("query_uncertain")
        if(s.items.any { it.editable && it!=bar }) return skip("other_editor")
        if(s.items.any { it.editable && it.password }) return skip("unsafe_argument")
        val key="${s.packageName}/$window/$stage"
        if(key==offered && now-issued in 0..11999) return skip("cooldown")
        val plan=buildJsonArray {
            add(buildJsonObject { put("action","fill");put("label","search box");put("text",word) })
            add(buildJsonObject { put("action","enter") })
            add(buildJsonObject { put("action","see");put("label",word) })
        }
        if(retryPending) { d?.mark("batch_retry",true);retryPending=false }
        return recommend(plan,"search_fill",key,now,out,d)
    }
    private fun recommend(plan:JsonArray,kind:String,key:String,now:Long,out:MutableMap<String,JsonElement>,d:InputDiagnostics?):Boolean {
        if(key==offered && now-issued in 0..11999) { d?.mark("batch_skip","cooldown");return true }
        val encoded=if(kind=="form_fill" || key.endsWith("/same_page")) buildJsonObject { put("mode","static");put("steps",plan) }.toString() else plan.toString()
        if(runCatching { parseDevicePlan(encoded) }.isFailure) { d?.mark("batch_skip","invalid");return false }
        offered=key;issued=now
        out["plan_hint"]=buildJsonObject {
            put("command","phone.run");put("only_if_requested",true);put("plan",encoded)
            put("actions",if(kind=="search_fill") "fill,enter,see" else "fill,fill")
            put("use_when","goal and values match; run once instead of separate calls")
            if(key.endsWith("/same_page")) put("separate_tap_required",false)
        }
        d?.mark("run_eligible",true)
        d?.mark("hint_kind",kind)
        d?.mark("argument_source","user_goal")
        return true
    }
    private companion object {
        val verb=Regex("搜索|搜一下|搜一搜|帮我搜|找到|帮我找|查找|查一下|search for|search|検索",RegexOption.IGNORE_CASE)
        val quoted=Regex("""^[《“"]([^》”"]{2,36})[》”"]""")
        val named=Regex("""^([\p{L}\p{N}· ]{2,36}?)(?:电影的介绍|的电影介绍|的剧情简介|的歌|这部电影|的介绍)(?:放到|写入|保存|记录|，|,|$).*""")
        val unsafe=Regex("不要|不想|别搜|密码|验证码|身份证|银行卡|不要提交|do not|don't",RegexOption.IGNORE_CASE)
    }
}
