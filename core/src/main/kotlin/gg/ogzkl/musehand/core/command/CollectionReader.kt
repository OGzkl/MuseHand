package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.LinkResult
import gg.ogzkl.musehand.core.link.InvocationContext
import gg.ogzkl.musehand.core.muse.CollectionEntity
import gg.ogzkl.musehand.core.muse.CollectionSlice
import kotlinx.serialization.json.*

/** Read-only content collection. Navigation is bounded and never clicks an extracted item. */
internal class CollectionReader(
    private val phone: PhoneActions,
    private val clock: Clock,
    private val owner: () -> OwnerPolicy,
) {
    private companion object {

        val validPath = Regex("root(/[0-9]+)*")
    }


    suspend fun read(p: Params): JsonObject {
        fun limit(key: String, default: Int, range: IntRange): Int? = if (!p.has(key)) default else
            p.int(key)?.takeIf { it in range && it.toDouble() == p.number(key) }
        val legacy = !p.has("package")
        if (legacy && listOf("container", "direction", "max_items", "item_key", "timeout_ms").any(p::has))
            return LinkResult.error("explicit package required")
        val diag = phone.diagnostics
        diag?.mark("list_mode", if (legacy) "settings" else "cards")
        val pkg = if (legacy) "com.android.settings" else p.string("package")?.takeIf { it.isNotBlank() } ?: return LinkResult.error("explicit package required")
        val max = limit("max_scrolls", 2, if (legacy) 0..3 else 0..12) ?: return LinkResult.error("invalid scroll limit")
        val wanted = limit("max_items", if (legacy) 160 else 80, 1..160) ?: return LinkResult.error("invalid item limit")
        val maxRawRows = if (legacy) wanted else (wanted * 3).coerceIn(wanted, 240)
        val timeout = limit("timeout_ms", 8000, QueryLimits.listMs) ?: return LinkResult.error("invalid timeout: ${QueryLimits.listMs} ms")
        val resume = p.string("resume_after")
        if (p.has("resume_after") && (legacy || resume == null || !resume.matches(Regex("[a-f0-9-]{18}")) ||
                !p.has("container") || p.string("direction") !in setOf("up", "down") || p.has("item_key") || p.has("stop_text")))
            return LinkResult.error("invalid resume anchor")
        val stop = p.string("stop_text")
        val foldedStop = stop?.let(ScreenText::fold)
        val key = p.string("item_key")
        var path = p.string("container")
        if (listOf("container", "item_key", "stop_text").any { p.has(it) && p.string(it).isNullOrBlank() } ||
            (p.has("direction") && p.string("direction") !in setOf("up", "down", "auto"))) return LinkResult.error("invalid list selector")
        val automatic = p.string("direction") == "auto" && (stop != null || key != null)
        var down = p.string("direction") != "up"
        var reversed = false
        val window = phone.windowId()
        val rotation = phone.rotation()
        val touch = phone.touchEpoch()
        val deadline = clock.nowMs() + timeout
        fun invalid() = owner().paused || window < 0 || phone.windowId() != window || phone.rotation() != rotation ||
            phone.touchEpoch() != touch || phone.activePackage() != pkg || !phone.readiness().accessibility ||
            pkg in owner().blockedPackages || owner().blocksAny(phone.visiblePackages()) ||
            ScreenSafety.privateWindow(phone.visiblePackages(), pkg)
        val rows = mutableListOf<CollectionCard>()
        val keyCounts = hashMapOf<String, Int>()
        val keyRowCounts = hashMapOf<Pair<String, Int>, Int>()
        val coverage = CollectionCoverage()
        fun recordCard(c: CollectionCard) {
            keyCounts[c.key] = (keyCounts[c.key] ?: 0) + 1
            c.nodes.first().row?.let { r -> keyRowCounts[c.key to r] = (keyRowCounts[c.key to r] ?: 0) + 1 }
        }
        fun removeCard(c: CollectionCard) {
            val n = (keyCounts[c.key] ?: 0) - 1
            if (n <= 0) keyCounts.remove(c.key) else keyCounts[c.key] = n
            c.nodes.first().row?.let { r ->
                val kr = c.key to r
                val m = (keyRowCounts[kr] ?: 0) - 1
                if (m <= 0) keyRowCounts.remove(kr) else keyRowCounts[kr] = m
            }
        }
        val seen = mutableSetOf<List<String>>()
        var previous = emptyList<CollectionCard>()
        var lastPage = emptyList<CollectionCard>()
        var scrolls = 0; var bytes = 0; var duplicates = 0; var merged = 0; var uncertain = 0
        var pages = 0; var movedAt = Long.MAX_VALUE; var moved = 0; var lastTop: Int? = null
        var retries = 0; var confirmScroll = false; var gaps = 0; var fraction = .67f
        var startVerified = false
        fun reachedTarget(): Boolean = if (legacy) rows.size >= wanted else coverage.confirmedUnique >= wanted
        fun reverse(): Boolean {
            if (!automatic || reversed || scrolls >= max) return false
            down = !down; reversed = true; previous = emptyList(); seen.clear(); movedAt = Long.MAX_VALUE
            return true
        }
        fun finish(reason: String): JsonObject {
            if (invalid()) return LinkResult.error("list interrupted")
            if (!legacy && stop == null && key == null)
                phone.taskAdvice?.listEvidence(pkg, rows.map { it.rowText }, gaps, uncertain, diag)
            val confirmedUnique = if (legacy) keyCounts.size else coverage.confirmedUnique
            val possibleDups = if (legacy) 0 else coverage.possibleDuplicates
            val totalDups = duplicates + if (legacy) 0 else coverage.entityDuplicates
            val lastRow = rows.lastOrNull()
            val resumableReason = reason in setOf("scroll_limit", "unstable", "timeout", "item_limit", "budget", "raw_row_limit")
            val resumeAnchorStatus = when {
                legacy || !resumableReason -> "not_applicable"
                lastRow == null -> "no_rows"
                lastPage.none { it.key == lastRow.key } -> "not_on_last_page"
                keyCounts[lastRow.key] != 1 || lastPage.count { it.key == lastRow.key } != 1 -> "ambiguous"
                else -> "available"
            }
            val isPartial = uncertain > 0 || possibleDups > 0 || gaps > 0 ||
                (!legacy && reason == "item_limit" && confirmedUnique < wanted) ||
                reason !in setOf("target_found", "item_limit", "boundary")
            phone.diagnostics?.apply {
                mark("list_stop", reason); mark("list_observed", rows.size); mark("list_distinct", keyCounts.size)
                mark("list_confirmed_unique", confirmedUnique); mark("list_possible_duplicates", possibleDups)
                mark("list_start_verified", startVerified)
                if (!legacy && phone.taskAdvice?.feature("semantic_cards") == true) {
                    val semanticCount = rows.map { CardModel.identity(it.rowText) }.filter { it.isNotEmpty() }.distinct().size
                    mark("list_semantic_distinct", semanticCount)
                    mark("list_identity_conflicts", semanticCount < keyCounts.size)
                }
                mark("list_gaps", gaps)
                mark("list_continuity", when { gaps > 0 || uncertain > 0 -> "uncertain"; pages < 2 -> "single_page"; else -> "overlapping" })
                if (p.has("max_items")) mark("list_target_met", confirmedUnique >= wanted && uncertain == 0 && gaps == 0 && possibleDups == 0)
                mark("list_retries", retries); mark("list_uncertain", uncertain); mark("moved_pages", moved); mark("list_reversed", reversed)
            }
            // Retain business evidence only in this call. Wire cards and resume keys stay unchanged.
            val ctx = InvocationContext.current.get()
            val container = path
            if (!legacy && ctx != null && !ctx.isolated && container != null && stop == null && key == null) {
                val filter = phone.taskAdvice?.verifiedListScope(pkg, window, container, clock.nowMs())
                val entities = rows.mapNotNull { row ->
                    if (row.entity.strength == IdentityStrength.RAW_ONLY) return@mapNotNull null
                    val token = java.util.UUID.nameUUIDFromBytes(row.entity.key.toByteArray()).toString()
                    CollectionEntity(token, row.key, row.entity.strength == IdentityStrength.WEAK_TITLE)
                }
                ctx.collectionSlice = CollectionSlice(
                    scope = "$pkg/$window/$container/$filter/$down",
                    entities = entities,
                    fromStart = startVerified,
                    continuous = gaps == 0 && uncertain == 0 && possibleDups == 0 && entities.size == rows.size &&
                        reason in setOf("item_limit", "boundary", "scroll_limit", "budget", "raw_row_limit"),
                    filterVerified = filter != null,
                    resumedFrom = resume,
                    nextAnchor = lastRow?.key?.takeIf { resumeAnchorStatus == "available" },
                )
            }
            return LinkResult.ok(buildJsonObject {
                if (!legacy) put("collection_id", java.util.UUID.randomUUID().toString())
                put("rows", JsonArray(rows.map { JsonPrimitive(it.rowText) }))
                if (!legacy) put("cards", JsonArray(rows.map { it.json() }))
                put("raw_rows", rows.size)
                put("confirmed_unique", confirmedUnique)
                put("possible_duplicates", possibleDups)
                put("gaps", gaps)
                put("start_verified", startVerified)
                put("resume_anchor_status", resumeAnchorStatus)
                put("scrolls", scrolls); put("direction", if (down) "down" else "up"); put("reversed", reversed); put("moved_pages", moved)
                if (reason in setOf("boundary", "scroll_unavailable", "no_progress", "repeated_page"))
                    put("next", if (down) "search_up" else "search_down")
                put("pages", pages); put("duplicates", totalDups); put("uncertain", uncertain)
                if (!legacy && (gaps > 0 || possibleDups > 0)) put("coverage_uncertain", true)
                put("merged", merged); put("container", path)
                if (!legacy && resumeAnchorStatus == "available" && lastRow != null) put("resume_after", lastRow.key)
                put("stopped_by", reason)
                put("partial", isPartial)
                if (reason == "target_found") put("next", "read_fresh_screen_before_action")
            })
        }
        while (!invalid()) {
            if (clock.nowMs() >= deadline) return finish("timeout")
            var event = phone.lastEventMs()
            var snap = phone.snapshot() ?: run {
                phone.awaitChange(clock, event, minOf(120L, (deadline - clock.nowMs()).coerceAtLeast(0)))
                if (invalid() || clock.nowMs() >= deadline) return finish("timeout")
                diag?.mark("list_read_retry", true)
                phone.snapshot() ?: return if (rows.isEmpty()) LinkResult.error("no list screen") else finish("read_lost")
            }
            if (invalid() || snap.activeWindow != null && snap.activeWindow != window || snap.incomplete || snap.protectedContent || snap.keyboardVisible ||
                snap.packageName != pkg || ScreenSafety.risky(snap.items) || owner().blocksAny(snap.visiblePackages) ||
                ScreenSafety.privateWindow(snap.visiblePackages, pkg)) return LinkResult.error("list unavailable")
            if (snap.isLoading()) return finish("loading")
            val items = snap.items.filter { it.windowId == window && it.app == pkg && it.listKey != null && !it.editable && !it.password && it.text.isNotBlank() }
            val paths = items.mapNotNull { it.listKey }.distinct()
            diag?.mark("container_count", paths.size)
            val selected = if (path == null && paths.size > 1 && !legacy) ListTarget.choose(items, snap, stop) else null
            val current = path ?: selected ?: paths.singleOrNull() ?: return LinkResult.error("choose container",
                buildJsonObject { put("containers", JsonArray(paths.take(12).map(::JsonPrimitive))) })
            if (current !in paths) return finish("container_changed")
            path = current
            var cells = items.filter { it.listKey == current }
            if (!legacy && (confirmScroll || event != phone.lastEventMs())) {
                diag?.mark("list_instability", if (confirmScroll) "quiet_timeout" else "event_during_read")
                confirmScroll = false
                var confirmed = false
                for (delay in listOf(90L, 160L)) {
                    if (clock.nowMs() + delay >= deadline) return finish("timeout")
                    clock.sleep(delay)
                    if (invalid()) return LinkResult.error("list interrupted")
                    retries++
                    event = phone.lastEventMs()
                    val fresh = phone.snapshot() ?: continue
                    if (invalid() || fresh.activeWindow != null && fresh.activeWindow != window || fresh.packageName != pkg || fresh.incomplete || fresh.protectedContent ||
                        fresh.keyboardVisible || ScreenSafety.privateWindow(fresh.visiblePackages, pkg) ||
                        owner().blocksAny(fresh.visiblePackages) || ScreenSafety.risky(fresh.items) ||
                        fresh.items.any { it.dialogPart != null }) return finish("unstable")
                    val next = fresh.items.filter { it.app == pkg && it.windowId == window && it.listKey == current && !it.editable && !it.password && it.text.isNotBlank() }
                    if (next.isEmpty()) return finish("container_changed")
                    confirmed = !fresh.isLoading() && fresh.visiblePackages == snap.visiblePackages &&
                        cells.map { it.copy(ref = null) } == next.map { it.copy(ref = null) }
                    cells = next; snap = fresh
                    if (confirmed) break
                }
                if (!confirmed || clock.nowMs() >= deadline) return finish("unstable")
                diag?.mark("list_region_verified", true)
                event = phone.lastEventMs()
            }
            val top = cells.minByOrNull { it.top }?.row
            if (lastTop != null && top != null) diag?.mark("row_delta", top - lastTop)
            lastTop = top
            val page = CardModel.rows(cells).map { sorted ->
                CollectionCard(sorted, sorted.first().listColumn ?: sorted.first().column ?: -1)
            }.let { if (down) it else it.reversed() }
            lastPage = page
            pages++
            if (pages == 1 && resume == null && down) {
                val ev = phone.scrollEvidence()?.takeIf { it.pkg == pkg && it.window == window }
                startVerified = top == 0 || (top == null && paths.size == 1 && ev != null &&
                    clock.nowMs() - ev.time in 0L..500L && ev.y == 0 && ev.maxY > 0)
            }
            val matches = page.filter { card -> (key == null || card.key == key) &&
                (foldedStop == null || card.nodes.any { ScreenText.fold(it.text) == foldedStop }) }
            val search = key != null || stop != null
            if (search && matches.size > 1) return finish("ambiguous_target")
            if (!seen.add(page.map { it.key })) {
                if (reverse()) continue
                return finish(if (legacy) "no_progress" else "repeated_page")
            }
            if (previous.isNotEmpty()) moved++
            val overlapInfo = if (previous.isEmpty()) PageQueries.OverlapResult(0, 0, 0, 0, false)
                else PageQueries.analyzeOverlap(previous.map { it.key }, page.map { it.key })
            val overlap = overlapInfo?.takeIf { it.unknownPrefix == 0 }?.skip
            val unknownPrefix = overlapInfo?.unknownPrefix ?: 0
            val overlapMatched = overlapInfo?.matched ?: 0
            var skip = overlap ?: 0
            if (pages == 1 && resume != null) {
                val anchor = page.indices.singleOrNull { page[it].key == resume } ?: return finish("anchor_lost")
                skip = anchor + 1
                diag?.mark("list_resumed", true)
            }
            if (overlapInfo == null && legacy) return finish("uncertain_overlap")
            var addedUncertain = false
            var addedGap = false
            if (overlapInfo == null || overlapInfo.uncertain) {
                uncertain++; addedUncertain = true
                if (unknownPrefix > 0) diag?.mark("list_unknown_prefix", unknownPrefix)
            }
            if (previous.isNotEmpty() && overlapInfo == null) { gaps++; addedGap = true }
            if (overlapInfo != null && previous.isNotEmpty() && (overlapMatched + overlapInfo.stickySkipped) > 0) {
                val ratio = (overlapMatched + overlapInfo.stickySkipped).toFloat() / page.size
                phone.diagnostics?.mark("overlap_pct", (ratio * 100).toInt())
                fraction = (fraction + (ratio - .25f) * .35f).coerceIn(.40f, .82f)
            }
            val tail = rows.lastOrNull()
            val head = page.first()
            if (overlap == null && tail != null && tail.col == head.col && head.nodes.first().row != null &&
                tail.nodes.first().row == head.nodes.first().row && previous.lastOrNull() == tail &&
                tail.fields.intersect(head.fields.toSet()).any { it.length >= 6 && previous.count { c -> it in c.fields } == 1 &&
                    page.count { c -> it in c.fields } == 1 }) {
                val combined = CollectionCard((if (down) tail.nodes + head.nodes else head.nodes + tail.nodes)
                    .distinctBy { it.text to it.resourceId }, tail.col)
                val cost = Utf8Length.jsonBytes(combined.json()) + 1700
                if (bytes + cost > 96000) return finish("budget")
                bytes += cost
                removeCard(tail)
                rows[rows.lastIndex] = combined
                recordCard(combined)
                coverage.rebuild(rows.map { it.key to it.entity })
                skip = 1; merged++
                if (addedUncertain) uncertain = (uncertain - 1).coerceAtLeast(0)
                if (addedGap) gaps = (gaps - 1).coerceAtLeast(0)
            }
            duplicates += if (unknownPrefix > 0) overlapMatched else (overlap ?: 0)
            val toEmit = if (unknownPrefix > 0) page.take(unknownPrefix) + page.drop(unknownPrefix + overlapMatched) else page.drop(skip)
            for (card in toEmit) {
                if ((keyCounts[card.key] ?: 0) > 0) {
                    uncertain++
                    val r = card.nodes.first().row
                    if (reversed && r != null && (keyRowCounts[card.key to r] ?: 0) > 0) continue
                }
                val cardBytes = (if (legacy) 0 else Utf8Length.jsonBytes(card.json())) + Utf8Length.quotedJsonStringBytes(card.rowText) + 2
                if (bytes + cardBytes > (if (legacy) 48000 else 96000)) return finish("budget")
                bytes += cardBytes
                rows.add(card)
                recordCard(card)
                if (!legacy) coverage.register(card.key, card.entity)
                if (reachedTarget()) break
                if (rows.size >= maxRawRows) return finish("raw_row_limit")
            }
            if (event != phone.lastEventMs()) return finish("unstable")
            if (search && matches.size == 1 && (keyCounts[matches.single().key] ?: 0) > 0) return finish("target_found")
            if (reachedTarget()) return finish("item_limit")
            if (paths.size == 1 && phone.scrollEvidence()?.let {
                it.pkg == pkg && it.window == window && it.time > movedAt && it.maxY > 0 && (if (down) it.y == it.maxY else it.y == 0)
            } == true) { if (reverse()) continue else return finish("boundary") }
            if (scrolls >= max) return finish("scroll_limit")
            // A list read cannot consume or replace a user-specified gesture sequence.
            if (phone.taskAdvice?.swipePolicy()?.blocksAutoCollection == true) return finish("explicit_swipe_policy")
            if (clock.nowMs() >= deadline || invalid()) return finish("timeout")
            val amount = when {
                !legacy && !search && phone.taskAdvice?.adaptive() == true && previous.isNotEmpty() && (overlap ?: 0) == 0 -> .35f
                overlap == null -> .45f
                search -> if (previous.isEmpty()) .82f else fraction
                page.size < 4 -> .50f
                else -> fraction
            }
            diag?.mark("list_step_pct", (amount * 100).toInt())
            val at = clock.nowMs()
            if (current.length > 512 || !validPath.matches(current)) return finish("invalid_path")
            val accepted = if (legacy) phone.scrollList(window, current, touch) else phone.moveList(pkg, window, current, touch, down, amount)
            if (!accepted) {
                if (invalid()) return LinkResult.error("list interrupted")
                val edge = diag?.snapshot()?.get("node_status") == "direction_unavailable"
                if (edge && reverse()) continue
                return finish(if (edge) "boundary" else "scroll_unavailable")
            }
            movedAt = at; scrolls++; previous = page
            if (!Settle.waitForQuiet(phone, clock, at)) {
                if (legacy) return finish("unstable")
                confirmScroll = true
            }
        }
        return LinkResult.error("list interrupted")
    }
}