// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import gg.ogzkl.musehand.AppStatus
import gg.ogzkl.musehand.core.command.ActionSpeed
import gg.ogzkl.musehand.talk.SpeechMode
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.RadioButton
import gg.ogzkl.musehand.core.muse.SpeechPause
import gg.ogzkl.musehand.BuildConfig
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.a11y.AppLauncher
import gg.ogzkl.musehand.a11y.shizuku.ShizukuBridge
import gg.ogzkl.musehand.a11y.shizuku.ShizukuState
import gg.ogzkl.musehand.a11y.shizuku.ShizukuToggleResult
import gg.ogzkl.musehand.cue.Notifications
import gg.ogzkl.musehand.link.MuseLinkService
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.ui.theme.ActionGroup
import gg.ogzkl.musehand.ui.theme.LocalLayout
import gg.ogzkl.musehand.ui.theme.ActionRow
import gg.ogzkl.musehand.ui.theme.Key
import gg.ogzkl.musehand.ui.theme.Module
import gg.ogzkl.musehand.ui.theme.MuseType
import gg.ogzkl.musehand.ui.theme.PageTop
import gg.ogzkl.musehand.ui.theme.SectionHeading
import gg.ogzkl.musehand.ui.theme.Signal
import gg.ogzkl.musehand.ui.theme.Space
import gg.ogzkl.musehand.ui.theme.StatusRow

