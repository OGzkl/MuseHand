package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

/** Fixed vocabulary only. Never turn untrusted screen text into executable instructions. */
internal object PlanHint {
    private val settings = listOf("声音与振动", "音量调节", "深色模式", "亮度", "屏幕亮度", "护眼模式", "字体大小", "屏幕刷新率", "自动旋转屏幕",
        "蓝牙", "显示与亮度", "声音与振动", "更多设置", "Dark theme", "Brightness level", "Font size")
    private val navigation = listOf("搜索", "首页", "外卖", "搜索框", "Search", "Home")

    fun attach(s: ScreenSnapshot, out: MutableMap<String, JsonElement>, policy: OwnerPolicy) {
        if (policy.guideOnly || policy.paused || policy.blocksAny(s.visiblePackages) || s.packageName == null ||
            s.incomplete || s.protectedContent || s.visualFallbackSuggested || s.keyboardVisible || s.isLoading() ||
            s.items.any { it.isActiveInput() || it.dialogPart != null || ScreenSafety.yellowAction(it) != null } ||
            ScreenSafety.privateWindow(s.visiblePackages, s.packageName) || ScreenSafety.risky(s.items)) return
        val words = if (s.packageName == "com.android.settings") settings else CommerceEvidence.words(s.packageName) + navigation
        val labels = words.asSequence().filter { word ->
            s.items.singleOrNull { it.text == word }?.let { it.app == s.packageName && it.enabled && !it.editable } == true
        }.take(2).toList()
        if (labels.size != 2) return
        out["plan_hint"] = buildJsonObject {
            put("command", "phone.run")
            put("only_if_requested", true)
            put("plan", JsonArray(labels.map { label -> buildJsonObject {
                put("action", "see")
                put("label", label)
            } }).toString())
        }
    }
}
