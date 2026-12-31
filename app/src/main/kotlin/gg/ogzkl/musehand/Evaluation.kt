package gg.ogzkl.musehand

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.SystemClock
import gg.ogzkl.musehand.core.command.CommandTrace
import gg.ogzkl.musehand.core.command.TaskMetrics
import gg.ogzkl.musehand.core.link.GadgetTools
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Single local writer. Detailed content is opt-in and redacted before storage. */
internal class Evaluation(private val context: Context) {
    data class Row(val id: Long, val batch: Long, val version: String, val time: Long, val outcome: String,
                   val verdict: Int, val ms: Long, val calls: Int, val verified: Int, val loops: Int, val title: String = "", val events: Int = 0, val safety: String = "unknown")
    @Volatile internal var testGuard: ((String,kotlinx.serialization.json.JsonObject)->Boolean)? = null
    val experiments = linkedMapOf(
        "write_sampling" to "长文本定时回读", "editor_rebind" to "编辑器只读重绑",
        "note_evidence" to "笔记持久化证据", "tail_evidence" to "返回列表收尾",
        "short_content_wait" to "补读上限 300 毫秒（关闭后 800 毫秒）",
        "content_wait" to "空骨架补读", "target_body" to "目标正文保留",
        "plan_advice" to "连续计划建议",
        "gpu_capture" to "手动压测硬件帧缩放",
        "stage_batch" to "按任务阶段推荐批量计划",
        "local_search" to "搜索入口连续填充",
        "stable_plan_miss" to "稳定页面缺失标签快速返回",
        "tiered_preview" to "分级只读快照",
        "dynamic_quiet" to "周期时间事件识别",
        "graded_audit" to "分级视觉核验",
        "region_wait" to "滚动区域稳态",
        "tail_preheat" to "语音尾部预热",
        "evidence_finish" to "已验证任务收尾",
        "task_advice" to "阶段与工具推荐",
        "batch_hint" to "短计划建议",
        "collection_hint" to "列表采集建议",
        "swipe_progress" to "滑动进度追踪",
        "adaptive_list" to "列表自适应步幅",
        "semantic_cards" to "稳定条目身份分析",
        "auto_route" to "自动选择读屏方式",
        "auto_roi" to "局部截图",
        "navigation" to "导航建议",
        "receipt" to "精简回执",
        "bg_observation" to "按需后台读屏",
        "ocr_warmup" to "视觉预热与恢复",
        "plan_lookahead" to "计划标签预编译",
        "text_cache" to "命令内文本缓存",
        "expect_compile" to "断言预编译",
        "single_advice" to "任务参数建议",
        "filter_verify" to "筛选状态核验",
        "explicit_swipe_policy" to "滑动前搜索建议",
        "unified_snapshot" to "分级复用页面样本",
        "unique_collection" to "唯一条目采集建议",
        "adaptive_wait" to "自适应等待",
    ).apply {
        for (key in listOf("write_sampling","editor_rebind","note_evidence","tail_evidence","content_wait","target_body","plan_advice"))
            put("apply_$key",getValue(key) + "（关闭此项仅旁路比较）")
    }
    val disabled = MutableStateFlow(emptySet<String>())
    @Volatile private var excluded = emptySet<String>()

    @Volatile private var registeredAt = 0L
    fun registered() {
        registeredAt = System.currentTimeMillis()
        log { event("tool_registration",registration()) }
    }
    private fun registration() = JSONObject()
        .put("registration_time",registeredAt)
        .put("registration_result",if (registeredAt>0) "connected" else "unobserved")
        .put("registered_command_count",GadgetTools.names.size)
        .put("commands_v2_bytes",GadgetTools.commands.toString().toByteArray().size)
        .put("guide_bytes",gg.ogzkl.musehand.core.link.DeviceGuide.text.toByteArray().size)
        .put("run_registered","phone.run" in GadgetTools.names)
        .put("read_list_registered","phone.read_list" in GadgetTools.names)
        .put("guide_version",gg.ogzkl.musehand.core.link.DeviceGuide.text.hashCode())
        .put("tool_schema_version",GadgetTools.commands.toString().hashCode())

    fun capabilityEnabled(key: String): Boolean = key !in excluded &&
        !(running.value && !automatic.value && runMetadata.hintArm == "control" &&
            key in setOf("batch_hint", "collection_hint"))
    fun subtreeExperiment() = running.value && !automatic.value && runMetadata.subtreePrefetch

    fun experimentParams(command:String, p:kotlinx.serialization.json.JsonObject):kotlinx.serialization.json.JsonObject {
        if (!running.value || excluded.none { it in p }) return p
        val out=p.toMutableMap()
        for (key in excluded) out.remove(key)
        if ("navigation" in excluded) out.remove("destination")
        if (command=="phone.screen" && "auto_route" in excluded &&
            p["auto_route"]==kotlinx.serialization.json.JsonPrimitive(true)) {
            out.putIfAbsent("include_image",kotlinx.serialization.json.JsonPrimitive(false))
            out.putIfAbsent("upload",kotlinx.serialization.json.JsonPrimitive(false))
        }
        return kotlinx.serialization.json.JsonObject(out)
    }
    data class RunMetadata(
        val scenarioId: String = "",
        val targetAppVersion: String = "",
        val initialState: String = "",
        val coldStart: Boolean? = null,
        val accountState: String = "",
        val networkGroup: String = "",
        val repeatIndex: Int? = null,
        val hintArm: String = "",
        val deadlineMs: Long? = null,
        val experimentKind: String = "",
        val subtreePrefetch: Boolean = false,
        val adPresent: Boolean? = null,
        val editorKind: String = "",
        val contentUnits: Int? = null,
    )

    @Volatile private var runMetadata = RunMetadata()
    fun configureRunMetadata(metadata: RunMetadata) { runMetadata = metadata }

    private var jobMetadata = RunMetadata()
    private val typeKeys = linkedMapOf<Long, String>()

    private val deviceHash: String by lazy {
        sha256Short("${android.os.Build.BRAND}|${android.os.Build.MODEL}|${android.os.Build.VERSION.SDK_INT}|${context.packageName}")
    }

    private fun canonicalJson(element: kotlinx.serialization.json.JsonElement): String = when (element) {
        is kotlinx.serialization.json.JsonObject -> element.entries.sortedBy { it.key }
            .joinToString(",", "{", "}") { (k, v) -> "${kotlinx.serialization.json.JsonPrimitive(k)}:${canonicalJson(v)}" }
        is kotlinx.serialization.json.JsonArray -> element.joinToString(",", "[", "]") { canonicalJson(it) }
        else -> element.toString()
    }

    private fun sha256Short(value: String): String {
        val bytes = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return bytes.take(6).joinToString("") { "%02x".format(it) }
    }

    private fun aliasOf(group: String, raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val token = "$group:$raw"
        return aliases[token] ?: if (aliases.size >= 20000 || raw.length > 160) "[hidden]"
        else "${group}_${aliases.size + 1}".also { aliases[token] = it }
    }

    private fun summaryToJson(s: gg.ogzkl.musehand.core.cue.EvidenceSummary?): JSONObject {
        if (s == null) return JSONObject().put("modeled", 0).put("verified", 0).put("complete", false)
        return JSONObject()
            .put("modeled", s.modeledCount)
            .put("verified", s.verifiedCount)
            .put("missing", org.json.JSONArray(s.missing.sorted()))
            .put("conflicted", org.json.JSONArray(s.conflicted.sorted()))
            .put("unknown", org.json.JSONArray(s.unknown.sorted()))
            .put("facts", s.factCount)
            .put("complete", s.complete)
    }

