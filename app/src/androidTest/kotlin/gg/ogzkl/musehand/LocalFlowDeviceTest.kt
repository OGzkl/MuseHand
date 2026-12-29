package gg.ogzkl.musehand

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import gg.ogzkl.musehand.a11y.*
import gg.ogzkl.musehand.core.command.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test

/** A detached Android view, never a system input injection. No accessibility permission or app switch. */
class LocalFlowDeviceTest {
    @Test fun continuousSearch()=runBlocking { runSearch(false) }
    @Test fun batchSearch()=runBlocking { runSearch(true) }
    @Test fun focusedSearchRefresh()=runBlocking { runSearch(false,true) }
    private suspend fun runSearch(batch:Boolean,refresh:Boolean=false) {
        val inst=InstrumentationRegistry.getInstrumentation()
        val ctx=inst.targetContext
        val pkg=ctx.packageName
        lateinit var edit:android.widget.EditText
        inst.runOnMainSync { edit=android.widget.EditText(ctx) }
        val base=AccessibilityPhone(ctx)
        var window=if(refresh) 2 else 1
        var changed=false
        var writes=0
        var enters=0
        val bar=ScreenItem("",40.0,30.0,350.0,80.0,app=pkg,windowId=1,resourceId="$pkg:id/search_header",clickable=true)
        val phone=object:PhoneActions by base {
            override val taskAdvice=TaskAdvice().apply { goal(if(batch) "帮我去豆瓣找到死亡诗社电影的介绍放到笔记里" else "搜索歌曲",null) }
            override val speed=ActionSpeed.BALANCED
            override fun readiness()=base.readiness().copy(accessibility=true,imeAccess=false)
            override fun activePackage()=pkg
            override fun foregroundMatches(pkg:String)=pkg==ctx.packageName
            override fun windowId()=window
            override fun visiblePackages()=setOf(pkg)
            override fun rotation()=0
            override fun lastEventMs()=0L
            override fun lastStructuralMs()=0L
            override fun touchEpoch()=0L
            override fun displaySizeDp()=Point(400.0,800.0)
            override suspend fun snapshot():ScreenSnapshot {
                val node=if(window==1) bar else bar.copy(windowId=window,editable=true,focused=true,
                    resourceId=if(refresh) null else "$pkg:id/search_input",ref=edit,text=focusedField()?.text.orEmpty())
                val extra=if(batch && enters>0) listOf(bar.copy(windowId=2,top=220.0,bottom=274.0,
                    text="死亡诗社 (1989)",resourceId="result")) else emptyList()
                val chrome=if(refresh) listOf(
                    bar.copy(windowId=2,left=351.0,right=398.0,text="取消",resourceId=null),
                    bar.copy(windowId=2,top=140.0,bottom=190.0,text="历史",resourceId=null,clickable=false)
                ) else emptyList()
                val updates=if(changed) listOf(bar.copy(windowId=2,top=320.0,bottom=370.0,text="最新推荐",resourceId=null)) else emptyList()
                return ScreenSnapshot(400.0,800.0,listOf(node)+extra+chrome+updates,pkg,keyboardVisible=changed)
            }
            override suspend fun tap(x:Double,y:Double,kind:TapKind,target:ScreenItem?):String {
                check(window==1 && target==bar)
                window=2
                return "fixture"
            }
            override fun matchesFocus(item:ScreenItem,field:TextField)=item.ref===edit && field.ref===edit
            override suspend fun focusedField():TextField? {
                if(window!=2) return null
                var text=""
                inst.runOnMainSync { text=edit.text.toString() }
                return TextField(text,text.length,text.length,ref=edit)
            }
            override suspend fun reread(field:TextField)=focusedField()
            override suspend fun setText(field:TextField,value:String,caret:Int):Boolean {
                check(field.ref===edit)
                inst.runOnMainSync { edit.setText(value);edit.setSelection(caret) }
                writes++
                return true
            }
            override suspend fun paste(field:TextField,text:String,replaceAll:Boolean)=false
            override suspend fun imeCommit(field:TextField,text:String,replaceAll:Boolean)=false
            override suspend fun enter(field:TextField):String {
                check(field.ref===edit && field.text==(if(batch) "死亡诗社" else "测试歌曲"))
                enters++
                return "fixture"
            }
        }
        val d=PhoneDispatcher(phone,AndroidClock)
        if(batch) {
            val page=d.handle("phone.screen",buildJsonObject { put("format","dsl") }).getValue("payload").jsonObject
            val hint=page["plan_hint"]?.jsonObject ?: error("no plan hint: ${page.keys}")
            val args=buildJsonObject { put("plan",hint.getValue("plan"));put("operation_id","fixture-batch") }
            val result=d.handle("phone.run",args)
            check(result["payload"]?.jsonObject?.get("plan_verified")==JsonPrimitive(true)) { "batch: ${result["error"]}" }
            d.handle("phone.run",args)
            check(enters==1 && writes==1)
            inst.sendStatus(2,android.os.Bundle().apply { putString("stage","generated FILL ENTER SEE verified, replay suppressed") })
            return
        }
        val snapshot=if(refresh) d.handle("phone.screen",buildJsonObject { put("format","dsl") }).getValue("payload").jsonObject else null
        changed=refresh
        val params=buildJsonObject {
            put("operation_id","local-device-search")
            if(snapshot!=null) {
                put("observation_id",snapshot.getValue("observation_id"))
                put("ref",snapshot.getValue("focused_ref"))
            } else put("label","search box")
            put("text","测试歌曲");put("method","set_text");put("enter",true)
        }
        val r=d.handle("phone.type",params)
        check(r["ok"]==JsonPrimitive(true)) { "type: ${r["error"]}" }
        d.handle("phone.type",params)
        check(window==2 && writes==1 && enters==1)
        inst.sendStatus(2,android.os.Bundle().apply { putString("continuous",if(refresh) "focused ref recovered after keyboard and list update; one write and submit" else "one write, one submit across windows, replay suppressed") })
    }

