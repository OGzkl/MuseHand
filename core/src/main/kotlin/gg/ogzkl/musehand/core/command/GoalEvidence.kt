package gg.ogzkl.musehand.core.command

/** Offsets are UTF-16 indices into the user request. Never pass the request to telemetry. */
internal class GoalEvidence {
    internal data class SourceBinding(
        val digest: String,
        val pkg: String?,
        val window: Int?,
        val queryDigest: String?,
        val length: Int,
        val complete: Boolean,
    )
    private var spans = emptyMap<String, IntRange>()
    private var requested = false
    private var queryDigest: String? = null
    private var source: SourceBinding? = null
    private var seen = java.lang.ref.WeakReference<ScreenSnapshot>(null)
    fun currentSource(): SourceBinding? = source
    fun observe(s: ScreenSnapshot, d: InputDiagnostics?): Boolean {
        if (seen.get() === s) return false
        seen = java.lang.ref.WeakReference(s)
        if (requested && d?.wantsBody() == true && !s.incomplete && !s.protectedContent && !s.visualFallbackSuggested) {
            val snap = d.snapshot()
            val noEllipsis = snap["body_node_ellipsis"] == "false"
            val item = s.items.singleOrNull { !it.editable && !it.password &&
                (it.text.length > ScreenItems.MAX_CHARS || it.fullTextDigest != null) &&
                !it.text.endsWith("展开") }
            if (item != null && noEllipsis) {
                val digest = if (!item.textClipped) WriteProof.digest(item.text) else item.fullTextDigest
                val len = snap["body_raw_units"]?.toIntOrNull() ?: item.text.length
                val complete = !item.textClipped || item.fullTextDigest != null
                if (digest != null) {
                    val existing = source
                    if (existing == null || existing.pkg == s.packageName && existing.queryDigest == queryDigest) {
                        source = SourceBinding(digest, s.packageName, s.activeWindow, queryDigest, len, complete)
                    }
                }
            }
        }
        return true
    }
    fun compare(text: String, d: InputDiagnostics?) {
        if (!requested) return
        val binding = source
        val fidelity = when {
            binding == null || !binding.complete -> "unknown"
            binding.queryDigest != queryDigest -> "unknown"
            WriteProof.digest(text) == binding.digest -> "matched"
            else -> "different"
        }
        d?.mark("source_fidelity", fidelity)
    }
    fun reset() { spans = emptyMap(); requested = false; queryDigest = null; source = null; seen.clear() }
    fun capture(text: String, word: String?) {
        reset()
        if (text.length > 2048) return
        queryDigest = word?.takeIf { it.isNotBlank() }?.let(WriteProof::digest)
        val q = word?.let { text.indexOf(it) } ?: -1
        val tail = if (q < 0) 0 else q + word!!.length
        spans = buildMap {
            if (q >= 0) put("query",q until tail)
            Regex("""(?:打开|前往|去|在)([^，。 ]{1,20}?)(?:里|中|找到|查找|搜索|搜一下|查看)""")
                .find(text.take(if (q < 0) text.length else q))?.groups?.get(1)?.let { put("source",it.range) }
            for ((key,pattern) in mapOf("type" to "电影|电视剧|书籍|歌曲|文章|商品|软件|视频",
                "content" to "剧情简介|内容简介|简介|正文|摘要|全文|description|synopsis",
                "action" to "拷贝|复制|摘录|记录|保存|copy",
                "destination" to "(?:到|写入|存入)([^，。！？ ]{1,24}?)(?:里|中|$|，)",
                "constraint" to "(?:不要|禁止|仅限|只需|无需)[^，。！？]{1,24}")) {
                Regex(pattern, RegexOption.IGNORE_CASE).find(text,if (key=="constraint") 0 else tail)?.let {
                    put(key,(it.groups[if (key=="destination") 1 else 0] ?: return@let).range)
                }
            }
        }
        requested = "content" in spans && !Regex("不要|禁止|取消|算了|无需").containsMatchIn(text)
    }
    fun publish(d: InputDiagnostics?, active: Boolean, stage: (String)->RolloutStage) {
        if (d == null) return
        for (key in listOf("write_sampling","editor_rebind","note_evidence","tail_evidence","content_wait","target_body","plan_advice")) {
            d.mark("stage_$key",stage(key).name)
        }
        if (!active) return
        spans.forEach { (key,range) -> d.mark("goal_$key","${range.first}_${range.last + 1}") }
        if (requested) d.mark("body_requested",true)
    }
}
