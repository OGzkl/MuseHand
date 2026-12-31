// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import kotlin.test.*
import kotlinx.serialization.json.JsonElement

class PreparationRolloutTrackCTest {

    @Test
    fun switchesCompatibilityTripsAndBaselineRollout() {
        // Legacy 5-arg constructor stays 100% compatible.
        val legacy = Preparation.Switches(
            ocrWarmup = true,
            planLookahead = false,
            expectCompile = true,
            textCache = true,
            adaptiveWait = false,
        )
        assertEquals(RolloutStage.ENABLED, legacy.unifiedSnapshot)
        assertEquals(RolloutStage.ENABLED, legacy.singleAdvice)

        var mode = PrepMode.AUTO
        var sw = Preparation.Switches(
            explicitSwipePolicy = RolloutStage.SHADOW_COMPARE,
            filterVerify = RolloutStage.ENABLED,
        )
        val events = mutableListOf<Pair<String, String>>()
        val prep = Preparation(
            mode = { mode },
            allowed = { true },
            warm = {},
            report = { e, t, _ -> events += e to t },
            switches = { sw },
        )
        try {
            assertEquals(RolloutStage.SHADOW_COMPARE, prep.stageFor("explicit_swipe_policy"))
            assertEquals(RolloutStage.ENABLED, prep.stageFor("filter_verify"))

            // Safety trip immediately forces capability OFF.
            prep.tripCapability("filter_verify", SafetyTripReason.PREMATURE_SUCCESS)
            assertEquals(RolloutStage.OFF, prep.stageFor("filter_verify"))
            assertTrue(events.any { it.first == "safety_trip" && "filter_verify:premature_success" in it.second })

            // Tripping ocr_warmup disables smartVision immediately.
            prep.tripCapability("ocr_warmup", SafetyTripReason.WRONG_SUBMIT)
            assertFalse(prep.smartVision())

            // Resetting trips restores configured rollout stage.
            prep.resetTrips()
            assertEquals(RolloutStage.ENABLED, prep.stageFor("filter_verify"))
            assertTrue(prep.smartVision())

            // BASELINE forces every capability OFF.
            mode = PrepMode.BASELINE
            assertEquals(RolloutStage.OFF, prep.stageFor("filter_verify"))
            assertEquals(RolloutStage.OFF, prep.stageFor("explicit_swipe_policy"))
        } finally {
            prep.cancel()
        }
    }

    @Test
    fun stageWaitBudgetUsesPercentilesNeverShortensWaitAndFallsBackSafely() {
        var mode = PrepMode.AUTO
        var sw = Preparation.Switches(adaptiveWait = true)
        val prep = Preparation({ mode }, { true }, {}, { _, _, _ -> }, switches = { sw })
        try {
            val tap = Step.Tap(listOf("确定"))
            val waitStep = Step.Wait(2.0)

            // Sparse samples (<4) fall back to min(defaultMs, remainingMs).
            repeat(3) { prep.recordWaitSample(tap, PageDynamics.SETTINGS, 80L) }
            assertEquals(1500L, prep.stageBudgetMs(tap, PageDynamics.SETTINGS, 1500L, 4000L))
            assertEquals(900L, prep.stageBudgetMs(tap, PageDynamics.SETTINGS, 1500L, 900L))

            // Enough fast samples allow safe shortened budget bounded by floor & cap.
            prep.recordWaitSample(tap, PageDynamics.SETTINGS, 90L)
            prep.recordWaitSample(tap, PageDynamics.SETTINGS, 100L)
            val learned = prep.stageBudgetMs(tap, PageDynamics.SETTINGS, 1500L, 4000L)
            assertTrue(learned in 250L until 1500L, "expected tightened budget, got $learned")

            // Step.Wait is NEVER shortened.
            assertEquals(2000L, prep.stageBudgetMs(waitStep, PageDynamics.SETTINGS, 2000L, 5000L))

            // Unobserved PageDynamics still falls back to cap.
            assertEquals(1500L, prep.stageBudgetMs(tap, PageDynamics.COUNTDOWN, 1500L, 4000L))

            // Disabling adaptiveWait or entering BASELINE falls back immediately.
            sw = Preparation.Switches(adaptiveWait = false)
            assertEquals(1500L, prep.stageBudgetMs(tap, PageDynamics.SETTINGS, 1500L, 4000L))
            sw = Preparation.Switches(adaptiveWait = true)
            mode = PrepMode.BASELINE
            assertEquals(1500L, prep.stageBudgetMs(tap, PageDynamics.SETTINGS, 1500L, 4000L))
        } finally {
            prep.cancel()
        }
    }

