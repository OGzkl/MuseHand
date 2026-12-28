package gg.ogzkl.musehand.core.command

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class Version142Test {
    @Test fun focusIsRestrictedToOneEmptyLocalField() {
        val f = ScreenItem("",0.0,0.0,20.0,20.0,editable=true,app="a",windowId=1,ref=Any())
        assertTrue(f.safeFocus("a",1))
        for (bad in listOf(f.copy(password=true), f.copy(text="value"), f.copy(app="b"),
            f.copy(windowId=2), f.copy(enabled=false), f.copy(ref=null), f.copy(guardedClick=true)))
            assertFalse(bad.safeFocus("a",1))
    }

    @Test fun sameTargetSuggestsOnlyReadAndNeverReplays() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply { speed = ActionSpeed.FAST; show("Next" to (80.0 to 80.0)) }
        val d = PhoneDispatcher(phone, clock, preparation = Preparation({ PrepMode.AUTO }, { true }, {}, { _, _, _ -> }))
        suspend fun miss(label: String) = d.handle("phone.tap",buildJsonObject { put("label",label) })
        miss("aaa")
        assertFalse("reobserve" in miss("bbb").toString())
        val hint = miss("bbb").getValue("payload").jsonObject.getValue("reobserve").jsonObject
        assertEquals(JsonPrimitive("phone.screen"),hint["command"])
        assertEquals(JsonPrimitive(false),hint["repeat_input"])
        d.handle("phone.screen",buildJsonObject { put("ocr",false) })
        assertEquals(0,phone.captures)
        assertTrue(phone.taps.isEmpty())
    }
}
