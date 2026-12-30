package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import kotlin.test.*

class EvidencePredictionTest {
    private val x = ScreenItem("same",1.0,2.0,30.0,20.0,app="app",windowId=7,resourceId="app:id/go")
    private val s = ScreenSnapshot(400.0,800.0,listOf(x.copy(windowId=9),x.copy(app="other"),x),"app",activeWindow=7)

    @Test fun scopeBeforeDedupAndVerification() {
        for (labels in listOf(listOf("same"),listOf("id:go","same"))) {
            assertEquals(listOf(x),TargetResolver.matchSelectors(s,labels))
            assertEquals(listOf(x),PlanLookahead(null).match(s,labels))
            assertTrue(PlanLookahead(null).match(s,labels,"other").isEmpty())
        }
        assertTrue(s.copy(items=s.items.dropLast(1)).evidence().isEmpty())
        assertTrue(s.copy(activeWindow=null).evidence().isEmpty())
        assertTrue(s.evidence("app",9).isEmpty())
        assertTrue(s.copy(incomplete=true).prepareAdvice().not())
    }

    @Test fun noPreparedLabelsSurviveSnapshotCopy() {
        assertTrue(s.prepareAdvice())
        assertEquals(listOf(x),s.index.labels["same"])
        assertNull(s.copy(items=emptyList()).index.labels["same"])
        assertFalse(s.copy(items=listOf(x.copy(password=true))).prepareAdvice())
    }

    @Test fun touchInvalidatesAndFailureIsSeparate() {
        val p=Preparation({PrepMode.L2},{true},{},{_,_,_->})
        val d=InputDiagnostics()
        p.arrive("phone.open",d,1,1)
        p.prepare(s,1,1)
        val id=assertNotNull(d.snapshot()["next_prediction_id"])
        d.reset()
        p.arrive("phone.tap",d,1,2)
        assertEquals(id,d.snapshot()["prediction_id"])
        assertEquals("prediction_unmatched",d.snapshot()["prediction_result"])
        p.finish(false)
        d.reset()
        p.arrive("phone.tap",d,1,2)
        p.finish(true)
        assertEquals("true",d.snapshot()["same_tool_after_failure"])
        assertNull(d.snapshot()["prediction_result"])
    }

    @Test fun goneRequiresVisibleUnobscuredEvidence() {
        val phone = object: PhoneActions by FakePhone(FakeClock()) {
            override fun activePackage() = "app"
            override fun windowId() = 7
        }
        val clear = s.copy(items=listOf(x))
        assertTrue(clear.canVerifyGone(phone))
        assertFalse(s.canVerifyGone(phone))
        assertFalse(clear.copy(keyboardVisible=true).canVerifyGone(phone))
        assertFalse(clear.copy(items=emptyList()).canVerifyGone(phone))
        assertFalse(clear.copy(activeWindow=9).canVerifyGone(phone))
    }

    @Test fun noWaitContamination() {
        val p=Preparation({PrepMode.AUTO},{true},{},{_,_,_->})
        p.arrive("phone.run")
        p.begin(Step.Home)
        p.latency(150,Step.Home)
        assertEquals(50L,p.interval(200))
        val wait=Step.Wait(2.0)
        p.begin(wait)
        p.latency(2000,wait)
        assertEquals(200L,p.interval(200))
        p.begin(Step.Home)
        assertEquals(50L,p.interval(200))
        assertTrue(p.interval(200,320,3)>50L)
    }
}
