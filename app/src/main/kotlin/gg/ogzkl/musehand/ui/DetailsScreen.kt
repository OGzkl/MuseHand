// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import gg.ogzkl.musehand.AppStatus
import gg.ogzkl.musehand.BuildConfig
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.a11y.AppLauncher
import gg.ogzkl.musehand.a11y.shizuku.ShizukuBridge
import gg.ogzkl.musehand.a11y.shizuku.ShizukuState
import gg.ogzkl.musehand.a11y.shizuku.ShizukuToggleResult
import gg.ogzkl.musehand.core.command.ActionSpeed
import gg.ogzkl.musehand.core.command.ImageDelivery
import gg.ogzkl.musehand.core.command.LauncherApp
import gg.ogzkl.musehand.core.command.PrepMode
import gg.ogzkl.musehand.core.cue.TalkPhase
import gg.ogzkl.musehand.core.muse.SpeechPause
import gg.ogzkl.musehand.cue.Notifications
import gg.ogzkl.musehand.link.MuseLinkService
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.talk.SpeechMode
import gg.ogzkl.musehand.ui.theme.ActionGroup
import gg.ogzkl.musehand.ui.theme.ActionRow
import gg.ogzkl.musehand.ui.theme.Key
import gg.ogzkl.musehand.ui.theme.Lamp
import gg.ogzkl.musehand.ui.theme.LocalLayout
import gg.ogzkl.musehand.ui.theme.LocalPalette
import gg.ogzkl.musehand.ui.theme.Module
import gg.ogzkl.musehand.ui.theme.MuseConfirmDialog
import gg.ogzkl.musehand.ui.theme.UnpairKey
import gg.ogzkl.musehand.ui.theme.MuseSegmentedControl
import gg.ogzkl.musehand.ui.theme.MuseSwitch
import gg.ogzkl.musehand.ui.theme.MuseType
import gg.ogzkl.musehand.ui.theme.PageTop
import gg.ogzkl.musehand.ui.theme.SectionHeading
import gg.ogzkl.musehand.ui.theme.SettingDivider
import gg.ogzkl.musehand.ui.theme.Signal
import gg.ogzkl.musehand.ui.theme.Space
import gg.ogzkl.musehand.ui.theme.StatusRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun DetailsScreen(
    setup: SetupState,
    onBack: () -> Unit,
    onPair: () -> Unit,
    onSetup: () -> Unit,
    embeddedInPager: Boolean = false,
    onSubpageChanged: (Boolean) -> Unit = {},
) {
    val layout = LocalLayout.current
    val palette = LocalPalette.current
    val context = LocalContext.current
    val app = context.museHand
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { ShizukuBridge.refresh(context) } }
    var page by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(page) { onSubpageChanged(page.isNotEmpty()) }
    DisposableEffect(Unit) { onDispose { onSubpageChanged(false) } }

    val overview = rememberLazyListState()
    if (page == "calibration") {
        CalibrationScreen { page = "" }
        return
    }
    if (page == "evaluation") {
        EvaluationScreen(app.evaluation) { page = "" }
        return
    }
    if (page.isNotEmpty()) {
        BackHandler { page = "" }
        if (page == "commands") DetailsCommandsSubpage(onBack = { page = "" })
        else DetailsBlockedAppsSubpage(onBack = { page = "" })
        return
    }

    var confirmForget by remember { mutableStateOf(false) }
    var confirmClearChat by remember { mutableStateOf(false) }
    if (confirmForget) {
        MuseConfirmDialog(
            onDismissRequest = { confirmForget = false },
            title = stringResource(R.string.details_forget),
            body = stringResource(R.string.details_confirm_forget),
            confirmLabel = stringResource(R.string.details_forget),
            dismissLabel = stringResource(R.string.details_keep),
            destructive = true,
            onConfirm = {
                confirmForget = false
                app.pairing.clear()
                MuseLinkService.instance?.restartLink()
            },
        )
    }
    if (confirmClearChat) {
        MuseConfirmDialog(
            onDismissRequest = { confirmClearChat = false },
            title = stringResource(R.string.chat_clear_title),
            body = stringResource(R.string.chat_retention),
            confirmLabel = stringResource(R.string.chat_clear),
            dismissLabel = stringResource(android.R.string.cancel),
            destructive = true,
            onConfirm = {
                confirmClearChat = false
                app.chat.clear()
                app.journal.newTurn()
            },
        )
    }

    // P0-08: Split redesigned Settings into independent keyed lazy cards with local state subscriptions.
    Box(Modifier.fillMaxSize().background(palette.paper), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            Modifier
                .widthIn(max = layout.pageWidth)
                .fillMaxSize()
                .padding(horizontal = Space.side),
            state = overview,
            contentPadding = PaddingValues(top = if (embeddedInPager) Space.xs else 0.dp, bottom = Space.xxl),
        ) {
            if (!embeddedInPager) {
                item(key = "header") {
                    PageTop(stringResource(R.string.details_title), onBack)
                }
            }
            item(key = "link") {
                DetailsLinkSection(setup = setup, onSetup = onSetup, topSection = embeddedInPager)
            }
            item(key = "language") {
                LanguagePicker()
            }
            item(key = "speech") {
                DetailsSpeechSection()
            }
            item(key = "speed") {
                DetailsSpeedSection()
            }
            item(key = "shizuku") {
                DetailsShizukuSection()
            }
            item(key = "setup") {
                DetailsSetupSection(
                    setup = setup,
                    onSetup = onSetup,
                    onPair = onPair,
                    onForget = { confirmForget = true },
                )
            }
            item(key = "privacy") {
                DetailsPrivacySection(
                    onOpenPage = { page = it },
                    onRequestClearChat = { confirmClearChat = true },
                )
            }
            item(key = "version") {
                Text(
                    stringResource(R.string.details_version, BuildConfig.VERSION_NAME),
                    Modifier.fillMaxWidth().padding(top = Space.xl, bottom = Space.m),
                    style = MuseType.small,
                    color = palette.ink2.copy(alpha = 0.65f),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun DetailsLinkSection(setup: SetupState, onSetup: () -> Unit, topSection: Boolean) {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val app = context.museHand
    val portraitState by app.pairing.portrait.status.collectAsStateWithLifecycle()
    val link by app.status.link.collectAsStateWithLifecycle()
    val policy by app.prefs.policy.collectAsStateWithLifecycle()
    val running by MuseLinkService.running.collectAsStateWithLifecycle()

    if (!topSection) SectionHeading("02", stringResource(R.string.details_link))
    Module(Modifier.padding(top = if (topSection) Space.s else 0.dp)) {
        val statusLamp = when {
            policy.paused -> Signal.hero
            link == AppStatus.Link.Ready && running -> Signal.done
            link is AppStatus.Link.Retrying -> Signal.hero
            else -> Signal.socket
        }
        val statusLit = !policy.paused && running && (link == AppStatus.Link.Ready || link is AppStatus.Link.Retrying)
        Row(
            Modifier.fillMaxWidth().padding(bottom = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            Lamp(statusLamp, lit = statusLit, size = 10.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(if (policy.paused) R.string.link_paused else Notifications.linkText(link)),
                    style = MuseType.headline,
                    color = palette.ink,
                )
                val subtitle = when {
                    link is AppStatus.Link.Retrying -> stringResource(R.string.link_retrying_reason, (link as AppStatus.Link.Retrying).reason)
                    link == AppStatus.Link.Ready && !policy.paused -> stringResource(portraitState)
                    else -> null
                }
                if (subtitle != null) {
                    Text(subtitle, style = MuseType.small, color = palette.ink2)
                }
            }
        }
        SettingDivider()
        Toggle(stringResource(R.string.home_running), running) { on ->
            when {
                !on -> MuseLinkService.quit(context)
                !setup.essentials -> onSetup()
                else -> MuseLinkService.start(context, withMicrophone = setup.microphone)
            }
        }
        SettingDivider()
        Toggle(stringResource(R.string.home_pause), policy.paused, app.prefs::setPaused)
    }
}

@Composable
private fun DetailsSpeechSection() {
    val palette = LocalPalette.current
    val app = LocalContext.current.museHand
    val selected by app.prefs.speechMode.collectAsStateWithLifecycle()
    val speechPause by app.prefs.speechPause.collectAsStateWithLifecycle()

    SectionHeading("", stringResource(R.string.speech_mode_title))
    Module {
        MuseSegmentedControl(
            options = listOf(
                SpeechMode.ALL to stringResource(R.string.speech_mode_all),
                SpeechMode.RESULT to stringResource(R.string.speech_mode_result),
                SpeechMode.SILENT to stringResource(R.string.speech_mode_silent),
            ),
            selectedValue = selected,
            onSelect = app.prefs::setSpeechMode,
        )
        Text(
            stringResource(when (selected) {
                SpeechMode.ALL -> R.string.speech_all_hint
                SpeechMode.RESULT -> R.string.speech_result_hint
                SpeechMode.SILENT -> R.string.speech_silent_hint
            }),
            style = MuseType.small,
            color = palette.ink2,
        )
        SettingDivider()
        Text(stringResource(R.string.speech_pause_title), style = MuseType.note, color = palette.ink)
        MuseSegmentedControl(
            options = listOf(
                SpeechPause.BRIEF to stringResource(R.string.speech_pause_brief),
                SpeechPause.NATURAL to stringResource(R.string.speech_pause_natural),
                SpeechPause.PATIENT to stringResource(R.string.speech_pause_patient),
            ),
            selectedValue = speechPause,
            onSelect = app.prefs::setSpeechPause,
        )
        Text(
            stringResource(when (speechPause) {
                SpeechPause.BRIEF -> R.string.speech_pause_brief_hint
                SpeechPause.NATURAL -> R.string.speech_pause_natural_hint
                SpeechPause.PATIENT -> R.string.speech_pause_patient_hint
            }),
            style = MuseType.small,
            color = palette.ink2,
        )
    }
}

@Composable
private fun DetailsSpeedSection() {
    val palette = LocalPalette.current
    val app = LocalContext.current.museHand
    val speed by app.prefs.actionSpeed.collectAsStateWithLifecycle()
    val delivery by app.prefs.imageDelivery.collectAsStateWithLifecycle()
    val daily by app.prefs.dailyPrep.collectAsStateWithLifecycle()
    val defer by app.prefs.deferUpdates.collectAsStateWithLifecycle()
    val rememberNav by app.prefs.rememberNavigation.collectAsStateWithLifecycle()
    val policy by app.prefs.policy.collectAsStateWithLifecycle()
    val keyboard by app.prefs.taskNoKeyboard.collectAsStateWithLifecycle()

    SectionHeading("", stringResource(R.string.speed_title))
    Module {
        MuseSegmentedControl(
            options = listOf(
                ActionSpeed.STABLE to stringResource(R.string.speed_stable),
                ActionSpeed.BALANCED to stringResource(R.string.speed_balanced),
                ActionSpeed.FAST to stringResource(R.string.speed_fast),
            ),
            selectedValue = speed,
            onSelect = app.prefs::setSpeed,
        )
        Text(
            stringResource(when (speed) {
                ActionSpeed.STABLE -> R.string.speed_slow_hint
                ActionSpeed.BALANCED -> R.string.speed_default_hint
                ActionSpeed.FAST -> R.string.speed_fast_hint
            }),
            style = MuseType.small,
            color = palette.ink2,
        )
        SettingDivider()
        Text(stringResource(R.string.delivery_title), style = MuseType.note, color = palette.ink)
        val choices = stringArrayResource(R.array.delivery_modes)
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            ImageDelivery.entries.forEach { option ->
                val active = delivery == option
                val rowShape = RoundedCornerShape(14.dp)
                val rim = if (palette.dark) Color.White.copy(alpha = 0.08f) else palette.hairline.copy(alpha = 0.85f)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(rowShape)
                        .background(if (active) palette.key.copy(alpha = if (palette.dark) 0.72f else 0.85f) else Color.Transparent, rowShape)
                        .then(if (active) Modifier.border(0.5.dp, rim, rowShape) else Modifier)
                        .selectable(active, role = Role.RadioButton) { app.prefs.setDelivery(option) }
                        .padding(horizontal = Space.m, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.m),
                ) {
                    Box(
                        Modifier
                            .size(16.dp)
                            .border(
                                width = if (active) 5.dp else 1.5.dp,
                                color = if (active) palette.ink else palette.ink2.copy(alpha = 0.45f),
                                shape = CircleShape,
                            ),
                    )
                    Text(
                        choices[option.ordinal],
                        style = MuseType.note.copy(fontWeight = if (active) FontWeight.Medium else FontWeight.Normal),
                        color = if (active) palette.ink else palette.ink2,
                    )
                }
            }
        }
        SettingDivider()
        Text(stringResource(R.string.daily_acceleration), style = MuseType.note, color = palette.ink)
        val options = listOf(
            PrepMode.BASELINE to R.string.prep_compat,
            PrepMode.L1 to R.string.prep_standard,
            PrepMode.AUTO to R.string.prep_smart,
            PrepMode.L2 to R.string.prep_high,
        )
        for (pair in options.chunked(2)) {
            ActionGroup(2) { item ->
                for ((mode, label) in pair) {
                    Key(
                        stringResource(label),
                        { app.prefs.setDailyPrep(mode) },
                        item,
                        fill = if (daily == mode) Signal.hero else null,
                    )
                }
            }
        }
        SettingDivider()
        Toggle(stringResource(R.string.guide_only), policy.guideOnly) { enabled ->
            app.prefs.setGuideOnly(enabled)
            MuseLinkService.instance?.modeChanged()
        }
        SettingDivider()
        Toggle(stringResource(R.string.defer_updates), defer, app.prefs::setDeferUpdates)
        SettingDivider()
        Toggle(stringResource(R.string.remember_navigation), rememberNav, app.prefs::setRememberNavigation)
        SettingDivider()
        Toggle(stringResource(R.string.task_no_keyboard), keyboard, app.prefs::setTaskNoKeyboard)
    }
}

@Composable
private fun DetailsShizukuSection() {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val app = context.museHand
    val shizukuEnabled by app.prefs.shizukuEnabled.collectAsStateWithLifecycle()
    val shizukuState by ShizukuBridge.state.collectAsStateWithLifecycle()
    val shizukuNotice by ShizukuBridge.lastNotice.collectAsStateWithLifecycle()
    val shizukuChecked = shizukuEnabled && shizukuState == ShizukuState.READY

    SectionHeading("", stringResource(R.string.shizuku_title))
    Module {
        Toggle(stringResource(R.string.shizuku_title), shizukuChecked) { on ->
            if (on) ShizukuBridge.requestEnable(context, app.prefs)
            else ShizukuBridge.disable(app.prefs)
        }
        if (shizukuChecked) {
            SettingDivider()
            val animations by app.prefs.taskNoAnimation.collectAsStateWithLifecycle()
            Toggle(stringResource(R.string.task_no_animation), animations, app.prefs::setTaskNoAnimation)
            if (animations) {
                val scale by app.prefs.taskScale.collectAsStateWithLifecycle()
                MuseSegmentedControl(
                    options = app.prefs.scaleOptions.map { it to "$it×" },
                    selectedValue = scale,
                    onSelect = app.prefs::setTaskScale,
                )
            }
        }
        val shizukuHint = when (shizukuNotice) {
            ShizukuToggleResult.NOT_INSTALLED -> R.string.shizuku_need_install
            ShizukuToggleResult.SERVICE_NOT_RUNNING -> R.string.shizuku_need_service
            ShizukuToggleResult.PENDING_PERMISSION -> R.string.shizuku_pending_permission
            ShizukuToggleResult.PERMISSION_DENIED -> R.string.shizuku_denied
            else -> when {
                shizukuEnabled && shizukuState != ShizukuState.READY -> R.string.shizuku_fallback_note
                shizukuState == ShizukuState.READY -> R.string.shizuku_status_ready
                shizukuState == ShizukuState.PERMISSION_REQUIRED -> R.string.shizuku_status_permission
                shizukuState == ShizukuState.SERVICE_NOT_RUNNING -> R.string.shizuku_status_stopped
                else -> R.string.shizuku_status_not_installed
            }
        }
        val shizukuError = shizukuNotice in setOf(
            ShizukuToggleResult.NOT_INSTALLED,
            ShizukuToggleResult.SERVICE_NOT_RUNNING,
            ShizukuToggleResult.PERMISSION_DENIED,
        ) || (shizukuEnabled && shizukuState != ShizukuState.READY)
        Text(
            stringResource(shizukuHint),
            style = MuseType.small,
            color = if (shizukuError) Color(0xFF9E3B33) else palette.ink2,
        )
    }
}

@Composable
private fun DetailsSetupSection(setup: SetupState, onSetup: () -> Unit, onPair: () -> Unit, onForget: () -> Unit) {
    SectionHeading("03", stringResource(R.string.details_setup))
    Module {
        SetupLamp(R.string.setup_accessibility, setup.accessibility)
        SetupLamp(R.string.setup_mic, setup.microphone)
        SetupLamp(R.string.setup_notifications, setup.notifications)
        SetupLamp(R.string.setup_battery, setup.battery)
        SetupLamp(R.string.setup_pairing, setup.paired)
        SettingDivider()
        ActionRow(stringResource(R.string.home_setup), onSetup, outward = false)
        SettingDivider()
        ActionRow(stringResource(R.string.pair_title), if (setup.agreed) onPair else onSetup, outward = false)
        if (setup.paired) {
            Spacer(Modifier.height(Space.xs))
            UnpairKey(
                text = stringResource(R.string.details_forget),
                onClick = onForget,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun DetailsPrivacySection(onOpenPage: (String) -> Unit, onRequestClearChat: () -> Unit) {
    val app = LocalContext.current.museHand
    val trace by app.status.trace.entries.collectAsStateWithLifecycle()
    val policy by app.prefs.policy.collectAsStateWithLifecycle()
    val chatLines by app.chat.lines.collectAsStateWithLifecycle()
    val textInFlight by app.status.textInFlight.collectAsStateWithLifecycle()
    val talkPhase by app.status.talk.collectAsStateWithLifecycle()
    val working by app.status.working.collectAsStateWithLifecycle()
    val canClear = chatLines.isNotEmpty() && !textInFlight && !working && talkPhase == TalkPhase.IDLE

    SectionHeading("04", stringResource(R.string.activity_privacy))
    Module {
        ActionRow("批量应用校准", { onOpenPage("calibration") }, outward = false)
        SettingDivider()
        ActionRow(stringResource(R.string.details_commands) + " · " + trace.size, { onOpenPage("commands") }, outward = false)
        SettingDivider()
        ActionRow("AI 操作评估与压测", { onOpenPage("evaluation") }, outward = false)
        SettingDivider()
        ActionRow(stringResource(R.string.details_blocked) + " · " + policy.blockedPackages.size, { onOpenPage("apps") }, outward = false)
        SettingDivider()
        ActionRow(
            title = stringResource(R.string.chat_clear_action),
            onClick = onRequestClearChat,
            outward = false,
            enabled = canClear,
            badge = if (chatLines.isEmpty()) stringResource(R.string.chat_clear_empty) else "${chatLines.size}",
        )
    }
}

@Composable
private fun DetailsCommandsSubpage(onBack: () -> Unit) {
    val layout = LocalLayout.current
    val app = LocalContext.current.museHand
    val trace by app.status.trace.entries.collectAsStateWithLifecycle()
    val tasks by app.status.trace.tasks.samples.collectAsStateWithLifecycle()
    val list = rememberLazyListState()
    // Precompute gaps once in O(n log n) instead of O(n^2) inside LazyColumn items.
    val entriesWithGaps = remember(trace) {
        val sortedByTime = trace.sortedBy { it.atMs }
        val prevByAt = HashMap<Long, Pair<Long, Long>>(sortedByTime.size)
        var lastAt = Long.MIN_VALUE
        var lastEnd = 0L
        var bestBeforeAt = Long.MIN_VALUE
        var bestBeforeEnd = 0L
        for (entry in sortedByTime) {
            if (entry.atMs != lastAt) {
                bestBeforeAt = lastAt
                bestBeforeEnd = lastEnd
                lastAt = entry.atMs
                lastEnd = entry.atMs + entry.durationMs
            } else {
                lastEnd = maxOf(lastEnd, entry.atMs + entry.durationMs)
            }
            if (bestBeforeAt != Long.MIN_VALUE) {
                prevByAt[entry.atMs] = bestBeforeAt to bestBeforeEnd
            }
        }
        trace.mapIndexed { idx, entry ->
            val prev = prevByAt[entry.atMs]
            val gap = prev?.let { entry.atMs - it.second }
            Triple(idx, entry, gap)
        }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = layout.pageWidth).fillMaxSize().padding(horizontal = Space.side),
            state = list, verticalArrangement = Arrangement.spacedBy(Space.s)) {
            item(key = "top") {
                PageTop(stringResource(R.string.details_commands), onBack)
            }
            item(key = "hint") {
                Text(stringResource(if (trace.isEmpty()) R.string.details_no_commands else R.string.speed_trace),
                    style = MuseType.note)
            }
            if (tasks.isNotEmpty()) item(key = "summary") {
                val last = tasks.first()
                val summary = remember(tasks) { app.status.trace.summary() }
                Module {
                    Text(stringResource(R.string.task_summary, tasks.size,
                        tasks.count { it.success } * 100 / tasks.size, tasks.map { it.steps }.average()),
                        style = MuseType.headline)
                    Text(stringResource(R.string.task_last, last.elapsedMs, last.localMs, last.steps,
                        last.firstCommandMs?.toString() ?: "—", last.recovered), style = MuseType.note)
                    Text(stringResource(R.string.task_percentiles, summary.p50Ms, summary.p95Ms),
                        style = MuseType.small)
                }
            }
            items(entriesWithGaps, key = { (idx, entry, _) -> "${entry.atMs}_${entry.command}_$idx" }) { (_, entry, gap) ->
                Module {
                    Text(
                        stringResource(R.string.details_command_line, entry.command, entry.code, entry.durationMs),
                        style = MuseType.mono,
                        color = if (entry.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                    )
                    val other = (entry.durationMs - entry.queueMs - entry.readMs - entry.imageMs - entry.uploadMs).coerceAtLeast(0)
                    if (entry.source.isNotEmpty()) Text(buildString {
                        append(entry.source)
                        if (entry.reused) append(" · 复用")
                        append(" · 观察 ${entry.observations} 次 · 接管 ${entry.handoffs} 次")
                        if (entry.recognitionMs > 0) append(" · 另计转写 ${entry.recognitionMs} 毫秒")
                    }, style = MuseType.small)
                    Text(stringResource(R.string.timing_parts, entry.queueMs, entry.readMs, entry.imageMs,
                        entry.uploadMs, other), style = MuseType.small)
                    if (entry.screenReads > 0 || entry.visionMs > 0 || entry.settleMs > 0)
                        Text(stringResource(R.string.task_parts, entry.screenReads, entry.settleMs, entry.visionMs),
                            style = MuseType.small)
                    if (entry.imageBytes > 0) Text(stringResource(R.string.image_stats, entry.captures,
                        entry.encodes, entry.imageBytes), style = MuseType.note)
                    if (entry.steps.isNotEmpty()) Text(stringResource(R.string.timing_steps,
                        entry.steps.joinToString(" / ")), style = MuseType.small)
                    if (gap != null && gap >= 0) Text(stringResource(R.string.speed_gap, gap),
                        style = MuseType.small, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun DetailsBlockedAppsSubpage(onBack: () -> Unit) {
    val layout = LocalLayout.current
    val palette = LocalPalette.current
    val context = LocalContext.current
    val app = context.museHand
    val policy by app.prefs.policy.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<LauncherApp>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    // P0-09: Load launcher apps asynchronously off the UI thread.
    LaunchedEffect(Unit) {
        val fresh = AppLauncher(context).appsAsync()
        apps = withContext(Dispatchers.Default) {
            fresh.filter { it.packageName != context.packageName }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
        }
        loaded = true
    }
    val results = remember(apps, query) {
        val q = query.trim()
        if (q.isEmpty()) apps
        else apps.filter { it.label.contains(q, true) || it.packageName.contains(q, true) }
    }
    val list = rememberLazyListState()
    LaunchedEffect(query) { list.scrollToItem(0) }
    val searchShape = RoundedCornerShape(22.dp)
    val rim = if (palette.dark) Color.White.copy(alpha = 0.10f) else palette.hairline
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = layout.pageWidth).fillMaxSize().padding(horizontal = Space.side),
            state = list, verticalArrangement = Arrangement.spacedBy(Space.s)) {
            item(key = "top") {
                PageTop(stringResource(R.string.details_blocked), onBack)
                Text(stringResource(R.string.details_blocked_body), style = MuseType.note, color = palette.ink2)
                Spacer(Modifier.height(Space.s))
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = searchShape,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = palette.surface,
                        unfocusedContainerColor = palette.surface,
                        focusedBorderColor = palette.ink.copy(alpha = 0.36f),
                        unfocusedBorderColor = rim,
                        cursorColor = palette.ink,
                    ),
                    placeholder = { Text(stringResource(R.string.app_search), color = palette.ink2.copy(alpha = 0.65f)) },
                )
            }
            if (!loaded) {
                item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(vertical = Space.xl), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = palette.ink)
                    }
                }
            } else if (results.isEmpty()) {
                item(key = "empty") { Text(stringResource(R.string.no_matching_apps), style = MuseType.note, color = palette.ink2) }
            } else {
                items(results, key = { it.packageName + "/" + it.label }) { launcher ->
                    val blocked = launcher.packageName in policy.blockedPackages
                    Row(
                        Modifier.fillMaxWidth().toggleable(blocked, role = Role.Checkbox) { on ->
                            val packages = policy.blockedPackages
                            app.prefs.setBlocked(if (on) packages + launcher.packageName else packages - launcher.packageName)
                        }.padding(vertical = Space.m),
                        horizontalArrangement = Arrangement.spacedBy(Space.m),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = blocked, onCheckedChange = null)
                        Text(launcher.label)
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupLamp(label: Int, ok: Boolean) {
    val value = stringResource(if (ok) R.string.done_mark else R.string.state_off)
    StatusRow(stringResource(label), ok, value, value)
}

@Composable
private fun Toggle(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = change).padding(vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MuseType.note, color = LocalPalette.current.ink)
        MuseSwitch(checked, onCheckedChange = null)
    }
}
