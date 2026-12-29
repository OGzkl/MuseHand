package gg.ogzkl.musehand

import android.content.ContextWrapper
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import gg.ogzkl.musehand.core.muse.Interaction
import gg.ogzkl.musehand.cue.TaskJournal
import gg.ogzkl.musehand.cue.TaskEnd
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import org.json.JSONObject

class MuseInteractionDeviceTest {
    @Test fun clarificationAndRecording() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "interaction-test-" + System.nanoTime()
        val dir = File(app.cacheDir,name).apply { mkdirs() }
        val isolated = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = dir
            override fun getApplicationContext() = this
            override fun getSharedPreferences(key: String, mode: Int) = app.getSharedPreferences(name,mode)
        }
        val journal = TaskJournal(isolated)
        val store = Evaluation(isolated)
        fun await(check: () -> Boolean) {
            repeat(200) { if (check()) return; Thread.sleep(50) }
            fail(store.message.value)
        }
        store.start(true)
        await { store.running.value }
        val token = store.submit("前2部电影")
        journal.goals("前2部电影")
        journal.begin()
        val key = "12345678-1234-1234"
        journal.collection("list",listOf(key,key),false)
        assertTrue("collection" in journal.missing())
        journal.reply(Interaction.parse("请选择\n1. 评分\n2. 热度"))
        journal.reply(Interaction.parse("[[hatch_widget:SECRET_WIDGET]]"))
        assertTrue(journal.closeDialogue())
        val prompt = journal.waiting.value!!
        assertEquals(2,prompt.options.size)
        assertTrue(prompt.widget)
        store.interaction(token,prompt)
        journal.finish(TaskEnd.WAITING_INPUT)
        store.complete(token,"WAITING_INPUT")
        assertTrue(journal.startDialogue())
        val next = store.submit("评分",true)
        journal.begin()
        journal.collection("list",listOf(key,"12345678-1234-1235"),false)
        assertEquals(2,journal.countHint().first)
        assertTrue(journal.missing().isEmpty())
        journal.finish(TaskEnd.DONE)
        store.complete(next,"DONE")
        journal.newTurn()
        assertEquals(0,journal.countHint().first)
        store.stop()
        await { store.rows.value.size==2 }
        val file = File(dir,"report.jsonl")
        store.export(Uri.fromFile(file))
        await { store.message.value.startsWith("已导出") }
        val events = file.readLines().map { JSONObject(it) }
        assertTrue(events.any { it.optString("relation")=="user_reply" })
        assertTrue(events.any { it.optString("kind")=="interaction" && it.optBoolean("widget") })
        assertFalse(file.readText().contains("SECRET_WIDGET"))
        app.deleteSharedPreferences(name)
    }
}
