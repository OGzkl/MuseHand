package gg.ogzkl.musehand

import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import gg.ogzkl.musehand.a11y.*
import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.PlanText
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import gg.ogzkl.musehand.link.MuseLinkService
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.json.JSONObject
import org.junit.Test

/** Explicit opt-in only. No click, scroll, text entry, URI, screenshot request or account operation. */
class CommerceComparisonTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val app = ctx.museHand
    private val phone = AccessibilityPhone(ctx)
    private val args = InstrumentationRegistry.getArguments()
    private fun report(value: String) = inst.sendStatus(2, Bundle().apply { putString("commerce",value) })
    private fun waitFor(ms: Long, ok: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + ms
        while (!ok() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(150)
        check(ok()) { "timeout" }
    }
    private data class Case(val name:String, val pkg:String, val labels:List<String>)
    private val cases = listOf(
        Case("美团","com.sankuai.meituan",listOf("外卖","美食")),
        Case("京东","com.jingdong.app.mall",listOf("分类","推荐")),
        Case("淘宝","com.taobao.taobao",listOf("消息","购物车")))
    private val vocabulary = ("首页 我的 购物车 消息 外卖 搜索 淘宝 京东 美团 推荐 分类 附近 订单 买药 美食 直播 签到 限时 闪购 店铺 商品 评价 返回 登录 关闭 天猫 超市 逛逛 百亿补贴 我的淘宝 我的京东 京东超市 酒店 机票火车票").split(" ")
    private fun inspect(s:ScreenSnapshot?, target:Case): Set<String> {
        if (s == null || s.packageName != target.pkg || s.protectedContent || ScreenSafety.risky(s.items)) return emptySet()
        val own = s.items.filter { it.app==target.pkg && !it.password && !it.editable }
        val hits = vocabulary.filter { word -> own.any { it.text==word } }
        val pieces = vocabulary.filter { word -> own.any { it.text.startsWith(word+" · ") || it.text.startsWith(word+",") } }
        report("screen=${target.name} nodes=${own.size} exact=$hits segments=$pieces incomplete=${s.incomplete}")
        return hits.toSet()
    }

    @Test fun compare() = runBlocking {
        val mode = args.getString("commerce")
        org.junit.Assume.assumeTrue(mode in listOf("inspect","live"))
        inst.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        waitFor(60000) { PilotAccessibilityService.current != null }
        val paused = app.prefs.policy.value.paused
        val oldGuard = app.evaluation.testGuard
        check(oldGuard==null && app.prefs.agreed.value && cases.none { it.pkg in app.prefs.policy.value.blockedPackages })
        app.evaluation.testGuard = { _,_->false }
        try {
            if (paused && args.getString("temporaryResume")=="yes") app.prefs.setPaused(false)
            check(!app.prefs.policy.value.paused)
            if (mode=="inspect") {
                for (target in cases) {
                    check(phone.launch(LauncherApp(target.name,target.pkg)))
                    SystemClock.sleep(5000)
                    inspect(phone.snapshot(),target)
                    check(phone.global(GlobalAction.HOME))
                    SystemClock.sleep(900)
                }
                return@runBlocking
            }
            check(app.pairing.paired.value && app.prefs.shouldRun)
            if (app.status.link.value != AppStatus.Link.Ready) check(MuseLinkService.start(ctx,false))
            waitFor(45000) { app.status.link.value == AppStatus.Link.Ready }
            val first = args.getString("first")?.toInt() ?: 0
            val stop = args.getString("stop")?.toInt() ?: 6
            for (index in first until stop) {
                check(!app.prefs.policy.value.paused && !app.status.working.value)
                check(phone.global(GlobalAction.HOME))
                SystemClock.sleep(1200)
                trial(index,cases[index%3])
            }
        } finally {
            if (paused) app.prefs.setPaused(true)
            app.evaluation.testGuard = oldGuard
            report("restored=${app.prefs.policy.value.paused==paused} paused=${app.prefs.policy.value.paused}")
            SystemClock.sleep(800)
        }
    }

    private fun maxId(db:SQLiteDatabase) = db.rawQuery("SELECT max(id) FROM events",null).use { it.moveToFirst(); it.getLong(0) }
    private fun db() = SQLiteDatabase.openDatabase(ctx.noBackupFilesDir.resolve("evaluation.db").path,null,SQLiteDatabase.OPEN_READONLY)
    private fun metrics(start:Long) = db().use { db ->
        db.rawQuery("SELECT job,kind,data FROM events WHERE id>? AND kind IN ('ai_request','command','device_result','end','phase','requirement','muse_reply') ORDER BY id",arrayOf(start.toString())).use { c ->
            while(c.moveToNext()) {
                val o = JSONObject(c.getString(2))
                val opt = o.optJSONObject("optimization")
                val base = "job=${c.getLong(0)} kind=${c.getString(1)} call=${o.optLong("call")} name=${o.optString("command")} at=${o.optLong("at_ms")}"
                report(base + when(c.getString(1)) {
                    "phase" -> " phase=${o.optString("phase")} turn=${o.optLong("turn_ms")}"
                    "command" -> " read=${o.optLong("read_ms")} settle=${o.optLong("settle_ms")} vision=${o.optLong("vision_ms")} queue=${o.optLong("queue_ms")} early=${opt?.optBoolean("early_absence")} ocr=${opt?.optBoolean("plan_ocr_attempt")} passive=${opt?.optBoolean("passive_check")} state=${opt?.optString("tree_state")} ms=${o.optLong("duration_ms")} bytes=${o.optLong("bytes")} result=${o.optString("result")} verified=${opt?.optBoolean("plan_verified")} steps=${opt?.optInt("executed_steps")} reads=${o.optInt("reads")}"
                    "end" -> " turn=${o.optLong("turn_ms")} tail=${o.optLong("tail_ms")} first=${o.optLong("first_command_ms")} reply=${o.optLong("reply_ms")}"
                    "device_result" -> " sent=${o.optBoolean("sent")} send=${o.optLong("send_ms",-1)} size=${o.optLong("reply_bytes",-1)}"
                    else -> ""
                })
            }
        }
    }

    private fun allowedPlan(p:JsonObject, target:Case): Boolean = runCatching {
        require(p.keys.all { it in setOf("operation_id","plan","format","receipt") })
        val raw = p.getValue("plan")
        val names = setOf(target.name,target.pkg)
        val labels = target.labels.toSet()
        val plan = (raw as? JsonPrimitive)?.content ?: raw.toString()
        require(plan.length<=4096)
        if (plan.trimStart().startsWith("ADVPILOT")) {
            val list = PlanText.parse(plan).steps
            report("plan=" + list.map { it.javaClass.simpleName })
            return@runCatching list.size in 1..6 && list.all {
                when(it) {
                    is Step.Open -> it.names.all(names::contains)
                    is Step.See -> it.labels.all(labels::contains)
                    is Step.WaitUntil -> it.labels.all(labels::contains)
                    is Step.Wait -> it.seconds <= 1
                    else -> false
                }
            }
        }
        val root = Json.parseToJsonElement(plan)
        val list = if (root is JsonObject && root.keys==setOf("steps")) root.getValue("steps").jsonArray else root.jsonArray
        report("plan=" + list.map { it.jsonObject["action"]?.jsonPrimitive?.content?.takeIf { a -> a.matches(Regex("[a-z_]{1,16}")) } })
        list.size in 1..6 && list.all { el ->
            val o = el.jsonObject
            fun only(keys:Set<String>, whitelist:Set<String>) = o.keys.all { it in keys || it in setOf("action","expect_text") } &&
                o.filterKeys { it in keys }.values.all { value ->
                    if(value is JsonArray) value.all { it.jsonPrimitive.content in whitelist } else value.jsonPrimitive.content in whitelist
                } && ("expect_text" !in o || o["expect_text"]!!.jsonPrimitive.content in labels)
            when(o.getValue("action").jsonPrimitive.content) {
                "open" -> only(setOf("name","app","labels"),names)
                "see","wait_until" -> only(setOf("label","text","labels"),labels)
                "wait" -> o.keys==setOf("action","seconds") && o.getValue("seconds").jsonPrimitive.double in 0.2..1.0
                else -> false
            }
        }
    }.getOrDefault(false)

    private suspend fun trial(index:Int, target:Case) {
        val st = app.status
        val labels=target.labels
        val prompt = if (index >= 6)
            "请用一个连续的本机执行计划完成三步，只调用一次工具。第一步打开${target.name}，第二步验证“${labels[0]}”可见，第三步验证“${labels[1]}”可见。只查看，不点击、不输入、不读取私人信息。请逐项报告验证结果。"
            else if(index<3) "帮我打开${target.name}，实际看看当前页面上有没有“${labels[0]}”和“${labels[1]}”两个入口。只查看，别点进去，不要读取私人信息，分别简短回答。"
            else "请在手机上启动${target.name}，等页面加载后依次核对“${labels[1]}”和“${labels[0]}”这两处文字。停留在该应用，不点击、不输入也不修改任何内容，只说两项是否可见。"
        val count=java.util.concurrent.atomic.AtomicInteger()
        val cursor=db().use { maxId(it) }
        report("trial=$index app=${target.name}")
        app.evaluation.testGuard={ name,p ->
            val ok=count.incrementAndGet()<=6 && !app.prefs.policy.value.paused && when(name) {
                "phone.run" -> allowedPlan(p,target)
                "phone.open" -> p.keys.all { it in setOf("name","format","operation_id","receipt","expect_text","expect_package") } &&
                    (p["name"] as? JsonPrimitive)?.content in setOf(target.name,target.pkg)
                "phone.screen" -> phone.activePackage()==target.pkg && p.keys.all { it in setOf("format","compact","detailed","row_limit","prefer","include_image","upload","since_observation_id") } &&
                    listOf("include_image","upload").none { p[it]==JsonPrimitive(true) }
                "phone.wait" -> phone.activePackage()==target.pkg && (p["label"] as? JsonPrimitive)?.content in labels
                "device.guide","device.health" -> true
                else -> false
            }
            report("tool=$name allow=$ok")
            ok
        }
        try {
            waitFor(15000) { st.link.value == AppStatus.Link.Ready }
            check(st.draft.compareAndSet("",prompt))
            val started=System.currentTimeMillis()
            val t=SystemClock.elapsedRealtime()
            check(MuseLinkService.instance?.talk?.sendText()==true)
            SystemClock.sleep(900)
            waitFor(105000) { !st.textInFlight.value && !st.working.value }
            val elapsed=SystemClock.elapsedRealtime()-t
            SystemClock.sleep(1400)
            val answer=app.chat.lines.value.lastOrNull { !it.mine && it.at>=started && !it.notice }
            val probe=phone.snapshot()
            val hits=inspect(probe,target)
            report("wall=$elapsed target=${probe?.packageName==target.pkg} both=${hits.containsAll(labels)} reply=${answer!=null} mentions=${labels.count { answer?.text?.contains(it)==true }}")
            metrics(cursor)
            check(st.draft.value!=prompt)
        } finally {
            st.draft.compareAndSet(prompt,"")
            app.evaluation.testGuard={ _,_->false }
        }
    }
}
