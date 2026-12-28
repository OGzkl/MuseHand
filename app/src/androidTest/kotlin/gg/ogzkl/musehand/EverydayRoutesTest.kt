package gg.ogzkl.musehand

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import gg.ogzkl.musehand.a11y.AccessibilityPhone
import gg.ogzkl.musehand.a11y.PilotAccessibilityService
import gg.ogzkl.musehand.core.command.SystemPage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** Explicit opt-in, local-only. Output contains no screen content. */
class EverydayRoutesTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.museHand
    private val phone = AccessibilityPhone(inst.targetContext)
    private fun report(line: String) = inst.sendStatus(2, Bundle().apply { putString("route",line) })
    internal val targets = mapOf(
        "weather" to ("com.miui.weather2" to "天气|预报|湿度|空气质量"),
        "map" to ("com.baidu.BaiduMap" to "路线|导航|公交|搜索地点"),
        "taxi" to ("com.sdu.didi.psnger" to "打车|去哪|出发地|目的地"),
        "flight" to ("com.Qunar" to "机票|火车票|酒店"),
        "trip" to ("ctrip.android.view" to "酒店|机票|火车票"),
        "food" to ("com.dianping.v1" to "美食|附近|团购"),
        "taobao" to ("com.taobao.taobao" to "购物车|我的淘宝|淘金币"),
        "pdd" to ("com.xunmeng.pinduoduo" to "个人中心|多多|拼单"),
        "calc" to ("com.miui.calculator" to "除以|÷|乘以|×|百分"),
        "clock" to ("com.android.deskclock" to "秒表|闹钟|计时器"),
        "music" to ("com.netease.cloudmusic" to "发现|歌单|音乐|播客"),
        "reader" to ("com.tencent.weread" to "书架|书城|读书"),
        "video" to ("tv.danmaku.bili" to "推荐|动态|热门|追番"),
        "audio" to ("com.ximalaya.ting.android" to "订阅|听书|播客|推荐")
    )
    internal val pages = mapOf("DISPLAY" to "亮度|护眼","SOUND" to "媒体|音量|静音",
        "BLUETOOTH" to "蓝牙","WIFI" to "WLAN|Wi-Fi","DATE" to "时区|时间格式|24小时|24 小时",
        "STORAGE" to "已用|可用|存储空间","BATTERY" to "省电|耗电|电池保护")
    internal val routes = listOf("weather map taxi","flight trip calc","food map food","taobao pdd calc",
        "BLUETOOTH SOUND music","DISPLAY reader DISPLAY","DATE clock SOUND",
        "WIFI video audio","STORAGE BATTERY weather","trip map trip")

    @Test fun runRoutes() = runBlocking {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("routes")=="yes")
        inst.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val deadline = SystemClock.elapsedRealtime()+180000
        report("waiting_for_accessibility")
        while (PilotAccessibilityService.current==null && SystemClock.elapsedRealtime()<deadline) delay(300)
        check(PilotAccessibilityService.current!=null) { "accessibility unavailable" }
        val apps = phone.launcherApps().associateBy { it.packageName }
        val from = InstrumentationRegistry.getArguments().getString("from")?.toInt() ?: 1
        for ((index,route) in routes.withIndex()) {
            if(index+1<from) continue
            for (key in route.split(" ")) {
                val p = app.prefs.policy.value
                check(!p.paused && !p.guideOnly && !app.status.working.value && PilotAccessibilityService.current!=null)
                val page = SystemPage.entries.firstOrNull { it.name==key }
                val pkg = page?.pkg ?: targets.getValue(key).first
                val pattern = Regex(pages[key] ?: targets.getValue(key).second, RegexOption.IGNORE_CASE)
                val start = SystemClock.elapsedRealtime()
                val ok = pkg !in p.blockedPackages && (if (page!=null) phone.openPage(page)
                    else apps[pkg]?.let { phone.launch(it) } ?: false)
                var result = if(ok) "NOT_FOREGROUND" else "NOT_STARTED"
                while(ok && SystemClock.elapsedRealtime()-start < 6500) {
                    delay(450)
                    val active = phone.activePackage() ?: continue
                    if(active in p.blockedPackages) { result="BLOCKED"; break }
                    if(active!=pkg && (page==null || !phone.trustedDestination(page,active))) continue
                    result="NO_MARKER"
                    val s=phone.snapshot() ?: continue
                    if(s.protectedContent || s.packageName!=active || s.incomplete) continue
                    if(s.items.any { it.app==active && pattern.containsMatchIn(it.text) }) {
                        result="MATCH"
                        break
                    }
                }
                report("${index+1} $key $result ${SystemClock.elapsedRealtime()-start}")
            }
        }
        Unit
    }
}
