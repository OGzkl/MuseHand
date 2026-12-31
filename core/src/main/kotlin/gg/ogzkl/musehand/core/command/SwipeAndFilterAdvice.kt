// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.StructuredPlan
import kotlinx.serialization.json.*

enum class SwipeIntent { REQUIRED, FORBIDDEN, UNSPECIFIED, AMBIGUOUS }

data class SwipeSegment(val direction: String, val count: Int)

data class SwipePolicy(
    val intent: SwipeIntent = SwipeIntent.UNSPECIFIED,
    val requestedCount: Int? = null,
    val requestedDirection: String? = null,
    val executedCount: Int = 0,
    val stopReason: String? = null,
    val segments: List<SwipeSegment> = emptyList(),
    val deliveredCount: Int = 0,
    val requiresProgress: Boolean = false,
    val pendingPage: Boolean = false,
) {
    fun nextDirection(): String? {
        var offset = executedCount
        for (part in segments) {
            if (offset < part.count) return part.direction
            offset -= part.count
        }
        return if (segments.isEmpty()) requestedDirection else null
    }
    val remainingCount: Int? get() = requestedCount?.let { (it - executedCount).coerceAtLeast(0) }
    val blocksAutoCollection: Boolean get() = intent != SwipeIntent.UNSPECIFIED
}

internal fun SwipePolicy.afterGesture(cmd: String, direction: String, delivered: Boolean, d: InputDiagnostics?): SwipePolicy {
    val p = this
    val expected = p.nextDirection()
    val matches = p.intent != SwipeIntent.FORBIDDEN && p.remainingCount != 0 &&
        (expected == null || expected == direction) && cmd != "phone.read_list"
    val swipePolicy = p.copy(deliveredCount = p.deliveredCount + if (delivered) 1 else 0,
        executedCount = p.executedCount + if (delivered && matches && !p.requiresProgress) 1 else 0,
        pendingPage = delivered && matches && p.requiresProgress,
        stopReason = when {
            !delivered -> "delivery_failed"
            !matches && cmd != "phone.read_list" -> "sequence_mismatch"
            else -> null
        })
    d?.mark("swipe_source", cmd)
    d?.mark("swipe_direction", direction)
    d?.mark("swipe_delivered", delivered)
    d?.mark("delivered_swipes", swipePolicy.deliveredCount)
    d?.mark("executed_swipes", swipePolicy.executedCount)
    swipePolicy.remainingCount?.let { d?.mark("remaining_swipes", it) }
    swipePolicy.nextDirection()?.let { d?.mark("next_swipe_direction", it) }
    swipePolicy.stopReason?.let { d?.mark("swipe_stop_reason", it) }
    return swipePolicy
}

internal fun SwipePolicy.confirmPage(progress: Boolean, d: InputDiagnostics?): SwipePolicy {
    if (!pendingPage) return this
    val next = copy(pendingPage = false, executedCount = executedCount + if (progress) 1 else 0,
        stopReason = if (progress) null else "page_progress_unverified")
    d?.mark("page_progress_verified", progress)
    d?.mark("executed_swipes", next.executedCount)
    next.remainingCount?.let { d?.mark("remaining_swipes", it) }
    next.nextDirection()?.let { d?.mark("next_swipe_direction", it) }
    next.stopReason?.let { d?.mark("swipe_stop_reason", it) }
    return next
}

