// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand

import gg.ogzkl.musehand.a11y.ObservationBudget
import gg.ogzkl.musehand.a11y.ObservationBuffer
import gg.ogzkl.musehand.core.command.*
import java.time.Duration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
class ObservationBufferTrackCTest {

    private fun fakeBase(
        snapProvider: () -> ScreenSnapshot?,
        inputEpochProvider: () -> Long,
        diag: InputDiagnostics = InputDiagnostics(),
    ): PhoneActions = object : PhoneActions {
        override val diagnostics = diag
        override fun readiness() = Readiness(true, 36, true, true)
        override fun lastEventMs() = 100L
        override fun displaySizeDp() = Point(400.0, 800.0)
        override fun activePackage() = "demo"
        override fun visiblePackages() = setOf("demo")
        override fun windowId() = 1
        override fun inputEpoch() = inputEpochProvider()
        override suspend fun snapshot() = snapProvider()
        override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?) = "click_action"
        override suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, durationMs: Long, fling: Boolean) = true
        override suspend fun global(action: GlobalAction) = true
        override suspend fun scroll(forward: Boolean) = true
        override suspend fun launcherApps() = emptyList<LauncherApp>()
        override suspend fun launch(app: LauncherApp) = true
        override fun homePackages() = emptySet<String>()
        override suspend fun screenshot(request: ShotRequest) = Screenshot.Unavailable("unused")
        override suspend fun focusedField(): TextField? = null
        override suspend fun reread(field: TextField): TextField? = null
        override suspend fun setText(field: TextField, value: String, caret: Int) = true
        override suspend fun paste(field: TextField, text: String, replaceAll: Boolean) = true
        override suspend fun imeCommit(field: TextField, text: String, replaceAll: Boolean) = true
        override suspend fun enter(field: TextField) = "enter"
        override suspend fun key(action: KeyAction, field: TextField?) = "key"
    }

    @Test
    fun budgetTracksRealNetBenefitAndResetNeverErasesNegativeHistory() {
        val budget = ObservationBudget()
        assertFalse(budget.hasPositiveNetBenefit(minSamples = 3))

        // Record negative net benefit across 3 samples.
        repeat(3) {
            budget.recordPrepCost(40L)
            budget.recordInvalidation(20L)
        }
        budget.recordContention(30L)
        val m = budget.metrics()
        assertEquals(3, m.samples)
        assertEquals(120L, m.prepCostMs)
        assertEquals(30L, m.contentionMs)
        assertEquals(60L, m.invalidationLossMs)
        assertEquals(-210L, m.netBenefitMs)
        assertFalse(budget.hasPositiveNetBenefit(3))
        assertTrue(budget.shouldThrottlePrefetch(3))

        // reset() clears only short-term cooldown, preserving negative history.
        budget.feedback(1000L, false)
        budget.feedback(1000L, false)
        budget.feedback(1000L, false)
        assertFalse(budget.allows(1100L))
        budget.reset()
        assertTrue(budget.allows(1100L))
        assertEquals(-210L, budget.metrics().netBenefitMs)
        assertTrue(budget.shouldThrottlePrefetch(3))

        // Large real reuse savings turn net benefit positive.
        budget.recordReuse(300L)
        assertTrue(budget.hasPositiveNetBenefit(3))
        assertFalse(budget.shouldThrottlePrefetch(3))

        // resetAll() clears everything.
        budget.resetAll()
        assertEquals(0, budget.metrics().samples)
        assertEquals(0L, budget.metrics().netBenefitMs)
    }

    @Test
    fun bufferDetachesRefsInvalidatesOnInputStartingDisconnectAndInputEpoch() = runBlocking {
        val liveItem = ScreenItem("首页", 10.0, 100.0, 180.0, 150.0, clickable = true, app = "demo", windowId = 1, ref = Any())
        var curSnap = ScreenSnapshot(400.0, 800.0, listOf(liveItem), "demo", visiblePackages = setOf("demo"), activeWindow = 1)
        var curInputEpoch = 1L
        val diag = InputDiagnostics()
        val base = fakeBase({ curSnap }, { curInputEpoch }, diag)
        val eventFlow = MutableStateFlow(100L)
        val buf = ObservationBuffer(
            base = base,
            eligible = { true },
            generation = { 1L },
            allowed = { true },
            serviceEvents = { eventFlow },
            refresh = {},
            confirmingAction = { false },
        )

        // warmListening detaches live refs and exposes PREVIEW_CACHE via latestObservation().
        buf.warmListening()
        val clock = object : Clock {
            override fun nowMs() = android.os.SystemClock.uptimeMillis()
            override suspend fun sleep(ms: Long) {}
        }
        val obs = ObservedSnapshot.capture(buf, clock) { buf.preview() }
        assertNotNull(obs)
        assertTrue(obs!!.snap.items.all { it.ref == null })
        assertEquals(SnapshotSource.PREVIEW_CACHE, obs.source)
        assertTrue(obs.detached)
        assertFalse(obs.canAuthorizeWrite(buf, clock.nowMs()))
        assertFalse(obs.canVerifyAction(buf, clock.nowMs(), actionInputEpoch = 1L))

        // inputStarting clears listeningSlot & lastObservation and accounts invalidation.
        buf.warmListening()
        buf.inputStarting()
        assertNull(buf.latestObservation())
        assertNull(buf.preview())
        assertTrue(buf.budgetMetrics().invalidations >= 1)

        // inputEpoch change invalidates warmListening cache.
        buf.warmListening()
        curInputEpoch = 2L
        assertNull(buf.preview())

        // onDisconnected invalidates caches immediately.
        buf.warmListening()
        buf.onDisconnected()
        assertNull(buf.preview())
        assertNull(buf.latestObservation())

        // Accepts rejects incomplete snapshot after phone.screen (fresh buffer with clean budget).
        val logged = mutableListOf<String>()
        val freshBuf = ObservationBuffer(base = base, eligible = { true }, generation = { 1L }, allowed = { true }, report = { e, _, _ -> logged += e }, serviceEvents = { eventFlow }, refresh = {}, confirmingAction = { false })
        val active = MutableStateFlow(true)
        val job = freshBuf.watch(this, active)
        try {
            kotlinx.coroutines.withTimeout(3000) { while ("window_open" !in logged) kotlinx.coroutines.delay(10) }
            ShadowSystemClock.advanceBy(Duration.ofMillis(200))
            assertNotNull(freshBuf.snapshot())
            ShadowSystemClock.advanceBy(Duration.ofMillis(150))
            assertNotNull(freshBuf.snapshot())
            freshBuf.completed("phone.screen", ok = true, attempted = false)
            curSnap = curSnap.copy(incomplete = true)
            assertNotNull(freshBuf.snapshot())
            assertFalse(freshBuf.accepts(liveItem))
        } finally {
            active.value = false
            job.cancel()
        }
    }
}