package gg.ogzkl.musehand.core.muse

import kotlin.test.*

class InteractionTest {
    @Test fun opaqueAndIncomplete() {
        assertEquals("widget",Interaction.parse("[[hatch_widget:opaque]]").kind)
        assertEquals("收到",Interaction.parse("收到[[hatch_widget:broken").text)
        assertEquals("choice",Interaction.parse("选一个口径就行[[hatch_widget:id]]").kind)
        assertNull(Interaction.parse("已完成。").kind)
    }
    @Test fun choicesAreExplicit() {
        val labels = "1. A\n2. B"
        assertTrue(Interaction.parse(labels).options.isEmpty())
        assertEquals(listOf("A","B"),Interaction.parse("Please choose\n$labels").options)
        assertTrue(Interaction.parse("请确认是否继续\n$labels").options.isEmpty())
        assertEquals("detail",Interaction.parse("请补充信息").kind)
    }
    @Test fun scopeAndOverlap() {
        val p = CollectionProgress()
        p.goal("前50部电影")
        assertEquals(50,p.target)
        val id = "abcdef12-3456-7890"
        assertEquals(1,p.add("a",listOf(id,id,"invalid"),false))
        assertEquals(0,p.add("a",listOf(id),true))
        assertTrue(p.uncertain)
        assertEquals(1,p.add("b",listOf(id),false))
    }
}
