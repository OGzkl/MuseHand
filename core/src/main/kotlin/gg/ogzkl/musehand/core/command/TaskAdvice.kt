package gg.ogzkl.musehand.core.command
import kotlinx.serialization.json.*
import gg.ogzkl.musehand.core.plan.StructuredPlan
/** Local hints only. Never dispatch input, change the request, or promote observations to proof. */
class TaskAdvice(private val enabled: (String)->Boolean = { true }) {
    private var target = 0
    private var explicit = false
    private var rating = false
    private var writing = false
    private var stage = "opening"
    private var cmd = ""
    private var returning = false
    private var goalAt = 0L
    private var scope = ""
    private var filterTime = -1L
    private var filterScope = ""
    private var prior = emptySet<String>()
    private var gaps = 0
    private var swipes = 0
    private val seen = mutableSetOf<String>()
    private var lastHint = ""
    private var issued = 0L
    private var filters = emptySet<String>()
    private var collecting = false
    private var active = false
    private val batches=BatchAdvice()
    @Synchronized internal fun batch(s:ScreenSnapshot,state:String?,out:MutableMap<String,JsonElement>,phone:PhoneActions,now:Long):Boolean =
        active && !explicit && enabled("task_advice") && enabled("batch_hint") && enabled("stage_batch") &&
            batches.offer(s,state,out,phone,now,canPrepareSearch())
    @Synchronized internal fun retrySearch() { if(canPrepareSearch()) batches.retry() }
    private var searching=false
    private var prepared:PreparedEditor?=null
    @Synchronized internal fun takeEditor():PreparedEditor? {
        val value=prepared
        prepared=null
        return value?.takeIf { canPrepareSearch() }
    }
    private var submitted:String?=null
    private var submittedAt=0L
    private var submittedPkg:String?=null
    @Synchronized internal fun canPrepareSearch()=active && searching && !explicit &&
        enabled("task_advice") && enabled("local_search")
    @Synchronized internal fun committedQuery(pkg:String?,text:String,now:Long) {
        if(active && searching && pkg!=null && text.length in 1..128) {
            batches.submitted=pkg
            submitted=text
            submittedAt=now
            submittedPkg=pkg
        }
    }
    @Synchronized internal fun searchFeedback(s:ScreenSnapshot,phone:PhoneActions,now:Long):String? {
        if(!active || explicit || !enabled("task_advice") || s.incomplete || s.protectedContent ||
            s.items.any { it.password } || ScreenSafety.risky(s.items)) return null
        val pkg=s.packageName ?: return null
        if(SearchRegion.rating(s)) return "rating_dialog"
        if(s.items.any { it.dialogPart!=null || it.guardedClick } || ScreenSafety.privateWindow(s.visiblePackages,pkg)) return null
        if(!searching || (submittedPkg!=null && submittedPkg!=pkg)) return null
        val bar=SearchRegion.entry(s,phone.windowId())
        val input=s.items.singleOrNull { it.app==pkg && it.windowId==phone.windowId() && it.editable && it.enabled &&
            it.centerY<s.height*.25 && it==bar }
        if(now-submittedAt !in 0..30000L) submitted=null
        val query=submitted?.takeIf { submittedPkg==pkg }
        val status=when {
            input!=null && input.focused -> "editor_focused"
            input!=null -> "editor_unfocused"
            query!=null && s.items.any { it.app==pkg && it.windowId==phone.windowId() && it.centerY<s.height*.2 && !it.hint &&
                it.resourceId?.contains("hint",ignoreCase=true)!=true && it.text.trim()==query } -> "query_visible"
            query!=null -> "verify_query"
            bar!=null -> "entry_not_editor"
            else -> return null
        }
        phone.diagnostics?.mark("search_state",status)
        if(canPrepareSearch() && cmd in setOf("phone.tap","phone.screen","phone.open") && input!=null && input==bar && SearchRegion.editor(input,s) &&
            s.items.count { it.editable && it.enabled }==1 && !s.visualFallbackSuggested && !s.isLoading()) {
            prepared=PreparedEditor(input,phone,now)
            phone.diagnostics?.mark("local_prepared",if(input.focused) "focused" else "located")
        }
        if(enabled("local_search") && bar!=null && status=="entry_not_editor" && !bar.editable &&
            SearchRegion.center(s,phone.windowId(),bar.centerX,bar.centerY)==bar) {
            phone.diagnostics?.mark("local_ready",true)
            return "entry_ready"
        }
        return status
    }
    private var intent:NoteIntent?=null
    private var sourcePackage:String?=null
    private var collected=emptySet<String>()
    private val notePersistence = NotePersistence()
    private var unverifiedPlan:String? = null
    private var planTime = 0L
    internal fun adaptive() = enabled("adaptive_list")
    internal fun feature(key:String) = enabled(key)
    @Synchronized internal fun listEvidence(pkg:String,fields:List<String>,gaps:Int,uncertain:Int,d:InputDiagnostics?) {
        if (!active || !collecting || !enabled("task_advice")) return
        val titles=fields.map { CardModel.identity(it) }.filter { it.length>=4 }.distinct()
        d?.mark("list_semantic_distinct",titles.size)
        if (intent?.readOnly!=true) return
        if (pkg!=sourcePackage) collected=emptySet()
        sourcePackage=pkg
        collected=(collected+titles).take(500).toSet()
        d?.mark("list_observed_total",collected.size)
        d?.mark("list_overlap_uncertain",gaps>0 || uncertain>0)
    }
    @Synchronized internal fun note(pkg:String?, text:String, d:InputDiagnostics?,now:Long, isTitle:Boolean = false) {
        if (!active || pkg==null || !enabled("task_advice")) return
        if (!writing && !notePersistence.isNoteApp(pkg)) return
        val lines=text.take(32000).lineSequence().map { it.trim() }.filter { it.length>=6 }.take(501).toList()
        val numbered=lines.mapNotNull { Regex("""^\s*(\d{1,3})[.、)）:：\s]+(.+)""").matchEntire(it) }
        val ranks=numbered.map { it.groupValues[1].toInt() }
        d?.mark("note_numbered",ranks.size)
        d?.mark("note_count_match",target>0 && ranks==(1..target).toList() &&
            numbered.map { it.groupValues[2].trim() }.distinct().size==target)
        notePersistence.recordDraft(pkg, text, now, isTitle)
        d?.mark("note_stage", notePersistence.stage.wire)
    }

