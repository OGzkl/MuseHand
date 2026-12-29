package gg.ogzkl.musehand.core.plan

import kotlinx.serialization.json.*

/** Translate only one-to-one spellings; leave all guards and unknown keys for the validator. */
internal object PlanCompatibility {
    private val names=setOf("home","back","enter","open","open_page","open_uri","tap","opt_tap",
        "see","expect_gone","scroll","scroll_until","wait","wait_until","type","fill","ensure")
    fun action(obj:JsonObject):String {
        val raw=((obj["action"] ?: obj["command"]) as? JsonPrimitive)?.takeIf { it.isString }
            ?.content?.trim()?.lowercase()?.removePrefix("phone.")
        return when(raw) {
            "click" -> "tap"
            "input_text" -> "type"
            "press_enter" -> "enter"
            "fill_text" -> "fill"
            else -> raw?.takeIf { it in names } ?: "unknown"
        }
    }
    fun normalize(obj:JsonObject,index:Int):JsonObject {
        val action=action(obj)
        if(action=="unknown") return obj
        val map=obj.toMutableMap()
        fun alias(from:String,to:String) {
            if(from !in map) return
            require(to !in map) { "step ${index+1}: conflicting $to" }
            map[to]=map.remove(from)!!
        }
        alias("command","action")
        map["action"]=JsonPrimitive(action)
        if(action=="type" || action=="fill") alias("value","text")
        if(action=="fill" && "field" in map) {
            require("labels" !in map && "target" !in map) { "step ${index+1}: conflicting label" }
            alias("field","label")
        }
        return JsonObject(map)
    }
}
