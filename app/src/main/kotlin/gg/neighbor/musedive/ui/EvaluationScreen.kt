package gg.neighbor.musedive.ui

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
import gg.neighbor.musedive.Evaluation
import java.text.SimpleDateFormat
import java.util.*

@Composable
internal fun EvaluationScreen(store: Evaluation, back: () -> Unit) {
    val all by store.rows.collectAsState()
    val automatic by store.automatic.collectAsState()
    val active by store.running.collectAsState()
    val message by store.message.collectAsState()
    var selected by remember { mutableLongStateOf(0L) }
    var days by remember { mutableIntStateOf(30) }
    var delete by remember { mutableStateOf(false) }
    var detailed by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(0) }
    var pendingDelete by remember { mutableLongStateOf(0L) }
    var exporting by androidx.compose.runtime.saveable.rememberSaveable { mutableLongStateOf(0L) }
    val singleExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) {
        if (it != null && exporting > 0) store.export(it, exporting)
        exporting = 0L
    }
    val detail = remember(selected,page) { kotlinx.coroutines.flow.MutableStateFlow("") }
    val timeline by detail.collectAsState()
    LaunchedEffect(selected,page,all) {
        if (selected > 0) store.detail(selected,page) { detail.value=it }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) {
        if (it != null) store.export(it)
    }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss",Locale.getDefault()) }
    val finished by store.completed.collectAsState()
    LaunchedEffect(finished) { store.refresh() }
    if (pendingDelete > 0) AlertDialog(onDismissRequest={ pendingDelete=0 },
        title={ Text("删除会话 #$pendingDelete？") },
        text={ Text("将永久删除该次操作的需求、指令、页面回包和评估记录。其他会话、聊天记录及已导出的文件不受影响。") },
        confirmButton={ TextButton({
            store.deleteSession(pendingDelete)
            if (selected==pendingDelete) selected=0
            pendingDelete=0
        }) { Text("删除") } },
        dismissButton={ TextButton({ pendingDelete=0 }) { Text("取消") } })
    BackHandler { back() }
    if (delete) AlertDialog(onDismissRequest = { delete = false }, title = { Text("清空全部评估记录？") },
        confirmButton = { TextButton({ store.clear(); delete = false }) { Text("清空") } },
        dismissButton = { TextButton({ delete = false }) { Text("取消") } })
    val rows = remember(days,all) { all.filter { it.time >= System.currentTimeMillis()-days*86400000L } }
    Surface(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.safeDrawingPadding().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                TextButton(back) { Text("‹ 返回") }
                Text("AI 操作评估与压测",style=MaterialTheme.typography.headlineSmall)
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text("自动记录 AI 操作", Modifier.weight(1f), style=MaterialTheme.typography.titleMedium)
                    Switch(automatic, store::setAutomatic, enabled=automatic || !active)
                }
                Text("开启后持续记录需求、语音转写、Muse 回复、指令、页面回包、耗时和结果，重启后继续。仅保存在本机，关闭后保留历史。")
                Text("记录可能包含地址、聊天等隐私。敏感字段会脱敏，不保存原始截图和录音。自动记录每个任务最多保存 32 MiB 工具正文。")
                if (automatic) {
                    Text(if (active) "自动记录中 · 可随时导出，关闭后可清空" else "自动记录未启动，请关闭后重试")
                } else {
                val mode by store.mode.collectAsState()
                Text("加速策略 · ${mode.name}")
                if (!active) {
                    for (option in gg.neighbor.musedive.core.command.PrepMode.entries) {
                        val name = listOf("基线","影子预测（只统计）","L1 页面索引与 OCR 预热","L2 增加计划前瞻","自适应")[option.ordinal]
                        TextButton({ store.mode.value = option }) { Text(if (option==mode) "✓ $name" else name) }
                    }
                }
                val disabled by store.disabled.collectAsState()
                Text("允许 Muse 显式请求的优化（取消勾选可做对照）")
                for ((key,label) in store.experiments) {
                    Row {
                        Checkbox(key !in disabled, { on ->
                            store.disabled.value = if (on) disabled-key else disabled+key
                        }, enabled=!active)
                        Text(label)
                    }
                }
                }
                Text("最多保留 30 天、5000 个任务、10 万条事件。导出包含所有历史批次。")
                if (!automatic) Row {
                    if (!active) Checkbox(detailed, { detailed=it })
                    Text("详细记录需求、语音转写、Muse 回复、指令和页面回包（工具正文每批约 32 MiB）。可能包含隐私，仅在测试环境开启。")
                }
                Row {
                    if (!automatic) Button({ if (active) store.stop() else store.start(detailed) }) { Text(if (active) "停止记录" else "开始压测") }
                    TextButton({ store.refresh() }) { Text("刷新") }
                    TextButton({ export.launch("MuseHand-${System.currentTimeMillis()}.jsonl") }, enabled=!active || automatic) { Text("导出全部") }
                    TextButton({ delete=true }, enabled=!active) { Text("清空") }
                }
                Text(message)
                Text(store.budget.collectAsState().value)
                Text(store.report.collectAsState().value)
                Row { for (d in listOf(1,7,30)) TextButton({ days=d }) { Text(if (days==d) "✓ 近${d}天" else "近${d}天") } }
                Text("任务成功率按人工标注计算。断言通过仅说明该步预期满足。")
                Text(EvaluationStats.describe(rows))
                Text("版本对比",style=MaterialTheme.typography.titleMedium)
                rows.groupBy { it.version }.forEach { (v,r) -> Text("$v  " + EvaluationStats.describe(r)) }
                Text("最近批次",style=MaterialTheme.typography.titleMedium)
                val batches = rows.groupBy { it.batch }.entries.take(10)
                for ((i,b) in batches.withIndex()) {
                    Text(fmt.format(Date(b.key))+"  "+EvaluationStats.describe(b.value))
                    val prev = batches.getOrNull(i+1)?.value
                    if (prev != null && EvaluationStats.slower(b.value,prev)) Text("耗时预警：P95 较前一批上升超过 20%，请核对场景")
                }
                Text("操作会话 · 点击查看过程",style=MaterialTheme.typography.titleMedium)
            }
            items(rows,key={it.id}) { r ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        TextButton({
                            selected = if (selected==r.id) 0 else r.id
                            page = 0
                        }) { Text("#${r.id}  ${fmt.format(Date(r.time))}  ${r.outcome}  ${r.ms} ms") }
                        Text(r.title.ifBlank { "会话 #${r.id} · 无需求摘要" },style=MaterialTheme.typography.titleMedium)
                        if (r.outcome!="ACTIVE") Row {
                            TextButton({
                                exporting=r.id
                                singleExport.launch("MuseHand-${r.time}-${r.id}.jsonl")
                            }, enabled=(!active || automatic) && exporting==0L) { Text("导出本次") }
                            TextButton({ pendingDelete=r.id }) { Text("删除",color=MaterialTheme.colorScheme.error) }
                        }
                        Text("调用 ${r.calls} · 验证通过 ${r.verified} · 循环 ${r.loops} · "+listOf("失败","未标注","成功")[r.verdict+1])
                        if (selected==r.id) {
                            if (r.outcome!="ACTIVE") Row {
                                for ((i,label) in listOf("失败","撤销标注","成功").withIndex())
                                    TextButton({ store.grade(r.id,i-1) }) { Text(label) }
                            }
                            Text("共 ${r.events} 条事件 · 正文预览每条最多 600 字，导出可查看全部已保存内容")
                            if (r.events>25) Row {
                                TextButton({ page-- },enabled=page>0) { Text("上一页") }
                                TextButton({},enabled=false) { Text("${page+1}/${(r.events+24)/25}") }
                                TextButton({ page++ },enabled=(page+1)*25<r.events) { Text("下一页") }
                            }
                            Text(timeline,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

internal object EvaluationStats {
    private fun durations(rows: List<Evaluation.Row>) = rows.map { it.ms }.filter { it>0 }.sorted()
    private fun p95(values: List<Long>) = values.getOrNull((values.size*95+99)/100-1) ?: 0L
    fun slower(a: List<Evaluation.Row>, b: List<Evaluation.Row>): Boolean {
        val x = durations(a)
        val y = durations(b)
        return minOf(x.size,y.size)>=20 && p95(x)>p95(y)*1.2
    }
    fun describe(rows: List<Evaluation.Row>): String {
        val graded = rows.count { it.verdict!=0 }
        val rate = if (graded==0) "待标注" else "%.1f%%".format(rows.count { it.verdict==1 }*100.0/graded)
        val times = durations(rows)
        val falseOk = rows.count { it.outcome=="DONE" && it.verdict<0 }
        return "共 ${rows.size} · 已标 $graded · 成功 $rate · 疑似误报 $falseOk · 接管 ${rows.count { it.outcome=="HANDOFF" }} · P95 ${p95(times)} ms"
    }
}
