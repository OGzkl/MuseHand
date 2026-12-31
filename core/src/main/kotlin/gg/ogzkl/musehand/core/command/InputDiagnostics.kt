package gg.ogzkl.musehand.core.command

/** Single dispatcher, serialized by CommandGate. No application labels or screen contents. */
class InputDiagnostics {
    private val data = linkedMapOf<String,String>()
    private val health = mutableMapOf<String,Pair<Int,Long>>()
    var responseDeadline = Long.MAX_VALUE
    var inputGeneration: Long? = null
        private set
    fun reset(generation: Long? = null) { inputGeneration = generation; responseDeadline = Long.MAX_VALUE; data.clear() }
    fun enabled(key: String) = (data["stage_$key"] ?: "ENABLED") == "ENABLED"
    fun shadow(key: String) = data["stage_$key"] == "SHADOW_COMPARE"
    fun wantsBody() = enabled("target_body") && data["body_requested"] == "true"
    fun snapshot():Map<String,String> = data.toMap()
    fun mark(key:String,value:Any) {
        if (key=="dispatch_ms") data["dispatch_at_uptime_ms"]=value.toString()
        val v=value.toString()
        if (v.length<=64 && v.all { it.isLetterOrDigit() || it=='_' || it=='-' || it=='.' }) data[key]=v
    }
    fun gesture(direction: String, delivered: Boolean?) {
        val attempt = if (delivered == null) (data["gesture_attempts"]?.toIntOrNull() ?: 0) + 1
            else data["gesture_attempts"]?.toIntOrNull() ?: return
        mark("gesture_attempts", attempt)
        if (attempt <= 32) {
            mark("gesture_" + attempt + "_direction", direction)
            mark("gesture_" + attempt + "_result", when (delivered) {
                null -> "unknown"
                true -> "delivered"
                false -> "rejected"
            })
        }
    }
    fun dispatched(at:Long) {
        data["dispatch_at_uptime_ms"]?.toLongOrNull()?.let { mark("dispatch_duration_ms",(at-it).coerceAtLeast(0)) }
    }
    fun usable(channel:String,now:Long) = now >= (health[channel]?.second ?: 0L)
    fun outcome(channel:String,ok:Boolean,now:Long) {
        val failures=if (ok) 0 else (health[channel]?.first ?: 0)+1
        health[channel]=failures to if (failures>=2) now+30000 else 0L
        mark(channel+"_failures",failures)
    }
}

internal fun failureCategory(error:String?):String? = when {
    error==null -> null
    error.startsWith("invalid timeout") -> "invalid_timeout_range"
    error=="condition timeout" -> "wait_condition_timeout"
    "appNotFound" in error -> "open_name_not_found"
    "appNotOpened" in error -> "open_foreground_timeout"
    error.startsWith("unknown system page") -> "open_page_unsupported"
    error.startsWith("swipe failed") -> "swipe_not_confirmed"
    error=="scroll not confirmed" -> "list_scroll_rejected"
    error=="scroll interrupted" -> "list_scroll_interrupted"
    error.contains("single visible settings") -> "list_container_ambiguous"
    error=="list changed" -> "list_path_changed"
    error.contains("list interrupted") -> "list_interrupted"
    error=="list unavailable" -> "list_unavailable"
    error=="human_required" -> "handoff"
    error.contains("input stopped") -> "owner_interrupted"
    error.contains("stale") -> "stale"
    error.contains("blocked") -> "blocked"
    "label not found" in error -> "target_missing"
    "ambiguous" in error -> "target_ambiguous"
    "tap failed" in error -> "tap_not_delivered"
    "focus" in error -> "focus_lost"
    "window changed" in error || "screen changed" in error -> "window_changed"
    "could not read" in error -> "snapshot_missing"
    "did not change" in error || "unchanged" in error -> "no_effect"
    "queue timeout" in error -> "queue_timeout"
    "appLaunchRejected" in error -> "launch_rejected"
    "foreground changed" in error -> "foreground_changed"
    "owner declined" in error -> "owner_declined"
    "paused" in error -> "paused"
    "requires" in error || "invalid" in error -> "invalid_request"
    "type failed" in error -> "write_not_confirmed"
    "stopped by the owner" in error -> "owner_cancelled"
    "interrupted by user steering" in error -> "owner_steered"
    "resynced" in error -> "replan_required"
    "incomplete or protected" in error -> "incomplete_tree"
    "not installed" in error -> "not_installed"
    "ref " in error || "reference" in error -> "reference_invalid"
    else -> "unclassified"
}
