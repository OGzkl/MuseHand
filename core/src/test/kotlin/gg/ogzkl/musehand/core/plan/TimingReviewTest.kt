package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class TimingReviewTest {
    @Test fun repeatModesAndCheckFastPath() = runTest {
        val clock=FakeClock()
        val base=FakePhone(clock)
        val d=InputDiagnostics()
        val h=object:PhoneActions by base { override val diagnostics=d }
        val executor=PlanExecutor(h,clock)
        val times=mutableListOf<Long>()
        repeat(10) { for(mode in listOf(" STATIC","")) {
            val start=clock.now
            d.reset()
            base.show("Open" to (80.0 to 80.0))
            base.onTap={_,_->clock.now+=10
                base.items=mutableListOf(ScreenItem("Details",10.0,110.0,140.0,150.0,app=base.pkg,windowId=1))
                base.changed()
            }
            val r=executor.run(PlanText.parse("ADVPILOT 1$mode;TAP Open;SEE Details;END"),60000)
            check(r.reason==RunReport.Reason.OK)
            check((d.snapshot()["static_fast"]=="1")==mode.isNotEmpty())
            times.add(clock.now-start)
        } }
        check(times.chunked(2).all { it.first()<it.last() })
        println("virtual_ms static,dynamic=$times")
    }
    @Test fun noPreexistingProofOrUnboundSubmit()=runTest {
        val clock=FakeClock()
        val base=FakePhone(clock)
        base.show("Open" to (80.0 to 80.0),"Details" to (80.0 to 150.0))
        for(step in listOf("TAP Open;SEE Details","TAP Open;ENTER")) {
            val r=PlanExecutor(base,clock).run(PlanText.parse("ADVPILOT 1 STATIC;$step;END"),60000)
            check(r.reason==RunReport.Reason.POLICY && base.taps.isEmpty() && base.enterSent==0)
        }
    }
    @Test fun metadata() {
        val raw="""[{"mode":"static"},{"action":"tap","label":"A"},{"action":"see","label":"B"}]"""
        val d=InputDiagnostics()
        PlanAudit.record(raw,d)
        check(d.snapshot()["requested_action_0"]=="tap")
        check(d.snapshot()["requested_action_1"]=="see")
        check(runCatching { StructuredPlan.parse("""{"mode":"dynamic","steps":$raw}""") }.isFailure)
        check(runCatching { StructuredPlan.parse("""[{"mode":"static"},{"action":"see"}]""") }.exceptionOrNull()?.message=="step 1: missing label")
    }
    @Test fun delayedFocusAndNavigation() = runTest {
        for (suffix in listOf("", " STATIC")) for (kind in listOf("TAP Next","TYPE sample")) {
            val proof=if(kind.startsWith("TAP")) "Chosen" else "Details"
            val plan = PlanText.parse("ADVPILOT 1$suffix;TAP Open;$kind;SEE $proof;END")
            val clock = FakeClock()
            val base = FakePhone(clock)
            base.show("Open" to (80.0 to 80.0), "Next" to (80.0 to 150.0))
            if (kind.startsWith("TYPE")) base.field=TextField("",0,0,ref="old")
            var newPage=false
            var time=0L
            var target=""
            val h=object:PhoneActions by base {
                override suspend fun snapshot():ScreenSnapshot {
                    if(clock.now >= 1180 && !newPage) {
                        newPage=true
                        base.show("Next" to (80.0 to 300.0),"Details" to (180.0 to 100.0))
                        if(base.field!=null) base.field=TextField("",0,0,ref="new")
                    }
                    return base.snapshot()
                }
                override suspend fun imeCommit(field:TextField,text:String,replaceAll:Boolean):Boolean {
                    time=clock.now-1000;target="field="+field.ref
                    return base.imeCommit(field,text,replaceAll)
                }
            }
            base.onTap={_,y->
                if(y==80.0) { clock.now+=10; base.changed() }
                else { time=clock.now-1000;target="y="+y; if(y==300.0) base.show("Details" to (180.0 to 100.0),"Chosen" to (180.0 to 230.0)) else base.changed() }
            }
            val r=PlanExecutor(h,clock).run(plan,60000)
            when {
                kind.startsWith("TAP") -> check(target=="y=300.0" && time>=180 && r.reason==RunReport.Reason.OK)
                suffix.isEmpty() -> check(target=="field=new")
                else -> check(target.isEmpty() && base.taps.isEmpty() && r.reason==RunReport.Reason.POLICY)
            }
        }
    }
}