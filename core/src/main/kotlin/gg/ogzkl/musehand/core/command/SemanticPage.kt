package gg.ogzkl.musehand.core.command

/** Ephemeral index. Only vocabulary constants, never arbitrary UI text, may leave this object. */
internal class SemanticPage(private val s: ScreenSnapshot, private val window: Int) {
    enum class Kind { SOUND, DISPLAY, SETTINGS, SEARCH, PRODUCT, LIST, CHAT, MAP, LOGIN, PAYMENT, AD, LOADING, UNKNOWN }
    private val nodes = s.items.filter { it.app == s.packageName && it.windowId == window && !it.password }
    private val groups = nodes.groupBy { ScreenText.fold(it.text) }
    private fun any(vararg words: String) = words.any { ScreenText.fold(it) in groups }
    private val settings = s.packageName == "com.android.settings"
    private val audio = any("声音与振动","声音和振动","Sound","Sound & vibration","音とバイブレーション")
    private val display = any("显示与亮度","显示","Display","ディスプレイ")
    private val joined by lazy { nodes.filter { " · " in it.text && it.text.length <= 180 }.map { n ->
        n to n.text.split(" · ").map(ScreenText::fold)
    } }
    private val search = nodes.filter { n -> n.editable && listOf(n.text,n.placeholder.orEmpty(),n.description.orEmpty())
        .any { text -> text.split(" · ").any { ScreenText.fold(it) in searches } } }
    val kind = when {
        s.protectedContent || ScreenSafety.risky(s.items) || any("支付","收银台","付款","Pay") -> Kind.PAYMENT
        any("登录","Sign in","Log in","ログイン") || s.items.any { it.password } -> Kind.LOGIN
        s.isLoading() -> Kind.LOADING
        any("广告","跳过广告","Skip ad") -> Kind.AD
        settings && audio && !display && any("音量调节","媒体音量","Media volume","メディアの音量","铃声") -> Kind.SOUND
        settings && display && !audio && any("亮度","屏幕亮度","深色模式","暗色模式","Brightness level","Dark theme","明るさ") -> Kind.DISPLAY
        settings -> Kind.SETTINGS
        any("加入购物车","立即购买","Add to cart") -> Kind.PRODUCT
        any("路线","Directions") && any("导航","Start") -> Kind.MAP
        any("发送","Send") && nodes.any { it.editable } -> Kind.CHAT
        search.isNotEmpty() || joined.any { (_, parts) -> parts.first() in searches } -> Kind.SEARCH
        nodes.any { it.scrollable || it.listKey != null } -> Kind.LIST
        else -> Kind.UNKNOWN
    }
    val safe = !s.incomplete && !s.protectedContent && !s.keyboardVisible && !s.visualFallbackSuggested &&
        window >= 0 && s.packageName != null && s.packageName in s.visiblePackages &&
        !ScreenSafety.privateWindow(s.visiblePackages, s.packageName) &&
        s.items.none { it.isActiveInput() || it.dialogPart != null || ScreenSafety.yellowAction(it) != null } &&
        kind !in setOf(Kind.PAYMENT,Kind.LOGIN,Kind.AD,Kind.LOADING)
    val staticPanel get() = safe && kind in setOf(Kind.SOUND,Kind.DISPLAY) &&
        nodes.none { it.scrollable && it.role == "ViewPager" } &&
        PageDynamics.classify(s) == PageDynamics.SETTINGS

    fun identifies(page: SystemPage?) = when (page) {
        SystemPage.SOUND -> kind == Kind.SOUND
        SystemPage.DISPLAY -> kind == Kind.DISPLAY
        else -> true
    }

    private fun section(label: String, heading: String): Boolean {
        val title = groups[heading]?.singleOrNull() ?: return false
        val candidates = groups[label].orEmpty().filter {
            it.enabled && !it.editable && (it.within != null && it.within == title.within ||
                it.centerY >= title.centerY && it.centerY - title.centerY <= s.height * .48 &&
                it.centerX in 0.0..s.width)
        }
        // Some ROMs expose a SeekBar and its caption separately. Require a single spatial cluster.
        return candidates.isNotEmpty() && candidates.all {
            kotlin.math.abs(it.centerX - candidates.first().centerX) < s.width * .25 ||
                it.left < candidates.first().right && it.right > candidates.first().left
        }
    }

    fun resolve(labels: List<String>): String? {
        if (!safe || labels.any { it.startsWith("id:") }) return null
        for (raw in labels) {
            val key = ScreenText.fold(raw)
            if (kind == Kind.SOUND && key in media && section("媒体", "音量调节")) return "media_section"
            if (kind == Kind.SOUND && key in ring && section("铃声", "音量调节")) return "ring_section"
            if (kind == Kind.SEARCH && key in searches && search.singleOrNull()?.enabled == true) return "search_field"
            if (key in navigation && joined.singleOrNull { (n, parts) ->
                    n.enabled && n.clickable && !n.editable && n.listKey == null && parts.first() == key &&
                        parts.drop(1).all { it.matches(counter) }
                } != null) return "navigation_segment"
            val aliases = when (kind) {
                Kind.DISPLAY -> displayAliases
                Kind.SOUND -> soundAliases
                Kind.SETTINGS -> common
                else -> emptyList()
            }
            val family = aliases.firstOrNull { key in it } ?: continue
            if (family.flatMap { groups[it].orEmpty() }.singleOrNull()?.let { it.enabled && !it.editable } == true)
                return "panel_alias"
        }
        return null
    }

    fun candidates(labels: List<String>): List<String> {
        if (!safe) return emptyList()
        val wanted = labels.map(ScreenText::fold)
        val vocab = (common + displayAliases + soundAliases + listOf(searches)).filter { f -> wanted.any { it in f } }
            .flatten().toMutableList()
        if (kind == Kind.SOUND && wanted.any { it in media }) vocab += listOf("音量调节","媒体")
        return vocab.distinct().filter { it in groups }.take(3)
    }

    companion object {
        private val navigation = setOf("首页","消息","通知","home","messages","notifications")
        private val counter = Regex("""[0-9]{1,3}[+]?|[0-9]{1,2}:[0-9]{2}|:|\.""")
        private val searches = setOf("搜索","搜索框","search","search box","検索")
        private val media = setOf("媒体音量","media volume","メディアの音量")
        private val ring = setOf("铃声音量","ring volume","着信音の音量")
        private val soundAliases = listOf(media,ring,setOf("声音与振动","声音和振动","sound & vibration"))
        private val displayAliases = listOf(setOf("深色模式","暗色模式","dark theme","dark mode","ダークテーマ"),
            setOf("休眠","屏幕超时","screen timeout","スリープ"),setOf("显示与亮度","显示设置","display"))
        private val common = listOf(setOf("wi-fi","wlan","无线局域网"),setOf("应用管理","管理应用","manage apps"),
            setOf("电池","battery","バッテリー"),setOf("蓝牙","bluetooth"))
    }
}
