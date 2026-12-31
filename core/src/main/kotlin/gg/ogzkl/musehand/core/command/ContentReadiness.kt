package gg.ogzkl.musehand.core.command

internal object ContentReadiness {
    private val version = Regex("""[vV]?\d+(?:\.\d+){2,4}""")
    private val ad = Regex("跳过广告|扭动手机|跳转详情页面或第三方应用|Skip ad", RegexOption.IGNORE_CASE)
    fun budget(phone: PhoneActions): Long {
        val cap = if (phone.taskAdvice?.feature("short_content_wait") == false) 800L else 300L
        phone.diagnostics?.mark("content_budget_ms",cap)
        return cap
    }
    fun pending(s: ScreenSnapshot?, launch: Boolean): Boolean {
        if (s == null || s.protectedContent || s.items.any { it.password || it.dialogPart != null }) return false
        if (s.isLoading()) return true
        if (s.items.any { !it.editable && it.text.trim() in setOf("暂无结果","没有找到相关结果","没有搜索结果","无搜索结果","No results") }) return false
        if (s.items.none { it.editable || it.text.isNotBlank() || it.clickable && !it.description.isNullOrBlank() }) return true
        return launch && s.items.size <= 4 && s.items.none { it.editable } &&
            (s.items.all { it.text.isBlank() || version.matches(it.text.trim()) } || s.items.any { ad.containsMatchIn(it.text) })
    }

    fun diagnose(s: ScreenSnapshot?, target: ScreenItem?, phone: PhoneActions, launch: Boolean): Boolean {
        val pending = pending(s, launch)
        val d = phone.diagnostics
        val state = when {
            s == null -> "unknown"
            s.protectedContent -> "protected"
            s.items.isEmpty() -> "empty_tree"
            pending -> "loading"
            s.incomplete -> "incomplete"
            else -> "readable"
        }
        d?.mark("content_state", state)
        if (d?.shadow("content_wait") == true) d.mark("content_shadow_pending",pending)
        if (s != null && target != null && target.text.endsWith("展开")) {
            val prefix = target.text.take(12)
            val body = s.items.singleOrNull { it.text.startsWith(prefix) }
            d?.mark("expand_effect", when {
                body == null -> "unknown"
                body.text.endsWith("展开") -> "folded"
                body.text.length > target.text.length && body.height >= target.height && !body.textClipped -> "expanded"
                else -> "unknown"
            })
        }
        return pending
    }
}
