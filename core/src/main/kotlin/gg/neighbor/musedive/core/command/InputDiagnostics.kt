package gg.neighbor.musedive.core.command

/** Single dispatcher, serialized by CommandGate. No application labels or screen contents. */
class InputDiagnostics {
    private val data = linkedMapOf<String,String>()
    private val health = mutableMapOf<String,Pair<Int,Long>>()
    fun reset() = data.clear()
    fun snapshot():Map<String,String> = data.toMap()
    fun mark(key:String,value:Any) {
        val v=value.toString()
        if (v.length<=64 && v.all { it.isLetterOrDigit() || it=='_' || it=='-' || it=='.' }) data[key]=v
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
    else -> "unclassified"
}
