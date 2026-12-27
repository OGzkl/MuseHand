package gg.neighbor.musedive.core.command

import kotlinx.serialization.json.*

/** Told when Muse starts and ends a command, for the working and finished cues. */
interface CommandListener {
    fun started(command: String) {}
    fun progress(command: String, index: Int, total: Int) {}
    fun finished(command: String, ok: Boolean) {}

    object None : CommandListener
}

internal fun recordResult(result: JsonObject, command: String, arrived: Long, now: Long, queue: Long?, trace: CommandTrace,
    readMs: Long, settleMs: Long, imageMs: Long, uploadMs: Long, steps: List<Long>, visionMs: Long,
    screenReads: Int, captures: Int, encodes: Int, imageBytes: Int, diagnostics: Map<String,String> = emptyMap()): Boolean {
    val ok = result["ok"]?.jsonPrimitive?.boolean == true
    val error = (result["error"] as? JsonPrimitive)?.content
    val elapsed = now - arrived
    val body = result["payload"] as? JsonObject
    val format = listOf("dsl_delta", "screen_dsl", "text_delta", "texts", "cards").firstOrNull { body?.containsKey(it) == true }
    val entry = CommandTrace.Entry(command, ok, CommandTrace.code(if (ok) null else error), elapsed, arrived)
    trace.note(if (queue == null) entry.copy(queueMs = elapsed) else entry.copy(queueMs = queue,
        observationFormat = format.orEmpty(), observationBytes = format?.let { body?.get(it)?.toString()?.toByteArray()?.size } ?: 0,
        optimization = optimizationMetrics(body) + diagnostics + buildMap {
            failureCategory(error)?.let { put("failure_code",it) }
        },
        effect = (body?.get("effect") as? JsonPrimitive)?.content.orEmpty(),
        goalVerified = body?.get("goal_verified") == JsonPrimitive(true), loopWarning = body?.containsKey("loop_warning") == true,
        readMs = readMs, settleMs = settleMs, imageMs = imageMs, uploadMs = uploadMs, steps = steps,
        recovered = body?.get("recovered") == JsonPrimitive(true) || body?.get("via") == JsonPrimitive("launcher_fallback"),
        unverified = body?.get("expect_matched") == JsonPrimitive(false) ||
            (body?.get("expect_matched") != JsonPrimitive(true) &&
                (body?.get("outcome") == JsonPrimitive("foreground_only") || body?.containsKey("loop_warning") == true)),
        visionMs = visionMs, screenReads = screenReads,
        captures = captures, encodes = encodes, imageBytes = imageBytes))
    return ok
}

private fun optimizationMetrics(body: JsonObject?): Map<String,String> = buildMap {
    if (body==null) return@buildMap
    for (k in listOf("pages","moved_pages","scrolls","duplicates","merged","uncertain","remaining_steps","verified_samples"))
        (body[k] as? JsonPrimitive)?.intOrNull?.let { put(k,it.toString()) }
    for (k in listOf("reversed","page_verified","route_available","navigation_verified","already_satisfied","expect_matched","partial","stable_read_reused"))
        (body[k] as? JsonPrimitive)?.booleanOrNull?.let { put(k,it.toString()) }
    for (k in listOf("route","receipt","method","stopped_by"))
        (body[k] as? JsonPrimitive)?.content?.takeIf { it.matches(Regex("[A-Za-z_]{1,36}")) }?.let { put(k,it) }
    if ("crop_dp" in body) put("roi","true")
    (body["cards"] as? JsonArray)?.let { put("cards",it.size.toString()) }
}
