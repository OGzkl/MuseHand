// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.muse

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * A spoken turn with Muse, as the SDK's gadgets take one: a voice note goes up with `POST /chat/stream`, and
 * Muse's replies come back as rows of `POST /chat/subscribe`. Muse answers gadgets in text.
 */
object MuseVoiceNote {
    const val RATE = 16000

    /** The `/chat/stream` body. `mcu-wearable` asks for the short plain replies the SDK's voice gadgets get. */
    fun body(chat: UUID, nodeId: String, pcm16k: ShortArray): ByteArray {
        val dataBytes = pcm16k.size * 2
        val wav = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".encodeToByteArray()).putInt(36 + dataBytes)
        wav.put("WAVEfmt ".encodeToByteArray()).putInt(16).putShort(1).putShort(1)
        wav.putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        wav.put("data".encodeToByteArray()).putInt(dataBytes)
        pcm16k.forEach { wav.putShort(it) }
        val item = buildJsonObject {
            put("type", JsonPrimitive("file"))
            put("mime_type", JsonPrimitive("audio/wav"))
            put("filename", JsonPrimitive("voice_note.wav"))
            put("data_base64", JsonPrimitive(Base64.getEncoder().encodeToString(wav.array())))
        }
        val body = buildJsonObject {
            put("session_id", JsonPrimitive(chat.toString()))
            put("node_id", JsonPrimitive(nodeId))
            put("message", JsonPrimitive(""))
            put("output_modality", JsonPrimitive("text"))
            put("device", JsonPrimitive("mcu-wearable"))
            put("items", JsonArray(listOf(item)))
        }
        return MuseJson.sorted(body).encodeToByteArray()
    }
}

/** Muse's answer to the note: the note's own message id, and the message it continues. */
data class MuseChatAck(val noteId: String, val parentId: String) {
    companion object {
        fun parse(data: ByteArray, chat: UUID? = null): MuseChatAck? {
            val root = MuseJson.parseObject(data) ?: return null
            val fields = root.obj("result") ?: root
            if (chat != null && (fields.boolean("is_thread") != true || fields.string("session_id") != chat.toString())) return null
            val id = fields.string("message_id")?.takeIf { it.isNotEmpty() } ?: return null
            return MuseChatAck(id, fields.string("reply_to_message_id") ?: "")
        }
    }
}

/** One event row of the reply subscription (NDJSON), in the spellings the SDK accepts. */
data class MuseChatRow(
    val event: String = "",
    val messageId: String = "",
    val replyTo: String = "",
    val text: String = "",
    val ready: Boolean = true,
    val turnComplete: Boolean = false,
) {
    companion object {
        fun parse(line: String, chat: UUID? = null): MuseChatRow? {
            val root = MuseJson.parseObject(line) ?: return null
            if (root.string("type") != "event") return null
            val fields = root.obj("payload") ?: root
            if (chat != null) {
                val ids = listOfNotNull(root["session_id"], fields["session_id"])
                if (ids.isEmpty() || ids.any { it != JsonPrimitive(chat.toString()) }) return null
            }
            // The event's name sits beside the payload (as the SDK reads it); some rows carry it inside.
            return MuseChatRow(
                event = root.string("event") ?: root.string("event_name")
                    ?: fields.string("event") ?: fields.string("event_name") ?: "",
                messageId = fields.string("message_id") ?: fields.string("id") ?: "",
                replyTo = fields.string("reply_to_message_id") ?: fields.string("parent_message_id") ?: "",
                text = fields.string("display_text") ?: fields.string("content") ?: fields.string("text") ?: "",
                ready = fields.boolean("display_text_ready") ?: true,
                turnComplete = fields.boolean("turn_complete") == true,
            )
        }
    }
}

/**
 * Which rows are this turn's replies: those to the note (or to the message it continues), and replies without a
 * parent once the note is acknowledged. A reply arrives whole (`message.assistant`, ready) or in pieces
 * (`delta.message_start`, `delta.text_append`..., `delta.message_done`); rows that come before the acknowledgement
 * wait for it. Each finished reply is handed out once.
 */
