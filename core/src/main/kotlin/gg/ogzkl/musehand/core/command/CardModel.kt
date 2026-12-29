package gg.ogzkl.musehand.core.command

/** Shared local identity. Never use the rating, a position or a price alone as an item key. */
internal object CardModel {
    private val titleYear=Regex("""(?:^|·)\s*([^·]{1,100}[（(]\d{4}[)）])""")
    private val score=Regex("""(?:^|[·\s])(?:10|[0-9])\.[0-9](?:$|[·\s])""")
    private val scalar=Regex("""[\d\s.,%￥¥$€★/]+分?""")
    fun clean(text:String):String {
        val value=text.trim()
        return if (value.length>48 && (value.startsWith("svg+xml,",true) ||
            value.startsWith("data:image/",true) && (";base64," in value || "%3Csvg" in value))) "" else value
    }

    fun identity(text:String,semantic:Boolean=true):String {
        val head=text.take(480).trim()
        if (head.isBlank() || scalar.matches(head)) return ""
        return if (semantic) titleYear.find(head)?.groupValues?.get(1)?.trim() ?: head else head
    }

    fun rows(nodes:List<ScreenItem>) = nodes.groupBy {
        (it.row ?: -(it.centerY/8).toInt()-1) to (it.listColumn ?: it.column ?: -1)
    }.values.map { row -> row.sortedWith(compareBy<ScreenItem> { it.top }.thenBy { it.left }) }

    fun ranked(all:List<ScreenItem>, cells:List<ScreenItem>):List<ScreenItem> {
        val full=ScreenItems.collapseRows(all)
        val candidates=full.filter { n -> titleYear.containsMatchIn(n.text) }
        val compact=ScreenItems.collapseRows(cells)
        val result=compact.filter { score.containsMatchIn(it.text) }.mapNotNull { item ->
            if (titleYear.containsMatchIn(item.text)) return@mapNotNull item
            val parent=candidates.singleOrNull { n ->
                n.windowId==item.windowId && n.app==item.app &&
                    (n.listKey==null || n.listKey==item.listKey) &&
                    (item.row!=null && n.listKey==item.listKey && n.row==item.row && n.column==item.column ||
                     item.centerY in n.top..n.bottom && item.centerX in n.left..n.right)
            }
            when {
                parent!=null -> item.copy(text=parent.text)
                identity(item.text).isNotEmpty() -> item
                else -> null
            }
        }
        if (result.size>=2) return result
        // Non-standard trees sometimes expose labels and numeric values as separate siblings.
        // Match only when every title has a single rating in its non-overlapping vertical band.
        val titles=cells.filter { titleYear.containsMatchIn(it.text) }.sortedBy { it.top }
        if (titles.size<2 || titles.zipWithNext().any { (a,b)->a.bottom>b.top }) return result
        val scores=cells.filter { score.containsMatchIn(it.text) }
        return titles.mapIndexedNotNull { i,t ->
            val end=titles.getOrNull(i+1)?.top ?: t.bottom+(titles[1].top-titles[0].top)
            val match=scores.singleOrNull { it.centerY>=t.top && it.centerY<end && it.column==t.column }
            if (match==null) null else t
        }
    }
}
