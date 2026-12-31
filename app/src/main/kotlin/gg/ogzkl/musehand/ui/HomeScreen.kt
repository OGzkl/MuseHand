package gg.ogzkl.musehand.ui

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.draw.shadow
import gg.ogzkl.musehand.ChatLine
import gg.ogzkl.musehand.ChatRestoreState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import gg.ogzkl.musehand.Finish
import gg.ogzkl.musehand.R
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import gg.ogzkl.musehand.avatar.MuseMode
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import gg.ogzkl.musehand.link.MuseLinkService
import gg.ogzkl.musehand.link.HomeMotion
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.talk.TalkTrigger
import gg.ogzkl.musehand.ui.home.*
import gg.ogzkl.musehand.ui.motion.HomeTransition
import gg.ogzkl.musehand.ui.motion.MotionEasing
import gg.ogzkl.musehand.ui.motion.MotionTokens
import gg.ogzkl.musehand.ui.perf.UiPerfMonitor
import gg.ogzkl.musehand.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(
    setup: SetupState,
    onDetails: () -> Unit,
    onSetup: () -> Unit,
    onPair: () -> Unit,
    embeddedInPager: Boolean = false,
) {
    val context = LocalContext.current
    val app = context.museHand
    val link by app.status.link.collectAsStateWithLifecycle()
    val phase by app.status.talk.collectAsStateWithLifecycle()
    val working by app.status.working.collectAsStateWithLifecycle()
    val policy by app.prefs.policy.collectAsStateWithLifecycle()
    val running by MuseLinkService.running.collectAsStateWithLifecycle()
    LaunchedEffect(setup.essentials, setup.accessibility, setup.paired, running) {
        if (gg.ogzkl.musehand.BuildConfig.DEBUG) android.util.Log.d("MuseReadiness",
            "accessibility=" + setup.accessibility + " paired=" + setup.paired + " running=" + running)
    }
    val remaining = listOf(setup.microphone, setup.notifications, setup.battery).count { !it }
    val inputs = HomeInputs(setup.essentials, remaining, link, phase, policy.paused, running, working, setup.microphone)
    val device by app.status.devicePhase.collectAsStateWithLifecycle()
    val complete by app.status.turnComplete.collectAsStateWithLifecycle()
    val quiet by app.status.quietTurn.collectAsStateWithLifecycle()
    val home = HomeModel.of(inputs)
        .let { model ->
            if (model.primary == Primary.SETUP && setup.agreed && setup.accessibility && !setup.paired)
                model.copy(phase = R.string.link_not_paired, primary = Primary.PAIR)
            else model
        }
    val awaiting by app.status.awaitingNextTool.collectAsStateWithLifecycle()
    val basePhase = if (awaiting && home.phase == R.string.talk_thinking) R.string.home_wait_next else home.phase
    val display = inputs.displayPhase(basePhase, device, complete || quiet)
    var longWait by remember(display) { mutableStateOf(false) }
    LaunchedEffect(display) {
        if (display == R.string.talk_thinking || display == R.string.home_wait_next) {
            delay(8_000)
            longWait = true
        }
    }
    val rawRestore by app.chat.restoreState.collectAsStateWithLifecycle()
    val restoreState = if (setup.agreed && setup.paired) rawRestore else ChatRestoreState.Empty
    val history = (restoreState as? ChatRestoreState.Ready)?.messages.orEmpty()
    val intro by app.motion.home.collectAsStateWithLifecycle(initialValue = HomeMotion.Waiting)
    val name by app.pairing.portrait.displayName.collectAsStateWithLifecycle()
    val end by app.journal.end.collectAsStateWithLifecycle()
    val prompt by app.journal.waiting.collectAsStateWithLifecycle()
    LaunchedEffect(prompt) {
        val pending = prompt ?: return@LaunchedEffect
        kotlinx.coroutines.delay(app.journal.remainingWait())
        app.journal.expire(pending)
    }
    val portrait by app.pairing.portrait.face.collectAsStateWithLifecycle()
    val textInFlight by app.status.textInFlight.collectAsStateWithLifecycle()
    LaunchedEffect(setup.paired) { if (!setup.paired) app.status.draft.value = "" }
    val ready = gg.ogzkl.musehand.AppStatus.canSendNow(
        running = running, essentials = setup.essentials, paused = policy.paused,
        working = working, link = link, talk = phase, textInFlight = false,
    )
    val press: () -> Unit = {
        when (home.primary) {
            Primary.TALK, Primary.SEND -> TalkTrigger.press(context)
            Primary.STOP -> context.startService(Intent(context, MuseLinkService::class.java).setAction(MuseLinkService.ACTION_STOP_WORK))
            Primary.RESUME -> app.prefs.setPaused(false)
            Primary.START -> MuseLinkService.start(context, withMicrophone = setup.microphone)
            Primary.PAIR -> onPair()
            Primary.SETUP -> onSetup()
        }
    }
    val cancelWait = home.talking && home.primary == Primary.TALK
    val alternate = when {
        ready -> null
        cancelWait -> R.string.cancel_turn
        home.primary != Primary.TALK -> home.primary.label
        else -> null
    }
    Box(Modifier.fillMaxSize()) {
        HomePanel(
            home = home,
            banner = null,
            dismiss = { app.status.banner.value = null },
            details = onDetails,
            portrait = portrait,
            motion = intro.clip,
            pendingWelcome = intro.pending,
            name = name ?: "Muse",
            history = history,
            restoreState = restoreState,
            clearHistory = { app.chat.clear(); app.journal.newTurn() },
            outcome = end?.takeIf { it == gg.ogzkl.musehand.cue.TaskEnd.INTERRUPTED && history.lastOrNull()?.notice != true }
                ?.let { stringResource(it.message) }.orEmpty(),
            textInFlight = textInFlight,
            phaseOverride = when {
                policy.paused && end == gg.ogzkl.musehand.cue.TaskEnd.HANDOFF -> R.string.wait_owner
                ready && prompt != null && device == gg.ogzkl.musehand.DevicePhase.IDLE -> when (prompt?.kind) {
                    "choice" -> R.string.wait_muse_choice
                    "confirm" -> R.string.wait_muse_confirm
                    "detail" -> R.string.wait_muse_detail
                    else -> R.string.wait_muse_input
                }
                longWait -> R.string.home_wait_long
                ready && device == gg.ogzkl.musehand.DevicePhase.IDLE -> R.string.home_phase_ready
                else -> display
            },
            composer = if (setup.agreed && setup.paired) ({
                HomeComposerSection(
                    ready = ready,
                    textInFlight = textInFlight,
                    microphone = setup.microphone,
                    recording = home.primary == Primary.SEND,
                    alternate = alternate,
                    cancelWait = cancelWait,
                    onPress = press,
                )
            }) else null,
            press = press,
            embeddedInPager = embeddedInPager,
        )
        HomeBannerOverlay(
            bannerFlow = app.status.banner,
            onDismiss = { shown -> app.status.banner.compareAndSet(shown, null) },
            modifier = Modifier.align(Alignment.TopCenter),
        )
    }
}

