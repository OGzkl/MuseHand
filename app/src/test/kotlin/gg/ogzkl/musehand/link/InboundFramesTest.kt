package gg.ogzkl.musehand.link

import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test

class InboundFramesTest {
    @Test fun drainAndFailClosedOnEitherLimit() = runBlocking {
        val f = "abc".encodeUtf8()
        for (q in listOf(InboundFrames(1,10),InboundFrames(3,5))) {
            assertTrue(q.offer(f))
            assertArrayEquals(f.toByteArray(),q.receive())
            assertTrue(q.offer(f))
            assertFalse(q.offer(f))
            assertTrue(runCatching { q.receive() }.exceptionOrNull() is gg.ogzkl.musehand.core.link.LinkClosedException)
        }
    }
}
