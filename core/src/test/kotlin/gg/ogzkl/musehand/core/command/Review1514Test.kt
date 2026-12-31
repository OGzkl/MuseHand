package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.InvocationContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

// Offline regression specifications from 15.14 review. Only FakePhone is used.
class Review1514Test {
    private val clock = FakeClock()
    private val base = FakePhone(clock)
    private val advice = TaskAdvice()
    private val device = object : PhoneActions by base { override val taskAdvice = advice }
    private val bar = ScreenItem("", 63.0, 46.0, 283.0, 80.0, app = base.pkg, windowId = 1, resourceId = "id/search_header", clickable = true)
    private val page = ScreenSnapshot(393.0, 873.0, listOf(bar), base.pkg)
    private val send = ScreenItem("发送", 22.0, 400.0, 72.0, 451.0, app = base.pkg, windowId = 1, clickable = true)
    private val original = page.copy(items = listOf(send), activeWindow = 1)

    private suspend fun checkAfter(after: ScreenSnapshot?): Boolean? {
        val fake = object : PhoneActions by base {
            override suspend fun confirmAction(label: String, packageName: String?, summary: String?) = true
            override suspend fun snapshot() = after
        }
        return ConfirmSnapshot.confirmAndVerify(fake, "发送", original, send) { true }
    }
    @Test fun unchangedIsAllowed() = runBlocking { assertEquals(true, checkAfter(original)) }
    @Test fun incompleteStops() = runBlocking {
        assertFailsWith<InputStopped> { checkAfter(original.copy(incomplete = true)) }
        Unit
    }
    @Test fun unavailableMustAlsoStop() = runBlocking {
        assertFailsWith<InputStopped> { checkAfter(null) }
        Unit
    }

    private suspend fun attemptKey(goal: String, forbidden: Boolean): Int {
        val query = "张三"
        base.field = TextField(query, 2, 2)
        advice.goal(goal, null)
        assertEquals(forbidden, advice.isSubmitForbidden(base.pkg, query))
        val dispatcher = PhoneDispatcher(device, clock, owner = { OwnerPolicy() }, upload = { error("Offline") })
        dispatcher.handle("phone.key", buildJsonObject { put("key", "enter") })
        return base.enterSent
    }
    @Test fun allowedKey() = runBlocking {
        assertEquals(1, attemptKey("搜索张三", false))
    }
    @Test fun noSubmitAppliesToSeparateEnter() = runBlocking {
        assertEquals(0, attemptKey("在搜索框只输入张三，不要提交", true))
    }

    private fun canRecommendAgain(sent: Boolean, trimmed: Boolean, delayMs: Long): Boolean {
        advice.goal("帮我去豆瓣找到死亡诗社电影的介绍放到笔记里", null)
        val hints = PlanHintWindow(clock)
        val ctx = InvocationContext(1L)
        fun suggest(): Boolean {
            val out = mutableMapOf<String, JsonElement>()
            hints.attach(page, out, OwnerPolicy(), device)
            return "plan_hint" in out
        }
        val old = InvocationContext.current.get()
        InvocationContext.current.set(ctx)
        try {
            assertTrue(suggest(), "first recommendation missing")
            if (trimmed) ctx.trimReason = "hints_omitted"
            ctx.finishOnce(JsonObject(emptyMap()), sent, if (sent) "completed_queued" else "not_executed")
        } finally { InvocationContext.current.set(old) }
        clock.now += delayMs
        return suggest()
    }
    @Test fun enqueuedIsSuppressed() = assertFalse(canRecommendAgain(true, false, 1000L))
    @Test fun enqueuedExpires() = assertTrue(canRecommendAgain(true, false, 12001L))
    @Test fun droppedIsEligible() = assertTrue(canRecommendAgain(false, false, 1000L))
    @Test fun trimmedIsEligible() = assertTrue(canRecommendAgain(true, true, 1000L))
}
