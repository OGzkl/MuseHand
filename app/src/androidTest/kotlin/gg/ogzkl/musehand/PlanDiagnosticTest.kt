package gg.ogzkl.musehand

import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import gg.ogzkl.musehand.a11y.*
import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.PlanText
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import gg.ogzkl.musehand.core.link.GadgetTools
import gg.ogzkl.musehand.link.MuseLinkService
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.json.JSONObject
import org.junit.Test

class PlanDiagnosticTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val app = ctx.museHand
    private fun report(value: String) = inst.sendStatus(2, Bundle().apply { putString("planDiag", value) })

    private fun stats() {
        SQLiteDatabase.openDatabase(ctx.noBackupFilesDir.resolve("evaluation.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            val groups = mutableMapOf<String, Int>()
            db.rawQuery("""SELECT j.version,e.job,e.kind,e.data FROM events e LEFT JOIN jobs j ON j.id=e.job
                WHERE e.kind IN ('ai_request','command','device_result') ORDER BY e.id""",null).use { c ->
                while (c.moveToNext()) {
                    val row = JSONObject(c.getString(3))
                    val name = row.optString("command")
                    val kind = c.getString(2)
                    val version = c.getString(0)
                    val job = c.getLong(1)
                    if (version?.startsWith(BuildConfig.VERSION_NAME.substringBefore("-")) == true && kind == "command") report("job=$job cmd=$name verified=${row.optJSONObject("optimization")?.optString("plan_verified")} steps=${row.optJSONObject("optimization")?.optString("executed_steps")} ms=${row.optLong("duration_ms")} result=${row.optString("result")}")
                    if (name == "phone.run") report("job=$job $kind run result=${row.optString("result")} sent=${row.optString("sent")}")
                    if (kind == "ai_request") {
                        val key = if (version?.startsWith(BuildConfig.VERSION_NAME.substringBefore("-")) == true) "$version/$job/$name" else "$version/all"
                        groups[key] = 1 + (groups[key] ?: 0)
                    }
                }
            }
            report("requests=$groups")
        }
    }
    private fun waitUntil(ms: Long, ok: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (!ok() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(150)
        return ok()
    }

    @Test fun diagnose() = runBlocking {
        val mode = InstrumentationRegistry.getArguments().getString("planDiag")
        org.junit.Assume.assumeTrue(mode in setOf("local", "cloud", "natural", "navigation", "titles", "compare", "compareLive"))
        inst.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        stats()
        report("registeredSchema=${"phone.run" in GadgetTools.commands} hash=${GadgetTools.commands.toString().hashCode()}")
        check(waitUntil(45000) { PilotAccessibilityService.current != null })
        val phone = AccessibilityPhone(ctx)
        check(waitUntil(8000) { PilotAccessibilityService.current?.freshWindowState(); phone.activePackage() == "com.android.settings" })
        val labels = phone.snapshot()!!.items.map { it.text }.distinct().filter {
            it in setOf("显示","亮度","亮度调节","护眼模式","字体大小","深色模式","屏幕刷新率","自动旋转屏幕","显示与亮度","屏幕亮度","休眠","设置","蓝牙","声音与振动","通知与状态栏","壁纸","更多设置","我的设备","锁屏","连接与共享")
        }
        report("settings labels=$labels")
        check(labels.size >= 2)
        val plan = "ADVPILOT 1; SEE ${labels[0]}; SEE ${labels[1]}; END"
        if (mode == "compare" || mode == "compareLive") {
            val paused = app.prefs.policy.value.paused
            check("com.android.settings" !in app.prefs.policy.value.blockedPackages)
            app.evaluation.testGuard = { _,_ -> false }
            try {
            if (paused && InstrumentationRegistry.getArguments().getString("temporaryResume") == "yes")
                app.prefs.setPaused(false)
            check(!app.prefs.policy.value.paused)
            val known = labels.toSet() + setOf("声音与振动","声音和振动","媒体音量","媒体","音量调节","声音","音量")
            val dispatcher = PhoneDispatcher(phone, AndroidClock)
            suspend fun display() {
                check(phone.activePackage() == "com.android.settings")
                check(phone.openPage(SystemPage.DISPLAY))
                SystemClock.sleep(1100)
                check(phone.snapshot()?.items?.any { it.text == "深色模式" } == true)
            }
            if (mode == "compare") repeat(5) { i ->
                display()
                for ((kind, steps) in listOf("checks" to "SEE 显示与亮度; SEE 深色模式; SEE 屏幕亮度",
                    "exact" to "OPEN_PAGE sound; SEE 音量调节; OPEN_PAGE display; SEE 深色模式",
                    "alias" to "OPEN_PAGE sound; SEE 媒体音量; OPEN_PAGE display; SEE 深色模式")) {
                    check(phone.activePackage() == "com.android.settings")
                    val begin = SystemClock.elapsedRealtime()
                    val res = dispatcher.handle("phone.run", buildJsonObject { put("plan","ADVPILOT 1; $steps; END") })
                    val ms = SystemClock.elapsedRealtime() - begin
                    val body = res["payload"]!!.jsonObject
                    val shown = phone.snapshot()?.items.orEmpty()
                    if (kind=="alias" && res["ok"] != JsonPrimitive(true)) {
                        val safe = shown.filter { it.text in setOf("媒体","音量调节","声音与振动") }
                        report("evidence=" + safe.map { "${it.text}/${it.windowId}/${it.enabled}/${it.left.toInt()},${it.top.toInt()},${it.right.toInt()},${it.bottom.toInt()}" })
                        report("verification=" + phone.diagnostics.snapshot().filterKeys { it in setOf("semantic_page","early_absence","recovery_attempts","experience_hit") })
                    }
                    report("bench $i $kind ms=$ms ok=${res["ok"]} reason=${body["reason"]} steps=${body["executed_steps"]} display=${shown.any { it.text=="深色模式" }} media=${shown.any { it.text=="媒体" }}")
                }
            }
            repeat(5) { i ->
                display()
                report("trial=$i")
                live(plan,phone,"请实际打开手机的声音设置，确认有没有媒体音量，再打开显示设置确认深色模式。不要修改任何设置，最后停在显示页，简短告诉我两项结果。",known,true)
                report("endDisplay=" + (phone.snapshot()?.items?.any { it.text=="深色模式" } == true))
            }
            } finally {
                if (paused) app.prefs.setPaused(true)
                report("restoredPaused=${app.prefs.policy.value.paused}")
                app.evaluation.testGuard = null
                SystemClock.sleep(600)
            }
            return@runBlocking
        }
        if (mode == "navigation" || mode == "titles") {
            val known = labels.toSet() + setOf("媒体", "音量调节", "声音与振动", "声音和振动", "媒体音量", "铃声音量", "音量", "声音")
            if (mode == "titles") {
                val local = PhoneDispatcher(phone, AndroidClock)
                val path = "ADVPILOT 1; OPEN_PAGE sound; SEE 音量调节; OPEN_PAGE display; SEE 深色模式; END"
                val check = local.handle("phone.run",buildJsonObject { put("plan",path) })
                val out = check["payload"]!!.jsonObject
                report("local control verified=${out["plan_verified"]} steps=${out["executed_steps"]} reason=${out["reason"]}")
                check(out["plan_verified"] == JsonPrimitive(true))
                live(plan, phone, "帮我先打开手机的声音设置，看看有没有“音量调节”，再打开显示设置，看看有没有“深色模式”。只查看这两处文字，不调整任何设置，最后停在显示页。", known, true)
                return@runBlocking
            }
            live(plan, phone, "请直接前往手机的声音设置，查看媒体音量，然后直接前往显示设置，查看深色模式。两个页面都实际检查一下，不修改设置，最后停在显示设置。", known, true)
            return@runBlocking
        }
        if (mode == "natural") {
            check(labels.containsAll(listOf("显示与亮度", "深色模式", "亮度", "屏幕亮度")))
            val tasks = listOf(
                "帮我实际查看一下手机当前页面，深色模式和亮度这两个入口都在吗？只查看，不要改设置，简短回答。",
                "请在手机上核对当前页面标题是不是显示与亮度，再确认有没有屏幕亮度这一项。只看不操作，分别回答。",
                "请实际检查手机现在的页面，依次确认显示与亮度、深色模式、屏幕亮度这三处文字是否都能看到。不要点按或修改设置，只告诉我核对结果。"
            )
            tasks.forEachIndexed { i, prompt ->
                report("natural trial=${i + 1}")
                live(plan, phone, prompt, labels.toSet())
            }
            return@runBlocking
        }
        val result = PhoneDispatcher(phone, AndroidClock).handle("phone.run", buildJsonObject { put("plan",plan) })
        val body = result["payload"] as? JsonObject
        report("local ok=${result["ok"]} outcome=${body?.get("outcome")} verified=${body?.get("plan_verified")} error=${result["error"]}")
        check(result["ok"] == JsonPrimitive(true))
        if (mode == "cloud") live(plan,phone)
    }

    // Separate opt-in test. Only the two direct system pages and literal checks are allowed.
    private fun navigationPlan(p: JsonObject, labels: Set<String>): Boolean = runCatching {
        require(p.keys.all { it in setOf("plan","operation_id","format","receipt") })
        val raw = p.getValue("plan")
        if (raw is JsonPrimitive && raw.content.trimStart().startsWith("ADVPILOT")) {
            val steps = PlanText.parse(raw.content).steps
            report("text steps=" + steps.map { it.javaClass.simpleName })
            return@runCatching steps.size in 1..4 && steps.all {
                when (it) {
                    is Step.OpenPage -> it.page in setOf(SystemPage.DISPLAY, SystemPage.SOUND)
                    is Step.See -> it.labels.all { word -> word in labels }
                    else -> false
                }
            }
        }
        val root = if (raw is JsonPrimitive) Json.parseToJsonElement(raw.content) else raw
        val steps = if (root is JsonObject && root.keys == setOf("steps")) root.getValue("steps").jsonArray else root.jsonArray
        report("json steps=" + steps.map { (it.jsonObject["action"] as? JsonPrimitive)?.content?.takeIf { a -> a.matches(Regex("[a-z_]{1,16}")) } })
        steps.size in 1..4 && steps.all {
            val step = it.jsonObject
            val action = step.getValue("action").jsonPrimitive.content
            report("target=" + listOf("page","label","expect_text").mapNotNull { k -> (step[k] as? JsonPrimitive)?.content?.takeIf { word -> word in labels || word in setOf("sound","display") } })
            when (action) {
                "open_page" -> step.keys.all { k -> k in setOf("action","page","expect_text") } &&
                    SystemPage.parse(step.getValue("page").jsonPrimitive.content) in setOf(SystemPage.SOUND,SystemPage.DISPLAY) &&
                    ("expect_text" !in step || step.getValue("expect_text").jsonPrimitive.content in labels)
                "see" -> ReadOnlyPlan.allowed(buildJsonObject { put("plan",JsonArray(listOf(step))) }, labels)
                else -> false
            }
        }
    }.getOrDefault(false)

    private fun live(plan: String, phone: AccessibilityPhone, natural: String? = null, labels: Set<String> = emptySet(), navigation: Boolean = false) {
        val priorGuard = app.evaluation.testGuard
        val st = app.status
        report("paired=${app.pairing.paired.value} paused=${app.prefs.policy.value.paused} run=${app.prefs.shouldRun}")
        check(app.pairing.paired.value && !app.prefs.policy.value.paused && app.prefs.agreed.value)
        val used = java.util.concurrent.atomic.AtomicBoolean()
        val count = java.util.concurrent.atomic.AtomicInteger()
        app.evaluation.testGuard = { name, p ->
            val exact = name == "phone.run" && (p["plan"] as? JsonPrimitive)?.content == plan &&
                p.keys.all { it == "plan" || it == "operation_id" } && phone.activePackage() == "com.android.settings"
            val allowed = if (natural == null) exact && used.compareAndSet(false,true)
            else count.incrementAndGet() <= (if (navigation) 8 else 5) && phone.activePackage() == "com.android.settings" && when (name) {
                "phone.open" -> navigation && p.keys.all { it in setOf("page","name","operation_id","format","receipt","expect_text","expect_package") } &&
                    (SystemPage.parse((p["page"] as? JsonPrimitive)?.content) ?: SystemPage.fromOpenName((p["name"] as? JsonPrimitive)?.content)) in setOf(SystemPage.SOUND,SystemPage.DISPLAY)
                "phone.run" -> (ReadOnlyPlan.allowed(p, labels) || navigation && navigationPlan(p, labels)).also { if (it) used.set(true) }
                "phone.screen" -> listOf("upload","include_image","vision","ocr","auto_route").none { p[it] == JsonPrimitive(true) }
                "phone.wait" -> (p["label"] as? JsonPrimitive)?.content in labels
                "device.guide", "device.health" -> true
                else -> false
            }
            report("incoming=$name keys=${p.keys} exact=$exact allowed=$allowed")
            allowed
        }
        try {
            if (st.link.value != AppStatus.Link.Ready) check(MuseLinkService.start(ctx,false))
            check(waitUntil(45000) { st.link.value == AppStatus.Link.Ready })
            val prompt = natural ?: "对这部安卓手机做一次只读工具测试。请只调用一次 phone.run，唯一参数 plan 是以下原样字符串「$plan」。不要使用其他工具。若没有此工具请仅回复 NO_TOOL，调用成功仅回复 OK，调用失败仅回复 FAILED。"
            val started = System.currentTimeMillis()
            check(st.draft.compareAndSet("",prompt))
            try {
                check(MuseLinkService.instance?.talk?.sendText() == true)
                SystemClock.sleep(1200)
                check(waitUntil(90000) { !st.textInFlight.value && !st.working.value })
                report("wallMs=" + (System.currentTimeMillis() - started))
                SystemClock.sleep(1500)
                val answer = app.chat.lines.value.lastOrNull { !it.mine && it.at >= started && !it.notice }?.text?.trim()
                report("mentions=" + labels.filter { answer?.contains(it) == true })
                report("reply=" + (answer?.takeIf { it in setOf("NO_TOOL","OK","FAILED") } ?: if (answer == null) "absent" else "other"))
                check(!st.draft.value.equals(prompt)) { "send failed" }
                report("accepted=${used.get()}")
                stats()
            } finally { st.draft.compareAndSet(prompt,"") }
        } finally { app.evaluation.testGuard = priorGuard }
    }
}
