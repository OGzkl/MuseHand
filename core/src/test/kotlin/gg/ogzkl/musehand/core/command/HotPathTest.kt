package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.cue.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class HotPathTest {
    private val clock = FakeClock()
    private val fake = FakePhone(clock)
    private val empty = JsonObject(emptyMap())
    private fun dialog(title:String, button:String):ScreenSnapshot {
        fun node(text:String, part:String, y:Double) = ScreenItem(text,20.0,y,150.0,y+38,
            app=fake.pkg, windowId=fake.windowId(), ref=Any(), dialogPart=part,
            clickable=part.endsWith("button2"))
        return ScreenSnapshot(411.0,914.0,listOf(node(title,"android:id/alertTitle",60.0),
            node(button,"android:id/button2",200.0)),fake.pkg)
    }

    @Test fun deferOnlyVerifiedNegativeAndNeverReplay() = runTest {
        val s=dialog("欢迎加入示例11.22.0版本内测","取消")
        fake.items=s.items.toMutableList()
        fake.onTap={ _,_ -> fake.show("Home" to (50.0 to 100.0)) }
        assertNull(PopupPolicy.afterLaunch(fake,clock,fake.pkg!!,s){ false })
        assertTrue(fake.taps.isEmpty())
        assertTrue(PopupPolicy.afterLaunch(fake,clock,fake.pkg!!,s){ true }!!.verified)
        assertNull(PopupPolicy.afterLaunch(fake,clock,fake.pkg!!,s){ true })
        assertEquals(1,fake.taps.size)
    }

    @Test fun riskyOrAmbiguousDialogsStayManual() {
        val s=dialog("版本更新","取消")
        val other=s.items.last().copy(text="同意隐私协议",dialogPart=null)
        for (unsafe in listOf(dialog("版本更新","立即安装"),dialog("删除文件","取消"),
            dialog("权限提示","取消"),s.copy(items=s.items+other),
            s.copy(items=s.items+other.copy(text="不再提醒",role="CheckBox")),
            s.copy(items=s.items+s.items.last()),s.copy(protectedContent=true)))
            assertNull(PopupPolicy.candidate(unsafe,1))
    }

    @Test fun launchWithoutPromptReusesTheRead() = runTest {
        var reads=0
        val phone=object:PhoneActions by fake {
            override suspend fun snapshot():ScreenSnapshot { reads++; return fake.snapshot() }
        }
        val results=ActionResults(phone,clock,{OwnerPolicy(deferUpdates=true)})
        results.finish(clock.now,null,verified=true,deferPackage=fake.pkg)
        assertEquals(1,reads)
        assertTrue(fake.taps.isEmpty())
    }

    @Test fun stableMissOffersReplanWithoutClick() = runTest {
        fake.show("Home" to (50.0 to 100.0))
        fake.items=fake.items.map { it.copy(app=fake.pkg,windowId=fake.windowId()) }.toMutableList()
        val d=PhoneDispatcher(fake,clock)
        val result=d.handle("phone.tap",buildJsonObject { put("label","Absent") })
        val payload=result.getValue("payload").jsonObject
        assertEquals(JsonPrimitive(false),result["ok"])
        assertTrue("observation_id" in payload && "texts" in payload && "next_read" !in payload)
        assertTrue(fake.taps.isEmpty())
    }

    @Test fun planHintIsBounded() = runTest {
        fake.pkg="com.android.settings"
        fake.show("深色模式" to (55.0 to 100.0),"亮度" to (55.0 to 160.0))
        fake.items=fake.items.map { it.copy(app=fake.pkg,windowId=fake.windowId()) }.toMutableList()
        val d=PhoneDispatcher(fake,clock)
        suspend fun hint()="plan_hint" in d.handle("phone.screen",empty).getValue("payload").jsonObject
        assertTrue(hint())
        assertFalse(hint())
        clock.sleep(12001)
        assertTrue(hint())
    }

    @Test fun slowReadSpanningQuietTimeIsReused() = runTest {
        fake.speed = ActionSpeed.FAST
        fake.show("after" to (50.0 to 100.0))
        var reads = 0
        val phone = object : PhoneActions by fake {
            override suspend fun snapshot(): ScreenSnapshot {
                reads++
                clock.sleep(300)
                return fake.snapshot()
            }
        }
        val result = ActionResults(phone,clock,{OwnerPolicy()}).finish(clock.now - 200,
            ActionResults.Signature(1,null))
        assertEquals(1, reads)
        assertEquals(JsonPrimitive(true),result.getValue("payload").jsonObject["stable_read_reused"])
    }

    @Test fun completionRequiresEvidenceAndIdle() {
        val cue=WorkCue().apply { begin(0.0); end(1.0,true) }
        fun done(t:Double,bound:Boolean=false,quiet:Boolean=false,active:Int=0,verified:Boolean=true)=
            cue.finishTurn(t,active,TalkPhase.IDLE,false,bound,quiet,false,verified)
        assertNull(done(1.2,bound=true))
        assertNull(done(2.0,bound=true,active=1))
        assertNull(done(7.1,quiet=true,verified=false))
        assertNull(done(7.1))
        assertNotNull(done(7.1,quiet=true))
        val bound=WorkCue().apply { begin(0.0);end(1.0,true) }
        assertNotNull(bound.finishTurn(1.6,0,TalkPhase.IDLE,false,true,false,false,true))
    }
}
