package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.cue.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class AuditRegressionTest {
    @Test fun advertisedWaitAndVisualOnly() = runTest {
        val clock=FakeClock()
        val phone=FakePhone(clock)
        val queries=PageQueries(phone,clock) { OwnerPolicy() }
        var samples=0
        val answer=queries.waitFor(Params(buildJsonObject {
            put("visual_stable",true); put("timeout_ms",15000)
        })) { samples++; IntArray(384) }
        assertEquals(JsonPrimitive(true),answer["ok"])
        assertTrue(samples>=2)
        val bad=queries.waitFor(Params(buildJsonObject { put("label","Home"); put("timeout_ms",15001) }))
        assertEquals("invalid_timeout_range",failureCategory(bad["error"]!!.jsonPrimitive.content))
        assertEquals("wait_condition_timeout",failureCategory("condition timeout"))
    }

    @Test fun repeatedSwipesRemainIndependent() = runTest {
        val clock=FakeClock()
        val base=FakePhone(clock)
        base.show("First" to (120.0 to 400.0))
        var calls=0
        val phone=object:PhoneActions by base {
            override suspend fun swipe(fromX:Double,fromY:Double,toX:Double,toY:Double,durationMs:Long,fling:Boolean):Boolean {
                calls++
                return true
            }
        }
        val dispatcher=PhoneDispatcher(phone,clock)
        repeat(46) {
            val result=dispatcher.handle("phone.swipe",buildJsonObject {
                put("direction","down");put("operation_id","slide-$it")
            })
            assertEquals(JsonPrimitive(true),result["ok"],result.toString())
        }
        assertEquals(46,calls)
    }

    @Test fun localListRetryAndResumeDoNotScrollAgain() = runTest {
        val clock=FakeClock()
        val base=FakePhone(clock)
        var reads=0
        val phone=object:PhoneActions by base {
            override val diagnostics=InputDiagnostics()
            override suspend fun snapshot():ScreenSnapshot {
                reads++
                base.lastEvent++
                return base.snapshot().copy(items=(1..4).map { i ->
                    ScreenItem("Entry $i",0.0,i*30.0,60.0,i*30.0+20,app=base.pkg,
                        windowId=base.windowId(),listKey="root/0",row=i)
                })
            }
            override suspend fun moveList(pkg:String,window:Int,path:String,touch:Long,down:Boolean,amount:Float):Boolean =
                error("unexpected movement")
        }
        suspend fun read(cursor:String?=null)=CollectionReader(phone,clock){OwnerPolicy()}.read(Params(buildJsonObject {
            put("package",base.pkg!!);put("container","root/0");put("direction","down")
            put("max_items",2);put("max_scrolls",0)
            if(cursor!=null) put("resume_after",cursor)
        }))["payload"]!!.jsonObject
        val start=read()
        assertEquals(2,reads)
        assertEquals("item_limit",start["stopped_by"]!!.jsonPrimitive.content)
        val second=read(start["resume_after"]!!.jsonPrimitive.content)
        assertEquals("Entry 3",second["rows"]!!.jsonArray.first().jsonPrimitive.content)
        assertEquals("anchor_lost",read("00000000-0000-0000")["stopped_by"]!!.jsonPrimitive.content)
    }

    @Test fun completedVerifiedTurnCanEndEarly() {
        val cue=WorkCue()
        cue.begin(0.0);cue.end(1.0,true);cue.replied(1.1,"ok")
        fun finish(active:Int,complete:Boolean)=cue.finishTurn(2.0,active,TalkPhase.IDLE,false,complete,true,false,true)
        assertNull(finish(1,true))
        assertNull(finish(0,false))
        assertNotNull(finish(0,true))
    }
}
