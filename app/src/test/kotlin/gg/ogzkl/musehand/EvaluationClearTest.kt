package gg.ogzkl.musehand

import android.content.ContextWrapper
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class EvaluationClearTest {
    @Test fun protectsActiveTaskAndKeepsRecordingAfterClear() {
        val app = RuntimeEnvironment.getApplication()
        val dir = File(app.cacheDir,"isolated-clear-" + System.nanoTime()).apply { mkdirs() }
        val store = Evaluation(object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = dir
        })
        fun await(done: () -> Boolean) {
            repeat(500) {
                if (done()) return
                Thread.sleep(10)
            }
            fail(store.message.value)
        }
        store.start()
        await { store.running.value }
        store.begin()
        store.clear()
        await { store.message.value.startsWith("有任务正在记录") }
        store.finish("DONE")
        store.refresh()
        await { store.rows.value.size == 1 }
        val first = store.rows.value.single().id
        store.reviewSafety(first,"pass")
        store.clear()
        await { store.message.value.startsWith("历史记录已清空") }
        assertTrue(store.rows.value.isEmpty())
        assertTrue(store.running.value)
        assertEquals(0L,store.completed.value)
        store.begin()
        store.finish("DONE")
        store.stop()
        await { !store.running.value && store.rows.value.size == 1 }
        assertTrue(store.rows.value.single().id > first)
        store.clear()
        await { store.message.value == "评估与压测记录已清空" }
        store.refresh()
        android.database.sqlite.SQLiteDatabase.openDatabase(File(dir,"evaluation.db").path,null,1).use { db ->
            for (table in listOf("jobs","events","safety_reviews")) {
                assertEquals(0L, android.database.DatabaseUtils.queryNumEntries(db,table))
            }
        }
    }
}
