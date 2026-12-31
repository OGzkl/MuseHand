// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.DeviceGuide
import gg.ogzkl.musehand.core.link.GadgetTools
import gg.ogzkl.musehand.core.link.LinkResult
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class PerceptionAndAdviceTrackCTest {

    private fun item(
        text: String, y: Double, path: String? = null,
        pkg: String = "com.demo.app", win: Int = 1,
        selected: Boolean = false, checked: Boolean = false,
        editable: Boolean = false, focused: Boolean = false,
        clickable: Boolean = true, ref: Any? = "ref-$text",
        resourceId: String? = null,
    ) = ScreenItem(
        text = text, left = 10.0, top = y, right = 360.0, bottom = y + 40.0,
        editable = editable, focused = focused, checked = checked, selected = selected,
        ref = ref, app = pkg, resourceId = resourceId, windowId = win,
        clickable = clickable, listKey = path,
    )

    @Test
    fun pageTimelineRejects180RotationTouchInputEpochAndIncomplete() {
        val timeline = PageTimeline()
        val snap = ScreenSnapshot(400.0, 800.0, listOf(item("首页", 100.0)), "com.demo.app", activeWindow = 1)
        assertFalse(timeline.record(snap, 1, 0L, rotation = 0, touchEpoch = 1L, inputEpoch = 1L).stable)
        val stable = timeline.record(snap, 1, 150L, rotation = 0, touchEpoch = 1L, inputEpoch = 1L)
        assertTrue(stable.stable)
        assertEquals(1, stable.windowId)
        assertTrue(stable.sampleId > 0L)

        // 180° rotation keeps width/height identical but must break sameWindow.
        val rotated = timeline.record(snap, 1, 300L, rotation = 2, touchEpoch = 1L, inputEpoch = 1L)
        assertEquals("window", rotated.change)
        assertFalse(rotated.stable)

        // touchEpoch / inputEpoch advance must break sameWindow.
        timeline.record(snap, 1, 500L, rotation = 2, touchEpoch = 1L, inputEpoch = 1L)
        assertEquals("window", timeline.record(snap, 1, 700L, rotation = 2, touchEpoch = 2L, inputEpoch = 1L).change)
        assertEquals("window", timeline.record(snap, 1, 900L, rotation = 2, touchEpoch = 2L, inputEpoch = 2L).change)

        // Incomplete or protected content can never be stable.
        assertFalse(timeline.record(snap.copy(incomplete = true), 1, 1100L).stable)
        assertFalse(timeline.record(snap.copy(protectedContent = true), 1, 1300L).stable)
    }

    @Test
    fun observedSnapshotSeparatesReadVerifyAndWriteRoles() = runTest {
        val clock = FakeClock(1000L)
        val base = FakePhone(clock).apply { pkg = "com.demo.app" }
        var curInput = 3L
        val liveSnap = ScreenSnapshot(400.0, 800.0, listOf(item("搜索", 80.0, ref = "live-node")), "com.demo.app", activeWindow = 1)
        val previewSnap = liveSnap.detached()
        var latestObs: ObservedSnapshot? = null
        val phone = object : PhoneActions by base, PageObserver {
            override fun inputEpoch() = curInput
            override suspend fun snapshot() = liveSnap
            override fun preview() = previewSnap
            override fun forget() {}
            override fun completed(command: String, ok: Boolean, attempted: Boolean, needsFollowup: Boolean) {}
            override fun accepts(target: ScreenItem?) = true
            override fun latestObservation() = latestObs
        }

        // Fresh read can read, verify after action, and authorize write within 200ms.
        val fresh = ObservedSnapshot.capture(phone, clock)!!
        assertTrue(fresh.canReuseForRead(phone, 1100L))
        assertTrue(fresh.canAuthorizeWrite(phone, 1100L))
        assertFalse(fresh.canAuthorizeWrite(phone, 1300L)) // exceeds 200ms write freshness
        assertTrue(fresh.canVerifyAction(phone, 1100L, actionInputEpoch = 3L, preActionSampleId = fresh.sampleId - 1, actionAtMs = 900L))
        assertFalse(fresh.canVerifyAction(phone, 1100L, actionInputEpoch = 3L, preActionSampleId = fresh.sampleId, actionAtMs = 900L))
        assertFalse(fresh.canVerifyAction(phone, 1100L, actionInputEpoch = 4L, actionAtMs = 900L))

        // Cached preview inherited from PageObserver must never verify actions or authorize writes.
        latestObs = fresh.copy(snap = previewSnap, sampleId = 777L, pageVersion = 9L, source = SnapshotSource.PREVIEW_CACHE, detached = true)
        val cached = ObservedSnapshot.capture(phone, clock) { phone.preview() }!!
        assertEquals(777L, cached.sampleId)
        assertEquals(9L, cached.pageVersion)
        assertEquals(SnapshotSource.PREVIEW_CACHE, cached.source)
        assertTrue(cached.detached)
        assertTrue(cached.canReuseForRead(phone, 1100L))
        assertFalse(cached.canVerifyAction(phone, 1100L, actionInputEpoch = 3L))
        assertFalse(cached.canAuthorizeWrite(phone, 1100L))
        assertTrue(fresh.isDistinctSampleFrom(cached))

        // Evidence separation: readEvidence strips ref, isLiveWriteTarget requires ref, canVerifyGone rejects risky.
        assertTrue(liveSnap.readEvidence().all { it.ref == null })
        assertTrue(liveSnap.verifyEvidence(phone).isNotEmpty())
        assertTrue(liveSnap.items.single().isLiveWriteTarget("com.demo.app", 1))
        assertFalse(previewSnap.items.single().isLiveWriteTarget("com.demo.app", 1))
        val riskySnap = liveSnap.copy(items = listOf(item("请输入验证码", 80.0)))
        assertFalse(riskySnap.canVerifyGone(phone))
        assertTrue(riskySnap.verifyEvidence(phone).isEmpty())

        // PreparedExpectation excludeActiveInput & PlanLookahead matchForRead / resetPage.
        val activeInput = item("星空", 40.0, editable = true, focused = true)
        val exp = Expectation(text = "星空", gone = null, pkg = null)
        val compiled = PreparedExpectation(exp)
        assertEquals(true, compiled.check(exp, listOf(activeInput), excludeActiveInput = false))
        assertEquals(false, compiled.check(exp, listOf(activeInput), excludeActiveInput = true))
        val ahead = PlanLookahead(Preparation({ PrepMode.L2 }, { true }, {}, { _, _, _ -> }))
        ahead.advance(listOf(Step.Home, Step.See(listOf("搜索"))), 0)
        val readMatches = ahead.matchForRead(fresh, listOf("搜索"))
        assertEquals(1, readMatches.size)
        assertNull(readMatches.single().ref)
        ahead.resetPage()
    }

    @Test
    fun swipePolicyProtectsStagesAndCountsEverySwipe() {
        // Parser handles FORBIDDEN, AMBIGUOUS, REQUIRED, and continuing overrides.
        val p1 = SwipePolicyParser.parse("不要滑动，直接看当前页面")
        assertEquals(SwipeIntent.FORBIDDEN, p1.intent)
        val p2 = SwipePolicyParser.parse("不要滑动，或者再上滑两次")
        assertEquals(SwipeIntent.AMBIGUOUS, p2.intent)
        val p3 = SwipePolicyParser.parse("帮我搜索《星空》然后向下滑3次")
        assertEquals(SwipeIntent.REQUIRED, p3.intent)
        assertEquals(3, p3.requestedCount)
        assertEquals("down", p3.requestedDirection)
        val p4 = SwipePolicyParser.parse("别翻页了，直接停止", prior = p3, continuing = true)
        assertEquals(SwipeIntent.FORBIDDEN, p4.intent)

        // Pre-search stage is NOT killed by SwipeIntent.REQUIRED, while collection stage blocks read_list.
        val clock = FakeClock(2000L)
        val phone = FakePhone(clock).apply { pkg = "com.demo.app" }
        val diag = InputDiagnostics()
        val wrapped = object : PhoneActions by phone { override val diagnostics = diag }
        val advice = TaskAdvice()
        advice.goal("搜索《星空》然后下滑3次并收集前10", 10)
        assertTrue(advice.canPrepareSearch())
        val searchBar = item("", 50.0, resourceId = "id/search_header", clickable = true)
        val searchPage = ScreenSnapshot(393.0, 873.0, listOf(searchBar), phone.pkg, activeWindow = 1)
        assertEquals("entry_ready", advice.searchFeedback(searchPage, wrapped, clock.now))
        val out = mutableMapOf<String, JsonElement>()
        assertTrue(advice.batch(searchPage, "entry_ready", out, wrapped, clock.now))
        assertTrue("search_hint" in out) // shortest single-step type instead of heavy multi-step plan

        // filledQuery records fill-only without marking submitted.
        advice.filledQuery(phone.pkg, "星空", 1, clock.now)
        assertEquals("星空", advice.filledQueryText())

        // Every phone.swipe increments executed_swipes even when content stays identical.
        val listPage = ScreenSnapshot(393.0, 873.0, listOf(
            item("日本", 10.0, selected = true),
            item("高分优先", 20.0, selected = true),
            item("星辰(2003) · 9.5 · A", 200.0, path = "root/1"),
            item("白云(2005) · 9.4 · B", 440.0, path = "root/1"),
        ), phone.pkg, activeWindow = 1)
        repeat(2) {
            out.clear()
            advice.begin("phone.swipe", diag)
            assertEquals(it, advice.swipePolicy().executedCount)
            advice.recordGesture("down", true, diag)
            advice.attach(listPage, out, OwnerPolicy(), wrapped, clock.now + it * 500L)
            assertFalse("collection_hint" in out)
        }
        assertEquals("3", diag.snapshot()["requested_swipes"])
        assertEquals("2", diag.snapshot()["executed_swipes"])
        assertEquals("1", diag.snapshot()["remaining_swipes"])
        advice.result("phone.swipe", buildJsonObject { put("boundary_confirmed", true) }, phone.pkg, clock.now, diag)
        assertEquals("scroll_boundary", diag.snapshot()["swipe_stop_reason"])
    }

    @Test
    fun filterVerificationRequiresPositiveEvidenceAndInvalidatesOnHeaderOrEpochChange() {
        val clock = FakeClock(1000L)
        val phone = FakePhone(clock).apply { pkg = "com.demo.app" }
        val advice = TaskAdvice()
        advice.goal("收集日本筛选科幻高分前10", 10)
        val cards = listOf(
            item("星辰(2003) · 9.5 · 日本 · 科幻", 220.0, path = "root/1"),
            item("白云(2005) · 9.4 · 高分优先", 480.0, path = "root/1"),
        )
        // Words only inside list cards must NOT fake filter verification; custom filter "科幻" must not pass vacuously.
        val out = mutableMapOf<String, JsonElement>()
        advice.begin("phone.screen", null)
        advice.attach(ScreenSnapshot(393.0, 873.0, cards, phone.pkg, activeWindow = 1), out, OwnerPolicy(), phone, 1000L)
        assertFalse("collection_hint" in out)

        // Open sort menu must block verification.
        val openMenu = listOf(
            item("排序", 10.0), item("综合排序", 40.0, selected = true), item("高分优先", 80.0), item("最新", 120.0),
            item("日本", 10.0), item("科幻", 10.0),
        ) + cards
        advice.attach(ScreenSnapshot(393.0, 873.0, openMenu, phone.pkg, activeWindow = 1), out, OwnerPolicy(), phone, 2000L)
        assertFalse("collection_hint" in out)

        // Positive evidence outside list area confirms all filters including custom "科幻".
        val verifiedPage = ScreenSnapshot(393.0, 873.0, listOf(
            item("日本", 10.0, selected = true), item("科幻", 10.0, checked = true), item("高分优先", 10.0, selected = true),
        ) + cards, phone.pkg, activeWindow = 1)
        advice.begin("phone.screen", null)
        advice.attach(verifiedPage, out, OwnerPolicy(), phone, 3000L)
        assertTrue("collection_hint" in out)
        val ev = assertNotNull(advice.filterEvidence())
        assertTrue("科幻" in ev.activeFilters)

        // Header change invalidates inherited evidence immediately.
        val changedHeader = ScreenSnapshot(393.0, 873.0, listOf(item("热门榜", 10.0)) + cards, phone.pkg, activeWindow = 1)
        out.clear()
        advice.begin("phone.swipe", null)
        advice.attach(changedHeader, out, OwnerPolicy(), phone, 4000L)
        assertFalse("collection_hint" in out)
    }

    @Test
    fun batchShortestCallSingleArbiterAndLinkResultPriority() {
        val clock = FakeClock(1000L)
        val phone = FakePhone(clock).apply { pkg = "com.demo.app" }
        val bar = item("", 50.0, resourceId = "id/search_header", clickable = true)
        val page = ScreenSnapshot(393.0, 873.0, listOf(bar), phone.pkg, activeWindow = 1)

        // "只输入不要提交" keeps query and offers phone.type(enter=false).
        val batch = BatchAdvice()
        assertTrue(batch.goal("在搜索框只输入《星空》，不要提交"))
        assertEquals("星空", batch.currentQuery())
        assertFalse(batch.isSubmitAuthorized())
        val out = mutableMapOf<String, JsonElement>()
        assertTrue(batch.offer(page, "entry_ready", out, phone, 1000L, search = true))
        val hint = out.getValue("search_hint").jsonObject
        assertEquals("phone.type", hint["command"]?.jsonPrimitive?.content)
        assertEquals(JsonPrimitive(false), hint["enter"])
        // Cooldown hit returns true (no fallthrough) and emits no duplicate hint.
        val out2 = mutableMapOf<String, JsonElement>()
        assertTrue(batch.offer(page, "entry_ready", out2, phone, 2000L, search = true))
        assertTrue(out2.isEmpty())

        // Live search emits 2-step FILL->SEE only when liveSearchVerify is enabled.
        val liveEditor = item("", 50.0, resourceId = "id/live_search_box", editable = true, focused = true).copy(placeholder = "搜索")
        val livePage = ScreenSnapshot(393.0, 873.0, listOf(liveEditor), phone.pkg, activeWindow = 1)
        val liveBatch = BatchAdvice()
        liveBatch.goal("搜索《星空》")
        val liveOut = mutableMapOf<String, JsonElement>()
        assertTrue(liveBatch.offer(livePage, "editor_focused", liveOut, phone, 1000L, search = true, liveSearchVerify = true))
        assertEquals("fill,see", liveOut.getValue("plan_hint").jsonObject["actions"]?.jsonPrimitive?.content)

        // AdviceArbiter chooses simple primitive when sparse, never emits negative net benefit.
        val chosen = AdviceArbiter.select(listOf(
            AdviceCandidate("plan_hint", "complex", JsonPrimitive("a"), priority = 80, netBenefitMs = 100L, dedupKey = "k1", isSimplePrimitive = false, sparseSamples = true),
            AdviceCandidate("search_hint", "simple", JsonPrimitive("b"), priority = 80, netBenefitMs = 50L, dedupKey = "k2", isSimplePrimitive = true, sparseSamples = true),
        ))
        assertEquals("search_hint", chosen?.field)
        assertNull(AdviceArbiter.select(listOf(AdviceCandidate("plan_hint", "neg", JsonPrimitive("x"), 50, netBenefitMs = -10L, dedupKey = "k"))))

        // PlanHintWindow does not stack on top of navigation next_resource_id.
        val navOut = mutableMapOf<String, JsonElement>("next_resource_id" to JsonPrimitive("id/tab_home"))
        PlanHintWindow(clock).attach(page, navOut, OwnerPolicy(), phone)
        assertTrue(AdviceArbiter.ADVICE_FIELDS.none { it in navOut })

        // LinkResult.fitted strips optional advice fields before failing or dropping facts.
        val bigFact = "F".repeat(220_000)
        val bigHint = buildJsonObject { put("plan", "H".repeat(60_000)) }
        val oversized = LinkResult.ok(buildJsonObject {
            put("texts", bigFact)
            put("recovery", buildJsonObject { put("repeat_input", false) })
            put("plan_hint", bigHint)
            put("collection_progress", buildJsonObject { put("observed_unique", 3) })
        })
        val fitted = LinkResult.fitted("inv-1", oversized)
        assertEquals(JsonPrimitive(true), fitted["ok"])
        val fittedPayload = fitted["payload"]!!.jsonObject
        assertEquals(JsonPrimitive(true), fittedPayload["hints_omitted"])
        assertNull(fittedPayload["plan_hint"])
        assertNull(fittedPayload["collection_progress"])
        assertEquals(bigFact, fittedPayload["texts"]?.jsonPrimitive?.content)
        assertNotNull(fittedPayload["recovery"])

        // GadgetTools & DeviceGuide boundaries preserved.
        assertTrue(DeviceGuide.text.length < 3_000)
        assertTrue("phone.type" in DeviceGuide.text && "phone.read_list" in DeviceGuide.text)
        assertTrue("phone.type" in GadgetTools.commands["phone.run"].toString())
    }
}