package gg.ogzkl.musehand

import kotlinx.serialization.json.JsonObject
import org.json.JSONArray
import org.json.JSONObject

/** Only called on the evaluation writer, never edits the wire message. */
internal object ExchangeLog {
    fun structure(data: JsonObject): JSONObject {
        val payload = data["payload"] as? JsonObject
        val out = JSONObject().put("fields", data.size)
        if (payload != null) {
            out.put("payload_fields", payload.size)
            for (key in listOf("texts", "cards", "steps", "ocr_pixels")) {
                (payload[key] as? kotlinx.serialization.json.JsonArray)?.let { out.put(key + "_count", it.size) }
            }
        }
        val plan = data["plan"]
        if (plan != null) out.put("actions", sanitizePlanActions((plan as? kotlinx.serialization.json.JsonPrimitive)?.content ?: plan.toString()))
        return out
    }

    fun redact(text: String) = if (sensitive.containsMatchIn(text)) "[hidden]"
        else privateValue.replace(text.take(16384), "[private]")

    private val sensitive = Regex("""(?i)password|passcode|secret|token|验证码|密码|动态码|校验码|\botp\b|bearer\s|authorization|認証コード|付款码|收银台|支付密码""")
    private val privateValue = Regex("""(?i)https?://\S+|[\w.+-]+@[\w.-]+\.\w+|(?<!\d)(?:\d[ -]?){6,}|[a-z0-9_-]{32,}""")
    private val omit = setOf("data_base64", "vm_image_path", "operation_id", "resume_from", "cookie", "authorization", "plan", "script")
    private val allowedActions = setOf(
        "ADVPILOT", "HOME", "OPEN", "OPEN_PAGE", "OPEN_URI", "TAP", "FILL", "SCROLL", "SCROLL_UNTIL",
        "WAIT", "WAIT_UNTIL", "SEE", "EXPECT_GONE", "ENSURE", "TYPE", "ENTER", "BACK", "KEY", "SWIPE", "END",
    )

    /** Extracts only allow-listed action names from a JSON or ADVPILOT plan; never retains parameters (#28). */
    fun sanitizePlanActions(value: Any): JSONArray {
        val out = JSONArray()
        fun addAction(raw: String?) {
            val token = raw?.trim()?.takeWhile { it.isLetter() || it == '_' }?.uppercase().orEmpty()
            out.put(if (token in allowedActions) token else "[hidden]")
        }
        fun extractFromArray(arr: JSONArray) {
            val limit = minOf(arr.length(), 20)
            for (i in 0 until limit) {
                when (val item = arr.opt(i)) {
                    is JSONObject -> {
                        val op = listOf("action", "op", "type", "cmd", "command", "kind")
                            .firstNotNullOfOrNull { k -> item.optString(k).takeIf { it.isNotBlank() } }
                        addAction(op)
                    }
                    is String -> addAction(item)
                    else -> out.put("[hidden]")
                }
            }
        }
        when (value) {
            is JSONArray -> extractFromArray(value)
            is JSONObject -> {
                val steps = value.optJSONArray("steps") ?: value.optJSONArray("plan") ?: value.optJSONArray("actions")
                if (steps != null) extractFromArray(steps) else out.put("[hidden]")
            }
            is String -> {
                val trimmed = value.trim()
                if (trimmed.startsWith("{")) {
                    val parsed = runCatching { JSONObject(trimmed) }.getOrNull()
                    if (parsed != null) return sanitizePlanActions(parsed)
                    out.put("[hidden]")
                } else if (trimmed.startsWith("[")) {
                    val parsed = runCatching { JSONArray(trimmed) }.getOrNull()
                    if (parsed != null) return sanitizePlanActions(parsed)
                    out.put("[hidden]")
                } else {
                    trimmed.lineSequence().take(20).forEach { line -> addAction(line) }
                }
            }
            else -> out.put("[hidden]")
        }
        return out
    }

    fun clean(command: String, message: JsonObject, reply: Boolean, aliases: MutableMap<String, String> = mutableMapOf()): JSONObject {
        val raw = JSONObject(message.toString())
        if (reply) raw.remove("id")
        val payload = raw.optJSONObject("payload")
        if (payload?.optBoolean("protected_content") == true || payload?.optBoolean("requires_human") == true ||
            raw.optString("error") == "human_required"
        ) {
            return JSONObject().put("redacted", "protected")
        }
        fun field(key: String, value: Any, depth: Int): Any {
            if (value is String && key in setOf(
                    "observation_id", "base_observation_id", "since_observation_id",
                    "frame_id", "compare_frame_id", "operation_id", "resume_from", "collection_id", "item_key",
                )
            ) {
                val group = when {
                    "observation" in key -> "OBS"
                    "frame" in key -> "FRAME"
                    "collection" in key -> "LIST"
                    key == "item_key" -> "CARD"
                    else -> "OP"
                }
                val token = "$group:$value"
                return aliases[token] ?: if (aliases.size >= 20000 || value.length > 128) "[hidden]"
                else "${group}_${aliases.size + 1}".also { aliases[token] = it }
            }
            if (!reply && command == "phone.run" && (key == "plan" || key == "steps")) {
                return if (value is String && !value.trimStart().startsWith("{") && !value.trimStart().startsWith("[")) {
                    val actions = sanitizePlanActions(value)
                    (0 until actions.length()).joinToString("\n") { actions.getString(it) }
                } else {
                    sanitizePlanActions(value)
                }
            }
            if (depth > 16 || key.lowercase() in omit || sensitive.containsMatchIn(key) ||
                (!reply && command == "phone.type" && key in setOf("text", "value", "input")) ||
                (!reply && command == "phone.run" && value is String) ||
                (reply && key == "error")
            ) return "[hidden]"
            return when (value) {
                is JSONObject -> {
                    if (value.optBoolean("password") || value.optBoolean("editable")) return "[field]"
                    val out = JSONObject()
                    for (k in value.keys()) out.put(k, field(k, value.get(k), depth + 1))
                    out
                }
                is JSONArray -> JSONArray().also { a ->
                    for (i in 0 until value.length()) a.put(field(key, value.get(i), depth + 1))
                }
                is String -> value.lineSequence().joinToString("\n") { line ->
                    if (sensitive.containsMatchIn(line) || line.contains(" inp ")) "[hidden]"
                    else privateValue.replace(line, "[private]")
                }
                else -> value
            }
        }
        return field("", raw, 0) as? JSONObject ?: JSONObject().put("redacted", true)
    }
}