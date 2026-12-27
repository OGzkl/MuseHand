package gg.neighbor.musedive.core.command

import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class UpgradeRegressionTest {
    private val clock = FakeClock()
    private val phone = FakePhone(clock)
    private val dispatcher = PhoneDispatcher(phone, clock)
    private fun args(vararg pairs: Pair<String, String>) =
        JsonObject(pairs.associate { it.first to JsonPrimitive(it.second) })
    private fun JsonObject.body() = getValue("payload").jsonObject
    private fun JsonObject.str(k: String) = getValue(k).jsonPrimitive.content
    private fun rows() {
        repeat(18) { i ->
            val top = 40.0 * i
            phone.items.add(ScreenItem("Product $i", 0.0, top, 110.0, top + 32, clickable = true))
        }
    }

    @Test fun actionPatchReconstructsPageAndRebindsAllRefs() = runTest {
        rows()
        val dsl = "format" to "dsl"
        val page = dispatcher.handle("phone.screen", args(dsl)).body()
        val id = page.str("observation_id")
        phone.onTap = { _, _ -> phone.items[3] = phone.items[3].copy(text = "updated") }
        val action = dispatcher.handle("phone.tap", args(dsl, "ref" to "@4", "observation_id" to id,
            "since_observation_id" to id)).body()
        assertFalse("texts" in action || "screen_dsl" in action)
        val delta = action.getValue("dsl_delta").jsonObject
        assertEquals(id, delta.str("base_observation_id"))
        val lines = page.str("screen_dsl").lines().toMutableList()
        val start = delta.str("start").toInt()
        repeat(delta.str("delete").toInt()) { lines.removeAt(start) }
        lines.addAll(start, delta.getValue("insert").jsonArray.map { it.jsonPrimitive.content })
        assertTrue(lines[3].contains("updated"))
        val again = dispatcher.handle("phone.tap", args("ref" to "@1", "observation_id" to action.str("observation_id")))
        assertEquals("true", again.str("ok"))
        assertTrue("texts" in again.body())
        assertEquals(lines, dispatcher.handle("phone.screen", args(dsl)).body().str("screen_dsl").lines())
    }

    @Test fun patchFallsBackOnWrongExpiredOrTruncatedBase() = runTest {
        rows()
        suspend fun page(id: String) = dispatcher.handle("phone.screen", args("format" to "dsl",
            "since_observation_id" to id)).body()
        val first = page("missing")
        assertTrue("screen_dsl" in first)
        val second = page(first.str("observation_id"))
        assertTrue("dsl_delta" in second)
        clock.sleep(10001)
        assertTrue("screen_dsl" in page(second.str("observation_id")))
        val short = dispatcher.handle("phone.screen", buildJsonObject {
            put("format","dsl")
            put("row_limit", 3)
        }).body()
        assertEquals("true", short.str("truncated"))
        assertEquals(3, short.str("screen_dsl").lines().size)
        assertTrue("screen_dsl" in page(short.str("observation_id")))
    }

    @Test fun repeatedSubmitWithNewIdStopsBeforeInput() = runTest {
        phone.show("Send" to (80.0 to 80.0))
        val p = args("label" to "Send")
        assertEquals("true", dispatcher.handle("phone.tap", p).str("ok"))
        val rejected = dispatcher.handle("phone.tap", p)
        assertEquals("false", rejected.str("ok"))
        assertEquals("not_sent", rejected.body().str("delivery"))
        assertEquals(1, phone.taps.size)
    }

    @Test fun unchangedSwipeIsNotProofOfBoundary() = runTest {
        rows()
        val out = dispatcher.handle("phone.swipe", args("direction" to "down")).body()
        assertEquals("false", out.str("boundary_confirmed"))
        assertEquals("false", out.str("goal_verified"))
    }

    @Test fun confirmationRequiresFreshScrollEvidence() = runTest {
        rows()
        val source = object : PhoneActions by phone {
            override suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double,
                                       durationMs: Long, fling: Boolean) = true
            override fun scrollEvidence() = ScrollEvidence(activePackage()!!, windowId(), clock.nowMs(), 500, 500)
        }
        val out = PhoneDispatcher(source, clock).handle("phone.swipe", args("direction" to "down")).body()
        assertEquals("true", out.str("boundary_confirmed"))
    }

    @Test fun feedbackDetectsRoundTrips() = runTest {
        rows()
        phone.onTap = { _, _ -> phone.items[0] = phone.items[0].copy(
            text = if (phone.items[0].text == "Product 0") "Details" else "Product 0") }
        repeat(4) { i ->
            val out = dispatcher.handle("phone.tap", args("label" to phone.items[0].text)).body()
            assertEquals("false", out.str("goal_verified"))
            if (i == 3) assertEquals("repeated_cycle_replan", out.str("loop_warning"))
        }
    }

    @Test fun messagesAreBoundedBySequenceAndPackage() {
        val q = TransientMessages()
        q.add("a", "Earlier", 50)
        val mark = q.sequence
        q.add("a", "Copied", 50)
        assertEquals(listOf("Copied (-0.0s)"), q.read("a", 50, mark))
        assertTrue(q.read("b", 50, mark).isEmpty())
        assertTrue(q.read("a", 5050, mark).isEmpty())
    }

    @Test fun multiLineEvidenceSeparatesAmountsAndOppositeStates() {
        assertEquals("¥199", ConsistencyAudit.evidence("¥19", listOf("Offer", "¥199")))
        assertTrue(ConsistencyAudit.contradicts("允许", "不允许"))
        assertEquals("off", ConsistencyAudit.evidence("on", listOf("Bluetooth", "off")))
        assertNull(ConsistencyAudit.evidence("on", listOf("on", "off")))
    }

    @Test fun exactSettingRoutesOnly() {
        assertEquals(SystemPage.LANGUAGE, SystemPage.parse("language"))
        assertEquals(SystemPage.SYNC, SystemPage.parse("sync"))
        assertNull(SystemPage.parse("sync?extra=1"))
    }
}
