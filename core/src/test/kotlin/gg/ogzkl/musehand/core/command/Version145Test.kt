// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Version145Test {
    @Test
    fun settleReusesFirstProbeWhenSettledAndUnchanged() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply {
            speed = ActionSpeed.BALANCED
            show("旧页面" to (100.0 to 100.0))
        }
        val beforeSig = TreeSignature.structural(phone.snapshot())
        val start = clock.now
        // Simulate an event at t+85 ms (ready = 260 ms); probe #1 fires at t+185 ms and takes 160 ms (finishing at t+345 ms >= 260 ms).
        clock.sleep(85)
        phone.show("新页面" to (100.0 to 100.0))
        phone.changed()
        var snapshots = 0
        val diag = InputDiagnostics()
        val slowReadPhone = object : PhoneActions by phone {
            override val diagnostics = diag
            override suspend fun snapshot(): ScreenSnapshot {
                snapshots++
                clock.sleep(160)
                return phone.snapshot()
            }
        }
        var reused: ScreenSnapshot? = null
        val settled = Settle.waitForQuiet(slowReadPhone, clock, start, beforeStructural = beforeSig) { reused = it }
        assertTrue(settled)
        assertEquals(1, snapshots, "should probe once and reuse without triggering a second read")
        assertNotNull(reused)
        assertEquals("新页面", reused!!.items.first().text)
        assertEquals("true", diag.snapshot()["settle_probe_reused"])
    }

    @Test
    fun settleRejectsProbeReuseWhenTouchOrEventChangesDuringRead() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply {
            speed = ActionSpeed.FAST
            show("页面A" to (100.0 to 100.0))
        }
        val beforeSig = TreeSignature.structural(phone.snapshot())
        val start = clock.now
        clock.sleep(50)
        phone.show("页面B" to (100.0 to 100.0))
        phone.changed()
        var touchValue = 0L
        val diag = InputDiagnostics()
        val midTouchPhone = object : PhoneActions by phone {
            override val diagnostics = diag
            override fun touchEpoch() = touchValue
            override suspend fun snapshot(): ScreenSnapshot {
                clock.sleep(150)
                touchValue = 1L // user touched screen mid-read
                return phone.snapshot()
            }
        }
        var reused: ScreenSnapshot? = null
        val settled = Settle.waitForQuiet(midTouchPhone, clock, start, beforeStructural = beforeSig) { reused = it }
        assertTrue(settled)
        assertNull(reused, "must refuse probe reuse if owner touched during read")
        assertEquals("false", diag.snapshot()["settle_probe_reused"])
    }

    @Test
    fun balancedModeAllowsSafePreviewAndSkipsLiveTreeRead() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply {
            speed = ActionSpeed.BALANCED
            show("设置" to (80.0 to 100.0), "蓝牙" to (80.0 to 180.0))
        }
        val cached = phone.snapshot()
        var liveReads = 0
        var previewCalls = 0
        val cachedPhone = object : PhoneActions by phone {
            override fun preview(): ScreenSnapshot {
                previewCalls++
                return cached
            }
            override suspend fun snapshot(): ScreenSnapshot {
                liveReads++
                return phone.snapshot()
            }
        }
        val dispatcher = PhoneDispatcher(cachedPhone, clock)
        val dsl = dispatcher.handle("phone.screen", buildJsonObject { put("format", "dsl") })
        assertEquals(JsonPrimitive(true), dsl["ok"])
        assertEquals(1, previewCalls)
        assertEquals(0, liveReads, "BALANCED dsl screen read should reuse safe preview without live snapshot")

        // Explicit include_image=true must still bypass preview and read live.
        val img = dispatcher.handle("phone.screen", buildJsonObject { put("include_image", true) })
        assertEquals(JsonPrimitive(true), img["ok"])
        assertEquals(1, liveReads)
    }

    @Test
    fun homePackagesEvaluatedLazilyOnlyOnCrossAppSwitch() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply {
            speed = ActionSpeed.FAST
            pkg = "com.shop"
            show("按钮" to (100.0 to 100.0))
        }
        var homeCalls = 0
        var switchApp = false
        val tracked = object : PhoneActions by phone {
            override fun homePackages(): Set<String> {
                homeCalls++
                return setOf("com.android.launcher")
            }
            override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String? {
                val via = phone.tap(x, y, kind, target)
                if (switchApp) {
                    phone.pkg = "com.other.ad"
                    phone.show("广告" to (100.0 to 100.0))
                } else {
                    phone.show("按钮已点" to (100.0 to 100.0))
                }
                phone.changed()
                return via
            }
        }
        val dispatcher = PhoneDispatcher(tracked, clock)
        val sameApp = dispatcher.handle("phone.tap", buildJsonObject { put("label", "按钮") })
        assertEquals(JsonPrimitive(true), sameApp["ok"])
        assertEquals(0, homeCalls, "same-app tap must not query homePackages()")

        switchApp = true
        val crossApp = dispatcher.handle("phone.tap", buildJsonObject { put("label", "按钮已点") })
        assertEquals(JsonPrimitive(true), crossApp["ok"])
        assertEquals(1, homeCalls, "unexpected cross-app switch should evaluate homePackages() lazily")
        assertEquals(JsonPrimitive(true), crossApp["payload"]!!.jsonObject["unexpected_app_switch"])
    }

    @Test
    fun swipeDurationAdaptsToActionSpeedAndRespectsExplicitSpeed() {
        assertEquals(300L, SwipeGeometry.durationMs(null, ActionSpeed.STABLE))
        assertEquals(250L, SwipeGeometry.durationMs(null, ActionSpeed.BALANCED))
        assertEquals(200L, SwipeGeometry.durationMs(null, ActionSpeed.FAST))
        assertEquals(360L, SwipeGeometry.durationMs(10, ActionSpeed.FAST))
    }

    @Test
    fun structuredJsonPlanAndExpandedSystemPagesWorkEndToEnd() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply {
            speed = ActionSpeed.FAST
            pkg = "com.android.settings"
            show("主页" to (100.0 to 100.0))
        }
        val adapter = object : PhoneActions by phone {
            override suspend fun openPage(page: SystemPage): Boolean {
                assertEquals(SystemPage.ABOUT, page)
                phone.pkg = page.pkg
                phone.show("关于手机" to (100.0 to 80.0), "版本" to (100.0 to 200.0))
                phone.changed()
                return true
            }
            override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String? {
                val via = phone.tap(x, y, kind, target)
                phone.show("14.5" to (100.0 to 200.0))
                phone.changed()
                return via
            }
        }
        val jsonPlan = """[{"action":"open_page","page":"about"},{"action":"tap","label":"版本","expect_text":"14.5"}]"""
        val res = PhoneDispatcher(adapter, clock).handle("phone.run", buildJsonObject { put("plan", jsonPlan) })
        assertEquals(JsonPrimitive(true), res["ok"])
        assertEquals(JsonPrimitive("verified"), res["payload"]!!.jsonObject["outcome"])

        // Invalid JSON plan fails cleanly.
        val bad = PhoneDispatcher(adapter, clock).handle("phone.run", buildJsonObject { put("plan", """[{"action":"unknown"}]""") })
        assertEquals(JsonPrimitive(false), bad["ok"])

        // Expanded safe Settings pages parse cleanly.
        assertEquals(SystemPage.NETWORK, SystemPage.parse("network"))
        assertEquals(SystemPage.SECURITY, SystemPage.parse("security"))
        assertEquals(SystemPage.PRIVACY, SystemPage.parse("privacy"))
        assertEquals(SystemPage.ABOUT, SystemPage.fromOpenName("关于手机"))
        assertEquals(SystemPage.NETWORK, SystemPage.fromOpenName("移动网络"))
        assertEquals(SystemPage.PRIVACY, SystemPage.fromOpenName("隐私设置"))
    }
}
