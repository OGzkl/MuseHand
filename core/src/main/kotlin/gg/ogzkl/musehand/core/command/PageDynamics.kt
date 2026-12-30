package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class PageDynamics {
    SETTINGS, LIST, COUNTDOWN, CAROUSEL, OTHER;

    companion object {
        private val timer = Regex("""\d{1,3}:\d{2}|\d+(秒后|秒结束|s left)|倒计时""")
        fun classify(s: ScreenSnapshot): PageDynamics = when {
            s.items.any { timer.containsMatchIn(it.text.take(160).replace(" · ", "")) } -> COUNTDOWN
            s.items.any { it.role?.contains("Pager") == true || "轮播" in it.text || "carousel" in it.text.lowercase() } -> CAROUSEL
            s.packageName == "com.android.settings" -> SETTINGS
            s.items.any { it.listKey != null || it.scrollable } -> LIST
            else -> OTHER
        }
    }
}

internal object NavigationRegion {
    private val labels = setOf("热榜", "推荐", "热门", "关注", "trending", "following", "搜索", "搜索框", "首页", "外卖", "设置", "显示", "search", "home", "settings", "display", "书架", "分类", "发现", "排行榜", "电影", "音乐", "电视", "书影音", "地区", "排序", "高分优先", "筛选", "全部", "library", "categories", "discover")
    private val excluded = setOf("ref", "index", "resource_id", "handle", "x", "y", "image_x", "image_y",
        "frame_id", "desired_checked", "dismiss_popup", "long_press_ms", "double")
    fun selector(p: Params, focus: Boolean, filtered: Boolean): String? =
        if (!focus && !filtered && excluded.none(p::has)) p.label() else null

    fun hint(text: String): String? = text.takeIf { it.length <= 160 && " · " in it }
        ?.split(" · ")?.singleOrNull { ScreenText.fold(it) in labels }

    fun missing(label: String?, candidates: List<ScreenItem>): JsonObject {
        val key = label?.let(ScreenText::fold)
        val match = if (key in labels) candidates.singleOrNull {
            !it.isActiveInput() && it.enabled && it.dialogPart == null &&
                hint(it.text)?.let(ScreenText::fold) == key
        } else null
        if (match == null || ScreenSafety.risky(listOf(match))) return ActionResults.fail("label not found on screen")
        return ActionResults.fail("label not found on screen", mapOf("next_read" to
            JsonObject(mapOf(
                "command" to JsonPrimitive("phone.screen"),
                "prefer" to JsonPrimitive(hint(match.text)),
                "format" to JsonPrimitive("dsl"),
                "read_only" to JsonPrimitive(true),
                "repeat_input" to JsonPrimitive(false),
            ))))
    }

    fun region(s: ScreenSnapshot, window: Int, label: String): List<ScreenItem>? {
        if (ScreenText.fold(label) !in labels || s.keyboardVisible || s.incomplete || s.protectedContent ||
            s.visualFallbackSuggested || s.isLoading() || ScreenSafety.privateWindow(s.visiblePackages, s.packageName) ||
            ScreenSafety.risky(s.items) ||
            s.items.any { it.isActiveInput() || it.dialogPart != null || ScreenSafety.yellowAction(it) != null }) return null
        val raw = ScreenText.exactMatches(s.evidence(s.packageName,window), listOf(label)).singleOrNull() ?: return null
        val n = TabStrip.cells(s).singleOrNull { it.text == label && it.windowId == raw.windowId &&
            raw.left >= it.left && raw.right <= it.right && raw.top >= it.top && raw.bottom <= it.bottom } ?: raw
        if (n.app == s.packageName && n.windowId == window && n.enabled && !n.guardedClick &&
            n.text == label && n.column != null && n.row != null && n.within != null &&
            TabStrip.isTab(n) && n.clickable && !n.scrollable && !n.editable && n.width > 0 && n.height > 0) {
            val band = s.items.filter { it.bottom > n.top - 2 && it.top < n.bottom + 2 }
            if (band.count { TabStrip.isTab(it) && it.within == n.within && it.column != null } < 2) return null
            return band.map { it.copy(ref = null) }
        }
        if (n.app != s.packageName || n.windowId != window || !n.enabled || !n.clickable || n.editable ||
            n.scrollable || n.row != null || n.listKey != null || n.guardedClick || n.resourceId.isNullOrBlank() ||
            n.width <= 0 || n.height <= 0) return null
        return s.items.filter { it.right > n.left - 8 && it.left < n.right + 8 &&
            it.bottom > n.top - 8 && it.top < n.bottom + 8 }.map { it.copy(ref = null) }
    }
}
