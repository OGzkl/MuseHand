package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*

internal class PlanForm(private val phone:PhoneActions,private val clock:Clock,private val typer:TextTyper) {
    private var committed=0
    private var context:Pair<String?,Int>?=null
    fun reset() { committed=0;context=null }
    fun candidates(s:ScreenSnapshot,labels:List<String>,exact:List<ScreenItem>):List<ScreenItem> {
        if(exact.isNotEmpty() || phone.taskAdvice?.feature("stage_batch")==false) return exact
        return listOfNotNull(FormFields.resolve(s,phone.windowId(),labels))
    }
    suspend fun write(s:ScreenSnapshot,found:List<ScreenItem>,text:String,limit:Long,check:()->Unit):Boolean {
        val long=PlanChars.length(text)>PlanValidator.MAX_TYPED_LENGTH || '\n' in text
        val target=found.singleOrNull()
        if(target==null || !target.editable || target.ref==null ||
            !long && (FormFields.identify(target)==null || phone.taskAdvice?.feature("stage_batch")==false)) {
            if(long || context!=null && found.size!=1) throw PlanExecutor.Stop(RunReport.Reason.POLICY)
            return false
        }
        val window=phone.windowId()
        val key=s.packageName to window
        val touch=phone.touchEpoch()
        val started=clock.nowMs()
        fun stop():Nothing=throw PlanExecutor.Stop(RunReport.Reason.INPUT_FAILED)
        fun guard() {
            check()
            if(phone.activePackage()!=s.packageName || phone.windowId()!=window || phone.touchEpoch()!=touch ||
                context?.let { it!=key }==true) throw PlanExecutor.Stop(RunReport.Reason.POLICY)
        }
        guard()
        if(!FormFields.safe(s) || target !in FormFields.fields(s,window) || window<0 ||
            !TargetResolver.isTargetValid(target,s,phone.activePackage(),window)) throw PlanExecutor.Stop(RunReport.Reason.POLICY)
        val d=phone.diagnostics
        d?.mark("batch_role",FormFields.identify(target)?.replace(' ','_') ?: "long_field")
        val focused=phone.focusedField()
        if(focused==null || !phone.matchesFocus(target,focused)) {
            if(!phone.requestFocus(target)) {
                guard()
                phone.tap(target.centerX,target.centerY,TapKind.Single,target) ?: stop()
            }
        } else d?.mark("batch_focus_reused",true)
        val until=started+minOf(limit,900L)
        var field=phone.focusedField()
        while(field==null || !phone.matchesFocus(target,field)) {
            guard()
            val left=until-clock.nowMs()
            if(left<=0) stop()
            phone.awaitChange(clock,phone.lastEventMs(),minOf(60L,left))
            field=phone.focusedField()
        }
        guard()
        if(field.password || !phone.matchesFocus(target,field)) stop()
        // A focus change can insert a modal or replace the editor before writing.
        val fresh=phone.snapshot() ?: stop()
        guard()
        if(!FormFields.safe(fresh) || fresh.packageName!=s.packageName ||
            FormFields.fields(fresh,window).count { phone.matchesFocus(it,field) }!=1) stop()
        if(field.text==text) d?.mark("batch_skip_write",true)
        else {
            if(field.text.isNotEmpty()) { d?.mark("batch_stop","nonempty");stop() }
            if(!typer.type(field,text,TypeMethod.chain(null,phone.readiness().imeAccess)!!,true).committed) stop()
        }
        guard()
        val current=phone.focusedField() ?: stop()
        if(current.password || !phone.matchesFocus(target,current) || current.text!=text) {
            d?.mark("batch_stop","readback");stop()
        }
        context=key
        d?.mark("batch_verified_fields",++committed)
        return true
    }
}
