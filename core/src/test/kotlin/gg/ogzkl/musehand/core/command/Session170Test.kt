package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class Session170Test {
    @Test fun userObjectIsNotTheDestination() {
        for (title in listOf("入殓师","楚门的世界","小兵张嘎")) {
            val a = BatchAdvice()
            a.goal("帮我去豆瓣找到" + title + "这部电影的简介拷贝到笔记里")
            assertEquals(title,a.currentQuery())
        }
        val a = BatchAdvice()
        a.goal("搜索《简介》这本书")
        assertEquals("简介",a.currentQuery())
        a.goal("帮我搜索楚门的世界和入殓师的简介")
        assertNull(a.currentQuery())
    }
    @Test fun eventStormAndExactReadback() = runTest {
        for ((n,delay) in listOf(425 to 200L,478 to 500L,496 to 900L)) {
            val clock = FakeClock()
            val start = clock.now
            val field = TextField("",0,0)
            val text = "甲".repeat(n-2) + "\n乙"
            var writes = 0
            val phone = object: PhoneActions by FakePhone(clock) {
                override suspend fun imeCommit(field:TextField,text:String,replaceAll:Boolean):Boolean { writes++; return true }
                override suspend fun awaitChange(clock:Clock,after:Long,timeoutMs:Long) { clock.sleep(minOf(timeoutMs,20L)) }
                override suspend fun reread(field:TextField) = if (clock.now-start>=delay) field.copy(text=text) else field
            }
            assertTrue(TextTyper(phone,clock).type(field,text,listOf(TypeMethod.IME),false).committed)
            assertEquals(1,writes)
            fun checkValue(s:String) = TextInsert.committed(TypeMethod.IME,TextInsert.apply(field,text,false),text,field.copy(text=s),field,false,false)
            assertTrue(checkValue(text.replace("\n","\r\n")))
            for (bad in listOf(text+text,"前缀"+text,text.dropLast(1))) assertFalse(checkValue(bad))
        }
    }
    @Test fun contentVersusPlaceholder() {
        fun item(t:String,y:Double) = ScreenItem(t,0.0,y,320.0,y+44)
        val s = ScreenSnapshot(360.0,800.0,listOf(item("7.135.1",55.0)),"app")
        assertTrue(ContentReadiness.pending(s,true))
        assertTrue(ContentReadiness.pending(s.copy(items=emptyList()),false))
        val text = "甲".repeat(425)
        val items = ScreenItems.arrange(listOf(item("简介",55.0),item(text,110.0)),360.0,800.0, diagnostics=InputDiagnostics().apply { mark("body_requested",true) })
        assertEquals(text,items.last().text)
        assertFalse(ContentReadiness.pending(s.copy(items=items),false))
    }
    @Test fun tailGuard() {
        val s = VoiceTurnSubscriptionPolicy.State(0,93049,89049,87216,2,false,false,true,SubscriptionNeed.PENDING_EVIDENCE)
        assertTrue(VoiceTurnSubscriptionPolicy.evaluate(s) is VoiceTurnSubscriptionPolicy.Action.Wait)
        assertTrue(VoiceTurnSubscriptionPolicy.evaluate(s.copy(finalObservation=true)) is VoiceTurnSubscriptionPolicy.Action.Stop)
        assertTrue(VoiceTurnSubscriptionPolicy.evaluate(s.copy(finalObservation=true,busy=true)) is VoiceTurnSubscriptionPolicy.Action.Wait)
    }

    @Test fun authorizedBodyAndRanges() {
        val d = InputDiagnostics()
        val goal = GoalEvidence()
        val sentence = "帮我去豆瓣找到楚门的世界这部电影的简介拷贝到笔记里"
        goal.capture(sentence,"楚门的世界")
        goal.publish(d,true) { RolloutStage.ENABLED }
        for ((k,v) in mapOf("source" to "豆瓣","query" to "楚门的世界","type" to "电影","content" to "简介","action" to "拷贝","destination" to "笔记")) {
            val (a,b) = d.snapshot().getValue("goal_$k").split('_').map(String::toInt)
            assertEquals(v,sentence.substring(a,b))
        }
        val title = ScreenItem("简介",0.0,40.0,340.0,80.0)
        fun body(s:String) = title.copy(text=s,top=90.0,bottom=320.0)
        val text = "长".repeat(425)
        fun keep(s:String, d:InputDiagnostics?) = ScreenItems.arrange(listOf(title,body(s)),360.0,800.0,diagnostics=d).last().text
        assertEquals(text,keep(text,d))
        assertNotEquals(text,keep(text,null))
        assertTrue(keep(text+"验证码",d).length < text.length)
        goal.publish(d,true) { RolloutStage.SHADOW_COMPARE }
        assertNotEquals(text,keep(text,d))
        val a = BatchAdvice()
        a.goal("搜索《电影一》和《电影二》的简介")
        assertNull(a.currentQuery())
    }

    @Test fun scopeContentAndCandidateAreIndependent() {
        val pkg = "com.miui.notes"
        fun cell(text:String,row:Int) = ScreenItem(text,0.0,40.0,340.0,90.0,app=pkg,listKey="notes",row=row)
        val search = cell("搜索",0).copy(editable=true,hint=true,listKey=null,row=null)
        fun snap(vararg cells:ScreenItem) = ScreenSnapshot(360.0,800.0,listOf(search)+cells,pkg)
        val n = NotePersistence()
        val d = InputDiagnostics()
        n.observePreEditList(snap(cell("旧记录",1)))
        n.recordDraft(pkg,"新记录",10,true)
        n.recordDraft(pkg,"甲\n甲",11)
        fun checkBody(text:String,row:Int) = n.verifyScreen(snap(cell("新记录",1),cell(text,row)),15,d)
        assertEquals(NotePersistence.Stage.DRAFT_EDITED,checkBody("甲",1))
        assertEquals("true",d.snapshot()["note_candidate_visible"])
        assertEquals(NotePersistence.Stage.DRAFT_EDITED,checkBody("甲\n甲",2))
        assertEquals(NotePersistence.Stage.DRAFT_EDITED,checkBody("甲 甲",1))
        d.mark("stage_note_evidence","SHADOW_COMPARE")
        assertEquals(NotePersistence.Stage.DRAFT_EDITED,checkBody("甲\n甲",1))
        d.mark("stage_note_evidence","ENABLED")
        assertEquals(NotePersistence.Stage.PERSISTED,checkBody("甲\n甲",1))
    }

    @Test fun acceptedPartialIsNeverReplayed() = runTest {
        val clock = FakeClock()
        val f = TextField("a😀b",1,3)
        val phone = FakePhone(clock)
        phone.field = f
        var writes = 0
        phone.transform = { writes++; it.dropLast(1) }
        val result = TextTyper(phone,clock).type(f,"正文",listOf(TypeMethod.SET_TEXT,TypeMethod.PASTE),false)
        assertFalse(result.committed)
        assertEquals("verify",result.stage)
        assertEquals("a正文",phone.field?.text)
        assertEquals(1,writes)
    }
    @Test fun bindingPreservesFirstWarmupButInvalidatesSwitches() {
        val isolation = SessionIsolation()
        assertTrue(SessionIsolation().observeScope("a"))
        assertFalse(isolation.observeScope("a",allowInitialPreview = true))
        assertFalse(isolation.observeScope("a"))
        assertTrue(isolation.observeScope("b"))
        assertTrue(isolation.observeScope("a"))
    }

    @Test fun pendingWriteCannotTransferToAnotherField() = runTest {
        val clock = FakeClock()
        val base = FakePhone(clock)
        val d = InputDiagnostics()
        val phone = object:PhoneActions by base { override val diagnostics = d }
        val node = ScreenItem("",5.0,5.0,300.0,50.0,editable=true,focused=true,
            ref="one",windowId=base.windowId(),app=base.pkg,nodeIdentity="n")
        val page = ScreenSnapshot(360.0,800.0,listOf(node),base.pkg)
        base.field = TextField("甲\n乙",3,3,ref="one")
        val a = TaskAdvice()
        a.pendingWrite.register(node,"甲\n乙",phone,0)
        val token = d.snapshot().getValue("pending_write_id")
        a.pendingWrite.verify(page.copy(items=listOf(node.copy(nodeIdentity="other"))),phone,20,a)
        assertNull(d.snapshot()["resolved_write_id"])
        a.pendingWrite.verify(page,phone,30,a)
        assertEquals(token,d.snapshot()["resolved_write_id"])
        d.reset()
        a.pendingWrite.verify(page,phone,40,a)
        assertNull(d.snapshot()["resolved_write_id"])
        a.pendingWrite.register(node,"甲\n乙",phone,50)
        a.pendingWrite.verify(page,phone,16000,a)
        assertNull(d.snapshot()["resolved_write_id"])
    }

    @Test fun reboundProofCannotWrite() = runTest {
        val clock = FakeClock()
        val phone = FakePhone(clock)
        val readOnly = TextField("existing",0,0,ref="same",readOnlyRebound=true)
        phone.field = readOnly
        val result = TextTyper(phone,clock).type(readOnly,"overwrite",listOf(TypeMethod.SET_TEXT),true)
        assertFalse(result.committed)
        assertEquals("focus",result.stage)
        assertEquals(readOnly,phone.field)
    }

    @Test fun adviceCostsUseMatchedSamplesOnly() {
        val costs = AdviceCosts()
        val d = InputDiagnostics()
        d.mark("plan_param_digest","a")
        d.mark("fill_readback_ms",150)
        repeat(5) { i ->
            costs.issued("batch_hint","a")
            costs.completed("phone.screen",i*1000L,i*1000L+10,"test",d,true)
            assertNull(costs.estimate("test","batch_hint"))
            costs.completed("phone.run",i*1000L+110,i*1000L+410,"test",d,true)
        }
        assertEquals(-50L,costs.estimate("test","batch_hint"))
        assertNull(costs.estimate("other","batch_hint"))
        costs.reset()
        assertNull(costs.estimate("test","batch_hint"))
    }
}
