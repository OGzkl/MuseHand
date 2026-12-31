package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

enum class ImageDelivery { COMPAT, INLINE_ONLY, VM_ONLY, AUTO }

internal data class Delivery(val vm:Boolean, val inline:Boolean) {
    /** Never expand an explicit request or a tree-only read into a screenshot. */
    fun select(mode:ImageDelivery, explicit:Boolean, treeBytes:Int):Delivery {
        if (explicit || !vm || !inline) return this
        return when(mode) {
            ImageDelivery.COMPAT -> this
            ImageDelivery.INLINE_ONLY -> Delivery(false,true)
            ImageDelivery.VM_ONLY -> Delivery(true,false)
            ImageDelivery.AUTO -> if (treeBytes < 112*1024) Delivery(false,true) else Delivery(true,false)
        }
    }
}

internal fun imageBudget(payload:Map<String,JsonElement>, ocr:Boolean, inspect:Boolean, marks:Int):Int {
    val reserve = 2048 + (if (ocr) 16384 else 0) + (if (inspect) 4096 else 0) + marks * 128
    val room = 256*1024 - Utf8Length.jsonBytes(JsonObject(payload)) - reserve
    return minOf(ScreenCommands.INLINE_JPEG_BUDGET, room.coerceAtLeast(0)/4*3)
}

internal fun screenRows(s:ScreenSnapshot, compact:Boolean, detailed:Boolean, prefer:String?,
                        d:InputDiagnostics?, payload:MutableMap<String,JsonElement>) {
    val rows = if (compact) ScreenItems.collapseRows(s.items) else s.items
    val texts = ScreenItems.toJson(rows,detailed,s.height,prefer?.take(100),compact,s.packageName,true,d)
    payload["texts"] = texts
    payload["truncated"] = kotlinx.serialization.json.JsonPrimitive(
        s.incomplete || texts.size < rows.size || rows.any { it.textClipped } || s.items.any { it.textClipped },
    )
    payload["retained"] = kotlinx.serialization.json.JsonPrimitive(texts.size)
    d?.mark("output_nodes",texts.size)
    d?.mark("tree_incomplete",s.incomplete)
    d?.mark("collapsed_nodes",s.items.size-rows.size)
}
