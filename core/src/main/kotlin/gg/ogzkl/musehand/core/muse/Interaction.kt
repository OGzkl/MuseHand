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

/** Internal only. Entity tokens are local opaque IDs, row tokens remain the protocol anchors. */
data class CollectionEntity(val token: String, val row: String, val weak: Boolean = false)

data class CollectionSlice(
    val scope: String,
    val entities: List<CollectionEntity>,
    val fromStart: Boolean,
    val continuous: Boolean,
    val filterVerified: Boolean,
    val resumedFrom: String? = null,
    val nextAnchor: String? = null,
)

/** Count distinct list identities, never infer a saved note from scroll distance. */
class CollectionProgress {
    private val keys = mutableSetOf<String>()
    private val candidates = mutableSetOf<String>()
    private var ranked = false
    private var verifiedScope: String? = null
    private var nextAnchor: String? = null
    private var lastRow: String? = null
    private var verifiedStart = false
    private val origins = mutableMapOf<String, String>()
    var target: Int? = null
        private set
    var hasCollectionIntent = false
        private set
    var attempted = false
        private set
    var uncertain = false
        private set
    val count get() = keys.size
    val candidateCount get() = candidates.size

    fun goal(text: String) {
        // Ordinal lookups ("找第10项", "打开第3条", "看第5部") are NOT collection goals.
        val stripped = ORDINAL_LOOKUP.replace(text, " ")
        val explicitVerb = COLLECTION_VERB.containsMatchIn(stripped)
        val match = TARGET_NUMBER.find(stripped)
        val number = match?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toIntOrNull()
        val hasRangePrefix = match != null && RANGE_PREFIX.containsMatchIn(match.value)
        if (number != null && number in 1..500 && (explicitVerb || hasRangePrefix || number >= 2)) {
            val fromTop = Regex("""(?:前|top)\s*\d""", RegexOption.IGNORE_CASE).containsMatchIn(stripped)
            if (ranked != fromTop) resetCoverage()
            ranked = fromTop
            target = number
            hasCollectionIntent = true
        }
    }

    private fun resetCoverage() {
        verifiedScope = null
        verifiedStart = false
        keys.clear()
        origins.clear()
        nextAnchor = null
        lastRow = null
    }

    /**
     * Keep only the proven prefix of a ranking. A clean retry from the previous anchor
     * can repair its missing tail. Never append an unconnected slice or a changed filter.
     */
    fun add(slice: CollectionSlice): Int {
        attempted = true
        if (!slice.filterVerified || !slice.continuous || slice.entities.isEmpty()) {
            uncertain = true
            return 0
        }
        if (slice.scope != verifiedScope || ranked && slice.fromStart) resetCoverage()
        val connected = when {
            slice.resumedFrom != null -> slice.resumedFrom == nextAnchor
            !ranked -> true
            slice.fromStart -> true
            else -> verifiedStart && lastRow != null && slice.entities.first().row == lastRow
        }
        if (!connected) {
            uncertain = true
            return 0
        }
        val rows = slice.entities
        val conflicts = rows.any { it.weak && origins[it.token]?.let { raw -> raw != it.row } == true }
        if (conflicts) {
            uncertain = true
            return 0
        }
        verifiedScope = slice.scope
        verifiedStart = verifiedStart || slice.fromStart
        val before = count
        for (entry in rows) {
            if (keys.size == 500) break
            if (entry.weak) origins[entry.token] = entry.row
            keys.add(entry.token)
        }
        lastRow = rows.last().row
        nextAnchor = slice.nextAnchor
        uncertain = ranked && !verifiedStart
        return count - before
    }

    fun add(scope: String, ids: List<String>, ambiguous: Boolean): Int {
        attempted = true
        val before = count
        uncertain = uncertain || ambiguous
        val cleanScope = scope.trim()
        for (raw in ids) {
            val key = raw.trim()
            if (keys.size < 500 && key.matches(HEX_KEY)) keys.add("$cleanScope/$key")
        }
        return count - before
    }

    fun observeCandidates(scope: String, ids: List<String>, ambiguous: Boolean = false) {
        if (ambiguous) uncertain = true
        val cleanScope = scope.trim()
        for (raw in ids) {
            val key = normalizeKey(raw) ?: continue
            if (candidates.size < 500) candidates.add("$cleanScope/$key")
        }
    }

    /** True when a collection target is active and confirmed evidence is missing, short, or uncertain. */
    fun isMissing(): Boolean {
        val want = target ?: return false
        if (!hasCollectionIntent) return false
        return count < want || uncertain
    }

    private fun normalizeKey(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        if (t.matches(HEX_KEY)) return t
        return if (t.length in 2..160) t else null
    }

    companion object {
        private val HEX_KEY = Regex("[a-f0-9-]{18}")
        private val ORDINAL_LOOKUP = Regex("""(?:找|看|打开|点|点击|进入|选|选择|查|查看)?\s*(?:排名)?第\s*\d{1,3}\s*(?:个|条|项|部|本|首|位|名|页|行)?""")
        private val COLLECTION_VERB = Regex("""收集|采集|整理|列出|汇总|记录|统计|总结|比价|榜单|排名|保存|collect|list|gather|compare|ranking""", RegexOption.IGNORE_CASE)
        private val RANGE_PREFIX = Regex("""^(?:前|top|收集|采集|整理|列出|汇总)""", RegexOption.IGNORE_CASE)
        private val TARGET_NUMBER = Regex("""(?:前\s*|top\s*|收集\s*|采集\s*|整理\s*|列出\s*|汇总\s*)(\d{1,3})(?!\d)|(\d{1,3})\s*(?:部电影|条记录|条|项|本书|首歌|个商品|家店)""", RegexOption.IGNORE_CASE)
    }
}