    @Synchronized internal fun noteSubmitAction(pkg:String?, label:String?, now:Long, d:InputDiagnostics?) {
        if (!active || !enabled("task_advice")) return
        notePersistence.recordSubmitAction(pkg, label, now)
        if (notePersistence.stage != NotePersistence.Stage.NONE) d?.mark("note_stage", notePersistence.stage.wire)
    }
    @Synchronized internal fun result(command:String,body:JsonObject?,pkg:String?,now:Long,d:InputDiagnostics?) {
        if (!active || !enabled("task_advice")) return
        if (command=="phone.screen" && body!=null && pkg!=null && pkg!=sourcePackage &&
            pkg in setOf("com.miui.notes","com.google.android.keep","com.huawei.notepad","com.android.notes","com.samsung.android.app.notes"))
            intent?.let { NoteEvidence.check(body,target,collected,it,d) }
        if (command=="phone.run" && body?.get("reason")==JsonPrimitive("nothingChecked")) {
            unverifiedPlan=pkg;planTime=now
        } else if(command=="phone.screen" && pkg!=null && pkg==unverifiedPlan && now-planTime in 0..30000L) {
            d?.mark("plan_followup_read",true)
        } else if(command!="phone.screen") unverifiedPlan=null
    }
    @Synchronized internal fun readback(s:ScreenSnapshot,now:Long,d:InputDiagnostics?) {
        if (!active) return
        notePersistence.observePreEditList(s)
        notePersistence.verifyScreen(s, now, d)
    }
    @Synchronized fun reset() {
        batches.reset()
        prepared=null;searching=false;submitted=null;submittedPkg=null
        intent=null;sourcePackage=null;collected=emptySet()
        notePersistence.reset();unverifiedPlan=null
        target=0; explicit=false; rating=false; writing=false; collecting=false; active=false;returning=false
        filters=emptySet(); stage="opening"; cmd=""; clearPage()
    }
    private fun clearPage() {
        filterScope="";filterTime=-1L
        scope=""; prior=emptySet(); gaps=0; swipes=0; seen.clear(); lastHint=""
    }
    @Synchronized fun goal(text:String, count:Int?, continuing:Boolean = false) {
        active=true
        prepared=null
        searching=batches.goal(text, continuing) || searching
        if (!continuing) { submitted=null;submittedPkg=null }
        goalAt=System.nanoTime()
        target=count ?: target
        NoteIntent.parse(text)?.let { intent=it }
        explicit = explicit || Regex("""滑动|滑屏|上滑|下滑|翻页|连滑|滑.{0,5}[次下屏]|swipe|scroll|スワイプ""",RegexOption.IGNORE_CASE).containsMatchIn(text)
        rating = rating || Regex("评分|高分|rating|score",RegexOption.IGNORE_CASE).containsMatchIn(text)
        collecting = collecting || target>1 || Regex("收集|采集|整理|比价|榜单|排名|collect|ranking|compare",RegexOption.IGNORE_CASE).containsMatchIn(text)
        writing = writing || Regex("记录|笔记|便签|备忘录|note",RegexOption.IGNORE_CASE).containsMatchIn(text)
        filters = filters + listOf("日本","中国","美国","韩国","英国","法国","德国","印度","加拿大","澳大利亚").filter { it in text }
    }
    @Synchronized fun begin(command:String,d:InputDiagnostics?,params:JsonObject=JsonObject(emptyMap())) {
        if (active && System.nanoTime()-goalAt > 900_000_000_000L) reset()
        cmd=command
        if(command!="phone.type" && command!="phone.screen") prepared=null
        if (!active || !enabled("task_advice")) return
        if (command in setOf("phone.open","phone.back","phone.tap","phone.home","phone.run")) clearPage()
        if (command=="phone.swipe") {
            val from=(params["from_y"] as? JsonPrimitive)?.doubleOrNull
            val to=(params["to_y"] as? JsonPrimitive)?.doubleOrNull
            val up=if (from!=null && to!=null) from<to else params["direction"]==JsonPrimitive("up")
            if (up!=returning) { prior=emptySet();swipes=0;lastHint="" }
            returning=up
        } else if (command!="phone.screen") returning=false
        stage=when {
            command=="phone.type" -> "writing"
            command=="phone.read_list" -> "collecting"
            command=="phone.open" -> "opening"
            stage=="writing" && command=="phone.screen" -> "verifying"
            command=="phone.tap" -> "navigating"
            else -> stage
        }
        d?.mark("task_stage",stage)
        d?.mark("explicit_swipe",explicit)
        d?.mark("target_items",target)
        d?.mark("destination_note",writing)
        intent?.let { d?.mark("note_intent",it.name.lowercase()) }
    }
    @Synchronized internal fun attach(s:ScreenSnapshot,out:MutableMap<String,JsonElement>,policy:OwnerPolicy,
                                       phone:PhoneActions,now:Long):Boolean {
        if (!active || !enabled("task_advice") || cmd !in setOf("phone.screen","phone.tap","phone.swipe","phone.open")) return false
        val d=phone.diagnostics
        fun skip(reason:String):Boolean {
            d?.mark("recommendation_skip",reason)
            return collecting || explicit
        }
        if (explicit && !collecting) return skip("explicit_swipes")
        if (returning && collecting) return skip("returning_to_start")
        val pkg=s.packageName ?: return skip("package")
        if (!PlanHint.safe(s,policy) || s.items.any { it.password || it.guardedClick } ||
            !pkg.matches(Regex("[A-Za-z0-9_.]+"))) return skip("unsafe_or_incomplete")
        readback(s,now,d)
        val window=phone.windowId()
        if (phone.activePackage()!=pkg || s.activeWindow!=null && s.activeWindow!=window) return skip("window_changed")
        val nodes=s.items.filter { it.app==pkg && it.windowId==window && !it.editable && it.text.isNotBlank() }
        val labels=nodes.groupingBy { it.text }.eachCount()
        if (labels["排序"]!=null && labels["高分优先"]!=null && labels.keys.count {
                it in setOf("综合排序","近期热度","首播时间","默认排序","最新","最热")
            }>=2) return skip("sort_menu_open")
        val items=if (s.activeWindow==window) s.index.listNodes.filter { it.app==pkg && it.windowId==window } else nodes.filter { it.listKey!=null }
        val paths=items.mapNotNull { it.listKey }.distinct()
        val path=paths.singleOrNull() ?: ListTarget.choose(items,s,null)
        val id="$pkg/$window/$path"
        val inherited=cmd in setOf("phone.swipe","phone.screen") && path!=null && filterScope==id &&
            now-filterTime in 0..10000L && labels["排序"]==null && labels["地区"]==null &&
            nodes.none { it.selected && it.text in setOf("综合排序","近期热度","首播时间","最新","最热") }
        val filtered=filters.all { labels[it]==1 } && (!rating ||
            listOf("高分优先","评分最高","评分从高到低","Highest rated","Top rated").any { labels[it]==1 })
        if (collecting && !filtered && !inherited) {
            if (explicit) return skip("explicit_swipes")
            stage="filtering"; d?.mark("task_stage",stage)
            // Both sides are fixed vocabulary. No arbitrary UI content becomes plan text.
            val pair=when {
                rating && labels["排序"]==1 && labels["高分优先"]==null -> "排序" to "高分优先"
                filters.size==1 && labels["地区"]==1 && labels[filters.first()]==null -> "地区" to filters.first()
                else -> null
            }
            val label=pair?.let { p -> nodes.single { it.text==p.first } }
            val parent=label?.let { n -> s.items.singleOrNull { p ->
                p.app==pkg && p.windowId==window && p.clickable && p.enabled && !p.guardedClick &&
                    !p.editable && p.height<=n.height*3 && p.width<=s.width*.65 &&
                    p.left<=n.left && p.right>=n.right && p.top<=n.top && p.bottom>=n.bottom
            } }
            if (pair!=null && label!=null && label.enabled && (label.clickable || parent!=null)) {
                d?.mark("plan_parent",!label.clickable)
                d?.mark("run_eligible",true)
                if (!enabled("batch_hint")) return skip("batch_disabled")
                if (limited("$pkg/$window/$pair",now)) return skip("deduplicated")
                val plan=JsonArray(listOf("tap" to pair.first,"see" to pair.second).map { (a,t) ->
                    buildJsonObject { put("action",a);put("label",t) }
                }).toString()
                if (runCatching { StructuredPlan.parse(plan) }.isFailure) return skip("invalid_plan")
                out["plan_hint"]=buildJsonObject {
                    put("command","phone.run");put("only_if_requested",true);put("plan",plan)
                }
                d?.mark("hint_kind","tap_check")
            }
            return if ("plan_hint" in out) true else skip(if (pair!=null) "target_not_clickable" else "filters_unconfirmed")
        }
        if (!collecting) return false
        d?.mark("container_count",paths.size)
        if (id!=scope) { clearPage();scope=id }
        if (filtered) { filterScope=id;filterTime=now } else d?.mark("filter_reused",true)
        val cards=if (path==null) nodes else items.filter { it.listKey==path }
        val merged=if (rating) emptyList() else ScreenItems.collapseRows(cards)
        val scored=if (rating) CardModel.ranked(nodes,cards) else emptyList()
        d?.mark("identity_source",if (rating) "ranked_content" else "row")
        val groups=(if (rating) scored else merged).filter { it.text.length in 6..1200 && !it.text.startsWith("svg",true) &&
            it.height>0 && it.width>0 && it.centerY in 0.0..s.height }
            .groupBy { Triple(it.role,it.resourceId,(it.centerX/32).toInt()) }
        val anchors=if (rating && (scored.size==1 || scored.size>=2 && scored.maxOf { it.centerY }-scored.minOf { it.centerY }>=s.height*.10))
            scored else groups.values.filter { group ->
            group.size>=2 && group.maxOf { it.centerY }-group.minOf { it.centerY }>=s.height*.10
        }.maxByOrNull { it.sumOf { n->n.text.length.coerceAtMost(100) } }.orEmpty()
        d?.mark("structural_fallback",path==null)
        d?.mark("visible_cards",anchors.size)
        d?.mark("row_metadata",anchors.isNotEmpty() && anchors.all { it.row!=null })
        if (anchors.isEmpty()) return skip("weak_structure")
        if (anchors.size>1 && anchors.map { it.row }.distinct().size==1 && anchors.first().row!=null)
            return skip("single_row")
        val keys=anchors.map { stableIdentity(it.text,enabled("semantic_cards")) }.filter { it.isNotBlank() }.toSet()
        if (keys.isEmpty() || keys.size!=anchors.size) return skip("ambiguous_cards")
        if (cmd=="phone.swipe" && keys!=prior) swipes++
        val overlap=prior.intersect(keys).size
        if (prior.isNotEmpty() && overlap==0) gaps++
        val added=keys.count { it !in seen }
        seen.addAll(keys.take((500-seen.size).coerceAtLeast(0)))
        prior=keys
        if (intent?.readOnly==true) { sourcePackage=pkg;collected=seen.toSet() }
        stage="collecting"
        d?.apply {
            mark("task_stage",stage);mark("observed_unique",seen.size);mark("new_items",added)
            mark("overlap_items",overlap);mark("possible_gaps",gaps);mark("changed_swipes",swipes)
            mark("container_confidence",if(path==null) "inferred" else "structural")
        }
        if (explicit) return skip("explicit_swipes")
        if (path==null || path.length>512 || !path.matches(Regex("root(/[0-9]+)*"))) return skip("no_unique_container")
        if (keys.size<2) return skip("single_card")
        if (target>0 && seen.size>=target) return skip("count_needs_verification")
        d?.mark("collection_eligible",true)
        if (!enabled("collection_hint")) return skip("collection_disabled")
        if (enabled("swipe_progress") && swipes>0) out["collection_progress"]=buildJsonObject {
            put("observed_unique",seen.size); put("new_items",added);put("coverage_verified",false)
            if (target>0) { put("target",target);put("remaining",(target-seen.size).coerceAtLeast(0)) }
        }
        if (limited("$scope/$target/"+(swipes>=2)+"/"+(gaps>0),now)) return skip("deduplicated")
        val n=if(target>0) (if (gaps>0) target else target-seen.size+keys.size).coerceIn(1,160) else 20
        val moves=((n+anchors.size-2)/(anchors.size-1)).coerceIn(1,12)
        out["collection_hint"]=buildJsonObject {
            put("command","phone.read_list");put("only_if_requested",true)
            put("verify_list_start",true)
            put("visible_unique",keys.size)
            if(target>0) put("remaining",(target-seen.size).coerceAtLeast(0))
            if (gaps>0) put("coverage_uncertain",true)
            put("reason",if (swipes>=2) "repeated_browsing" else "multi_page_collection")
            put("params",buildJsonObject {
                put("package",pkg);put("container",path);put("direction","down")
                put("max_items",n);put("max_scrolls",moves);put("timeout_ms",(2000+1500*moves).coerceAtMost(20000))
            })
        }
        d?.mark("collection_hint",true)
        return true
    }
    private fun limited(key:String,now:Long):Boolean {
        if (key==lastHint && now-issued in 0L until 12000L) return true
        lastHint=key;issued=now
        return false
    }
    internal companion object {
        // Shared with read_list diagnostics.
        fun stableIdentity(text:String,semantic:Boolean):String {
            return CardModel.identity(text,semantic)
        }
    }
}