internal object SwipePolicyParser {
    private val pageGoal = Regex("""翻页|(?:滑动?|翻|滚动)\s*[0-9一二两三四五六七八九十]+\s*[页屏]|(?:scroll|swipe)\s+(?:(?:up|down)\s+)?[0-9]+\s+(?:pages?|screens?)""", RegexOption.IGNORE_CASE)
    private val forbidden = Regex("""不要滑动|不要滑屏|不要滑|别滑|不滑动|不用滑|禁止滑动|禁止翻页|不要翻页|别翻页|不翻页|不要滚动|别滚|不滚动|do\s+not\s+swipe|don't\s+swipe|no\s+swipe|no\s+scrolling|don't\s+scroll|do\s+not\s+scroll""", RegexOption.IGNORE_CASE)
    private val positive = Regex("""滑动|滑屏|上滑|下滑|左滑|右滑|翻页|连滑|连续滑|滑.{0,5}[次下屏页]|swipe|scroll|スワイプ""", RegexOption.IGNORE_CASE)
    private val conditional = Regex("""(?:如果|假如|若|必要时|视情况|看情况|实在不行|不确定|要不要|是否|maybe|if\s+needed|optional).{0,10}(?:滑动|滑屏|上滑|下滑|翻页|滚动|swipe|scroll)|(?:滑动|翻页|滑).{0,4}(?:或者|还是|或).{0,4}(?:不滑|别滑|不翻页)""", RegexOption.IGNORE_CASE)
    private val arabicCount = Regex("""(?:滑动|滑屏|上滑|下滑|左滑|右滑|翻页|翻|连滑|连续滑|滑|滚动|swipe|scroll)\s*(?:(?:up|down|left|right)\s+)?(\d{1,2})\s*(?:次|下|屏|页|times?\b|pages?\b|screens?\b|$)""", RegexOption.IGNORE_CASE)
    private val cnCount = Regex("""(?:滑动|滑屏|上滑|下滑|左滑|右滑|翻页|翻|滚动|连滑|连续滑|滑)\s*([一二两三四五六七八九十])\s*(?:次|下|屏|页)""")
    private val dirUp = Regex("""上滑|向上滑|往上滑|swipe\s+up|scroll\s+up""", RegexOption.IGNORE_CASE)
    private val dirDown = Regex("""下滑|向下滑|往下滑|swipe\s+down|scroll\s+down""", RegexOption.IGNORE_CASE)
    private val dirLeft = Regex("""左滑|向左滑|往左滑|swipe\s+left|scroll\s+left""", RegexOption.IGNORE_CASE)
    private val dirRight = Regex("""右滑|向右滑|往右滑|swipe\s+right|scroll\s+right""", RegexOption.IGNORE_CASE)

    private fun cnNum(ch: String): Int? = when (ch) {
        "一" -> 1; "二", "两" -> 2; "三" -> 3; "四" -> 4; "五" -> 5
        "六" -> 6; "七" -> 7; "八" -> 8; "九" -> 9; "十" -> 10
        else -> null
    }

