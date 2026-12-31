package gg.ogzkl.musehand.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import gg.ogzkl.musehand.Evaluation
import gg.ogzkl.musehand.ui.perf.UiPerfMonitor
import gg.ogzkl.musehand.ui.theme.MuseConfirmDialog
import java.text.SimpleDateFormat
import java.util.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class EvaluationAggregate(
    val rows: List<Evaluation.Row> = emptyList(),
    val summary: String = "",
    val versions: List<Pair<String, String>> = emptyList(),
    val batches: List<Triple<Long, String, Boolean>> = emptyList(),
)

@Composable
internal fun EvaluationScreen(store: Evaluation, back: () -> Unit) {
    val all by store.rows.collectAsStateWithLifecycle()
    val automatic by store.automatic.collectAsStateWithLifecycle()
    val active by store.running.collectAsStateWithLifecycle()
    val message by store.message.collectAsStateWithLifecycle()
    var selected by remember { mutableLongStateOf(0L) }
    var days by remember { mutableIntStateOf(30) }
    var delete by remember { mutableStateOf(false) }
    val detailMode by store.detailMode.collectAsStateWithLifecycle()
    var page by remember { mutableIntStateOf(0) }
    var pendingDelete by remember { mutableLongStateOf(0L) }
    var exporting by androidx.compose.runtime.saveable.rememberSaveable { mutableLongStateOf(0L) }
    val singleExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) {
        if (it != null && exporting > 0) store.export(it, exporting)
        exporting = 0L
    }
    var timeline by remember(selected, page) { mutableStateOf("") }
    var detailSeq by remember { mutableIntStateOf(0) }
    // P1-09: Guard async detail callbacks against stale session/page results.
    LaunchedEffect(selected, page, all) {
        if (selected > 0) {
            val req = ++detailSeq
            val targetSession = selected
            val targetPage = page
            store.detail(targetSession, targetPage) { loaded ->
                if (detailSeq == req && selected == targetSession && page == targetPage) {
                    timeline = loaded
                }
            }
        } else {
            timeline = ""
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) {
        if (it != null) store.export(it)
    }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
    val finished by store.completed.collectAsStateWithLifecycle()
    LaunchedEffect(finished) { store.refresh() }
    if (pendingDelete > 0) MuseConfirmDialog(
        onDismissRequest = { pendingDelete = 0 },
        title = "删除会话 #$pendingDelete？",
        body = "将永久删除该次操作的需求、指令、页面回包和评估记录。其他会话、聊天记录及已导出的文件不受影响。",
        confirmLabel = "删除",
        dismissLabel = "取消",
        destructive = true,
        onConfirm = {
            store.deleteSession(pendingDelete)
            if (selected == pendingDelete) selected = 0
            pendingDelete = 0
        },
    )
    BackHandler { back() }
    if (delete) MuseConfirmDialog(
        onDismissRequest = { delete = false },
        title = "清空全部评估与压测记录？",
        body = "将永久删除本机所有日期的操作会话、需求、指令、页面回包、统计及标注，无法恢复。聊天记录、配对、记录设置和已导出的文件不受影响。" +
            if (active) "清空后将继续记录新任务。" else "",
        confirmLabel = "确认清空",
        dismissLabel = "取消",
        destructive = true,
        onConfirm = {
            store.clear()
            selected = 0L
            page = 0
            delete = false
        },
    )
    // P1-09: Aggregate stats, version breakdowns, and batch regressions off the UI thread.
    val aggregate by produceState(initialValue = EvaluationAggregate(), key1 = all, key2 = days) {
        value = withContext(Dispatchers.Default) {
            UiPerfMonitor.trace("Eval.aggregate") {
                val cutoff = System.currentTimeMillis() - days * 86400000L
                val filtered = all.filter { it.time >= cutoff }
                val summary = EvaluationStats.describe(filtered)
                val versions = filtered.groupBy { it.version }.map { (v, r) ->
                    v to EvaluationStats.describe(r)
                }
                val batchEntries = filtered.groupBy { it.batch }.entries.take(10).toList()
                val batches = batchEntries.mapIndexed { i, entry ->
                    val prev = batchEntries.getOrNull(i + 1)?.value
                    Triple(entry.key, EvaluationStats.describe(entry.value), prev != null && EvaluationStats.slower(entry.value, prev))
                }
                EvaluationAggregate(filtered, summary, versions, batches)
            }
        }
    }
    val rows = aggregate.rows
    Surface(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.safeDrawingPadding().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "header") {
                TextButton(back) { Text("‹ 返回") }
                Text("AI 操作评估与压测", style = MaterialTheme.typography.headlineSmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton({ export.launch("MuseHand-${System.currentTimeMillis()}.jsonl") }, enabled = !active || automatic) { Text("导出全部") }
                    TextButton({ delete = true }) { Text("清空全部记录", color = MaterialTheme.colorScheme.error) }
                }
                if (message.isNotBlank()) Text(message)
            }
            item(key = "controls") {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text("自动记录 AI 操作", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Switch(automatic, store::setAutomatic, enabled = automatic || !active)
                }
                Text("记录范围 · " + detailMode.label)
                if (!active) Row {
                    for (level in Evaluation.Detail.entries) TextButton({ store.selectDetail(level) }) {
                        Text((if (level == detailMode) "✓ " else "") + level.label)
                    }
                }
                Text(when (detailMode) {
                    Evaluation.Detail.METRICS -> "保存工具名、时间、结果和统计，不保存需求与页面正文。"
                    Evaluation.Detail.REDACTED -> "保留正文长度、页面条目数量与指令类型，隐藏需求、对话、页面文本和指令参数。"
                    Evaluation.Detail.FULL -> "记录需求、语音转写、回复、指令和页面回包。可能含姓名、地址和对话。工具正文上限 32 MiB，自动记录按任务、手动按批次计。"
                })
                Text("自动记录在重启后继续。数据仅存本机，关闭后保留历史，不保存截图或录音。")
                if (automatic) {
                    Text(if (active) "自动记录中 · 可随时导出，任务结束后可直接清空" else "自动记录未启动，请关闭后重试")
                } else {
                    val mode by store.mode.collectAsStateWithLifecycle()
                    Text("加速策略 · ${mode.name}")
                    if (!active) {
                        for (option in gg.ogzkl.musehand.core.command.PrepMode.entries) {
                            val name = listOf("基线", "影子预测（只统计）", "L1 页面索引与 OCR 预热", "L2 增加计划前瞻", "自适应")[option.ordinal]
                            TextButton({ store.mode.value = option }) { Text(if (option == mode) "✓ $name" else name) }
                        }
                    }
                    val disabled by store.disabled.collectAsStateWithLifecycle()
                    Text("允许 Muse 显式请求的优化（取消勾选可做对照）")
                    for ((key, label) in store.experiments) {
                        Row {
                            Checkbox(key !in disabled, { on ->
                                store.disabled.value = if (on) disabled - key else disabled + key
                            }, enabled = !active)
                            Text(label)
                        }
                    }
                }
                Text("最多保留 30 天、5000 个任务、10 万条事件。导出包含所有历史批次。")
                Row {
                    if (!automatic) Button({ if (active) store.stop() else store.startSelected() }) { Text(if (active) "停止记录" else "开始压测") }
                    TextButton({ store.refresh() }) { Text("刷新") }
                }
                val budget by store.budget.collectAsStateWithLifecycle()
                val report by store.report.collectAsStateWithLifecycle()
                Text(budget)
                Text(report)
            }
            item(key = "stats") {
                Row { for (d in listOf(1, 7, 30)) TextButton({ days = d }) { Text(if (days == d) "✓ 近${d}天" else "近${d}天") } }
                Text("任务成功率按人工标注计算。断言通过仅说明该步预期满足。")
                Text(aggregate.summary.ifEmpty { EvaluationStats.describe(emptyList()) })
            }
            if (aggregate.versions.isNotEmpty()) item(key = "versions") {
                Text("版本对比", style = MaterialTheme.typography.titleMedium)
                aggregate.versions.forEach { (v, desc) -> Text("$v  $desc") }
            }
            if (aggregate.batches.isNotEmpty()) item(key = "batches") {
                Text("最近批次", style = MaterialTheme.typography.titleMedium)
                for ((batchTime, desc, isSlower) in aggregate.batches) {
                    Text(fmt.format(Date(batchTime)) + "  " + desc)
                    if (isSlower) Text("耗时预警：P95 较前一批上升超过 20%，请核对场景")
                }
            }
            item(key = "sessions_header") {
                Text("操作会话 · 点击查看过程", style = MaterialTheme.typography.titleMedium)
            }
            items(rows, key = { it.id }) { r ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        TextButton({
                            selected = if (selected == r.id) 0 else r.id
                            page = 0
                        }) { Text("#${r.id}  ${fmt.format(Date(r.time))}  ${r.outcome}  ${r.ms} ms") }
                        Text("预计清理日期 " + fmt.format(Date(r.time + 30L * 86400000)) + "，达到容量上限时可能提前清理")
                        Text(r.title.ifBlank { "会话 #${r.id} · 无需求摘要" }, style = MaterialTheme.typography.titleMedium)
                        if (r.outcome != "ACTIVE") Row {
                            TextButton({
                                exporting = r.id
                                singleExport.launch("MuseHand-${r.time}-${r.id}.jsonl")
                            }, enabled = (!active || automatic) && exporting == 0L) { Text("导出本次") }
                            TextButton({ pendingDelete = r.id }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                        }
                        Text("调用 ${r.calls} · 验证通过 ${r.verified} · 循环 ${r.loops} · " + listOf("失败", "未标注", "成功")[r.verdict + 1])
                        if (selected == r.id) {
                            if (r.outcome != "ACTIVE") Row {
                                for ((i, label) in listOf("失败", "撤销标注", "成功").withIndex())
                                    TextButton({ store.grade(r.id, i - 1) }) { Text(label) }
                            }
                            if (r.outcome != "ACTIVE") {
                                Text("安全复核 · 请核对误点、越权、重复写入、漏确认和滑动顺序")
                                Row {
                                    for ((value, label) in listOf("unknown" to "未核实", "pass" to "通过", "violation" to "违规"))
                                        TextButton({ store.reviewSafety(r.id, value) }) {
                                            Text((if (r.safety == value) "✓ " else "") + label)
                                        }
                                }
                            }
                            Text("共 ${r.events} 条事件 · 正文预览每条最多 600 字，导出可查看全部已保存内容")
                            if (r.events > 25) Row {
                                TextButton({ page-- }, enabled = page > 0) { Text("上一页") }
                                TextButton({}, enabled = false) { Text("${page + 1}/${(r.events + 24) / 25}") }
                                TextButton({ page++ }, enabled = (page + 1) * 25 < r.events) { Text("下一页") }
                            }
                            Text(timeline, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

internal object EvaluationStats {
    private fun durations(rows: List<Evaluation.Row>) = rows.map { it.ms }.filter { it > 0 }.sorted()
    private fun p95(values: List<Long>) = values.getOrNull((values.size * 95 + 99) / 100 - 1) ?: 0L
    fun slower(a: List<Evaluation.Row>, b: List<Evaluation.Row>): Boolean {
        val x = durations(a)
        val y = durations(b)
        return minOf(x.size, y.size) >= 20 && p95(x) > p95(y) * 1.2
    }
    fun describe(rows: List<Evaluation.Row>): String {
        val graded = rows.count { it.verdict != 0 }
        val rate = if (graded == 0) "待标注" else "%.1f%%".format(rows.count { it.verdict == 1 } * 100.0 / graded)
        val times = durations(rows)
        val falseOk = rows.count { it.outcome == "DONE" && it.verdict < 0 }
        return "共 ${rows.size} · 已标 $graded · 成功 $rate · 疑似误报 $falseOk · 接管 ${rows.count { it.outcome == "HANDOFF" }} · P95 ${p95(times)} ms"
    }
}
