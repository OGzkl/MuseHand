package gg.neighbor.musedive.core.command

import gg.neighbor.musedive.core.muse.*
import kotlin.test.*

class AdaptiveExecutionTest {
    private val ack=MuseChatAck("note","parent")
    private val reply=MuseChatRow("message.assistant","msg","note","done",true,true)
    @Test fun earlyAndDeduplicated() {
        val turn=MuseChatTurn()
        assertNull(turn.accept(reply))
        assertEquals(listOf("done"),turn.acknowledged(ack))
        assertTrue(turn.complete)
        val old=MuseChatTurn()
        old.acknowledged(ack)
        old.accept(reply.copy(turnComplete=false))
        assertFalse(old.complete)
        assertNull(old.accept(reply))
        assertTrue(old.complete)
        assertEquals(1,old.replies.size)
    }
    @Test fun standaloneNeedsExactBindingAndReply() {
        val turn=MuseChatTurn()
        turn.acknowledged(ack)
        val marker=MuseChatRow("turn.complete",replyTo="note",turnComplete=true)
        turn.accept(marker)
        assertFalse(turn.complete)
        turn.accept(reply.copy(turnComplete=false))
        for (bad in listOf(marker.copy(replyTo="parent"),marker.copy(replyTo=""),marker.copy(ready=false),marker.copy(turnComplete=false))) {
            turn.accept(bad)
            assertFalse(turn.complete)
        }
        turn.accept(marker)
        assertTrue(turn.complete)
        turn.accept(MuseChatRow("delta.message_start","new","note"))
        assertFalse(turn.complete)
    }
    private fun item(text:String,y:Int,part:String?=null)=ScreenItem(text,5.0,y.toDouble(),90.0,y+20.0,
        app="example",windowId=3,ref=Any(),resourceId=part,dialogPart=part,clickable=part=="android:id/button2")
    @Test fun popupOnlyRecognizedNegativeButton() {
        val title=item("版本更新",50,"android:id/alertTitle")
        val later=item("稍后再说",100,"android:id/button2")
        val s=ScreenSnapshot(300.0,500.0,listOf(title,later),"example")
        assertNotNull(PopupPolicy.candidate(s,3))
        assertNull(PopupPolicy.candidate(s,4))
        for(other in listOf(s.copy(incomplete=true),s.copy(protectedContent=true),s.copy(items=s.items+later),
            s.copy(items=listOf(title.copy(text="授权"),later)),s.copy(items=listOf(title,later.copy(text="付款"))),
            s.copy(items=s.items+item("输入密码",120)))) assertNull(PopupPolicy.candidate(other,3))
    }
    @Test fun distanceNeedsCoherentUniqueAnchors() {
        fun page(y:Int)=Movement.anchors(ScreenSnapshot(300.0,500.0,listOf(item("A",y),item("B",y+30)),"example"))
        val d=InputDiagnostics()
        Movement.compare(page(200),page(110),"down",d)
        assertEquals("90",d.snapshot()["distance_dp"])
        assertEquals("aligned",d.snapshot()["movement"])
        Movement.compare(page(200),page(110),"up",d)
        assertEquals("opposite",d.snapshot()["movement"])
        d.reset()
        Movement.compare(page(200).take(1),page(110),"up",d)
        assertNull(d.snapshot()["movement"])
    }
}