@Composable
fun DetailsScreen(setup: SetupState, onBack: () -> Unit, onPair: () -> Unit, onSetup: () -> Unit) {
    val layout = LocalLayout.current
    val context = LocalContext.current
    val app = context.museHand
    val portraitState by app.pairing.portrait.status.collectAsState()
    val link by app.status.link.collectAsState()
    val trace by app.status.trace.entries.collectAsState()
    val tasks by app.status.trace.tasks.samples.collectAsState()
    val speed by app.prefs.actionSpeed.collectAsState()
    val shizukuEnabled by app.prefs.shizukuEnabled.collectAsState()
    val shizukuState by ShizukuBridge.state.collectAsState()
    val shizukuNotice by ShizukuBridge.lastNotice.collectAsState()
    LaunchedEffect(Unit) { ShizukuBridge.refresh(context) }
    val policy by app.prefs.policy.collectAsState()
    val running by MuseLinkService.running.collectAsState()
    var page by rememberSaveable { mutableStateOf("") }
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
        val commands = page == "commands"
        var query by rememberSaveable { mutableStateOf("") }
        val apps = remember(commands) {
            if (commands) emptyList() else AppLauncher(context).apps()
                .filter { it.packageName != context.packageName }
                .distinctBy { it.packageName }.sortedBy { it.label.lowercase() }
        }
        val list = rememberLazyListState()
        LaunchedEffect(query) { list.scrollToItem(0) }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(Modifier.widthIn(max = layout.pageWidth).fillMaxSize().padding(horizontal = Space.side),
                state = list, verticalArrangement = Arrangement.spacedBy(Space.s)) {
                item {
                    PageTop(stringResource(if (commands) R.string.details_commands else R.string.details_blocked), { page = "" })
                    if (!commands) {
                        Text(stringResource(R.string.details_blocked_body), style = MuseType.note)
                        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                            placeholder = { Text(stringResource(R.string.app_search)) })
                    }
                }
                if (commands) {
                    item {
                        Text(stringResource(if (trace.isEmpty()) R.string.details_no_commands else R.string.speed_trace),
                            style = MuseType.note)
                    }
                    if (tasks.isNotEmpty()) item {
                        val last = tasks.first()
                        val summary = app.status.trace.summary()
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
                    items(trace) { entry ->
                        Module {
                            val previous = trace.filter { it.atMs < entry.atMs }.maxByOrNull { it.atMs }
                            val gap = previous?.let { entry.atMs - it.atMs - it.durationMs }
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
                } else {
                    val results = apps.filter { it.label.contains(query.trim(), true) || it.packageName.contains(query.trim(), true) }
                    if (results.isEmpty()) item { Text(stringResource(R.string.no_matching_apps), style = MuseType.note) }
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
        return
    }
    var confirm by remember { mutableStateOf(false) }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            text = { Text(stringResource(R.string.details_confirm_forget)) },
            confirmButton = {
                Key(stringResource(R.string.details_forget), {
                    confirm = false
                    app.pairing.clear()
                    MuseLinkService.instance?.restartLink()
                }, fill = Signal.stop)
            },
            dismissButton = { Key(stringResource(R.string.details_keep), { confirm = false }) },
        )
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = layout.pageWidth).fillMaxSize().padding(horizontal = Space.side), state = overview) {
            item {
                PageTop(stringResource(R.string.details_title), onBack)
                ActionRow("批量应用校准", { page = "calibration" }, outward = false)
                LanguagePicker()
                SectionHeading("02", stringResource(R.string.details_link))
                Module {
                    Text(stringResource(if (policy.paused) R.string.link_paused else Notifications.linkText(link)),
                        style = MuseType.headline)
                    (link as? AppStatus.Link.Retrying)?.let {
                        Text(stringResource(R.string.link_retrying_reason, it.reason), style = MuseType.note)
                    }
                    if (link == AppStatus.Link.Ready && !policy.paused) {
                        Text(stringResource(portraitState), style = MuseType.note)
                    }
                    Toggle(stringResource(R.string.home_running), running) { on ->
                        when {
                            !on -> MuseLinkService.quit(context)
                            !setup.essentials -> onSetup()
                            else -> MuseLinkService.start(context, withMicrophone = setup.microphone)
                        }
                    }
                    Toggle(stringResource(R.string.home_pause), policy.paused, app.prefs::setPaused)
                }
                SectionHeading("", stringResource(R.string.speech_mode_title))
                Module {
                    val selected by app.prefs.speechMode.collectAsState()
                    androidx.compose.foundation.layout.Column(Modifier.selectableGroup()) {
                        for ((mode, label) in listOf(
                            SpeechMode.ALL to R.string.speech_mode_all,
                            SpeechMode.RESULT to R.string.speech_mode_result,
                            SpeechMode.SILENT to R.string.speech_mode_silent,
                        )) {
                            Row(Modifier.fillMaxWidth().selectable(selected == mode, role = Role.RadioButton) {
                                app.prefs.setSpeechMode(mode)
                            }.padding(vertical = Space.s), verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected == mode, onClick = null)
                                Text(stringResource(label), Modifier.padding(start = Space.s))
                            }
                        }
                    }
                    Text(stringResource(when (selected) {
                        SpeechMode.ALL -> R.string.speech_all_hint
                        SpeechMode.RESULT -> R.string.speech_result_hint
                        SpeechMode.SILENT -> R.string.speech_silent_hint
                    }), style = MuseType.note)
                }
                SectionHeading("", stringResource(R.string.speed_title))
                Module {
                    ActionGroup(3) { item ->
                        for ((mode, label) in listOf(ActionSpeed.STABLE to R.string.speed_stable,
                            ActionSpeed.BALANCED to R.string.speed_balanced, ActionSpeed.FAST to R.string.speed_fast)) {
                            Key(stringResource(label), { app.prefs.setSpeed(mode) }, item,
                                fill = if (mode == speed) Signal.hero else null)
                        }
                    }
                    Text(stringResource(when (speed) {
                        ActionSpeed.STABLE -> R.string.speed_slow_hint
                        ActionSpeed.BALANCED -> R.string.speed_default_hint
                        ActionSpeed.FAST -> R.string.speed_fast_hint
                    }), style = MuseType.note)
                    val delivery by app.prefs.imageDelivery.collectAsState()
                    Text(stringResource(R.string.delivery_title), style = MuseType.note)
                    val choices = androidx.compose.ui.res.stringArrayResource(R.array.delivery_modes)
                    gg.ogzkl.musehand.core.command.ImageDelivery.entries.forEach { option ->
                        Row(Modifier.fillMaxWidth().selectable(delivery == option, role = Role.RadioButton) {
                            app.prefs.setDelivery(option)
                        }.padding(vertical = Space.s), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = delivery == option,onClick = null)
                            Text(choices[option.ordinal])
                        }
                    }
                    val speechPause by app.prefs.speechPause.collectAsState()
                    Text(stringResource(R.string.speech_pause_title), style = MuseType.note)
                    ActionGroup(3) { item ->
                        for ((mode, label) in listOf(
                            SpeechPause.BRIEF to R.string.speech_pause_brief,
                            SpeechPause.NATURAL to R.string.speech_pause_natural,
                            SpeechPause.PATIENT to R.string.speech_pause_patient,
                        )) {
                            Key(stringResource(label), { app.prefs.setSpeechPause(mode) }, item,
                                fill = if (mode == speechPause) Signal.hero else null)
                        }
                    }
                    Text(stringResource(when (speechPause) {
                        SpeechPause.BRIEF -> R.string.speech_pause_brief_hint
                        SpeechPause.NATURAL -> R.string.speech_pause_natural_hint
                        SpeechPause.PATIENT -> R.string.speech_pause_patient_hint
                    }), style = MuseType.small, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val daily by app.prefs.dailyPrep.collectAsState()
                    val defer by app.prefs.deferUpdates.collectAsState()
                    Text(stringResource(R.string.daily_acceleration), style = MuseType.note)
                    val options = listOf(gg.ogzkl.musehand.core.command.PrepMode.BASELINE to R.string.prep_compat,
                        gg.ogzkl.musehand.core.command.PrepMode.L1 to R.string.prep_standard,
                        gg.ogzkl.musehand.core.command.PrepMode.AUTO to R.string.prep_smart,
                        gg.ogzkl.musehand.core.command.PrepMode.L2 to R.string.prep_high)
                    for (pair in options.chunked(2)) ActionGroup(2) { item ->
                        for ((mode,label) in pair) Key(stringResource(label), { app.prefs.setDailyPrep(mode) }, item,
                            fill = if (daily == mode) Signal.hero else null)
                    }
                    Toggle(stringResource(R.string.guide_only), policy.guideOnly) { enabled ->
                        app.prefs.setGuideOnly(enabled)
                        MuseLinkService.instance?.modeChanged()
                    }
                    Toggle(stringResource(R.string.defer_updates), defer, app.prefs::setDeferUpdates)
                    Toggle(stringResource(R.string.remember_navigation), app.prefs.rememberNavigation.collectAsState().value,
                        app.prefs::setRememberNavigation)
                    val shizukuChecked = shizukuEnabled && shizukuState == ShizukuState.READY
                    Toggle(stringResource(R.string.shizuku_title), shizukuChecked) { on ->
                        if (on) ShizukuBridge.requestEnable(context, app.prefs)
                        else ShizukuBridge.disable(app.prefs)
                    }
                    if (shizukuChecked) {
                        val animations by app.prefs.taskNoAnimation.collectAsState()
                        Toggle(stringResource(R.string.task_no_animation), animations, app.prefs::setTaskNoAnimation)
                        if (animations) {
                            val scale by app.prefs.taskScale.collectAsState()
                            ActionGroup(4) { item ->
                                for (v in app.prefs.scaleOptions)
                                    Key("$v×", { app.prefs.setTaskScale(v) }, item, fill=if (v==scale) Signal.hero else null)
                            }
                        }
                    }
                    val keyboard by app.prefs.taskNoKeyboard.collectAsState()
                    Toggle(stringResource(R.string.task_no_keyboard), keyboard, app.prefs::setTaskNoKeyboard)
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
                        color = if (shizukuError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SectionHeading("03", stringResource(R.string.details_setup))
                Module {
                    SetupLamp(R.string.setup_accessibility, setup.accessibility)
                    SetupLamp(R.string.setup_mic, setup.microphone)
                    SetupLamp(R.string.setup_notifications, setup.notifications)
                    SetupLamp(R.string.setup_battery, setup.battery)
                    SetupLamp(R.string.setup_pairing, setup.paired)
                    ActionRow(stringResource(R.string.home_setup), onSetup, outward = false)
                    ActionRow(stringResource(R.string.pair_title), if (setup.agreed) onPair else onSetup, outward = false)
                    if (setup.paired) Key(stringResource(R.string.details_forget), { confirm = true })
                }
                SectionHeading("04", stringResource(R.string.activity_privacy))
                Module {
                    ActionRow(stringResource(R.string.details_commands) + " · " + trace.size, { page = "commands" }, outward = false)
                    ActionRow("AI 操作评估与压测", { page = "evaluation" }, outward = false)
                    ActionRow(stringResource(R.string.details_blocked) + " · " + policy.blockedPackages.size, { page = "apps" }, outward = false)
                }
            }
            item {
                Text(stringResource(R.string.details_version, BuildConfig.VERSION_NAME),
                    Modifier.padding(vertical = Space.xl), style = MuseType.small)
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
        Text(label, Modifier.weight(1f), style = MuseType.note)
        Switch(checked, onCheckedChange = null)
    }
}
