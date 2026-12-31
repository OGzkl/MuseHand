// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.RunReport.Reason
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*

class RegionStabilityTrackBTest {
    private val pkg = "com.shop.app"

    private fun obsOf(
        snap: ScreenSnapshot,
        readEnd: Long,
        sampleId: Long,
        source: SnapshotSource = SnapshotSource.FRESH_READ,
        window: Int = 1,
        eventBefore: Long = 100L,
        eventAfter: Long = 200L,
    ) = ObservedSnapshot(
        snap = snap,
        readStart = readEnd - 5L,
        readEnd = readEnd,
        eventBefore = eventBefore,
        eventAfter = eventAfter,
        pkg = snap.packageName,
        visible = snap.visiblePackages,
        windowBefore = window,
        windowAfter = window,
        rotationBefore = 0,
        rotationAfter = 0,
        touchBefore = 0L,
        touchAfter = 0L,
        structural = TreeSignature.structural(snap),
        sampleId = sampleId,
        source = source,
    )

    @Test
    fun regionTargetKeyAndPairStableRequireDistinctLiveSameCandidate() {
        val clock = FakeClock(1_000L)
        val phone = FakePhone(clock).apply { this.pkg = this@RegionStabilityTrackBTest.pkg; windowValue = 1 }
        val itemA = ScreenItem("立即抢购", 20.0, 200.0, 200.0, 260.0, clickable = true, resourceId = "id/buy", listKey = "list", row = 0, app = pkg, windowId = 1)
        val itemAMinorDrift = itemA.copy(top = 204.0, bottom = 264.0)
        val itemBDiffRow = itemA.copy(row = 3, top = 500.0, bottom = 560.0)
        val snapA = ScreenSnapshot(400.0, 800.0, listOf(itemA), packageName = pkg, activeWindow = 1)
        val snapDrift = ScreenSnapshot(400.0, 800.0, listOf(itemAMinorDrift), packageName = pkg, activeWindow = 1)
        val snapB = ScreenSnapshot(400.0, 800.0, listOf(itemBDiffRow), packageName = pkg, activeWindow = 1)

        val keyA = RegionTargetKey.of(itemA, pkg, 1)
        val keyDrift = RegionTargetKey.of(itemAMinorDrift, pkg, 1)
        val keyB = RegionTargetKey.of(itemBDiffRow, pkg, 1)
        assertTrue(keyA.sameCandidate(keyDrift))
        assertFalse(keyA.sameCandidate(keyB))

        val o1 = obsOf(snapA, 1_000L, sampleId = 1L)
        val o2 = obsOf(snapDrift, 1_080L, sampleId = 2L)
        val oSameId = obsOf(snapA, 1_080L, sampleId = 1L)
        val oPreview = obsOf(snapA, 1_080L, sampleId = 3L, source = SnapshotSource.PREVIEW_CACHE)
        val o3 = obsOf(snapB, 1_080L, sampleId = 4L)

        // Two distinct fresh samples of same candidate pass.
        assertTrue(RegionStability.pairStable(o1, o2, keyA, keyDrift, phone))
        // Re-reading the exact same sampleId fails (#19).
        assertFalse(RegionStability.pairStable(o1, oSameId, keyA, keyA, phone))
        // PREVIEW_CACHE fails (#19).
        assertFalse(RegionStability.pairStable(o1, oPreview, keyA, keyA, phone))
        // List refresh swapping row A for same-text row B fails (#19).
        assertFalse(RegionStability.pairStable(o1, o3, keyA, keyB, phone))
    }

    @Test
    fun unoccludedAndPageSafeBlockOverlaysDialogsLoadingAndPassword() {
        val clock = FakeClock(1_000L)
        val phone = FakePhone(clock).apply { this.pkg = this@RegionStabilityTrackBTest.pkg; windowValue = 1 }
        val target = ScreenItem("领取", 40.0, 200.0, 200.0, 260.0, clickable = true, app = pkg, windowId = 1)
        val parentCard = ScreenItem("", 10.0, 180.0, 380.0, 300.0, clickable = false, app = pkg, windowId = 1)
        val cleanSnap = ScreenSnapshot(400.0, 800.0, listOf(parentCard, target), packageName = pkg, activeWindow = 1)
        assertTrue(RegionStability.unoccluded(cleanSnap, target))
        assertTrue(RegionStability.pageSafe(obsOf(cleanSnap, 1_000L, 10L), phone))

        // Overlay banner covering target fails unoccluded.
        val overlay = ScreenItem("广告", 30.0, 190.0, 220.0, 270.0, clickable = true, resourceId = "id/overlay_banner", app = pkg, windowId = 1)
        assertFalse(RegionStability.unoccluded(cleanSnap.copy(items = cleanSnap.items + overlay), target))

        // Loading indicator fails pageSafe.
        val loading = cleanSnap.copy(items = cleanSnap.items + ScreenItem("", 180.0, 400.0, 220.0, 440.0, role = "ProgressBar", app = pkg, windowId = 1))
        assertFalse(RegionStability.pageSafe(obsOf(loading, 1_000L, 11L), phone))

        // Password field fails pageSafe.
        val pwd = cleanSnap.copy(items = cleanSnap.items + ScreenItem("", 20.0, 400.0, 200.0, 450.0, password = true, app = pkg, windowId = 1))
        assertFalse(RegionStability.pageSafe(obsOf(pwd, 1_000L, 12L), phone))
    }

