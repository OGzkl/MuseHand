// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** One text on the screen, its box in dp (origin top-left of the whole display). [ref] is the app's node handle. */
data class ScreenItem(
    val text: String,
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
    val editable: Boolean = false,
    val focused: Boolean = false,
    val checked: Boolean = false,
    val selected: Boolean = false,
    val hint: Boolean = false,
    val password: Boolean = false,
    val ref: Any? = null,
    /** The package of the window the text is in, when known. */
    val app: String? = null,
    val resourceId: String? = null,
    val windowId: Int? = null,
    val role: String? = null,
    val row: Int? = null,
    val column: Int? = null,
    val enabled: Boolean = true,
    val clickable: Boolean = false,
    val scrollable: Boolean = false,
    val within: String? = null,
    val description: String? = null,
    val placeholder: String? = null,
    val listKey: String? = null,
    val listColumn: Int? = null,
    val dialogPart: String? = null,
    val guardedClick: Boolean = false,
) {
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2
    val width get() = right - left
    val height get() = bottom - top
}

/** What the screen shows right now, in dp. [packageName] is the active window's app; [visiblePackages] every window's. */
data class ScreenSnapshot(
    val width: Double,
    val height: Double,
    val items: List<ScreenItem>,
    val packageName: String? = null,
    val keyboardVisible: Boolean = false,
    val visiblePackages: Set<String> = setOfNotNull(packageName),
    val protectedContent: Boolean = false,
    val incomplete: Boolean = false,
    val visualFallbackSuggested: Boolean = false,
    val visualRegion: String? = null,
    val activeWindow: Int? = null,
) {
    internal val identity by lazy { PageIdentity(this) }
    internal val index by lazy { AdviceIndex(this) }
    fun advicePrepUs() = index.costUs.takeIf { index.prepared }
}

/** Turns the reader's raw nodes into the `texts` Muse gets: the iPhone's `{text, x, y, w, h}` shape and order. */
object ScreenItems {
    private val sensitive = Regex("验证码|动态口令|支付密码|银行卡号|one.time (code|password)|verification code|security code", RegexOption.IGNORE_CASE)
    fun protected(items: List<ScreenItem>) = items.any { it.password || sensitive.containsMatchIn(it.text) ||
        sensitive.containsMatchIn(it.description.orEmpty()) || sensitive.containsMatchIn(it.placeholder.orEmpty()) }
    const val MAX_ITEMS = 300
    const val MAX_CHARS = 200
    const val PASSWORD_TEXT = "[password field]"
    /** Texts whose centres are within this share of the screen height count as one row (the iPhone's 0.015). */
    const val ROW_SHARE = 0.015

    fun arrange(raw: List<ScreenItem>, width: Double, height: Double, full: Boolean = false): List<ScreenItem> {
        val cleaned = raw.mapNotNull { clip(it, width, height) }
            .map { if (it.password) it.copy(text = PASSWORD_TEXT) else it }
            .map { it.copy(text = shortened(if (it.editable || it.password) it.text.trim() else CardModel.clean(it.text))) }
            .filter { it.text.isNotEmpty() || it.editable || it.clickable }
        val sorted = ScreenLayout.ordered(ScreenLayout.withoutRepeats(cleaned), height)
        return if (full) sorted else sorted.take(MAX_ITEMS)
    }

    /**
     * Collapses multi-label items belonging to the same list row (non-empty `listKey` + `row`) into a single
     * compact row item ("Title · Subtitle"), and folds purely decorative display labels strictly inside a
     * clickable row container. Preserves editable, focused, password, and independent clickable targets.
     */
    fun collapseRows(items: List<ScreenItem>): List<ScreenItem> = ScreenLayout.collapseRows(items)

    fun toJson(
        items: List<ScreenItem>,
        detailed: Boolean = false,
        height: Double = Double.MAX_VALUE,
        prefer: String? = null,
        compact: Boolean = false,
        pkg: String? = null,
        collapsed: Boolean = false,
        diagnostics: InputDiagnostics? = null,
    ): JsonArray {
        val source = if (compact && !collapsed) collapseRows(items) else items
        val ranked = source.indices.sortedBy { i ->
            val item = source[i]
            when {
                item.focused -> 0
                item.editable -> 1
                !prefer.isNullOrBlank() && item.text.contains(prefer, ignoreCase = true) -> 0
                item.clickable && item.centerY >= height * .75 -> 2
                item.clickable || item.scrollable -> 3
                else -> 4
            }
        }
        val output = arrayOfNulls<JsonObject>(source.size)
        var kept = 0
        var budget = 160 * 1024
        for (i in ranked.take(MAX_ITEMS)) {
            val obj = describe(source[i], detailed, compact, pkg)
            val cost = Utf8Length.jsonBytes(obj) + 1
            if (cost <= budget) {
                output[i] = obj
                kept++
                budget -= cost
            }
        }
        diagnostics?.apply {
            mark("source_nodes", source.size)
            mark("node_limit_drops", (source.size-MAX_ITEMS).coerceAtLeast(0))
            mark("byte_limit_drops", minOf(source.size,MAX_ITEMS)-kept)
            mark("tree_bytes",160*1024-budget)
        }
        val list = ArrayList<JsonObject>(kept)
        for (obj in output) if (obj != null) list.add(obj)
        return JsonArray(list)
    }

