package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

/** One previous complete observation. Patches replace a range of zero-based lines.
 * Every ref (even an unchanged line) belongs to the new observation. */
internal class DslHistory(private val clock: Clock) {
    private data class Base(val id: String, val key: String, val time: Long, val lines: List<String>)
    private var base: Base? = null
    fun clear() { base = null }

    fun update(params: Params, key: String, out: MutableMap<String, JsonElement>) {
        val old = base
        clear()
        val id = (out["observation_id"] as? JsonPrimitive)?.content ?: return
        if (key.isEmpty() || out["truncated"] != JsonPrimitive(false)) return
        val full = out["screen_dsl"] as? JsonPrimitive ?: return
        val lines = if (full.content.isEmpty()) emptyList() else full.content.split('\n')
        val now = clock.nowMs()
        base = Base(id, key, now, lines)
        if (old == null || old.key != key || old.id != params.string("since_observation_id") ||
            now - old.time !in 0..10000L) return
        val n = minOf(lines.size, old.lines.size)
        var start = 0
        while (start < n && lines[start] == old.lines[start]) start++
        var tail = 0
        while (start + tail < n && lines[lines.lastIndex - tail] == old.lines[old.lines.lastIndex - tail]) tail++
        val patch = buildJsonObject {
            put("base_observation_id", old.id)
            put("start", start)
            put("delete", old.lines.size - start - tail)
            put("insert", JsonArray(lines.subList(start, lines.size - tail).map(::JsonPrimitive)))
        }
        // Bound work on complete rewrites. Quoted keys differ by one byte.
        if (start==0 && tail==0 && lines.isNotEmpty()) return
        if (patch.toString().toByteArray().size >= full.toString().toByteArray().size) return
        out.remove("screen_dsl")
        out["dsl_delta"] = patch
    }
}
