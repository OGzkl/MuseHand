package gg.ogzkl.musehand.core.muse

/** Presentation only. Opaque widget references are never fetched, persisted or executed. */
data class Interaction(val text: String, val kind: String?, val options: List<String>, val widget: Boolean) {
    companion object {
        private val marker = Regex("""\[\[hatch_widget:[^\r\n]*?(?:]]|$)""",RegexOption.MULTILINE)
        private val choice = Regex("""选一个口径|请选择|请选一|你要哪种|你想选|要哪一个|which (one|option)|please choose|選んでください""",RegexOption.IGNORE_CASE)
        private val confirm = Regex("""请确认是否|请确认后|需要你确认|please confirm|確認してください""",RegexOption.IGNORE_CASE)
        private val detail = Regex("""请补充|请提供|需要你提供|请告诉我|please specify|教えてください""",RegexOption.IGNORE_CASE)
        private val option = Regex("""^\s*(?:[A-Ha-h]|[1-8])[.、:：)）]\s*(.{1,64})$""")

        fun parse(raw: String): Interaction {
            val widget = marker.containsMatchIn(raw)
            val text = if (widget) marker.replace(raw,"").trim() else raw
            val tail = text.takeLast(800)
            val labels = tail.lineSequence().mapNotNull { option.matchEntire(it)?.groupValues?.get(1)?.trim() }
                .filter { it.isNotBlank() && !it.contains("://") && !it.contains("[[") }.distinct().take(9).toList()
            val kind = when {
                confirm.containsMatchIn(tail) -> "confirm"
                choice.containsMatchIn(tail) -> "choice"
                detail.containsMatchIn(tail) -> "detail"
                widget -> "widget"
                else -> null
            }
            return Interaction(text,kind,labels.takeIf { kind=="choice" && it.size in 2..8 }.orEmpty(),widget)
        }
    }
}

/** Count distinct list identities, never infer a saved note from scroll distance. */
class CollectionProgress {
    private val keys = mutableSetOf<String>()
    var target: Int? = null
        private set
    var uncertain = false
        private set
    val count get() = keys.size
    fun goal(text: String) {
        val number = Regex("""(?:前\s*|top\s*|收集\s*|整理\s*)(\d{1,3})(?!\d)|(\d{1,3})\s*(?:部电影|条记录|本书|首歌)""",
            RegexOption.IGNORE_CASE).find(text)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
        number?.toIntOrNull()?.takeIf { it in 1..500 }?.let { target=it }
    }
    fun add(scope: String, ids: List<String>, ambiguous: Boolean): Int {
        val before=count
        uncertain = uncertain || ambiguous
        for (key in ids) if (keys.size<500 && key.matches(Regex("[a-f0-9-]{18}"))) keys.add("$scope/$key")
        return count-before
    }
}
