// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.RunReport.Outcome
import gg.ogzkl.musehand.core.plan.RunReport.Reason
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import kotlin.test.*

class PlanExecutorTrackBTest {
    private fun sha256Hex12(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(12)

    @Test
    fun validatorAnnotatesSearchWaitEnterAndFormSaveConstraints() {
        val searchPlan = StructuredPlan.parse(
            """[
                {"action":"fill","label":"搜索框","text":"星空"},
                {"action":"wait","seconds":0.5},
                {"action":"enter"},
                {"action":"see","label":"星空"},
                {"action":"tap","label":"星空"},
                {"action":"see","label":"详情"}
            ]""".trimIndent(),
        )
        val c = PlanValidator.annotate(searchPlan)
        assertEquals(6, c.size)
        assertEquals(StepPhase.INPUT, c[0].phase)
        assertEquals(EvidenceKind.FIELD_READBACK, c[0].expectedEvidence)
        assertEquals(StepPhase.WAIT, c[1].phase)
        assertEquals(500L, c[1].explicitWaitMs)
        assertTrue(c[1].reusableRead)
        assertEquals(StepPhase.SUBMIT, c[2].phase)
        assertTrue(c[2].requiresSearchBinding)
        assertEquals(0, c[2].dependsOn)
        assertEquals(EvidenceKind.SEARCH_SUBMITTED, c[2].expectedEvidence)
        assertEquals(EvidenceKind.SEARCH_RESULT, c[3].expectedEvidence)
        assertTrue(c[4].requiresIdentityCheck)
        assertEquals(FailureExit.OBSERVE_AND_DISAMBIGUATE, c[4].failureExit)

        val formPlan = StructuredPlan.parse(
            """[
                {"action":"fill","label":"note title","text":"标题"},
                {"action":"fill","label":"note body","text":"正文"},
                {"action":"tap","label":"保存"},
                {"action":"see","label":"已保存"}
            ]""".trimIndent(),
        )
        val fc = PlanValidator.annotate(formPlan)
        assertEquals(EvidenceKind.FORM_PERSISTED, fc[2].expectedEvidence)
        assertEquals(RiskTier.COMMIT_ACTION, fc[2].riskTier)
    }

    @Test
    fun planCommandEmitsParamAndPkgDigestsAndUsesVerifyResume() = runBlocking {
        val clock = FakeClock(2_000L)
        val base = FakePhone(clock)
        val diag = InputDiagnostics()
        var touchVal = 0L
        val phone = object : PhoneActions by base {
            override val diagnostics: InputDiagnostics = diag
            override fun touchEpoch(): Long = touchVal
        }
        val bar = ScreenItem("", 50.0, 40.0, 350.0, 90.0, editable = true, focused = true, resourceId = "app:id/search_input", ref = "q", app = base.pkg, windowId = 1)
        base.items = mutableListOf(bar)
        base.field = TextField("", 0, 0, ref = "q")
        val dispatcher = PhoneDispatcher(phone, clock)
        val plan = """[{"action":"fill","label":"搜索框","text":"星空"},{"action":"enter"},{"action":"see","label":"星空"}]"""
        val first = dispatcher.handle("phone.run", buildJsonObject {
            put("plan", plan)
            put("operation_id", "op-digest-1")
        })
        assertEquals(JsonPrimitive(false), first["ok"])
        assertEquals(AdviceSignature.plan(plan), diag.snapshot()["plan_param_digest"])
        assertNotEquals(sha256Hex12("星空"), diag.snapshot()["plan_param_digest"])
        assertNotEquals(AdviceSignature.plan(plan.replace("星空", "星际")), diag.snapshot()["plan_param_digest"])
        assertEquals(sha256Hex12(base.pkg!!), diag.snapshot()["pkg_digest"])
        assertEquals("true", diag.snapshot()["fill_verified"])
        assertNotNull(diag.snapshot()["fill_readback_ms"])

        // Owner touch invalidates resume via PlanVerification.verifyResume (#10 + Track A).
        touchVal++
        diag.reset()
        val resumed = dispatcher.handle("phone.run", buildJsonObject {
            put("plan", plan)
            put("operation_id", "op-digest-2")
            put("resume_from", "op-digest-1")
        })
        assertEquals(JsonPrimitive(false), resumed["ok"])
        assertEquals("owner_touched", diag.snapshot()["resume_reject_reason"])
    }

    @Test
    fun navigationStepsDoNotEndorsePriorUnverifiedTap() = runBlocking {
        val clock = FakeClock(1_000L)
        val phone = FakePhone(clock)
        phone.show("提交" to (100.0 to 100.0))
        val executor = PlanExecutor(phone, clock)

        // TAP 提交; OPEN Chrome -> must stay NOT_VERIFIED / NOTHING_CHECKED (#16).
        val bad = executor.run(PlanText.parse("ADVPILOT 1;TAP 提交;OPEN Chrome;END"), clock.now + 60_000L)
        assertEquals(Outcome.NOT_VERIFIED, bad.outcome)
        assertEquals(Reason.NOTHING_CHECKED, bad.reason)

        // TAP 提交; SEE 已提交; OPEN Chrome -> verified!
        phone.pkg = "com.example.app"
        phone.show("提交" to (100.0 to 100.0))
        phone.onTap = { _, _ -> phone.show("已提交" to (100.0 to 100.0)) }
        val good = executor.run(PlanText.parse("ADVPILOT 1;TAP 提交;SEE 已提交;OPEN Chrome;END"), clock.now + 60_000L)
        assertEquals(Outcome.VERIFIED, good.outcome)
        assertEquals(Reason.OK, good.reason)
    }

    @Test
    fun formSavedObligationRequiresExitingEditorOrPersistenceProof() = runBlocking {
        val clock = FakeClock(1_000L)
        val phone = FakePhone(clock).apply { pkg = "com.notes.app" }
        val title = ScreenItem("", 20.0, 100.0, 360.0, 150.0, editable = true, ref = "title", resourceId = "id/title", app = phone.pkg, windowId = 1)
        val body = ScreenItem("", 20.0, 200.0, 360.0, 380.0, editable = true, ref = "body", resourceId = "id/body", app = phone.pkg, windowId = 1)
        val save = ScreenItem("保存", 300.0, 30.0, 380.0, 80.0, clickable = true, app = phone.pkg, windowId = 1)
        val plan = StructuredPlan.parse(
            """[
                {"action":"fill","label":"note title","text":"会议纪要"},
                {"action":"fill","label":"note body","text":"下周评审"},
                {"action":"tap","label":"保存"},
                {"action":"see","label":"会议纪要"}
            ]""".trimIndent(),
        )

        // Case 1: TAP 保存 keeps editor open (still has editable fields + title text) -> FORM_SAVED NOT satisfied!
        phone.items = mutableListOf(title, body, save)
        phone.onTap = { _, y ->
            when {
                y < 90.0 -> {
                    phone.items = mutableListOf(
                        title.copy(text = "会议纪要"),
                        body.copy(text = "下周评审"),
                        ScreenItem("会议纪要", 20.0, 420.0, 200.0, 460.0, app = phone.pkg, windowId = 1),
                    )
                    phone.changed()
                }
                y < 180.0 -> phone.field = TextField("", 0, 0, ref = "title")
                else -> phone.field = TextField("", 0, 0, ref = "body")
            }
        }
        val stillInEditor = PlanExecutor(phone, clock).run(plan, clock.now + 60_000L)
        assertEquals(Outcome.NOT_VERIFIED, stillInEditor.outcome)
        assertEquals(Reason.NOTHING_CHECKED, stillInEditor.reason)

        // Case 2a: TAP 保存 exits editor showing title ONLY -> candidate only, NOT full FORM_SAVED!
        phone.field = null
        phone.items = mutableListOf(title, body, save)
        phone.onTap = { _, y ->
            when {
                y < 90.0 -> {
                    phone.field = null
                    phone.items = mutableListOf(
                        ScreenItem("会议纪要", 20.0, 140.0, 320.0, 200.0, clickable = true, listKey = "notes", row = 0, app = phone.pkg, windowId = 1),
                    )
                    phone.changed()
                }
                y < 180.0 -> phone.field = TextField("", 0, 0, ref = "title")
                else -> phone.field = TextField("", 0, 0, ref = "body")
            }
        }
        val titleOnly = PlanExecutor(phone, clock).run(plan, clock.now + 60_000L)
        assertEquals(Outcome.NOT_VERIFIED, titleOnly.outcome)
        assertEquals(Reason.NOTHING_CHECKED, titleOnly.reason)

        // Case 2b: TAP 保存 exits editor to list row showing BOTH title AND body -> FORM_SAVED satisfied!
        phone.field = null
        phone.items = mutableListOf(title, body, save)
        phone.onTap = { _, y ->
            when {
                y < 90.0 -> {
                    phone.field = null
                    phone.items = mutableListOf(
                        ScreenItem("会议纪要", 20.0, 140.0, 320.0, 180.0, clickable = true, listKey = "notes", row = 0, app = phone.pkg, windowId = 1),
                        ScreenItem("下周评审", 20.0, 182.0, 320.0, 220.0, listKey = "notes", row = 0, app = phone.pkg, windowId = 1),
                    )
                    phone.changed()
                }
                y < 180.0 -> phone.field = TextField("", 0, 0, ref = "title")
                else -> phone.field = TextField("", 0, 0, ref = "body")
            }
        }
        val exited = PlanExecutor(phone, clock).run(plan, clock.now + 60_000L)
        assertEquals(Outcome.VERIFIED, exited.outcome)
    }

    @Test
    fun settleMaxWaitAndStaticRealSavingsAndExplicitWaitPreserved() = runBlocking {
        val clock = FakeClock(1_000L)
        val base = FakePhone(clock)
        val diag = InputDiagnostics()
        val phone = object : PhoneActions by base { override val diagnostics: InputDiagnostics = diag }

        // Settle.waitForQuiet respects maxWaitMs = 0 and small caps (#20).
        assertFalse(Settle.waitForQuiet(phone, clock, clock.now, maxWaitMs = 0L))
        assertEquals(1_000L, clock.now)
        val beforeCap = clock.now
        val capped = Settle.waitForQuiet(phone, clock, beforeCap, maxWaitMs = 120L)
        assertFalse(capped)
        assertTrue(clock.now - beforeCap <= 150L)

        // StaticPath does NOT inflate static_fast on FILL -> ENTER without real savings (#20).
        val bar = ScreenItem("", 50.0, 40.0, 350.0, 90.0, editable = true, focused = true, resourceId = "app:id/search_input", ref = "q", app = base.pkg, windowId = 1)
        base.items = mutableListOf(bar)
        base.field = TextField("", 0, 0, ref = "q")
        val fillEnter = StructuredPlan.parse("""{"mode":"static","steps":[{"action":"fill","label":"搜索框","text":"星空"},{"action":"enter"}]}""")
        PlanExecutor(phone, clock).run(fillEnter, clock.now + 30_000L)
        assertEquals("0", diag.snapshot()["static_fast_steps"])
        assertNull(diag.snapshot()["static_fast"])

        // StaticPath real fast path records static_wait_saved_ms and static_reads_saved (#20).
        diag.reset()
        base.show("Open" to (80.0 to 80.0))
        base.onTap = { _, _ ->
            clock.now += 10
            base.items = mutableListOf(ScreenItem("Details", 10.0, 110.0, 140.0, 150.0, app = base.pkg, windowId = 1))
            base.changed()
        }
        val fastReport = PlanExecutor(phone, clock).run(PlanText.parse("ADVPILOT 1 STATIC;TAP Open;SEE Details;END"), clock.now + 30_000L)
        assertEquals(Outcome.VERIFIED, fastReport.outcome)
        assertEquals("1", diag.snapshot()["static_fast"])
        assertTrue((diag.snapshot()["static_wait_saved_ms"]?.toLong() ?: 0L) > 0L)
        assertEquals("1", diag.snapshot()["static_reads_saved"])

        // Explicit WAIT is never shortened by Preparation adaptive wait (#20).
        val prep = Preparation(mode = { PrepMode.AUTO }, allowed = { true }, warm = {}, report = { _, _, _ -> })
        repeat(6) { prep.recordWaitSample(PilotPlan.Step.Tap(listOf("X")), PageDynamics.OTHER, 100L) }
        val waitStart = clock.now
        base.show("Ready" to (80.0 to 80.0))
        val waitReport = PlanExecutor(phone, clock, preparation = prep).run(
            PlanText.parse("ADVPILOT 1;WAIT 1.2;SEE Ready;END"),
            clock.now + 30_000L,
        )
        assertEquals(Outcome.VERIFIED, waitReport.outcome)
        assertTrue(clock.now - waitStart >= 1_200L, "explicit WAIT must never be shortened")
    }
}