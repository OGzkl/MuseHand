// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Exact zero-allocation UTF-8 byte-length estimator for compact `kotlinx.serialization.json` output. */
internal object Utf8Length {
    fun jsonBytes(element: JsonElement): Int = when (element) {
        is JsonPrimitive -> if (element.isString) quotedJsonStringBytes(element.content) else utf8Bytes(element.content)
        is JsonArray -> {
            var total = 2
            for (i in element.indices) {
                if (i > 0) total++
                total += jsonBytes(element[i])
            }
            total
        }
        is JsonObject -> {
            var total = 2
            var first = true
            for ((k, v) in element) {
                if (!first) total++
                first = false
                total += quotedJsonStringBytes(k) + 1 + jsonBytes(v)
            }
            total
        }
    }

    fun quotedJsonStringBytes(s: String): Int {
        var total = 2 // surrounding quotes
        var i = 0
        val len = s.length
        while (i < len) {
            val c = s[i]
            val code = c.code
            when {
                code < 0x80 -> {
                    total += when (c) {
                        '"', '\\', '\b', '\u000C', '\n', '\r', '\t' -> 2
                        else -> if (code < 0x20) 6 else 1
                    }
                    i++
                }
                code < 0x800 -> {
                    total += 2
                    i++
                }
                c.isHighSurrogate() && i + 1 < len && s[i + 1].isLowSurrogate() -> {
                    total += 4
                    i += 2
                }
                else -> {
                    total += 3
                    i++
                }
            }
        }
        return total
    }

    /** Truncates [text] to at most [maxChars] UTF-16 units without splitting a surrogate pair. */
    fun safeTake(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (end > 0 && text[end - 1].isHighSurrogate()) end--
        return text.substring(0, end)
    }

    fun utf8Bytes(s: String): Int {
        var total = 0
        var i = 0
        val len = s.length
        while (i < len) {
            val c = s[i]
            val code = c.code
            when {
                code < 0x80 -> { total += 1; i++ }
                code < 0x800 -> { total += 2; i++ }
                c.isHighSurrogate() && i + 1 < len && s[i + 1].isLowSurrogate() -> { total += 4; i += 2 }
                else -> { total += 3; i++ }
            }
        }
        return total
    }
}
