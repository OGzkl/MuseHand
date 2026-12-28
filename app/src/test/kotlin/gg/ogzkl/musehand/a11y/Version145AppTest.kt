// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y

import gg.ogzkl.musehand.a11y.shizuku.ShizukuPhone
import gg.ogzkl.musehand.core.command.ScreenItem
import gg.ogzkl.musehand.core.command.TapKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class Version145AppTest {
    @Test
    fun fineGrainedClickStrikesIsolateByResourceIdAndRecoverOnSuccess() {
        val phone = AccessibilityPhone(RuntimeEnvironment.getApplication())
        phone.recordTapOutcome("com.shop", "Button", "click_action", false, "com.shop:id/cart", "root/list")
        assertFalse(phone.shouldPreferGesture("com.shop", "Button", "com.shop:id/cart", "root/list"))
        phone.recordTapOutcome("com.shop", "Button", "click_action", false, "com.shop:id/cart", "root/list")
        assertTrue(phone.shouldPreferGesture("com.shop", "Button", "com.shop:id/cart", "root/list"))
        // Sibling button with different resource_id in the same app must NOT be forced to gesture.
        assertFalse(phone.shouldPreferGesture("com.shop", "Button", "com.shop:id/search", "root/header"))
        // Effective tap clears strike history.
        phone.recordTapOutcome("com.shop", "Button", "click_action", true, "com.shop:id/cart", "root/list")
        assertFalse(phone.shouldPreferGesture("com.shop", "Button", "com.shop:id/cart", "root/list"))
    }

    @Test
    fun shizukuPhoneDelegatesToFallbackWhenShizukuOfflineEvenWithLearnedGesture() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val fallback = AccessibilityPhone(ctx)
        // Trigger learned gesture strikes for this control.
        fallback.recordTapOutcome("com.shop", "View", "click_action", false, "com.shop:id/card", null)
        fallback.recordTapOutcome("com.shop", "View", "click_action", false, "com.shop:id/card", null)
        assertTrue(fallback.shouldPreferGesture("com.shop", "View", "com.shop:id/card", null))

        val shizukuPhone = ShizukuPhone(ctx, fallback)
        val target = ScreenItem("商品", 10.0, 20.0, 200.0, 80.0, app = "com.shop", role = "View", resourceId = "com.shop:id/card", ref = Any())
        val result = shizukuPhone.tap(100.0, 50.0, TapKind.Single, target)
        // Because AccessibilityService is offline in Robolectric, fallback.tap() sets backend=accessibility & reason=offline
        // (proving it routed to fallback instead of entering Shizuku's no_unique_match bug!).
        assertNull(result)
        assertEquals("accessibility", fallback.diagnostics.snapshot()["tap_backend"])
        assertEquals("offline", fallback.diagnostics.snapshot()["tap_reason"])
    }

    @Test
    fun appLauncherHomePackagesCachesAndInvalidatesCleanly() {
        val launcher = AppLauncher(RuntimeEnvironment.getApplication())
        launcher.invalidateHomeCache()
        val first = launcher.homePackages()
        val second = launcher.homePackages()
        assertEquals(first, second)
        launcher.invalidateHomeCache()
        assertEquals(first, launcher.homePackages())
    }
}