    // A selector only. VisualFrame.claim also checks the full live snapshot, window, epoch and TTL.
    fun handle(item: ScreenItem): String {
        var h = 1
        h = 31 * h + (item.role?.hashCode() ?: 0)
        h = 31 * h + (item.app?.hashCode() ?: 0)
        h = 31 * h + (item.windowId ?: 0)
        h = 31 * h + (item.within?.hashCode() ?: 0)
        h = 31 * h + (item.listKey?.hashCode() ?: 0)
        h = 31 * h + (item.row ?: 0)
        h = 31 * h + (item.column ?: 0)
        h = 31 * h + (item.resourceId?.hashCode() ?: 0)
        h = 31 * h + if (item.editable) 1231 else 1237
        h = 31 * h + if (item.clickable) 1231 else 1237
        h = 31 * h + (item.description?.hashCode() ?: 0)
        h = 31 * h + item.left.roundToInt()
        h = 31 * h + item.top.roundToInt()
        h = 31 * h + item.right.roundToInt()
        h = 31 * h + item.bottom.roundToInt()
        return "v1.${item.text.hashCode().toUInt().toString(36)}.${h.toUInt().toString(36)}"
    }

    private fun describe(item: ScreenItem, detailed: Boolean, compact: Boolean = false, pkg: String? = null): JsonObject =
        if (!detailed || item.password) entry(item, compact, pkg) else buildJsonObject {
            entry(item, compact, pkg).forEach { (key, value) -> put(key, value) }
            if (!compact && item.enabled && !item.scrollable) put("handle", JsonPrimitive(handle(item)))
            item.role?.let { put("role", JsonPrimitive(it)) }
            item.row?.let { put("row", JsonPrimitive(it)) }
            item.column?.let { put("column", JsonPrimitive(it)) }
            put("enabled", JsonPrimitive(item.enabled))
            put("clickable", JsonPrimitive(item.clickable))
            if (item.scrollable) put("scrollable", JsonPrimitive(true))
            item.within?.let { put("within", JsonPrimitive(shortenId(it, compact, pkg))) }
            item.description?.let { put("description", JsonPrimitive(it)) }
            item.placeholder?.let { put("placeholder", JsonPrimitive(it)) }
        }

    fun entry(item: ScreenItem, compact: Boolean = false, pkg: String? = null): JsonObject = buildJsonObject {
        put("text", JsonPrimitive(item.text))
        put("x", JsonPrimitive(item.centerX.roundToInt()))
        put("y", JsonPrimitive(item.centerY.roundToInt()))
        put("w", JsonPrimitive(item.width.roundToInt()))
        put("h", JsonPrimitive(item.height.roundToInt()))
        if (item.editable) put("editable", JsonPrimitive(true))
        if (item.focused) put("focused", JsonPrimitive(true))
        if (item.checked) put("checked", JsonPrimitive(true))
        if (item.selected) put("selected", JsonPrimitive(true))
        if (item.hint) put("hint", JsonPrimitive(true))
        if (item.password) put("password", JsonPrimitive(true))
        else item.resourceId?.let { id ->
            // In compact mode omit redundant resource_id on labeled text items; keep shortened id on unlabelled icon controls.
            if (!compact || item.text.isBlank()) {
                put("resource_id", JsonPrimitive(shortenId(id, compact, pkg ?: item.app)))
            }
        }
    }

    private fun shortenId(id: String, compact: Boolean, pkg: String?): String {
        if (!compact || pkg.isNullOrBlank()) return id
        val prefix = "$pkg:id/"
        return if (id.startsWith(prefix)) "id/" + id.removePrefix(prefix) else id
    }

    internal fun shortened(text: String) = if (text.length > MAX_CHARS) Utf8Length.safeTake(text, MAX_CHARS - 1) + "…" else text

    private fun clip(item: ScreenItem, width: Double, height: Double): ScreenItem? {
        val l = item.left.coerceIn(0.0, width)
        val r = item.right.coerceIn(0.0, width)
        val t = item.top.coerceIn(0.0, height)
        val b = item.bottom.coerceIn(0.0, height)
        if (r - l < 1 || b - t < 1) return null
        return item.copy(left = l, top = t, right = r, bottom = b)
    }
}