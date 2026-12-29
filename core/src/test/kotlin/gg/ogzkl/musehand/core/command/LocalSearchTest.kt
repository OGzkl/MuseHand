package gg.ogzkl.musehand.core.command

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class LocalSearchTest {
    private val clock=FakeClock()
    private val p=FakePhone(clock)
    private val d=PhoneDispatcher(p,clock)
    private val bar=ScreenItem("",50.0,40.0,350.0,90.0,clickable=true,resourceId="app:id/searchBar",app=p.pkg,windowId=1)
    private val editor=bar.copy(editable=true,focused=true,resourceId="app:id/search_input",ref="query",windowId=2)
    private fun open(item:ScreenItem=editor,text:String="") {
        p.windowValue=2
        p.items=mutableListOf(item)
        p.field=TextField(text,text.length,text.length,ref=item.ref)
    }
    init {
        p.items.add(bar)
        p.onTap={_,_->open()}
    }
    private suspend fun send(enter:Boolean=true)=d.handle("phone.type",buildJsonObject {
        put("label","search box");put("text","星空");put("enter",enter);put("operation_id","local-search-test")
    })
    @Test fun preparationIsBoundAndSingleUse() {
        val advice=TaskAdvice()
        advice.goal("搜索歌曲",null)
        open()
        advice.begin("phone.tap",null)
        val s=ScreenSnapshot(400.0,800.0,p.items,p.pkg)
        advice.searchFeedback(s,p,clock.now)
        advice.begin("phone.type",null)
        val key=assertNotNull(advice.takeEditor())
        assertTrue(key.matches(editor))
        assertFalse(key.matches(editor.copy(left=70.0)))
        assertTrue(key.valid(p,clock.now))
        assertFalse(key.valid(p,clock.now+5001))
        p.windowValue++
        assertFalse(key.valid(p,clock.now))
        assertNull(advice.takeEditor())
    }
    @Test fun oneRequest()=runBlocking {
        val r=send()
        assertEquals(JsonPrimitive(true),r["ok"],r.toString())
        assertEquals("星空",p.field?.text)
        assertEquals(1,p.taps.size)
        assertEquals(1,p.enterSent)
        send()
        assertEquals(1,p.enterSent)
    }
    @Test fun noImplicitSubmit()=runBlocking {
        send(false)
        assertEquals("星空",p.field?.text)
        assertEquals(0,p.enterSent)
    }
    @Test fun wrongField()=runBlocking {
        p.onTap={_,_->open(editor.copy(resourceId="app:id/chat_message"))}
        assertEquals(JsonPrimitive(false),send()["ok"])
        assertEquals("",p.field?.text)
        assertEquals(0,p.enterSent)
    }
    @Test fun noOverwrite()=runBlocking {
        p.onTap={_,_->open(text="existing")}
        assertEquals(JsonPrimitive(false),send()["ok"])
        assertEquals("existing",p.field?.text)
        assertEquals(0,p.enterSent)
    }
    @Test fun ambiguity()=runBlocking {
        p.onTap={_,_->open();p.items.add(editor.copy(ref="other"))}
        assertEquals(JsonPrimitive(false),send()["ok"])
        assertEquals("",p.field?.text)
        assertEquals(0,p.enterSent)
    }
    @Test fun plan()=runBlocking {
        d.handle("phone.run",buildJsonObject {
            put("operation_id","search-plan")
            put("plan","""[{"action":"fill","label":"搜索框","text":"星空"},{"action":"enter"}]""")
        })
        assertEquals("星空",p.field?.text)
        assertEquals(1,p.enterSent)
        assertEquals(1,p.taps.size)
    }
}
