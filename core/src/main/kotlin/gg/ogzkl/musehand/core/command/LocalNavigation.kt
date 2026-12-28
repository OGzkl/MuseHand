package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*
import gg.ogzkl.musehand.core.link.LinkResult

/** Only suggest previously verified resource IDs. Never replay a tap. */
internal class LocalNavigation(private val phone:PhoneActions) {
    private data class Edge(val from:Int,val id:String,val to:Int)
    private val edges=linkedMapOf<Edge,Int>()
    private val pageLabels=linkedMapOf<Int,Set<String>>()
    private var scope:Pair<String,Long>?=null
    private val safeId=Regex("""com\.android\.settings:id/[A-Za-z0-9_]{1,80}""")
    fun clear() { scope=null; edges.clear(); pageLabels.clear() }

    private fun rememberLabels(pageKey: Int, s: ScreenSnapshot) {
        val labels = s.items.asSequence()
            .filter { !it.password && !it.editable && it.text.isNotBlank() && it.top <= s.height * 0.35 }
            .map { ScreenText.fold(it.text) }
            .filter { it.isNotEmpty() && it.length <= 48 }
            .take(8)
            .toSet()
        if (labels.isNotEmpty()) {
            pageLabels[pageKey] = labels
            if (pageLabels.size > 64) pageLabels.remove(pageLabels.keys.first())
        }
    }

    private fun resolveGoal(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        raw.toIntOrNull()?.let { return it }
        val folded = ScreenText.fold(raw)
        if (folded.isEmpty()) return null
        val knownTargets = edges.keys.mapTo(HashSet()) { it.to }
        return pageLabels.entries.singleOrNull { (page, labels) ->
            page in knownTargets && folded in labels
        }?.key
    }

    private fun valid(state:VisualFrame.State?, s:ScreenSnapshot?):Boolean {
        if (state==null || s==null || s.incomplete || state.keyboard || s.protectedContent ||
            s.isLoading() || ScreenSafety.risky(s.items) || ScreenSafety.privateWindow(s.visiblePackages,state.pkg)) return false
        val version=phone.packageVersion(state.pkg) ?: run { clear(); return false }
        val key=state.pkg to version
        if (scope!=key) {
            clear()
            scope=key
            if (state.pkg=="com.android.settings") {
                phone.navigationMemory(version)?.lines()?.take(96)?.forEach { line ->
                    val p=line.split('|')
                    if (p.size==4 && safeId.matches(p[1])) {
                        val from=p[0].toIntOrNull() ?: return@forEach
                        val to=p[2].toIntOrNull() ?: return@forEach
                        val n=p[3].toIntOrNull()?.takeIf { it>=2 } ?: return@forEach
                        edges[Edge(from,p[1],to)]=n
                    }
                }
            }
        }
        return true
    }
    fun learn(p:Params, before:VisualFrame.State?, after:VisualFrame.State?, s:ScreenSnapshot?,
              verified:Boolean, out:MutableMap<String,JsonElement>) {
        if (p.flag("navigation")!=true || before==null || after==null || before.pkg!=after.pkg ||
            before.keyboard || before.generation!=after.generation || !valid(after,s)) return
        val id=p.string("resource_id")?.let { if (it.startsWith("id/")) "${before.pkg}:$it" else it }?.takeIf { it.startsWith(before.pkg+":id/") && it.length<=120 } ?: return
        val edge=Edge(before.structural,id,after.structural)
        val ok=verified && edge.from!=edge.to
        edges.keys.removeAll { it.from==edge.from && it.id==id && (!ok || it.to!=edge.to) }
        if (ok) {
            edges[edge]=(edges[edge] ?: 0)+1
            if (s != null) rememberLabels(after.structural, s)
        }
        if (edges.size>96) edges.remove(edges.keys.first())
        if (after.pkg=="com.android.settings") scope?.second?.let { version ->
            val stable=edges.filter { (k,n) -> n>=2 && safeId.matches(k.id) }
            phone.navigationMemory(version,stable.entries.joinToString("\n") { (e,n) -> "${e.from}|${e.id}|${e.to}|$n" })
        }
        out["navigation_verified"]=JsonPrimitive(ok)
    }

    fun suggest(p:Params, state:VisualFrame.State?, s:ScreenSnapshot,out:MutableMap<String,JsonElement>) {
        if (p.flag("navigation")!=true || state==null || !valid(state,s)) return
        rememberLabels(state.structural, s)
        out["page_key"]=JsonPrimitive(state.structural.toString())
        val goal=resolveGoal(p.string("destination") ?: p.string("target")) ?: return
        val queue=ArrayDeque<Pair<Int,List<Edge>>>()
        val seen=mutableSetOf(state.structural)
        queue.add(state.structural to emptyList())
        while (queue.isNotEmpty()) {
            val (page,path)=queue.removeFirst()
            if (page==goal) {
                val first=path.firstOrNull() ?: return
                out["next_resource_id"]=JsonPrimitive(first.id)
                out["remaining_steps"]=JsonPrimitive(path.size)
                out["verified_samples"]=JsonPrimitive(edges.getValue(first))
                return
            }
            for (edge in edges.keys) {
                if (edge.from!=page || edge.to in seen) continue
                if (path.isEmpty() && s.items.singleOrNull { it.resourceId==edge.id && it.app==state.pkg &&
                    it.windowId==state.window && it.clickable && it.enabled && !it.password && !it.editable }==null) continue
                seen.add(edge.to)
                queue.add(edge.to to (path+edge))
            }
        }
    }
}

internal class RegionHistory {
    private data class Box(val x:Double,val y:Double,val r:Double,val b:Double,val fingerprint:Int)
    private var previous=emptySet<Box>()
    private var scope=""
    private var time=0L
    fun clear() { scope=""; previous=emptySet() }
    fun update(key:String,s:ScreenSnapshot,now:Long):String? {
        if (key.isEmpty() || s.incomplete || s.protectedContent || s.keyboardVisible || s.isLoading() ||
            s.items.size !in 1..400 || s.visualFallbackSuggested || ScreenSafety.risky(s.items) ||
            ScreenSafety.privateWindow(s.visiblePackages,s.packageName)) { clear(); return null }
        val boxes=s.items.map { Box(it.left,it.top,it.right,it.bottom,
            listOf(it.text,it.checked,it.selected,it.description,it.resourceId).hashCode()) }.toSet()
        val old=previous
        val valid=scope==key && now-time in 0..5000
        previous=boxes; scope=key; time=now
        if (!valid) return null
        val changed=(old-boxes)+(boxes-old)
        if (changed.isEmpty()) return null
        val l=(changed.minOf { it.x }-32).coerceAtLeast(0.0)
        val t=(changed.minOf { it.y }-32).coerceAtLeast(0.0)
        val r=(changed.maxOf { it.r }+32).coerceAtMost(s.width)
        val b=(changed.maxOf { it.b }+32).coerceAtMost(s.height)
        if ((r-l)*(b-t)>s.width*s.height*.6) return null
        return listOf(l/s.width,t/s.height,r/s.width,b/s.height).joinToString(",")
            .takeIf { OcrRegion.parse(it,s.width.toInt(),s.height.toInt())!=null }
    }
}
