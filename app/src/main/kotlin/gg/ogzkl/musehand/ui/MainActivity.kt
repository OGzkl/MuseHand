// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.ui.perf.UiPerfMonitor
import gg.ogzkl.musehand.ui.theme.LocalLayout
import gg.ogzkl.musehand.ui.theme.LocalPalette
import gg.ogzkl.musehand.ui.theme.MuseBrandTitle
import gg.ogzkl.musehand.ui.theme.MuseHandTheme
import gg.ogzkl.musehand.ui.theme.MuseType
import gg.ogzkl.musehand.ui.theme.PageSwitchCapsule
import kotlinx.coroutines.launch

/** The app's one activity: setup until the essentials are done, then home, details and pairing. */
class MainActivity : ComponentActivity() {
    /** Bumped on every resume, so screens re-read the live setup state after a trip to Settings. */
    private val resumes = mutableIntStateOf(0)

    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(Language.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            MuseHandTheme {
                Root(resumes.intValue)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        UiPerfMonitor.attachWindow(this)
    }

    override fun onStop() {
        UiPerfMonitor.detachWindow(this)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        resumes.intValue++
        museHand.status.appInFront.value = true
    }

    override fun onPause() {
        museHand.status.appInFront.value = false
        super.onPause()
    }
}

enum class Screen { SETUP, HOME, DETAILS, PAIRING }

@Composable
private fun Root(resumes: Int) {
    val context = LocalContext.current
    val holder = rememberSaveableStateHolder()
    val paired by context.museHand.pairing.paired.collectAsStateWithLifecycle()
    val agreed by context.museHand.prefs.agreed.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    val connected by gg.ogzkl.musehand.a11y.PilotAccessibilityService.connected.collectAsStateWithLifecycle()
    var liveSetup by remember { mutableStateOf(SetupState.readFast(context)) }
    LaunchedEffect(resumes, refresh, connected, agreed) {
        liveSetup = SetupState.readAsync(context)
    }
    val setup = liveSetup.copy(
        agreed = agreed,
        paired = paired,
        accessibility = liveSetup.accessibility || connected,
    )
    // During a package update Android may rebind accessibility after the first composition.
    // A returning owner can resume setup from Home without replaying the welcome page.
    var screen by rememberSaveable { mutableStateOf(
        if (setup.agreed && (paired || context.museHand.prefs.setupStep == null)) Screen.HOME else Screen.SETUP
    ) }
    var returnTo by rememberSaveable { mutableStateOf(Screen.HOME) }
    BackHandler(enabled = screen == Screen.PAIRING) {
        screen = returnTo
    }
    val openPair = {
        returnTo = screen
        screen = Screen.PAIRING
    }
    when (screen) {
        Screen.SETUP -> holder.SaveableStateProvider("guide") {
            Onboarding(
                resumes = resumes,
                onPair = openPair,
                onDone = {
                    context.museHand.prefs.setupStep = null
                    holder.removeState("guide")
                    refresh++
                    screen = Screen.HOME
                },
                externalState = setup,
                onExternalRefresh = { refresh++ },
            )
        }
        Screen.HOME, Screen.DETAILS -> holder.SaveableStateProvider("workspace") {
            MainWorkspace(
                setup = setup,
                initialPage = if (screen == Screen.DETAILS) 1 else 0,
                onSetup = { screen = Screen.SETUP },
                onPair = openPair,
            )
        }
        Screen.PAIRING -> PairingScreen(onBack = { screen = returnTo })
    }
}

/**
 * Unified horizontal swipe workspace pairing Home (left, page 0) and Settings (right, page 1)
 * with a synchronized dual-tone oval switch capsule in the persistent top-right header.
 */
@Composable
internal fun MainWorkspace(
    setup: SetupState,
    initialPage: Int = 0,
    onSetup: () -> Unit,
    onPair: () -> Unit,
) {
    val layout = LocalLayout.current
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { 2 })
    var detailsInSubpage by rememberSaveable { mutableStateOf(false) }

    BackHandler(enabled = pagerState.currentPage == 1 && !detailsInSubpage) {
        scope.launch { pagerState.animateScrollToPage(0) }
    }

    val showTopBar = !detailsInSubpage && (pagerState.currentPage == 1 || layout.height >= 220f)
    Column(Modifier.fillMaxSize().background(palette.paper), horizontalAlignment = Alignment.CenterHorizontally) {
        if (showTopBar) {
            WorkspaceTopBar(
                progress = { (pagerState.currentPage + pagerState.currentPageOffsetFraction).coerceIn(0f, 1f) },
                onToggle = {
                    val target = if (pagerState.currentPage == 0) 1 else 0
                    scope.launch { pagerState.animateScrollToPage(target) }
                },
            )
        }
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxWidth().weight(1f),
            userScrollEnabled = !detailsInSubpage,
            beyondViewportPageCount = 1,
        ) { page ->
            when (page) {
                0 -> HomeScreen(
                    setup = setup,
                    onDetails = { scope.launch { pagerState.animateScrollToPage(1) } },
                    onSetup = onSetup,
                    onPair = onPair,
                    embeddedInPager = true,
                )
                else -> DetailsScreen(
                    setup = setup,
                    onBack = { scope.launch { pagerState.animateScrollToPage(0) } },
                    onPair = onPair,
                    onSetup = onSetup,
                    embeddedInPager = true,
                    onSubpageChanged = { detailsInSubpage = it },
                )
            }
        }
    }
}

@Composable
private fun WorkspaceTopBar(
    progress: () -> Float,
    onToggle: () -> Unit,
) {
    val layout = LocalLayout.current
    val palette = LocalPalette.current
    val detailsTitle = stringResource(R.string.details_title)
    val switchDesc = stringResource(R.string.page_switch_desc)
    val showHomeTitle by remember { derivedStateOf { progress() < 0.99f } }
    val showDetailsTitle by remember { derivedStateOf { progress() > 0.01f } }
    Row(
        Modifier
            .widthIn(max = layout.chatWidth)
            .fillMaxWidth()
            .padding(horizontal = layout.gutter, vertical = layout.vertical),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (showHomeTitle) {
                MuseBrandTitle(
                    modifier = Modifier.graphicsLayer {
                        val p = progress()
                        clip = false
                        alpha = (1f - p * 2f).coerceIn(0f, 1f)
                        translationX = -p * 12.dp.toPx()
                    },
                )
            }
            if (showDetailsTitle) {
                Text(
                    detailsTitle,
                    style = MuseType.phase,
                    color = palette.ink,
                    maxLines = 1,
                    modifier = Modifier.graphicsLayer {
                        val p = progress()
                        alpha = ((p - 0.5f) * 2f).coerceIn(0f, 1f)
                        translationX = (1f - p) * 12.dp.toPx()
                    },
                )
            }
        }
        PageSwitchCapsule(
            progress = progress,
            onToggle = onToggle,
            description = switchDesc,
        )
    }
}
