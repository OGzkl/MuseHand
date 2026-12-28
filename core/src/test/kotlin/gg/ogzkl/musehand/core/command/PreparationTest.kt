package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import kotlin.test.*

class PreparationTest {
    private val items = List(24) { ScreenItem("Row $it", 1.0, it * 10.0, 10.0, it * 10.0 + 9, clickable = true) }
    private val snap = ScreenSnapshot(400.0, 800.0, items, "example")

    @Test fun allStrategiesPreserveOutcomesOverRepeatedCalls() = kotlinx.coroutines.test.runTest {
        for (mode in PrepMode.entries) {
            val clock = FakeClock()
            val phone = FakePhone(clock)
            phone.items.addAll(items)
            val p = Preparation({ mode }, { true }, {}, { _, _, _ -> })
            val dispatcher = PhoneDispatcher(phone, clock, preparation = p)
            try {
                repeat(200) { n ->
                    val args = kotlinx.serialization.json.JsonObject(mapOf(
                        "label" to kotlinx.serialization.json.JsonPrimitive("Row " + n % 24),
                        "expect_text" to kotlinx.serialization.json.JsonPrimitive("ROW 1"),
                        "expect_gone" to kotlinx.serialization.json.JsonPrimitive("absent"),
                    ))
                    val result = dispatcher.handle("phone.tap", args)
                    assertEquals("true", result["ok"].toString())
                    assertEquals(5.5 to (n % 24 * 10.0 + 4.5), phone.taps.last())
                }
                assertEquals(200, phone.taps.size)
            } finally { p.cancel() }
        }
    }

    @Test fun commandLocalFoldCacheReusesWithinCommandAndClearsAfter() {
        val cache = ScreenText.FoldCache(enabled = true)
        assertEquals("row 2", cache.fold("  ＲＯＷ　２ "))
        assertEquals(listOf(items[2]), cache.exactMatches(items, listOf("ROW 2")))
        cache.clear()
        val disabled = ScreenText.FoldCache(enabled = false)
        assertEquals(listOf(items[2]), disabled.exactMatches(items, listOf("ROW 2")))
    }

    @Test fun shadowAndBaselineDoNotWarmAndShadowOnlyRecordsPredictions() {
        for (mode in listOf(PrepMode.BASELINE, PrepMode.SHADOW)) {
            val events = mutableListOf<String>()
            val p = Preparation({ mode }, { true }, { fail("warm") }, { e, _, _ -> events.add(e) })
            p.arrive("phone.open")
            p.prepare(snap.copy(items = emptyList()), 1, 1)
            p.arrive("phone.screen")
            assertEquals(mode == PrepMode.SHADOW, "prediction_hit" in events)
            p.cancel()
        }
    }

    @Test fun guardedPlansPreserveMatchingAndRejectStaleTargets() {
        val p = Preparation({ PrepMode.L2 }, { true }, {}, { _, _, _ -> })
        val ahead = PlanLookahead(p)
        val labels = listOf("ROW 2")
        ahead.advance(listOf(Step.Home, Step.Tap(labels)), 0)
        assertEquals(ScreenText.exactMatches(items, labels), ahead.match(items, labels))
        assertTrue(ahead.match(items.drop(3), labels).isEmpty())
        p.cancel()
    }
}
