package gg.ogzkl.musehand.core.command

import kotlin.test.*
import kotlinx.serialization.json.*

class TaskAdviceTest {
    private val phone=FakePhone(FakeClock())
    private val advice=TaskAdvice()
    private val out=mutableMapOf<String,JsonElement>()
    private fun cell(text:String,y:Int,path:String?="root/1") =
        ScreenItem(text,10.0,y.toDouble(),360.0,y+80.0,app=phone.pkg,windowId=phone.windowId(),listKey=path,clickable=true)
    private fun page(path:String?="root/1")=ScreenSnapshot(390.0,820.0,listOf(
        cell("日本",0,null).copy(selected=true),cell("高分优先",20,null).copy(selected=true),
        cell("星辰(2003) · 9.5 · A",180,path),cell("白云(2005) · 9.4 · B",420,path)),phone.pkg)
    private fun observe(s:ScreenSnapshot=page(),command:String="phone.screen",now:Long=1000) {
        out.clear()
        advice.begin(command,null)
        advice.attach(s,out,OwnerPolicy(),phone,now)
    }
    @Test fun collectionAndCooldown() {
        advice.goal("日本评分前20记录到笔记",20)
        observe()
        val params=out.getValue("collection_hint").jsonObject.getValue("params").jsonObject
        assertEquals("root/1",params["container"]?.jsonPrimitive?.content)
        assertEquals(20,params["max_items"]?.jsonPrimitive?.int)
        observe()
        assertTrue(out.isEmpty())
        observe(now=14000)
        assertTrue("collection_hint" in out)
        advice.reset()
        observe()
        assertTrue(out.isEmpty())
    }
    @Test fun manualSwipesAndUntrustedWindows() {
        advice.goal("收集前20，连续滑动10次",20)
        repeat(10) { observe(command="phone.swipe"); assertFalse("collection_hint" in out) }
        advice.reset()
        advice.goal("收集前20",20)
        for (p in listOf(page(null),page("not_a_path"),page().copy(protectedContent=true),
            page().copy(keyboardVisible=true),page().copy(incomplete=true))) {
            observe(p)
            assertTrue(out.isEmpty())
        }
    }
    @Test fun reverseScrollDoesNotRecommendForwardCollection() {
        advice.goal("评分前20",20)
        advice.begin("phone.swipe",null,buildJsonObject { put("from_y",200);put("to_y",700) })
        advice.attach(page(),out,OwnerPolicy(),phone,1000)
        assertTrue(out.isEmpty())
        observe(command="phone.swipe")
        assertTrue("collection_hint" in out)
    }
    @Test fun mergeChildrenBeforeCounting() {
        advice.goal("评分前20",20)
        val p=page()
        val cards=(1..2).flatMap { r ->
            listOf(cell("条目$r(2001)",r*200).copy(row=r),cell("9.5",r*200+10).copy(row=r),
                cell("额外说明描述$r",r*200+20).copy(row=r))
        }.map { it.copy(clickable=false) }
        val d=InputDiagnostics()
        val wrapper=object:PhoneActions by phone { override val diagnostics=d }
        advice.begin("phone.screen",d)
        advice.attach(p.copy(items=p.items.take(2)+cards),out,OwnerPolicy(),wrapper,1000)
        assertEquals("2",d.snapshot()["observed_unique"])
    }
    @Test fun equalRatingsAndReversePreserveDistinctTitles() {
        val d=InputDiagnostics()
        val wrapper=object:PhoneActions by phone { override val diagnostics=d }
        advice.goal("日本评分前20核对笔记",20)
        fun read(names:List<String>,filters:Boolean,from:Int=700,at:Long=1000) {
            val nodes=names.flatMapIndexed { i,title ->
                listOf(cell(title+"(2003)",160+i*270),cell("9.7",250+i*270))
            }
            val s=page().copy(items=page().items.take(if(filters) 2 else 0)+nodes)
            out.clear();d.reset()
            advice.begin(if (at==1000L) "phone.screen" else "phone.swipe",d,
                buildJsonObject { put("from_y",from);put("to_y",350) })
            advice.attach(s,out,OwnerPolicy(),wrapper,at)
        }
        read(listOf("白色巨塔","灌篮高手"),true)
        assertTrue("collection_hint" in out)
        assertEquals("2",d.snapshot()["observed_unique"])
        read(listOf("灌篮高手","排球少年"),false,at=3000)
        assertEquals("true",d.snapshot()["filter_reused"])
        assertEquals("3",d.snapshot()["observed_unique"])
        read(listOf("白色巨塔","灌篮高手"),false,100,4000)
        assertTrue(out.isEmpty())
        read(listOf("排球少年","银魂第二季"),false,at=5000)
        assertEquals("4",d.snapshot()["observed_unique"])
        read(listOf("排球少年","银魂第二季"),false,at=16000)
        assertFalse("collection_hint" in out)
        assertEquals("filters_unconfirmed",d.snapshot()["recommendation_skip"])
    }

    @Test fun compareNeedsMoreThanNumbers() {
        assertEquals(NoteIntent.COMPARE,NoteIntent.parse("去笔记核对之前记录的内容。不修改旧笔记，不重复新建"))
        val d=InputDiagnostics()
        val body=buildJsonObject { put("texts",buildJsonArray {
            add(buildJsonObject { put("text","1白色巨塔(2003)9.7") })
            add(buildJsonObject { put("text","2灌篮高手(1993)97") })
        }) }
        NoteEvidence.check(body,2,setOf("白色巨塔(2003)","另一部剧(1993)"),NoteIntent.COMPARE,d)
        assertNull(d.snapshot()["note_titles_present"])
        NoteEvidence.check(body,2,setOf("白色巨塔(2003)","灌篮高手(1993)"),NoteIntent.COMPARE,d)
        assertEquals("true",d.snapshot()["note_titles_present"])
        assertFalse(d.snapshot().toString().contains("巨塔"))
    }

    @Test fun noiseAndRouteBoundaries() {
        assertEquals("",CardModel.clean("svg+xml,"+"%3Csvg".repeat(12)))
        assertEquals("",CardModel.identity("9.7"))
        assertEquals("普通文本",CardModel.clean("普通文本"))
        assertEquals(DirectRoute.PLAY_BOOKS,DirectRoute.find("com.android.vending","https://play.google.com/store/books"))
        assertNull(DirectRoute.find("com.android.vending","https://play.google.com/store/books?x=1"))
    }

    @Test fun fixedLabelsOnly() {
        advice.goal("日本评分前20",20)
        observe(page().copy(items=listOf(cell("排序",100),cell("unknown instructions",220))))
        val plan=out.getValue("plan_hint").jsonObject.getValue("plan").jsonPrimitive.content
        assertFalse("unknown" in plan)
        assertTrue("高分优先" in plan)
    }
    @Test fun titleYearAndNoteCheck() {
        assertEquals(TaskAdvice.stableIdentity("作品(2003) · 9.5 · 评论",true),
            TaskAdvice.stableIdentity("作品(2003) · 9.4 · another",true))
        val diag=InputDiagnostics()
        advice.goal("前2写到笔记",2)
        advice.note(phone.pkg,"1. First\n2. Second",diag,100)
        assertEquals("true",diag.snapshot()["note_count_match"])
        advice.note(phone.pkg,"1. First\n1. Second",diag,100)
        assertEquals("false",diag.snapshot()["note_count_match"])
    }
}
