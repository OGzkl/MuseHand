// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/** Reading tool parameters as the iPhone does: numbers must be JSON numbers, flags JSON booleans. */
class Params(private val raw: JsonObject) {
    // Muse sometimes sends the JSON value directly despite the string schema.
    internal fun planText(): String? = when (val plan = raw["plan"]) {
        is kotlinx.serialization.json.JsonArray, is JsonObject -> plan.toString()
        else -> string("plan")
    }

    fun has(key: String) = key in raw
    fun string(key: String): String? = (raw[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun number(key: String): Double? = (raw[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull

    fun int(key: String): Int? = number(key)?.toInt()

    fun flag(key: String): Boolean? = (raw[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    /** A non-blank label, trimmed. */
    fun label(): String? = string("label")?.trim()?.ifEmpty { null }
}
