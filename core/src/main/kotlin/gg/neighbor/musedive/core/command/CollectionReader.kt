package gg.neighbor.musedive.core.command

import kotlinx.serialization.json.*
import gg.neighbor.musedive.core.link.LinkResult

/** Read-only content collection. Navigation is bounded and never clicks an extracted item. */
internal class CollectionReader(private val phone: PhoneActions, private val clock: Clock,
                                private val owner: () -> OwnerPolicy) {
    private companion object {
        val price=Regex("""(?:[¥￥$€£]\s*\d|\d[\d,.]*\s*(?:元|円|USD|CNY|EUR))""")
    }
    private data class Card(val nodes: List<ScreenItem>, val col: Int) {
        val title = nodes.first().text
        val fields = nodes.map { it.text.trim().take(160) }.distinct().take(12)
        val signature = listOf(col, fields, nodes.map { it.role to it.resourceId })
        val key = java.util.UUID.nameUUIDFromBytes(signature.toString().toByteArray()).toString().take(18)
        fun json() = buildJsonObject {
            put("item_key",key)
            put("column",col)
            put("title",title.take(160))
            put("fields",JsonArray(fields.map(::JsonPrimitive)))
            val prices=fields.filter { price.containsMatchIn(it) }
            if (prices.isNotEmpty()) put("price_candidates",JsonArray(prices.map(::JsonPrimitive)))
            put("actions",JsonArray(nodes.filter { it.clickable }.take(6).map { JsonPrimitive(it.text.take(80)) }))
        }
    }

    suspend fun read(p: Params): JsonObject {
        fun limit(key:String, default:Int, range:IntRange): Int? = if (!p.has(key)) default else
            p.int(key)?.takeIf { it in range && it.toDouble()==p.number(key) }
        val legacy=!p.has("package")
        if (legacy && listOf("container","direction","max_items","item_key","timeout_ms").any(p::has))
            return LinkResult.error("explicit package required")
        val diag=phone.diagnostics
        diag?.mark("list_mode",if (legacy) "settings" else "cards")
        val pkg=if(legacy) "com.android.settings" else p.string("package")?.takeIf { it.isNotBlank() } ?: return LinkResult.error("explicit package required")
        val max=limit("max_scrolls",2,if(legacy) 0..3 else 0..12) ?: return LinkResult.error("invalid scroll limit")
        val wanted=limit("max_items",if(legacy) 160 else 80,1..160) ?: return LinkResult.error("invalid item limit")
        val timeout=limit("timeout_ms",8000,500..20000) ?: return LinkResult.error("invalid timeout")
        val stop=p.string("stop_text")
        val key=p.string("item_key")
        var path=p.string("container")
        if (listOf("container","item_key","stop_text").any { p.has(it) && p.string(it).isNullOrBlank() } ||
            (p.has("direction") && p.string("direction") !in setOf("up","down","auto"))) return LinkResult.error("invalid list selector")
        val automatic=p.string("direction")=="auto" && (stop!=null || key!=null)
        var down=p.string("direction")!="up"
        var reversed=false
        val window=phone.windowId()
        val rotation=phone.rotation()
        val touch=phone.touchEpoch()
        val deadline=clock.nowMs()+timeout
        fun invalid() = owner().paused || window<0 || phone.windowId()!=window || phone.rotation()!=rotation ||
            phone.touchEpoch()!=touch || phone.activePackage()!=pkg || !phone.readiness().accessibility ||
            pkg in owner().blockedPackages || owner().blocksAny(phone.visiblePackages()) ||
            ScreenSafety.privateWindow(phone.visiblePackages(),pkg)
        val rows=mutableListOf<Card>()
        val seen=mutableSetOf<List<String>>()
        var previous=emptyList<Card>()
        var scrolls=0
        var bytes=0
        var duplicates=0
        var merged=0
        var uncertain=0
        var pages=0
        var movedAt=Long.MAX_VALUE
        var moved=0
        var lastTop:Int?=null
        var fraction=.67f
        fun reverse():Boolean {
            if (!automatic || reversed || scrolls>=max) return false
            down=!down
            reversed=true
            previous=emptyList()
            seen.clear()
            movedAt=Long.MAX_VALUE
            return true
        }
        fun finish(reason:String):JsonObject {
            if (invalid()) return LinkResult.error("list interrupted")
            phone.diagnostics?.apply {
                mark("list_stop",reason)
                mark("list_uncertain",uncertain)
                mark("moved_pages",moved)
                mark("list_reversed",reversed)
            }
            return LinkResult.ok(buildJsonObject {
                if (!legacy) put("collection_id",java.util.UUID.randomUUID().toString())
                put("rows",JsonArray(rows.map { JsonPrimitive(it.fields.joinToString(" · ").take(400)) }))
                if (!legacy) put("cards",JsonArray(rows.map { it.json() }))
                put("scrolls",scrolls)
                put("direction",if(down) "down" else "up")
                put("reversed",reversed)
                put("moved_pages",moved)
                if (reason in setOf("boundary","scroll_unavailable","no_progress","repeated_page"))
                    put("next",if(down) "search_up" else "search_down")
                put("pages",pages)
                put("duplicates",duplicates)
                put("uncertain",uncertain)
                put("merged",merged)
                put("container",path)
                put("stopped_by",reason)
                put("partial",uncertain>0 || reason !in setOf("target_found","item_limit","boundary"))
                if (reason=="target_found") put("next","read_fresh_screen_before_action")
            })
        }
        while (!invalid()) {
            if (clock.nowMs()>=deadline) return finish("timeout")
            val event=phone.lastEventMs()
            val snap=phone.snapshot() ?: run {
                phone.awaitChange(clock,event,minOf(120L,(deadline-clock.nowMs()).coerceAtLeast(0)))
                if (invalid() || clock.nowMs()>=deadline) return finish("timeout")
                diag?.mark("list_read_retry",true)
                phone.snapshot() ?: return if(rows.isEmpty()) LinkResult.error("no list screen") else finish("read_lost")
            }
            if (invalid() || snap.incomplete || snap.protectedContent || snap.keyboardVisible ||
                snap.packageName!=pkg || ScreenSafety.risky(snap.items) || owner().blocksAny(snap.visiblePackages) ||
                ScreenSafety.privateWindow(snap.visiblePackages,pkg)) return LinkResult.error("list unavailable")
            if (snap.isLoading()) return finish("loading")
            val items=snap.items.filter { it.windowId==window && it.app==pkg && it.listKey!=null &&
                !it.editable && !it.password && it.text.isNotBlank() }
            val paths=items.mapNotNull { it.listKey }.distinct()
            diag?.mark("container_count",paths.size)
            val selected=if (path==null && paths.size>1 && !legacy)
                ListTarget.choose(items,snap,stop) else null
            val current=path ?: selected ?: paths.singleOrNull() ?: return LinkResult.error("choose container",
                buildJsonObject { put("containers",JsonArray(paths.take(12).map(::JsonPrimitive))) })
            if (current !in paths) return finish("container_changed")
            path=current
            val cells=items.filter { it.listKey==current }
            val top=cells.minByOrNull { it.top }?.row
            if (lastTop!=null && top!=null) diag?.mark("row_delta",top-lastTop)
            lastTop=top
            val page=cells.groupBy {
                val column=it.listColumn ?: it.column ?: -1
                (it.row ?: -(it.centerY/8).toInt()-1) to column
            }.values.map { nodes ->
                val sorted=nodes.sortedWith(compareBy<ScreenItem> { it.top }.thenBy { it.left })
                Card(sorted,sorted.first().listColumn ?: sorted.first().column ?: -1)
            }.let { if (down) it else it.reversed() }
            pages++
            val matches=page.filter { card -> (key==null || card.key==key) &&
                (stop==null || card.nodes.any { ScreenText.fold(it.text)==ScreenText.fold(stop) }) }
            val search=key!=null || stop!=null
            if (search && matches.size>1) return finish("ambiguous_target")
            if (!seen.add(page.map { it.key })) {
                if(reverse()) continue
                return finish(if(legacy) "no_progress" else "repeated_page")
            }
            if(previous.isNotEmpty()) moved++
            val overlap=if (previous.isEmpty()) 0 else PageQueries.overlap(previous.map { it.key },page.map { it.key })
            var skip=overlap ?: 0
            if (overlap==null && legacy) return finish("uncertain_overlap")
            if (overlap==null) uncertain++
            if (overlap!=null && previous.isNotEmpty()) {
                val ratio=overlap.toFloat()/page.size
                phone.diagnostics?.mark("overlap_pct",(ratio*100).toInt())
                fraction=(fraction+(ratio-.25f)*.35f).coerceIn(.40f,.82f)
            }
            val tail=rows.lastOrNull()
            val head=page.first()
            // Require a unique, stable row and overlapping content before joining clipped cards.
            if (overlap==null && tail!=null && tail.col==head.col && head.nodes.first().row!=null &&
                tail.nodes.first().row==head.nodes.first().row && previous.lastOrNull()==tail &&
                tail.fields.intersect(head.fields.toSet()).any { it.length>=6 && previous.count { c -> it in c.fields }==1 &&
                    page.count { c -> it in c.fields }==1 }) {
                val combined=Card((if (down) tail.nodes+head.nodes else head.nodes+tail.nodes)
                    .distinctBy { it.text to it.resourceId },tail.col)
                val cost=combined.json().toString().toByteArray().size+1700
                if (bytes+cost>96000) return finish("budget")
                bytes+=cost
                rows[rows.lastIndex]=combined
                skip=1
                merged++
                uncertain--
            }
            duplicates+=overlap ?: 0
            for (card in page.drop(skip)) {
                if (rows.any { it.key==card.key }) {
                    uncertain++
                    if(reversed && card.nodes.first().row!=null && rows.any { it.key==card.key &&
                        it.nodes.first().row==card.nodes.first().row }) continue
                }
                bytes+=(if(legacy) 0 else card.json().toString().toByteArray().size)+JsonPrimitive(card.fields.joinToString(" · ").take(400)).toString().toByteArray().size+2
                if (bytes>(if(legacy) 48000 else 96000)) return finish("budget")
                rows.add(card)
                if (rows.size>=wanted) break
            }
            if (event!=phone.lastEventMs()) return finish("unstable")
            if (search && matches.size==1 && rows.any { it.key==matches.single().key }) return finish("target_found")
            if (rows.size>=wanted) return finish("item_limit")
            if (paths.size==1 && phone.scrollEvidence()?.let {
                it.pkg==pkg && it.window==window && it.time>movedAt && it.maxY>0 &&
                    (if (down) it.y==it.maxY else it.y==0)
            }==true) { if(reverse()) continue else return finish("boundary") }
            if (scrolls>=max) return finish("scroll_limit")
            if (clock.nowMs()>=deadline || invalid()) return finish("timeout")
            val amount=when {
                overlap==null -> .45f
                search -> if (previous.isEmpty()) .82f else fraction
                page.size<4 -> .50f
                else -> fraction
            }
            val at=clock.nowMs()
            if (current.length>512 || !current.matches(Regex("root(/[0-9]+)*"))) return finish("invalid_path")
            val accepted=if(legacy) phone.scrollList(window,current,touch)
                else phone.moveList(pkg,window,current,touch,down,amount)
            if(!accepted) {
                if(invalid()) return LinkResult.error("list interrupted")
                val edge=diag?.snapshot()?.get("node_status")=="direction_unavailable"
                if(edge && reverse()) continue
                return finish(if(edge) "boundary" else "scroll_unavailable")
            }
            movedAt=at
            scrolls++
            previous=page
            if (!Settle.waitForQuiet(phone,clock,at)) return finish("unstable")
        }
        return LinkResult.error("list interrupted")
    }
}
