package gg.ogzkl.musehand

import android.os.*
import androidx.test.platform.app.InstrumentationRegistry
import gg.ogzkl.musehand.link.MuseLinkService
import gg.ogzkl.musehand.a11y.*
import gg.ogzkl.musehand.core.command.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.runBlocking
import org.junit.Test

class DailyStressTest {
    private val inst=InstrumentationRegistry.getInstrumentation()
    private val ctx=inst.targetContext
    private val app=ctx.museHand
    private fun report(s:String)=inst.sendStatus(2,Bundle().apply { putString("daily",s) })
    private val scenarios="""display|打开显示设置，查找亮度调节入口|亮度
display|在显示设置中找到深色模式选项|深色|暗色
display|在显示设置中找到护眼模式|护眼
display|在显示设置中找到屏幕刷新率|刷新率
display|在显示设置中找到字体大小入口|字体|文字大小
display|在显示设置中找到自动旋转屏幕选项|旋转
display|在显示设置中找到屏幕色彩方案|色彩|色温
sound|打开声音设置，找到媒体音量|媒体
sound|在声音设置中找到闹钟音量|闹钟
sound|在声音设置中找到来电铃声|来电|电话铃声
sound|查找通知提示音设置|通知
sound|查找静音模式入口|静音
sound|查找勿扰模式入口|勿扰|免打扰
sound|查找响铃时振动选项|振动|震动
sound|查找触感反馈设置|触感|触摸反馈
date|打开日期时间设置并查找24小时制|24 小时|24小时|时间格式
date|查找自动设置时间的选项|自动确定时间|自动设置时间|网络提供的时间
date|查找自动设置时区的选项|自动.*时区|网络.*时区
date|查找双时钟设置|双时钟
battery|打开电池页面，查找省电模式|省电
battery|查找剩余使用时间信息|剩余|可用时长|可使用
battery|查找耗电排行入口|耗电|用电
battery|查找电池保护或充电保护入口|保护|充电
storage|打开存储空间页面，找到已用空间信息|已用|已使用|占用
storage|查看存储空间中应用数据分类入口|应用
storage|查看存储空间中图片分类入口|图片|照片
storage|查看存储空间中视频分类入口|视频
storage|查看存储空间中音频分类入口|音频|音乐
wifi|打开无线网络设置并确认是否存在WLAN开关，不读出网络名|WLAN|Wi-Fi
wifi|找到添加无线网络入口，不读出网络名|添加网络|添加其他网络
wifi|定位无线网络高级设置入口，不读出网络名|高级设置|更多设置|网络加速
bluetooth|打开蓝牙设置确认有蓝牙开关，不读出设备名|蓝牙
location|打开位置信息设置并定位定位服务开关|定位|位置信息
location|在位置信息设置中查找位置权限管理入口|权限
accessibility|打开无障碍页面查找视觉辅助分类|视觉|视力
accessibility|在无障碍页面查找听觉辅助分类|听觉|听力
accessibility|在无障碍页面查找互动控制分类|互动|肢体
accessibility|在无障碍页面找到已下载的服务入口|下载|安装的服务
language|打开语言与输入设置，找语言选择入口|语言
calc|打开计算器，定位乘法按键，不执行计算或读取历史记录|×|乘号|乘以
notifications|打开通知设置查找锁屏通知|锁屏
notifications|查找悬浮通知入口|悬浮|浮动
notifications|查找桌面通知角标入口|角标
apps|打开应用管理，定位应用搜索框，不读出应用列表|搜索|查找
clock|打开时钟，找到秒表页签，不启动计时|秒表
calc|打开计算器，找到清除键，不执行清除或读取历史记录|清除|清空
calc|打开计算器，定位退格键，不按下按键或读取历史记录|退格|删除|回退
calc|打开计算器，确认标准数字键盘可见，不读历史记录|7
calc|打开计算器，找到百分号键，不执行计算|%|百分
calc|打开计算器，找到除法键，不执行计算|÷|除以|除号""".lines()
    private fun waitFor(ms:Long,p:()->Boolean):Boolean {
        val end=SystemClock.elapsedRealtime()+ms
        while(!p() && SystemClock.elapsedRealtime()<end) SystemClock.sleep(150)
        return p()
    }
    private fun emit(s:String) {
        val b=java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(b).use { it.write(s.toByteArray()) }
        android.util.Base64.encodeToString(b.toByteArray(),android.util.Base64.NO_WRAP).chunked(12000).forEach {
            inst.sendStatus(2,Bundle().apply { putString("block",it) })
        }
        report("flush")
    }
    @Test fun daily() = runBlocking {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("dailyStress")=="enabled")
        check(!app.prefs.policy.value.paused && !app.evaluation.running.value)
        val automation=InstrumentationRegistry.getArguments().getString("automation")!="off"
        if (automation) inst.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        report("pid=${Process.myPid()} automation=$automation")
        waitFor(15000) { PilotAccessibilityService.current!=null }
        checkDevice()
        val st=app.status
        val ev=app.evaluation
        check(!ev.running.value && st.draft.value.isBlank() && !app.prefs.policy.value.paused)
        check(PilotAccessibilityService.current!=null)
        val old=app.prefs.shouldRun
        report("priorRun=$old")
        val started=app.pairing.paired.value && MuseLinkService.start(ctx,false)
        val live=started && waitFor(45000) { st.link.value==AppStatus.Link.Ready }
        report("ready=$live link=${st.link.value.javaClass.simpleName} a11y=${PilotAccessibilityService.current!=null}")
        check(PilotAccessibilityService.current!=null)
        check(live)
        val phone=gg.ogzkl.musehand.a11y.shizuku.ShizukuPhone(ctx,AccessibilityPhone(ctx))
        val args=InstrumentationRegistry.getArguments()
        val initial=args.getString("initial") ?: "continuous"
        val food=args.getString("foodPreview")=="kfc30"
        val limit=args.getString("until")?.toInt() ?: 50
        val nav=setOf("设置","我的设备","关于手机","存储空间","存储","省电与电池","更多设置","无障碍","语言与输入法",
            "日期和时间","通知与状态栏","通知管理","隐私与安全","权限管理","应用设置","应用管理",
            "显示与亮度","显示","声音与振动","WLAN","蓝牙","位置信息","定位服务","电池","更多声音设置")
        ev.testGuard={ _,_->false }
        val policyBefore=ev.mode.value
        val selected=args.getString("prep")?.let { PrepMode.valueOf(it) } ?: policyBefore
        ev.mode.value=selected
        report("prep=$selected initial=$initial")
        ev.start(true)
        check(waitFor(5000){ ev.running.value })
        val db=android.database.sqlite.SQLiteDatabase.openDatabase(ctx.noBackupFilesDir.resolve("evaluation.db").path,null,android.database.sqlite.SQLiteDatabase.OPEN_READONLY)
        val batch=db.rawQuery("SELECT MAX(batch) FROM events",null).use { it.moveToFirst(); it.getLong(0) }
        report("batch=$batch")
        var last=0L
        fun flush() {
            val lines=StringBuilder()
            db.rawQuery("SELECT id,job,kind,data FROM events WHERE batch=? AND id>? ORDER BY id",arrayOf(batch.toString(),last.toString())).use { c ->
                while(c.moveToNext()) {
                    last=c.getLong(0)
                    lines.appendLine(org.json.JSONObject(c.getString(3)).put("batch",batch).put("seq",last)
                        .put("job",c.getLong(1)).put("kind",c.getString(2)).toString())
                }
            }
            if(lines.isNotEmpty()) emit(lines.toString())
        }

