package gg.ogzkl.musehand.core.command

internal object ScrollRegion {
    fun stable(old:ObservedSnapshot?,fresh:ObservedSnapshot,quiet:Long):Boolean {
        if (old==null || !old.isConsistent() || old.pkg!=fresh.pkg || old.visible!=fresh.visible ||
            old.windowAfter!=fresh.windowAfter || old.rotationAfter!=fresh.rotationAfter ||
            old.touchAfter!=fresh.touchAfter || fresh.readEnd-old.readEnd !in quiet..800L) return false
        fun rows(s:ScreenSnapshot):List<ScreenItem>? {
            if (s.keyboardVisible || s.incomplete || s.isLoading() || s.protectedContent ||
                s.items.any { it.password || it.dialogPart!=null || it.isActiveInput() }) return null
            val nodes=s.items.filter { it.listKey!=null && it.text.isNotBlank() && it.app==s.packageName }
            if (nodes.size<2 || nodes.any { it.listKey!=nodes.first().listKey }) return null
            return nodes.map { it.copy(ref=null) }
        }
        val before=rows(old.snap) ?: return false
        return before==rows(fresh.snap)
    }
}
