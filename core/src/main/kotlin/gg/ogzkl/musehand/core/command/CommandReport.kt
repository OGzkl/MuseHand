package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

/** Told when Muse starts and ends a command, for the working and finished cues. */
interface CommandListener {
    fun started(command: String) {}
    fun progress(command: String, index: Int, total: Int) {}
    fun finished(command: String, ok: Boolean) {}

    // A completion belongs to the task active at admission, even after queue cancellation.
    fun admit(command: String, target: Int): (CommandTrace.Entry?) -> Unit {
        started(command)
        return { finished(command, it?.ok == true) }
    }

    object None : CommandListener
}

/** Stable business target identity independent of ephemeral refs / observation_id (#12). */
internal fun targetIdentity(command: String, params: JsonObject): String {
    fun s(k: String) = (params[k] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
    val semantic = listOfNotNull(
        s("label")?.let { "label:$it" },
        s("resource_id")?.let { "rid:$it" },
        s("text")?.let { "text:${it.take(32)}" },
        s("package")?.let { "pkg:$it" },
        s("app")?.let { "app:$it" },
        s("page")?.let { "page:$it" },
        s("uri")?.let { "uri:${it.take(48)}" },
        s("direction")?.let { "dir:$it" },
        s("container")?.let { "ctr:${it.take(32)}" },
    )
    if (semantic.isNotEmpty()) return "$command|${semantic.joinToString("|")}"
    val x = (params["x"] as? JsonPrimitive)?.doubleOrNull?.let { (it / 24.0).toInt() }
    val y = (params["y"] as? JsonPrimitive)?.doubleOrNull?.let { (it / 24.0).toInt() }
    if (x != null && y != null) return "$command|pt:$x,$y"
    return "$command|generic"
}

/** Pair each admission with its own completion, including timeouts and cancelled queue waits. */
internal suspend fun CommandListener.tracked(command: String, params: JsonObject,
    run: suspend ((CommandTrace.Entry) -> Unit) -> JsonObject): JsonObject {
    val businessKey = targetIdentity(command, params)
    val target = businessKey.hashCode()
    val finish = admit(command, target)
    var entry: CommandTrace.Entry? = null
    return try { run { entry = it } } finally {
        val tagged = entry?.let { e ->
            val delivery = e.optimization["delivery"]
            val stage = when {
                e.ok -> "succeeded"
                delivery == "not_sent" || e.optimization["error_class"] in setOf("stale", "ambiguous", "focus", "not_editable", "missing_observation", "invalid_plan", "missing_argument") -> "pre_input_rejected"
                else -> "executed_unknown"
            }
            e.copy(optimization = e.optimization + mapOf("business_target" to businessKey, "delivery_stage" to stage))
        }
        finish(tagged)
    }
}

internal class CaptureStats {
    var visionMs = 0L
    var imageMs = 0L
    var encodes = 0
    var captures = 0
    var imageBytes = 0

    suspend fun capture(device: PhoneActions, request: ShotRequest, clock: Clock): Screenshot {
        val start = clock.nowMs()
        return try {
            device.screenshot(request).also {
                visionMs += request.vision?.elapsed ?: 0L
                if (it is Screenshot.Local) captures += it.captures
                if (it is Screenshot.Jpeg) {
                    encodes += it.encodes
                    captures += it.captures
                    imageBytes += it.bytes.size
                }
            }
        } finally { imageMs += clock.nowMs() - start }
    }
}

internal fun recordResult(result: JsonObject, command: String, arrived: Long, now: Long, queue: Long?, trace: CommandTrace,
    readMs: Long, settleMs: Long, imageMs: Long, uploadMs: Long, steps: List<Long>, visionMs: Long,
    screenReads: Int, captures: Int, encodes: Int, imageBytes: Int, diagnostics: Map<String,String> = emptyMap()): CommandTrace.Entry {
    val ok = result["ok"]?.jsonPrimitive?.boolean == true
    val error = (result["error"] as? JsonPrimitive)?.content
    val elapsed = now - arrived
    val body = result["payload"] as? JsonObject
    val format = listOf("dsl_delta", "screen_dsl", "text_delta", "texts", "cards").firstOrNull { body?.containsKey(it) == true }
    val entry = CommandTrace.Entry(command, ok, CommandTrace.code(if (ok) null else error), elapsed, arrived)
    val recorded = if (queue == null) entry.copy(queueMs = elapsed) else entry.copy(queueMs = queue,
        observationFormat = format.orEmpty(), observationBytes = format?.let { body?.get(it)?.toString()?.toByteArray()?.size } ?: 0,
        optimization = optimizationMetrics(body) + diagnostics + buildMap {
            val reason = (body?.get("reason") as? JsonPrimitive)?.content
            if (command == "phone.run" && !ok && reason != null && reason.matches(Regex("[a-zA-Z]{1,32}")))
                put("failure_code", "plan_$reason")
            else failureCategory(error)?.let { put("failure_code",it) }
        if(!ok && error!=null) put("error_class",when {
            "coordinates require observation_id" in error -> "missing_observation"
            "invalid plan" in error -> "invalid_plan"
            "focus" in error -> "focus"
            "editable" in error -> "not_editable"
            "stale" in error -> "stale"
            "ref requires" in error -> "ref_parameters"
            "ambiguous" in error -> "ambiguous"
            "missing" in error -> "missing_argument"
            else -> "other"
        })
        },
        effect = (body?.get("effect") as? JsonPrimitive)?.content.orEmpty(),
        goalVerified = body?.get("goal_verified") == JsonPrimitive(true), loopWarning = body?.containsKey("loop_warning") == true,
        readMs = readMs, settleMs = settleMs, imageMs = imageMs, uploadMs = uploadMs, steps = steps,
        recovered = body?.get("recovered") == JsonPrimitive(true) || body?.get("via") == JsonPrimitive("launcher_fallback"),
        unverified = body?.get("expect_matched") == JsonPrimitive(false) ||
            (body?.get("expect_matched") != JsonPrimitive(true) &&
                (body?.get("outcome") == JsonPrimitive("foreground_only") || body?.containsKey("loop_warning") == true)),
        visionMs = visionMs, screenReads = screenReads,
        captures = captures, encodes = encodes, imageBytes = imageBytes)
    trace.note(recorded)
    return recorded
}

private fun optimizationMetrics(body: JsonObject?): Map<String,String> = buildMap {
    if (body==null) return@buildMap
    if (body["collection_hint"] is JsonObject) put("collection_hint","true")
    if (body["plan_hint"] is JsonObject) put("plan_hint","true")
    if (body.containsKey("resume_after")) put("resume_offered","true")
    for (k in listOf("pages","moved_pages","scrolls","duplicates","merged","uncertain","remaining_steps","verified_samples","executed_steps","completed_steps","total_steps"))
        (body[k] as? JsonPrimitive)?.intOrNull?.let { put(k,it.toString()) }
    for (k in listOf("committed","reversed","page_verified","plan_verified","route_available","navigation_verified","already_satisfied","expect_matched","partial","stable_read_reused"))
        (body[k] as? JsonPrimitive)?.booleanOrNull?.let { put(k,it.toString()) }
    for (k in listOf("route","receipt","method","stopped_by"))
        (body[k] as? JsonPrimitive)?.content?.takeIf { it.matches(Regex("[A-Za-z_]{1,36}")) }?.let { put(k,it) }
    if ("crop_dp" in body) put("roi","true")
    (body["cards"] as? JsonArray)?.let { put("cards",it.size.toString()) }
}
