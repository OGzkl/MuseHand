package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

private val price = Regex("""(?:[¥￥$€£]\s*\d|\d[\d,.]*\s*(?:元|円|USD|CNY|EUR))""")

internal data class CollectionCard(val nodes: List<ScreenItem>, val col: Int) {
    val title = nodes.first().text
    val fields = nodes.map { Utf8Length.safeTake(it.text.trim(), 160) }.distinct().take(12)
    val rowText = Utf8Length.safeTake(fields.joinToString(" · "), 400)
    val signature = listOf(col, fields, nodes.map { it.role to it.resourceId })
    val key = java.util.UUID.nameUUIDFromBytes(signature.toString().toByteArray()).toString().take(18)
    val entity = CardModel.entityIdentity(fields, nodes.mapNotNull { it.resourceId }, rowText)
    private val cachedJson: JsonObject by lazy(LazyThreadSafetyMode.NONE) {
        buildJsonObject {
            put("item_key", key)
            put("column", col)
            put("title", Utf8Length.safeTake(title, 160))
            put("fields", JsonArray(fields.map(::JsonPrimitive)))
            val prices = fields.filter { price.containsMatchIn(it) }
            if (prices.isNotEmpty()) put("price_candidates", JsonArray(prices.map(::JsonPrimitive)))
            put("actions", JsonArray(nodes.filter { it.clickable }.take(6).map { JsonPrimitive(Utf8Length.safeTake(it.text, 80)) }))
        }
    }
    fun json(): JsonObject = cachedJson
}
