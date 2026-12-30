package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.LinkResult
import kotlinx.serialization.json.*

internal class PageQueries(private val phone: PhoneActions, private val clock: Clock,
    private val owner: () -> OwnerPolicy) {
    private fun blocked(): Boolean {
        val policy = owner()
        return policy.paused || !phone.readiness().accessibility || policy.blocksAny(phone.visiblePackages())
    }
    private fun invalid(s: ScreenSnapshot) = s.incomplete || s.protectedContent || ScreenItems.protected(s.items) ||
        owner().blocksAny(s.visiblePackages) || blocked()

    suspend fun waitFor(p: Params, sample: (suspend (ScreenSnapshot) -> IntArray?)? = null): JsonObject {
        val visual = p.flag("visual_stable") == true
        if (p.has("visual_stable") && p.flag("visual_stable")==null) return LinkResult.error("invalid visual_stable")
        val keys = listOf("package", "text_gone", "resource_id", "label")
        if (!TargetFilter.valid(p) || (!visual && !TargetFilter.used(p) && keys.none(p::has)) ||
            keys.any { p.has(it) && p.string(it).isNullOrBlank() }) return LinkResult.error("invalid wait conditions")
        val ms = if (!p.has("timeout_ms")) 5000 else p.int("timeout_ms")?.takeIf {
            it in QueryLimits.waitMs && it.toDouble() == p.number("timeout_ms")
        } ?: return LinkResult.error("invalid timeout: ${QueryLimits.waitMs} ms")
        val until = clock.nowMs() + ms
        val start = phone.activePackage()
        val pkg = p.string("package") ?: start ?: return LinkResult.error("no foreground package")
        var window = if (start == pkg) phone.windowId() else -1
        var previous = false
        var pixels: IntArray? = null
        var prior: IntArray? = null
        var previousTree: Int? = null
        val gone = p.string("text_gone")
        val foldedGone = gone?.let(ScreenText::fold)?.takeIf(String::isNotEmpty)
        val label = p.label()
        val foldedLabel = label?.let(ScreenText::fold)
        val id = p.string("resource_id")?.let { if (it.startsWith("id/")) "$pkg:$it" else it }
        while (clock.nowMs() <= until) {
            if (blocked()) return LinkResult.error("wait blocked")
            val event = phone.lastEventMs()
            val current = phone.windowId()
            val screen = phone.snapshot()
            if (screen != null && invalid(screen)) return LinkResult.error("protected or incomplete page")
            if (window >= 0 && (phone.activePackage() != pkg || current != window || phone.windowId() != window))
                return LinkResult.error("page changed while waiting")
            val ready = screen != null && screen.packageName == pkg && phone.activePackage() == pkg &&
                current >= 0 && phone.windowId() == current
            if (ready) window = current
            val items = screen?.items.orEmpty().filter { (it.app == null || it.app == pkg) &&
                (it.windowId == null || it.windowId == current) }
            val visualOnly = visual && foldedGone == null && label == null && id == null && !TargetFilter.used(p)
            val hit = ready && (visualOnly || (items.isNotEmpty() &&
                (foldedGone == null || items.none { ScreenText.fold(it.text) == foldedGone }) &&
                items.any { (foldedLabel == null || ScreenText.fold(it.text) == foldedLabel) &&
                    (id == null || it.resourceId == id) && TargetFilter.matches(it, p, screen!!.height) }))
            var stable = !visual
            if (visual && hit && screen?.isLoading() == false) {
                val next = sample?.invoke(checkNotNull(screen)) ?: return LinkResult.error("visual check unavailable")
                val tree = TreeSignature.of(screen)
                stable = event == phone.lastEventMs() && previousTree == tree && visuallyQuiet(prior, pixels, next)
                prior = pixels.takeIf { previousTree == tree }
                pixels = next
                previousTree = tree
            } else {
                prior = null
                pixels = null
                previousTree = null
            }
            if (previous && hit && stable && clock.nowMs() <= until && !blocked() &&
                phone.activePackage() == pkg && phone.windowId() == current)
                return LinkResult.ok(buildJsonObject { put("outcome", "verified"); put("package", pkg) })
            previous = hit
            val left = until - clock.nowMs()
            if (left <= 0) break
            if (hit && visual) clock.sleep(minOf(345L, left)) else phone.awaitChange(clock, event, minOf(100L, left))
        }
        return LinkResult.error("condition timeout")
    }

    suspend fun readList(p: Params): JsonObject = CollectionReader(phone,clock,owner).read(p)

    /** Detailed cross-screen overlap result preserving unknown new prefixes (#15). */
    data class OverlapResult(
        val skip: Int,
        val matched: Int,
        val stickySkipped: Int,
        val unknownPrefix: Int,
        val uncertain: Boolean,
    )

    companion object {
        // Ignore a small recurring animation, but never hide motion spreading across the page.
        fun visuallyQuiet(first: IntArray?, last: IntArray?, current: IntArray): Boolean {
            if (last == null || last.size != current.size || current.isEmpty()) return false
            var changedCount = 0
            var allRevert = first != null && first.size == current.size
            for (i in current.indices) {
                if (current[i] != last[i]) {
                    changedCount++
                    if (allRevert && (first!![i] == last[i] || first[i] != current[i])) allRevert = false
                }
            }
            if (changedCount * 100 < current.size * 2) return true
            if (first == null || first.size != current.size || changedCount * 10 > current.size) return false
            return allRevert
        }

        /**
         * Analyzes suffix-to-prefix overlap between [old] and [next]:
         * - Only skips leading rows (`skip >= 1`) when sticky-header identity is proven.
         * - If an unknown prefix precedes a 2+ row suffix match (e.g. `[A,B,C] -> [X,B,C,D]`),
         *   NEVER drops `X`: preserves `unknownPrefix` as candidates and marks `uncertain = true`.
         */
        fun analyzeOverlap(
            old: List<String>,
            next: List<String>,
            stickyHeaders: Set<String> = emptySet(),
        ): OverlapResult? {
            var unknownPrefixFallback: OverlapResult? = null
            for (skip in 0..minOf(3, next.size)) {
                val provenSticky = skip == 0 || (
                    (old.size >= skip && (0 until skip).all { k -> old[k] == next[k] }) ||
                        (0 until skip).all { k -> next[k] in stickyHeaders }
                    )
                val minN = if (skip == 0) 1 else 2
                val oldHeadGuard = if (skip >= 1 && old.size >= skip && (0 until skip).all { k -> old[k] == next[k] }) skip else 0
                val maxN = minOf(old.size - oldHeadGuard, next.size - skip)
                if (maxN < minN) continue
                var matched = -1
                var matchCount = 0
                for (n in minN..maxN) {
                    val oldStart = old.size - n
                    var same = true
                    for (k in 0 until n) {
                        if (old[oldStart + k] != next[skip + k]) { same = false; break }
                    }
                    if (same) {
                        matched = n
                        if (++matchCount > 1) return null
                    }
                }
                if (matchCount == 0) continue
                if (matched == 1) {
                    val last = old.last()
                    var oldCount = 0
                    for (s in old) if (s == last && ++oldCount > 1) return null
                    var nextCount = 0
                    for (s in next) if (s == last && ++nextCount > 1) return null
                    if (oldCount != 1 || nextCount != 1) return null
                }
                if (provenSticky) {
                    return OverlapResult(
                        skip = matched + skip,
                        matched = matched,
                        stickySkipped = skip,
                        unknownPrefix = 0,
                        uncertain = false,
                    )
                } else if (unknownPrefixFallback == null) {
                    unknownPrefixFallback = OverlapResult(
                        skip = 0,
                        matched = matched,
                        stickySkipped = 0,
                        unknownPrefix = skip,
                        uncertain = true,
                    )
                }
            }
            return unknownPrefixFallback
        }

        /** Prefer a unique contiguous suffix. Leading headers are skipped ONLY when proven sticky. */
        fun overlap(old: List<String>, next: List<String>): Int? {
            val res = analyzeOverlap(old, next) ?: return null
            return if (res.unknownPrefix > 0) null else res.skip
        }
    }
}
