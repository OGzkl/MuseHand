// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PilotPlan
import gg.ogzkl.musehand.core.plan.PlanExecutor
import gg.ogzkl.musehand.core.plan.PlanText
import gg.ogzkl.musehand.core.plan.RunReport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class SkydiveMigrationTest {
    private class FakeClock(var now: Long = 1_000L) : Clock {
        override fun nowMs(): Long = now
        override suspend fun sleep(ms: Long) { now += ms }
    }

    private class TestPhone(
        var pkg: String = "com.example.chat",
        var items: List<ScreenItem> = emptyList(),
        var confirmResult: Boolean? = null,
        var homePkgs: Set<String> = setOf("com.android.launcher"),
        var onTap: (ScreenItem?) -> Unit = {},
    ) : PhoneActions {
        var eventMs = 100L
        var tapCount = 0
        var lastGuided: Triple<Double, Double, String?>? = null
        override fun readiness() = Readiness(accessibility = true, sdkInt = 36, screenshotSupported = true, imeAccess = true)
        override fun lastEventMs() = eventMs
        override fun displaySizeDp() = Point(400.0, 800.0)
        override fun activePackage() = pkg
        override fun visiblePackages() = setOf(pkg)
        override suspend fun snapshot() = ScreenSnapshot(400.0, 800.0, items, pkg, visiblePackages = setOf(pkg))
        override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String {
            tapCount++
            onTap(target)
            eventMs += 50L
            return "click_action"
        }
        override suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, durationMs: Long, fling: Boolean) = true
        override suspend fun global(action: GlobalAction) = true
        override suspend fun scroll(forward: Boolean) = true
        override suspend fun launcherApps() = listOf(LauncherApp("Chat", "com.example.chat"))
        override suspend fun launch(app: LauncherApp) = true
        override fun homePackages() = homePkgs
        override suspend fun screenshot(request: ShotRequest) = Screenshot.Unavailable("unused")
        override suspend fun focusedField(): TextField? = null
        override suspend fun reread(field: TextField): TextField? = null
        override suspend fun setText(field: TextField, value: String, caret: Int) = true
        override suspend fun paste(field: TextField, text: String, replaceAll: Boolean) = true
        override suspend fun imeCommit(field: TextField, text: String, replaceAll: Boolean) = true
        override suspend fun enter(field: TextField) = "enter"
        override suspend fun key(action: KeyAction, field: TextField?) = "key"
        override suspend fun confirmAction(label: String, packageName: String?): Boolean? = confirmResult
        override fun guide(x: Double, y: Double, hint: String?, durationMs: Long): Boolean {
            lastGuided = Triple(x, y, hint)
            return true
        }
    }

    private fun button(text: String, pkg: String = "com.example.chat", y: Double = 200.0) =
        ScreenItem(text, 20.0, y, 160.0, y + 48.0, app = pkg, windowId = 0, clickable = true, enabled = true, ref = Any())

    @Test
    fun yellowTierSafetyBlocksWhenOwnerDeclinesAndProceedsWhenApproved() = runTest {
        val sendBtn = button("发送")
        val phone = TestPhone(items = listOf(sendBtn), confirmResult = false)
        assertEquals("发送", ScreenSafety.yellowAction(sendBtn))
        assertNull(ScreenSafety.yellowAction(button("下一步")))

        val clock = FakeClock()
        val dispatcher = PhoneDispatcher(phone, clock)
        val declined = dispatcher.handle("phone.tap", JsonObject(mapOf("label" to JsonPrimitive("发送"))))
        assertEquals(false, declined["ok"]?.jsonPrimitive?.boolean)
        assertEquals(0, phone.tapCount)
        val payload = declined["payload"]?.jsonObject
        assertEquals(true, payload?.get("owner_declined")?.jsonPrimitive?.boolean)
        assertEquals("yellow", payload?.get("risk_tier")?.jsonPrimitive?.content)

        // When owner explicitly confirms, tap proceeds normally.
        phone.confirmResult = true
        val approved = dispatcher.handle("phone.tap", JsonObject(mapOf("label" to JsonPrimitive("发送"))))
        assertEquals(true, approved["ok"]?.jsonPrimitive?.boolean)
        assertEquals(1, phone.tapCount)
    }

    @Test
    fun orthogonalSteeringRevisionTriggersRealignmentOnNextScreen() = runTest {
        val phone = TestPhone(items = listOf(button("搜索")))
        val clock = FakeClock()
        val dispatcher = PhoneDispatcher(phone, clock)

        assertEquals(0L, dispatcher.steeringRevision())
        dispatcher.steer()
        assertEquals(1L, dispatcher.steeringRevision())

        // After steering, the next phone.screen resyncs and reports steering_realigned + steering_revision.
        val resynced = dispatcher.handle("phone.screen", JsonObject(emptyMap()))
        assertEquals(true, resynced["ok"]?.jsonPrimitive?.boolean)
        val p = resynced["payload"]!!.jsonObject
        assertEquals(true, p["resynced"]?.jsonPrimitive?.boolean)
        assertEquals(true, p["steering_realigned"]?.jsonPrimitive?.boolean)
        assertEquals(1L, p["steering_revision"]?.jsonPrimitive?.long)
    }

    @Test
    fun highlightDrawsReadOnlyGuideWithoutInjectingTouch() = runTest {
        val payBtn = button("确认支付")
        val phone = TestPhone(items = listOf(payBtn))
        val dispatcher = PhoneDispatcher(phone, FakeClock())

        val res = dispatcher.handle("phone.highlight", JsonObject(mapOf(
            "label" to JsonPrimitive("确认支付"),
            "hint" to JsonPrimitive("请核对金额后手动点击"),
            "duration_ms" to JsonPrimitive(4000),
        )))
        assertEquals(true, res["ok"]?.jsonPrimitive?.boolean)
        assertEquals(0, phone.tapCount)
        assertNotNull(phone.lastGuided)
        assertEquals("请核对金额后手动点击", phone.lastGuided?.third)
        assertEquals(true, res["payload"]?.jsonObject?.get("read_only")?.jsonPrimitive?.boolean)
    }

    @Test
    fun optTapDismissesPopupWhenPresentAndSkipsCleanlyWhenAbsent() = runTest {
        val plan = PlanText.parse(
            """
            ADVPILOT 1
            OPT_TAP 跳过 | 暂不更新
            TAP 设置
            SEE 关于手机
            END
            """.trimIndent(),
        )
        assertEquals(PilotPlan.Step.OptTap(listOf("跳过", "暂不更新")), plan.steps.first())
        assertTrue(PlanText.render(plan).contains("OPT_TAP 跳过 | 暂不更新"))

        // Case 1: Popup absent -> skips OPT_TAP without error and finishes plan.
        val phoneNoPopup = TestPhone(items = listOf(button("设置")))
        phoneNoPopup.onTap = { target ->
            if (target?.text == "设置") phoneNoPopup.items = listOf(button("关于手机"))
        }
        val report1 = PlanExecutor(phoneNoPopup, FakeClock()).run(plan, 60_000L)
        assertEquals(RunReport.Outcome.VERIFIED, report1.outcome)
        assertEquals(1, phoneNoPopup.tapCount)

        // Case 2: Popup present -> OPT_TAP dismisses it first, then TAP 设置 succeeds.
        val phoneWithPopup = TestPhone(items = listOf(button("跳过"), button("设置")))
        phoneWithPopup.onTap = { target ->
            when (target?.text) {
                "跳过" -> phoneWithPopup.items = listOf(button("设置"))
                "设置" -> phoneWithPopup.items = listOf(button("关于手机"))
            }
        }
        val report2 = PlanExecutor(phoneWithPopup, FakeClock()).run(plan, 60_000L)
        assertEquals(RunReport.Outcome.VERIFIED, report2.outcome)
        assertEquals(2, phoneWithPopup.tapCount)
    }

    @Test
    fun unexpectedAppSwitchAuditDetectsHijackAndStopsPlan() = runTest {
        val homes = setOf("com.android.launcher")
        assertTrue(ActionFeedback.isUnexpectedAppSwitch("com.tencent.mm", "com.evil.adbrowser", homes))
        assertFalse(ActionFeedback.isUnexpectedAppSwitch("com.android.launcher", "com.tencent.mm", homes))
        assertFalse(ActionFeedback.isUnexpectedAppSwitch("com.android.settings", "com.miui.securitycenter", homes))
        assertFalse(ActionFeedback.isUnexpectedAppSwitch("com.google.android.gm", "com.google.android.apps.docs", homes))

        // In PhoneDispatcher: tapping a button inside app A that jumps to unrelated app B flags unexpected_app_switch.
        val phone = TestPhone(pkg = "com.shop.mall", items = listOf(button("查看详情", pkg = "com.shop.mall")))
        phone.onTap = {
            phone.pkg = "com.ads.redirect"
            phone.items = listOf(button("立即下载", pkg = "com.ads.redirect"))
        }
        val dispatcher = PhoneDispatcher(phone, FakeClock())
        val tapRes = dispatcher.handle("phone.tap", JsonObject(mapOf("label" to JsonPrimitive("查看详情"))))
        assertEquals(true, tapRes["ok"]?.jsonPrimitive?.boolean)
        val p = tapRes["payload"]!!.jsonObject
        assertEquals(true, p["unexpected_app_switch"]?.jsonPrimitive?.boolean)
        assertEquals("com.shop.mall", p["from_package"]?.jsonPrimitive?.content)
        assertEquals("com.ads.redirect", p["to_package"]?.jsonPrimitive?.content)

        // In PlanExecutor: unexpected app switch stops the plan before executing subsequent steps in the wrong app.
        val plan = PlanText.parse(
            """
            ADVPILOT 1
            TAP 查看详情
            TAP 立即下载
            SEE 完成
            END
            """.trimIndent(),
        )
        val phone2 = TestPhone(pkg = "com.shop.mall", items = listOf(button("查看详情", pkg = "com.shop.mall")))
        phone2.onTap = {
            phone2.pkg = "com.ads.redirect"
            phone2.items = listOf(button("立即下载", pkg = "com.ads.redirect"))
        }
        val report = PlanExecutor(phone2, FakeClock()).run(plan, 60_000L)
        assertEquals(RunReport.Outcome.NOT_VERIFIED, report.outcome)
        assertEquals(RunReport.Reason.UNEXPECTED_APP_SWITCH, report.reason)
        assertEquals(1, phone2.tapCount)
    }

    @Test
    fun noAnimationTightensSettleAndFastVoiceCutoffEndsEarlier() = runTest {
        assertEquals(
            Settle.Decision.WAITING,
            Settle.decision(actionMs = 1000L, latestMs = 1050L, nowMs = 1145L, speed = ActionSpeed.BALANCED, animationsDisabled = false),
        )
        assertEquals(
            Settle.Decision.SETTLED,
            Settle.decision(actionMs = 1000L, latestMs = 1050L, nowMs = 1145L, speed = ActionSpeed.BALANCED, animationsDisabled = true),
        )
        val rate = 16_000
        val fastVad = gg.ogzkl.musehand.core.muse.VoiceEndDetector(
            rate,
            gg.ogzkl.musehand.core.muse.VoiceEndDetector.FAST_QUIET_SECONDS,
            gg.ogzkl.musehand.core.muse.VoiceEndDetector.FAST_RESUMED_SECONDS,
        )
        val loud = ShortArray(rate / 10) { (3000 * kotlin.math.sin(it * 0.08)).toInt().toShort() }
        val quiet = ShortArray(rate / 10) { 0 }
        repeat(3) { assertFalse(fastVad.feed(loud)) }
        var endedAtBlocks = -1
        for (i in 1..20) {
            if (fastVad.feed(quiet)) { endedAtBlocks = i; break }
        }
        assertTrue(endedAtBlocks in 11..13, "expected fast cutoff around 1.15s, got ${endedAtBlocks * 100}ms")
    }
}