package gg.neighbor.musedive.core.command

import kotlin.test.*

class PageTimelineTest {
    private val model=PageTimeline()
    private val s=ScreenSnapshot(300.0,600.0,(1..5).map {
        ScreenItem("Row $it",0.0,0.0,20.0,10.0,app="demo",ref=Any())
    },"demo")
    @Test fun twoFramesAndWindow() {
        assertFalse(model.record(s,1,0).stable)
        assertFalse(model.record(s,1,119).stable)
        assertEquals(1200L,model.record(s,1,120).ttl)
        assertFalse(model.record(s,1,140,true).stable)
        assertEquals(2L,model.record(s,2,250).version)
    }
    @Test fun localDeltaAndScroll() {
        model.record(s,1,0)
        val next=s.copy(items=s.items.dropLast(1)+s.items.last().copy(listKey="list"))
        val p=model.record(next,1,300)
        assertEquals("local",p.change)
        assertEquals(1,p.changed)
        assertEquals(650L,model.record(next,1,500).ttl)
        assertEquals("structure",model.record(s.copy(items=s.items.take(2)),1,700).change)
    }
    @Test fun noSensitiveReuse() {
        for(x in listOf(s.copy(keyboardVisible=true),s.copy(incomplete=true),s.copy(protectedContent=true),
            s.copy(visualFallbackSuggested=true),s.copy(items=listOf(s.items.first().copy(password=true))),
            s.copy(items=listOf(s.items.first().copy(dialogPart="title"))),
            s.copy(items=listOf(s.items.first().copy(role="ProgressBar"))))) {
            model.record(x,1,0)
            assertEquals(0L,model.record(x,1,500).ttl)
        }
    }
    @Test fun boundedSession() {
        repeat(60) { model.record(s,it,it*200L) }
        assertEquals(32,model.recent().size)
        model.reset()
        assertNull(model.current)
        assertEquals(1L,model.record(s,1,0).version)
    }
}
