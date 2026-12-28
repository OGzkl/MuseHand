package gg.ogzkl.musehand.core.command

internal object ListTarget {
    /** Only use a dominant list or the one containing the unique target. Never guess on a tie. */
    fun choose(items:List<ScreenItem>,s:ScreenSnapshot,stop:String?):String? {
        if (stop!=null) {
            val foldedStop=ScreenText.fold(stop)
            items.singleOrNull { ScreenText.fold(it.text)==foldedStop }?.listKey?.let { return it }
        }
        val scores=items.groupBy { it.listKey }.map { (path,nodes) ->
            val height=(nodes.maxOf { it.bottom }-nodes.minOf { it.top }).coerceIn(0.0,s.height)
            val width=(nodes.maxOf { it.right }-nodes.minOf { it.left }).coerceIn(0.0,s.width)
            path to height*width*nodes.size.coerceAtMost(6)
        }.sortedByDescending { it.second }
        val first=scores.firstOrNull() ?: return null
        return first.first?.takeIf { first.second>s.width*s.height &&
            first.second>2*(scores.getOrNull(1)?.second ?: 0.0) }
    }
}
