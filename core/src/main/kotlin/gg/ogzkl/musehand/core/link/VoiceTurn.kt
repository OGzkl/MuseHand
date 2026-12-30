// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

import gg.ogzkl.musehand.core.muse.MuseChatAck
import gg.ogzkl.musehand.core.muse.MuseChatRow
import gg.ogzkl.musehand.core.muse.MuseChatTurn
import gg.ogzkl.musehand.core.muse.MuseHeader
import gg.ogzkl.musehand.core.muse.MuseServiceFrame
import gg.ogzkl.musehand.core.muse.MuseServiceFrame.Payload
import gg.ogzkl.musehand.core.muse.MuseVoiceNote
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A spoken turn over the gadget's own session (MuseVoice.kt has the formats): the reply subscription opens first,
 * then the note goes up; each finished reply goes to [onReply] as it arrives. Muse may call this phone's tools
 * while it works on the turn; those run as usual.
 */
class VoiceTurn(
    private val session: GadgetSession,
    private val onHeard: (String) -> Unit,
    private val onReply: (String) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val newRequestId: () -> String = { "musehand-" + UUID.randomUUID() },
    private val onAccepted: () -> Unit = {},
    private val keepListening: () -> Boolean = { false },
    private val milestone: (String) -> Unit = {},
) {
    sealed class Outcome {
        data class Replied(val count: Int) : Outcome()
        data object NoReply : Outcome()
        data class Failed(val reason: Failure, val httpStatus: Int = 0) : Outcome()
    }

    enum class Failure { SUBSCRIBE, SEND, NO_ANSWER, REFUSED }

    private val turn = MuseChatTurn()
    private val lineBuffer = NdjsonBuffer()

    /**
     * A `/chat/subscribe` stream opened while the owner is still speaking so the reply handshake finishes
     * before the voice note is ready. Zero side effects on Muse: closed cleanly if nothing is sent.
     */
    class Preopened internal constructor(
        val session: GadgetSession,
        val chat: UUID,
        internal val id: Long,
        internal val status: CompletableDeferred<Int>,
    ) {
        private val lock = Any()
        private val buffered = ArrayList<MuseServiceFrame>()
        private var sink: ((MuseServiceFrame) -> Unit)? = null
        @Volatile private var closed = false
        val isOpen: Boolean get() = !closed

        internal fun deliver(frame: MuseServiceFrame) {
            val target = synchronized(lock) {
                if (closed) return
                when (val p = frame.payload) {
                    is Payload.Response -> status.complete(p.response.status)
                    is Payload.Reset -> status.complete(0)
                    else -> Unit
                }
                val s = sink
                if (s == null) buffered += frame
                s
            }
            target?.invoke(frame)
        }

        internal fun attach(handler: (MuseServiceFrame) -> Unit): Boolean {
            val replay = synchronized(lock) {
                if (closed || sink != null) return false
                sink = handler
                buffered.toList().also { buffered.clear() }
            }
            replay.forEach(handler)
            return true
        }

        suspend fun close(reason: String = "preopen unused") {
            val shouldClose = synchronized(lock) {
                if (closed) false else {
                    closed = true
                    buffered.clear()
                    sink == null
                }
            }
            if (shouldClose) runCatching { session.closeStream(id, reason) }
        }
    }

    private var heardShown = ""
    @Volatile private var subscribed = true
    @Volatile private var lastReplyAt: Long? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private class Subscription(val id: Long, val status: CompletableDeferred<Int>)

    private fun handleStreamFrame(frame: MuseServiceFrame, chat: UUID, status: CompletableDeferred<Int>) {
        synchronized(this) {
            when (val p = frame.payload) {
                is Payload.Response -> {
                    if (p.response.status in 200..299) take(p.response.body, chat)
                    subscribed = p.response.status in 200..299 && !p.response.endBody
                    status.complete(p.response.status)
                }
                is Payload.Body -> {
                    if (subscribed) take(p.chunk.data, chat)
                    if (p.chunk.endBody) subscribed = false
                }
                is Payload.Reset -> {
                    subscribed = false
                    status.complete(0)
                }
                is Payload.Request, null -> Unit
            }
        }
        wake.trySend(Unit)
    }

    private suspend fun subscribe(chat: UUID): Subscription? {
        val status = CompletableDeferred<Int>()
        val data = """{"session_id":"$chat"}""".encodeToByteArray()
        subscribed = true
        val id = session.openStream("POST", "/chat/subscribe", data, headers("application/x-ndjson")) { frame ->
            handleStreamFrame(frame, chat, status)
        } ?: return null
        return Subscription(id, status)
    }

    suspend fun run(chat: UUID, nodeId: String, pcm: ShortArray, preopened: Preopened? = null): Outcome =
        exchange(chat, MuseVoiceNote.body(chat, nodeId, pcm), preopened)

    suspend fun runText(chat: UUID, nodeId: String, text: String): Outcome {
        require(text.isNotBlank())
        val body = buildJsonObject {
            put("session_id", chat.toString())
            put("device_id", nodeId)
            put("message", text)
            put("output_modality", "text")
        }
        return exchange(chat, body.toString().encodeToByteArray())
    }

    private suspend fun exchange(chat: UUID, body: ByteArray, preopened: Preopened? = null): Outcome {
        require(chat.version() == 4 && chat.variant() == 2)
        subscribed = true
        milestone("subscription_start")
        var subscription = preopened?.takeIf { it.session === session && it.chat == chat && it.isOpen }?.let { pre ->
            if (pre.attach { frame -> handleStreamFrame(frame, chat, pre.status) }) {
                milestone("preopen_hit")
                Subscription(pre.id, pre.status)
            } else null
        } ?: subscribe(chat) ?: run {
            milestone("subscription_failed")
            return Outcome.Failed(Failure.SUBSCRIBE)
        }
        try {
            val status = withTimeoutOrNull(ACK_TIMEOUT_MS) { subscription.status.await() } ?: 0
            val fresh = status == 404
            if (!fresh && !subscribed) return Outcome.Failed(Failure.SUBSCRIBE, status)
            if (!fresh && status !in 200..299) return Outcome.Failed(Failure.SUBSCRIBE, status)
            milestone(if(fresh) "subscription_new_chat" else "subscription_ready")
            val startInvocations = session.invocations.started.get()
            var seenCompleted = session.invocations.completed.get()
            val reply = session.request("POST", "/chat/stream", body, headers = headers("application/json"), timeoutMs = ACK_TIMEOUT_MS)
                ?: return Outcome.Failed(Failure.NO_ANSWER)
            val ack = MuseChatAck.parse(reply.body, chat)
            if (reply.status !in 200..299 || ack == null) return Outcome.Failed(Failure.REFUSED, reply.status)
            milestone("ack")
            onAccepted()
            // Muse creates an unknown side chat on the first note. Retry only the subscription.
            if (fresh) {
                session.closeStream(subscription.id, "new side chat")
                subscription = subscribe(chat) ?: return Outcome.Failed(Failure.SUBSCRIBE)
                val reopened = withTimeoutOrNull(ACK_TIMEOUT_MS) { subscription.status.await() } ?: 0
                if (reopened !in 200..299) return Outcome.Failed(Failure.SUBSCRIBE, reopened)
                milestone("subscription_ready")
            }
            synchronized(this) {
                val early = turn.acknowledged(ack)
                showHeard()
                early.forEach(::reply)
            }
            val began = nowMs()
            var holding=false
            var lastBusy:Long?=null
            coroutineScope {
                val watcher = launch {
                    session.invocationIdle.collect { wake.trySend(Unit) }
                }
                try {
                    while (subscribed) {
                        val last = lastReplyAt
                        val now=nowMs()
                        val busy=session.activeInvocations.get()!=0
                        val curCompleted=session.invocations.completed.get()
                        val hadInvocations=session.invocations.started.get()>startInvocations || busy
                        if (busy || curCompleted>seenCompleted) {
                            if(holding) milestone("subscription_resumed")
                            holding=false
                            lastBusy=now
                            seenCompleted=curCompleted
                        }
                        val settleWindow = when {
                            synchronized(this@VoiceTurn) { turn.replies.size > 1 } -> SETTLE_AFTER_REPLY_MS
                            hadInvocations -> ACTION_REPLY_SETTLE_MS
                            else -> TEXT_ONLY_SETTLE_MS
                        }
                        val remaining=if (last==null) REPLY_TIMEOUT_MS-(now-began)
                            else minOf(REPLY_TIMEOUT_MS-(now-last), settleWindow-(now-maxOf(last,lastBusy ?: last)))
                        // A complete message is not necessarily the last message of the turn.
                        if (last!=null && turn.complete && !busy) break
                        if (remaining<=0) {
                            if(last==null || now-last>=REPLY_TIMEOUT_MS || now-began>=REPLY_TIMEOUT_MS ||
                                !hadInvocations || !keepListening() || (!busy && now-(lastBusy ?: last)>=PENDING_GOAL_MS)) break
                            if(!busy && !holding) {
                                holding=true
                                milestone("subscription_extended")
                            }
                        }
                        withTimeoutOrNull(if(remaining<=0) POLL_MS else minOf(POLL_MS, remaining)) { wake.receive() }
                    }
                } finally {
                    watcher.cancel()
                }
            }
            lastReplyAt?.let { milestone("reply_tail_ms=${(nowMs() - it).coerceAtLeast(0L)}") }
            milestone(when {
                turn.complete && session.activeInvocations.get()==0 -> "bound_complete"
                !subscribed -> "stream_ended"
                lastReplyAt == null -> "no_reply"
                else -> "quiet_window"
            })
            val count = synchronized(this) { turn.replies.size }
            return if (count == 0) Outcome.NoReply else Outcome.Replied(count)
        } finally {
            milestone("subscription_closed")
            session.closeStream(subscription.id, "turn over")
        }
    }

    private fun take(data: ByteArray, chat: UUID) {
        if (data.isEmpty()) return
        val ok = lineBuffer.feed(data) { line ->
            MuseChatRow.parse(line, chat)?.let { row ->
                turn.accept(row)?.let(::reply)
            }
            showHeard()
        }
        if (!ok) {
            subscribed = false
            milestone("ndjson_overflow_${data.size}")
        }
    }

    private fun reply(text: String) {
        lastReplyAt = nowMs()
        onReply(text)
    }

    private fun showHeard() {
        if (turn.heard.isNotEmpty() && turn.heard != heardShown) {
            heardShown = turn.heard
            onHeard(turn.heard)
        }
    }

    private fun headers(accept: String) = listOf(
        MuseHeader("x-request-id", newRequestId()),
        MuseHeader("x-app-id", "hatch-web"),
        MuseHeader("content-type", "application/json"),
        MuseHeader("accept", accept),
    )

    companion object {
        /** How long Muse may take to acknowledge the note. */
        const val ACK_TIMEOUT_MS = 20_000L
        /** How long Muse may take to start answering. */
        const val REPLY_TIMEOUT_MS = 60_000L
        /** Quiet after Muse's last reply that ends the turn: adaptive by single text / post-action / multi-part. */
        const val TEXT_ONLY_SETTLE_MS = 1_200L
        const val ACTION_REPLY_SETTLE_MS = 1_600L
        const val SETTLE_AFTER_REPLY_MS = 4_000L
        const val PENDING_GOAL_MS = 11_000L
        const val POLL_MS = 200L

        /** Pre-open `/chat/subscribe` in parallel with recording to remove one RTT after speech ends. */
        suspend fun preopen(
            session: GadgetSession,
            chat: UUID,
            newRequestId: () -> String = { "musehand-" + UUID.randomUUID() },
        ): Preopened? {
            if (chat.version() != 4 || chat.variant() != 2 || !session.isRegistered) return null
            val status = CompletableDeferred<Int>()
            val data = """{"session_id":"$chat"}""".encodeToByteArray()
            val hdrs = listOf(
                MuseHeader("x-request-id", newRequestId()),
                MuseHeader("x-app-id", "hatch-web"),
                MuseHeader("content-type", "application/json"),
                MuseHeader("accept", "application/x-ndjson"),
            )
            var holder: Preopened? = null
            val early = ArrayList<MuseServiceFrame>()
            val initLock = Any()
            val id = session.openStream("POST", "/chat/subscribe", data, hdrs) { frame ->
                val target = synchronized(initLock) {
                    val h = holder
                    if (h == null) early += frame
                    h
                }
                target?.deliver(frame)
            } ?: return null
            val created = Preopened(session, chat, id, status)
            val replay = synchronized(initLock) {
                holder = created
                early.toList().also { early.clear() }
            }
            replay.forEach(created::deliver)
            return created
        }
    }
}
