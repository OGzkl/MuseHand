// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.ui

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import gg.ogzkl.musehand.a11y.AppLauncher
import gg.ogzkl.musehand.a11y.PilotAccessibilityService
import gg.ogzkl.musehand.core.command.LauncherApp
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.ui.theme.MuseConfirmDialog
import gg.ogzkl.musehand.ui.theme.PageTop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal fun calibrationEligible(flags: Int?): Boolean =
    flags != null && (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) == 0

internal fun pendingLaunches(order: List<String>, selected: Set<String>, done: Set<String>,
    skipped: Set<String>, blocked: Set<String>, self: String) =
    order.distinct().filter { it != self && it in selected && it !in done && it !in skipped && it !in blocked }

@Composable
internal fun CalibrationScreen(exit: () -> Unit) {
    val ctx = LocalContext.current
    val app = ctx.museHand
    val policy by app.prefs.policy.collectAsStateWithLifecycle()
    val busy by app.status.working.collectAsStateWithLifecycle()
    val connected by PilotAccessibilityService.connected.collectAsStateWithLifecycle()
    val store = remember { ctx.getSharedPreferences("launch_calibration", 0) }
    val launcher = remember { AppLauncher(ctx) }
    var apps by remember { mutableStateOf<List<LauncherApp>>(emptyList()) }
    var appsLoaded by remember { mutableStateOf(false) }
    fun readRaw(key: String) = store.getStringSet(key, emptySet()).orEmpty().toSet()
    var selected by remember { mutableStateOf(readRaw("selected")) }
    var done by remember { mutableStateOf(readRaw("done")) }
    var skipped by remember { mutableStateOf(readRaw("skipped")) }
    // P0-09: Enumerate installed apps asynchronously and preserve persisted sets until loaded.
    LaunchedEffect(Unit) {
        val inventory = launcher.inventoryAsync()
        val eligible = withContext(Dispatchers.Default) {
            inventory
                .filter { it.packageName != ctx.packageName && calibrationEligible(it.flags) }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
                .map { LauncherApp(it.label, it.packageName) }
        }
        val valid = eligible.map { it.packageName }.toSet()
        apps = eligible
        selected = selected intersect valid
        done = done intersect valid
        skipped = skipped intersect valid
        appsLoaded = true
    }
    val order = remember(apps) { apps.map { it.packageName } }
    var query by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("遇到小米提示，请核对目标后手动选「始终允许」。打开成功不代表已永久授权。") }
    var reset by remember { mutableStateOf(false) }
    val allowed = selected - policy.blockedPackages
    val pending = pendingLaunches(order, allowed, done, skipped, policy.blockedPackages, ctx.packageName)
    val visible = remember(apps, query) {
        apps.filter { it.label.contains(query, true) || it.packageName.contains(query, true) }
    }
    val pickable = visible.map { it.packageName }.toSet() - policy.blockedPackages - done
    val reason = when {
        !appsLoaded -> "正在加载应用列表…"
        policy.paused -> "访问已暂停"
        policy.guideOnly -> "仅引导模式已开启"
        busy -> "请先结束当前操作任务"
        !connected -> "请先开启 MuseHand 无障碍服务"
        else -> null
    }
    fun save() {
        if (!appsLoaded) return
        store.edit().putStringSet("selected", selected).putStringSet("done", done)
            .putStringSet("skipped", skipped).apply()
    }
    fun pause() { running = false; note = "已暂停，进度已保存" }
    BackHandler { if (running) pause() else exit() }
    // Never resume unattended after recreation. Only start from this visible page.
    LaunchedEffect(running, reason, policy.blockedPackages) {
        if (!running) return@LaunchedEffect
        if (reason != null) { pause(); return@LaunchedEffect }
        val service = PilotAccessibilityService.current ?: run { pause(); return@LaunchedEffect }
        fun safe(pkg: String): Boolean {
            val p = app.prefs.policy.value
            return running && !p.paused && !p.guideOnly && pkg !in p.blockedPackages &&
                !app.status.working.value && PilotAccessibilityService.current === service
        }
        for (pkg in pending) {
            val target = apps.first { it.packageName == pkg }
            for (seconds in 3 downTo 1) {
                note = "${seconds} 秒后打开 ${target.label} · 可随时暂停"
                delay(1000)
                if (!safe(pkg) || !app.status.appInFront.value) { pause(); return@LaunchedEffect }
            }
            fun halt(message: String) { running = false; note = "${target.label} · $message" }
            val flags = runCatching { ctx.packageManager.getApplicationInfo(pkg, 0).flags }.getOrNull()
            if (!calibrationEligible(flags)) {
                skipped = skipped + pkg
                save()
                continue
            }
            if (!launcher.launch(target)) { halt("启动失败，可重试或跳过"); return@LaunchedEffect }
            note = "等待 ${target.label} 打开。如未自动返回，请手动回到 MuseHand。"
            val start = SystemClock.elapsedRealtime()
            var opened = false
            var left = false
            while (SystemClock.elapsedRealtime() - start < 45000) {
                delay(200)
                if (!safe(pkg)) { pause(); return@LaunchedEffect }
                if (!app.status.appInFront.value) left = true
                if (left && app.status.appInFront.value) break
                if (left && runCatching { service.foregroundMatches(pkg) }.getOrDefault(false)) {
                    delay(650)
                    if (!safe(pkg)) { pause(); return@LaunchedEffect }
                    if (!runCatching { service.foregroundMatches(pkg) }.getOrDefault(false)) continue
                    opened = true
                    done = done + pkg
                    save()
                    // Only bring our own task back. Never interact with a permission dialog.
                    runCatching {
                        service.startActivity(Intent(service, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                    }
                    break
                }
            }
            if (!opened) { halt("未验证打开，已暂停。可重试或跳过"); return@LaunchedEffect }
            val wait = SystemClock.elapsedRealtime()
            while (!app.status.appInFront.value && SystemClock.elapsedRealtime() - wait < 6000) delay(200)
            if (!app.status.appInFront.value) { halt("已打开，请返回后继续"); return@LaunchedEffect }
        }
        running = false
        note = "本批已结束，可单独重试跳过的应用"
    }
    if (reset) MuseConfirmDialog(
        onDismissRequest = { reset = false },
        title = "清空校准记录？",
        body = "仅清空此页选择和进度，不会撤销系统授权。",
        confirmLabel = "清空",
        dismissLabel = "取消",
        destructive = true,
        onConfirm = {
            selected = emptySet()
            done = emptySet()
            skipped = emptySet()
            save()
            reset = false
            note = "已清空"
        },
    )
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp).navigationBarsPadding()) {
        PageTop("批量应用校准", { if (running) pause() else exit() })
        Text("已打开 ${(allowed intersect done).size} / ${allowed.size}    待校准 ${pending.size}    跳过 ${(allowed intersect skipped).size}")
        Spacer(Modifier.height(8.dp))
        Text(reason ?: note, style = MaterialTheme.typography.bodyMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { if (running) pause() else running = true },
                enabled = running || (reason == null && pending.isNotEmpty())) {
                Text(if (running) "暂停" else if (done.isEmpty()) "开始校准" else "继续校准")
            }
            if (!running) {
                TextButton(onClick = { skipped = skipped + pending.first(); save() }, enabled = pending.isNotEmpty()) { Text("跳过下一项") }
                TextButton(onClick = { reset = true }) { Text("重置") }
            }
        }
        if (!running) {
            OutlinedTextField(query, { query = it }, label = { Text("搜索应用或包名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row {
                TextButton(onClick = { selected = selected + pickable; skipped = skipped - pickable; save() }) { Text(if (query.isBlank()) "全选非系统应用" else "全选结果") }
                TextButton(onClick = { selected = selected - visible.map { it.packageName }.toSet(); save() }) { Text("取消选择") }
            }
        }
        LazyColumn(Modifier.weight(1f)) {
            if (!appsLoaded) {
                item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            } else items(if (running) apps.filter { it.packageName in allowed } else visible, key = { it.packageName }) { item ->
                val pkg = item.packageName
                val blocked = pkg in policy.blockedPackages
                val status = when {
                    blocked -> "受限"
                    pkg in done -> "已打开"
                    pkg in skipped -> "已跳过"
                    pkg == pending.firstOrNull() -> "下一项"
                    else -> ""
                }
                Row(Modifier.fillMaxWidth().toggleable(pkg in allowed && pkg !in skipped, enabled = !running && !blocked) {
                    selected = if (it) selected + pkg else selected - pkg
                    skipped = skipped - pkg
                    save()
                }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(pkg in allowed && pkg !in skipped, null, enabled = !running && !blocked)
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text(item.label)
                        Text(pkg, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(status, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
