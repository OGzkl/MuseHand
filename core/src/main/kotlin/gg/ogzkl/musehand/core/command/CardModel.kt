package gg.ogzkl.musehand.core.command

enum class IdentityStrength { BUSINESS_ID, STRONG_COMPOSITE, WEAK_TITLE, RAW_ONLY }

data class EntityIdentity(
    val key: String,
    val strength: IdentityStrength,
)

internal enum class CoverageOutcome { NEW_CONFIRMED, DUPLICATE_ENTITY, POSSIBLE_DUPLICATE }

/** Tracks confirmed unique entities vs. possible duplicates for bounded list collection (#23). */
internal class CollectionCoverage {
    private val confirmedKeys = linkedSetOf<String>()
    private val weakOrigin = hashMapOf<String, String>()
    var possibleDuplicates: Int = 0
        private set
    var entityDuplicates: Int = 0
        private set
    val confirmedUnique: Int get() = confirmedKeys.size

    fun register(cardKey: String, identity: EntityIdentity): CoverageOutcome = when (identity.strength) {
        IdentityStrength.BUSINESS_ID, IdentityStrength.STRONG_COMPOSITE -> {
            if (confirmedKeys.add(identity.key)) CoverageOutcome.NEW_CONFIRMED
            else {
                entityDuplicates++
                CoverageOutcome.DUPLICATE_ENTITY
            }
        }
        IdentityStrength.WEAK_TITLE -> {
            val firstRaw = weakOrigin[identity.key]
            when {
                firstRaw == null -> {
                    weakOrigin[identity.key] = cardKey
                    confirmedKeys.add(identity.key)
                    CoverageOutcome.NEW_CONFIRMED
                }
                firstRaw == cardKey -> {
                    entityDuplicates++
                    CoverageOutcome.DUPLICATE_ENTITY
                }
                else -> {
                    possibleDuplicates++
                    CoverageOutcome.POSSIBLE_DUPLICATE
                }
            }
        }
        IdentityStrength.RAW_ONLY -> {
            if (confirmedKeys.add(identity.key)) CoverageOutcome.NEW_CONFIRMED
            else {
                possibleDuplicates++
                CoverageOutcome.POSSIBLE_DUPLICATE
            }
        }
    }

    fun rebuild(entries: List<Pair<String, EntityIdentity>>) {
        confirmedKeys.clear()
        weakOrigin.clear()
        possibleDuplicates = 0
        entityDuplicates = 0
        for ((k, id) in entries) register(k, id)
    }
}

/** Shared local identity. Never use the rating, a position or a price alone as an item key. */
internal object CardModel {
    private val titleYear = Regex("""(?:^|·)\s*([^·]{1,100}[（(]\d{4}[)）])""")
    private val score = Regex("""(?:^|[·\s])(?:10|[0-9])\.[0-9](?:$|[·\s])""")
    private val scalar = Regex("""[\d\s.,%￥¥$€★/]+分?""")

    private val businessIdRegex = Regex(
        """(?i)(?:sku|item_id|product_id|goods_id|spu|isbn)\s*[:=：-]?\s*([A-Za-z0-9_-]{5,32})|\b(BV[0-9A-Za-z]{10})\b|\b(av\d{5,12})\b"""
    )
    private val dynamicPrice = Regex("""(?:到手价|折后价|补贴价|券后价|原价|特价|现价)?\s*(?:[¥￥$€£]\s*\d[\d,.]*|\d[\d,.]*\s*(?:元|円|块|USD|CNY|EUR))""", RegexOption.IGNORE_CASE)
    private val dynamicRating = Regex("""(?:评分|综合评分)?\s*(?:10|[0-9])\.[0-9]\s*(?:分|星)|好评率\s*\d{1,3}(?:\.\d)?%""")
    private val dynamicCount = Regex("""\d+(?:\.\d+)?\s*[万千wWkK]?\+?\s*(?:人在看|人看过|人付款|人收货|人评价|条评价|条评论|人点赞|点赞|赞|收藏|关注|浏览|播放|已售|已拼|人想看)|(?:月销|已售|已拼|销量)\s*\d+(?:\.\d+)?[万千wWkK]?\+?""")
    private val dynamicTime = Regex("""(?:距结束|剩余|仅剩|倒计时)\s*[\d:：天小时分秒]+|\b\d{1,2}:\d{2}(?::\d{2})?\b|\d+\s*(?:分钟送达|分钟前|小时前|天前|秒后|秒结束|s left)""", RegexOption.IGNORE_CASE)
    private val noiseBadges = setOf("热卖", "包邮", "补贴", "秒杀", "直降", "满减", "领券", "广告", "立即购买", "加入购物车", "查看详情", "去看看", "抢购", "新品", "刚刚")
    private val modelToken = Regex("""[A-Za-z]+\d+|\d+[A-Za-z]+|\d+(?:GB|TB|G|ml|mL|mm|cm|寸|代|Pro|Max|Plus|Ultra)""", RegexOption.IGNORE_CASE)