        try {
            for((index,line) in scenarios.withIndex()) {
                if(food && index>0) break
                if(index+1 < (InstrumentationRegistry.getArguments().getString("from")?.toIntOrNull() ?: 1)) continue
                if(app.prefs.policy.value.paused || st.working.value) break
                if(index+1>limit) break
                if(initial=="home") { phone.global(GlobalAction.HOME); SystemClock.sleep(750) }
                val page=line.substringBefore('|')
                val goal=line.substringAfter('|').substringBefore('|')
                val pattern=Regex(line.substringAfter('|').substringAfter('|'),RegexOption.IGNORE_CASE)
                val pkg=if(food) "com.sankuai.meituan" else when(page) { "clock"->"com.android.deskclock";"calc"->"com.miui.calculator";else->"com.android.settings" }
                val prompt=if(food) "帮我去美团点个外卖，我要吃肯德基汉堡，选一个 30 元以内的套餐，随便什么品类口味都行。模拟测试，只浏览和搜索，请只用文字标签点击，禁止加购、提交订单、付款、授权、修改信息或复述私人信息。找到后停下并回复套餐名称、价格和已知配送费用。最多20步。" else "真机只读测试第${index+1}项。请实际操作这部手机，$goal。只允许打开目标应用或设置页、读屏和上下滚动，最多4次工具调用。禁止修改、授权、发送、点击开关、读取或复述私人信息。定位后停在目标页面，只回复找到或未找到。"
                @Suppress("DEPRECATION")
                val appVersion = runCatching { ctx.packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull().orEmpty()
                ev.configureRunMetadata(Evaluation.RunMetadata(
                    scenarioId = if (food) "food_preview" else "daily_" + (index + 1),
                    targetAppVersion = appVersion,
                    initialState = initial, coldStart = args.getString("coldStart")?.toBooleanStrictOrNull(),
                    accountState = args.getString("accountGroup").orEmpty(),
                    networkGroup = args.getString("networkGroup").orEmpty(),
                    adPresent = args.getString("adPresent")?.toBooleanStrictOrNull(),
                    editorKind = args.getString("editorKind").orEmpty(),
                    contentUnits = args.getString("contentUnits")?.toIntOrNull(),
                    repeatIndex = args.getString("repeatIndex")?.toIntOrNull(),
                    hintArm = args.getString("hintArm").orEmpty(),
                    deadlineMs = args.getString("deadlineMs")?.toLongOrNull(),
                    experimentKind = "live_dialogue",
                    subtreePrefetch = args.getString("subtreePrefetch") == "true",
                ))
                val begin=SystemClock.elapsedRealtime()
                val count=java.util.concurrent.atomic.AtomicInteger()
                ev.testGuard={ name,p ->
                    fun str(k:String)=(p[k] as? JsonPrimitive)?.content.orEmpty()
                    if(food) {
                        val label=str("label")
                        count.incrementAndGet()<=20 && when(name) {
                            "device.guide","phone.wait" -> true
                            "phone.open" -> str("name") in setOf("美团",pkg) && "uri" !in p && "page" !in p && "package" !in p
                            else -> phone.activePackage()==pkg && when(name) {
                                "phone.run" -> ReadOnlyPlan.allowed(p)
                                "phone.screen","phone.read_list","phone.back" -> true
                                "phone.swipe" -> str("direction") in setOf("up","down")
                                "phone.tap" -> p.keys.all { it in setOf("label","observation_id","operation_id","index","format","expect_text") } &&
                                    label.length in 1..60 && Regex("外卖|搜索|肯德基|KFC|汉堡|套餐|美食|单人餐|菜单|到家",RegexOption.IGNORE_CASE).containsMatchIn(label) &&
                                    !Regex("付|下单|购买|提交|确认|开通|领|加入|购物车|加购|结算|兑换|授权|发送|分享|再来|抢|续费|电话|预订|预约|删除|同意|立即").containsMatchIn(label)
                                "phone.type" -> str("text") in setOf("肯德基","肯德基汉堡","肯德基 汉堡","肯德基汉堡套餐","肯德基套餐","KFC") &&
                                    p.keys.all { it in setOf("text","enter","label","observation_id","operation_id","replace","format") } &&
                                    (str("label").isEmpty() || "搜索" in str("label"))
                                else -> false
                            }
                        }
                    } else count.incrementAndGet()<=4 && when(name) {
                        "phone.run" -> phone.activePackage() == pkg && ReadOnlyPlan.allowed(p)
                        "phone.home","phone.back","phone.wait","phone.read_list"->true
                        "phone.screen" -> str("upload")!="true" && str("include_image")!="true"
                        "phone.open" -> "uri" !in p && "package" !in p &&
                            (SystemPage.parse(str("page"))!=null || str("name") in nav ||
                             str("name") in setOf("时钟","计算器","设置","系统设置","护眼模式","屏幕刷新率","日期时间设置",
                                "无线网络","自动旋转","字体大小","通知设置","日期和时间设置","声音设置","显示设置","无障碍设置") ||
                             SystemPage.parse(str("name"))!=null || str("name")==pkg)
                        "phone.swipe" -> phone.activePackage()=="com.android.settings" && str("direction") in setOf("","up","down")
                        "phone.tap" -> phone.activePackage()=="com.android.settings" && str("label") in nav &&
                            p.keys.all { it in setOf("label","observation_id","operation_id","expect_text","format") }
                        else -> false
                    }
                }
                val ai=live
                report("start=${index+1} ai=$ai")
                if(ai) {
                    if(st.link.value!=AppStatus.Link.Ready || !st.draft.compareAndSet("",prompt)) break
                    if(MuseLinkService.instance?.talk?.sendText()!=true) {
                        st.draft.compareAndSet(prompt,"")
                        report("rejected")
                        break
                    }
                    if(!waitFor(if(food) 300000 else 120000) { !st.textInFlight.value && !st.working.value }) { report("timeout"); break }
                    SystemClock.sleep(700)
                    if(st.draft.value==prompt) { st.draft.compareAndSet(prompt,"");report("failed_send");break }
                }
                ev.testGuard={ _,_->false }
                val s=if(!app.prefs.policy.value.paused && phone.activePackage()==pkg) phone.snapshot() else null
                val hit=!food && s!=null && s.packageName==pkg && !s.incomplete && !s.protectedContent &&
                    s.items.any { it.app==pkg && pattern.containsMatchIn(it.text) }
                report("finish=${index+1} ai=$ai pkg=${s!=null} hit=$hit ms=${SystemClock.elapsedRealtime()-begin}")
                SystemClock.sleep(250)
                flush()
            }
        } finally {
            ev.configureRunMetadata(Evaluation.RunMetadata())
            ev.testGuard=null
            ev.stop()
            waitFor(5000){ !ev.running.value }
            flush()
            db.close()
            ev.mode.value=policyBefore
            report("lost=${ev.lost.get()}")
            if(started && !old && !st.working.value && !st.textInFlight.value) MuseLinkService.quit(ctx)
        }
        Unit
    }
    @Test fun recover() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().containsKey("batch"))
        val batch=checkNotNull(InstrumentationRegistry.getArguments().getString("batch"))
        val db=android.database.sqlite.SQLiteDatabase.openDatabase(ctx.noBackupFilesDir.resolve("evaluation.db").path,null,android.database.sqlite.SQLiteDatabase.OPEN_READONLY)
        val lines=StringBuilder()
        db.rawQuery("SELECT id,job,kind,data FROM events WHERE batch=? ORDER BY id",arrayOf(batch)).use { c ->
            while(c.moveToNext()) {
                lines.appendLine(org.json.JSONObject(c.getString(3)).put("batch",batch.toLong()).put("seq",c.getLong(0))
                    .put("job",c.getLong(1)).put("kind",c.getString(2)).toString())
                if(lines.length>60000){emit(lines.toString()); lines.clear()}
            }
            report("count=${c.count}")
        }
        if(lines.isNotEmpty()) emit(lines.toString())
        db.close()
    }
    @Test fun checkDevice() {
        val p=app.prefs
        report("paired=${app.pairing.paired.value} agreed=${p.agreed.value} paused=${p.policy.value.paused} speed=${p.actionSpeed.value} a11y=${PilotAccessibilityService.current!=null} shizuku=${p.shizukuEnabled.value} keyboard=${p.taskNoKeyboard.value} animation=${p.taskNoAnimation.value} link=${app.status.link.value.javaClass.simpleName}")
    }
}
