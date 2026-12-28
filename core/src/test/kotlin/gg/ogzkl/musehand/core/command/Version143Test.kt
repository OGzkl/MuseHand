// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PlanExecutor
import gg.ogzkl.musehand.core.plan.PlanText
import gg.ogzkl.musehand.core.plan.RunReport
import kotlin.test.*
import kotlinx.coroutines.test.runTest

class Version143Test {
    @Test fun noSharedCooldownAndIndependentSwitchesWork() {
        val events = mutableListOf<String>()
        var sw = Preparation.Switches()
        val p = Preparation({ PrepMode.AUTO }, { true }, {}, { e, _, _ -> events += e }, switches = { sw })
        val items = List(20) { ScreenItem("Row $it", 0.0, it * 10.0, 50.0, it * 10.0 + 8, app = "demo") }
        val snap = ScreenSnapshot(400.0, 800.0, items, "demo")
        // Repeated varied commands in AUTO never emit command predictions, never build cross-command index, and never cool down.
        repeat(20) { i ->
            p.arrive(if (i % 2 == 0) "phone.tap" else "phone.swipe")
            p.prepare(snap, i.toLong(), 0L)
        }
        assertFalse("cooldown" in events)
        assertFalse("predicted" in events)
        assertTrue(p.smartVision())
        assertEquals(2, p.depth())

        // Independent ablation switches disable only the targeted capability.
        sw = Preparation.Switches(ocrWarmup = false, planLookahead = true, textCache = true)
        assertFalse(p.smartVision())
        assertEquals(2, p.depth())
        assertTrue(p.textCacheEnabled())

        sw = Preparation.Switches(ocrWarmup = true, planLookahead = false, textCache = false)
        assertTrue(p.smartVision())
        assertEquals(0, p.depth())
        assertFalse(p.textCacheEnabled())
        p.cancel()
    }

    @Test fun pageTimelineReportsMetadataReasonsAndIgnoresBenignSystemUiStatusBar() {
        val model = PageTimeline()
        val statusBar = ScreenItem("13:59", 10.0, 0.0, 60.0, 24.0, app = "com.android.systemui", windowId = 99)
        val appRow = ScreenItem("设置项", 20.0, 100.0, 200.0, 140.0, clickable = true, app = "com.shop.app", windowId = 1)
        val withStatus = ScreenSnapshot(400.0, 800.0, listOf(statusBar, appRow), "com.shop.app",
            visiblePackages = setOf("com.shop.app", "com.android.systemui"))
        assertFalse(model.record(withStatus, 1, 0).stable)
        val stable = model.record(withStatus, 1, 150)
        assertTrue(stable.stable, "benign SystemUI status bar node must not force metadata")
        assertNull(stable.metadataReason)

        // Genuine foreign app overlay still triggers metadata with exact reason.
        val foreign = ScreenItem("浮窗", 10.0, 50.0, 100.0, 90.0, app = "com.other.overlay", windowId = 2)
        val withForeign = withStatus.copy(items = listOf(appRow, foreign))
        val metaForeign = model.record(withForeign, 1, 300)
        assertEquals("metadata", metaForeign.change)
        assertEquals("foreign_app_node", metaForeign.metadataReason)

        // Focused input and keyboard each report distinct metadata reasons.
        val focused = ScreenItem("", 10.0, 20.0, 300.0, 60.0, editable = true, focused = true, app = "com.shop.app", windowId = 1)
        assertEquals("focused_input", model.record(withStatus.copy(items = listOf(focused)), 1, 450).metadataReason)
        assertEquals("keyboard_visible", model.record(withStatus.copy(keyboardVisible = true), 1, 600).metadataReason)
    }

    @Test fun tapSeeAlwaysEnforcesAppSwitchGuardAndMergesRedundantSnapshot() = runTest {
        val clock = FakeClock()
        val base = FakePhone(clock).apply {
            speed = ActionSpeed.FAST
            pkg = "com.shop.mall"
            show("查看详情" to (100.0 to 200.0))
        }
        // Even if an unexpected hijack app happens to contain the expected SEE label, guardAppSwitch must stop the plan!
        base.onTap = { _, _ ->
            base.pkg = "com.evil.ad"
            base.show("详情页" to (100.0 to 200.0))
        }
        val plan = PlanText.parse("ADVPILOT 1\nTAP 查看详情\nSEE 详情页\nEND")
        val hijackReport = PlanExecutor(base, clock).run(plan, clock.now + 60_000L)
        assertEquals(RunReport.Outcome.NOT_VERIFIED, hijackReport.outcome)
        assertEquals(RunReport.Reason.UNEXPECTED_APP_SWITCH, hijackReport.reason)

        // Normal same-app transition: TAP settles and captures stable frame; SEE reuses it without redundant snapshot.
        val clock2 = FakeClock()
        val base2 = FakePhone(clock2).apply {
            speed = ActionSpeed.FAST
            pkg = "com.shop.mall"
            show("查看详情" to (100.0 to 200.0))
        }
        var snapshotsAfterTap = 0
        var tapped = false
        base2.onTap = { _, _ ->
            tapped = true
            base2.show("详情页" to (100.0 to 200.0))
        }
        val counted = object : PhoneActions by base2 {
            override suspend fun snapshot(): ScreenSnapshot {
                if (tapped) snapshotsAfterTap++
                return base2.snapshot()
            }
        }
        val okReport = PlanExecutor(counted, clock2).run(plan, clock2.now + 60_000L)
        assertEquals(RunReport.Outcome.VERIFIED, okReport.outcome)
        // Only the settle probes (2 frames for stability), zero extra snapshot inside SEE!
        assertTrue(snapshotsAfterTap <= 2, "expected merged TAP->SEE without redundant read, got $snapshotsAfterTap")
    }

    @Test fun fastScreenTextFoldMatchesFullWidthAndWhitespaceRules() {
        assertEquals("hello world 123", ScreenText.fold("  Ｈｅｌｌｏ　　World\t\n１２３ "))
        assertEquals("", ScreenText.fold("   　\t\n"))
        assertEquals("ab", ScreenText.fold("AB"))
    }
}
