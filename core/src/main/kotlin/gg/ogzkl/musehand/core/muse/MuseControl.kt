// Portions translated from the Muse Gadget SDK (linux/src/musegadget/link_client.py, commit 6a1630e),
// Copyright (c) Meta Platforms, Inc. and affiliates. Licensed under the Apache License, Version 2.0.
// Modified for MuseHand for Android. See NOTICE and THIRD_PARTY_NOTICES.md.
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.muse

import kotlinx.serialization.json.JsonObject

/** Little-endian u32 length-prefixed JSON messages on `/api/gadget/control`. */
object MuseControlFraming {
    const val MAX_CONTROL_MESSAGE_BYTES = 256 * 1024
    const val MAX_INBOUND_MESSAGE_BYTES = 4 * 1024 * 1024

    fun encode(message: JsonObject): ByteArray = encodeRaw(MuseJson.sorted(message).encodeToByteArray())

    fun encodeRaw(json: ByteArray): ByteArray {
        val n = json.size
        return byteArrayOf(n.toByte(), (n ushr 8).toByte(), (n ushr 16).toByte(), (n ushr 24).toByte()) + json
    }
}

/** Splits the control stream back into JSON objects; a message that is not a JSON object is skipped. */
class MuseControlDecoder {
    private var buf = ByteArray(0)
    private var head = 0
    private var tail = 0

    fun feed(data: ByteArray): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        var offset = 0
        while (offset < data.size) {
            // Fast-reject an oversized frame header when buffer is aligned, before allocating any payload buffer.
            if (head == tail && data.size - offset >= 4) {
                val peekLen = (data[offset].toLong() and 0xFF) or
                    ((data[offset + 1].toLong() and 0xFF) shl 8) or
                    ((data[offset + 2].toLong() and 0xFF) shl 16) or
                    ((data[offset + 3].toLong() and 0xFF) shl 24)
                if (peekLen > MuseControlFraming.MAX_INBOUND_MESSAGE_BYTES) {
                    reset()
                    throw MuseNoiseException.PayloadTooLarge(peekLen.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                }
            }
            // Feed in bounded slices so a multi-frame chunk or malformed header never over-allocates.
            val rem = tail - head
            val maxChunk = MAX_BUFFER_BYTES - rem
            if (maxChunk <= 0) {
                reset()
                throw MuseNoiseException.PayloadTooLarge(MuseControlFraming.MAX_INBOUND_MESSAGE_BYTES + 1)
            }
            val take = minOf(data.size - offset, maxChunk)
            append(data, offset, take)
            offset += take
            drainFrames(out)
        }
        if (data.isEmpty()) drainFrames(out)
        return out
    }

    private fun drainFrames(out: MutableList<JsonObject>) {
        while (tail - head >= 4) {
            val length = (buf[head].toLong() and 0xFF) or
                ((buf[head + 1].toLong() and 0xFF) shl 8) or
                ((buf[head + 2].toLong() and 0xFF) shl 16) or
                ((buf[head + 3].toLong() and 0xFF) shl 24)
            if (length > MuseControlFraming.MAX_INBOUND_MESSAGE_BYTES) {
                reset()
                throw MuseNoiseException.PayloadTooLarge(length.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            }
            val frameLen = 4 + length.toInt()
            if (tail - head < frameLen) break
            val payloadStart = head + 4
            head += frameLen
            if (length == 0L) continue
            val raw = buf.copyOfRange(payloadStart, payloadStart + length.toInt())
            MuseJson.parseObject(raw)?.let(out::add)
        }
        if (head == tail) {
            head = 0
            tail = 0
            if (buf.size > SHRINK_THRESHOLD) buf = ByteArray(0)
        } else if (head > 0 && head >= buf.size / 2) {
            val rem = tail - head
            buf.copyInto(buf, 0, head, tail)
            head = 0
            tail = rem
        }
    }

    private fun reset() {
        buf = ByteArray(0)
        head = 0
        tail = 0
    }

    private fun append(data: ByteArray, offset: Int, len: Int) {
        val rem = tail - head
        if (len > MAX_BUFFER_BYTES - rem) {
            reset()
            throw MuseNoiseException.PayloadTooLarge(MuseControlFraming.MAX_INBOUND_MESSAGE_BYTES + 1)
        }
        val needed = rem + len
        if (buf.size - tail < len) {
            if (buf.size >= needed) {
                buf.copyInto(buf, 0, head, tail)
                head = 0
                tail = rem
            } else {
                var cap = maxOf(256, buf.size)
                while (cap < needed) {
                    val doubled = cap shl 1
                    cap = if (doubled <= 0 || doubled > MAX_BUFFER_BYTES) MAX_BUFFER_BYTES else doubled
                }
                val next = ByteArray(cap)
                if (rem > 0) buf.copyInto(next, 0, head, tail)
                buf = next
                head = 0
                tail = rem
            }
        }
        data.copyInto(buf, tail, offset, offset + len)
        tail += len
    }

    private companion object {
        const val MAX_BUFFER_BYTES = MuseControlFraming.MAX_INBOUND_MESSAGE_BYTES + 4
        const val SHRINK_THRESHOLD = 65_536
    }
}