/** Isolated input/prompt section so typing into draft never recomposes avatar, chat, or header (P0-02, P0-06). */
@Composable
private fun HomeComposerSection(
    ready: Boolean,
    textInFlight: Boolean,
    microphone: Boolean,
    recording: Boolean,
    alternate: Int?,
    cancelWait: Boolean,
    onPress: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.museHand
    val draft by app.status.draft.collectAsStateWithLifecycle()
    val holdScope = rememberCoroutineScope()
    val prompt by app.journal.waiting.collectAsStateWithLifecycle()
    if (ready && !textInFlight) prompt?.let { pending ->
        InteractionBar(pending, app.journal.countHint(), draft.isBlank(), { label ->
            if (app.status.draft.compareAndSet(draft, label)) app.evaluation.choice(pending.options.indexOf(label))
        }, { app.journal.newTurn() })
    }
    MessageBar(
        value = draft,
        enabled = ready && !textInFlight,
        edit = { app.status.draft.value = it },
        send = {
            if (MuseLinkService.instance?.talk?.sendText() != true)
                android.widget.Toast.makeText(context, R.string.text_busy, android.widget.Toast.LENGTH_SHORT).show()
        },
        voice = if (microphone) ({ TalkTrigger.press(context) }) else null,
        alternate = alternate,
        onVoiceStop = TalkTrigger::finishListeningNow,
        beginHold = { decision ->
            holdScope.launch {
                if (!MuseLinkService.micReady.value) {
                    if (!MuseLinkService.start(context, withMicrophone = true)) return@launch
                    kotlinx.coroutines.withTimeoutOrNull(3000L) { MuseLinkService.micReady.first { it } }
                        ?: return@launch
                }
                MuseLinkService.instance?.talk?.beginHold(decision)
            }
        },
        recording = recording,
        micLevel = { app.status.micLevel },
    ) {
        if (cancelWait) MuseLinkService.instance?.cancelPendingTurn() else onPress()
    }
}