    @Test
    fun ocrWarmBenefitGateUsesRealMeasurementsAndNeverBypassesWithoutDiag() {
        val events = mutableListOf<String>()
        var warmRuns = 0
        val prep = Preparation(
            mode = { PrepMode.AUTO },
            allowed = { true },
            warm = {
                warmRuns++
                Thread.sleep(15)
            },
            report = { e, _, _ -> events += e },
        )
        try {
            // Cold start has 0 synthetic prior (neither fake +180L nor fake negative).
            assertEquals(0L, prep.estimatedNetBenefitMs())

            // Trigger one warm and cancel it -> real wasted cost makes net benefit negative.
            val emptySnap = ScreenSnapshot(400.0, 800.0, emptyList(), "com.demo.app", visualFallbackSuggested = true)
            prep.arrive("phone.screen", d = null)
            prep.prepare(emptySnap, generation = 1L, touch = 1L)
            Thread.sleep(80)
            prep.cancel()
            assertTrue(prep.estimatedNetBenefitMs() < 0L, "expected negative net benefit after wasted warm")

            // Subsequent prepare WITH diag == null must STILL enforce benefit gate (never bypass!).
            prep.arrive("phone.screen", d = null)
            prep.prepare(emptySnap, generation = 2L, touch = 1L)
            assertTrue("prep_skipped_low_benefit" in events)

            // A late callback for a cancelled preparation cannot manufacture savings.
            prep.recordOcrWarmConsumed(actualSavedMs = 200L)
            assertTrue(prep.estimatedNetBenefitMs() < 0L)
        } finally {
            prep.cancel()
        }
    }

    @Test
    fun taskAdviceShadowCompareRecordsDiffWithoutChangingOutput() {
        val diffs = mutableListOf<Triple<String, String, String>>()
        val advice = TaskAdvice(
            stageProvider = { cap -> if (cap == "explicit_swipe_policy") RolloutStage.SHADOW_COMPARE else RolloutStage.ENABLED },
            onShadowDiff = { cap, base, cand -> diffs += Triple(cap, base, cand) },
        )
        advice.goal("搜索《星空》然后下滑2次", null)
        // Under SHADOW_COMPARE, output stays on legacy baseline (blocked), while diff is recorded.
        assertFalse(advice.canPrepareSearch())
        assertTrue(diffs.any { it.first == "explicit_swipe_policy" && it.second == "blocked" && it.third == "search_allowed" })

        // Filter verify SHADOW_COMPARE also records diff without altering output.
        val clock = FakeClock(1000L)
        val phone = FakePhone(clock).apply { pkg = "com.demo.app" }
        val filterDiffs = mutableListOf<Triple<String, String, String>>()
        val filterAdvice = TaskAdvice(
            stageProvider = { cap -> if (cap == "filter_verify") RolloutStage.SHADOW_COMPARE else RolloutStage.ENABLED },
            onShadowDiff = { cap, base, cand -> filterDiffs += Triple(cap, base, cand) },
        )
        filterAdvice.goal("收集日本前10", 10)
        // "日本" only in a list item -> legacy sees labels["日本"]==1, strict rejects because listKey != null.
        val snap = ScreenSnapshot(
            390.0, 820.0,
            listOf(
                ScreenItem("日本", 10.0, 180.0, 360.0, 260.0, app = phone.pkg, windowId = 1, listKey = "root/1"),
                ScreenItem("星辰(2003) · 9.5 · A", 10.0, 280.0, 360.0, 360.0, app = phone.pkg, windowId = 1, listKey = "root/1"),
                ScreenItem("白云(2005) · 9.4 · B", 10.0, 460.0, 360.0, 540.0, app = phone.pkg, windowId = 1, listKey = "root/1"),
            ),
            phone.pkg, activeWindow = 1,
        )
        val out = mutableMapOf<String, JsonElement>()
        filterAdvice.begin("phone.screen", null)
        filterAdvice.attach(snap, out, OwnerPolicy(), phone, 1000L)
        assertTrue(filterDiffs.any { it.first == "filter_verify" && it.second == "true" && it.third == "false" })
    }
}