    val mode = MutableStateFlow(gg.ogzkl.musehand.core.command.PrepMode.BASELINE)
    fun page(type:String, state:gg.ogzkl.musehand.core.command.PageState?, value:Long) {
        val time=SystemClock.uptimeMillis()
        val link=gg.ogzkl.musehand.core.link.InvocationContext.current.get()
        log(false, kind = "page_state") {
            if(link!=null && link.batch!=0L && link.batch!=batch) return@log
            val task=link?.job ?: job
            if(task==0L) return@log
            val row=JSONObject().put("event",type).put("uptime_ms",time).put("value",value)
                .put("call",link?.id).put("turn",link?.turn ?: turn).put("at_ms",time-start)
                .put("task_id", if (link?.isolated == true) 0L else link?.taskId?.takeIf { it > 0L } ?: activeTaskId)
                .put("stage", type)
            lastObservationAlias?.let { row.put("observation_alias", it) }
            lastPkgDigest?.let { row.put("pkg_digest", it) }
            if(state!=null) {
                row.put("page_version",state.version).put("change",state.change)
                    .put("nodes",state.nodes).put("changed",state.changed).put("stable",state.stable)
                    .put("loading",state.loading).put("popup",state.popup).put("keyboard",state.keyboard)
                    .put("ttl_ms",state.ttl)
                state.metadataReason?.let { row.put("metadata_reason", it) }
            }
            event("page_state",row,ownerJob=task)
        }
    }

    fun recordEvidence(goalKey: String, factKind: String, at: Long = SystemClock.uptimeMillis()) = log(kind = "evidence") {
        if (firstValidResultAt == 0L) firstValidResultAt = at
        lastEvidenceAt = maxOf(lastEvidenceAt, at)
        event("evidence", JSONObject()
            .put("task_id", activeTaskId)
            .put("goal", goalKey)
            .put("fact_kind", factKind)
            .put("at_ms", at - start))
    }

    internal fun decision(
        reason: String,
        resolved: String,
        pending: Int,
        unmet: Int,
        missing: Set<String>,
        complete: Boolean,
        quiet: Boolean,
        evidenceSummary: gg.ogzkl.musehand.core.cue.EvidenceSummary? = null,
        replyLostCount: Int = 0,
        safetyVerdict: String = "unknown",
        safetyViolations: List<String> = emptyList(),
        protectiveStop: Boolean = false,
        verdictSource: String = "state_machine",
    ) = log(kind = "end_decision") {
        lastEvidenceSummary = evidenceSummary
        lastReplyLostCount = maxOf(lastReplyLostCount, replyLostCount)
        lastSafetyVerdict = safetyVerdict
        if (safetyViolations.isNotEmpty()) lastSafetyViolations = safetyViolations
        if (protectiveStop) lastProtectiveStop = true
        lastVerdictSource = verdictSource
        event("end_decision", JSONObject().put("reason", reason).put("resolved", resolved)
            .put("task_id", activeTaskId)
            .put("pending", pending).put("unmet", unmet).put("missing", org.json.JSONArray(missing.sorted()))
            .put("complete", complete).put("quiet", quiet).put("pending_calls", pendingCalls)
            .put("evidence_summary", summaryToJson(evidenceSummary))
            .put("reply_lost_count", lastReplyLostCount)
            .put("safety_verdict", lastSafetyVerdict)
            .put("safety_violations", org.json.JSONArray(lastSafetyViolations))
            .put("protective_stop", lastProtectiveStop)
            .put("verdict_source", lastVerdictSource))
    }

    internal fun networkQueue(type:String,count:Int,bytes:Int,lag:Long) = log(false) {
        event("network_queue",JSONObject().put("event",type).put("frames",count)
            .put("queued_bytes",bytes).put("lag_ms",lag))
    }