/** Isolated banner host so auto-dismiss timers do not recompose HomePanel (P0-02). */
@Composable
private fun HomeBannerOverlay(
    bannerFlow: StateFlow<Finish?>,
    onDismiss: (Finish) -> Unit,
    modifier: Modifier = Modifier,
) {
    val banner by bannerFlow.collectAsStateWithLifecycle()
    LaunchedEffect(banner) {
        val shown = banner ?: return@LaunchedEffect
        delay(3000)
        onDismiss(shown)
    }
    if (banner != null) {
        HomeBannerBar(banner!!, { onDismiss(banner!!) }, modifier)
    }
}

@Composable
private fun HomeBannerBar(banner: Finish, dismiss: () -> Unit, modifier: Modifier = Modifier) {
    val layout = LocalLayout.current
    val palette = LocalPalette.current
    val bannerShape = RoundedCornerShape(20.dp)
    val bannerShadow = if (palette.dark) Color.Black.copy(alpha = 0.45f) else Color(0xFF3A3026).copy(alpha = 0.16f)
    val bannerBorder = if (palette.dark) Color.White.copy(alpha = 0.10f) else palette.hairline
    Row(
        modifier
            .widthIn(max = layout.chatWidth)
            .fillMaxWidth()
            .padding(horizontal = layout.gutter, vertical = Space.s)
            .shadow(6.dp, bannerShape, ambientColor = bannerShadow, spotColor = bannerShadow)
            .background(palette.surface, bannerShape)
            .border(0.75.dp, bannerBorder, bannerShape)
            .clip(bannerShape)
            .clickable(onClickLabel = stringResource(R.string.home_banner_close), onClick = dismiss)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(Space.l),
        horizontalArrangement = Arrangement.spacedBy(Space.m),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Lamp(if (banner.ok) Signal.done else Signal.stop, true)
        Column(Modifier.weight(1f)) {
            Text(banner.title, style = MuseType.phase)
            Text(banner.body, style = MuseType.mono, maxLines = 3)
        }
        Text(stringResource(R.string.home_banner_close), style = MuseType.keySmall, color = palette.ink2)
    }
}

private const val HOLD_TO_TALK_MS = 300L

