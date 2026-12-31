// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

import gg.ogzkl.musehand.core.muse.MuseControlFraming
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** `link.result` bodies, and the rule that keeps them inside Muse's 256 KiB control budget. */
object LinkResult {
    private val OPTIONAL_HINT_FIELDS = setOf(
        "plan_hint",
        "batch_hint",
        "collection_hint",
        "search_hint",
        "form_state",
        "collection_progress",
    )

    fun ok(payload: JsonObject): JsonObject = buildJsonObject {
        put("ok", JsonPrimitive(true))
        put("payload", payload)
    }

    fun error(message: String, payload: JsonObject? = null): JsonObject = buildJsonObject {
        put("ok", JsonPrimitive(false))
        put("error", JsonPrimitive(message))
        payload?.let { put("payload", it) }
    }

    /**
     * Fits [result] inside Muse's 256 KiB control budget with strict retention priority (#25):
     * 1) Strip optional advice fields first (`hints_omitted = true`), preserving execution facts, risk, and recovery.
     * 2) Strip inline `data_base64` (`image_omitted = "exceeded_256kb_budget"`).
     * 3) Fall back to a compact budget error so Muse is never left waiting.
     */
    fun fitted(invokeId: String, result: JsonObject): JsonObject {
        val whole = addressed(invokeId, result)
        if (fits(whole)) return whole
        val payload = result["payload"] as? JsonObject
        if (payload != null) {
            var current = payload
            if (OPTIONAL_HINT_FIELDS.any { it in current }) {
                val withoutHints = JsonObject(current.filterKeys { it !in OPTIONAL_HINT_FIELDS } + ("hints_omitted" to JsonPrimitive(true)))
                val trimmedHints = addressed(invokeId, JsonObject(result + ("payload" to withoutHints)))
                if (fits(trimmedHints)) return trimmedHints
                current = withoutHints
            }
            if ("data_base64" in current) {
                val slim = JsonObject(current - "data_base64" + ("image_omitted" to JsonPrimitive("exceeded_256kb_budget")))
                val trimmed = addressed(invokeId, JsonObject(result + ("payload" to slim)))
                if (fits(trimmed)) return trimmed
            }
        }
        return addressed(invokeId, error("result exceeded the 256 KiB control budget"))
    }

    private fun addressed(invokeId: String, result: JsonObject) =
        JsonObject(result + mapOf("method" to JsonPrimitive("link.result"), "id" to JsonPrimitive(invokeId)))

    private fun fits(message: JsonObject) =
        MuseControlFraming.encode(message).size <= MuseControlFraming.MAX_CONTROL_MESSAGE_BYTES
}