class MuseChatTurn {
    private class Piece(var replyTo: String = "", val text: StringBuilder = StringBuilder())

    var ack: MuseChatAck? = null
        private set
    var heard = ""
        private set
    private val _replies = mutableListOf<String>()
    val replies: List<String> get() = _replies
    @Volatile var complete = false
        private set
    private var boundReply = false
    private val spoken = linkedSetOf<String>()
    private val early = ArrayDeque<MuseChatRow>()
    private val pieces = LinkedHashMap<String, Piece>()
    private val ignoredMessages = LinkedHashSet<String>()
    @Volatile var lastOwnDeltaSeq = 0
        private set
    val hasPendingDelta: Boolean get() {
        val a = ack ?: return false
        return pieces.values.any { it.replyTo.isEmpty() || it.replyTo == a.noteId || it.replyTo == a.parentId }
    }

    /** The replies that finished before the acknowledgement came. */
    fun acknowledged(ack: MuseChatAck): List<String> {
        this.ack = ack
        val waiting = early.toList()
        early.clear()
        return waiting.mapNotNull { accept(it) }
    }

    /** The reply's text when the row finishes one of this turn's replies. */
    fun accept(row: MuseChatRow): String? {
        val ack = this.ack ?: run {
            early.addLast(row)
            if (early.size > EARLY_ROWS) early.removeFirst()
            return null
        }
        fun ours(replyTo: String) = replyTo.isEmpty() || replyTo == ack.noteId || replyTo == ack.parentId
        val bound = ack.noteId.isNotBlank() && row.replyTo == ack.noteId
        when (row.event) {
            "turn_complete", "turn.complete" -> {
                if (bound && boundReply && row.ready && row.turnComplete && !hasPendingDelta) complete = true
                return null
            }
            "message.user" -> {
                if (row.messageId == ack.noteId || row.messageId == ack.parentId) {
                    val words = row.text.split("\n[file:").first()
                    if (words.isNotEmpty() && words != "[Voice note]") heard = words
                }
                return null
            }
            "delta.message_start", "delta.text_append" -> {
                if (row.messageId.isNotEmpty() && row.messageId in ignoredMessages) return null
                val existing = pieces[row.messageId]
                val effectiveReplyTo = row.replyTo.ifEmpty { existing?.replyTo ?: "" }
                if (effectiveReplyTo.isNotEmpty() && !ours(effectiveReplyTo)) {
                    pieces.remove(row.messageId)
                    if (row.messageId.isNotEmpty()) {
                        if (ignoredMessages.size >= 32) ignoredMessages.firstOrNull()?.let(ignoredMessages::remove)
                        ignoredMessages += row.messageId
                    }
                    return null
                }
                if (effectiveReplyTo.isEmpty() && existing == null && pieces.size >= 8) {
                    pieces.keys.firstOrNull()?.let(pieces::remove)
                }
                if (ours(effectiveReplyTo)) {
                    complete = false
                    lastOwnDeltaSeq++
                }
                val piece = pieces.getOrPut(row.messageId) { Piece() }
                if (effectiveReplyTo.isNotEmpty()) piece.replyTo = effectiveReplyTo
                if (row.event == "delta.text_append") piece.text.append(row.text)
                return null
            }
            "delta.message_done", "message.assistant" -> {
                if (row.event == "message.assistant" && !row.ready) return null
                val wasIgnored = row.messageId.isNotEmpty() && ignoredMessages.remove(row.messageId)
                val piece = pieces.remove(row.messageId)
                if (wasIgnored) return null
                val text = row.text.ifEmpty { piece?.text?.toString() ?: "" }
                val replyTo = row.replyTo.ifEmpty { piece?.replyTo ?: "" }
                if (!ours(replyTo)) return null
                val exact = ack.noteId.isNotBlank() && replyTo == ack.noteId
                if (row.messageId in spoken) {
                    if (boundReply && exact && row.ready && row.turnComplete && !hasPendingDelta &&
                        row.messageId.isNotBlank() && row.messageId == spoken.lastOrNull()) complete = true
                    return null
                }
                if (text.isEmpty()) return null
                boundReply = exact
                complete = exact && row.ready && row.turnComplete && !hasPendingDelta
                spoken += row.messageId
                _replies += text
                return text
            }
            else -> return null
        }
    }