@Composable
internal fun MessageBar(
    value: String,
    enabled: Boolean,
    edit: (String) -> Unit,
    send: () -> Unit,
    voice: (() -> Unit)?,
    alternate: Int? = null,
    onVoiceStop: () -> Unit = {},
    micLevel: () -> Float = { 0f },
    recording: Boolean = false,
    beginHold: ((kotlinx.coroutines.CompletableDeferred<Boolean>) -> Unit)? = null,
    onAlternate: () -> Unit = {},
) {
    val layout = LocalLayout.current
    val palette = LocalPalette.current
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val haptics = LocalHapticFeedback.current
    var focused by remember { mutableStateOf(false) }
    var holdingVoice by remember { mutableStateOf(false) }
    var cancelling by remember { mutableStateOf(false) }
    val currentBeginHold by rememberUpdatedState(beginHold)
    val canHoldVoice = !recording && enabled && value.isEmpty() && voice != null && alternate == null
    val currentCanHold by rememberUpdatedState(canHoldVoice)
    val currentVoiceStart by rememberUpdatedState(voice)
    val currentVoiceStop by rememberUpdatedState(onVoiceStop)

    val submit = {
        if (enabled && value.isNotBlank()) {
            focus.clearFocus()
            send()
        }
    }
    val capsuleShape = RoundedCornerShape(28.dp)
    val animSpec = tween<Color>(if (MotionEasing.shouldAnimate()) 180 else 0, easing = MotionEasing.Standard)
    val capsuleBg by animateColorAsState(
        targetValue = if (cancelling) Color(0xffb4233b) else if (holdingVoice) palette.ink else palette.surface,
        animationSpec = animSpec,
        label = "composerBg",
    )
    val capsuleBorder by animateColorAsState(
        targetValue = when {
            holdingVoice -> Color.White.copy(alpha = if (palette.dark) 0.16f else 0.10f)
            focused -> palette.ink.copy(alpha = if (palette.dark) 0.44f else 0.34f)
            else -> if (palette.dark) Color.White.copy(alpha = 0.10f) else palette.hairline
        },
        animationSpec = animSpec,
        label = "composerBorder",
    )
    val fieldShadow = if (palette.dark) Color.Black.copy(alpha = 0.30f) else Color(0xFF3A3026).copy(alpha = if (holdingVoice) 0.16f else 0.10f)
    val showExternalAction = !holdingVoice && !recording && alternate != null
    val showInlineSend = !holdingVoice && alternate == null && value.isNotBlank()

    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Box(
            Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 52.dp)
                .testTag("home-composer-box")
                .shadow(
                    elevation = if (holdingVoice) 4.dp else 2.dp,
                    shape = capsuleShape,
                    ambientColor = fieldShadow,
                    spotColor = fieldShadow,
                )
                .background(capsuleBg, capsuleShape)
                .border(if (focused || holdingVoice) 1.dp else 0.75.dp, capsuleBorder, capsuleShape)
                .clip(capsuleShape)
                // Long-press on empty composer starts voice; release immediately finishes voice without popping keyboard.
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        if (!currentCanHold) return@awaitEachGesture
                        val downPos = down.position
                        val endedEarly = withTimeoutOrNull(HOLD_TO_TALK_MS) {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                                if (!change.pressed) return@withTimeoutOrNull true
                                if ((change.position - downPos).getDistance() > viewConfiguration.touchSlop) {
                                    return@withTimeoutOrNull true
                                }
                            }
                            @Suppress("UNREACHABLE_CODE")
                            true
                        }
                        if (endedEarly == null && currentCanHold) {
                            holdingVoice = true
                            focus.clearFocus()
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            val decision = kotlinx.coroutines.CompletableDeferred<Boolean>()
                            val start = currentBeginHold
                            var sendHeld = false
                            try {
                                if (start != null) start(decision) else currentVoiceStart?.invoke()
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val finger = event.changes.singleOrNull { it.id == down.id } ?: break
                                    val interrupted = finger.isConsumed || event.changes.size != 1
                                    event.changes.forEach { it.consume() }
                                    if (interrupted) break
                                    val distance = downPos.y - finger.position.y
                                    val cancel = distance >= (if (cancelling) 36.dp else 56.dp).toPx()
                                    if (cancel != cancelling) {
                                        cancelling = cancel
                                        haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                                    }
                                    if (!finger.pressed) {
                                        sendHeld = !cancelling && event.type == androidx.compose.ui.input.pointer.PointerEventType.Release
                                        break
                                    }
                                }
                            } finally {
                                decision.complete(sendHeld)
                                cancelling = false
                                holdingVoice = false
                                haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                                if (start == null && sendHeld) currentVoiceStop()
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (holdingVoice || recording) {
                Row(
                    Modifier.fillMaxWidth()
                        .then(if (holdingVoice) Modifier else Modifier
                            .testTag("composer-voice-stop")
                            .clickable(role = Role.Button, onClick = onVoiceStop))
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                ) {
                    val recordingInk = if (cancelling) Color.White else if (holdingVoice) palette.paper else palette.ink
                    VoicePulseBars(color = recordingInk, level = micLevel)
                    Text(
                        stringResource(when {
                            cancelling -> R.string.voice_hold_cancel
                            holdingVoice -> R.string.voice_hold_listening
                            else -> R.string.talk_listening
                        }),
                        style = MuseType.keySmall,
                        color = recordingInk,
                        maxLines = 1,
                    )
                }
            } else {
                Row(
                    Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                ) {
                    Box(
                        Modifier.weight(1f).padding(vertical = 8.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        BasicTextField(
                            value = value,
                            onValueChange = edit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { focused = it.isFocused },
                            textStyle = MuseType.body.copy(color = palette.ink),
                            cursorBrush = SolidColor(palette.ink),
                            minLines = 1,
                            maxLines = 5,
                            decorationBox = { innerTextField ->
                                if (value.isEmpty()) {
                                    Text(
                                        stringResource(if (voice != null && alternate == null) R.string.text_hint_hold else R.string.text_hint),
                                        style = MuseType.body,
                                        color = palette.ink2.copy(alpha = 0.60f),
                                        maxLines = 1,
                                    )
                                }
                                innerTextField()
                            },
                        )
                    }
                    AnimatedVisibility(
                        visible = showInlineSend,
                        enter = fadeIn(tween(140)) + scaleIn(tween(140), initialScale = 0.90f),
                        exit = fadeOut(tween(110)) + scaleOut(tween(110), targetScale = 0.90f),
                    ) {
                        val sendShape = RoundedCornerShape(20.dp)
                        Box(
                            Modifier
                                .heightIn(min = 38.dp)
                                .clip(sendShape)
                                .background(palette.ink.copy(alpha = if (enabled) 1f else 0.45f), sendShape)
                                .clickable(enabled = enabled && value.isNotBlank(), role = Role.Button, onClick = submit)
                                .padding(horizontal = 16.dp, vertical = 9.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                stringResource(R.string.home_send),
                                style = MuseType.keySmall,
                                color = palette.paper,
                                maxLines = 1,
                            )
                        }
                    }
                    if (!showInlineSend && voice != null && alternate == null) {
                        Box(
                            Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(palette.key.copy(alpha = if (palette.dark) 0.55f else 0.72f), CircleShape)
                                .testTag("composer-voice-start")
                                .clickable(enabled = enabled, role = Role.Button,
                                    onClickLabel = stringResource(R.string.action_talk)) {
                                    focus.clearFocus()
                                    voice()
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            MicGlyph(color = palette.ink2.copy(alpha = if (enabled) 0.72f else 0.35f))
                        }
                    }
                }
            }
        }
        if (showExternalAction) {
            val minWidth = HomeTransition.stableComposerActionMinWidth(layout.fontScale)
            val maxWidth = (layout.chatWidth * .36f).coerceAtLeast(minWidth)
            Key(
                stringResource(alternate),
                onAlternate,
                Modifier.widthIn(min = minWidth, max = maxWidth),
                fill = Signal.hero,
            )
        }
    }
}