    fun clean(text: String): String {
        val value = text.trim()
        return if (value.length > 48 && (value.startsWith("svg+xml,", true) ||
            value.startsWith("data:image/", true) && (";base64," in value || "%3Csvg" in value))) "" else value
    }

    fun identity(text: String, semantic: Boolean = true): String {
        val head = text.take(480).trim()
        if (head.isBlank() || scalar.matches(head)) return ""
        return if (semantic) titleYear.find(head)?.groupValues?.get(1)?.trim() ?: head else head
    }

    private fun stripDynamic(text: String): String {
        var s = clean(text)
        if (s.isEmpty() || s in noiseBadges) return ""
        s = dynamicPrice.replace(s, " ")
        s = dynamicRating.replace(s, " ")
        s = dynamicCount.replace(s, " ")
        s = dynamicTime.replace(s, " ")
        s = s.replace(Regex("""\s+"""), " ").trim(' ', '·', '|', '/', '-', ',', '，')
        if (s.isBlank() || s in noiseBadges || scalar.matches(s) || score.matches(s)) return ""
        return s
    }

    /**
     * Three-tier business identity (#23):
     * 1) BUSINESS_ID (SKU / ISBN / BV / item_id)
     * 2) STRONG_COMPOSITE (title(YYYY) preserving year, or cleaned title + stable secondary attribute / model token)
     * 3) WEAK_TITLE (short generic title alone -> conflicts flagged as possible_duplicates)
     * 4) RAW_ONLY (fallback when no semantic fields remain)
     */
    fun entityIdentity(
        fields: List<String>,
        resourceIds: List<String> = emptyList(),
        rawFallback: String = fields.joinToString(" · "),
    ): EntityIdentity {
        for (src in resourceIds + fields) {
            val m = businessIdRegex.find(src)
            if (m != null) {
                val id = (m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }).lowercase()
                if (id.length >= 5) return EntityIdentity("bid:$id", IdentityStrength.BUSINESS_ID)
            }
        }
        val joined = fields.joinToString(" · ")
        titleYear.find(joined)?.groupValues?.get(1)?.trim()?.let { ty ->
            val folded = ScreenText.fold(ty)
            if (folded.isNotEmpty()) return EntityIdentity("ty:$folded", IdentityStrength.STRONG_COMPOSITE)
        }
        val stable = fields
            .flatMap { it.split(" · ") }
            .map(::stripDynamic)
            .filter { it.length >= 2 }
            .distinctBy(ScreenText::fold)
        if (stable.size >= 2) {
            val k = "sc:${ScreenText.fold(stable[0])}|${ScreenText.fold(stable[1])}"
            return EntityIdentity(k, IdentityStrength.STRONG_COMPOSITE)
        }
        if (stable.size == 1) {
            val head = stable[0]
            val folded = ScreenText.fold(head)
            if (head.length >= 10 && modelToken.containsMatchIn(head)) {
                return EntityIdentity("sc:$folded", IdentityStrength.STRONG_COMPOSITE)
            }
            if (folded.length >= 2) {
                return EntityIdentity("wt:$folded", IdentityStrength.WEAK_TITLE)
            }
        }
        val fallback = ScreenText.fold(rawFallback).take(96)
        return EntityIdentity("raw:$fallback", IdentityStrength.RAW_ONLY)
    }

    fun rows(nodes: List<ScreenItem>) = nodes.groupBy {
        (it.row ?: -(it.centerY / 8).toInt() - 1) to (it.listColumn ?: it.column ?: -1)
    }.values.map { row -> row.sortedWith(compareBy<ScreenItem> { it.top }.thenBy { it.left }) }

    fun ranked(all: List<ScreenItem>, cells: List<ScreenItem>): List<ScreenItem> {
        val full = ScreenItems.collapseRows(all)
        val candidates = full.filter { n -> titleYear.containsMatchIn(n.text) }
        val compact = ScreenItems.collapseRows(cells)
        val result = compact.filter { score.containsMatchIn(it.text) }.mapNotNull { item ->
            if (titleYear.containsMatchIn(item.text)) return@mapNotNull item
            val parent = candidates.singleOrNull { n ->
                n.windowId == item.windowId && n.app == item.app &&
                    (n.listKey == null || n.listKey == item.listKey) &&
                    (item.row != null && n.listKey == item.listKey && n.row == item.row && n.column == item.column ||
                        item.centerY in n.top..n.bottom && item.centerX in n.left..n.right)
            }
            when {
                parent != null -> item.copy(text = parent.text)
                identity(item.text).isNotEmpty() -> item
                else -> null
            }
        }
        if (result.size >= 2) return result
        val titles = cells.filter { titleYear.containsMatchIn(it.text) }.sortedBy { it.top }
        if (titles.size < 2 || titles.zipWithNext().any { (a, b) -> a.bottom > b.top }) return result
        val scores = cells.filter { score.containsMatchIn(it.text) }
        return titles.mapIndexedNotNull { i, t ->
            val end = titles.getOrNull(i + 1)?.top ?: t.bottom + (titles[1].top - titles[0].top)
            val match = scores.singleOrNull { it.centerY >= t.top && it.centerY < end && it.column == t.column }
            if (match == null) null else t
        }
    }
}