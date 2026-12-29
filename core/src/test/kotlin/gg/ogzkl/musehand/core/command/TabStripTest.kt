package gg.ogzkl.musehand.core.command

import kotlin.test.*
import kotlinx.serialization.json.*

class TabStripTest {
    private val names = listOf("关注","推荐","热榜","故事","圈子","专栏","直播")
    private fun page() = ScreenSnapshot(393.0,873.0,names.flatMapIndexed { i,name ->
        val x = 8.0 + i*50
        val n = ScreenItem("",x,85.0,x+50,125.0,app="sample",windowId=7,
            within="sample:id/tab_layout",row=0,column=i,listKey="root",clickable=true)
        listOf(n, n.copy(text=name,left=x+6,right=x+44,top=94.0,bottom=116.0,
            clickable=false,column=null,listColumn=i,selected=i==1))
    },"sample")

    @Test fun columnsAndSourceRefsSurvive() {
        val p=page()
        val rows=ScreenItems.collapseRows(p.items)
        assertEquals(names,rows.map { it.text })
        assertEquals(133.0,rows[2].centerX)
        assertEquals("推荐",rows.single { it.selected }.text)
        val out=mutableMapOf<String,JsonElement>("observation_id" to JsonPrimitive("test"))
        val refs=ScreenDsl.attach(p,out,null)
        assertEquals(4,refs["@3"])
        assertTrue(out.getValue("screen_dsl").jsonPrimitive.content.contains("热榜"))
        assertNull(TabStrip.inspect(p,null))
    }

    @Test fun selectedTabWithoutButtonAndMissingChildColumns() {
        val s=page()
        val raw=s.items.filterNot { it.clickable && it.column==1 }.map {
            if (it.clickable) it else it.copy(listColumn=null)
        }
        val rows=ScreenItems.collapseRows(raw)
        assertEquals(names.sorted(),rows.map { it.text }.sorted())
        assertEquals("推荐",rows.single { it.selected }.text)
        val compact=ScreenItems.toJson(raw, compact=true)
        val target=compact.single { it.jsonObject["text"]==JsonPrimitive("热榜") }.jsonObject
        assertEquals(JsonPrimitive(133),target["x"])
        assertEquals(JsonPrimitive(105),target["y"])
        val out=mutableMapOf<String,JsonElement>("observation_id" to JsonPrimitive("test"))
        val refs=ScreenDsl.attach(s.copy(items=raw),out,null)
        val ref=out.getValue("screen_dsl").jsonPrimitive.content.lines().single { "热榜" in it }.substringBefore(" ")
        assertEquals(2,raw[refs.getValue(ref)].column)
    }

    @Test fun localVisualOnlyWhenNeeded() {
        val p=page().let { it.copy(items=it.items.filter { n->n.clickable }) }
        assertNotNull(TabStrip.inspect(p,null))
        assertNull(TabStrip.inspect(p.copy(protectedContent=true),null))
        assertNull(TabStrip.inspect(p.copy(keyboardVisible=true),null))
        assertNull(TabStrip.inspect(p.copy(incomplete=true),null))
    }

    @Test fun changingFeedKeepsOnlyTheSameSafeBand() {
        val p = page()
        val band = assertNotNull(NavigationRegion.region(p,7,"热榜"))
        assertEquals("热榜",TabStrip.label(p,p.items[4]))
        val updated = p.copy(items=p.items + ScreenItem("new",0.0,200.0,210.0,240.0))
        assertEquals(band,NavigationRegion.region(updated,7,"热榜"))
        assertNull(NavigationRegion.region(p.copy(keyboardVisible=true),7,"热榜"))
        assertNull(NavigationRegion.region(p,8,"热榜"))
        assertNull(NavigationRegion.region(p.copy(items=p.items + p.items[5]),7,"热榜"))
        val overlay=ScreenItem("close",0.0,80.0,300.0,130.0,dialogPart="button")
        assertNull(NavigationRegion.region(p.copy(items=p.items+overlay),7,"热榜"))
    }

    @Test fun boundedReinspection() {
        val budget=TabOcrBudget()
        assertTrue(budget.allow("a",10))
        assertFalse(budget.allow("a",1100))
        assertTrue(budget.allow("a",5010))
        assertTrue(budget.allow("b",5020))
    }

    @Test fun verifySelectionIndependently() {
        val p=page()
        fun result(i:Int)=TabStrip.verify(TabStrip.Attempt(TabStrip.cells(p)[i],"sample",0,0),p)
        assertEquals("selected",result(1))
        assertEquals("different",result(2))
    }
}
