package gg.ogzkl.musehand

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import gg.ogzkl.musehand.a11y.*
import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.link.MuseLinkService
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class LiveDailyTest {
    val goals = listOf(
        "下雨上班，先看天气预报入口，再查百度地图的路线或导航，最后确认滴滴出行能否打车。不要读取位置。",
        "出差比价，去去哪儿旅行和携程旅行分别找机票或酒店，再打开计算器确认有乘法或除法，告诉我两边是否都有出行入口。",
        "周末聚餐，在大众点评找美食，到百度地图看路线入口，再回大众点评确认美食还在不在。",
        "网购比价，核对淘宝购物车、拼多多个人中心入口，再打开计算器确认能算百分比。不要进个人中心和购物车。",
        "通勤听歌，核对蓝牙设置、声音设置的媒体音量，然后确认网易云音乐有发现或歌单。不要播放。",
        "睡前看书，先查显示设置里的亮度或护眼，再看微信读书的书架入口，最后回显示设置核对亮度。",
        "跨时区早起，核对日期时间设置的时区，再去时钟找闹钟，最后检查声音设置的音量入口。不要设闹钟。",
        "路上学习，核对WLAN设置，再看哔哩哔哩有没有推荐、喜马拉雅有没有听书或播客。不要播放或读出网络名。",
        "出发前检查，先核对存储空间设置，再看电池设置的省电入口，最后到天气核对预报。不要读取位置。",
        "酒店选址，先在携程旅行找酒店，再查百度地图导航入口，最后回携程旅行确认还能找到酒店。不要访问订单。"
    )
    private val inst=InstrumentationRegistry.getInstrumentation()
    private val ctx=inst.targetContext
    private val app=ctx.museHand
    private val phone=AccessibilityPhone(ctx)
    private val ref=EverydayRoutesTest()
    private fun report(s:String)=inst.sendStatus(2,Bundle().apply{putString("live",s)})
    private fun now()=SystemClock.elapsedRealtime()
    @Test fun live()=runBlocking {
        val args=InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("live")=="yes")
        inst.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val st=app.status
        check(app.evaluation.testGuard==null && app.pairing.paired.value)
        app.evaluation.testGuard={_,_->false}
        try {
            report("binding")
            withTimeout(180000){while(PilotAccessibilityService.current==null) delay(500)}
            withTimeout(180000){while(app.prefs.policy.value.paused) delay(500)}
            if(st.link.value!=AppStatus.Link.Ready) check(MuseLinkService.start(ctx,false))
            withTimeout(60000){while(st.link.value!=AppStatus.Link.Ready) delay(400)}
            val apps=phone.launcherApps()
            val aliases=mapOf("flight" to "去哪儿旅行|去哪儿","trip" to "携程旅行|携程","taxi" to "滴滴出行|滴滴","video" to "哔哩哔哩|B站","weather" to "天气|小米天气")
            for (i in (args.getString("from")?.toInt()?:1)..10) {
                val route=ref.routes[i-1].split(" ")
                val pages=route.filter { it in ref.pages }.map{ SystemPage.valueOf(it) }
                val pkgs=route.mapNotNull {ref.targets[it]?.first}.toSet()+pages.map{it.pkg}
                val names=apps.filter{it.packageName in pkgs}.map{it.label}.toSet()+pkgs+route.flatMap{aliases[it]?.split("|").orEmpty()}+pages.map{it.wire}
                check(!app.prefs.policy.value.paused && !app.prefs.policy.value.guideOnly && !st.working.value && st.draft.value.isBlank())
                val calls=AtomicInteger()
                val denied=AtomicInteger()
                val prompt="请实际操作我这部安卓手机完成以下任务："+goals[i-1]+" 仅用 phone.open 打开应用或设置页，phone.screen 读文字，必要时等待。不要用批处理、点击、输入、授权、修改设置、截图、发送或复述私人数据。某一步找不到就继续下一项，最后停在目标页，按顺序简短说明每项看到了什么。"
                app.evaluation.testGuard={name,p->
                    fun v(k:String)=(p[k] as? JsonPrimitive)?.content
                    val ok=calls.incrementAndGet()<=16 && !app.prefs.policy.value.paused && when(name){
                        "phone.open" -> p.keys.all{it in setOf("name","page","format","operation_id","receipt","expect_text","expect_package")} &&
                            listOfNotNull(v("name"),v("page")).let{fields->fields.isNotEmpty() && fields.all{it in names || SystemPage.parse(it) in pages}}
                        "phone.screen","phone.wait","phone.read_list" -> phone.activePackage() in pkgs && v("include_image")!="true" && v("upload")!="true" && v("format")!="image"
                        else -> false
                    }
                    if(!ok) denied.incrementAndGet()
                    report("tool $i $name $ok")
                    ok
                }
                val start=now()
                val wall=System.currentTimeMillis()
                report("begin $i")
                check(st.draft.compareAndSet("",prompt))
                try {
                    check(MuseLinkService.instance?.talk?.sendText()==true)
                    val hit=mutableSetOf<Int>()
                    val seen=mutableSetOf<Int>()
                    var prev=-1
                    var idle=0L
                    while(now()-start<150000){
                        delay(260)
                        if(app.prefs.policy.value.paused) {
                            report("paused $i")
                            app.evaluation.testGuard={_,_->false}
                            withTimeout(240000){while(app.prefs.policy.value.paused || st.working.value || st.textInFlight.value) delay(500)}
                            delay(1500)
                            break
                        }
                        val active=phone.activePackage()
                        if(calls.get()>0 && active!=null && active !in app.prefs.policy.value.blockedPackages){
                            val j=route.indices.firstOrNull { j->
                                val key=route[j]
                                val page=pages.firstOrNull{it.name==key}
                                !(j==0 && route.last()==key && prev>=1) &&
                                (j==0 || route[j]!=route.first() || prev==1 || prev==2) &&
                                (active==ref.targets[key]?.first || (page!=null && phone.trustedDestination(page,active)))
                            }
                            if(j!=null) {
                                val s=phone.snapshot()
                                if(s!=null && s.packageName==active && !s.protectedContent && !s.incomplete){
                                    for(k in route.indices){
                                        val key=route[k]
                                        if(key in ref.targets && j!=k) continue
                                        if(key==route.first() && k==2 && prev!=1 && prev!=2) continue
                                        val page=pages.firstOrNull{it.name==key}
                                        if(page!=null && !phone.trustedDestination(page,active)) continue
                                        if(k==j && page==null) seen.add(k)
                                        val pattern=Regex(ref.pages[key]?:ref.targets.getValue(key).second,RegexOption.IGNORE_CASE)
                                        if(s.items.any{it.app==active && pattern.containsMatchIn(it.text)}){
                                            if(k==0 && prev>=1 && key==route.last()) continue
                                            seen.add(k)
                                            if(hit.add(k)) report("hit $i $key ${now()-start}")
                                            prev=k
                                        }
                                    }
                                }
                            }
                        }
                        if(st.working.value || st.textInFlight.value) idle=0L
                        else if(idle==0L) idle=now()
                        else if(now()-idle>2500) break
                    }
                    val reply=app.chat.lines.value.any{!it.mine && !it.notice && it.at>=wall}
                    report("end $i ${calls.get()} ${denied.get()} $reply ${route.indices.joinToString(""){if(it in hit)"Y" else if(it in seen)"?" else "-"}} ${now()-start}")
                    if(st.working.value || st.textInFlight.value) break
                } finally {
                    app.evaluation.testGuard={_,_->false}
                    st.draft.compareAndSet(prompt,"")
                }
            }
        } finally {app.evaluation.testGuard=null}
        Unit
    }
}