    companion object {
        /** Rows kept while the acknowledgement is on its way; a busy conversation has more, and those are someone else's. */
        const val EARLY_ROWS = 64
    }
}

/** When a spoken turn is over: once speech has been heard and the room has gone quiet again, or at the length limit. */
class VoiceEndDetector(private val rate: Int, private val quietSeconds: Double = QUIET_SECONDS, private val resumedSeconds: Double = RESUMED_SECONDS) {
    var inputLevel = 0f
        private set
    var heardSpeech = false
        private set
    private var noise: Double? = null
    private var candidateSamples = 0
    private var quietSamples = 0
    private var resumed = false
    private var afterPause = false
    val trailingSilence get() = quietSamples
    private var totalSamples = 0

    fun feed(samples: ShortArray): Boolean {
        if (samples.isEmpty()) return false
        totalSamples += samples.size
        // Remove per-block DC bias so hardware mic offset does not pin silence above threshold.
        var sum = 0L
        for (s in samples) sum += s.toInt()
        val mean = sum.toDouble() / samples.size
        var acSum = 0.0
        for (s in samples) acSum += kotlin.math.abs(s.toDouble() - mean)
        val level = acSum / samples.size
        inputLevel = kotlin.math.sqrt(level / (MAX_LEVEL * 4)).toFloat().coerceIn(0f, 1f)
        val threshold = ((noise ?: 0.0) * 2.0).coerceIn(MIN_LEVEL, MAX_LEVEL)
        if (level >= threshold) {
            // One loud 100 ms block may just be the owner tapping the phone.
            if (heardSpeech && quietSamples >= rate * 0.8) afterPause = true
            candidateSamples += samples.size
            if (afterPause && candidateSamples >= rate / 5) resumed = true
            if (candidateSamples >= rate / 5) heardSpeech = true
            quietSamples = 0
        } else if (heardSpeech) {
            // Freeze the background estimate during speech so a pause cannot lower the threshold.
            candidateSamples = 0
            quietSamples += samples.size
        } else {
            candidateSamples = 0
            // Only learn from quieter blocks, without a calibration delay before the first word.
            noise = noise?.let { it * 0.9 + level * 0.1 } ?: level
        }
        // Preserve the chosen pause for short phrases. Allow more time for long, resumed speech.
        val longPhrase = totalSamples-quietSamples>=rate*10 && quietSeconds==FAST_QUIET_SECONDS
        val tail = when {
            resumed -> resumedSeconds
            longPhrase -> BALANCED_QUIET_SECONDS
            quietSeconds==FAST_QUIET_SECONDS && totalSamples-quietSamples in rate/3..rate*2 -> 1.0
            else -> quietSeconds
        }
        return totalSamples >= rate * MAX_SECONDS || quietSamples >= rate * tail
    }

    companion object {
        private const val MIN_LEVEL = 220.0
        private const val MAX_LEVEL = 700.0
        const val QUIET_SECONDS = 2.5
        const val RESUMED_SECONDS = 3.2
        const val BALANCED_QUIET_SECONDS = 1.45
        const val BALANCED_RESUMED_SECONDS = 2.15
        const val FAST_QUIET_SECONDS = 1.15
        const val FAST_RESUMED_SECONDS = 1.75
        const val MAX_SECONDS = 30.0
    }
}

/** User-facing speech pause preference, decoupled from AI action speed so fast control never cuts off speech. */
enum class SpeechPause(val quietSeconds: Double, val resumedSeconds: Double) {
    BRIEF(VoiceEndDetector.FAST_QUIET_SECONDS, VoiceEndDetector.FAST_RESUMED_SECONDS),
    NATURAL(2.0, 2.8),
    PATIENT(2.8, 3.6),
}