    private fun extractCount(text: String): Int? =
        arabicCount.find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..50 }
            ?: cnCount.find(text)?.groupValues?.get(1)?.let(::cnNum)

    private fun extractDirection(text: String): String? = when {
        dirUp.containsMatchIn(text) -> "up"
        dirDown.containsMatchIn(text) -> "down"
        dirLeft.containsMatchIn(text) -> "left"
        dirRight.containsMatchIn(text) -> "right"
        else -> null
    }

    // Preserve order. A bare "keep scrolling" carries no invented finite count.
    private val directed = Regex("""(?:上|下|左|右)滑(?:动)?|(?:swipe|scroll)\s+(?:up|down|left|right)""", RegexOption.IGNORE_CASE)
    private fun required(text: String): SwipePolicy {
        val hits = directed.findAll(text).toList()
        val parts = hits.mapIndexedNotNull { i, hit ->
            val clause = text.substring(hit.range.first, hits.getOrNull(i + 1)?.range?.first ?: text.length)
            val count = extractCount(clause) ?: return@mapIndexedNotNull null
            SwipeSegment(extractDirection(hit.value) ?: return@mapIndexedNotNull null, count)
        }
        if (hits.size > 1 && parts.size != hits.size) return SwipePolicy(SwipeIntent.REQUIRED)
        return SwipePolicy(SwipeIntent.REQUIRED, if (parts.isEmpty()) extractCount(text) else parts.sumOf { it.count },
            parts.firstOrNull()?.direction ?: extractDirection(text), segments = parts)
    }

    fun parse(text: String, prior: SwipePolicy = SwipePolicy(), continuing: Boolean = false): SwipePolicy {
        val hasForbidden = forbidden.containsMatchIn(text)
        val remainder = if (hasForbidden) forbidden.replace(text, " ") else text
        val hasPositive = positive.containsMatchIn(remainder) || pageGoal.containsMatchIn(remainder)
        val parsed = when {
            conditional.containsMatchIn(text) -> SwipeIntent.AMBIGUOUS
            hasForbidden && hasPositive -> SwipeIntent.AMBIGUOUS
            hasForbidden -> SwipeIntent.FORBIDDEN
            hasPositive -> SwipeIntent.REQUIRED
            else -> SwipeIntent.UNSPECIFIED
        }
        return when (parsed) {
            SwipeIntent.UNSPECIFIED -> if (continuing) prior else SwipePolicy()
            SwipeIntent.FORBIDDEN -> SwipePolicy(intent = SwipeIntent.FORBIDDEN)
            SwipeIntent.AMBIGUOUS -> SwipePolicy(intent = SwipeIntent.AMBIGUOUS)
            SwipeIntent.REQUIRED -> required(text).copy(requiresProgress = pageGoal.containsMatchIn(text))
        }
    }
}

data class FilterEvidence(
    val pkg: String,
    val window: Int,
    val containerPath: String?,
    val headerFingerprint: Int,
    val sortEpoch: Long,
    val verifiedAtMs: Long,
    val activeFilters: Set<String>,
    val activeSort: String?,
)

internal object FilterVerifier {
    fun scope(evidence: FilterEvidence?, filters: Set<String>, rating: Boolean, sortEpoch: Long, pkg: String, window: Int, path: String, now: Long): String? {
        if (!rating && filters.isEmpty()) return "plain"
        val ev = evidence ?: return null
        if (ev.pkg != pkg || ev.window != window || ev.containerPath != path ||
            ev.sortEpoch != sortEpoch || now - ev.verifiedAtMs !in 0..10_000 ||
            !ev.activeFilters.containsAll(filters) || rating && ev.activeSort == null) return null
        return "verified/$sortEpoch"
    }
    val REGION_WORDS = listOf("日本", "中国", "美国", "韩国", "英国", "法国", "德国", "印度", "加拿大", "澳大利亚")
    val RATING_SORT_LABELS = setOf("高分优先", "评分最高", "评分从高到低", "Highest rated", "Top rated")
    val DEFAULT_SORT_LABELS = setOf("综合排序", "默认排序", "推荐排序", "综合")
    private val SORT_MENU_LABELS = setOf("综合排序", "近期热度", "首播时间", "默认排序", "最新", "最热", "销量优先", "价格从低到高", "价格从高到低", "好评优先", "推荐排序")
    private val ALL_MENU_LABELS = setOf("全部地区", "全部类型", "全部分类", "全部", "不限")
    private val customFilterRegex = Regex("""(?:筛选|过滤|只看|仅看|只要|类型选|分类选|地区选|标签选)\s*[《“"]?([\p{L}\p{N}]{2,10})[》”"]?""")
    private val customSortRegex = Regex("""按(价格从低到高|价格从高到低|销量优先|好评优先|最新发布|人气最高|距离最近)""")
    private val ignoreCustom = setOf("条件", "结果", "一下", "内容", "记录", "笔记", "电影", "商品", "页面", "列表", "评分", "排序")

    fun extractCustomFilters(text: String): Set<String> {
        val out = linkedSetOf<String>()
        for (m in customFilterRegex.findAll(text)) {
            val raw = m.groupValues[1].trim().replace(Regex("(?:电影|剧集|商品|内容|结果|列表|视频|高分.*|低分.*|评分.*|排序.*|的前.*|前\\d+.*)$"), "").trim()
            if (raw.length in 2..10 && raw !in ignoreCustom && raw !in REGION_WORDS) out += raw
        }
        for (m in customSortRegex.findAll(text)) out += m.groupValues[1]
        return out
    }

