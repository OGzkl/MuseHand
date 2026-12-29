// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.a11y

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import gg.ogzkl.musehand.core.command.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OptimizationAppTest {
    @Test fun clickFallbackLearnsAfterTwoSilentNoOpsAndResetsOnSuccess() {
        val phone = AccessibilityPhone(RuntimeEnvironment.getApplication())
        assertFalse(phone.shouldPreferGesture("com.shop.app", "View"))
        phone.recordTapOutcome("com.shop.app", "View", "click_action", effective = false)
        assertFalse(phone.shouldPreferGesture("com.shop.app", "View"))
        phone.recordTapOutcome("com.shop.app", "View", "click_action", effective = false)
        assertTrue(phone.shouldPreferGesture("com.shop.app", "View"))
        // Unrelated role remains unaffected.
        assertFalse(phone.shouldPreferGesture("com.shop.app", "Button"))
        // An effective tap resets the strike count.
        phone.recordTapOutcome("com.shop.app", "View", "click_action", effective = true)
        assertFalse(phone.shouldPreferGesture("com.shop.app", "View"))
    }

    @Test fun frameEncoderDrawsSetOfMarkTagsOnCopyWithoutCorruptingOutput() = runBlocking {
        val bmp = Bitmap.createBitmap(540, 1200, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(Color.WHITE)
        val marks = listOf(
            ScreenItem("", 20.0, 40.0, 80.0, 100.0, clickable = true, app = "demo", windowId = 1),
            ScreenItem("", 300.0, 40.0, 360.0, 100.0, clickable = true, app = "demo", windowId = 1),
        )
        val req = ShotRequest(0.78, 190_000, marks = marks, viewportDp = Point(411.0, 914.0)) { true }
        val result = FrameEncoder.encode(bmp, req, 1) as Screenshot.Jpeg
        assertTrue(bmp.isRecycled)
        assertEquals(540, result.width)
        assertEquals(1200, result.height)
        assertTrue(result.bytes.isNotEmpty())
    }

    @Test fun warmListeningAndPopupGuardWorkOnPagesWithUnfocusedSearchBar() = runBlocking {
        val search = ScreenItem("搜索", 10.0, 10.0, 360.0, 56.0, editable = true, hint = true, focused = false, app = "demo", windowId = 1)
        val item = ScreenItem("首页", 10.0, 100.0, 180.0, 150.0, clickable = true, app = "demo", windowId = 1)
        var current = ScreenSnapshot(400.0, 800.0, listOf(search, item), "demo", visiblePackages = setOf("demo"))
        var eventTime = 100L
        val base = object : PhoneActions {
            override fun readiness() = Readiness(true, 36, true, true)
            override fun lastEventMs() = eventTime
            override fun displaySizeDp() = Point(400.0, 800.0)
            override fun activePackage() = "demo"
            override fun visiblePackages() = setOf("demo")
            override fun windowId() = 1
            override suspend fun snapshot() = current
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
        val buf = ObservationBuffer(base, { true }, { 1L }, { true }, refresh = {}, confirmingAction = { false })
        buf.warmListening()
        val warmed = buf.preview()
        assertNotNull("warmListening should cache pages with unfocused hint search bar", warmed)
        assertEquals(2, warmed!!.items.size)

        // During human confirmation (confirmingAction == true), warmListening and preview must not run or return cached frames.
        var guardActive = true
        val events = mutableListOf<String>()
        val guarded = ObservationBuffer(base, { true }, { 1L }, { true },
            report = { e, _, _ -> events += e }, refresh = {}, confirmingAction = { guardActive })
        guarded.warmListening()
        assertNull(guarded.preview())
        assertTrue("guard_paused" !in events)
        guardActive = false
    }

    @Test fun foregroundSnapshotRecordsLockWaitTelemetryAndGuardStopsBackground() = runBlocking {
        val item = ScreenItem("首页", 10.0, 100.0, 180.0, 150.0, clickable = true, app = "demo", windowId = 1)
        val snap = ScreenSnapshot(400.0, 800.0, listOf(item), "demo", visiblePackages = setOf("demo"))
        val diag = InputDiagnostics()
        val base = object : PhoneActions {
            override val diagnostics = diag
            override fun readiness() = Readiness(true, 36, true, true)
            override fun lastEventMs() = 100L
            override fun displaySizeDp() = Point(400.0, 800.0)
            override fun activePackage() = "demo"
            override fun visiblePackages() = setOf("demo")
            override fun windowId() = 1
            override suspend fun snapshot() = snap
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
        val logged = mutableListOf<String>()
        val eventFlow = kotlinx.coroutines.flow.MutableStateFlow(100L)
        var confirming = false
        val buf = ObservationBuffer(base, { true }, { 1L }, { true },
            report = { e, _, _ -> logged += e },
            serviceEvents = { eventFlow },
            refresh = {},
            confirmingAction = { confirming })
        val active = kotlinx.coroutines.flow.MutableStateFlow(true)
        val job = buf.watch(this, active)
        try {
            kotlinx.coroutines.withTimeout(3000) {
                while ("window_open" !in logged) kotlinx.coroutines.delay(10)
            }
            assertNotNull(buf.snapshot())
            assertTrue("fg_lock_wait" in logged)
            assertTrue("fg_lock_wait_ms" in diag.snapshot())
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(150))
            buf.inputStarting()
            assertNotNull(buf.snapshot())
            buf.completed("phone.tap",ok=true,attempted=true)
            assertEquals("true",diag.snapshot()["action_preview"])
            assertNotNull(buf.preview())
            assertNull(buf.preview())
            buf.inputStarting()
            buf.completed("phone.tap",ok=true,attempted=true)
            assertNull(buf.preview())
            confirming = true
            kotlinx.coroutines.withTimeout(3000) {
                while ("guard_paused" !in logged) kotlinx.coroutines.delay(10)
            }
            assertTrue("guard_paused" in logged)
        } finally {
            active.value = false
            job.cancel()
        }
    }
}