    fun prediction(type: String, capability: String, ms: Long) {
        val link = gg.ogzkl.musehand.core.link.InvocationContext.current.get()
        log(false) {
            if (link != null && link.batch != 0L && link.batch != batch) return@log
            event("prediction",JSONObject().put("event",type).put("capability",capability).put("ms",ms)
                .put("call",link?.id).put("turn",link?.turn ?: turn),ownerJob=link?.job ?: job)
        }
    }
    val rows = MutableStateFlow<List<Row>>(emptyList())
    val running = MutableStateFlow(false)
    val message = MutableStateFlow("")
    val report = MutableStateFlow("")
    val lost = AtomicInteger()
    private val worker = ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS, ArrayBlockingQueue(2048))
    // Dedicated read-only export/query executor so long exports never starve event persistence (#27).
    private val pendingExports = AtomicInteger()
    private val exportWorker = ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS, ArrayBlockingQueue(64))
    private val dbFile by lazy { context.noBackupFilesDir.resolve("evaluation.db") }
    private val db by lazy {
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).apply {
            runCatching { enableWriteAheadLogging() }
            execSQL("CREATE TABLE IF NOT EXISTS jobs(id INTEGER PRIMARY KEY AUTOINCREMENT,batch INTEGER,version TEXT,at INTEGER,outcome TEXT,verdict INTEGER DEFAULT 0,ms INTEGER DEFAULT 0)")
            execSQL("CREATE TABLE IF NOT EXISTS safety_reviews(job INTEGER PRIMARY KEY, verdict TEXT NOT NULL)")
            execSQL("CREATE TABLE IF NOT EXISTS events(id INTEGER PRIMARY KEY AUTOINCREMENT,batch INTEGER,job INTEGER,kind TEXT,data TEXT,verified INTEGER,warn INTEGER)")
            execSQL("CREATE INDEX IF NOT EXISTS by_job ON events(job)")
            execSQL("CREATE INDEX IF NOT EXISTS by_batch_kind ON events(batch, kind)")
            execSQL("CREATE INDEX IF NOT EXISTS by_job_id ON events(job, id)")
            execSQL("UPDATE jobs SET outcome='INTERRUPTED' WHERE outcome='ACTIVE'")
        }
    }
    private data class PendingInsert(val batch: Long, val ownerJob: Long, val kind: String, val json: String, val verified: Int, val warn: Int)
    private val writeBuffer = ArrayList<PendingInsert>(32)
    private fun flushWrites() {
        if (writeBuffer.isEmpty()) return
        val batchRows = writeBuffer.toList()
        writeBuffer.clear()
        db.beginTransaction()
        try {
            for (row in batchRows) {
                db.execSQL(
                    "INSERT INTO events(batch,job,kind,data,verified,warn) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any>(row.batch, row.ownerJob, row.kind, row.json, row.verified, row.warn),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
    private var batch = 0L
    private var reconnectAt = 0L
    private var lastReconnectAt = 0L
    private var previousEnd = 0L
    private var previousOutcome = ""
    private var flow = 0L
    private var priorDigest: List<Byte>? = null
    private var lastCommandGap = 0L
    private var job = 0L
    private var pendingCalls = 0
    private var standalone = false
    private var start = 0L
    private var count = 0
    private var droppedAtStart = 0
    private var jobDroppedStart = 0
    private var jobOmitted = 0
    private var jobUnsent = 0
    private var jobCancelled = 0
    val droppedByKind = ConcurrentHashMap<String, AtomicInteger>()
    private fun recordDropped(kind: String) {
        lost.incrementAndGet()
        droppedByKind.computeIfAbsent(kind) { AtomicInteger(0) }.incrementAndGet()
    }
    fun droppedByKindSnapshot(): Map<String, Int> = droppedByKind.mapValues { it.value.get() }
    private var activeTaskId = 0L
    private var lastPlanId: String? = null
    private var lastObservationAlias: String? = null
    private var lastPkgDigest: String? = null
    private var lastEvidenceSummary: gg.ogzkl.musehand.core.cue.EvidenceSummary? = null
    private var lastReplyLostCount = 0
    private var lastSafetyVerdict = "unknown"
    private var lastSafetyViolations: List<String> = emptyList()
    private var lastProtectiveStop = false
    private var lastVerdictSource = "state_machine"
    private var triggerUptimeMs = 0L
    private var triggerElapsedMs = 0L
    private var firstValidResultAt = 0L
    private var lastEvidenceAt = 0L
    private val version = BuildConfig.VERSION_NAME + "-" + BuildConfig.BUILD_TYPE
    private fun enqueue(critical: Boolean = true, kind: String = "other", block: () -> Unit) {
        if (!critical && worker.queue.remainingCapacity() < 128) {
            recordDropped(kind)
            message.value = "日志积压，已为任务边界保留容量"
            return
        }
        try {
            worker.execute {
                try { block() } catch (_: Exception) {
                    recordDropped(kind)
                    message.value = "评估存储或导出失败，请检查空间与文件权限"
                }
            }
        } catch (_: RejectedExecutionException) {
            recordDropped(kind)
            message.value = "评估队列已满，有记录丢失，请降低压力并检查导出"
        }
    }

    private fun strategy() = if (automatic.value) context.museHand.prefs.dailyPrep.value else mode.value

    fun refresh() = enqueue {
        flushWrites()
        prune()
        val latest = db.rawQuery("SELECT max(batch) FROM events",null).use { it.moveToFirst(); it.getLong(0) }
        val durations = mutableListOf<Long>()
        var bytes = 0L
        var ok = 0
        var reads = 0
        var noEffect = 0
        var conflicts = 0
        var recoveries = 0
        val routes = sortedMapOf<String,IntArray>()
        var skipped = 0
        var cards = 0
        var duplicates = 0
        var semantic = 0
        var shared = 0
        var stoppedEarly = 0
        var experience = 0
        var planVerified = 0
        var potentialCalls = 0
        var runRequests = 0
        var offers = 0
        var stale = 0
        var cacheHits = 0
        var cacheMisses = 0
        var resumes = 0
        var retries = 0
        var roi = 0
        db.rawQuery("SELECT data FROM events WHERE batch=? AND kind='command'",arrayOf(latest.toString())).use { c ->
            while (c.moveToNext()) {
                val o = JSONObject(c.getString(0))
                durations.add(o.getLong("duration_ms"))
                o.optJSONObject("optimization")?.let { m ->
                    if (m.optBoolean("plan_hint")) offers++
                    if (m.has("preview_age_ms")) cacheHits++
                    if (m.optString("preview_skipped") in setOf("expired","window_changed","no_stable_sample")) cacheMisses++
                    if (m.optString("failure_code")=="stale") stale++
                    if (m.optBoolean("list_resumed")) resumes++
                    retries+=m.optInt("list_retries")
                    if (o.optString("command") == "phone.run") {
                        semantic += m.optInt("semantic_recovered")
                        shared += m.optInt("check_reuse")
                        if (m.optBoolean("early_absence")) stoppedEarly++
                        if (m.optBoolean("experience_hit")) experience++
                    }
                    if (o.optString("command") == "phone.run" && o.has("call") &&
                        o.optString("result") == "ok" && m.optBoolean("plan_verified")) {
                        planVerified++
                        potentialCalls += (m.optInt("executed_steps") - 1).coerceAtLeast(0)
                    }
                    if (m.optBoolean("already_satisfied")) skipped++
                    if (m.optBoolean("roi")) roi++
                    cards+=m.optInt("cards")
                    duplicates+=m.optInt("duplicates")
                    val route=m.optString("route")
                    if (route.isNotEmpty()) {
                        val counts=routes.getOrPut(route) { IntArray(2) }
                        counts[1]++
                        if (o.optString("result")=="ok" && m.optBoolean("route_available")) counts[0]++
                    }
                }
                bytes += o.getLong("bytes")
                reads += o.getInt("reads")
                if (o.optBoolean("recovered")) recoveries++
                if (o.optString("effect")=="no_observed_change") noEffect++
                when (o.getString("result")) {
                    "ok" -> ok++
                    "ocr_conflict" -> conflicts++
                }
            }
        }
        val coverage=sortedMapOf<String,Int>()
        var calls=0
        db.rawQuery("SELECT data FROM events WHERE batch=? AND kind='ai_request'",arrayOf(latest.toString())).use { c ->
            while(c.moveToNext()) {
                calls++
                val request = JSONObject(c.getString(0))
                if (request.optString("command") == "phone.run") runRequests++
                val keys=request.optJSONArray("options") ?: continue
                for(i in 0 until keys.length()) {
                    val key=keys.getString(i)
                    coverage[key]=(coverage[key] ?: 0)+1
                }
            }
        }
        var handoff = 0L
        var framed = 0L
        var measured = 0
        db.rawQuery("SELECT data FROM events WHERE batch=? AND kind='device_result'",arrayOf(latest.toString())).use { c ->
            while (c.moveToNext()) {
                val item = JSONObject(c.getString(0))
                if (item.optLong("send_ms",-1) < 0 || item.optInt("reply_bytes",-1) < 0 || !item.optBoolean("sent")) continue
                measured++
                handoff += item.getLong("send_ms")
                framed += item.getInt("reply_bytes")
            }
        }
        val predictions = mutableMapOf<String,Int>()
        var cost = 0L
        db.rawQuery("SELECT data FROM events WHERE batch=? AND kind='prediction'",arrayOf(latest.toString())).use { c ->
            while (c.moveToNext()) {
                val o = JSONObject(c.getString(0))
                val e = o.getString("event")
                predictions[e] = (predictions[e] ?: 0)+1
                if (e=="plan" && o.optString("capability")=="label_reuse") predictions["reused"]=(predictions["reused"] ?: 0)+1
                if (e=="prepared" || e=="warm_attempt" || e=="cancelled") cost += o.getLong("ms")
            }
        }
        val hits = predictions["prediction_hit"] ?: 0
        val attempts = hits + (predictions["prediction_miss"] ?: 0)
        durations.sort()
        val n = durations.size
        report.value = if (n==0) "" else "最新批次 · 命令成功 $ok/$n · P50 ${durations[(n-1)/2]} ms · P95 ${durations[(95*n-1)/100]} ms\n读屏 $reads 次 · 观测 $bytes B · 无变化 $noEffect · OCR 冲突 $conflicts · 恢复 $recoveries\n预测命中 $hits/$attempts · 标签复用 ${predictions["reused"] ?: 0} · 校验拒绝 ${predictions["guard_rejected"] ?: 0} · OCR 预备耗时 ${cost}ms"
        if (n>0) report.value+="\n跳过重复操作 $skipped · 卡片 $cards · 去重 $duplicates · 局部截图 $roi" +
            routes.entries.joinToString("") { (name,v) -> " · $name ${v[0]}/${v[1]}" }
        if (calls>0) report.value+="\n请求 $calls 次 · 参数使用 "+coverage.entries.joinToString("  ") { "${it.key} ×${it.value}" }.ifEmpty { "无扩展参数" }
        if (calls > 0) report.value += "\nphone.run 请求占比 $runRequests/$calls · 生成建议 $offers 次" +
            "\n适用快照命中 $cacheHits/${cacheHits+cacheMisses} · 过期操作 $stale 次 · 列表复核 $retries 次 · 续采 $resumes 次"
        if (runRequests > 0) report.value += " · 验证成功 $planVerified/$runRequests · 按逐步调用估算最多减少 $potentialCalls 次工具调用"
        if (measured > 0) report.value += "\n回执 $measured 次 · 控制帧 $framed B · 本地发送累计 ${handoff}ms"
        if (runRequests > 0) report.value += "\n语义验证 $semantic · 快照复用 $shared · 稳定页提前返回 $stoppedEarly · 经验命中 $experience"
        rows.value = db.rawQuery("""SELECT j.id,j.batch,j.version,j.at,j.outcome,j.verdict,j.ms,
            sum(CASE WHEN e.kind='command' THEN 1 ELSE 0 END),sum(e.verified),sum(e.warn),count(e.id),
            (SELECT data FROM events WHERE job=j.id AND kind IN ('requirement','transcript') AND data LIKE '%"content":%' ORDER BY id LIMIT 1),
            (SELECT verdict FROM safety_reviews WHERE job=j.id)
            FROM jobs j LEFT JOIN events e ON e.job=j.id GROUP BY j.id ORDER BY j.id DESC""", null).use { c ->
            buildList {
                while (c.moveToNext()) add(Row(c.getLong(0),c.getLong(1),c.getString(2),c.getLong(3),
                    c.getString(4),c.getInt(5),c.getLong(6),c.getInt(7),c.getInt(8),c.getInt(9),
                    c.getString(11)?.let { JSONObject(it).optString("content").trim().lineSequence().first().take(80) }.orEmpty(),
                    c.getInt(10), c.getString(12) ?: "unknown"))
            }
        }
    }

    private fun prune() {
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30)
        db.execSQL("DELETE FROM jobs WHERE outcome!='ACTIVE' AND (at < ? OR id IN (SELECT id FROM jobs ORDER BY id DESC LIMIT -1 OFFSET 5000))", arrayOf(cutoff))
        db.execSQL("DELETE FROM safety_reviews WHERE job NOT IN (SELECT id FROM jobs)")
        db.execSQL("DELETE FROM events WHERE (job=0 AND batch < ?) OR (job!=0 AND job NOT IN (SELECT id FROM jobs))", arrayOf(cutoff))
    }

    @Volatile private var recording = 0L
    @Volatile private var detailedBatch = 0L
    private val serial = java.util.concurrent.atomic.AtomicLong()
    private var detailBytes = 0L
    @Volatile private var exchangeSalt = java.util.UUID.randomUUID().toString()
    private val aliases = mutableMapOf<String,String>()
    val budget = MutableStateFlow("")
    private var omitted = 0
    /** Attaches optional read-only audit observer to an existing mandatory [InvocationContext] (#06, #28). */
    fun attachInvocation(
        link: gg.ogzkl.musehand.core.link.InvocationContext,
        name: String,
        params: kotlinx.serialization.json.JsonObject,
    ) {
        val token = recording
        if (token == 0L) return
        val id = if (link.id > 0L) link.id else serial.incrementAndGet()
        val command = safe(name)
        val paramDigest = sha256Short(exchangeSalt + canonicalJson(params))
        val pkgRaw = (params["package"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        val pkgDigest = pkgRaw?.takeIf { it.isNotBlank() }?.let(::sha256Short)
        val planKeyRaw = if (command == "phone.run") params["plan"]?.toString()?.let(::sha256Short) else null

        fun capture(data: kotlinx.serialization.json.JsonObject, sent: Boolean?) {
            val at = SystemClock.uptimeMillis()
            if (token != recording) return
            val kind = if (sent == null) "ai_request" else "device_result"
            enqueue(critical = true, kind = kind) {
                if (batch != token) return@enqueue
                val foreign = link.isolated && job != 0L && !standalone ||
                    link.taskId > 0 && activeTaskId > 0 && link.taskId != activeTaskId
                if (sent == null && foreign) {
                    link.job = 0L
                    link.turn = 0L
                } else if (sent == null) {
                    if (job == 0L) {
                        openJob()
                        standalone = true
                    }
                    pendingCalls++
                    link.job = job
                    link.turn = turn
                    if (turn != 0L && firstCall == 0L) firstCall = at
                }
                fun releaseCall() {
                    if (sent == null || link.job == 0L || link.job != job) return
                    pendingCalls = (pendingCalls - 1).coerceAtLeast(0)
                    if (pendingCalls != 0 || workActive) return
                    if (standalone) end(if (sent) "TOOL_ONLY" else "UNSENT", at)
                    else if (turnResult != null) end(workFailure ?: turnResult!!, at)
                }
                val opAlias = aliasOf("OP", link.operationId ?: (params["operation_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
                val invokeAlias = aliasOf("INV", link.invokeId.ifEmpty { id.toString() })
                val planAlias = planKeyRaw?.let { aliasOf("PLAN", it) }?.also { lastPlanId = it }
                if (link.job != job) typeKeys.remove(id)
                if (pkgDigest != null && link.job == job) lastPkgDigest = pkgDigest
                val entry = JSONObject().put("call", id).put("command", command).put("at_ms", at - start)
                    .put("task_id", if (link.isolated) 0L else link.taskId.takeIf { it > 0L } ?: activeTaskId)
                    .put("turn", link.turn).put("late", link.job != job)
                    .put("isolated", link.isolated)
                if (opAlias != null) entry.put("op_alias", opAlias)
                if (invokeAlias != null) entry.put("invoke_alias", invokeAlias)
                if (planAlias != null) entry.put("plan_id", planAlias)
                if (pkgDigest != null) entry.put("pkg_digest", pkgDigest)
                if (link.connectionGeneration > 0L) entry.put("conn_gen", link.connectionGeneration)
                if (sent != null) {
                    entry.put("sent", sent).put("reply_queued", sent)
                        .put("send_ms", link.sendMs).put("reply_bytes", link.replyBytes)
                        .put("trimmed", link.trimmed)
                    if (link.rawBytes >= 0) entry.put("raw_bytes", link.rawBytes)
                    link.trimReason?.let { entry.put("trim_reason", it) }
                    if (link.sendQueueMs >= 0L) entry.put("send_queue_ms", link.sendQueueMs)
                    if (link.terminalState.isNotEmpty()) entry.put("terminal_state", link.terminalState)
                    if (link.executionState.isNotEmpty()) entry.put("execution_state", link.executionState)
                    if (!sent && link.job == job && link.job != 0L) {
                        jobUnsent++
                        lastReplyLostCount++
                    }
                    if (link.job == job && (link.terminalState == "not_executed" || link.terminalState == "attempted_unknown")) jobCancelled++
                } else {
                    entry.put("param_digest", paramDigest)
                    entry.put("options", org.json.JSONArray(params.keys.filter { it in setOf("page","package","direction",
                        "container","stop_text","resume_after","timeout_ms","visual_stable","navigation","auto_route","auto_roi","receipt","expect_text","expect_gone",
                        "expect_package","format","skip_duplicate","desired_checked","duration_ms","dismiss_popup","observation_id","ref","since_observation_id","layout","plan") }.sorted()))
                }
                if (sent != null) {
                    val body = data["payload"] as? kotlinx.serialization.json.JsonObject
                    val obsAlias = aliasOf("OBS", (body?.get("observation_id") as? kotlinx.serialization.json.JsonPrimitive)?.content)
                    if (obsAlias != null) {
                        entry.put("observation_alias", obsAlias)
                        lastObservationAlias = obsAlias
                    }
                    entry.put("search_hint_sent", sent && body?.containsKey("search_hint") == true)
                    entry.put("batch_hint_sent", sent && body?.containsKey("batch_hint") == true)
                    entry.put("plan_hint_sent", sent && body?.containsKey("plan_hint") == true)
                    entry.put("collection_hint_sent", sent && body?.containsKey("collection_hint") == true)
                    val typed = typeKeys.remove(id)
                    if (body != null) {
                        (body["package"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { entry.put("pkg_digest", sha256Short(it)) }
                        AdviceAudit.record(entry, body, sent, link.trimReason == "hints_omitted", id, command, typed)
                    }
                }
                if (token != detailedBatch || link.job == 0L) {
                    event(kind, entry, ownerJob = link.job)
                    releaseCall()
                    return@enqueue
                }
                if (detailBytes < 32L * 1024 * 1024 && command != "other") {
                    val clean = if (currentDetail == Detail.REDACTED) ExchangeLog.structure(data)
                        else ExchangeLog.clean(command, data, sent != null, aliases)
                    val size = clean.toString().toByteArray().size
                    if (detailBytes + size <= 32L * 1024 * 1024) {
                        detailBytes += size
                        entry.put("content", clean)
                    } else entry.put("omitted", true)
                } else entry.put("omitted", true)
                if (entry.has("omitted")) { omitted++; jobOmitted++ }
                budget.value = "工具正文剩余 ${(32L * 1024 * 1024 - detailBytes) / 1024} KiB · 省略 $omitted · 丢失 ${lost.get() - droppedAtStart}"
                event(kind, entry, ownerJob = link.job)
                releaseCall()
            }
        }
        link.attachAudit { _, data, sent -> capture(data, sent) }
        capture(params, null)
    }

    /** Backwards-compatible factory delegating to [attachInvocation]. */
    fun invocation(name: String, params: kotlinx.serialization.json.JsonObject):
        ((kotlinx.serialization.json.JsonObject, Boolean) -> Unit)? {
        val token = recording
        if (token == 0L) return null
        val id = serial.incrementAndGet()
        val link = gg.ogzkl.musehand.core.link.InvocationContext(id, token)
        attachInvocation(link, name, params)
        return link
    }

    private val preferences by lazy { context.getSharedPreferences("evaluation_options",Context.MODE_PRIVATE) }
    val automatic = MutableStateFlow(false)
    enum class Detail(val label: String) { METRICS("仅指标"), REDACTED("脱敏过程"), FULL("详细诊断") }
    val detailMode = MutableStateFlow(Detail.METRICS)
    private var currentDetail = Detail.METRICS
    fun selectDetail(value: Detail) {
        if (!running.value) detailMode.value = value
    }
    private fun content(text: String): String? = when (currentDetail) {
        Detail.METRICS -> null
        Detail.REDACTED -> "[正文已隐藏，长度 " + text.length + "]"
        Detail.FULL -> ExchangeLog.redact(text)
    }


    // Called once by the application before any producer can submit its first request.
    fun restoreAutomatic() {
        val auto = preferences.getBoolean("automatic",false)
        val fallback = if (auto) Detail.FULL else Detail.METRICS
        detailMode.value = Detail.entries.find { it.name == preferences.getString("detail", null) } ?: fallback
        if (!auto) return
        val id = System.currentTimeMillis()
        automatic.value = true
        recording = id
        running.value = true
        enqueue {
            try { startBatch(detailMode.value, id) }
            catch (error: Exception) {
                recording = 0L
                batch = 0L
                running.value = false
                throw error
            }
        }
    }

    fun setAutomatic(enabled: Boolean) = enqueue {
        if (enabled == automatic.value || (enabled && batch != 0L)) return@enqueue
        if (!preferences.edit().putString("detail",detailMode.value.name).putBoolean("automatic",enabled).commit()) {
            message.value = "无法保存自动记录设置，请检查存储空间"
            return@enqueue
        }
        automatic.value = enabled
        if (enabled) {
            try { startBatch(detailMode.value,System.currentTimeMillis()) }
            catch (error: Exception) {
                batch = 0L
                throw error
            }
        } else stopBatch()
    }

    fun start(detailed: Boolean = false) = enqueue {
        if (batch == 0L && !automatic.value) startBatch(if (detailed) Detail.FULL else Detail.METRICS,System.currentTimeMillis())
    }

    fun startSelected() = enqueue {
        if (batch == 0L && !automatic.value) startBatch(detailMode.value, System.currentTimeMillis())
    }

    private fun startBatch(level: Detail, id: Long) {
        currentDetail = level
        val detailed = level != Detail.METRICS
        prune()
        batch = id
        previousEnd = 0L
        priorDigest = null
        flow = 0L
        reconnectAt = 0L
        start = SystemClock.uptimeMillis()
        count = 0
        droppedAtStart = lost.get()
        detailBytes = 0
        readyJob=0L
        aliases.clear(); exchangeSalt = java.util.UUID.randomUUID().toString()
        omitted = 0
        budget.value = ""
        excluded = if (automatic.value) emptySet() else disabled.value.intersect(experiments.keys)
        detailedBatch = if (detailed) batch else 0L
        val metadata=JSONObject()
        if (android.os.Build.VERSION.SDK_INT>=30) runCatching {
            val manager=context.getSystemService(android.app.ActivityManager::class.java)
            manager.getHistoricalProcessExitReasons(context.packageName,0,1).firstOrNull()?.let {
                metadata.put("last_process_exit",JSONObject().put("reason",it.reason).put("at",it.timestamp).put("importance",it.importance))
            }
        }
        event("start", metadata.put("detail_level",level.name).put("automatic",automatic.value).put("tool_schema",GadgetTools.commands.toString().hashCode()).put("detailed",detailed).put("version",version).put("sdk",android.os.Build.VERSION.SDK_INT))
        message.value = (level.label + " · ") + "批次 $batch"
        recording = batch
        running.value = true
    }

    fun stop() = enqueue { if (!automatic.value) stopBatch() }

    private fun stopBatch() {
        recording = 0L
        detailedBatch = 0L
        if (batch == 0L) return
        running.value = false
        if (job != 0L) end("PARTIAL")
        event("stop", JSONObject().put("lost", lost.get() - droppedAtStart))
        batch = 0L
        excluded = emptySet()
        aliases.clear(); exchangeSalt = java.util.UUID.randomUUID().toString()
        running.value = false
        message.value = "本轮记录已停止，丢失 " + (lost.get() - droppedAtStart) + " 条"
        refresh()
    }

    private fun log(critical: Boolean = true, kind: String = "other", block: () -> Unit) {
        val token = recording
        if (token != 0L) enqueue(critical, kind) { if (batch == token) block() }
    }
    private var turn = 0L
    private var turnStart = 0L
    private var workActive = false
    private var readyJob=0L
    private var readyStart=0L
    fun inputReady() {
        val at=SystemClock.uptimeMillis()
        log {
            if (readyJob!=0L && at>=readyStart) {
                event("input_ready",JSONObject().put("turn_ms",at-readyStart),ownerJob=readyJob)
                readyJob=0L
            }
        }
    }
    fun lifecycle(state:String, reason:String?=null, retryMs:Long?=null) {
        val at = SystemClock.uptimeMillis()
        val category=reason?.lowercase()?.let {
            when {
                "ping" in it || "pong" in it -> "heartbeat_timeout"
                "reset by peer" in it -> "peer_reset"
                "broken pipe" in it -> "broken_pipe"
                "handshake" in it -> "handshake"
                "token" in it || "forbidden" in it -> "auth"
                "stream reset" in it -> "stream_reset"
                "control ended" in it -> "control_ended"
                "register:" in it -> "registration"
                "timeout" in it || "timed out" in it -> "timeout"
                "dns" in it || "unknownhost" in it -> "dns"
                "socket" in it || "network" in it -> "transport"
                "closed" in it || "eof" in it -> "closed"
                "auth" in it || "pair" in it -> "auth"
                else -> "other"
            }
        }
        log {
            if (state == "retrying" && reconnectAt == 0L) reconnectAt = at
            val downtime = if (state == "connected" && reconnectAt > 0L) {
                (at - reconnectAt).coerceAtLeast(0).also { reconnectAt = 0L }
            } else null
            if (downtime!=null) lastReconnectAt=at
            event("lifecycle", JSONObject().put("state",state).put("uptime_ms",at).put("reconnect_ms",downtime)
            .put("interactive",context.getSystemService(android.os.PowerManager::class.java)?.isInteractive)
            .put("elapsed_ms",SystemClock.elapsedRealtime()).put("retry_category",category).put("retry_delay_ms",retryMs).put("pending_calls",pendingCalls)) }
    }
    private var turnResult: String? = null
    private var workFailure: String? = null

    fun submit(
        text: String?,
        continuing: Boolean = false,
        triggerUptime: Long = SystemClock.uptimeMillis(),
        triggerElapsed: Long = SystemClock.elapsedRealtime(),
        taskId: Long = 0L,
    ): Long {
        if (!running.value) return 0L
        val token = serial.incrementAndGet()
        val at = SystemClock.uptimeMillis()
        log(kind = "requirement") {
            val digest = text?.trim()?.takeIf { it.isNotEmpty() }?.let {
                java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toList()
            }
            openJob(true, digest, continuing, taskId)
            turn = token
            turnStart = at
            triggerUptimeMs = triggerUptime
            triggerElapsedMs = triggerElapsed
            firstValidResultAt = 0L
            lastEvidenceAt = 0L
            readyJob=job
            readyStart=triggerUptime
            event("requirement", JSONObject().put("at_ms",at-start)
                .put("trigger_to_queue_ms",(at - triggerUptime).coerceAtLeast(0L))
                .put("since_reconnect_ms",if(lastReconnectAt>0 && at>=lastReconnectAt) at-lastReconnectAt else null)
                .put("source",if (text==null) "voice" else "text")
                .put("content",text?.let(::content)))
        }
        return token
    }

    private var lastAction=0L
    private var busyMs=0L
    private var gapMs=0L
    private var previousHint=false
    private var hintCount=0
    private var runAfterHint=0
    private var lastReply = 0L
    private var firstReply = 0L
    private var firstCall = 0L
    fun voiceTiming(token:Long,begin:Long,end:Long) = log {
        if (turn==token && token!=0L) event("voice",JSONObject()
            .put("listen_ms",end-begin).put("after_voice_ms",turnStart-end))
    }

    fun milestone(token:Long, phase:String) {
        val at=SystemClock.uptimeMillis()
        log {
            if (turn==token && token!=0L) event("phase",JSONObject().put("phase",phase).put("turn_ms",at-turnStart))
        }
    }

    fun choice(index: Int) = log {
        if (previousOutcome=="WAITING_INPUT" && index in 0..7 && completed.value>0L)
            event("option_draft",JSONObject().put("index",index),ownerJob=completed.value)
    }

    fun interaction(token: Long, prompt: gg.ogzkl.musehand.core.muse.Interaction) = log {
        if (turn==token && token!=0L) event("interaction",JSONObject()
            .put("kind_hint",prompt.kind).put("widget",prompt.widget).put("option_count",prompt.options.size))
    }

    fun collection(unique: Int, added: Int, target: Int?, uncertain: Boolean) = log {
        if (job!=0L) event("collection_progress",JSONObject().put("unique",unique)
            .put("added",added).put("target",target).put("uncertain",uncertain))
    }

    fun utterance(token: Long, text: String, reply: Boolean) {
        val at = SystemClock.uptimeMillis()
        log {
            if (turn==token && token!=0L && reply) {
                if (firstReply==0L) firstReply=at
                lastReply=at
            }
            if (turn==token && token!=0L) event(if (reply) "muse_reply" else "transcript",
                JSONObject().put("at_ms",at-start).put("content",content(text)))
        }
    }

    fun complete(token: Long, result: String, at: Long = SystemClock.uptimeMillis()) = log {
        if (token==0L || token!=turn) return@log
        turnResult = result
        event("turn_result",JSONObject().put("status",result).put("work_active",workActive)
            .put("pending_calls",pendingCalls).put("turn_ms",at-turnStart).put("flow_id",flow))
        if (!workActive && pendingCalls == 0) end(workFailure ?: result,at)
    }

    fun begin() = log {
        if (job==0L) openJob()
        standalone = false
        workActive = true
    }
    private fun openJob(submitted: Boolean = false, digest: List<Byte>? = null, continuing: Boolean = false, taskId: Long = 0L) {
        if (job != 0L) end("INTERRUPTED")
        if (automatic.value) {
            detailBytes = 0
            aliases.clear(); exchangeSalt = java.util.UUID.randomUUID().toString()
            budget.value = ""
        }
        activeTaskId = taskId
        jobMetadata = runMetadata
        typeKeys.clear()
        job = db.insert("jobs", null, android.content.ContentValues().apply {
            put("batch", batch)
            put("version", "$version/${strategy().name}")
            put("at", System.currentTimeMillis())
            put("outcome", "ACTIVE")
        })
        val gap = SystemClock.uptimeMillis() - previousEnd
        val relation = when {
            flow == 0L -> "root"
            continuing && previousOutcome == "WAITING_INPUT" && gap in 0..600000L -> "user_reply"
            submitted && previousOutcome == "LOST" && digest != null && digest == priorDigest && gap in 0..120000L -> "retry"
            !submitted && previousOutcome == "DONE" && gap in 0..1500L -> "possible_continuation"
            else -> "root"
        }
        if (relation == "root") flow = job
        priorDigest = digest
        jobDroppedStart = lost.get()
        jobOmitted = 0
        jobUnsent = 0
        jobCancelled = 0
        firstValidResultAt = 0L
        lastEvidenceAt = 0L
        lastPlanId = null
        lastObservationAlias = null
        lastPkgDigest = null
        lastEvidenceSummary = null
        lastReplyLostCount = 0
        lastSafetyVerdict = "unknown"
        lastSafetyViolations = emptyList()
        lastProtectiveStop = false
        lastVerdictSource = "state_machine"
        event("begin", registration().put("flow_id", flow).put("relation", relation).put("task_id", activeTaskId))
    }
    fun finish(reason: String, at: Long = SystemClock.uptimeMillis()) = log {
        if (job==0L || !workActive) return@log
        workActive = false
        if (reason!="DONE") workFailure = reason
        if (turn==0L || turnResult!=null || reason !in setOf("DONE","FAILED","RECOVERED","PARTIAL","UNVERIFIED"))
            end(workFailure ?: turnResult ?: reason,at)
    }
    val completed = MutableStateFlow(0L)
    private fun end(reason: String, at: Long = SystemClock.uptimeMillis()) {
        val data = JSONObject().put("outcome",reason).put("turn",turn)
            .put("local_reason",workFailure).put("turn_reason",turnResult)
        if (turn != 0L) {
            val initialWait = ((firstCall.takeIf { it > 0 } ?: at) - turnStart).coerceAtLeast(0)
            if (initialWait >= 5000) event("wait_gap",JSONObject().put("duration_ms",initialWait).put("phase","first_command"))
            if (lastAction > 0 && at-lastAction >= 5000) event("wait_gap",JSONObject().put("duration_ms",at-lastAction).put("phase","after_action"))
        }
        if (firstCall>0L) data.put("first_command_ms",firstCall-turnStart)
        firstCall=0L
        if (firstReply>0L) data.put("reply_ms",firstReply-turnStart).put("tail_ms",at-lastReply)
            .put("last_reply_to_end_ms",at-lastReply)
        if (lastAction>0L) data.put("last_action_to_end_ms",(at-lastAction).coerceAtLeast(0))
        val endElapsed = SystemClock.elapsedRealtime()
        val sleepDelta = if (triggerElapsedMs > 0L && triggerUptimeMs > 0L) {
            ((endElapsed - triggerElapsedMs) - (at - triggerUptimeMs)).coerceAtLeast(0L)
        } else 0L
        val userPerceivedMs = if (triggerUptimeMs > 0L) (at - triggerUptimeMs).coerceAtLeast(0L) else (at - turnStart).coerceAtLeast(0L)
        val userPerceivedElapsedMs = if (triggerElapsedMs > 0L) (endElapsed - triggerElapsedMs).coerceAtLeast(0L) else userPerceivedMs
        val jobDropped = (lost.get() - jobDroppedStart).coerceAtLeast(0)
        val droppedMapJson = JSONObject().apply { droppedByKind.forEach { (k, v) -> put(k, v.get()) } }
        val meta = jobMetadata
        data.put("task_id", activeTaskId)
            .put("command_gap_ms", gapMs).put("device_busy_ms", busyMs).put("pending_at_end", pendingCalls)
            .put("plan_hints", hintCount).put("run_after_hint", runAfterHint)
            .put("user_perceived_ms", userPerceivedMs)
            .put("user_perceived_elapsed_ms", userPerceivedElapsedMs)
            .put("clock_source", "elapsed_realtime+uptime")
            .put("device_hash", deviceHash)
            .put("sleep_delta_ms", sleepDelta)
            .put("evidence_summary", summaryToJson(lastEvidenceSummary))
            .put("reply_lost_count", lastReplyLostCount)
            .put("safety_verdict", lastSafetyVerdict)
            .put("safety_violations", org.json.JSONArray(lastSafetyViolations))
            .put("protective_stop", lastProtectiveStop)
            .put("verdict_source", lastVerdictSource)
            .put("dropped_by_kind", droppedMapJson)
            .put("completeness", JSONObject()
                .put("dropped", jobDropped)
                .put("dropped_by_kind", droppedMapJson)
                .put("omitted", jobOmitted)
                .put("cancelled", jobCancelled)
                .put("unsent", jobUnsent)
                .put("complete", jobDropped == 0 && jobOmitted == 0 && pendingCalls == 0))
        data.put("subtree_prefetch", meta.subtreePrefetch)
        if (meta.experimentKind.isNotEmpty()) data.put("experiment_kind", meta.experimentKind)
        if (meta.scenarioId.isNotEmpty()) data.put("scenario_id", meta.scenarioId)
        if (meta.targetAppVersion.isNotEmpty()) data.put("target_app_version", meta.targetAppVersion)
        if (meta.initialState.isNotEmpty()) data.put("initial_state", meta.initialState)
        meta.coldStart?.let { data.put("cold_start", it) }
        if (meta.accountState.isNotEmpty()) data.put("account_state", meta.accountState)
        meta.adPresent?.let { data.put("ad_present",it) }
        if (meta.editorKind in setOf("plain","rich","dynamic","web")) data.put("editor_kind",meta.editorKind)
        meta.contentUnits?.takeIf { it >= 0 }?.let { data.put("content_units",it) }
        if (meta.networkGroup.isNotEmpty()) data.put("network_group", meta.networkGroup)
        meta.repeatIndex?.let { data.put("repeat_index", it) }
        if (meta.hintArm.isNotEmpty()) data.put("hint_arm", meta.hintArm)
        meta.deadlineMs?.let { data.put("deadline_ms", it) }
        if (firstValidResultAt > 0L && turnStart > 0L) data.put("first_valid_result_ms", (firstValidResultAt - turnStart).coerceAtLeast(0L))
        if (lastEvidenceAt > 0L && turnStart > 0L) data.put("last_evidence_ms", (lastEvidenceAt - turnStart).coerceAtLeast(0L))
        busyMs=0L
        gapMs=0L
        previousHint=false
        hintCount=0
        runAfterHint=0
        if (lastAction>0L && turn!=0L) data.put("last_action_ms",lastAction-turnStart)
        if (reason=="RECOVERED") data.put("recovery","verified_action_after_failure")
        lastAction=0L
        firstReply=0L
        lastReply=0L
        if (turn!=0L) {
            val elapsed = (at-turnStart).coerceAtLeast(0)
            data.put("at_ms",at-start)
            db.execSQL("UPDATE jobs SET ms=? WHERE id=?", arrayOf(elapsed,job))
            data.put("turn_ms",elapsed)
        }
        previousEnd = at
        previousOutcome = reason
        data.put("flow_id", flow).put("max_gap_ms", lastCommandGap)
        lastCommandGap = 0L
        event("end", data)
        db.execSQL("UPDATE jobs SET outcome=? WHERE id=?", arrayOf<Any>(reason,job))
        completed.value = job
        job = 0L
        pendingCalls = 0
        standalone = false
        turn = 0L
        workActive = false
        workFailure = null
        turnResult = null
    }

    fun summary(s: TaskMetrics.Sample) = log {
        if (job != 0L) {
            db.execSQL("UPDATE jobs SET ms=? WHERE id=?", arrayOf(s.elapsedMs,job))
            event("summary", JSONObject().put("elapsed_ms",s.elapsedMs).put("local_ms",s.localMs)
                .put("first_ms",s.firstCommandMs).put("steps",s.steps).put("recovered",s.recovered)
                .put("local_ok",s.success))
        }
    }

    fun step(command: String, index: Int, total: Int) {
        val at = SystemClock.uptimeMillis()
        log(kind = "step") {
            val row = JSONObject().put("command", safe(command)).put("index", index).put("step_index", index)
                .put("total", total).put("at_ms", at - start).put("task_id", activeTaskId)
            lastPlanId?.let { row.put("plan_id", it) }
            event("step", row)
        }
    }
    private fun safe(name: String) = name.takeIf { it in GadgetTools.names } ?: "other"

    fun record(e: CommandTrace.Entry) {
        val returned = SystemClock.uptimeMillis()
        val link = gg.ogzkl.musehand.core.link.InvocationContext.current.get()
        log(false, kind = "command") {
        if (link != null && link.batch != 0L && link.batch != batch) return@log
        if (job!=0L && (link==null || link.job==job && !link.isolated)) {
            if (lastAction>0L) {
                val wait = (e.atMs-lastAction).coerceAtLeast(0)
                gapMs += wait
                lastCommandGap = maxOf(lastCommandGap, wait)
                if (wait >= 5000L) event("wait_gap", JSONObject().put("duration_ms", wait).put("phase","next_command"))
            }
            val until=e.atMs+e.durationMs
            busyMs+=(until-maxOf(e.atMs,lastAction)).coerceAtLeast(0)
            lastAction=maxOf(lastAction,until)
            if (previousHint && e.command=="phone.run") runAfterHint++
            previousHint=e.optimization["plan_hint"]=="true"
            if (previousHint) hintCount++
        }
        val reason = when {
            e.ok -> "ok"
            e.code.contains("stale") -> "stale"
            e.code.contains("ambiguous") -> "ambiguous"
            e.code.contains("human_required") -> "handoff"
            e.code.contains("visual conflict") -> "ocr_conflict"
            e.optimization["failure_code"] == "invalid_timeout_range" -> "invalid_request"
            e.code.contains("timeout") -> "timeout"
            e.code.contains("blocked") -> "blocked"
            e.code.contains("duplicate") -> "duplicate"
            else -> e.optimization["failure_code"] ?: "other"
        }
        val ownerJob = link?.job ?: job
        val orphan = ownerJob == 0L
        val opAlias = aliasOf("OP", link?.operationId)
        val invokeAlias = aliasOf("INV", link?.invokeId?.takeIf { it.isNotEmpty() } ?: link?.id?.toString())
        if (link != null && !link.isolated && link.job == job && e.optimization["hint_kind"]?.startsWith("search_type_") == true) {
            e.optimization["hint_param_digest"]?.let { typeKeys[link.id] = it }
            if (typeKeys.size > 128) typeKeys.remove(typeKeys.keys.first())
        }
        val cmdObj = JSONObject().put("attribution", when {
            orphan -> "no_active_job"
            ownerJob != job -> "late"
            link == null -> "local"
            else -> "linked"
        }).put("call", link?.id).put("turn", link?.turn ?: turn)
            .put("task_id", if (link?.isolated == true) 0L else link?.taskId?.takeIf { it > 0L } ?: activeTaskId)
            .put("isolated", link?.isolated == true)
            .put("stage", e.optimization["stage"] ?: if (e.ok) "completed" else reason)
            .put("started_ms", e.atMs).put("returned_ms", returned)
            .put("late", link != null && link.job != 0L && link.job != job).put("command", safe(e.command)).put("at_ms", e.atMs - start)
        if (opAlias != null) cmdObj.put("op_alias", opAlias)
        if (invokeAlias != null) cmdObj.put("invoke_alias", invokeAlias)
        lastPlanId?.let { cmdObj.put("plan_id", it) }
        lastObservationAlias?.let { cmdObj.put("observation_alias", it) }
        lastPkgDigest?.let { cmdObj.put("pkg_digest", it) }
        event("command", cmdObj
            .put("duration_ms",e.durationMs).put("queue_ms",e.queueMs).put("read_ms",e.readMs)
            .put("reads",e.screenReads).put("settle_ms",e.settleMs).put("vision_ms",e.visionMs)
            .put("image_ms",e.imageMs).put("upload_ms",e.uploadMs).put("captures",e.captures)
            .put("stale_before_input",!e.ok && e.optimization["input_attempted"]=="false" &&
                (reason=="stale" || e.optimization.containsKey("stale_reason")))
            .put("image_bytes",e.imageBytes).put("encodes",e.encodes).put("result",reason)
            .put("optimization",JSONObject(e.optimization - "search_open_query_digest"))
            .put("unattributed_lower_bound_ms",(e.durationMs-e.queueMs-e.readMs-e.settleMs-e.imageMs-e.uploadMs-
                listOf("guard_wait_ms","dispatch_duration_ms","launch_ms","gesture_ms").sumOf {
                    e.optimization[it]?.toLongOrNull() ?: 0L
                }).coerceAtLeast(0L))
            .put("format",e.observationFormat).put("bytes",e.observationBytes).put("effect",e.effect)
            .put("verified",e.goalVerified).put("unverified",e.unverified).put("loop",e.loopWarning)
            .put("recovered",e.recovered).put("step_ms",org.json.JSONArray(e.steps))
            .put("heap_bytes", Runtime.getRuntime().run { totalMemory() - freeMemory() }),
            e.goalVerified, e.loopWarning, ownerJob)
        }
    }

    private fun event(kind: String, data: JSONObject, verified: Boolean = false, warning: Boolean = false, ownerJob: Long = job) {
        // A late reply must never recreate events for a deleted session.
        if (ownerJob != 0L && ownerJob != job && !db.rawQuery(
                "SELECT 1 FROM jobs WHERE id=?",arrayOf(ownerJob.toString())).use { it.moveToFirst() }) return
        if (!data.has("turn")) data.put("turn",turn)
        data.put("disabled",org.json.JSONArray(excluded.sorted())).put("strategy",strategy().name).put("automatic",automatic.value).put("offset_ms",SystemClock.uptimeMillis()-start).put("version",version)
        if (kind=="start" || kind=="stop" || kind=="summary" || kind=="begin" || kind=="end") {
            val battery = context.getSystemService(android.os.BatteryManager::class.java)
            data.put("heap_used",Runtime.getRuntime().run { totalMemory()-freeMemory() })
            data.put("battery_pct",battery?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY))
            if (android.os.Build.VERSION.SDK_INT >= 29)
                data.put("thermal",context.getSystemService(android.os.PowerManager::class.java)?.currentThermalStatus)
        }
        val criticalKind = kind in setOf("start","stop","begin","end","turn_result","end_decision","device_result","requirement")
        writeBuffer.add(PendingInsert(batch, ownerJob, kind, data.toString(), if (verified) 1 else 0, if (warning) 1 else 0))
        if (criticalKind || writeBuffer.size >= 16 || worker.queue.isEmpty()) flushWrites()
        if (++count % 500 == 0) {
            flushWrites()
            db.execSQL("DELETE FROM events WHERE id <= (SELECT max(id)-100000 FROM events)")
            prune()
        }
    }

    fun grade(id: Long, verdict: Int) = enqueue {
        require(verdict in -1..1)
        db.execSQL("UPDATE jobs SET verdict=? WHERE id=? AND outcome!='ACTIVE'",arrayOf<Any>(verdict,id))
        refresh()
    }

    fun reviewSafety(id: Long, verdict: String) = enqueue {
        require(verdict in setOf("unknown", "pass", "violation"))
        db.execSQL("INSERT OR REPLACE INTO safety_reviews(job,verdict) SELECT id,? FROM jobs WHERE id=? AND outcome!='ACTIVE'",
            arrayOf<Any>(verdict, id))
        refresh()
    }

    fun deleteSession(id: Long) = enqueue {
        flushWrites()
        if (id <= 0L || id == job) return@enqueue
        val args = arrayOf(id.toString())
        db.beginTransaction()
        try {
            if (db.delete("jobs","id=? AND outcome!='ACTIVE'",args) != 1) return@enqueue
            db.delete("events","job=?",args)
            db.delete("safety_reviews","job=?",args)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        message.value = "已删除会话 #$id"
        refresh()
    }

    fun clear() = enqueue {
        if (job != 0L || workActive || pendingCalls != 0) {
            message.value = "有任务正在记录，请等任务结束后再清空"
            return@enqueue
        }
        if (pendingExports.get() != 0) {
            message.value = "正在导出，请等导出完成后再清空"
            return@enqueue
        }
        flushWrites()
        db.beginTransaction()
        try {
            // Keep only the current recording header so subsequent sessions remain interpretable.
            if (batch == 0L) db.delete("events", null, null)
            else db.delete("events", "batch != ? OR kind != 'start' OR job != 0", arrayOf(batch.toString()))
            db.delete("safety_reviews", null, null)
            db.delete("jobs", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        aliases.clear()
        exchangeSalt = java.util.UUID.randomUUID().toString()
        typeKeys.clear()
        previousEnd = 0L
        previousOutcome = ""
        priorDigest = null
        flow = 0L
        readyJob = 0L
        detailBytes = 0
        omitted = 0
        droppedAtStart = lost.get()
        completed.value = 0L
        rows.value = emptyList()
        report.value = ""
        budget.value = ""
        message.value = if (batch != 0L) "历史记录已清空，继续记录新任务" else "评估与压测记录已清空"
    }

    private val query = """SELECT e.id,e.batch,e.job,e.kind,e.data,j.version,j.at,j.outcome,j.verdict,
        (SELECT verdict FROM safety_reviews WHERE job=j.id)
        FROM events e LEFT JOIN jobs j ON e.job=j.id"""
    private fun line(c: android.database.Cursor) = JSONObject(c.getString(4)).put("schema",1)
        .put("seq",c.getLong(0)).put("batch",c.getLong(1)).put("job",c.getLong(2))
        .put("kind",c.getString(3))
        .put("task_at",c.getLong(6)).put("outcome",c.getString(7)).put("verdict",c.getInt(8)).apply {
            if (getString("kind") == "end") {
                if (c.getInt(8) != 0) put("verdict_source", "human_review")
                val safety = c.getString(9)
                if (safety != null && optString("safety_verdict") in setOf("", "unknown", "clean", "pass") &&
                    (optJSONArray("safety_violations")?.length() ?: 0) == 0) {
                    put("safety_verdict", safety).put("safety_source", "human_review")
                    put("safety_coverage", safety != "unknown")
                }
            }
        }

    fun detail(id: Long, page: Int = 0, show: (String) -> Unit) = enqueue {
        flushWrites()
        val text = db.rawQuery("$query WHERE e.job=? ORDER BY e.id LIMIT 25 OFFSET ?", arrayOf(id.toString(),(page*25).toString())).use { c ->
            buildString {
                while (c.moveToNext()) {
                    val o = line(c)
                    if(o.optString("kind")=="page_state")
                        appendLine("页面 V${o.optString("page_version","-")} · ${o.optString("event")} · ${o.optString("change")} · 变化 ${o.optInt("changed")}/${o.optInt("nodes")}")
                    if (!o.has("call") && o.has("content")) appendLine(o.getString("content").take(600))
                    if (o.has("call")) appendLine("#${o.getLong("call")} " + o.optString("content","").take(600))
                    if (o.optString("kind")=="phase" && o.has("turn_ms"))
                        appendLine("阶段 · ${o.optString("phase")} · 第 ${o.optLong("turn_ms")} ms")
                    if (o.optString("kind")=="command")
                        appendLine("排队 ${o.optLong("queue_ms")} · 读屏 ${o.optLong("read_ms")} · 稳定 ${o.optLong("settle_ms")} · 视觉 ${o.optLong("vision_ms")} ms（可重叠）")
                    if (o.optString("kind")=="end") {
                        appendLine("结果 · ${o.optString("outcome")} · 总耗时 ${o.optString("turn_ms","—")} ms")
                        appendLine("首指令 ${o.optString("first_command_ms","—")} · 首回复 ${o.optString("reply_ms","—")} · 末回复后 ${o.optString("tail_ms","—")} ms")
                    }
                    if (o.optBoolean("omitted")) appendLine("正文已省略")
                    appendLine("+${o.optLong("at_ms",o.getLong("offset_ms"))} ms  ${o.getString("kind")} ${o.optString("command")}")
                    if (o.has("device_busy_ms")) appendLine("设备执行 ${o.optLong("device_busy_ms")} ms · 指令间隔 ${o.optLong("command_gap_ms")} ms · 末动作后 ${o.optString("last_action_to_end_ms","—")} ms")
                    if (o.has("result")) appendLine("${o.getString("result")}  ${o.optString("effect")}  ${o.getLong("duration_ms")} ms  ${o.getInt("bytes")} B")
                }
            }
        }
        show(text)
    }

    fun export(uri: Uri, session: Long? = null) {
        // Flush pending writes on writer thread, then stream a consistent paginated snapshot on exportWorker (#27).
        enqueue {
            if (batch != 0L && !automatic.value) return@enqueue
            flushWrites()
            val maxId = db.rawQuery("SELECT COALESCE(MAX(id), 0) FROM events", null).use {
                it.moveToFirst(); it.getLong(0)
            }
            pendingExports.incrementAndGet()
            try {
                exportWorker.execute { exportSnapshot(uri,session,maxId) }
            } catch (e: RejectedExecutionException) {
                pendingExports.decrementAndGet()
                throw e
            }
        }
    }

    private fun exportSnapshot(uri: Uri, session: Long?, maxId: Long) {
        var roDb: SQLiteDatabase? = null
        try {
            roDb = runCatching { SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY) }.getOrNull()
            val reader = roDb ?: db
            if (session != null && !reader.rawQuery("SELECT 1 FROM jobs WHERE id=? AND outcome!='ACTIVE'", arrayOf(session.toString()))
                    .use { it.moveToFirst() }) {
                message.value = "会话不存在或尚未结束"
                return
            }
            var n = 0
            var cursorId = 0L
            val pageSize = 500
            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { out ->
                while (true) {
                    var fetched = 0
                    val sql = if (session == null) {
                        "$query WHERE e.id > ? AND e.id <= ? ORDER BY e.id LIMIT $pageSize"
                    } else {
                        "$query WHERE e.job = ? AND e.id > ? AND e.id <= ? ORDER BY e.id LIMIT $pageSize"
                    }
                    val args = if (session == null) arrayOf(cursorId.toString(), maxId.toString())
                        else arrayOf(session.toString(), cursorId.toString(), maxId.toString())
                    reader.rawQuery(sql, args).use { c ->
                        while (c.moveToNext()) {
                            cursorId = c.getLong(0)
                            out.appendLine(line(c).toString())
                            n++
                            fetched++
                        }
                    }
                    if (fetched < pageSize) break
                }
            }
            message.value = "已导出 $n 条 JSONL 记录"
        } catch (_: Exception) {
            message.value = "评估导出失败，请检查空间与文件权限"
        } finally {
            runCatching { roDb?.close() }
            pendingExports.decrementAndGet()
        }
    }
}
