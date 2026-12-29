package gg.ogzkl.musehand.core.command

/** A stored observation strips platform handles. Restore only the fact that the
 * old editor had one, never a handle usable for dispatch. */
internal object SearchRecovery {
    fun check(items:List<ScreenItem>,index:Int,s:ScreenSnapshot,w:Int,phone:PhoneActions,focus:TextField?):String {
        val a=items.getOrNull(index) ?: return "no_editor"
        val b=SearchRegion.entry(s,w) ?: return "unsafe_or_ambiguous"
        if(!a.editable || !a.focused || !b.focused || !SearchRegion.editor(b,s)) return "role"
        if(items.count { it.editable }!=1 || s.items.count { it.editable }!=1) return "multiple"
        val restored=a.copy(ref=Unit)
        val before=s.copy(items=items.mapIndexed { i,n -> if(i==index) restored else n })
        if(SearchRegion.entry(before,w)!=restored) return "old_role"
        if(a.resourceId!=b.resourceId || a.app!=b.app || a.windowId!=b.windowId ||
            a.left!=b.left || a.right!=b.right || a.top!=b.top || a.bottom!=b.bottom) return "identity"
        if((!a.hint && a.text.isNotBlank()) || (!b.hint && b.text.isNotBlank())) return "nonempty"
        fun overlaps(page:ScreenSnapshot)=page.items.filter { !it.editable && it.top<b.bottom && it.bottom>b.top &&
            it.left<b.right && it.right>b.left && (it.clickable || it.scrollable || it.guardedClick) }.map { it.copy(ref=null) }
        if(overlaps(before)!=overlaps(s)) return "overlay"
        val f=focus ?: return "focus_missing"
        if(f.password || f.text.isNotBlank() || !phone.matchesFocus(b,f)) return "focus_changed"
        return "matched"
    }
}
