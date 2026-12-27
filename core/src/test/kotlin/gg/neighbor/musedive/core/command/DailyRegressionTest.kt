package gg.neighbor.musedive.core.command

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class DailyRegressionTest {
    private val clock=FakeClock()
    private val phone=FakePhone(clock)
    private val dispatcher=PhoneDispatcher(phone,clock)
    @Test fun aliasesAndLeafRoutes() {
        for (name in listOf("wifi","WLAN","无线网络","Wi-Fi")) assertEquals(SystemPage.WIFI,PageIntentResolver.resolve(name))
        assertEquals(SystemPage.DATE,PageIntentResolver.resolve("日期时间设置"))
        assertEquals(SystemPage.BATTERY,PageIntentResolver.resolve("battery"))
        assertEquals(SystemPage.DISPLAY,PageIntentResolver.parentOf("护眼模式"))
        assertNull(PageIntentResolver.resolve("WiFi万能钥匙"))
    }
    @Test fun noFuzzyLauncherOnFailedSettingsRoute()=runTest {
        phone.apps=listOf(LauncherApp("WiFi万能钥匙","third.party"))
        dispatcher.handle("phone.open",buildJsonObject { put("name","wifi") })
        assertTrue(phone.launched.isEmpty())
    }
    @Test fun legacyPreservesRowsAtRejectedScroll()=runTest {
        phone.pkg="com.android.settings"
        phone.items.add(ScreenItem("Brightness",0.0,10.0,100.0,90.0,app=phone.pkg,windowId=1,listKey="root/1"))
        val result=dispatcher.handle("phone.read_list",buildJsonObject {})
        assertEquals(JsonPrimitive(true),result["ok"])
        val body=result.getValue("payload").jsonObject
        assertEquals(JsonPrimitive(true),body["partial"])
        assertEquals(JsonPrimitive("Brightness"),body.getValue("rows").jsonArray.single())
        assertFalse("cards" in body)
    }
    @Test fun durationValidation()=runTest {
        val invalid=dispatcher.handle("phone.swipe",buildJsonObject { put("direction","down");put("duration_ms",-1) })
        assertEquals(JsonPrimitive(false),invalid["ok"])
        val explicit=dispatcher.handle("phone.swipe",buildJsonObject { put("direction","down");put("duration_ms",500) })
        assertEquals(JsonPrimitive(true),explicit["ok"])
    }
    @Test fun healthChannelsAreIndependent() {
        val h=InputDiagnostics()
        repeat(2){h.outcome("injection",false,1000)}
        assertFalse(h.usable("injection",2000))
        assertTrue(h.usable("capture",2000))
        assertTrue(h.usable("injection",31001))
    }
    @Test fun containerTiesNeedDisambiguation() {
        val item=ScreenItem("Copy",0.0,0.0,200.0,200.0,listKey="root/0")
        val both=listOf(item,item.copy(listKey="root/1"))
        assertNull(ListTarget.choose(both,ScreenSnapshot(400.0,800.0,both),"Copy"))
    }
}