/** Minimalist microphone affordance inside the empty composer capsule indicating hold-to-talk readiness. */
@Composable
private fun MicGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(16.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.6.dp.toPx()
        val capW = w * 0.36f
        val capH = h * 0.48f
        drawRoundRect(
            color = color,
            topLeft = Offset((w - capW) / 2f, h * 0.08f),
            size = Size(capW, capH),
            cornerRadius = CornerRadius(capW / 2f, capW / 2f),
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke),
        )
        drawArc(
            color = color,
            startAngle = 15f,
            sweepAngle = 150f,
            useCenter = false,
            topLeft = Offset(w * 0.18f, h * 0.28f),
            size = Size(w * 0.64f, h * 0.42f),
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke, cap = StrokeCap.Round),
        )
        drawLine(
            color = color,
            start = Offset(w / 2f, h * 0.70f),
            end = Offset(w / 2f, h * 0.88f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(w * 0.34f, h * 0.88f),
            end = Offset(w * 0.66f, h * 0.88f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

/** Lightweight 3-bar audio level indicator inside the active hold-to-talk capsule. */
@Composable
private fun VoicePulseBars(color: Color, level: () -> Float, modifier: Modifier = Modifier) {
    var phase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        if (!MotionEasing.shouldAnimate()) return@LaunchedEffect
        while (true) {
            delay(33L)
            phase = (phase + 0.28f) % 6.283185f
        }
    }
    Canvas(modifier.size(width = 18.dp, height = 16.dp)) {
        val amp = level().coerceIn(0f, 1f)
        val stroke = 2.4.dp.toPx()
        val xs = floatArrayOf(size.width * 0.2f, size.width * 0.5f, size.width * 0.8f)
        val offsets = floatArrayOf(0f, 1.4f, 2.8f)
        for (i in 0..2) {
            val wave = 0.5f + 0.5f * kotlin.math.sin(phase + offsets[i])
            val ratio = (0.32f + 0.30f * wave + 0.38f * amp).coerceIn(0.28f, 1f)
            val half = (size.height * ratio) / 2f
            val cy = size.height / 2f
            drawLine(color, Offset(xs[i], cy - half), Offset(xs[i], cy + half), stroke, StrokeCap.Round)
        }
    }
}

@Composable
internal fun HomePanel(home: HomeModel, banner: Finish?, dismiss: () -> Unit, details: () -> Unit, press: () -> Unit,
    composer: (@Composable () -> Unit)? = null,
    shortcuts: (@Composable () -> Unit)? = null,
    textInFlight: Boolean = false,
    phaseOverride: Int? = null,
    pendingWelcome: Boolean = false,
    motion: java.io.File? = null, name: String = "Muse", outcome: String = "",
    history: List<ChatLine> = emptyList(), clearHistory: (() -> Unit)? = null,
    transcript: String = "", reply: String = "", portrait: android.graphics.Bitmap? = null,
    restoreState: ChatRestoreState? = null,
    embeddedInPager: Boolean = false,
) {
    val layout = LocalLayout.current
    val palette = LocalPalette.current
    val ink = palette.ink
    val label = stringResource(home.primary.label)
    val isLoadingHistory = restoreState is ChatRestoreState.Loading
    val messages = remember(history, transcript, reply, outcome) {
        history + listOf(ChatLine("user", 0, true, transcript), ChatLine("reply", 0, false, reply),
            ChatLine("result", 0, false, outcome, true)).filter { it.text.isNotBlank() }
    }
    val entered = messages.isNotEmpty()
    // P0-05: Keep initial position stable during async history restore; snap directly to chat layout if history exists.
    var initialRestored by remember { mutableStateOf(!isLoadingHistory) }
    val move = remember { Animatable(if (entered) 1f else 0f) }
    LaunchedEffect(entered, isLoadingHistory) {
        if (isLoadingHistory) return@LaunchedEffect
        val target = if (entered) 1f else 0f
        if (!initialRestored) {
            initialRestored = true
            move.snapTo(target)
        } else if (MotionEasing.shouldAnimate()) {
            move.animateTo(target, MotionEasing.liftTween(entered))
        } else {
            move.snapTo(target)
        }
    }
    val greeting = !isLoadingHistory && !entered && motion?.name?.startsWith("waking-") == true &&
        home.primary != Primary.STOP && !home.talking
    val phaseLabel = phaseOverride ?: home.phase
    val ready = phaseLabel == R.string.home_phase_ready && !home.talking && home.primary != Primary.STOP
    val waiting = (isLoadingHistory || pendingWelcome) && ready && !entered && !greeting
    // 0 = welcome, 1 = invisible text at the handover, 2 = ready.
    var firstFrame by remember { mutableStateOf<java.io.File?>(null) }
    LaunchedEffect(motion) { if (motion == null) firstFrame = null }
    val transition = remember { Animatable(if (greeting || waiting) 1f else 2f) }
    val entrance = remember { Animatable(0f) }
    LaunchedEffect(greeting, ready, waiting, if (greeting) motion else null) {
        when {
            waiting -> transition.snapTo(1f)
            greeting -> {
                transition.snapTo(0f)
                entrance.snapTo(0f)
                // A missing video surface must never prevent a text-only greeting.
                kotlinx.coroutines.withTimeoutOrNull(MotionTokens.WELCOME_FIRST_FRAME_WAIT_MS) {
                    snapshotFlow { firstFrame }.first { it == motion }
                }
                if (MotionEasing.shouldAnimate()) {
                    entrance.animateTo(1f, MotionEasing.welcomeEntranceTween())
                } else {
                    entrance.snapTo(1f)
                }
            }
            !ready -> transition.snapTo(2f)
            transition.value < 2f -> {
                if (MotionEasing.shouldAnimate()) {
                    transition.animateTo(1f, MotionEasing.welcomeFadeOutTween())
                    transition.animateTo(2f, MotionEasing.readyFadeInTween())
                } else {
                    transition.snapTo(2f)
                }
            }
        }
    }
    val welcoming by remember(greeting, ready) {
        derivedStateOf { greeting || (ready && transition.value < 1f) }
    }
    val liftIncomplete by remember { derivedStateOf { move.value < 0.999f } }
    val showIntro = welcoming || ready || (entered && liftIncomplete)
    if (gg.ogzkl.musehand.BuildConfig.DEBUG) {
        val stage = when {
            entered || !ready -> "inactive"
            waiting -> "waiting"
            welcoming -> "welcome"
            else -> "ready"
        }
        LaunchedEffect(stage) { android.util.Log.d("MHIntro", stage) }
    }
    val canClearHistory = history.isNotEmpty() && clearHistory != null && !textInFlight && !home.talking && home.primary != Primary.STOP
    Box(Modifier.fillMaxSize().background(palette.paper), Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = layout.chatWidth)
                .fillMaxSize()
                .padding(horizontal = layout.gutter)
                .padding(top = if (embeddedInPager) 0.dp else layout.vertical, bottom = layout.vertical),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!embeddedInPager && (layout.height >= 220f || composer == null)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    MuseBrandTitle(Modifier.weight(1f))
                    shortcuts?.invoke()
                    Spacer(Modifier.width(Space.s))
                    PageSwitchCapsule(
                        progress = { 0f },
                        onToggle = details,
                        description = stringResource(R.string.page_switch_desc),
                    )
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val geometry = remember(layout, maxWidth, maxHeight) {
                    UiPerfMonitor.trace("Home.measure") { layout.portrait(maxWidth.value, maxHeight.value) }
                }
                val renderSize = remember(layout, maxWidth) { layout.portraitSize(maxWidth.value).dp }
                val limit = maxWidth * layout.bubbleFraction
                val chatTopGap = HomeTransition.chatTopGap(maxHeight, geometry.small.dp)
                val chatBottomGap = HomeTransition.chatBottomGap(maxHeight, geometry.small.dp)
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    // P0-03 & P0-04: Read move.value strictly in the layout phase so lift frames cause zero recomposition.
                    Box(Modifier.layout { _, _ ->
                        val frame = HomeTransition.avatarFrame(geometry, renderSize.value, move.value)
                        layout(0, frame.topOffsetDp.dp.roundToPx().coerceAtLeast(0)) {}
                    })
                    val tap = home.primary == Primary.STOP || !textInFlight && (home.primary == Primary.TALK || home.primary == Primary.SEND)
                    AvatarButton(
                        modifier = Modifier.layout { measurable, _ ->
                            val frame = HomeTransition.avatarFrame(geometry, renderSize.value, move.value)
                            val side = frame.diameterDp.dp.roundToPx().coerceAtLeast(1)
                            val placeable = measurable.measure(Constraints.fixed(side, side))
                            layout(side, side) { placeable.place(0, 0) }
                        },
                        label = label,
                        enabled = tap,
                        press = press,
                        renderSize = renderSize,
                        listening = home.primary == Primary.SEND,
                        onReleaseListening = gg.ogzkl.musehand.talk.TalkTrigger::finishListeningNow,
                        framed = portrait != null || motion != null,
                    ) {
                        androidx.compose.animation.Crossfade(
                            portrait,
                            Modifier.fillMaxSize(),
                            animationSpec = tween(MotionTokens.PORTRAIT_CROSSFADE_MS),
                            label = "portrait",
                        ) { face ->
                            if (face == null) Sprout(home.look.mode, Modifier.fillMaxSize())
                            else androidx.compose.foundation.Image(face.asImageBitmap(), null, Modifier.fillMaxSize().clip(CircleShape))
                        }
                        if (motion != null) androidx.compose.ui.viewinterop.AndroidView(
                            factory = { context -> MotionView(context, onStarted = { file ->
                                firstFrame = file
                                context.museHand.motion.started(file)
                            }, onFinished = context.museHand.motion::finished) },
                            modifier = Modifier.fillMaxSize().clip(CircleShape),
                            update = { it.show(motion) },
                        )
                    }
                    if (waiting) {
                        Spacer(Modifier.height((layout.introSp + 8).dp * 2 + layout.vertical * 2))
                    } else if (showIntro && liftIncomplete) {
                        Text(if (welcoming) stringResource(R.string.muse_welcome, name) else stringResource(R.string.home_phase_ready),
                            Modifier.layout { measurable, constraints ->
                                val text = measurable.measure(constraints)
                                val currentLift = move.value
                                layout(text.width, (text.height * (1f - currentLift)).toInt().coerceAtLeast(0)) { text.place(0, 0) }
                            }.graphicsLayer {
                                val currentLift = move.value
                                val reveal = if (welcoming) entrance.value else 1f
                                translationY = (1f - reveal) * 6.dp.toPx()
                                alpha = reveal * (if (greeting) 1f else kotlin.math.abs(transition.value - 1f)) *
                                    (1f - currentLift * 1.6f).coerceAtLeast(0f)
                            }.padding(horizontal = Space.s, vertical = layout.vertical)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            color = ink, minLines = 2,
                            style = MuseType.phase.copy(fontSize = layout.introSp.sp, lineHeight = (layout.introSp + 8).sp),
                            textAlign = TextAlign.Center)
                    } else if (!ready) {
                        Text(stringResource(phaseLabel), Modifier.padding(Space.l)
                            .semantics { liveRegion = LiveRegionMode.Polite }, color = ink,
                            style = if (entered) MuseType.headline else MuseType.phase, textAlign = TextAlign.Center)
                    }
                    if (home.talking) Meter(home.look, ink)
                    if (entered) {
                        // Keep stable chat gaps outside the scrolling viewport without per-frame padding thrashing.
                        ChatTimeline(
                            lines = messages,
                            name = name,
                            limit = limit,
                            modifier = Modifier.fillMaxWidth().weight(1f).padding(top = chatTopGap, bottom = chatBottomGap),
                            onClearHistory = if (canClearHistory) clearHistory else null,
                        )
                    }
                }
            }
            if (home.primary == Primary.STOP && composer == null) {
                Text(stringResource(R.string.task_stop_hint), style = MuseType.note, color = palette.ink2,
                    modifier = Modifier.padding(vertical = layout.vertical), textAlign = TextAlign.Center)
            } else if (composer != null) composer()
            else if (!textInFlight) Key(label, press, Modifier.fillMaxWidth().heightIn(min = layout.actionHeight),
                fill = Signal.hero, style = MuseType.phase)
        }
        if (banner != null) {
            HomeBannerBar(banner, dismiss)
        }
    }
}