    @Test
    fun planChecksAcceptsStableTargetUnderTickingCountdownAndRejectsRowSwap() = runBlocking {
        val clock = FakeClock(1_000L)
        val base = FakePhone(clock).apply { this.pkg = this@RegionStabilityTrackBTest.pkg; windowValue = 1 }
        val diag = InputDiagnostics()
        var tick = 59
        // Ticking countdown mutates event timestamp during every snapshot so full-page freshness fails!
        val phone = object : PhoneActions by base {
            override val diagnostics: InputDiagnostics = diag
            override suspend fun snapshot(): ScreenSnapshot {
                val timer = ScreenItem("02:${tick--}", 20.0, 60.0, 140.0, 100.0, app = pkg, windowId = 1)
                val target = ScreenItem("加入购物车", 40.0, 500.0, 320.0, 560.0, clickable = true, resourceId = "id/add_cart", app = pkg, windowId = 1)
                clock.now += 15L
                base.lastEvent = clock.now
                return ScreenSnapshot(400.0, 800.0, listOf(timer, target), packageName = pkg, activeWindow = 1)
            }
        }
        val checks = PlanChecks(phone, clock, null, VerificationMemory(), {}, phone::snapshot)
        checks.verify(
            labels = listOf("加入购物车"),
            baseline = 999,
            limit = 2_000L,
            interval = 50L,
            previous = null,
            allowRecovery = false,
            requireStable = true,
        ) { snap -> ScreenText.exactMatches(snap.readEvidence(pkg), listOf("加入购物车")).isNotEmpty() }
        assertEquals("true", diag.snapshot()["region_stable"])

        // List refresh swapping row index on every sample must NOT pass region stability!
        diag.reset()
        var rowSwap = 0
        val swappingPhone = object : PhoneActions by base {
            override val diagnostics: InputDiagnostics = diag
            override suspend fun snapshot(): ScreenSnapshot {
                val r = rowSwap++
                val timer = ScreenItem("01:5$r", 20.0, 60.0, 140.0, 100.0, app = pkg, windowId = 1)
                val swapped = ScreenItem("同名商品", 40.0, 200.0 + r * 90.0, 320.0, 260.0 + r * 90.0, clickable = true, listKey = "feed", row = r, app = pkg, windowId = 1)
                clock.now += 15L
                base.lastEvent = clock.now
                return ScreenSnapshot(400.0, 800.0, listOf(timer, swapped), packageName = pkg, activeWindow = 1)
            }
        }
        val swapChecks = PlanChecks(swappingPhone, clock, null, VerificationMemory(), {}, swappingPhone::snapshot)
        val stop = assertFailsWith<PlanExecutor.Stop> {
            swapChecks.verify(
                labels = listOf("同名商品"),
                baseline = 999,
                limit = 250L,
                interval = 50L,
                previous = null,
                allowRecovery = false,
                requireStable = true,
            ) { snap -> ScreenText.exactMatches(snap.readEvidence(pkg), listOf("同名商品")).isNotEmpty() }
        }
        assertEquals(Reason.NOT_SEEN, stop.reason)
        assertNull(diag.snapshot()["region_stable"])
    }

    @Test
    fun readPolicyDoesNotMarkStaleWhenRegionStableIsTrue() {
        val clock = FakeClock(1_000L)
        val base = FakePhone(clock).apply { this.pkg = this@RegionStabilityTrackBTest.pkg; windowValue = 1 }
        val diag = InputDiagnostics()
        val phone = object : PhoneActions by base { override val diagnostics: InputDiagnostics = diag }
        val policy = ReadPolicy(phone, clock, null)
        val params = buildJsonObject { put("label", "加入购物车") }
        val staleResult = buildJsonObject {
            put("ok", JsonPrimitive(false))
            put("error", JsonPrimitive("screen changed while reading; stale target"))
            put("payload", buildJsonObject {})
        }

        // Without region_stable -> ReadPolicy attaches next_read(reason=stale).
        val normal = policy.finished("phone.tap", staleResult, current = true, params = params)
        val normalNext = normal["payload"]?.let { (it as? kotlinx.serialization.json.JsonObject)?.get("next_read") }
        assertNotNull(normalNext)

        // With region_stable = true -> ReadPolicy suppresses stale misattribution (#19).
        diag.mark("region_stable", true)
        val suppressed = policy.finished("phone.tap", staleResult, current = true, params = params)
        val suppressedNext = suppressed["payload"]?.let { (it as? kotlinx.serialization.json.JsonObject)?.get("next_read") }
        assertNull(suppressedNext)
    }
}