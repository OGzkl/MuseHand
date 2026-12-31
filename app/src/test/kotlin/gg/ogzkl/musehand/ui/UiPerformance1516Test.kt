// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import gg.ogzkl.musehand.AppStatus
import gg.ogzkl.musehand.ChatLine
import gg.ogzkl.musehand.ChatRestoreState
import gg.ogzkl.musehand.RecentChat
import gg.ogzkl.musehand.a11y.AppLauncher
import gg.ogzkl.musehand.a11y.DockGuide
import gg.ogzkl.musehand.a11y.DockSwipe
import gg.ogzkl.musehand.a11y.EdgeBand
import gg.ogzkl.musehand.a11y.MicWave
import gg.ogzkl.musehand.core.cue.TalkPhase
import gg.ogzkl.musehand.ui.home.HomeInputs
import gg.ogzkl.musehand.ui.home.HomeModel
import gg.ogzkl.musehand.ui.motion.HomeTransition
import gg.ogzkl.musehand.ui.motion.MotionEasing
import gg.ogzkl.musehand.ui.perf.UiPerfMonitor
import gg.ogzkl.musehand.ui.theme.MuseConfirmDialog
import gg.ogzkl.musehand.ui.theme.MuseHandTheme
import gg.ogzkl.musehand.ui.theme.PortraitLayout
import javax.crypto.KeyGenerator
import kotlin.math.abs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = Shots.PHONE)
class UiPerformance1516Test {
    @get:Rule val compose = createComposeRule()

    @Before fun setUp() {
        UiPerfMonitor.reset()
        AppLauncher.clearCacheForTest()
    }

    @Test fun perfMonitorTracksFramesSlicesAndCounters() {
        UiPerfMonitor.trace("Test.sync") { /* noop */ }
        UiPerfMonitor.recordDuration("Test.custom", 10L)
        UiPerfMonitor.recordDuration("Test.custom", 30L)
        UiPerfMonitor.recordDuration("Test.custom", 50L)
        UiPerfMonitor.increment("Overlay.commit", 3L)

        // 8 smooth frames (8 ms) + 2 janky frames (24 ms, 40 ms)
        repeat(8) { UiPerfMonitor.recordFrame(8_000_000L, 4_000_000L) }
        UiPerfMonitor.recordFrame(24_000_000L, 18_000_000L)
        UiPerfMonitor.recordFrame(40_000_000L, 35_000_000L)

        val snap = UiPerfMonitor.snapshot()
        assertEquals(10L, snap.frames.totalFrames)
        assertEquals(2L, snap.frames.jankFrames)
        assertEquals(2L, snap.frames.slowUiFrames)
        assertEquals(20.0, snap.frames.jankRatePercent, 0.01)
        assertEquals(8.0, snap.frames.p50Ms, 0.1)
        assertTrue(snap.frames.p95Ms >= 24.0)
        assertTrue(snap.frames.p99Ms >= 40.0)
        assertEquals(3L, snap.counters["Overlay.commit"])
        assertEquals(3, snap.slices["Test.custom"]?.count)
        assertEquals(30L, snap.slices["Test.custom"]?.p50Ms)
        assertEquals(50L, snap.slices["Test.custom"]?.maxMs)
        assertTrue((snap.slices["Test.sync"]?.count ?: 0) >= 1)

        UiPerfMonitor.reset()
        assertEquals(0L, UiPerfMonitor.snapshot().frames.totalFrames)
    }

    @Test fun motionEasingDistinguishesUserSettingFromShizukuTaskBoost() {
        // System animations on -> always animate
        assertTrue(MotionEasing.shouldAnimate(systemAnimatorsEnabled = true, shizukuTaskBoostActive = false, userDisabledBeforeBoost = false))
        // User turned off system animations (no boost) -> respect user setting
        assertFalse(MotionEasing.shouldAnimate(systemAnimatorsEnabled = false, shizukuTaskBoostActive = false, userDisabledBeforeBoost = false))
        // Shizuku temporarily set scale=0 while user originally had animations enabled -> keep MuseHand UI alive
        assertTrue(MotionEasing.shouldAnimate(systemAnimatorsEnabled = false, shizukuTaskBoostActive = true, userDisabledBeforeBoost = false))
        // User already had animations disabled BEFORE Shizuku boost -> still respect user setting
        assertFalse(MotionEasing.shouldAnimate(systemAnimatorsEnabled = false, shizukuTaskBoostActive = true, userDisabledBeforeBoost = true))
    }

