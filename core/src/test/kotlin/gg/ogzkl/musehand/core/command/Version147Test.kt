package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

class Version147Test {
    @Test fun implicitIconCaptureIsOneShotAndEventBound() = runTest {
        val clock = FakeClock()
        val fake = FakePhone(clock)
        fake.speed = ActionSpeed.BALANCED
        fake.items += ScreenItem("", 10.0, 10.0, 35.0, 35.0, clickable = true, app = fake.pkg, windowId = fake.windowId())
        var shots = 0
        val dispatcher = PhoneDispatcher(object : PhoneActions by fake {
            override suspend fun screenshot(request: ShotRequest): Screenshot {
                shots++
                request.vision!!.apply { width = 720; height = 1520 }
                return Screenshot.Local(720, 1520, 1)
            }
        }, clock)
        suspend fun read() = dispatcher.handle("phone.screen", JsonObject(emptyMap()))
        read()
        read()
        assertEquals(1, shots)
        read()
        assertEquals(2, shots)
        fake.lastEvent++
        read()
        assertEquals(3, shots)
        clock.now += 251
        read()
        assertEquals(4, shots)
    }

    @Test fun joinedLabelSuggestsReadOnly() = runTest {
        val clock = FakeClock()
        val fake = FakePhone(clock)
        fake.show("搜索框 · 请输入商家或商品名称" to (60.0 to 80.0))
        val out = PhoneDispatcher(fake, clock).handle("phone.tap",
            JsonObject(mapOf("label" to kotlinx.serialization.json.JsonPrimitive("搜索框"))))
        assertTrue("next_read" in out.toString() && "dsl" in out.toString())
        assertTrue(fake.taps.isEmpty())
    }

    @Test fun isolateTurns() {
        val metrics = TaskMetrics()
        metrics.submit(1, 1)
        metrics.endTurn(1)
        metrics.begin(50000)
        metrics.finish(50010, true)
        assertEquals(10L, metrics.samples.value.first().elapsedMs)
        metrics.submit(50100, 2)
        metrics.endTurn(1)
        metrics.begin(50130)
        metrics.endTurn(2)
        metrics.finish(50140, true)
        assertEquals(30L, metrics.samples.value.first().firstCommandMs)
    }

    @Test fun keepInvocation() = runTest {
        val log = mutableListOf<Boolean>()
        val ctx = InvocationContext(2, 1) { _, sent -> log.add(sent) }.beforeReply { log.add(!it) }
        ctx(withInvocation(ctx) {
            assertSame(ctx, InvocationContext.current.get())
            JsonObject(emptyMap())
        }, false)
        assertEquals(listOf(true, false), log)
        assertNull(InvocationContext.current.get())
    }

    @Test fun dynamicLabels() {
        assertEquals("搜索框", NavigationRegion.hint("搜索框 · 请输入商家或商品名称"))
        assertNull(NavigationRegion.hint("直接拼成 · 14 · : · 40 · . · 9 · 后结束"))
        assertEquals(PageDynamics.COUNTDOWN, PageDynamics.classify(ScreenSnapshot(100.0, 200.0,
            listOf(ScreenItem("14 · : · 40", 0.0, 0.0, 50.0, 20.0)))))
    }

    @Test fun targetMustStayUniqueAndUnobscured() {
        val clock = FakeClock()
        val fake = FakePhone(clock)
        val device = object : PhoneActions by fake { override val strictFreshness = true }
        val frames = VisualFrame(device, clock, CommandGate()) { OwnerPolicy() }
        val n = ScreenItem("搜索", 10.0, 10.0, 60.0, 40.0, app = fake.pkg, windowId = fake.windowId(), clickable = true, resourceId = "search")
        val other = n.copy(text = "14:23", top = 100.0, bottom = 140.0)
        val old = ScreenSnapshot(200.0, 300.0, listOf(n, other), fake.pkg)
        val now = old.copy(items = listOf(n, other.copy(text = "14:22")))
        fun claim(s: ScreenSnapshot, label: String? = "搜索"): Boolean {
            val id = frames.observe(old)!!
            fake.lastEvent++
            return frames.claim(id, s, label)
        }
        assertTrue(claim(now))
        assertFalse(claim(now, null))
        assertFalse(claim(now.copy(items = now.items + n)))
        assertFalse(claim(now.copy(items = now.items + n.copy(text = "遮挡"))))
        assertFalse(claim(now.copy(keyboardVisible = true)))
        assertFalse(claim(now, "购买"))
    }
}
