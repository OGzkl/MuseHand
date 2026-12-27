package gg.neighbor.musedive

import kotlinx.serialization.json.JsonObject
import org.json.JSONArray
import org.json.JSONObject

/** Only called on the evaluation writer, never edits the wire message. */
internal object ExchangeLog {
    fun redact(text: String) = if (sensitive.containsMatchIn(text)) "[hidden]"
        else privateValue.replace(text.take(16384),"[private]")
    private val sensitive = Regex("""(?i)password|passcode|secret|token|验证码|密码|动态码|校验码|\botp\b|bearer\s|authorization|验证码|認証コード|付款码|收银台|支付密码""")
    private val privateValue = Regex("""(?i)https?://\S+|[\w.+-]+@[\w.-]+\.\w+|(?<!\d)(?:\d[ -]?){6,}|[a-z0-9_-]{32,}""")
    private val omit = setOf("data_base64","vm_image_path","operation_id","resume_from","cookie","authorization","plan","script")
    fun clean(command: String, message: JsonObject, reply: Boolean, aliases: MutableMap<String,String> = mutableMapOf()): JSONObject {
        val raw = JSONObject(message.toString())
        if (reply) raw.remove("id")
        val payload = raw.optJSONObject("payload")
        if (payload?.optBoolean("protected_content")==true || payload?.optBoolean("requires_human")==true ||
            raw.optString("error")=="human_required") {
            return JSONObject().put("redacted","protected")
        }
        fun field(key: String, value: Any, depth: Int): Any {
            if (value is String && key in setOf("observation_id","base_observation_id","since_observation_id",
                    "frame_id","compare_frame_id","operation_id","resume_from","collection_id","item_key")) {
                val group = when {
                    "observation" in key -> "OBS"
                    "frame" in key -> "FRAME"
                    "collection" in key -> "LIST"
                    key=="item_key" -> "CARD"
                    else -> "OP"
                }
                val token = "$group:$value"
                return aliases[token] ?: if (aliases.size>=20000 || value.length>128) "[hidden]"
                    else "${group}_${aliases.size+1}".also { aliases[token]=it }
            }
            if (!reply && command=="phone.run" && key=="plan" && value is String) {
                val allowed = setOf("ADVPILOT","HOME","OPEN","OPEN_PAGE","TAP","FILL","SCROLL","SCROLL_UNTIL",
                    "WAIT_UNTIL","SEE","ENSURE","TYPE","ENTER","BACK","END")
                return value.lineSequence().take(20).joinToString("\n") { line ->
                    line.trim().takeWhile { it.isLetter() || it=='_' }.uppercase().takeIf { it in allowed } ?: "[hidden]"
                }
            }
            if (depth>16 || key.lowercase() in omit || sensitive.containsMatchIn(key) ||
                (!reply && command=="phone.type" && key in setOf("text","value","input")) ||
                (!reply && command=="phone.run" && value is String) ||
                (reply && key=="error")) return "[hidden]"
            return when (value) {
                is JSONObject -> {
                    if (value.optBoolean("password") || value.optBoolean("editable")) return "[field]"
                    val out = JSONObject()
                    for (k in value.keys()) out.put(k,field(k,value.get(k),depth+1))
                    out
                }
                is JSONArray -> JSONArray().also { a ->
                    for (i in 0 until value.length()) a.put(field(key,value.get(i),depth+1))
                }
                is String -> value.lineSequence().joinToString("\n") { line ->
                    if (sensitive.containsMatchIn(line) || line.contains(" inp ")) "[hidden]"
                    else privateValue.replace(line,"[private]")
                }
                else -> value
            }
        }
        return field("",raw,0) as? JSONObject ?: JSONObject().put("redacted",true)
    }
}
