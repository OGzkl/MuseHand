// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

/**
 * Bounded cursor-based byte buffer for incremental NDJSON line decoding.
 * Enforces a hard cumulative line budget and overflow-safe capacity growth so malformed
 * or newline-free streams cannot grow heap memory unboundedly.
 */
internal class NdjsonBuffer(val maxLineBytes: Int = MAX_LINE_BYTES) {
    private var buf = ByteArray(0)
    private var head = 0
    private var tail = 0

    val bufferedBytes: Int get() = tail - head

    fun reset() {
        buf = ByteArray(0)
        head = 0
        tail = 0
    }

    /**
     * Appends [data] and invokes [onLine] for each complete `\n`-delimited line.
     * Returns `false` (and releases internal storage) if any incomplete line exceeds [maxLineBytes].
     */
    fun feed(data: ByteArray, onLine: (String) -> Unit): Boolean {
        if (data.isEmpty()) return true
        var offset = 0
        val nlByte = '\n'.code.toByte()
        while (offset < data.size) {
            val rem = tail - head
            val available = maxLineBytes - rem
            // Scan incoming slice for next newline up to available budget + 1 (the '\n' itself).
            var nlPos = -1
            val scanLimit = minOf(data.size, offset + available + 1)
            for (p in offset until scanLimit) {
                if (data[p] == nlByte) {
                    nlPos = p
                    break
                }
            }
            if (nlPos >= 0) {
                val pieceLen = nlPos - offset
                if (rem == 0) {
                    onLine(data.decodeToString(offset, nlPos))
                } else {
                    if (!appendChecked(data, offset, pieceLen)) {
                        reset()
                        return false
                    }
                    val line = buf.decodeToString(head, tail)
                    head = 0
                    tail = 0
                    if (buf.size > SHRINK_THRESHOLD) buf = ByteArray(0)
                    onLine(line)
                }
                offset = nlPos + 1
            } else {
                val trailingLen = data.size - offset
                if (trailingLen > available || !appendChecked(data, offset, trailingLen)) {
                    reset()
                    return false
                }
                offset = data.size
            }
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
        return true
    }

    private fun appendChecked(src: ByteArray, srcOffset: Int, len: Int): Boolean {
        if (len <= 0) return true
        val rem = tail - head
        if (len > maxLineBytes - rem) return false
        val needed = rem + len
        if (buf.size - tail < len) {
            if (buf.size >= needed) {
                buf.copyInto(buf, 0, head, tail)
            } else {
                var cap = maxOf(512, buf.size)
                while (cap < needed) {
                    val doubled = cap shl 1
                    cap = if (doubled <= 0 || doubled > maxLineBytes) maxLineBytes else doubled
                }
                val next = ByteArray(cap)
                if (rem > 0) buf.copyInto(next, 0, head, tail)
                buf = next
            }
            head = 0
            tail = rem
        }
        src.copyInto(buf, tail, srcOffset, srcOffset + len)
        tail += len
        return true
    }

    companion object {
        const val MAX_LINE_BYTES = 512 * 1024
        private const val SHRINK_THRESHOLD = 65_536
    }
}
