// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PlanExecutor
import gg.ogzkl.musehand.core.plan.PlanText
import gg.ogzkl.musehand.core.plan.RunReport
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class SpeedAndAccuracyTest {
    private fun args(vararg pairs: Pair<String, Any>) = JsonObject(pairs.associate { (k, v) ->
        k to when (v) {
            is String -> JsonPrimitive(v)
            is Number -> JsonPrimitive(v)
            is Boolean -> JsonPrimitive(v)
            else -> error("unsupported")
        }
    })

    @Test fun pageTimelineAllowsUnfocusedSearchBarButBlocksActiveInputs() {
        val model = PageTimeline()
        val searchHint = ScreenItem("搜索商品", 20.0, 20.0, 360.0, 64.0, editable = true, hint = true, focused = false, app = "shop")
        val row = ScreenItem("推荐", 20.0, 100.0, 200.0, 140.0, clickable = true, app = "shop")
        val snap = ScreenSnapshot(400.0, 800.0, listOf(searchHint, row), "shop")
        assertFalse(model.record(snap, 1, 0).stable)
        val stable = model.record(snap, 1, 150)
        assertTrue(stable.stable, "unfocused hint search bar should not disable caching")
        assertEquals(1200L, stable.ttl)

        // Focused or non-hint filled inputs must still be treated as metadata (no snapshot caching).
        val focusedSnap = snap.copy(items = listOf(searchHint.copy(focused = true), row))
        assertEquals("metadata", model.record(focusedSnap, 1, 300).change)
        val typedSnap = snap.copy(items = listOf(searchHint.copy(hint = false, text = "耳机"), row))
        assertEquals("metadata", model.record(typedSnap, 1, 450).change)
    }

    @Test fun balancedModeSkipsAutoIconsOnTextRichPageButTriggersOnSparseIcons() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply { speed = ActionSpeed.BALANCED }
        val d = PhoneDispatcher(phone, clock)
        // Text-rich page with 1 unlabeled back icon should NOT trigger screenshot capture.
        phone.items.addAll(listOf(
            ScreenItem("", 10.0, 10.0, 50.0, 50.0, clickable = true, app = phone.pkg, windowId = 1),
            ScreenItem("首页", 60.0, 10.0, 160.0, 50.0, clickable = true, app = phone.pkg, windowId = 1),
            ScreenItem("分类", 170.0, 10.0, 260.0, 50.0, clickable = true, app = phone.pkg, windowId = 1),
            ScreenItem("购物车", 270.0, 10.0, 360.0, 50.0, clickable = true, app = phone.pkg, windowId = 1),
        ))
        val rich = d.handle("phone.screen", JsonObject(emptyMap()))
        assertEquals(JsonPrimitive(true), rich["ok"])
        assertEquals(0, phone.captures, "text-rich page should skip unnecessary autoIcons capture")

        // Icon-heavy sparse page triggers autoIcons + visual_marks when image is included.
        phone.items.clear()
        repeat(4) { i ->
            phone.items.add(ScreenItem("", 20.0 + i * 70, 20.0, 70.0 + i * 70, 70.0, clickable = true, app = phone.pkg, windowId = 1))
        }
        val sparse = d.handle("phone.screen", args("include_image" to true, "auto_route" to false))
        assertEquals(JsonPrimitive(true), sparse["ok"])
        assertTrue(phone.captures >= 1)
    }

    @Test fun dslRefToleratesUnrelatedTickingClockWhileFailingOnTargetChange() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock)
        phone.items.addAll(listOf(
            ScreenItem("保存", 20.0, 200.0, 180.0, 250.0, clickable = true, app = phone.pkg, windowId = 1),
            ScreenItem("12:01", 320.0, 10.0, 390.0, 34.0, clickable = false, app = phone.pkg, windowId = 1),
        ))
        val d = PhoneDispatcher(phone, clock)
        val screen = d.handle("phone.screen", args("format" to "dsl"))["payload"]!!.jsonObject
        val obsId = screen["observation_id"]!!.jsonPrimitive.content

        // Clock ticks elsewhere on screen: @1 must still resolve cleanly.
        phone.items[1] = phone.items[1].copy(text = "12:02")
        val tapOk = d.handle("phone.tap", args("ref" to "@1", "observation_id" to obsId))
        assertEquals(JsonPrimitive(true), tapOk["ok"])
        assertEquals(1, phone.taps.size)
        // Default action texts should use compact form (dropping verbose pkg:id/ on labeled items).
        val screen2 = d.handle("phone.screen", args("format" to "dsl"))["payload"]!!.jsonObject
        val obs2 = screen2["observation_id"]!!.jsonPrimitive.content
        phone.items[0] = phone.items[0].copy(text = "删除")
        val tapFail = d.handle("phone.tap", args("ref" to "@1", "observation_id" to obs2))
        assertEquals(JsonPrimitive(false), tapFail["ok"])
    }

    @Test fun swipeReusesZeroEventCachedAnchorsAndNoisyNoOpSettleConvergesEarly() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply { speed = ActionSpeed.FAST }
        phone.show("Row 1" to (100.0 to 200.0), "Row 2" to (100.0 to 400.0))
        var reads = 0
        var readsAtSwipe = -1
        val counted = object : PhoneActions by phone {
            override suspend fun snapshot(): ScreenSnapshot {
                reads++
                return phone.snapshot()
            }
            override suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, durationMs: Long, fling: Boolean): Boolean {
                readsAtSwipe = reads
                return phone.swipe(fromX, fromY, toX, toY, durationMs, fling)
            }
        }
        val d = PhoneDispatcher(counted, clock)
        d.handle("phone.screen", args("format" to "dsl"))
        val afterScreenReads = reads
        d.handle("phone.swipe", args("direction" to "down"))
        // Zero pre-swipe tree reads when zero events intervened after phone.screen.
        assertEquals(afterScreenReads, readsAtSwipe)

        // Noisy unchanged page converges early (< 1200 ms) instead of burning full CAP_MS (2500 ms).
        val actionMs = clock.now
        val beforeSig = TreeSignature.structural(phone.snapshot())
        val noisy = object : PhoneActions by phone {
            override suspend fun awaitChange(clock: Clock, after: Long, timeoutMs: Long) {
                clock.sleep(minOf(40L, timeoutMs))
                phone.changed()
            }
        }
        val settled = Settle.waitForQuiet(noisy, clock, actionMs, beforeStructural = beforeSig)
        assertTrue(settled)
        assertTrue(clock.now - actionMs < 1200L, "noisy unchanged page should settle early, took ${clock.now - actionMs}ms")
    }

    @Test fun fastReceiptSkipsRedundantPostExpectSettle() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock).apply { speed = ActionSpeed.BALANCED }
        phone.show("Open" to (100.0 to 100.0))
        phone.onTap = { _, _ -> phone.show("Loaded" to (100.0 to 200.0)) }
        val d = PhoneDispatcher(phone, clock)
        val start = clock.now
        val res = d.handle("phone.tap", args("label" to "Open", "expect_text" to "Loaded", "receipt" to "auto"))
        assertEquals(JsonPrimitive(true), res["ok"])
        val p = res["payload"]!!.jsonObject
        assertEquals(JsonPrimitive("verified"), p["receipt"])
        assertTrue(clock.now - start < ActionSpeed.BALANCED.quietMs, "fast receipt should skip trailing quiet settle")
    }

    @Test fun planSupportsIdSelectorsExpectGoneAndAllowListedOpenUri() = runTest {
        val clock = FakeClock()
        val base = FakePhone(clock).apply { speed = ActionSpeed.FAST }
        val openedRoutes = mutableListOf<String>()
        val phone = object : PhoneActions by base {
            override suspend fun openRoute(route: DirectRoute, uri: String): Boolean {
                openedRoutes += "${route.pkg}:$uri"
                base.pkg = route.pkg
                base.items.clear()
                base.items.addAll(listOf(
                    ScreenItem("", 320.0, 40.0, 380.0, 90.0, clickable = true, app = route.pkg, windowId = 1,
                        resourceId = "${route.pkg}:id/search_btn"),
                    ScreenItem("弹窗", 100.0, 300.0, 260.0, 350.0, clickable = false, app = route.pkg, windowId = 1),
                ))
                base.changed()
                return true
            }
        }
        base.onTap = { _, _ ->
            base.items.clear()
            base.items.add(ScreenItem("结果页", 100.0, 200.0, 260.0, 240.0, app = base.pkg, windowId = 1))
            base.changed()
        }
        val plan = PlanText.parse(
            """
            ADVPILOT 1
            OPEN_URI com.zhihu.android https://www.zhihu.com/hot
            TAP id:search_btn
            EXPECT_GONE 弹窗
            SEE 结果页
            END
            """.trimIndent(),
        )
        assertTrue(PlanText.render(plan).contains("OPEN_URI com.zhihu.android https://www.zhihu.com/hot"))
        assertTrue(PlanText.render(plan).contains("EXPECT_GONE 弹窗"))
        val report = PlanExecutor(phone, clock).run(plan, clock.now + 60_000L)
        assertEquals(RunReport.Outcome.VERIFIED, report.outcome)
        assertEquals(listOf("com.zhihu.android:https://www.zhihu.com/hot"), openedRoutes)
        assertEquals(1, base.taps.size)

        // Non-allowlisted OPEN_URI must be rejected at parse time.
        assertFailsWith<PlanText.ParseError> {
            PlanText.parse("ADVPILOT 1\nOPEN_URI com.evil.app https://evil.test\nEND")
        }
    }

    @Test fun tapOutcomeReportsSilentNoOpAndSmartAnchorHitsInnerContent() = runTest {
        val clock = FakeClock()
        val outcomes = mutableListOf<Triple<String?, String, Boolean>>()
        val base = FakePhone(clock).apply { speed = ActionSpeed.FAST }
        base.items.add(ScreenItem("Go", 10.0, 10.0, 100.0, 60.0, clickable = true, role = "View", app = base.pkg, windowId = 1))
        val phone = object : PhoneActions by base {
            override fun recordTapOutcome(pkg: String?, role: String?, via: String, effective: Boolean) {
                outcomes += Triple(role, via, effective)
            }
        }
        val d = PhoneDispatcher(phone, clock)
        d.handle("phone.tap", args("label" to "Go"))
        assertEquals(listOf(Triple<String?, String, Boolean>("View", "click_action", false)), outcomes)

        // Large empty clickable container anchors on inner child text bounds strictly inside the card.
        val card = ScreenItem("", 0.0, 100.0, 400.0, 320.0, clickable = true, app = "shop", windowId = 1)
        val title = ScreenItem("蓝牙耳机", 24.0, 120.0, 180.0, 152.0, clickable = false, app = "shop", windowId = 1)
        val collapsed = ScreenItems.collapseRows(listOf(card, title)).single()
        assertEquals("蓝牙耳机", collapsed.text)
        assertEquals(102.0, collapsed.centerX)
        assertEquals(136.0, collapsed.centerY)
    }

    @Test fun visualShiftResidualAndShizukuCustomViewAuditWork() = runTest {
        val clock = FakeClock()
        val base = FakePhone(clock)
        var gridFill = 0
        var auditCalls = 0
        val phone = object : PhoneActions by base {
            override fun readiness() = base.readiness().copy(shizukuActive = true)
            override suspend fun screenshot(request: ShotRequest): Screenshot {
                val v = request.vision ?: return base.screenshot(request)
                if (v.ocr) {
                    auditCalls++
                    v.width = 411; v.height = 914
                    v.lines = listOf(ScreenItem("真实按钮", 20.0, 190.0, 160.0, 240.0))
                    return Screenshot.Local(411, 914, 1)
                }
                v.width = 540; v.height = 1200
                v.grid = IntArray(384) { i -> if (i < gridFill) 0x00ff00 else 0 }
                return Screenshot.Local(540, 1200, 1)
            }
        }
        val d = PhoneDispatcher(phone, clock)
        base.items.add(ScreenItem("旧文案", 20.0, 190.0, 160.0, 240.0, clickable = true, role = "View", app = base.pkg, windowId = 1))
        val f1 = d.handle("phone.screen", args("vision" to true))["payload"]!!.jsonObject
        gridFill = 200
        val f2 = d.handle("phone.screen", args("vision" to true, "compare_frame_id" to f1["frame_id"]!!.jsonPrimitive.content))["payload"]!!.jsonObject
        assertEquals("major", f2["visual_shift"]!!.jsonPrimitive.content)
        assertTrue(f2["changed_tile_ratio"]!!.jsonPrimitive.double > 0.5)

        // With shizukuActive=true, custom un-ID'd View tap triggers ConsistencyAudit and blocks mismatched text.
        val blocked = d.handle("phone.tap", args("label" to "旧文案"))
        assertEquals(JsonPrimitive(false), blocked["ok"])
        assertEquals(1, auditCalls)
        assertEquals("ocr_tree_mismatch", blocked["payload"]!!.jsonObject["consistency_audit"]!!.jsonPrimitive.content)
    }
}
