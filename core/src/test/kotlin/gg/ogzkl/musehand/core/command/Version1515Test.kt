package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.InvocationContext
import gg.ogzkl.musehand.core.link.LinkResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class Version1515Test {
    private val clock = FakeClock(1_000L)
    private val base = FakePhone(clock)
    private val diag = InputDiagnostics()
    private val advice = TaskAdvice()
    private val device = object : PhoneActions by base {
        override val diagnostics = diag
        override val taskAdvice = advice
    }

    @Test fun noSubmitBlocksTypeTapKeyAndPlanWhileAllowingEntryOpenAndMultilineNewline() = runBlocking {
        base.pkg = "com.taobao.taobao"
        val entryBar = ScreenItem("搜索", 40.0, 50.0, 320.0, 96.0, app = base.pkg, windowId = 1, resourceId = "id/search_header", clickable = true)
        base.items = mutableListOf(entryBar)
        advice.goal("打开淘宝，输入蓝牙耳机，不要提交搜索", null)
        val tripEvents = mutableListOf<Pair<String, String>>()
        val prep = Preparation(
            mode = { PrepMode.AUTO },
            allowed = { true },
            warm = {},
            report = { e, t, _ -> tripEvents += e to t },
        )
        val dispatcher = PhoneDispatcher(device, clock, preparation = prep)

        // Step 1: tapping search entry header BEFORE an editor exists is allowed (opens search editor).
        val openRes = dispatcher.handle("phone.tap", buildJsonObject { put("label", "搜索") })
        assertEquals(JsonPrimitive(true), openRes["ok"])
        assertEquals(1, base.taps.size)

        // Step 2: search editor appears and receives text; tapping "搜索" submit button is now BLOCKED!
        val editor = ScreenItem("蓝牙耳机", 40.0, 50.0, 260.0, 96.0, app = base.pkg, windowId = 1, editable = true, focused = true, resourceId = "id/search_input", ref = "ed")
        val searchBtn = ScreenItem("搜索", 270.0, 50.0, 350.0, 96.0, app = base.pkg, windowId = 1, clickable = true, resourceId = "id/btn_search")
        base.items = mutableListOf(editor, searchBtn)
        base.field = TextField("蓝牙耳机", 4, 4, ref = "ed", resourceId = "id/search_input", imeActionLabel = "搜索")
        advice.filledQuery(base.pkg, "蓝牙耳机", 1, clock.now, "id/search_input")

        val tapBlocked = dispatcher.handle("phone.tap", buildJsonObject { put("label", "搜索") })
        assertEquals(JsonPrimitive(false), tapBlocked["ok"])
        assertEquals(1, base.taps.size)
        assertEquals("submit_forbidden_by_user", diag.snapshot()["local_stop"])
        assertEquals(RolloutStage.OFF, prep.stageFor("plan_advice"))
        assertTrue(tripEvents.any { it.first == "safety_trip" && "plan_advice:wrong_submit" in it.second })
        prep.resetTrips()
        assertEquals(RolloutStage.ENABLED, prep.stageFor("plan_advice"))
        prep.cancel()

        // Step 3: separate phone.key("enter") and phone.run(TAP 搜索 / ENTER) are ALL blocked.
        val keyBlocked = dispatcher.handle("phone.key", buildJsonObject { put("key", "enter") })
        assertEquals(JsonPrimitive(false), keyBlocked["ok"])
        assertEquals(0, base.enterSent)

        val planTapBlocked = dispatcher.handle("phone.run", buildJsonObject {
            put("plan", """[{"action":"tap","label":"搜索"}]""")
            put("operation_id", "op-plan-tap")
        })
        assertEquals(JsonPrimitive(false), planTapBlocked["ok"])
        assertEquals(1, base.taps.size)

        val planEnterBlocked = dispatcher.handle("phone.run", buildJsonObject {
            put("plan", """[{"action":"enter"}]""")
            put("operation_id", "op-plan-enter")
        })
        assertEquals(JsonPrimitive(false), planEnterBlocked["ok"])
        assertEquals(0, base.enterSent)

        // Step 4: continuing ("继续" or query pivot) keeps prohibition; switching to multiline note editor allows newline!
        advice.goal("继续", null, continuing = true)
        assertTrue(advice.isSubmitForbidden(base.pkg, "蓝牙耳机"))
        advice.goal("改成有线耳机", null, continuing = true)
        assertTrue(advice.isSubmitForbidden(base.pkg, "有线耳机"))

        base.pkg = "com.miui.notes"
        base.field = TextField("第一行", 3, 3, multiLine = true, resourceId = "id/note_body")
        val newlineRes = dispatcher.handle("phone.key", buildJsonObject { put("key", "enter") })
        assertEquals(JsonPrimitive(true), newlineRes["ok"])
        assertEquals(1, base.enterSent)

        // Step 5: explicit user revocation lifts prohibition and allows Enter!
        base.pkg = "com.taobao.taobao"
        base.field = TextField("有线耳机", 4, 4, ref = "ed", resourceId = "id/search_input", imeActionLabel = "搜索")
        advice.goal("可以提交了", null, continuing = true)
        assertFalse(advice.isSubmitForbidden(base.pkg, "有线耳机"))
        val allowedAfterRevoke = dispatcher.handle("phone.key", buildJsonObject { put("key", "enter") })
        assertEquals(JsonPrimitive(true), allowedAfterRevoke["ok"])
        assertEquals(2, base.enterSent)
    }

    @Test fun confirmSnapshotCatchesMovedAmbiguousFocusWindowAndReportsCategoriesOnly() = runBlocking {
        val pkg = "com.bank.demo"
        val btn = ScreenItem("发送", 100.0, 680.0, 260.0, 740.0, app = pkg, windowId = 3, clickable = true, resourceId = "id/btn_send")
        val recipient = ScreenItem("收件人：张三", 20.0, 140.0, 300.0, 180.0, app = pkg, windowId = 3, resourceId = "id/recipient")
        val amount = ScreenItem("实付金额 ¥88.00", 20.0, 200.0, 300.0, 240.0, app = pkg, windowId = 3, resourceId = "id/amount")
        val body = ScreenItem("原始正文内容", 20.0, 260.0, 320.0, 340.0, app = pkg, windowId = 3, editable = true, focused = true, resourceId = "id/body")
        val timer = ScreenItem("剩余 05:00", 20.0, 360.0, 200.0, 390.0, app = pkg, windowId = 3)
        val snap = ScreenSnapshot(360.0, 800.0, listOf(recipient, amount, body, timer, btn), pkg, activeWindow = 3)
        val before = ConfirmSnapshot.extract(snap, btn, 3)

        // Benign countdown tick -> OK.
        assertTrue(ConfirmSnapshot.verifyDetailed(before, snap.copy(items = listOf(recipient, amount, body, timer.copy(text = "剩余 04:59"), btn)), 3).ok)

        // Same button moved significantly -> target_moved.
        assertEquals("target_moved", ConfirmSnapshot.verifyUnchanged(before, snap.copy(items = listOf(recipient, amount, body, timer, btn.copy(top = 200.0, bottom = 260.0))), 3))

        // Duplicate same-name button -> target_ambiguous.
        val dup = btn.copy(left = 10.0, right = 90.0)
        assertEquals("target_ambiguous", ConfirmSnapshot.verifyUnchanged(before, snap.copy(items = listOf(recipient, amount, body, timer, btn, dup)), 3))

        // Window switched -> window_changed.
        assertEquals("window_changed", ConfirmSnapshot.verifyUnchanged(before, snap.copy(activeWindow = 4), 4))

        // Focus shifted to another input -> focus_changed.
        val shiftedFocus = listOf(
            recipient.copy(editable = true, focused = true),
            amount,
            body.copy(focused = false),
            timer,
            btn,
        )
        assertEquals("focus_changed", ConfirmSnapshot.verifyUnchanged(before, snap.copy(items = shiftedFocus), 3))

        // Amount & recipient changed -> reports ONLY category names, NEVER raw values in diagnostics!
        val mutated = snap.copy(items = listOf(
            recipient.copy(text = "收件人：秘密收件人李四"),
            amount.copy(text = "实付金额 ¥9999.00"),
            body, timer, btn,
        ))
        val fake = object : PhoneActions by base {
            override val diagnostics = diag
            override fun activePackage() = pkg
            override fun windowId() = 3
            override suspend fun confirmAction(label: String, packageName: String?, summary: String?) = true
            override suspend fun snapshot() = mutated
        }
        assertFailsWith<InputStopped> { ConfirmSnapshot.confirmAndVerify(fake, "发送", snap, btn) { true } }
        assertEquals("business_content_changed", diag.snapshot()["confirm_reverify"])
        val cats = diag.snapshot()["confirm_changed_categories"].orEmpty()
        assertTrue("amount" in cats && "recipient" in cats, "expected categories, got: $cats")
        assertFalse(diag.snapshot().values.any { "9999" in it || "秘密收件人" in it })
    }

    @Test fun declinedYellowActionDoesNotRepromptOrAllowEnterBypassUntilNewGoal() = runBlocking {
        base.pkg = "com.chat.app"
        val sendBtn = ScreenItem("发送", 220.0, 700.0, 340.0, 750.0, app = base.pkg, windowId = 1, clickable = true, ref = "s")
        base.items = mutableListOf(sendBtn)
        base.field = TextField("你好", 2, 2, ref = "msg")
        var prompts = 0
        var approve = false
        val phone = object : PhoneActions by base {
            override val diagnostics = diag
            override val taskAdvice = advice
            override suspend fun confirmAction(label: String, packageName: String?, summary: String?): Boolean {
                prompts++
                return approve
            }
        }
        advice.goal("给张三发一条你好", null)
        val dispatcher = PhoneDispatcher(phone, clock)

        // First attempt: owner declines.
        val first = dispatcher.handle("phone.tap", buildJsonObject { put("label", "发送") })
        assertEquals(JsonPrimitive(false), first["ok"])
        assertEquals(1, prompts)
        assertEquals(0, base.taps.size)

        // Second attempt in same goal: MUST NOT re-prompt!
        val second = dispatcher.handle("phone.tap", buildJsonObject { put("label", "发送") })
        assertEquals(JsonPrimitive(false), second["ok"])
        assertEquals(1, prompts)
        assertEquals(JsonPrimitive(true), second["payload"]?.jsonObject?.get("already_declined"))

        // Shortcut Enter bypass in same goal: MUST be blocked!
        val bypass = dispatcher.handle("phone.key", buildJsonObject { put("key", "enter") })
        assertEquals(JsonPrimitive(false), bypass["ok"])
        assertEquals(0, base.enterSent)

        // Explicit new goal clears decline and prompts fresh.
        approve = true
        advice.goal("确认发送给张三", null)
        val third = dispatcher.handle("phone.tap", buildJsonObject { put("label", "发送") })
        assertEquals(JsonPrimitive(true), third["ok"])
        assertEquals(2, prompts)
        assertEquals(1, base.taps.size)
    }

    @Test fun adviceCooldownSupportsABAOutOfOrderSubmitFlagAndPayloadStrip() {
        val bar1 = ScreenItem("", 63.0, 46.0, 283.0, 80.0, app = base.pkg, windowId = 1, resourceId = "id/search_header", clickable = true)
        val page1 = ScreenSnapshot(393.0, 873.0, listOf(bar1), base.pkg, activeWindow = 1)
        val bar2 = bar1.copy(windowId = 2)
        val page2 = ScreenSnapshot(393.0, 873.0, listOf(bar2), base.pkg, activeWindow = 2)
        val hints = PlanHintWindow(clock)

        fun runAttach(page: ScreenSnapshot, ctx: InvocationContext): MutableMap<String, JsonElement> {
            val out = mutableMapOf<String, JsonElement>()
            val old = InvocationContext.current.get()
            InvocationContext.current.set(ctx)
            try { hints.attach(page, out, OwnerPolicy(), device) } finally { InvocationContext.current.set(old) }
            return out
        }

        // 1) Payload stripped in final reply -> does NOT consume cooldown.
        advice.goal("帮我去豆瓣找到死亡诗社电影的介绍放到笔记里", null)
        val ctxStrip = InvocationContext(10L)
        val outStrip = runAttach(page1, ctxStrip)
        assertTrue("plan_hint" in outStrip)
        ctxStrip.finishOnce(LinkResult.ok(buildJsonObject { put("texts", "stripped") }), true, "completed_queued")
        clock.now += 500L
        val ctxAfterStrip = InvocationContext(11L)
        val outAfterStrip = runAttach(page1, ctxAfterStrip)
        assertTrue("plan_hint" in outAfterStrip, "stripped reply must not consume cooldown")
        ctxAfterStrip.finishOnce(LinkResult.ok(JsonObject(outAfterStrip)), true, "completed_queued")

        // 2) A -> B -> A: emitting B (window 2) must NOT erase A's (window 1) active 12s cooldown!
        clock.now += 500L
        base.windowValue = 2
        val ctxB = InvocationContext(12L)
        val outB = runAttach(page2, ctxB)
        assertTrue("plan_hint" in outB)
        ctxB.finishOnce(LinkResult.ok(JsonObject(outB)), true, "completed_queued")

        clock.now += 500L
        base.windowValue = 1
        val ctxA2 = InvocationContext(13L)
        val outA2 = runAttach(page1, ctxA2)
        assertFalse("plan_hint" in outA2, "A must remain in cooldown after B")

        // 3) Out-of-order late callback after reset/new goal must NOT pollute new task!
        val ctxOld = InvocationContext(14L)
        clock.now += 13_000L
        val outOld = runAttach(page1, ctxOld)
        assertTrue("plan_hint" in outOld)
        advice.goal("帮我去豆瓣找到楚门的世界电影的介绍放到笔记里", null)
        ctxOld.finishOnce(LinkResult.ok(JsonObject(outOld)), true, "completed_queued")
        val ctxNew = InvocationContext(15L)
        val outNew = runAttach(page1, ctxNew)
        assertTrue("plan_hint" in outNew, "stale callback must not suppress new goal")

        // 4) Same query with different submit flag produces distinct AdviceSignature and search_hint eligibility.
        assertNotEquals(
            AdviceSignature.typed("蓝牙耳机", "search box", enter = false),
            AdviceSignature.typed("蓝牙耳机", "search box", enter = true),
        )
        advice.goal("在搜索框只输入蓝牙耳机，不要提交", null)
        val ctxFill = InvocationContext(16L)
        val outFill = runAttach(page1, ctxFill)
        assertEquals(JsonPrimitive(false), outFill["search_hint"]?.jsonObject?.get("enter"))
        ctxFill.finishOnce(LinkResult.ok(JsonObject(outFill)), true, "completed_queued")

        advice.goal("可以提交了", null, continuing = true)
        clock.now += 500L
        val ctxSubmit = InvocationContext(17L)
        val outSubmit = runAttach(page1, ctxSubmit)
        assertTrue("plan_hint" in outSubmit || outSubmit["search_hint"]?.jsonObject?.get("enter") == JsonPrimitive(true))
    }

    @Test fun adviceCostsIgnoresDroppedOffersAndSeparatesUnmatchedFromFailed() {
        val costs = AdviceCosts()
        val d = InputDiagnostics()
        d.mark("plan_param_digest", "tok")
        d.mark("fill_readback_ms", 100)
        // Dropped offer must NOT record a sample!
        repeat(6) { i ->
            costs.issued("plan_hint", "tok", offerId = i + 1L, pendingDelivery = true)
            costs.completed("phone.screen", i * 1000L, i * 1000L + 10, "app", d, true)
            costs.confirmOffer(i + 1L, delivered = false)
            costs.completed("phone.run", i * 1000L + 200, i * 1000L + 400, "app", d, true)
        }
        assertNull(costs.estimate("app", "plan_hint"))

        // Delivered offer followed by unmatched command marks "unmatched", NOT failure.
        val dUnmatched = InputDiagnostics().apply { mark("plan_param_digest", "other") }
        costs.issued("plan_hint", "tok", offerId = 99L, pendingDelivery = true)
        costs.completed("phone.screen", 10_000L, 10_010L, "app", d, true)
        costs.confirmOffer(99L, delivered = true)
        costs.completed("phone.run", 10_200L, 10_400L, "app", dUnmatched, true)
        assertEquals("unmatched", dUnmatched.snapshot()["advice_cost_outcome"])
        assertNull(costs.estimate("app", "plan_hint"))
    }

    @Test fun collectionHintDeferredCooldownDoesNotConsumeOnDropOrTrim() {
        base.pkg = "com.hongguo.app"
        val items = listOf(
            ScreenItem("第1名 热门漫剧一", 10.0, 120.0, 350.0, 220.0, app = base.pkg, windowId = 1, listKey = "root/0", row = 0),
            ScreenItem("第2名 热门漫剧二", 10.0, 240.0, 350.0, 340.0, app = base.pkg, windowId = 1, listKey = "root/0", row = 1),
            ScreenItem("第3名 热门漫剧三", 10.0, 360.0, 350.0, 460.0, app = base.pkg, windowId = 1, listKey = "root/0", row = 2),
        )
        val snap = ScreenSnapshot(393.0, 873.0, items, base.pkg, activeWindow = 1)
        val hints = PlanHintWindow(clock)
        advice.goal("收集热门榜前10名漫剧", 10)
        advice.begin("phone.screen", diag)

        fun tryCollect(sent: Boolean, trim: Boolean): Boolean {
            val ctx = InvocationContext(clock.now)
            val out = mutableMapOf<String, JsonElement>()
            val old = InvocationContext.current.get()
            InvocationContext.current.set(ctx)
            try {
                hints.attach(snap, out, OwnerPolicy(), device)
                if (trim) ctx.trimReason = "hints_omitted"
                ctx.finishOnce(JsonObject(emptyMap()), sent, if (sent) "completed_queued" else "not_executed")
            } finally { InvocationContext.current.set(old) }
            return "collection_hint" in out
        }

        // Dropped -> still eligible 1s later.
        assertTrue(tryCollect(sent = false, trim = false))
        clock.now += 1_000L
        // Trimmed -> still eligible 1s later.
        assertTrue(tryCollect(sent = true, trim = true))
        clock.now += 1_000L
        // Enqueued -> suppressed 1s later, eligible after 12s.
        assertTrue(tryCollect(sent = true, trim = false))
        clock.now += 1_000L
        assertFalse(tryCollect(sent = true, trim = false))
        clock.now += 12_001L
        assertTrue(tryCollect(sent = true, trim = false))
    }
}
