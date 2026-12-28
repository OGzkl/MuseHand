package gg.ogzkl.musehand.talk

import org.junit.Assert.*
import org.junit.Test
import gg.ogzkl.musehand.talk.SpeechMode.*

class TurnSpeechTest {
    @Test fun defaultsAndPersistence() {
        assertEquals(RESULT, SpeechMode.restore(null))
        assertEquals(RESULT, SpeechMode.restore("unknown"))
        SpeechMode.entries.forEach { assertEquals(it, SpeechMode.restore(it.name)) }
    }
    @Test fun finalOnlyOnce() {
        val t = TurnSpeech()
        assertNull(t.reply(RESULT,"正在查找"))
        assertNull(t.reply(RESULT,"完成"))
        assertNull(t.reply(RESULT," "))
        assertEquals("完成",t.finish(RESULT))
        assertNull(t.finish(RESULT))
    }
    @Test fun allWithoutDuplicates() {
        val t = TurnSpeech()
        assertEquals("1",t.reply(ALL,"1"))
        assertEquals("2",t.reply(ALL,"2"))
        assertNull(t.finish(ALL))
    }
    @Test fun silentAndSwitching() {
        val t = TurnSpeech()
        assertNull(t.reply(RESULT,"1"))
        assertNull(t.finish(SILENT))
        assertNull(t.reply(SILENT,"2"))
        assertNull(t.finish(RESULT))
        assertEquals("3",t.reply(ALL,"3"))
        assertNull(t.finish(RESULT))
    }
}