    @Test fun homeTransitionAvatarGeometryIsContinuousAndBounded() {
        val layout = PortraitLayout(large = 200f, small = 96f, top = 48f)
        val idle = HomeTransition.avatarFrame(layout, renderSizeDp = 200f, lift = 0f)
        val mid = HomeTransition.avatarFrame(layout, renderSizeDp = 200f, lift = 0.5f)
        val compact = HomeTransition.avatarFrame(layout, renderSizeDp = 200f, lift = 1f)

        assertEquals(200f, idle.diameterDp, 0.01f)
        assertEquals(48f, idle.topOffsetDp, 0.01f)
        assertEquals(1f, idle.scale, 0.01f)

        assertEquals(148f, mid.diameterDp, 0.01f)
        assertEquals(30f, mid.topOffsetDp, 0.01f)

        assertEquals(96f, compact.diameterDp, 0.01f)
        assertEquals(12f, compact.topOffsetDp, 0.01f)
        assertEquals(0.48f, compact.scale, 0.01f)

        // Stable composer button min width scales monotonically with fontScale
        assertTrue(HomeTransition.stableComposerActionMinWidth(1.3f) > HomeTransition.stableComposerActionMinWidth(1.0f))
    }

    @Test fun micWaveTimeSmoothingIsRefreshRateInvariant() {
        val wave60 = MicWave()
        val wave30 = MicWave()
        // Advance both by the same total elapsed time (128 ms) at different cadences (16 ms vs 32 ms)
        var t60 = 1000L
        repeat(8) {
            t60 += 16L
            wave60.step(1.0f, t60)
        }
        var t30 = 1000L
        repeat(4) {
            t30 += 32L
            wave30.step(1.0f, t30)
        }
        assertTrue(
            "Expected similar levels across 60fps (${wave60.currentLevel}) and 30fps (${wave30.currentLevel})",
            abs(wave60.currentLevel - wave30.currentLevel) < 0.05f,
        )
        wave60.reset()
        assertEquals(0f, wave60.currentLevel, 0.0001f)
    }

    @Test fun dockGuideSupportsContinuousDragProgressAndPreservesSwipeContract() {
        assertEquals(DockSwipe.OPEN, DockSwipe.resolve(dx = 2f, dy = -60f, threshold = 40f))
        assertEquals(DockSwipe.HIDE, DockSwipe.resolve(dx = 2f, dy = 60f, threshold = 40f))
        assertNull(DockSwipe.resolve(dx = 70f, dy = -60f, threshold = 40f))
        assertNull(DockSwipe.resolve(dx = 0f, dy = -20f, threshold = 40f))

        val guide = DockGuide(RuntimeEnvironment.getApplication())
        guide.dragProgress = -1.8f
        assertEquals(-1f, guide.dragProgress, 0.0001f)
        guide.dragProgress = 2.5f
        assertEquals(1f, guide.dragProgress, 0.0001f)
        assertFalse("Detached DockGuide must not keep VSync ticker running", guide.isTickerRunning)
    }

    @Test fun edgeBandStopsTickerWhenDetachedOrHidden() {
        val band = EdgeBand(RuntimeEnvironment.getApplication())
        band.layout(0, 0, 480, 960)
        val bmp = Bitmap.createBitmap(480, 960, Bitmap.Config.ARGB_8888)
        band.draw(Canvas(bmp))
        assertFalse("Detached EdgeBand must not keep ticker running", band.isTickerRunning)
        band.alpha = 0f
        assertFalse(band.isTickerRunning)
        bmp.recycle()
    }

