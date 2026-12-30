package gg.ogzkl.musehand.core.command

import kotlin.test.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.runBlocking

class BatchAdviceTest {
    private val clock=FakeClock()
    private val p=FakePhone(clock)
    private val advice=TaskAdvice()
    private val bar=ScreenItem("",63.0,46.0,283.0,80.0,app=p.pkg,windowId=1,resourceId="id/search_header",clickable=true)
    private val page=ScreenSnapshot(393.0,873.0,listOf(bar),p.pkg)
    private fun suggest(text:String):Map<String,JsonElement> {
        advice.reset(); advice.goal(text,null)
        val phone=object:PhoneActions by p { override val taskAdvice=advice }
        return mutableMapOf<String,JsonElement>().also {
            PlanHintWindow(clock).attach(page,it,OwnerPolicy(),phone)
        }
    }
    @Test fun searchProbeSkipsReadyAndExplicitSwipes()=runBlocking {
        val device=object:PhoneActions by p { override val taskAdvice=advice }
        advice.goal("搜索《星空》",null)
        var reads=0
        suspend fun probe(s:ScreenSnapshot)=searchProbe(device,clock,clock.nowMs(),s,null,p.pkg,{OwnerPolicy()}) {
            reads++
            page
        }
        assertNull(probe(page))
        val splash=page.copy(visualFallbackSuggested=true)
        assertEquals(page,probe(splash)?.first)
        advice.goal("继续滑动三次",null)
        assertNull(probe(splash))
        assertEquals(1,reads)
    }
    @Test fun mediaPrefixAndStaticHeader() {
        val plan=suggest("帮我去豆瓣找到电影闻香识女人的介绍放到笔记里").getValue("plan_hint").jsonObject.getValue("plan").jsonPrimitive.content
        assertEquals("闻香识女人",Json.parseToJsonElement(plan).jsonArray[0].jsonObject.getValue("text").jsonPrimitive.content)
        val next=bar.copy(description="today")
        val after=page.copy(items=listOf(next,bar.copy(resourceId="id/feed",top=120.0,bottom=230.0)))
        assertTrue(SearchRegion.rematch(page,after,1,next))
        assertFalse(SearchRegion.rematch(page,after.copy(items=listOf(next,bar.copy(resourceId="id/cover"))),1,next))
        assertFalse(SearchRegion.rematch(page,after.copy(items=listOf(next.copy(left=70.0))),1,next.copy(left=70.0)))
    }
    @Test fun searchFromGoalOnly() {
        for(title in listOf("死亡诗社","海上钢琴师")) {
            val hint=suggest("帮我去豆瓣找到${title}电影的介绍放到笔记里").getValue("plan_hint").jsonObject
            val raw=hint.getValue("plan").jsonPrimitive.content
            assertEquals(3,parseDevicePlan(raw).steps.size)
            assertEquals(title,Json.parseToJsonElement(raw).jsonArray[0].jsonObject.getValue("text").jsonPrimitive.content)
        }
        assertFalse("plan_hint" in suggest("找到《星空》然后滑动三次"))
        assertFalse("plan_hint" in suggest("不要搜索《星空》"))
        assertFalse("plan_hint" in suggest("帮我找一些好看的电影"))
    }
    @Test fun noFalseSearchProof()=runBlocking {
        p.items.add(bar)
        p.onTap={_,_->
            p.windowValue=2
            p.items=mutableListOf(bar.copy(windowId=2,resourceId="app:id/search_input",editable=true,focused=true,ref="field"))
            p.field=TextField("",0,0,ref="field")
        }
        p.transform={ value ->
            p.items[0]=p.items[0].copy(text=value)
            value
        }
        val plan=suggest("找到《星空》").getValue("plan_hint").jsonObject.getValue("plan")
        val r=PhoneDispatcher(p,clock).handle("phone.run",buildJsonObject {put("plan",plan);put("operation_id","proof")})
        assertEquals(1,p.enterSent)
        assertNotEquals(JsonPrimitive(true),r["payload"]?.jsonObject?.get("plan_verified"))
    }
    @Test fun noIdAndLocalChanges() {
        val input=bar.copy(resourceId=null,editable=true,ref="field",focused=true)
        val cancel=bar.copy(text="取消",resourceId=null,left=340.0,right=386.0)
        val history=cancel.copy(text="历史",top=105.0,bottom=130.0,clickable=false)
        val before=page.copy(items=listOf(input,cancel,history))
        assertEquals(input,SearchRegion.entry(before,1))
        assertTrue(SearchRegion.rematch(before,before.copy(items=before.items+history.copy(text="广告",top=660.0,bottom=720.0)),1,input))
        assertFalse(SearchRegion.rematch(before,before.copy(items=before.items+bar.copy(text="遮挡")),1,input))
        assertNull(SearchRegion.entry(page.copy(items=listOf(input)),1))
    }
    @Test fun recoveryRequiresIdentityAndFocus() {
        val n=bar.copy(editable=true,focused=true,ref="editor")
        val f=TextField("",0,0,ref="editor")
        fun check(vararg fields:ScreenItem)=SearchRecovery.check(listOf(n.copy(ref=null)),0,page.copy(items=fields.toList()),1,p,f)
        assertEquals("matched",check(n))
        assertNotEquals("matched",check(n.copy(ref="other")))
        assertNotEquals("matched",check(n.copy(text="existing")))
        assertNotEquals("matched",check(n.copy(password=true)))
        assertNotEquals("matched",check(n,bar.copy(resourceId=null,text="overlay")))
        assertNotEquals("matched",check(n,n.copy(ref="other")))
    }
    @Test fun rejectsUnknownValuesWithoutLoggingThem() {
        val d=InputDiagnostics()
        val plan="""[{"action":"phone.fill","text":"PRIVATE"},{"action":"PRIVATE"}]"""
        PlanAudit.record(plan,d,"step 1: missing label")
        val values=d.snapshot()
        assertEquals("1",values["invalid_step"])
        assertEquals("label",values["invalid_field"])
        assertEquals("fill",values["requested_action_0"])
        assertEquals("unknown",values["requested_action_1"])
        assertFalse(values.toString().contains("PRIVATE"))
    }
    @Test fun noteAfterSearchIsNotSearch() {
        val batch=BatchAdvice()
        batch.goal("找到《电影》放到笔记里")
        batch.submitted="source"
        val title=bar.copy(resourceId="id/et_title",editable=true,ref="title")
        val body=title.copy(resourceId="id/content_edit",ref="body",top=180.0,bottom=380.0)
        fun offer(vararg fields:ScreenItem)=mutableMapOf<String,JsonElement>().also {
            batch.offer(page.copy(items=fields.toList()),null,it,p,2,true)
        }
        assertTrue("form_state" in offer(title))
        assertTrue("batch_hint" in offer(title,body))
        assertFalse("plan_hint" in offer(body))
    }
    @Test fun aliasesPreserveValidation() {
        val valid="""[{"command":"phone.fill","field":"title","value":"abc"},{"action":"press_enter"}]"""
        assertEquals(2,parseDevicePlan(valid).steps.size)
        for(key in listOf("label","text","target","action","extra")) {
            assertFailsWith<IllegalArgumentException> { parseDevicePlan(valid.replace("\"abc\"","\"abc\",\"${key}\":\"abc\"")) }
        }
        assertFailsWith<IllegalArgumentException> { parseDevicePlan("""[{"action":"click","x":1,"y":2}]""") }
    }
    @Test fun retryBypassesOnlyFailedOffer() {
        val n=bar.copy(editable=true,focused=true,ref="editor")
        val batch=BatchAdvice()
        batch.goal("搜索《电影》")
        fun offer()=mutableMapOf<String,JsonElement>().also { batch.offer(page.copy(items=listOf(n)),"editor_focused",it,p,1,true) }
        assertTrue("plan_hint" in offer())
        assertFalse("plan_hint" in offer())
        batch.retry()
        assertTrue("plan_hint" in offer())
        batch.submitted=p.pkg
        assertFalse("plan_hint" in offer())
    }
    private fun plan(body:String)=buildJsonArray {
        for((name,text) in listOf("note title" to "标题示例","note body" to body))
            add(buildJsonObject { put("action","fill");put("label",name);put("text",text) })
    }
    @Test fun explicitFormHint() {
        val form=page.copy(items=listOf("title","body").map { bar.copy(resourceId="app:id/$it",editable=true,ref=it) })
        val out=mutableMapOf<String,JsonElement>()
        advice.goal("新建笔记，标题：电影，正文：内容示例",null)
        assertTrue(advice.batch(form,null,out,p,1))
        val text=out.getValue("plan_hint").jsonObject.getValue("plan").jsonPrimitive.content
        assertEquals(2,parseDevicePlan(text).steps.size)
        assertTrue(text.contains("内容示例"))
    }
    @Test fun noTruncatedPlanOrDuplicateLabels() {
        val form=page.copy(items=listOf("title","body").map { bar.copy(resourceId="id/$it",editable=true,ref=it) })
        val out=mutableMapOf<String,JsonElement>()
        advice.goal("新建笔记，标题：影片，正文："+"文".repeat(1801),null)
        advice.batch(form,null,out,p,1)
        assertFalse("plan_hint" in out)
        assertTrue("batch_hint" in out)
        assertNull(FormFields.resolve(form.copy(items=form.items+form.items.first().copy(ref="other")),1,listOf("note title")))
    }
    @Test fun longForm()=runBlocking<Unit> {
        val body="文".repeat(406)+"\n尾"
        val fields=listOf("title","body").mapIndexed { i,id -> bar.copy(editable=true,ref=id,resourceId="id/$id",
            top=100.0+i*150,bottom=150.0+i*150) }
        p.items=fields.toMutableList()
        val writes=mutableListOf<String>()
        p.onTap={_,y->p.field=TextField("",0,0,ref=if(y<200)"title" else "body")}
        p.transform={writes+=it;it}
        val d=PhoneDispatcher(p,clock)
        val params=buildJsonObject {put("plan",plan(body).toString());put("operation_id","two-fields")}
        val r=d.handle("phone.run",params)
        assertEquals(JsonPrimitive(true),r["ok"],r.toString())
        d.handle("phone.run",params)
        assertEquals(listOf("标题示例",body),writes)
        assertFails { parseDevicePlan(plan("字".repeat(2001)).toString()) }
        assertFails { parseDevicePlan(JsonArray(List(3){ plan("字".repeat(1500))[1] }).toString()) }
    }
}
