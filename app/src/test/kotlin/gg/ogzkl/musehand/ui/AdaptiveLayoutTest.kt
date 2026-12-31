package gg.ogzkl.musehand.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import gg.ogzkl.musehand.AppStatus.Link
import gg.ogzkl.musehand.core.cue.TalkPhase
import gg.ogzkl.musehand.ui.home.HomeInputs
import gg.ogzkl.musehand.ui.home.HomeModel
import gg.ogzkl.musehand.ui.theme.AdaptiveLayout
import gg.ogzkl.musehand.ui.theme.MuseHandTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w800dp-h960dp-mdpi")
class AdaptiveLayoutTest {
    @get:Rule val compose = createComposeRule()
    private val ready = HomeInputs(true, 0, Link.Ready, TalkPhase.IDLE, false, true, false)

    @Test fun keyboardResizeKeepsVideoBufferStable() {
        val height = mutableStateOf(520)
        val sizes = mutableListOf<Int>()
        val layout = AdaptiveLayout(360f, 760f, 1f)
        compose.setContent {
            val diameter = layout.portrait(324f, height.value.toFloat()).large.dp
            AvatarButton(Modifier.size(diameter), "Talk", true, {}, layout.portraitSize(324f).dp) {
                Box(Modifier.fillMaxSize().onSizeChanged { sizes.add(it.width) })
            }
        }
        for (h in listOf(320, 240, 210, 180, 240, 520)) {
            compose.runOnIdle { height.value = h }
            compose.onNodeWithTag("home-avatar").assertWidthIsEqualTo(layout.portrait(324f, h.toFloat()).large.dp)
        }
        compose.runOnIdle { assertEquals(listOf(168), sizes) }
    }

    @Test fun resizeHomeWithoutRestart() {
        val width = mutableStateOf(360)
        val height = mutableStateOf(760)
        compose.setContent {
            Box(Modifier.size(width.value.dp, height.value.dp)) {
                MuseHandTheme { HomePanel(HomeModel.of(ready), null, {}, {}, {}) }
            }
        }
        val avatar = compose.onNodeWithTag("home-avatar")
        for ((w,h) in listOf(360 to 760, 320 to 480, 760 to 320, 280 to 550, 600 to 800, 800 to 960)) {
            compose.runOnIdle { width.value = w; height.value = h }
            compose.onNodeWithText("Talk").assertIsDisplayed()
            compose.onNodeWithText("Ready to talk").assertIsDisplayed()
            val rect = avatar.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(w / 2f, rect.center.x, 1f)
            assertTrue(rect.width in 70f..231f)
            assertEquals(rect.width, rect.height, 1f)
        }
    }

    @Test fun scrollingHistoryKeepsSpaceAboveAndBelow() {
        val height = mutableStateOf(760)
        val draft = mutableStateOf("")
        val lines = List(40) { gg.ogzkl.musehand.ChatLine("msg-$it", 0, true, "Message $it") }
        compose.setContent {
            Box(Modifier.size(360.dp, height.value.dp)) {
                MuseHandTheme {
                    HomePanel(HomeModel.of(ready), null, {}, {}, {}, history = lines, composer = {
                        MessageBar(draft.value, true, { draft.value = it }, {}, null)
                    })
                }
            }
        }
        val list = compose.onNode(hasScrollToIndexAction())
        val field = compose.onNode(hasSetTextAction())
        fun checkGaps(minimum: Float) {
            val avatar = compose.onNodeWithTag("home-avatar").fetchSemanticsNode().boundsInRoot
            val area = list.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val input = field.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(area.top - avatar.bottom >= minimum)
            assertTrue(input.top - area.bottom >= minimum)
        }
        list.performScrollToIndex(18)
        checkGaps(14f)
        compose.runOnIdle { height.value = 400; draft.value = "One\nTwo\nThree" }
        checkGaps(4f)
    }

    @Test fun composerStaysUsableAfterKeyboardReducesHeight() {
        val height = mutableStateOf(560)
        val draft = mutableStateOf("")
        var sent = ""
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                Box(Modifier.size(280.dp, height.value.dp)) {
                    MuseHandTheme {
                        HomePanel(HomeModel.of(ready), null, {}, {}, {}, composer = {
                            MessageBar(draft.value, true, { draft.value = it }, { sent = draft.value }, null)
                        })
                    }
                }
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("Draft")
        compose.runOnIdle { height.value = 190 }
        compose.onNodeWithText("Draft").assertIsDisplayed()
        compose.onNodeWithText("Send").assertIsDisplayed().performClick()
        assertEquals("Draft", sent)
    }

