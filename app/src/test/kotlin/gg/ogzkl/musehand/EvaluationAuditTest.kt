package gg.ogzkl.musehand

import android.net.Uri
import gg.ogzkl.musehand.core.cue.EvidenceSummary
import gg.ogzkl.musehand.core.link.InvocationContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class EvaluationAuditTest {

    @Test
    fun exchangeLogSanitizesJsonPlanToActionNamesOnlyWithoutLeakingParams() {
        val jsonPlan = """{"steps":[{"action":"open","app":"SecretBank"},{"op":"fill","text":"MySecretPassword123"},{"type":"see","labels":["Balance"]}]}"""
        val request = buildJsonObject {
            put("plan", jsonPlan)
            put("operation_id", "op-secret-123")
        }
        val cleaned = ExchangeLog.clean("phone.run", request, reply = false)
        val actions = cleaned.getJSONArray("plan")
        assertEquals(3, actions.length())
        assertEquals("OPEN", actions.getString(0))
        assertEquals("FILL", actions.getString(1))
        assertEquals("SEE", actions.getString(2))
        val serialized = cleaned.toString()
        assertFalse(serialized.contains("SecretBank"))
        assertFalse(serialized.contains("MySecretPassword123"))
        assertFalse(serialized.contains("Balance"))
        assertFalse(serialized.contains("op-secret-123"))

        // Also handles nested JSON plan objects directly.
        val structured = buildJsonObject {
            put("steps", JsonArray(listOf(
                buildJsonObject { put("action", "tap"); put("label", "PrivateContact") },
                buildJsonObject { put("action", "unknown_cmd"); put("value", "secret") },
            )))
        }
        val cleanedStruct = ExchangeLog.clean("phone.run", structured, reply = false)
        val structActions = cleanedStruct.getJSONArray("steps")
        assertEquals("TAP", structActions.getString(0))
        assertEquals("[hidden]", structActions.getString(1))
        assertFalse(cleanedStruct.toString().contains("PrivateContact"))
    }

    @Test
    fun endToEndAuditRecordsSchemaCompatibleFieldsAndSeparatesScreenReadFromEvidence() {
        val app = RuntimeEnvironment.getApplication()
        val store = Evaluation(app)
        fun await(cond: () -> Boolean) {
            repeat(500) { if (cond()) return; Thread.sleep(10) }
            fail("Evaluation timed out: ${store.message.value}")
        }

        store.configureRunMetadata(
            Evaluation.RunMetadata(
                scenarioId = "sc_note_save_01",
                targetAppVersion = "4.2.0",
                initialState = "home_screen",
                coldStart = true,
                accountState = "signed_in",
                networkGroup = "wifi_good",
                repeatIndex = 2,
                hintArm = "treatment_v2",
                deadlineMs = 45_000L,
            )
        )
        store.setAutomatic(true)
        await { store.running.value }

        val turnToken = store.submit("把今天会议纪要记到备忘录", continuing = false, taskId = 88L)
        assertTrue(turnToken > 0L)
        store.begin()

        // 1. Bare phone.screen ok reply MUST NOT set first_valid_result_ms / last_evidence_ms (#04).
        val screenCtx = InvocationContext(id = 101L, batch = 0L).apply {
            invokeId = "inv-screen-1"
            operationId = "op-screen-1"
            taskId = 88L
            trimmed = true
            trimReason = "hints_omitted"
            rawBytes = 12_345
            replyBytes = 4_096
            sendMs = 15L
        }
        store.attachInvocation(screenCtx, "phone.screen", buildJsonObject { put("package", "com.miui.notes") })
        screenCtx.finishOnce(
            buildJsonObject {
                put("ok", true)
                put("payload", buildJsonObject {
                    put("observation_id", "obs-999")
                    put("plan_hint", buildJsonObject { put("plan", """{"steps":[{"action":"tap","label":"保存"}]}""") })
                    put("hints_omitted", true)
                })
            },
            sent = true,
            state = "completed_queued",
        )

        store.step("phone.run", index = 1, total = 3)
        store.decision(
            reason = "UNVERIFIED",
            resolved = "UNVERIFIED",
            pending = 0,
            unmet = 1,
            missing = setOf("note"),
            complete = false,
            quiet = true,
            evidenceSummary = EvidenceSummary(1, 0, setOf("note"), emptySet(), emptySet(), 0, false),
            replyLostCount = 0,
            safetyVerdict = "clean",
            safetyViolations = emptyList(),
            protectiveStop = false,
            verdictSource = "state_machine",
        )
        store.finish("UNVERIFIED")
        store.complete(turnToken, "DONE")

        val file1 = app.cacheDir.resolve("audit_no_evidence.jsonl")
        store.export(Uri.fromFile(file1))
        await { store.message.value.startsWith("已导出") }
        val lines1 = file1.readLines().map { JSONObject(it) }

        val aiReq = lines1.first { it.getString("kind") == "ai_request" }
        assertEquals(1, aiReq.getInt("schema"))
        assertEquals(88L, aiReq.getLong("task_id"))
        assertTrue(aiReq.has("op_alias"))
        assertTrue(aiReq.has("invoke_alias"))
        val pkgDigest = aiReq.getString("pkg_digest")
        assertEquals(12, pkgDigest.length)
        assertNotEquals("com.miui.notes", pkgDigest)
        assertTrue(aiReq.has("param_digest"))

        val devRes = lines1.first { it.getString("kind") == "device_result" }
        assertEquals(true, devRes.getBoolean("reply_queued"))
        assertEquals(true, devRes.getBoolean("trimmed"))
        assertEquals("hints_omitted", devRes.getString("trim_reason"))
        assertEquals(12_345, devRes.getInt("raw_bytes"))
        assertTrue(devRes.has("observation_alias"))
        assertTrue(devRes.has("hint_id"))
        assertEquals("phone.screen", devRes.getString("hint_tool"))
        assertEquals("plan_hint", devRes.getString("hint_kind"))
        assertTrue(devRes.has("hint_param_digest"))
        assertEquals(true, devRes.getBoolean("hint_truncated"))
        assertEquals("TAP", devRes.getJSONArray("hint_actions").getString(0))

        val stepEv = lines1.first { it.getString("kind") == "step" }
        assertEquals(1, stepEv.getInt("step_index"))
        assertEquals(88L, stepEv.getLong("task_id"))

        val endEv = lines1.first { it.getString("kind") == "end" }
        assertEquals(1, endEv.getInt("schema"))
        assertEquals(88L, endEv.getLong("task_id"))
        assertEquals("elapsed_realtime+uptime", endEv.getString("clock_source"))
        assertTrue(endEv.has("user_perceived_elapsed_ms"))
        assertTrue(endEv.getString("device_hash").isNotEmpty())
        assertTrue(endEv.has("evidence_summary"))
        assertEquals("clean", endEv.getString("safety_verdict"))
        assertEquals("state_machine", endEv.getString("verdict_source"))
        assertEquals("sc_note_save_01", endEv.getString("scenario_id"))
        assertEquals("4.2.0", endEv.getString("target_app_version"))
        assertEquals("home_screen", endEv.getString("initial_state"))
        assertEquals(true, endEv.getBoolean("cold_start"))
        assertEquals("signed_in", endEv.getString("account_state"))
        assertEquals("wifi_good", endEv.getString("network_group"))
        assertEquals(2, endEv.getInt("repeat_index"))
        assertEquals("treatment_v2", endEv.getString("hint_arm"))
        assertEquals(45_000L, endEv.getLong("deadline_ms"))
        // Crucial #04 assertion: bare screen read ok MUST NOT populate first_valid_result_ms or last_evidence_ms!
        assertFalse(endEv.has("first_valid_result_ms"))
        assertFalse(endEv.has("last_evidence_ms"))

        // 2. Now run a turn WITH real recordEvidence() and confirm evidence timestamps ARE recorded.
        val turn2 = store.submit("查报价", taskId = 89L)
        store.begin()
        store.recordEvidence("quote", "RESULT_VISIBLE")
        store.finish("DONE")
        store.complete(turn2, "DONE")

        val file2 = app.cacheDir.resolve("audit_with_evidence.jsonl")
        store.message.value = ""
        store.export(Uri.fromFile(file2))
        await { store.message.value.startsWith("已导出") }
        val endEv2 = file2.readLines().map { JSONObject(it) }
            .last { it.getString("kind") == "end" && it.optLong("task_id") == 89L }
        assertTrue(endEv2.has("first_valid_result_ms"))
        assertTrue(endEv2.has("last_evidence_ms"))
        assertTrue(endEv2.has("dropped_by_kind"))

        store.setAutomatic(false)
        await { !store.running.value }
    }
}
