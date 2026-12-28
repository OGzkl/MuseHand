package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.DeviceGuide
import gg.ogzkl.musehand.core.link.GadgetTools
import gg.ogzkl.musehand.core.plan.StructuredPlan
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class MuseCapabilityTest {
    private val clock = FakeClock()
    private val base = FakePhone(clock).apply { show("Display" to (80.0 to 190.0)) }
    private var rings = 0
    private val device = object : PhoneActions by base {
        override fun guide(x: Double, y: Double, hint: String?, durationMs: Long): Boolean {
            assertEquals(80.0, x)
            assertEquals(190.0, y)
            rings++
            return true
        }
    }
    private var policy = OwnerPolicy(guideOnly = true)
    private val dispatcher = PhoneDispatcher(device, clock, owner = { policy })
    private suspend fun observe() = dispatcher.handle("phone.screen", buildJsonObject {
        put("format", "dsl"); put("include_image", false); put("upload", false)
    }).getValue("payload").jsonObject
    private fun target(page: JsonObject) = buildJsonObject {
        put("ref", "@1"); put("observation_id", page.getValue("observation_id"))
    }

    @Test fun guideConsumesOneReferenceWithoutInput() = runTest {
        val page = observe()
        assertEquals(JsonPrimitive(true), page["guide_only"])
        val args = target(page)
        assertEquals(JsonPrimitive(true), dispatcher.handle("phone.highlight", args)["ok"])
        assertEquals(JsonPrimitive(false), dispatcher.handle("phone.highlight", args)["ok"])
        val next = target(observe())
        base.show("Other" to (80.0 to 190.0))
        assertEquals(JsonPrimitive(false), dispatcher.handle("phone.highlight", next)["ok"])
        assertEquals(1, rings)
        assertTrue(base.taps.isEmpty())
    }

    @Test fun imageHighlightUsesOneFreshFrame() = runTest {
        base.shot = Screenshot.Jpeg(byteArrayOf(1, 2, 3), 411, 914)
        val screen = dispatcher.handle("phone.screen", buildJsonObject {
            put("include_image",true); put("upload",false)
        }).getValue("payload").jsonObject
        val args = buildJsonObject {
            put("frame_id",screen.getValue("frame_id"))
            put("image_x",80); put("image_y",190)
        }
        assertEquals(JsonPrimitive(true),dispatcher.handle("phone.highlight",args)["ok"])
        assertEquals(JsonPrimitive(false),dispatcher.handle("phone.highlight",args)["ok"])
        assertEquals(1,rings)
        assertTrue(base.taps.isEmpty())
    }

    @Test fun allWritesAndScrollingAreDenied() = runTest {
        for (command in GadgetTools.mutations) {
            val answer = dispatcher.handle(command, buildJsonObject { put("label","Display") })
            assertEquals(JsonPrimitive("not_sent"),answer.getValue("payload").jsonObject["delivery"],command)
        }
        assertTrue(base.taps.isEmpty() && base.globals.isEmpty() && base.launched.isEmpty())
    }

    @Test fun planUsesSameValidationForNativeJsonAndString() = runTest {
        policy = OwnerPolicy()
        val steps = """[{"action":"see","label":"Display"}]"""
        for (input in listOf(JsonPrimitive(steps), Json.parseToJsonElement(steps))) {
            val reply = dispatcher.handle("phone.run", buildJsonObject { put("plan",input) })
            assertEquals(JsonPrimitive(true), reply.getValue("payload").jsonObject["plan_verified"])
        }
        val invalid = """[{"action":"tap","label":"Display"},{"action":"unknown"}]"""
        val result = dispatcher.handle("phone.run", buildJsonObject { put("plan",Json.parseToJsonElement(invalid)) })
        assertEquals(JsonPrimitive(false),result["ok"])
        assertTrue(base.taps.isEmpty())
        val health = dispatcher.handle("device.health", buildJsonObject {})
        val metrics = health.getValue("payload").jsonObject.getValue("metrics").jsonObject
        assertEquals(JsonPrimitive(3), metrics["plan_calls"])
        assertEquals(JsonPrimitive(2), metrics["plan_verified_count"])
    }

    @Test fun ownerTouchForcesANewObservationInGuideMode() = runTest {
        val first = target(observe())
        dispatcher.requireResync()
        dispatcher.stopAll()
        val interrupted = dispatcher.handle("phone.highlight", first)
        assertEquals(JsonPrimitive(true),interrupted.getValue("payload").jsonObject["require_replan"])
        assertEquals(0,rings)
        assertEquals(JsonPrimitive(true),dispatcher.handle("phone.highlight",target(observe()))["ok"])
        policy = policy.copy(paused = true)
        assertEquals(JsonPrimitive(false),dispatcher.handle("phone.highlight",first)["ok"])
        assertEquals(1,rings)
    }

    @Test fun advertisedPagesAndRecipesAreExecutable() {
        assertEquals(2, StructuredPlan.parse(DeviceGuide.example).steps.size)
        for (page in SystemPage.entries) {
            assertEquals(page, SystemPage.parse(page.wire))
            assertTrue(page.wire in GadgetTools.commands.getValue("phone.open").toString())
            StructuredPlan.parse("""[{"action":"open_page","page":"${page.wire}"}]""")
        }
        assertNull(SystemPage.fromOpenName("Print"))
        assertEquals(SystemPage.PRINT, SystemPage.fromOpenName("打印设置"))
        assertEquals(SystemPage.CAST, SystemPage.parse("キャスト設定"))
    }
}