    fun isMenuOpen(nodes: List<ScreenItem>): Boolean {
        val nonList = nodes.filter { it.listKey == null }
        val labels = nonList.groupingBy { it.text }.eachCount()
        val sortMatches = nonList.filter { it.text in SORT_MENU_LABELS }
        val distinctSort = sortMatches.map { it.text }.distinct()
        if (distinctSort.size >= 2 && sortMatches.any { !it.selected && !it.checked }) return true
        if (labels["排序"] != null && labels["高分优先"] != null && distinctSort.size >= 2) return true
        if (nonList.any { it.text in ALL_MENU_LABELS }) {
            val unselected = nonList.count { !it.selected && !it.checked && (it.text in REGION_WORDS || it.text in SORT_MENU_LABELS) }
            if (unselected >= 2) return true
        }
        return false
    }

    fun headerFingerprint(nodes: List<ScreenItem>, screenHeight: Double): Int {
        val header = nodes.filter { it.listKey == null && it.centerY < screenHeight * 0.25 }
        if (header.isEmpty()) return 0
        var h = 17
        for (n in header.sortedWith(compareBy<ScreenItem> { (it.top / 8).toInt() }.thenBy { (it.left / 8).toInt() })) {
            h = h * 31 + n.text.hashCode()
            h = h * 31 + (if (n.selected) 1 else 0) + (if (n.checked) 2 else 0)
        }
        return h
    }

    fun hasDefaultTrigger(nodes: List<ScreenItem>): Boolean =
        nodes.any { it.listKey == null && it.text in setOf("排序", "地区", "筛选", "综合排序", "默认排序") }

    fun verify(
        pkg: String, window: Int, containerPath: String?, screenHeight: Double, nodes: List<ScreenItem>,
        requestedFilters: Set<String>, ratingRequested: Boolean, sortEpoch: Long, now: Long, sawDefaultBeforeAction: Boolean,
    ): FilterEvidence? {
        if (isMenuOpen(nodes)) return null
        val nonList = nodes.filter { it.listKey == null }
        if (nonList.any { (it.selected || it.checked) && it.text in DEFAULT_SORT_LABELS }) return null
        val defaultGone = sawDefaultBeforeAction && !hasDefaultTrigger(nodes)
        fun confirmLabel(candidates: Set<String>): String? {
            val matched = nonList.filter { it.text in candidates }
            if (matched.isEmpty()) return null
            val active = matched.filter { it.enabled && (it.selected || it.checked) }
            if (active.isNotEmpty()) return active.singleOrNull()?.text
            return matched.singleOrNull()?.takeIf { defaultGone && it.enabled && it.centerY < screenHeight * .25 }?.text
        }
        val confirmedFilters = linkedSetOf<String>()
        for (filter in requestedFilters) confirmedFilters += confirmLabel(setOf(filter)) ?: return null
        val confirmedSort = if (ratingRequested) (confirmLabel(RATING_SORT_LABELS) ?: return null) else null
        if (requestedFilters.isEmpty() && !ratingRequested) return null
        return FilterEvidence(pkg, window, containerPath, headerFingerprint(nodes, screenHeight), sortEpoch, now, confirmedFilters, confirmedSort)
    }

