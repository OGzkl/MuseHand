package gg.ogzkl.musehand.talk

import org.junit.Assert.*
import org.junit.Test
import gg.ogzkl.musehand.talk.SpeechMode.*

class SpeechQueueTest {
    private val q = SpeechQueue().apply { reset(1) }
    @Test fun fastRepeatedActionsAndFinalAreAllPreserved() {
        repeat(100) { q.progress(ALL) { n -> "$n 点击" } }
        q.reply(1, ALL, "完成")
        q.finish(1, ALL)
        q.discard(1)
        for (n in 1..100) {
            val item = q.take()!!
            assertEquals("$n 点击", item.text)
            assertTrue(q.valid(item))
        }
        assertEquals("完成", q.take()?.text)
        assertNull(q.take())
    }
    @Test fun repliesAndActionsInterleave() {
        q.reply(1, ALL, "准备")
        q.progress(ALL) { "输入" }
        q.reply(1, ALL, "继续")
        q.progress(ALL) { "滑动" }
        q.finish(1, ALL)
        assertEquals(listOf("准备","输入","继续","滑动"), generateSequence { q.take()?.text }.toList())
    }
    @Test fun resultOnly() {
        q.progress(RESULT) { "点击" }
        q.reply(1, RESULT, "处理中")
        q.reply(1, RESULT, "完成")
        assertNull(q.take())
        q.finish(1, RESULT)
        assertEquals("完成", q.take()?.text)
        assertNull(q.take())
    }
    @Test fun silentAndCancelled() {
        q.progress(SILENT) { "点击" }
        q.reply(1, SILENT, "完成")
        q.finish(1, SILENT)
        assertNull(q.take())
        q.reset(2)
        q.progress(ALL) { "操作" }
        q.discard(2)
        q.finish(2, ALL)
        assertNull(q.take())
    }
    @Test fun staleTurnAndSwitch() {
        q.progress(ALL) { "旧" }
        val item=q.take()!!
        q.changed()
        assertFalse(q.valid(item))
        q.reset(2)
        q.reply(1, ALL, "跨轮")
        q.progress(ALL) { "第 $it 步" }
        assertEquals("第 1 步",q.take()?.text)
        assertNull(q.take())
    }
}
