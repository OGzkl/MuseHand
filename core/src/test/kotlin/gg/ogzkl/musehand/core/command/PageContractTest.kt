package gg.ogzkl.musehand.core.command

import kotlin.test.*
import kotlinx.serialization.json.*

class PageContractTest {
    private val button = ScreenItem("submit",10.0,20.0,80.0,60.0,app="app",windowId=1)
    private fun page(x:ScreenItem) = ScreenSnapshot(360.0,800.0,listOf(x),"app",activeWindow=1)

    @Test fun changedControlIdentityInvalidatesBothSignatures() {
        val s=page(button)
        for (item in listOf(button.copy(enabled=false),button.copy(scrollable=true),button.copy(app="other"),
            button.copy(clickable=true),button.copy(editable=true),button.copy(windowId=2),
            button.copy(role="Button"),button.copy(resourceId="app:id/A"),button.copy(guardedClick=true))) {
            assertNotEquals(TreeSignature.of(s),TreeSignature.of(page(item)))
            assertNotEquals(TreeSignature.structural(s),TreeSignature.structural(page(item)))
        }
        val a=page(button.copy(resourceId="app:id/Aa"))
        val b=page(button.copy(resourceId="app:id/BB"))
        assertEquals(a.items.single().resourceId.hashCode(),b.items.single().resourceId.hashCode())
        assertNotEquals(a.identity.interaction,b.identity.interaction)
    }

    @Test fun compactRetainsPreferredTargetAndReportsBothLimits() {
        val rows=List(340) { button.copy(text=if(it==339) "wanted" else "字".repeat(240)+it,top=it*40.0,bottom=it*40.0+32) }
        val d=InputDiagnostics()
        val out=mutableMapOf<String,JsonElement>()
        screenRows(page(button).copy(items=rows),true,false,"wanted",d,out)
        assertEquals(JsonPrimitive(true),out["truncated"])
        assertTrue(out["texts"].toString().contains("wanted"))
        assertTrue(d.snapshot().getValue("byte_limit_drops").toInt()>0)
        assertTrue(d.snapshot().getValue("node_limit_drops").toInt()>0)
        screenRows(page(button),true,false,null,d,out)
        assertEquals(JsonPrimitive(false),out["truncated"])
    }

    @Test fun explicitImageOptionsAndSingleRoutesAreNeverOverridden() {
        val dual=Delivery(true,true)
        for(mode in ImageDelivery.entries) {
            assertEquals(dual,dual.select(mode,true,0))
            for (single in listOf(Delivery(false,true),Delivery(true,false),Delivery(false,false)))
                assertEquals(single,single.select(mode,false,0))
        }
        assertEquals(dual,dual.select(ImageDelivery.COMPAT,false,0))
        assertEquals(Delivery(false,true),dual.select(ImageDelivery.AUTO,false,0))
        assertEquals(Delivery(true,false),dual.select(ImageDelivery.AUTO,false,150000))
        assertTrue(imageBudget(mapOf("tree" to JsonPrimitive("字".repeat(20000))),true,true,16)<150000)
    }
}
