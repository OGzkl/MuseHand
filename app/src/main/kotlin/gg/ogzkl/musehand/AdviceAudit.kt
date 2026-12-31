package gg.ogzkl.musehand

import gg.ogzkl.musehand.core.command.AdviceSignature
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject

/** Only the final, size-limited reply is eligible. Missing fields stay unknown. */
internal object AdviceAudit {
    fun record(entry: JSONObject, body: JsonObject, sent: Boolean, omitted: Boolean, call: Long, command: String, typedKey: String?) {
        val trimmed = "hints_omitted" in body || omitted
        entry.put("hint_truncated", trimmed)
        for (key in listOf("plan_hint", "batch_hint", "search_hint", "collection_hint")) {
            val hint = body[key] as? JsonObject ?: continue
            val tool = when (key) {
                "collection_hint" -> "list"
                "search_hint" -> "type"
                else -> "run"
            }
            if (entry.has(tool + "_hint_stage")) continue
            val plan = (hint["plan"] as? JsonPrimitive)?.content ?: hint["plan"]?.toString()
            val actions = plan?.let(ExchangeLog::sanitizePlanActions) ?: JSONArray()
            val digest = when (tool) {
                "list" -> (hint["params"] as? JsonObject)?.let(AdviceSignature::list)
                "type" -> typedKey
                else -> plan?.let(AdviceSignature::plan)
            }
            val stage = when (tool) {
                "list" -> "list_read"
                "type" -> {
                    actions.put("FILL")
                    if ((hint["enter"] as? JsonPrimitive)?.booleanOrNull == true) {
                        actions.put("ENTER")
                        "search_fill"
                    } else "fill_only"
                }
                else -> when ((0 until actions.length()).joinToString(",") { actions.getString(it) }) {
                    "FILL,ENTER,SEE" -> "search_fill"
                    "FILL,SEE" -> "live_search_fill"
                    "FILL,FILL" -> "form_fill"
                    "FILL" -> "fill_only"
                    "TAP,SEE" -> "tap_check"
                    else -> "other"
                }
            }
            if (!entry.has("hint_id")) {
                entry.put("hint_id", "HINT_$call").put("hint_kind", key).put("hint_tool", command)
                    .put("hint_actions", actions).put("hint_stage", stage).put("hint_param_digest", digest)
                    .put("hint_queued", sent && !trimmed)
            }
            entry.put(tool + "_hint_stage", stage).put(tool + "_hint_param_digest", digest)
                .put(tool + "_hint_actions", actions)
        }
    }
}
