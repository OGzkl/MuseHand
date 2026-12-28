package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

/** Public navigation vocabulary only. Never used to choose a tap. */
internal object CommerceEvidence {
    fun words(pkg: String?): List<String> = when (pkg) {
        "com.sankuai.meituan" -> listOf("外卖","美食","闪购","购物车","我的")
        "com.jingdong.app.mall" -> listOf("分类","推荐","首页","外卖","我的","购物车")
        "com.taobao.taobao" -> listOf("消息","购物车","首页","我的淘宝","分类","推荐","闪购")
        else -> emptyList()
    }

    fun readable(s: ScreenSnapshot, window: Int) = words(s.packageName).isNotEmpty() &&
        window >= 0 && !s.incomplete && !s.protectedContent && !s.keyboardVisible &&
        s.packageName in s.visiblePackages && !ScreenSafety.privateWindow(s.visiblePackages,s.packageName) &&
        !ScreenSafety.risky(s.items) && !s.isLoading() && s.items.none {
            it.password || it.dialogPart != null || it.isActiveInput() || ScreenSafety.yellowAction(it) != null
        }

    fun state(s: ScreenSnapshot, window: Int): String {
        if (s.isLoading()) return "loading"
        if (!readable(s,window)) return "unavailable"
        val n = s.items.count { it.app == s.packageName && it.windowId == window && it.text.isNotBlank() }
        return when {
            n == 0 -> "empty_tree"
            n < 5 || s.visualFallbackSuggested -> "sparse_tree"
            else -> "readable"
        }
    }

    fun compact(s: ScreenSnapshot, window: Int, labels: List<String>, payload: MutableMap<String,JsonElement>): Boolean {
        if ("loop_warning" in payload || !covers(s, window, labels)) return false
        payload.keys.removeAll(setOf("texts","observation_id","truncated","focused_ref"))
        payload["verified_checks"] = JsonArray(labels.map(::JsonPrimitive))
        payload["receipt"] = JsonPrimitive("verified")
        return true
    }

    fun covers(s: ScreenSnapshot, window: Int, labels: List<String>): Boolean {
        val allowed = words(s.packageName)
        return window >= 0 && labels.distinct().size >= 2 && labels.all { label ->
            label in allowed && s.items.singleOrNull { it.text == label }?.let {
                it.app == s.packageName && it.windowId == window && it.enabled && !it.password &&
                    !it.editable && !it.hint && it.right > it.left && it.bottom > it.top
            } == true
        }
    }
}
