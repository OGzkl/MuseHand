package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

/** Delivery success and a settled page are separate signals. */
internal object ObservationFeedback {
    fun needsFollowup(command: String, response: JsonObject): Boolean {
        val body = response["payload"] as? JsonObject
        val openNeedsRead = command == "phone.open" &&
            (body?.get("settled") != JsonPrimitive(true) || body["truncated"] == JsonPrimitive(true) || "observation_id" !in body)
        return openNeedsRead || response["ok"] != JsonPrimitive(true) ||
            body?.get("settled") == JsonPrimitive(false) || body?.get("page_state") == JsonPrimitive("loading") ||
            body?.get("effect") == JsonPrimitive("pending") || body?.get("resynced") == JsonPrimitive(true)
    }
}