    @Test fun samePageBatch()=runBlocking {
        val inst=InstrumentationRegistry.getInstrumentation()
        val ctx=inst.targetContext
        val pkg=ctx.packageName
        val fields=mutableListOf<android.widget.EditText>()
        inst.runOnMainSync { repeat(2) { fields.add(android.widget.EditText(ctx)) } }
        var focused=0
        var writes=0
        val body="段".repeat(200)+"\n"+"落".repeat(207)
        val phone=object:PhoneActions by AccessibilityPhone(ctx) {
            override val taskAdvice=TaskAdvice().apply { goal("新建笔记，标题：影片，正文：示例",null) }
            override val speed=ActionSpeed.BALANCED
            override fun readiness()=Readiness(true,36,true,false)
            override fun activePackage()=pkg
            override fun foregroundMatches(pkg:String)=pkg==ctx.packageName
            override fun windowId()=1
            override fun visiblePackages()=setOf(pkg)
            override fun rotation()=0
            override fun lastEventMs()=0L
            override fun lastStructuralMs()=0L
            override fun touchEpoch()=0L
            override fun displaySizeDp()=Point(400.0,800.0)
            override suspend fun snapshot():ScreenSnapshot {
                val nodes=mutableListOf<ScreenItem>()
                inst.runOnMainSync {
                    fields.forEachIndexed { i,edit ->
                        val role=if(i==0) "title" else "body"
                        nodes.add(ScreenItem(edit.text.toString(),20.0,100.0+i*140,370.0,155.0+i*140,
                            app=pkg,windowId=1,editable=true,focused=i==focused,ref=edit,resourceId="$pkg:id/$role"))
                    }
                }
                return ScreenSnapshot(400.0,800.0,nodes,pkg)
            }
            override suspend fun requestFocus(item:ScreenItem):Boolean {
                focused=fields.indexOf(item.ref)
                return focused>=0
            }
            override suspend fun tap(x:Double,y:Double,kind:TapKind,target:ScreenItem?):String?=error("unexpected tap")
            override fun matchesFocus(item:ScreenItem,field:TextField)=item.ref===field.ref
            override suspend fun focusedField():TextField {
                var value=""
                inst.runOnMainSync { value=fields[focused].text.toString() }
                return TextField(value,value.length,value.length,ref=fields[focused])
            }
            override suspend fun reread(field:TextField)=focusedField()
            override suspend fun setText(field:TextField,value:String,caret:Int):Boolean {
                check(field.ref===fields[focused])
                inst.runOnMainSync { fields[focused].setText(value);fields[focused].setSelection(caret) }
                writes++
                return true
            }
            override suspend fun paste(field:TextField,text:String,replaceAll:Boolean)=false
            override suspend fun imeCommit(field:TextField,text:String,replaceAll:Boolean)=false
            override suspend fun enter(field:TextField):String?=error("unexpected submit")
        }
        val d=PhoneDispatcher(phone,AndroidClock)
        val args=buildJsonObject {
            put("operation_id","local-multi")
            put("plan",buildJsonArray {
                add(buildJsonObject { put("mode","static") })
                for((label,value) in listOf("note title" to "影片","note body" to body))
                    add(buildJsonObject { put("action","fill");put("label",label);put("text",value) })
            }.toString())
        }
        val r=d.handle("phone.run",args)
        check(r["payload"]?.jsonObject?.get("plan_verified")==JsonPrimitive(true)) { "form: ${r["error"]}" }
        d.handle("phone.run",args)
        check(writes==2)
        inst.runOnMainSync { check(fields[0].text.toString()=="影片" && fields[1].text.toString()==body) }
        inst.sendStatus(2,android.os.Bundle().apply { putString("fields","title + 408 chars verified, no duplicate writes") })
    }

