package gg.ogzkl.musehand.core.command

import kotlin.test.*

class SearchRegionTest {
    private val phone=FakePhone(FakeClock())
    private val w=phone.windowId()
    private val bar=ScreenItem("",45.0,40.0,345.0,90.0,app=phone.pkg,windowId=w,
        resourceId="sample:id/search_bar",clickable=true)
    private fun page(word:String)=ScreenSnapshot(390.0,820.0,listOf(bar,
        bar.copy(text=word,resourceId="sample:id/searchHintText",clickable=false)),phone.pkg)
    @Test fun rotatingHint() {
        assertTrue(SearchRegion.rematch(page("one"),page("two"),w,bar))
        assertEquals(bar,SearchRegion.center(page("two"),w,195.0,65.0))
        assertNull(SearchRegion.center(page("two"),w,90.0,65.0))
    }
    @Test fun overlayAndEditChanges() {
        val s=page("one")
        for(extra in listOf(bar,bar.copy(resourceId="x"),bar.copy(dialogPart="alert"),bar.copy(password=true)))
            assertFalse(SearchRegion.rematch(s,s.copy(items=s.items+extra),w,bar))
        assertFalse(SearchRegion.rematch(s,s.copy(keyboardVisible=true),w,bar))
        assertNull(SearchRegion.entry(s.copy(incomplete=true),w))
        assertNull(SearchRegion.entry(s,w+1))
        assertFalse(SearchRegion.entryLabel(listOf("搜索")))
    }
    @Test fun stableMissAndRating() = kotlinx.coroutines.runBlocking {
        val ordinary=page("news").copy(items=listOf(bar,bar.copy(text="title"),bar.copy(text="body")))
        val rating=ordinary.copy(items=listOf(bar,bar.copy(text="你的五星好评"),bar.copy(text="我要吐槽")))
        suspend fun elapsed(s:ScreenSnapshot):Long {
            val clock=phone.clock
            val start=clock.nowMs()
            gg.ogzkl.musehand.core.plan.pollPlan(phone,clock,gg.ogzkl.musehand.core.plan.PlanExecutor.Tuning(),
                null,{},{s},{},3000,true) {false}
            return clock.nowMs()-start
        }
        assertTrue(elapsed(ordinary) in 1600L..2600L)
        assertTrue(elapsed(rating) in 400L..1300L)
        assertTrue(elapsed(ordinary.copy(incomplete=true))>=3000)
        assertTrue(elapsed(ordinary.copy(visualFallbackSuggested=true))>=3000)
    }

    @Test fun queryAndManualSwipes() {
        val advice=TaskAdvice()
        advice.goal("搜索歌曲",null)
        assertEquals("entry_ready",advice.searchFeedback(page("one"),phone,1))
        advice.committedQuery(phone.pkg,"one",2)
        assertEquals("verify_query",advice.searchFeedback(page("one"),phone,3))
        val result=page("one").copy(items=listOf(bar.copy(resourceId="sample:id/query",text="one")))
        assertEquals("query_visible",advice.searchFeedback(result,phone,3))
        assertEquals("verify_query",advice.searchFeedback(page("two"),phone,4))
        advice.goal("继续滑动三次",null)
        assertNull(advice.searchFeedback(page("two"),phone,5))
    }
}
