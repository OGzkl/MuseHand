package gg.ogzkl.musehand.link

import gg.ogzkl.musehand.core.link.LinkClosedException
import kotlinx.coroutines.channels.Channel
import okio.ByteString

/** One serial consumer. Overflow invalidates the connection, including its queued actions. */
internal class InboundFrames(
    capacity:Int = 128, private val byteLimit:Int = 8*1024*1024,
    private val report:(String,Int,Int,Long)->Unit = {_,_,_,_->},
) {
    private data class Frame(val bytes:ByteString,val at:Long)
    private val queue = Channel<Frame>(capacity)
    private var bytes = 0
    private var count = 0
    private var aborted = false
    private var peak = 0

    @Synchronized fun offer(data:ByteString):Boolean {
        if (aborted) return false
        if (data.size > byteLimit-bytes || !queue.trySend(Frame(data,System.nanoTime())).isSuccess) {
            aborted = true
            queue.close(LinkClosedException("incoming queue overflow"))
            report("overflow",count,bytes,0)
            return false
        }
        count++
        bytes += data.size
        if (count > peak && (count == 1 || count >= peak*2)) {
            if (count>1) report("peak",count,bytes,0)
            peak = count
        }
        return true
    }

    suspend fun receive():ByteArray {
        val next = queue.receive()
        synchronized(this) {
            if (aborted) throw LinkClosedException("incoming queue overflow")
            count--
            bytes -= next.bytes.size
            val lag = (System.nanoTime()-next.at)/1_000_000
            if (lag >= 100) report("slow",count,bytes,lag)
        }
        return next.bytes.toByteArray()
    }

    fun close(cause:Throwable) { queue.close(cause) }
}
