package gg.ogzkl.musehand.core.command

internal object QueryBoundary {
    private val objectEnd = Regex("""(?:这[部本首篇款个](?:电影|电视剧|书籍?|歌曲?|文章|商品|软件|视频)|(?:的|这部电影的)(?:剧情简介|简介|正文|详细介绍|内容摘要))(?=的|拷贝|复制|保存|写入|放到|记录|$)""")
    private val destination = Regex("""(?:拷贝|复制|粘贴|摘录|写)到|(?:copy|paste) +(?:to|into) """, RegexOption.IGNORE_CASE)
    private val several = Regex("""以及|分别|和.+(?:简介|介绍|拷贝|复制)|与.+分别|、""")
    fun subject(raw: String): String? {
        if (several.containsMatchIn(raw)) return null
        val end = listOfNotNull(objectEnd.find(raw), destination.find(raw)).minOfOrNull { it.range.first }
        val word = raw.take(end ?: raw.length).trim()
        return word.takeUnless { it.isBlank() || it.endsWith("的") || it.endsWith("并") }
    }
}

internal object WriteProof {
    fun canonical(s: String) = s.replace("\r\n", "\n")
    fun digest(s: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(canonical(s).toByteArray()).joinToString("") { "%02x".format(it) }
    fun matches(actual: String, expected: String) = actual == expected || canonical(actual) == canonical(expected)
    fun mismatch(actual: String, expected: String) = when {
        actual.isEmpty() -> "empty"
        matches(actual, expected) -> "matched"
        expected.isNotEmpty() && actual == expected + expected -> "duplicate"
        expected.startsWith(actual) -> "partial"
        actual.length > expected.length -> "extra"
        else -> "different"
    }
}
