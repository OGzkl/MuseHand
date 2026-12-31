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
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
    private val finalObservation: () -> Boolean = { false },
    private val subscriptionNeed: (() -> SubscriptionNeed)? = null,
) {
    sealed class Outcome {
        data class Replied(val count: Int) : Outcome()
        data object NoReply : Outcome()
        data class Failed(val reason: Failure, val httpStatus: Int = 0) : Outcome()
    }

    enum class Failure { SUBSCRIBE, SEND, NO_ANSWER, REFUSED }

    private val turn = MuseChatTurn()
    private val lineBuffer = NdjsonBuffer()

    class Preopened internal constructor(
        val session: GadgetSession,
        val chat: UUID,
        internal val id: Long,
        internal val status: CompletableDeferred<Int>,
        internal val queue: PreopenQueue,
    ) {
        val isOpen: Boolean get() = queue.isOpen && !session.isClosed
        internal fun deliver(frame: MuseServiceFrame) = queue.deliver(frame)
        internal fun onSessionClosed() = queue.onSessionClosed()
        internal fun attach(handler: (MuseServiceFrame) -> Unit, onClose: () -> Unit = {}): Boolean =
            queue.attach(handler, onClose)

        suspend fun close(reason: String = "preopen unused") {
            if (queue.closeUnused()) runCatching { session.closeStream(id, reason) }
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

    private fun onStreamClosed(status: CompletableDeferred<Int>) {
        synchronized(this) {
            subscribed = false
            status.complete(0)
        }
        wake.trySend(Unit)
    }

    private suspend fun subscribe(chat: UUID): Subscription? {
        val status = CompletableDeferred<Int>()
        val data = """{"session_id":"$chat"}""".encodeToByteArray()
        subscribed = true
        val id = session.openStream(
            "POST", "/chat/subscribe", data, headers("application/x-ndjson"),
            onClose = { onStreamClosed(status) },
        ) { frame ->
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

    private fun resolveNeed(): SubscriptionNeed =
        subscriptionNeed?.invoke() ?: if (keepListening()) SubscriptionNeed.PENDING_EVIDENCE else SubscriptionNeed.NONE

    private suspend fun exchange(chat: UUID, body: ByteArray, preopened: Preopened? = null): Outcome {
        require(chat.version() == 4 && chat.variant() == 2)
        subscribed = true
        milestone("subscription_start")
        var subscription = preopened?.takeIf { it.session === session && it.chat == chat && it.isOpen }?.let { pre ->
            if (pre.attach({ frame -> handleStreamFrame(frame, chat, pre.status) }, { onStreamClosed(pre.status) })) {
                milestone("preopen_hit")
                Subscription(pre.id, pre.status)
            } else {
                if (pre.queue.overflowed) milestone("preopen_overflow")
                null
            }
        } ?: subscribe(chat) ?: run {
            milestone("subscription_failed")
            return Outcome.Failed(Failure.SUBSCRIBE)
        }
        try {
            val status = withTimeoutOrNull(ACK_TIMEOUT_MS) { subscription.status.await() } ?: 0
            val fresh = status == 404
            if (!fresh && !subscribed) return Outcome.Failed(Failure.SUBSCRIBE, status)
            if (!fresh && status !in 200..299) return Outcome.Failed(Failure.SUBSCRIBE, status)
            milestone(if (fresh) "subscription_new_chat" else "subscription_ready")
            val startInvocations = session.invocations.started.get()
            var seenCompleted = session.invocations.completed.get()
            val reply = session.request("POST", "/chat/stream", body, headers = headers("application/json"), timeoutMs = ACK_TIMEOUT_MS)
                ?: return Outcome.Failed(Failure.NO_ANSWER)
            val ack = MuseChatAck.parse(reply.body, chat)
            if (reply.status !in 200..299 || ack == null) return Outcome.Failed(Failure.REFUSED, reply.status)
            milestone("ack")
            onAccepted()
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
            var holding = false
            var lastBusy: Long? = null
            var lastDeltaSeq = 0
            var lastDeltaAt: Long? = null
            var stopReason: String? = null
            var capped = false
            coroutineScope {
                val watcher = launch {
                    session.invocationIdle.collect { wake.trySend(Unit) }
                }
                try {
                    while (subscribed) {
                        val last = lastReplyAt
                        val now = nowMs()
                        val busy = session.activeInvocations.get() != 0
                        val curCompleted = session.invocations.completed.get()
                        val hadInvocations = session.invocations.started.get() > startInvocations || busy
                        if (busy || curCompleted > seenCompleted) {
                            if (holding) milestone("subscription_resumed")
                            holding = false
                            lastBusy = now
                            seenCompleted = curCompleted
                        }
                        val (replyCount, deltaActive, deltaSeq) = synchronized(this@VoiceTurn) {
                            Triple(turn.replies.size, turn.hasPendingDelta, turn.lastOwnDeltaSeq)
                        }
                        if (deltaSeq != lastDeltaSeq) {
                            lastDeltaSeq = deltaSeq
                            lastDeltaAt = now
                        }
                        val need = resolveNeed()
                        val action = VoiceTurnSubscriptionPolicy.evaluate(
                            VoiceTurnSubscriptionPolicy.State(
                                beganMs = began, nowMs = now, lastReplyMs = last, lastBusyMs = lastBusy,
                                replyCount = replyCount, turnComplete = turn.complete, busy = busy,
                                hadInvocations = hadInvocations, need = need, finalObservation = finalObservation(),
                                streamingDeltaActive = deltaActive, lastDeltaMs = lastDeltaAt,
                            )
                        )
                        when (action) {
                            is VoiceTurnSubscriptionPolicy.Action.Stop -> {
                                stopReason = action.reason
                                capped = action.capped
                                break
                            }
                            is VoiceTurnSubscriptionPolicy.Action.Wait -> {
                                if (action.extended && !busy && !holding) {
                                    holding = true
                                    milestone("subscription_extended")
                                    milestone("hold_" + need.name.lowercase())
                                }
                                withTimeoutOrNull(action.waitMs) { wake.receive() }
                            }
                        }
                    }
                } finally {
                    watcher.cancel()
                }
            }
            lastReplyAt?.let { milestone("reply_tail_ms=${(nowMs() - it).coerceAtLeast(0L)}") }
            milestone(when {
                capped -> "subscription_cap_reached"
                stopReason == "bound_complete" || (turn.complete && session.activeInvocations.get() == 0) -> "bound_complete"
                !subscribed -> "stream_ended"
                lastReplyAt == null -> "no_reply"
                else -> "quiet_window"
            })
            val count = synchronized(this) { turn.replies.size }
            return if (count == 0) Outcome.NoReply else Outcome.Replied(count)
        } finally {
            milestone("subscription_closing")
            session.closeStream(subscription.id, "turn over")
            milestone("subscription_closed")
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
        const val ACK_TIMEOUT_MS = 20_000L
        const val REPLY_TIMEOUT_MS = VoiceTurnSubscriptionPolicy.REPLY_TIMEOUT_MS
        const val TEXT_ONLY_SETTLE_MS = VoiceTurnSubscriptionPolicy.TEXT_ONLY_SETTLE_MS
        const val ACTION_REPLY_SETTLE_MS = VoiceTurnSubscriptionPolicy.ACTION_REPLY_SETTLE_MS
        const val SETTLE_AFTER_REPLY_MS = VoiceTurnSubscriptionPolicy.SETTLE_AFTER_REPLY_MS
        const val PRE_TOOL_GRACE_MS = VoiceTurnSubscriptionPolicy.PRE_TOOL_GRACE_MS
        const val PENDING_GOAL_MS = VoiceTurnSubscriptionPolicy.PENDING_GOAL_MS
        const val ACTIVE_WORK_HARD_CAP_MS = VoiceTurnSubscriptionPolicy.ACTIVE_WORK_HARD_CAP_MS
        const val POLL_MS = VoiceTurnSubscriptionPolicy.POLL_MS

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
            var overflowed = false
            val queue = PreopenQueue(status, onOverflow = { overflowed = true })
            val id = session.openStream(
                "POST", "/chat/subscribe", data, hdrs,
                onClose = { queue.onSessionClosed() },
            ) { frame ->
                queue.deliver(frame)
            } ?: return null
            if (overflowed || !queue.isOpen) {
                runCatching { session.closeStream(id, "preopen overflow") }
                return null
            }
            return Preopened(session, chat, id, status, queue)
        }
    }
}