    @Test fun rotatingSearch() = runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val base=AccessibilityPhone(ctx)
        val pkg=ctx.packageName
        val bar=ScreenItem("",50.0,40.0,350.0,90.0,app=pkg,windowId=1,clickable=true,resourceId="$pkg:id/searchBar")
        var word="example A"
        var overlay=false
        var taps=0
        val phone=object:PhoneActions by base {
            override val taskAdvice=TaskAdvice().apply { goal("搜索歌曲",null) }
            override val speed=ActionSpeed.BALANCED
            override val strictFreshness=false
            override fun readiness()=base.readiness().copy(accessibility=true)
            override fun activePackage()=pkg
            override fun foregroundMatches(pkg:String)=pkg==ctx.packageName
            override fun windowId()=1
            override fun visiblePackages()=setOf(pkg)
            override fun rotation()=0
            override fun lastEventMs()=0L
            override fun lastStructuralMs()=0L
            override fun touchEpoch()=0L
            override fun displaySizeDp()=Point(400.0,800.0)
            override suspend fun snapshot():ScreenSnapshot {
                val hint=bar.copy(resourceId="$pkg:id/searchHintText",text=word,clickable=false)
                val items=listOf(bar,hint,bar.copy(resourceId="body",text="Home",top=400.0,bottom=450.0))
                return ScreenSnapshot(400.0,800.0,if(overlay) items+bar.copy(resourceId="cover") else items,pkg)
            }
            override suspend fun tap(x:Double,y:Double,kind:TapKind,target:ScreenItem?):String {
                check(x==200.0 && y==65.0 && target?.resourceId==bar.resourceId)
                taps++
                return "fixture"
            }
        }
        val d=PhoneDispatcher(phone,AndroidClock)
        suspend fun read()=d.handle("phone.screen",buildJsonObject{put("compact",true)})
            .getValue("payload").jsonObject.getValue("observation_id").jsonPrimitive.content
        suspend fun tap(id:String)=d.handle("phone.tap",buildJsonObject {
            put("operation_id","fixture-$taps");put("observation_id",id);put("x",200);put("y",65)
        })
        val first=read()
        word="example B"
        val hit=tap(first)
        check(taps==1) { "search rematch: ${hit["error"]}" }
        val next=read()
        overlay=true
        val blocked=tap(next)
        check(taps==1 && blocked["ok"]==JsonPrimitive(false))
        InstrumentationRegistry.getInstrumentation().sendStatus(2,android.os.Bundle().apply {
            putString("search","rotating hint rematched, overlapping button rejected")
        })
    }

    @Test fun localFlow() = runBlocking {
        val inst=InstrumentationRegistry.getInstrumentation()
        val ctx=inst.targetContext
        val pkg=ctx.packageName
        lateinit var scroll:ScrollView
        lateinit var rows:LinearLayout
        inst.runOnMainSync {
            rows=LinearLayout(ctx).apply {
                orientation=LinearLayout.VERTICAL
                repeat(90) { n -> addView(TextView(ctx).apply { text="Row $n"; height=100 }) }
            }
            scroll=ScrollView(ctx).apply {
                addView(rows)
                measure(View.MeasureSpec.makeMeasureSpec(400,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800,View.MeasureSpec.EXACTLY))
                layout(0,0,400,800)
            }
        }
        var count=0
        val base=AccessibilityPhone(ctx)
        val phone=object:PhoneActions by base {
            override val taskAdvice=TaskAdvice()
            override val speed=ActionSpeed.BALANCED
            override suspend fun moveList(pkg:String,window:Int,path:String,touch:Long,down:Boolean,amount:Float):Boolean {
                check(pkg==ctx.packageName && window==1 && path=="root/0" && touch==0L && down)
                inst.runOnMainSync { scroll.scrollBy(0,400) }
                return true
            }
            override fun readiness()=base.readiness().copy(accessibility=true)
            override fun activePackage()=pkg
            override fun foregroundMatches(pkg:String)=pkg==ctx.packageName
            override fun windowId()=1
            override fun visiblePackages()=setOf(pkg)
            override fun lastEventMs()=0L
            override fun touchEpoch()=0L
            override fun displaySizeDp()=Point(400.0,800.0)
            override suspend fun snapshot():ScreenSnapshot {
                val items=mutableListOf<ScreenItem>()
                inst.runOnMainSync {
                    repeat(rows.childCount) { i ->
                        val node=rows.getChildAt(i) as TextView
                        val y=(node.top-scroll.scrollY).toDouble()
                        if(y in 0.0..700.0) items.add(ScreenItem(node.text.toString(),0.0,y,400.0,y+100,
                            app=pkg,windowId=1,listKey="root/0",row=i))
                    }
                }
                return ScreenSnapshot(400.0,800.0,items,pkg)
            }
            override suspend fun swipe(fromX:Double,fromY:Double,toX:Double,toY:Double,durationMs:Long,fling:Boolean):Boolean {
                val t=SystemClock.uptimeMillis()
                inst.runOnMainSync {
                    val before=scroll.scrollY
                    for (i in 0..10) {
                        val action=when(i) { 0->MotionEvent.ACTION_DOWN;10->MotionEvent.ACTION_UP;else->MotionEvent.ACTION_MOVE }
                        val y=(fromY+(toY-fromY)*i/10).toFloat()
                        val event=MotionEvent.obtain(t,t+i*durationMs/10,action,fromX.toFloat(),y,0)
                        try { scroll.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    check(scroll.scrollY>before)
                    count++
                }
                return true
            }
        }
        val d=PhoneDispatcher(phone,AndroidClock)
        val result=d.handle("phone.run",buildJsonObject { put("plan","ADVPILOT 1; SEE Row 1; SEE Row 2; END") })
        check(result["payload"]?.jsonObject?.get("plan_verified")==JsonPrimitive(true)) { "plan: ${result["error"]}" }
        val list=d.handle("phone.read_list",buildJsonObject {
            put("package",pkg);put("container","root/0");put("max_items",12);put("max_scrolls",2)
            put("operation_id","offline-collection")
        })
        val body=list["payload"]?.jsonObject
        check(list["ok"]==JsonPrimitive(true)) { "read_list: ${list["error"]}" }
        val cards=body!!.getValue("cards").jsonArray
        check(cards.size==12 && cards.map { it.jsonObject["item_key"] }.distinct().size==12)
        check(body["scrolls"]==JsonPrimitive(1))
        check(cards.map { it.jsonObject.getValue("title").jsonPrimitive.content }==(0..11).map { "Row $it" })
        repeat(4) { i ->
            val params=buildJsonObject { put("direction","down");put("operation_id","slide-$i") }
            check(d.handle("phone.swipe",params)["ok"]==JsonPrimitive(true))
        }
        check(count==4)
        inst.sendStatus(2,android.os.Bundle().apply { putString("audit","phone.run verified; phone.read_list 12/12 unique across two pages; Android ScrollView advanced 4/4") })
        Unit
    }
}
