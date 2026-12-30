package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*

/** Never infer ENTER from FILL. Carry verified focus only to the following explicit step. */
internal class PlanSearch(private val phone:PhoneActions,private val clock:Clock,private val typer:TextTyper) {
    private val flow=LocalSearch(phone,clock)
    private var pending:Pair<LocalSearch.Editor,String>?=null
    private var query:Pair<String,String>?=null
    fun reset() { query=null;clear() }
    fun clear() { pending=null }
    fun exportContext(): SearchCheckpoint? = query?.let { (pkg, word) -> SearchCheckpoint(pkg, word) }
    fun restoreContext(ctx: SearchCheckpoint?) { query = ctx?.let { it.pkg to it.query } }
    fun result(s:ScreenSnapshot,labels:List<String>):Boolean? {
        val (pkg,word)=query ?: return null
        val target = labels.singleOrNull() ?: return null
        if(target!=word && SearchEditGuard.normalizeSpaces(target)!=SearchEditGuard.normalizeSpaces(word)) return null
        if(s.visualFallbackSuggested || ScreenSafety.risky(s.items)) return false
        return s.packageName==pkg && phone.activePackage()==pkg && !s.keyboardVisible &&
            s.items.none { it.text.trim().lowercase() in setOf("搜索历史","历史","search history","最近搜索") } &&
            s.items.none { it.dialogPart!=null || it.guardedClick } && !s.isLoading() && !s.incomplete && !s.protectedContent &&
            s.items.any { n -> n.app==pkg && n.windowId==phone.windowId() && !n.editable &&
                !n.hint && !n.password && n.centerY>s.height*.14 && (n.text.equals(word,true) ||
                    n.text.startsWith("$word (",true) || n.text.startsWith("$word ·",true) || n.text.startsWith("$word（",true)) &&
                (n.clickable || n.listKey!=null || n.row!=null) && n.resourceId?.contains("hint",true)!=true }
    }
    fun eligible(labels:List<String>,s:ScreenSnapshot,found:List<ScreenItem>):Boolean {
        if(!SearchRegion.entryLabel(labels) || phone.taskAdvice?.feature("local_search")==false) return false
        val bar=SearchRegion.entry(s,phone.windowId()) ?: return false
        return found.all { it==bar || (!it.clickable && !it.editable && it.app==bar.app &&
            it.centerX in bar.left..bar.right && it.centerY in bar.top..bar.bottom) }
    }
    suspend fun fill(s:ScreenSnapshot,text:String,remaining:Long,check:()->Unit) {
        phone.diagnostics?.mark("local_flow","plan")
        val e=flow.acquire(s,remaining,check) ?: throw PlanExecutor.Stop(RunReport.Reason.INPUT_FAILED)
        check()
        if(e.field.text==text) phone.diagnostics?.mark("local_skip_write",true)
        else {
            if(e.field.text.isNotEmpty()) throw PlanExecutor.Stop(RunReport.Reason.INPUT_FAILED)
            val methods=TypeMethod.chain(null,phone.readiness().imeAccess)!!
            if(!typer.type(e.field,text,methods,false).committed) throw PlanExecutor.Stop(RunReport.Reason.INPUT_FAILED)
        }
        check()
        if(flow.confirmed(e,text)==null) throw PlanExecutor.Stop(RunReport.Reason.INPUT_FAILED)
        phone.diagnostics?.mark("local_stage","filled")
        pending=e to text
    }
    suspend fun enter(bound:Boolean=false):Boolean {
        if(bound && pending==null) return false
        val (e,text)=pending ?: return phone.enter(typer.focused() ?: throw PlanExecutor.Stop(RunReport.Reason.INPUT_FAILED))!=null
        clear()
        val field=flow.confirmed(e,text) ?: return false
        val ok=phone.enter(field)!=null
        phone.diagnostics?.mark("local_stage",if(ok) "submitted" else "submit_blocked")
        if(ok) query=e.pkg to text
        if(ok) phone.taskAdvice?.committedQuery(e.pkg,text,clock.nowMs())
        return ok
    }
}
