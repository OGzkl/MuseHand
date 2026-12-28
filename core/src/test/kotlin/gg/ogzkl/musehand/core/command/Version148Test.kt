package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.GadgetTools
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class Version148Test {
    private fun params(plan: String) = buildJsonObject { put("plan", plan) }

    @Test fun readOnlyWholePlan() {
        val labels = setOf("A","B")
        assertTrue(ReadOnlyPlan.allowed(params("ADVPILOT 1; SEE A; SEE B; END"), labels))
        assertTrue(ReadOnlyPlan.allowed(buildJsonObject {
            put("plan", Json.parseToJsonElement("""[{"action":"see","label":"A"}]"""))
        }, labels))
        for (bad in listOf("TAP A", "OPEN A", "ENTER", "TYPE A", "SEE A | C", "WAIT 4", "BACK", "SCROLL UP", "SEE A; SEE A; SEE A"))
            assertFalse(ReadOnlyPlan.allowed(params("ADVPILOT 1; SEE A; $bad; SEE B; END"), labels), bad)
        assertFalse(ReadOnlyPlan.allowed(params("""[{"action":"tap","label":"A","expect_text":"B"}]""")))
        assertFalse(ReadOnlyPlan.allowed(params("invalid")))
    }

    @Test fun hintIsScopedAndRunnable() = runTest {
        val clock = FakeClock()
        val fake = FakePhone(clock)
        fake.pkg = "com.android.settings"
        fake.show("深色模式" to (60.0 to 100.0), "亮度" to (60.0 to 160.0))
        fake.items = fake.items.map { it.copy(app = fake.pkg, windowId = fake.windowId()) }.toMutableList()
        val d = PhoneDispatcher(fake, clock)
        val screen = d.handle("phone.screen", JsonObject(emptyMap()))["payload"]!!.jsonObject
        val hint = screen.getValue("plan_hint").jsonObject
        val p = buildJsonObject { put("plan", hint.getValue("plan")) }
        assertTrue(ReadOnlyPlan.allowed(p))
        val run = d.handle("phone.run", p)["payload"]!!.jsonObject
        assertEquals(JsonPrimitive(true), run["plan_verified"])
        assertEquals(JsonPrimitive(2), run["executed_steps"])
        val out = mutableMapOf<String,JsonElement>()
        PlanHint.attach(fake.snapshot(), out, OwnerPolicy(guideOnly = true))
        PlanHint.attach(fake.snapshot().copy(keyboardVisible = true), out, OwnerPolicy())
        PlanHint.attach(fake.snapshot().copy(protectedContent = true), out, OwnerPolicy())
        assertTrue(out.isEmpty())
        assertTrue(fake.taps.isEmpty())
    }

    @Test fun recoveryPreservesProgress() = runTest {
        val clock = FakeClock()
        val fake = FakePhone(clock)
        fake.show("A" to (60.0 to 100.0))
        val response = PhoneDispatcher(fake, clock).handle("phone.run",params("ADVPILOT 1; SEE A; SEE B; END"))
        val body = response.getValue("payload").jsonObject
        assertEquals(JsonPrimitive(false),response["ok"])
        assertEquals(JsonPrimitive(1),body["completed_steps"])
        assertEquals(JsonPrimitive(false),body.getValue("recovery").jsonObject["repeat_input"])
        assertTrue("texts" in body)
    }

    @Test fun crossReferences() {
        for (name in listOf("phone.screen","phone.tap","phone.open","phone.type","phone.wait"))
            assertTrue("phone.run" in GadgetTools.commands.getValue(name).jsonObject["description"].toString())
    }
}
