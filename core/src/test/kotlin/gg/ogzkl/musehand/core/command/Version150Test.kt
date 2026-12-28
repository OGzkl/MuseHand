package gg.ogzkl.musehand.core.command

import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class Version150Test {
    private val clock = FakeClock()
    private val fake = FakePhone(clock)
    private val shop = LauncherApp("美团","com.sankuai.meituan")
    private val labels = listOf("外卖","美食")
    private val device = object : PhoneActions by fake {
        override suspend fun launcherApps() = listOf(shop)
        override suspend fun launch(app: LauncherApp): Boolean {
            fake.pkg = app.packageName
            fake.items = labels.mapIndexed { i, text ->
                ScreenItem(text,5.0,50.0*i,100.0,50.0*i+30,app=fake.pkg,windowId=fake.windowId())
            }.toMutableList()
            return true
        }
    }

    @Test fun exactEvidenceOnly() = runTest {
        device.launch(shop)
        val s = fake.snapshot()
        fun valid(snap: ScreenSnapshot) = CommerceEvidence.covers(snap,fake.windowId(),labels)
        assertTrue(valid(s))
        assertFalse(valid(s.copy(items=s.items+s.items.first())))
        assertFalse(valid(s.copy(packageName="other")))
        assertFalse(valid(s.copy(items=s.items.map { it.copy(password=true) })))
        assertFalse(CommerceEvidence.covers(s,-1,labels))
        assertFalse(CommerceEvidence.compact(s,fake.windowId(),labels,mutableMapOf("loop_warning" to JsonPrimitive(true))))
    }

    @Test fun wholeTaskReceipt() = runTest {
        val result = PhoneDispatcher(device,clock).handle("phone.run",buildJsonObject {
            put("plan","ADVPILOT 1; OPEN 美团; SEE 外卖; SEE 美食; END")
        })
        val payload = result.getValue("payload").jsonObject
        assertEquals(JsonPrimitive(true),payload["plan_verified"],result.toString())
        assertEquals(JsonArray(labels.map(::JsonPrimitive)),payload["verified_checks"],result.toString())
        assertFalse("texts" in payload)
        assertTrue(fake.taps.isEmpty())
    }
}