    @Test fun multilineComposerGrowsThenScrollsAndSendsAllLines() {
        val draft = mutableStateOf("")
        var sent = ""
        compose.setContent {
            Box(Modifier.size(320.dp, 480.dp)) {
                MuseHandTheme {
                    MessageBar(draft.value, true, { draft.value = it }, { sent = draft.value }, null)
                }
            }
        }
        val field = compose.onNode(hasSetTextAction())
        fun height() = field.fetchSemanticsNode().boundsInRoot.height
        val initial = height()
        field.performTextInput("1\n2\n3\n4\n5")
        val expanded = height()
        assertTrue(expanded > initial)
        field.performTextInput("\n6\n7")
        assertEquals(expanded, height(), 1f)
        compose.runOnIdle { assertEquals("", sent) }
        compose.onNodeWithText("Send").assertIsDisplayed().performClick()
        assertEquals("1\n2\n3\n4\n5\n6\n7", sent)
    }

    @Test fun busyComposerKeepsMultilineDraftUntilReady() {
        val draft = mutableStateOf("")
        val busy = mutableStateOf(true)
        var sent = ""
        compose.setContent {
            Box(Modifier.size(320.dp, 480.dp)) {
                MuseHandTheme {
                    val inputs = ready.copy(talk = if (busy.value) TalkPhase.THINKING else TalkPhase.IDLE)
                    HomePanel(HomeModel.of(inputs),null,{},{},{},composer = {
                        MessageBar(draft.value,!busy.value,{ draft.value=it },{ sent=draft.value },null,
                            if (busy.value) gg.ogzkl.musehand.R.string.cancel_turn else null) { busy.value=false }
                    })
                }
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("Next")
        compose.onNode(hasSetTextAction()).performTextInput("\nLater")
        compose.runOnIdle { assertEquals("",sent) }
        compose.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        compose.onNodeWithText("Next\nLater").assertIsDisplayed()
        compose.runOnIdle { assertEquals("",sent) }
        compose.onNodeWithText("Send").performClick()
        assertEquals("Next\nLater",sent)
    }

    @Test fun narrowLargeTextStacksLanguages() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.8f)) {
                Box(Modifier.size(300.dp, 480.dp)) {
                    MuseHandTheme { SetupPage(Step.WELCOME, SetupState(false,false,false,false,false,false)) {} }
                }
            }
        }
        val english = compose.onNodeWithText("English").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("日本語").performScrollTo().assertIsDisplayed()
        assertTrue(english.fetchSemanticsNode().boundsInRoot.width > 180f)
    }

    @Test fun searchRemainsReachableInShortWindow() {
        compose.setContent {
            Box(Modifier.size(620.dp, 240.dp)) {
                MuseHandTheme { DetailsScreen(SetupState(true,true,true,true,true,true), {}, {}, {}) }
            }
        }
        compose.onNode(hasScrollAction()).performScrollToKey("privacy")
        compose.onNodeWithText("Blocked apps ·", substring = true).performScrollTo().performClick()
        compose.onNodeWithText("Search apps or packages").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("‹ Back").performScrollTo().performClick()
    }

    @Test fun tabletPairingColumnIsCentered() {
        compose.setContent { MuseHandTheme { ManualPairing {} } }
        val title = compose.onNodeWithText("Pair with Muse").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(title.left >= 60f && title.right <= 740f)
    }

    @Test fun portraitUsesMeasuredContentWidth() {
        val layout = AdaptiveLayout(420f, 800f, 1f)
        for (width in listOf(300f, 324f, 378f)) {
            val portrait = layout.portrait(width, 500f)
            assertEquals(width * .52f, portrait.large, .01f)
            assertEquals(width * .35f, portrait.small, .01f)
        }
    }

    @Test fun overlayBoundsAndProportions() {
        assertEquals(63, AdaptiveLayout.overlayDp(360f, true))
        assertEquals(56, AdaptiveLayout.overlayDp(240f, true))
        assertEquals(76, AdaptiveLayout.overlayDp(840f, true))
        assertEquals(52, AdaptiveLayout.overlayDp(400f, false))
        for (width in listOf(240f, 280f, 320f, 360f, 411f, 600f, 840f, 1280f)) {
            assertTrue(AdaptiveLayout.overlayDp(width, true) in 56..76)
            assertTrue(AdaptiveLayout.overlayDp(width, true) > AdaptiveLayout.overlayDp(width, false))
            assertTrue(AdaptiveLayout.overlayDp(width, false) in 48..60)
        }
    }
}
