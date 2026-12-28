package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.*
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class Version149Test {
    private val clock = FakeClock()
    private val fake = FakePhone(clock).apply { pkg = "com.android.settings" }
    private val diag = InputDiagnostics()
    private var reads = 0
    private var touch = 0L
    private val device = object : PhoneActions by fake {
        override val diagnostics = diag
        override fun touchEpoch() = touch
        override suspend fun snapshot(): ScreenSnapshot {
            reads++
            return fake.snapshot()
        }
    }
    private fun show(vararg labels: String) {
        fake.items = labels.mapIndexed { i, text ->
            ScreenItem(text, 5.0, i * 50.0, 90.0, i * 50.0 + 30, app=fake.pkg, windowId=1)
        }.toMutableList()
    }
    private fun params(steps: String, id: String, prior: String? = null) = buildJsonObject {
        put("plan","ADVPILOT 1; $steps; END")
        put("operation_id",id)
        if (prior != null) put("resume_from",prior)
    }
    @Test fun sectionRequiresEvidenceAndNeverAuthorizesTap() = runTest {
        val d = PhoneDispatcher(device, clock)
        show("声音与振动","音量调节","媒体","铃声")
        assertEquals(JsonPrimitive(true),d.handle("phone.run",params("SEE 媒体音量","a"))["ok"])
        assertEquals("media_section",diag.snapshot()["semantic_rule"])
        assertEquals(JsonPrimitive(true),d.handle("phone.run",params("SEE Media volume","b"))["ok"])
        assertEquals("true",diag.snapshot()["experience_hit"])
        assertEquals(JsonPrimitive(false),d.handle("phone.run",params("SEE 媒体音量; TAP 铃声","c"))["ok"])
        assertTrue(fake.taps.isEmpty())
        show("声音与振动","音量调节","闹钟")
        val start = clock.now
        val failed = d.handle("phone.run",params("SEE 媒体音量","d"))
        assertEquals(JsonPrimitive(false),failed["ok"])
        assertTrue(clock.now - start in 650..1800)
        assertTrue("音量调节" in failed["payload"]!!.jsonObject["recovery"].toString())
    }

    @Test fun transitionEventsDoNotSpendRecoveryAttempts() = runTest {
        show("声音与振动","音量调节","媒体")
        val noisy = object : PhoneActions by device {
            override suspend fun snapshot(): ScreenSnapshot {
                if (reads < 6) fake.lastEvent = clock.now
                return device.snapshot()
            }
        }
        val d = PhoneDispatcher(noisy,clock)
        assertEquals(JsonPrimitive(true),d.handle("phone.run",params("SEE 媒体音量","transition"))["ok"])
        assertEquals("1",diag.snapshot()["recovery_attempts"])
    }

    @Test fun reuseAndEventInvalidation() = runTest {
        show("显示与亮度","亮度","深色模式")
        val plan = PlanText.parse("ADVPILOT 1; SEE 亮度; SEE 深色模式; SEE 显示与亮度; END")
        assertEquals(RunReport.Outcome.VERIFIED, PlanExecutor(device,clock).run(plan,clock.now+10000).outcome)
        assertEquals(1,reads)
        reads = 0
        val changed = PlanExecutor(device,clock,onStep = { index,_ -> if (index==2) fake.lastEvent++ })
        assertEquals(RunReport.Outcome.VERIFIED,changed.run(plan,clock.now+10000).outcome)
        assertEquals(2,reads)
    }

    @Test fun onlyIdenticalReadTailResumes() = runTest {
        show("A")
        val d = PhoneDispatcher(device,clock)
        assertEquals(JsonPrimitive(false), d.handle("phone.run",params("SEE A; SEE B","a"))["ok"])
        show("B")
        assertEquals(JsonPrimitive(false),d.handle("phone.run",params("TAP B; SEE B","b","a"))["ok"])
        assertEquals(JsonPrimitive(false),d.handle("phone.run",params("SEE C","c","a"))["ok"])
        assertEquals(JsonPrimitive(true),d.handle("phone.run",params("SEE B","d","a"))["ok"])
        touch++
        assertEquals(JsonPrimitive(false),d.handle("phone.run",params("SEE B","e","a"))["ok"])
        assertTrue(fake.taps.isEmpty())
    }

    @Test fun noSemanticMatchForPopupOrForeignApp() = runTest {
        show("显示与亮度","亮度","暗色模式")
        val s = fake.snapshot()
        val target = listOf("深色模式")
        assertEquals("panel_alias",SemanticPage(s,1).resolve(target))
        assertNull(SemanticPage(s.copy(items=s.items.map { it.copy(dialogPart="title") }),1).resolve(target))
        assertNull(SemanticPage(s.copy(packageName="example"),1).resolve(target))
        assertNull(SemanticPage(s.copy(keyboardVisible=true),1).resolve(target))
        assertNull(SemanticPage(s.copy(items=s.items + s.items.last()),1).resolve(target))
    }

    @Test fun roiEvidenceIsBoundedAndCannotVerify() = runTest {
        var shots = 0
        val visual = object : PhoneActions by device {
            override suspend fun snapshot() = fake.snapshot().copy(visualFallbackSuggested=true, visualRegion="0.1,0.2,0.8,0.6")
            override suspend fun screenshot(request: ShotRequest): Screenshot {
                shots++
                val v = checkNotNull(request.vision)
                assertFalse(v.encode)
                assertEquals("0.1,0.2,0.8,0.6", v.region)
                v.lines = listOf(ScreenItem("A",10.0,10.0,60.0,40.0))
                return Screenshot.Local(720,1520,1)
            }
        }
        var resources = true
        val prep = Preparation({ PrepMode.L2 }, { resources }, {}, { _,_,_ -> })
        val d = PhoneDispatcher(visual,clock,preparation=prep)
        val result = d.handle("phone.run",params("SEE A","r1"))
        assertEquals(JsonPrimitive(false),result["ok"])
        assertEquals(1,shots)
        assertTrue("possible_labels" in result.toString())
        resources = false
        d.handle("phone.run",params("SEE A","r2"))
        assertEquals(1,shots)
    }

    @Test fun joinedSearchAndCounterAreReadOnly() = runTest {
        fake.pkg = "example"
        show("搜索框 · 请输入商家或商品名称","消息 · 10")
        fake.items[0] = fake.items[0].copy(editable=true,hint=true)
        fake.items[1] = fake.items[1].copy(clickable=true)
        val page = SemanticPage(fake.snapshot(),1)
        assertEquals("search_field",page.resolve(listOf("搜索")))
        assertEquals("navigation_segment",page.resolve(listOf("消息")))
        assertNull(page.resolve(listOf("购买")))
    }
}
