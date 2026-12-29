package gg.ogzkl.musehand

import android.app.UiAutomation
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import gg.ogzkl.musehand.a11y.PilotAccessibilityService
import gg.ogzkl.musehand.link.MuseLinkService
import kotlinx.coroutines.*
import org.junit.Assume
import org.junit.Test

/** Opt-in only. Sends one actual task through the same controller as the home composer. */
class LiveCollectionTest {
    @Test fun submitOnce() = runBlocking {
        val args=InstrumentationRegistry.getArguments()
        val goal=mapOf(
            "ranking_refresh" to "请现在从豆瓣电视分类的列表顶部开始，筛选日本、高分优先，重新收集当前排名前20的标题和评分，再去笔记核对之前记录的内容。不要复用历史结果，不修改旧笔记，不重复新建。请告诉我本次看到的前3条和第20条。",
            "ranking_note" to "帮我去豆瓣把日本电视剧评分前20记录到笔记里",
            "calculator" to "用计算器按键计算137乘24再加65，读出结果",
            "settings" to "打开显示设置检查亮度和深色模式入口，不更改设置",
            "movies" to "豆瓣收集评分最高的50部电影，列出标题和评分",
            "trending" to "知乎热榜前20条标题整理给我",
            "comparison" to "比较购物应用搜索结果前10件雨伞的价格，不下单",
            "news" to "汇总新闻列表前10条标题",
            "multi" to "整理豆瓣高分电影和电视各前5条到新笔记",
            "swipes" to "打开豆瓣，连续向上滑动10次",
            "popup" to "收集豆瓣高分电视剧前5条，碰到需要授权的弹窗暂停"
        )[args.getString("scenario")]
        Assume.assumeTrue(args.getString("live")=="yes" && goal!=null)
        val inst=InstrumentationRegistry.getInstrumentation()
        inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val ctx=inst.targetContext
        val app=ctx.museHand
        val st=app.status
        fun report(value:String)=inst.sendStatus(2,Bundle().apply { putString("live",value) })
        check(app.pairing.paired.value && app.evaluation.testGuard==null)
        val lock=ctx.getSystemService(android.app.KeyguardManager::class.java)
        check(lock?.isKeyguardLocked==false) { "Unlock before running live scenario" }
        ctx.startActivity(android.content.Intent(ctx,gg.ogzkl.musehand.ui.MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        report("waiting for binding, automatic="+app.evaluation.automatic.value)
        withTimeout(90000) {
            while(PilotAccessibilityService.current==null) delay(400)
            report("bound, link="+st.link.value+" recording="+app.evaluation.running.value)
            if (st.link.value!=AppStatus.Link.Ready) check(MuseLinkService.start(ctx,false))
            while(st.link.value!=AppStatus.Link.Ready || !app.evaluation.running.value) delay(400)
        }
        check(!lock.isKeyguardLocked && ctx.getSystemService(android.os.PowerManager::class.java)?.isInteractive==true)
        check(app.evaluation.automatic.value && !app.prefs.policy.value.paused && !app.prefs.policy.value.guideOnly)
        check(!st.working.value && !st.textInFlight.value && app.journal.waiting.value==null)
        val before=app.evaluation.completed.value
        check(st.draft.compareAndSet("",goal!!))
        if (MuseLinkService.instance?.talk?.sendText()!=true) {
            st.draft.compareAndSet(goal,"")
            error("not submitted")
        }
        report("submitted")
        withTimeout(420000) {
            while(app.evaluation.completed.value==before || st.working.value || st.textInFlight.value) delay(500)
        }
        delay(1500)
        report("completed job="+app.evaluation.completed.value)
    }
}
