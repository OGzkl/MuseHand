package gg.ogzkl.musehand.core.command

import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class MuseExecutionReplayTest {
    private val clock = FakeClock()
    private val device = FakePhone(clock).apply { show("Details" to (90.0 to 190.0)) }
    private val events = mutableListOf<String>()
    private val phone = object : PhoneActions by device, PageObserver {
        override fun accepts(target: ScreenItem?) = true
        override fun forget() { events += "forget" }
        override fun completed(command: String, ok: Boolean, attempted: Boolean, needsFollowup: Boolean) {
            events += "$command/$ok/$attempted/$needsFollowup"
        }
    }
    private var policy = OwnerPolicy()
    private val core = PhoneDispatcher(phone, clock, owner = { policy })
    private val tap = Json.parseToJsonElement("""{"operation_id":"case1","label":"Details"}""").jsonObject

    @Test fun replayAfterSteering() = runTest {
        core.steer()
        val first = core.handlePaired("node/vm","phone.tap",tap)
        assertEquals(JsonPrimitive(false),first["ok"])
        val payload = first.getValue("payload").jsonObject
        for (key in listOf("resynced","steering_realigned","require_replan","previous_actions_invalid"))
            assertEquals(JsonPrimitive(true),payload[key])
        assertTrue(device.taps.isEmpty())
        assertEquals(listOf("forget","forget","phone.tap/false/false/true"),events)
    }

    @Test fun replayLostReplyAndScopeChange() = runTest {
        device.onTap = { _, _ -> device.show("Opened" to (80.0 to 140.0)) }
        core.handlePaired("node/vm","phone.tap",tap)
        core.markReplyLost("node/vm","case1")
        val before = events.toList()
        val replay = core.handlePaired("node/vm","phone.tap",tap)
        assertEquals(JsonPrimitive(true),replay.getValue("payload").jsonObject["replayed"])
        assertEquals(before,events)
        assertEquals(listOf(90.0 to 190.0),device.taps)
        val other = core.handlePaired("node/other","phone.operation",buildJsonObject { put("operation_id","case1") })
        assertEquals(JsonPrimitive("verify_only_do_not_resubmit"),other.getValue("payload").jsonObject["next"])
    }

    @Test fun pausedBeforeAdmission() = runTest {
        policy = OwnerPolicy(paused = true)
        val result = core.handle("phone.tap",tap)
        assertEquals(JsonPrimitive("not_sent"),result.getValue("payload").jsonObject["delivery"])
        assertTrue(events.isEmpty())
        assertTrue(device.taps.isEmpty())
    }
}
