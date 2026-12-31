package gg.ogzkl.musehand

import android.content.ContextWrapper
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import gg.ogzkl.musehand.core.command.CommandTrace
import gg.ogzkl.musehand.core.command.TaskMetrics
import gg.ogzkl.musehand.ui.EvaluationStats
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.io.File

class EvaluationDeviceTest {
    @Test fun isolatedStressRecording() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(app.cacheDir,"eval-test-"+System.nanoTime()).apply { mkdirs() }
        val store = Evaluation(object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = dir
        })
        fun await(condition: () -> Boolean) {
            repeat(600) { if (condition()) return; Thread.sleep(50) }
            fail(store.message.value)
        }
        store.start()
        await { store.running.value }
        repeat(40) { i ->
            store.begin()
            repeat(10) {
                store.record(CommandTrace.Entry("phone.tap",false,"SECRET_TEXT",10,android.os.SystemClock.uptimeMillis(),
                    goalVerified = it==0, loopWarning = it==1))
            }
            store.summary(TaskMetrics.Sample(if (i<20) 100 else 150,80,10,true,10,0))
            store.finish("DONE")
        }
        store.stop()
        await { store.rows.value.size==40 }
        val rows = store.rows.value
        assertEquals(0,store.lost.get())
        assertTrue(rows.all { it.calls==10 && it.verified==1 && it.loops==1 && it.verdict==0 })
        assertTrue(EvaluationStats.slower(rows.take(20),rows.drop(20)))
        assertTrue(EvaluationStats.describe(rows).contains("待标注"))
        store.grade(rows.first().id,-1)
        await { store.rows.value.first().verdict == -1 }
        val f = File(dir,"report.jsonl")
        store.export(Uri.fromFile(f))
        await { store.message.value.startsWith("已导出") }
        val lines = f.readLines()
        assertEquals(522,lines.size)
        assertFalse(lines.any { it.contains("SECRET_TEXT") })
        assertEquals(400,lines.count { JSONObject(it).getString("kind")=="command" })
        store.start(true)
        await { store.running.value }
        val token = store.submit("Find the button")
        store.utterance(token,"Checking",true)
        val json = kotlinx.serialization.json.Json
        val obj = { s: String -> json.parseToJsonElement(s) as kotlinx.serialization.json.JsonObject }
        val reply = checkNotNull(store.invocation("phone.type",obj("""{"text":"SECRET_TEXT","ref":"@3"}""")))
        store.begin()
        reply(obj("""{"ok":true,"payload":{"screen_dsl":"@1 btn Buy","data_base64":"SECRET_TEXT"}}"""),true)
        store.finish("DONE")
        store.utterance(token,"Finished",true)
        store.complete(token,"DONE")
        store.stop()
        await { !store.running.value }
        store.export(Uri.fromFile(f))
        await { store.message.value.startsWith("已导出") }
        val pair = f.readLines().map { JSONObject(it) }.filter { it.has("call") }
        assertEquals(2,pair.size)
        assertEquals(pair.first().getLong("call"),pair.last().getLong("call"))
        assertTrue(pair.first().toString().contains("@3"))
        assertTrue(pair.last().toString().contains("Buy"))
        assertFalse(pair.toString().contains("SECRET_TEXT"))
        val events = f.readLines().map { JSONObject(it) }.filter { it.getLong("job")==pair.first().getLong("job") }
        assertEquals(listOf("begin","requirement","muse_reply","ai_request","device_result","muse_reply","turn_result","end"),
            events.map { it.getString("kind") })
        assertEquals("Finished",events[5].getString("content"))
        store.start(true)
        await { store.running.value }
        val old = store.submit("first")
        val uuid = java.util.UUID.randomUUID().toString()
        val late = checkNotNull(store.invocation("phone.screen",obj("""{"since_observation_id":"$uuid"}""")))
        store.complete(old,"DONE")
        val newer = store.submit("second")
        late(obj("""{"payload":{"observation_id":"$uuid"}}"""),true)
        store.complete(newer,"DONE")
        store.stop()
        await { !store.running.value }
        store.export(Uri.fromFile(f))
        await { store.message.value.startsWith("已导出") }
        val history=f.readLines().map { JSONObject(it) }
        val latePair=history.filter { it.has("call") }.takeLast(2)
        assertTrue(latePair.all { it.getLong("job")==latePair.first().getLong("job") })
        assertNotEquals(history.last { it.optString("content")=="second" }.getLong("job"),latePair.last().getLong("job"))
        // Invocation and observation aliases share a session counter.
        val alias = latePair.last().getString("observation_alias")
        assertTrue(alias.matches(Regex("OBS_[1-9][0-9]*")))
        assertTrue(latePair.all { alias in it.toString() && uuid !in it.toString() })
        store.start()
        await { store.running.value }
        val solo = checkNotNull(store.invocation("phone.screen",obj("{}")))
        solo(obj("""{"ok":true}"""),true)
        val firstAction = checkNotNull(store.invocation("phone.tap",obj("{}")))
        store.begin()
        firstAction(obj("""{"ok":true}"""),true)
        store.finish("DONE")
        store.stop()
        await { !store.running.value }
        store.message.value = ""
        store.export(Uri.fromFile(f))
        await { store.message.value.startsWith("已导出") }
        val tools = f.readLines().map { JSONObject(it) }.filter { it.has("call") }.takeLast(4)
        assertEquals(4, tools.size)
        assertTrue(tools.all { it.getLong("job") > 0 })
        assertEquals(2, tools.map { it.getLong("job") }.distinct().size)
        assertEquals(tools[2].getLong("job"), tools[3].getLong("job"))
        store.start()
        await { store.running.value }
        store.begin()
        store.clear()
        await { store.message.value.startsWith("有任务正在记录") }
        store.finish("DONE")
        store.clear()
        await { store.message.value.startsWith("历史记录已清空") }
        assertTrue(store.rows.value.isEmpty())
        assertTrue(store.running.value)
        assertTrue(f.length() > 0)
        store.begin()
        store.finish("DONE")
        store.stop()
        await { !store.running.value && store.rows.value.size == 1 }
        store.export(Uri.fromFile(f))
        await { store.message.value.startsWith("已导出") }
        assertEquals(listOf("start","begin","end","stop"),f.readLines().map { JSONObject(it).getString("kind") })
        store.clear()
        await { store.rows.value.isEmpty() }
        f.delete()
    }
}
