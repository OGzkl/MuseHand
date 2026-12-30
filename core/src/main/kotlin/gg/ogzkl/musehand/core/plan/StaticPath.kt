package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.PilotPlan.Step

/** Per-run policy. No action is injected by a probe. */
internal class StaticPath(private val phone:PhoneActions,private val clock:Clock) {
    var active=false
    private var step=0
    private var reads=0
    private var hits=0
    private var expected:ScreenSnapshot?=null
    private var previous:ScreenSnapshot?=null
    private val d get()=phone.diagnostics
    fun start(plan:PilotPlan) {
        active=plan.mode==PilotPlan.PlanMode.STATIC
        reads=0;hits=0;expected=null;previous=null
        d?.mark("plan_applied","dynamic")
        if(!active) return
        d?.mark("static_requested",true)
        d?.mark("static_fast_steps",0)
        if(plan.steps.any { it is Step.Type }) stop("use_fill")
        if(plan.steps.withIndex().any { (i,s)->s==Step.Enter && !SearchRegion.entryLabel((plan.steps.getOrNull(i-1) as? Step.Fill)?.labels.orEmpty()) }) stop("unbound_enter")
    }
    fun before(index:Int) { step=index+1 }
    fun recordVerifiedFillFast(next:Step?) {
        if(!active || phone.strictFreshness) return
        if(next is Step.Enter || next is Step.Fill) {
            hits++
            d?.mark("static_step_$step","fill_fast")
            d?.mark("static_fast",hits)
            d?.mark("static_fast_steps",hits)
            d?.mark("plan_applied","static")
        }
    }
    fun stop(reason:String):Nothing {
        d?.mark("static_stop",reason)
        d?.mark("static_fallback",reason)
        throw PlanExecutor.Stop(RunReport.Reason.POLICY)
    }
    fun confirm(s:ScreenSnapshot,target:ScreenItem,next:Step?) {
        if(!active) return
        if(s.activeWindow!=null && s.activeWindow!=phone.windowId()) stop("window_changed")
        if(!FormFields.safe(s)) stop("unsafe_page")
        if(next is Step.See && ScreenText.exactMatches(s.evidence(),next.labels).isNotEmpty())
            stop("preexisting_assertion")
        previous?.let { old ->
            if(old.packageName!=s.packageName || old.items.any { it.centerX==target.centerX && it.centerY==target.centerY && it.text==target.text })
                stop("ambiguous_transition")
        }
        previous=null
        val e=expected ?: return
        expected=null
        if(!same(e,s) || !FormFields.safe(s)) stop("changed_after_probe")
    }
    private fun same(a:ScreenSnapshot,b:ScreenSnapshot)=a.packageName==b.packageName &&
        a.activeWindow==b.activeWindow && a.visiblePackages==b.visiblePackages && a.keyboardVisible==b.keyboardVisible &&
        a.width==b.width && a.height==b.height && a.items.map { it.copy(ref=null) }==b.items.map { it.copy(ref=null) }
    suspend fun ready(before:ScreenSnapshot,next:Step?,window:Int,start:Long,check:()->Unit,read:suspend ()->ScreenSnapshot?):Boolean {
        fun fallback(reason:String):Boolean { d?.mark("static_fallback",reason);d?.mark("static_step_$step",reason);return false }
        if(next is Step.Tap) previous=before
        val labels=when(next) {
            is Step.Tap -> next.labels
            is Step.See -> next.labels
            else -> return fallback("full_settle")
        }
        if(phone.strictFreshness || !FormFields.safe(before) || labels.size!=1 ||
            ScreenText.exactMatches(before.items,labels).isNotEmpty()) return fallback("prior_or_unsafe")
        val touch=phone.touchEpoch()
        val rotation=phone.rotation()
        suspend fun probe():ScreenSnapshot? {
            check()
            val s=read()
            d?.mark("static_reads",++reads)
            if(touch!=phone.touchEpoch()) stop("touch")
            if(s==null || !FormFields.safe(s) || window!=phone.windowId() || rotation!=phone.rotation() ||
                s.packageName!=before.packageName || s.packageName!=phone.activePackage() ||
                before.visiblePackages!=s.visiblePackages || s.keyboardVisible!=before.keyboardVisible) return null
            val n=ScreenText.exactMatches(s.items,labels).singleOrNull() ?: return null
            if(n.app!=s.packageName || n.windowId!=window || n.editable || n.hint || n.listKey!=null ||
                n.row!=null || n.scrollable || ScreenSafety.yellowAction(n)!=null) return null
            return s
        }
        val quiet=phone.speed.quietMs
        if(clock.nowMs()-start>=quiet) return fallback("already_waited")
        if(phone.lastEventMs()<=start) phone.awaitChange(clock,start,60)
        val first=probe() ?: return fallback("missing_evidence")
        val event=phone.lastEventMs()
        clock.sleep(65)
        val second=probe() ?: return fallback("unstable")
        if(!same(first,second) || phone.lastEventMs()!=event) return fallback("redraw")
        if(next is Step.Tap) expected=second
        d?.mark("static_step_$step","fast")
        d?.mark("static_ms_$step",clock.nowMs()-start)
        d?.mark("static_fast",++hits)
        d?.mark("static_fast_steps",hits)
        d?.mark("plan_applied","static")
        d?.mark("static_elapsed_ms",clock.nowMs()-start)
        return true
    }
}