@Composable
private fun Sprout(mode: MuseMode, modifier: Modifier) {
    Canvas(modifier) {
        val scale = 1.12f
        val d = (size.minDimension / 100f) * scale
        val ox = (size.width - 100f * d) / 2f
        val oy = (size.height - 96f * d) / 2f
        fun p(x: Int, y: Int) = Offset(ox + x * d, oy + y * d)
        val cocoa = Color(0xFF412B20)
        val tan = Color(0xFFDFB68C)
        drawLine(cocoa, p(49, 26), p(55, 13), 2 * d, StrokeCap.Round)
        drawOval(Color(0xFF83935D), p(53, 7), Size(15 * d, 9 * d))
        for (x in listOf(16, 84)) drawCircle(tan, 10 * d, p(x, 60))
        drawRoundRect(Brush.radialGradient(listOf(Color(0xFFFFE7C6), tan, Color(0xFFC19069)),
            p(37, 35), 62 * d), p(13, 20), Size(74 * d, 68 * d), CornerRadius(32 * d, 32 * d))
        for (x in listOf(37, 63)) {
            drawCircle(Color(0x55E78769), 5 * d, p(if (x < 50) 28 else 72, 63))
            if (mode == MuseMode.OFF || mode == MuseMode.THINKING)
                drawLine(cocoa, p(x - 3, 53), p(x + 3, 53), 2 * d, StrokeCap.Round)
            else {
                drawCircle(cocoa, (if (mode == MuseMode.LISTENING) 4 else 3) * d, p(x, 52))
                drawCircle(Color.White, d, p(x - 1, 51))
            }
        }
        if (mode == MuseMode.SPEAKING) drawCircle(cocoa, 4 * d, p(50, 63))
        else drawArc(cocoa, if (mode == MuseMode.ERROR) 205f else 25f, 130f, false,
            p(44, if (mode == MuseMode.ERROR) 62 else 56), Size(12 * d, 9 * d),
            style = androidx.compose.ui.graphics.drawscope.Stroke(2 * d, cap = StrokeCap.Round))
    }
}
