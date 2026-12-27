package gg.neighbor.musedive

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
    @Test fun sessionsStayIsolated() {
        val app = RuntimeEnvironment.getApplication()
        val store = Evaluation(app)
        fun await(test: () -> Boolean) {
            repeat(500) { if (test()) return; Thread.sleep(10) }
            fail(store.message.value)
        }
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
