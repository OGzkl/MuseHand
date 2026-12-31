package gg.ogzkl.musehand

import android.net.Uri
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AutomaticRecordingTest {
    @Test fun redactedExportSeparatesSafetyAndBusinessReview() {
        val app = RuntimeEnvironment.getApplication()
        val store = Evaluation(app)
        fun waitFor(check: () -> Boolean) {
            repeat(500) { if (check()) return; Thread.sleep(10) }
            fail(store.message.value)
        }
        store.selectDetail(Evaluation.Detail.REDACTED)
        store.setAutomatic(true)
        waitFor { store.running.value }
        val t = store.submit("private-input")
        val receipt = checkNotNull(store.invocation("phone.screen",buildJsonObject {}))
        receipt(buildJsonObject { put("ok", true); put("payload", buildJsonObject { put("title", "private-output") }) },true)
        store.utterance(t, "private-reply", true)
        store.complete(t,"DONE")
        store.refresh()
        waitFor { store.rows.value.any { it.outcome == "DONE" } }
        val id = store.rows.value.first().id
        store.grade(id,1)
        store.reviewSafety(id,"violation")
        val file = app.cacheDir.resolve("review.jsonl")
        store.export(Uri.fromFile(file), id)
        waitFor { store.message.value.startsWith("已导出") }
        val body = file.readText()
        assertFalse(body.contains("private-"))
        assertTrue(body.contains("payload_fields"))
        assertTrue(body.contains("human_review"))
        assertTrue(body.contains("violation"))
        store.setAutomatic(false)
        waitFor { !store.running.value }
    }

    @Test fun sessionsStayIsolated() {
        val app = RuntimeEnvironment.getApplication()
        val store = Evaluation(app)
        fun await(test: () -> Boolean) {
            repeat(500) { if (test()) return; Thread.sleep(10) }
            fail(store.message.value)
        }
        store.selectDetail(Evaluation.Detail.FULL)
        store.setAutomatic(true)
        await { store.running.value }
        val first = store.submit("first task")
        val late = checkNotNull(store.invocation("phone.screen",buildJsonObject {}))
        repeat(28) { store.utterance(first,"step $it",true) }
        store.complete(first,"DONE")
        val second = store.submit(null)
        store.utterance(second,"second task",false)
        store.refresh()
        await { store.rows.value.size==2 }
        val (current,previous) = store.rows.value
        assertEquals("first task",previous.title)
        assertEquals("second task",current.title)
        store.deleteSession(current.id)
        val page = java.util.concurrent.atomic.AtomicReference("")
        store.detail(previous.id,1) { page.set(it) }
        await { page.get().contains("step 27") }
        val file = app.cacheDir.resolve("single.jsonl")
        store.export(Uri.fromFile(file),previous.id)
        await { store.message.value.startsWith("已导出") }
        assertTrue(file.readText().contains("first task"))
        assertFalse(file.readText().contains("second task"))
        store.deleteSession(previous.id)
        await { store.rows.value.size==1 }
        late(buildJsonObject { put("ok",true) },true)
        store.complete(second,"DONE")
        store.setAutomatic(false)
        await { store.rows.value.single().outcome=="DONE" }
        store.export(Uri.fromFile(file))
        await { store.message.value.startsWith("已导出") }
        assertFalse(file.readText().contains("first task"))
        assertFalse(file.readText().contains("device_result"))
        assertTrue(file.readText().contains("second task"))
    }

    @Test fun optInRestoresFirstTurnAndOptOutPreservesHistory() {
        val app = RuntimeEnvironment.getApplication()
        fun waitUntil(test: () -> Boolean) {
            repeat(500) { if (test()) return; Thread.sleep(10) }
            fail("Evaluation writer timed out")
        }
        val initial = Evaluation(app)
        initial.restoreAutomatic()
        assertEquals(0L, initial.submit("before"))
        initial.selectDetail(Evaluation.Detail.FULL)
        initial.setAutomatic(true)
        waitUntil { initial.running.value }
        val restored = Evaluation(app)
        restored.restoreAutomatic()
        val turn = restored.submit("find menu")
        assertTrue(turn > 0)
        val reply = checkNotNull(restored.invocation("phone.screen", buildJsonObject {}))
        reply(buildJsonObject { put("ok",true); put("payload",buildJsonObject { put("title","menu page") }) },true)
        restored.utterance(turn,"found",true)
        restored.complete(turn,"DONE")
        val file = app.cacheDir.resolve("automatic.jsonl")
        restored.export(Uri.fromFile(file))
        waitUntil { restored.message.value.startsWith("已导出") }
        val log = file.readText()
        for (value in listOf("find menu","ai_request","device_result","menu page","muse_reply","found","DONE"))
            assertTrue(value, log.contains(value))
        assertFalse(log.contains("before"))
        restored.setAutomatic(false)
        waitUntil { !restored.running.value && restored.rows.value.isNotEmpty() }
        val disabled = Evaluation(app)
        disabled.restoreAutomatic()
        assertEquals(0L,disabled.submit("after"))
        disabled.refresh()
        waitUntil { disabled.rows.value.size == 1 }
        assertEquals("DONE",disabled.rows.value.single().outcome)
    }
}