    fun canInherit(
        evidence: FilterEvidence?, cmd: String, pkg: String, window: Int, containerPath: String?,
        screenHeight: Double, nodes: List<ScreenItem>, sortEpoch: Long, now: Long,
    ): Boolean {
        val ev = evidence ?: return false
        if (cmd !in setOf("phone.swipe", "phone.screen") || containerPath == null) return false
        if (ev.pkg != pkg || ev.window != window || ev.containerPath != containerPath) return false
        if (ev.sortEpoch != sortEpoch || now - ev.verifiedAtMs !in 0L..10_000L) return false
        if (isMenuOpen(nodes)) return false
        val nonList = nodes.filter { it.listKey == null }
        if (nonList.any { (it.selected || it.checked) && it.text in DEFAULT_SORT_LABELS }) return false
        if (nonList.any { it.text == "排序" || it.text == "地区" }) return false
        val currentFp = headerFingerprint(nodes, screenHeight)
        if (currentFp != 0 && ev.headerFingerprint != 0 && currentFp != ev.headerFingerprint) return false
        return true
    }

    /** Builds a safe fixed-vocabulary tap+see plan for an unconfirmed sort/region filter. */
    fun offerFilterPlan(
        s: ScreenSnapshot, pkg: String, window: Int, nodes: List<ScreenItem>, labels: Map<String, Int>,
        rating: Boolean, filters: Set<String>, batchEnabled: Boolean,
        limited: (String) -> Boolean, d: InputDiagnostics?, out: MutableMap<String, JsonElement>,
        onEmit: (String) -> Unit = {},
    ): String? {
        val pair = when {
            rating && labels["排序"] == 1 && labels["高分优先"] == null -> "排序" to "高分优先"
            filters.size == 1 && labels["地区"] == 1 && labels[filters.first()] == null -> "地区" to filters.first()
            else -> return "filters_unconfirmed"
        }
        val label = nodes.single { it.text == pair.first }
        val parent = s.items.singleOrNull { p ->
            p.app == pkg && p.windowId == window && p.clickable && p.enabled && !p.guardedClick &&
                !p.editable && p.height <= label.height * 3 && p.width <= s.width * .65 &&
                p.left <= label.left && p.right >= label.right && p.top <= label.top && p.bottom >= label.bottom
        }
        if (!label.enabled || (!label.clickable && parent == null)) return "target_not_clickable"
        d?.mark("plan_parent", !label.clickable); d?.mark("run_eligible", true)
        if (!batchEnabled) return "batch_disabled"
        val limitKey = "$pkg/$window/$pair"
        if (limited(limitKey)) return "deduplicated"
        val plan = JsonArray(listOf("tap" to pair.first, "see" to pair.second).map { (a, t) ->
            buildJsonObject { put("action", a); put("label", t) }
        }).toString()
        if (runCatching { StructuredPlan.parse(plan) }.isFailure) return "invalid_plan"
        out["plan_hint"] = buildJsonObject { put("command", "phone.run"); put("only_if_requested", true); put("plan", plan) }
        d?.mark("hint_kind", "tap_check")
        onEmit(limitKey)
        return null
    }

    /** Extracts vertically distributed card anchors for list progress & collection hints. */
    fun selectAnchors(s: ScreenSnapshot, nodes: List<ScreenItem>, cards: List<ScreenItem>, rating: Boolean): List<ScreenItem> {
        val merged = if (rating) emptyList() else ScreenItems.collapseRows(cards)
        val scored = if (rating) CardModel.ranked(nodes, cards) else emptyList()
        val groups = (if (rating) scored else merged).filter {
            it.text.length in 6..1200 && !it.text.startsWith("svg", true) &&
                it.height > 0 && it.width > 0 && it.centerY in 0.0..s.height
        }.groupBy { Triple(it.role, it.resourceId, (it.centerX / 32).toInt()) }
        return if (rating && (scored.size == 1 || scored.size >= 2 && scored.maxOf { it.centerY } - scored.minOf { it.centerY } >= s.height * .10))
            scored else groups.values.filter { g ->
            g.size >= 2 && g.maxOf { it.centerY } - g.minOf { it.centerY } >= s.height * .10
        }.maxByOrNull { it.sumOf { n -> n.text.length.coerceAtMost(100) } }.orEmpty()
    }
}