    @Test fun recentChatRestoreStateTransitionsWithoutLosingBufferedMessages() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        val chat = RecentChat(ctx, { key }, fileName = "recent-chat-test-${System.nanoTime()}")
        try {
            val initial = withTimeout(5_000L) {
                chat.restoreState.first { it !is ChatRestoreState.Loading }
            }
            assertTrue(initial is ChatRestoreState.Empty)

            chat.add("hello 15.16", mine = true, id = "m1")
            val ready = withTimeout(5_000L) {
                chat.restoreState.first { it is ChatRestoreState.Ready }
            } as ChatRestoreState.Ready
            assertEquals(1, ready.messages.size)
            assertEquals("hello 15.16", ready.messages.first().text)
        } finally {
            chat.close()
        }
    }

    @Test fun appLauncherInventoryAsyncAndCalibrationFilter() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val launcher = AppLauncher(ctx)
        val first = launcher.inventoryAsync()
        val second = launcher.inventoryAsync()
        assertEquals(first, second)
        assertTrue(calibrationEligible(0))
        assertFalse(calibrationEligible(ApplicationInfo.FLAG_SYSTEM))
        assertFalse(calibrationEligible(ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))
    }

    @Test fun homePanelRespectsRestoreStateWithoutWelcomeFlash() {
        val home = HomeModel.of(
            HomeInputs(
                essentials = true,
                stepsLeft = 0,
                link = AppStatus.Link.Ready,
                talk = TalkPhase.IDLE,
                paused = false,
                running = true,
                working = false,
                microphone = true,
            )
        )
        val history = listOf(ChatLine("m1", 1_700_000_000_000L, true, "打开设置"))
        compose.setContent {
            MuseHandTheme {
                HomePanel(
                    home = home,
                    banner = null,
                    dismiss = {},
                    details = {},
                    press = {},
                    history = history,
                    restoreState = ChatRestoreState.Ready(history),
                )
            }
        }
        compose.onNodeWithText("打开设置").assertIsDisplayed()
    }

    @Test fun museConfirmDialogRendersUnifiedActionsAndFiresCallbacks() {
        var confirmed = 0
        var dismissed = 0
        compose.setContent {
            MuseHandTheme {
                MuseConfirmDialog(
                    onDismissRequest = { dismissed++ },
                    title = "清空本机聊天记录?",
                    body = "清空后无法恢复。",
                    confirmLabel = "清空",
                    dismissLabel = "取消",
                    destructive = true,
                    onConfirm = { confirmed++ },
                )
            }
        }
        compose.onNodeWithText("清空本机聊天记录?").assertIsDisplayed()
        compose.onNodeWithText("清空后无法恢复。").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithText("清空").performClick()
        compose.runOnIdle {
            assertEquals(1, dismissed)
            assertEquals(1, confirmed)
        }
    }

    @Test fun heldVoiceCanCancelOrSlideBackBeforeRelease() {
        val results = mutableListOf<Boolean>()
        compose.setContent {
            MuseHandTheme {
                MessageBar("", true, {}, {}, { error("unexpected tap") }, beginHold = { decision ->
                    decision.invokeOnCompletion { results.add(kotlinx.coroutines.runBlocking { decision.await() }) }
                })
            }
        }
        val box = compose.onNodeWithTag("home-composer-box")
        compose.mainClock.autoAdvance = false
        for (back in listOf(false, true)) {
            box.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(360L)
            box.performTouchInput { moveTo(center.copy(y = -height * 2f)) }
            compose.mainClock.advanceTimeBy(60L)
            if (back) box.performTouchInput { moveTo(center) }
            box.performTouchInput { up() }
            compose.mainClock.advanceTimeBy(60L)
        }
        compose.mainClock.autoAdvance = true
        assertEquals(listOf(false, true), results)
    }

    @Test fun microphoneTapStartsAndSecondTapFinishesAtSamePosition() {
        val active = androidx.compose.runtime.mutableStateOf(false)
        var starts = 0
        var stops = 0
        compose.setContent {
            MuseHandTheme {
                MessageBar("", !active.value, {}, {}, { starts++; active.value = true },
                    alternate = if (active.value) gg.ogzkl.musehand.R.string.home_send else null,
                    onVoiceStop = { stops++; active.value = false }, recording = active.value)
            }
        }
        compose.onNodeWithTag("composer-voice-start").performTouchInput { click(center) }
        compose.onNodeWithTag("composer-voice-stop").assertIsDisplayed()
        compose.onNodeWithTag("home-composer-box").performTouchInput { click(center.copy(x = width * .92f)) }
        compose.onNodeWithTag("composer-voice-start").assertIsDisplayed()
        assertEquals(1, starts)
        assertEquals(1, stops)
    }

    @Test fun messageBarUsesHoldToTalkWithoutStandaloneTalkButton() {
        var started = 0
        var stopped = 0
        compose.setContent {
            MuseHandTheme {
                MessageBar(
                    value = "",
                    enabled = true,
                    edit = {},
                    send = {},
                    voice = { started++ },
                    onVoiceStop = { stopped++ },
                )
            }
        }
        compose.onNodeWithText("Talk").assertDoesNotExist()
        compose.onNodeWithText("说话").assertDoesNotExist()

        val box = compose.onNodeWithTag("home-composer-box")
        // Short tap must NOT trigger hold-to-talk (reserved for opening keyboard)
        box.performTouchInput { click(center) }
        compose.runOnIdle {
            assertEquals(0, started)
            assertEquals(0, stopped)
        }

        // Long press >= 300 ms triggers voice start, release triggers voice stop
        compose.mainClock.autoAdvance = false
        box.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(360L)
        compose.waitForIdle()
        assertEquals(1, started)
        assertEquals(0, stopped)
        box.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(50L)
        compose.waitForIdle()
        compose.mainClock.autoAdvance = true
        assertEquals(1, stopped)
    }

    @Test fun workspaceCapsuleSwitchTogglesBetweenHomeAndRedesignedDetails() {
        val setup = SetupState(true, true, true, true, true, true)
        compose.setContent {
            MuseHandTheme {
                MainWorkspace(setup = setup, initialPage = 0, onSetup = {}, onPair = {})
            }
        }
        compose.onNodeWithTag("page-switch-capsule").assertIsDisplayed()
        compose.onNodeWithText("MuseHand").assertIsDisplayed()
        compose.onNodeWithText("Details").assertDoesNotExist()
        compose.onNodeWithText("Clear").assertDoesNotExist()

        // Tap dual-tone oval switch -> switches smoothly to Settings page
        compose.onNodeWithTag("page-switch-capsule").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Language").assertIsDisplayed()

        // Tap again -> returns smoothly to Home
        compose.onNodeWithTag("page-switch-capsule").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("home-avatar").assertIsDisplayed()
    }
}
