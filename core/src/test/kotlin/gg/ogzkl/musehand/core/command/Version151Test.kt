package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.cue.*
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class Version151Test {
    private fun cue() = WorkCue().apply { begin(0.0); end(1.0,true); replied(2.0,"ok") }

    @Test fun onlySettledReadCanFinishEarly() {
        val c = cue()
        fun done(active:Int=0, sending:Boolean=false, quiet:Boolean=true, safe:Boolean=true) =
            c.finishTurn(4.6,active,TalkPhase.IDLE,sending,false,quiet,safe,false)
        assertNull(done(active=1))
        assertNull(done(sending=true))
        assertNull(done(quiet=false))
        assertNull(done(safe=false))
        assertNotNull(done())
        assertNull(done())
        assertNotNull(cue().finishTurn(3.7,0,TalkPhase.IDLE,false,false,true,true,true))
        assertNotNull(cue().finishTurn(2.1,0,TalkPhase.IDLE,false,true,false,true,false))
    }

    @Test fun lateToolInvalidatesReply() {
        val c = cue()
        c.observed(3.0)
        assertNull(c.finishTurn(6.0,0,TalkPhase.IDLE,false,false,true,true,true))
        assertNotNull(c.finishTurn(13.2,0,TalkPhase.IDLE,false,false,false,false,false))
    }

    @Test fun eventsInvalidateStableEmptyTree() = runTest {
        val clock = FakeClock()
        val fake = FakePhone(clock).apply { pkg = "com.taobao.taobao" }
        val window = gg.ogzkl.musehand.core.plan.CheckWindow()
        suspend fun sample(): Boolean {
            val o = ObservedSnapshot.capture(fake,clock) { fake.snapshot() }!!
            return window.sample(o,clock.now)
        }
        repeat(3) { assertFalse(sample()); clock.sleep(850) }
        fake.lastEvent = clock.now
        assertFalse(sample())
        repeat(2) { clock.sleep(850); assertFalse(sample()) }
        clock.sleep(850)
        assertTrue(sample())
        assertEquals("empty_tree",window.state)
        val screen = fake.snapshot()
        assertEquals("unavailable",CommerceEvidence.state(screen.copy(protectedContent=true),fake.windowId()))
        assertEquals("unavailable",CommerceEvidence.state(screen.copy(keyboardVisible=true),fake.windowId()))
    }

    @Test fun failedTaskKeepsGuardEvenAfterReply() {
        val c = WorkCue()
        c.begin(0.0)
        c.end(1.0,false)
        c.replied(2.0,"failed")
        assertNull(c.finishTurn(5.0,0,TalkPhase.IDLE,false,false,true,true,true))
        val result = c.finishTurn(11.1,0,TalkPhase.IDLE,false,false,true,true,true)
        assertFalse((result as WorkCue.Event.Finished).ok)
    }

    @Test fun missingFirstLabelDoesNotHideSecondOrAdvancePlan() = runTest {
        val clock = FakeClock()
        val fake = FakePhone(clock)
        val app = LauncherApp("京东","com.jingdong.app.mall")
        var reads = 0
        val phone = object : PhoneActions by fake {
            override suspend fun launcherApps() = listOf(app)
            override suspend fun snapshot():ScreenSnapshot { reads++; return fake.snapshot() }
            override suspend fun launch(app: LauncherApp): Boolean {
                fake.pkg = app.packageName
                fake.items = listOf("推荐","首页","我的","搜索","外卖").mapIndexed { i,t ->
                    ScreenItem(t,1.0,i*50.0,100.0,i*50.0+30,app=fake.pkg,windowId=fake.windowId())
                }.toMutableList()
                return true
            }
        }
        val result = PhoneDispatcher(phone,clock).handle("phone.run",buildJsonObject {
            put("plan","ADVPILOT 1; OPEN 京东; SEE 分类; SEE 推荐; END")
        })
        val body = result.getValue("payload").jsonObject
        assertEquals(JsonPrimitive(false),result["ok"])
        assertEquals(JsonPrimitive(1),body["completed_steps"])
        val outcomes = body.getValue("recovery").jsonObject.getValue("independent_checks").jsonArray
        assertEquals(listOf("unknown","visible"),outcomes.map { it.jsonObject.getValue("status").jsonPrimitive.content })
        assertTrue(reads in 4..12, reads.toString())
        assertEquals(JsonPrimitive(true),body["stable_read_reused"])
        assertTrue(fake.taps.isEmpty())
    }
}
