package gg.ogzkl.musehand.core.command

/** A one-use structural key, never a retained Android node, query or focus authorization. */
internal class PreparedEditor(item:ScreenItem,phone:PhoneActions,private val at:Long) {
    private val pkg=item.app
    private val window=item.windowId
    private val id=item.resourceId
    private val role=item.role
    private val bounds=listOf(item.left,item.top,item.right,item.bottom)
    private val touch=phone.touchEpoch()
    private val rotation=phone.rotation()
    fun valid(phone:PhoneActions,now:Long)=now-at in 0..5000L && phone.touchEpoch()==touch &&
        rotation==phone.rotation() && phone.activePackage()==pkg && phone.windowId()==window
    fun matches(n:ScreenItem)=n.resourceId==id && n.app==pkg && n.windowId==window && n.role==role &&
        bounds==listOf(n.left,n.top,n.right,n.bottom)
}

/** One invocation only. A search label authorizes finding the editor, never inventing its text. */
internal class LocalSearch(private val phone:PhoneActions, private val clock:Clock) {
    data class Editor(val item:ScreenItem,val field:TextField,val pkg:String,val window:Int,val touch:Long)
    private val d get()=phone.diagnostics
    private val started=clock.nowMs()
    private fun safe(s:ScreenSnapshot,pkg:String):Boolean =
        s.packageName==pkg && phone.activePackage()==pkg && !s.incomplete && !s.protectedContent &&
        !s.visualFallbackSuggested && !s.isLoading() && !SearchRegion.rating(s) &&
        !ScreenSafety.privateWindow(s.visiblePackages,pkg) && !ScreenSafety.risky(s.items) &&
        s.items.none { it.password || it.guardedClick || it.dialogPart!=null }

    suspend fun acquire(shown:ScreenSnapshot,limit:Long=1800L,check:()->Unit={}):Editor? {
        val pkg=shown.packageName ?: return null
        val touch=phone.touchEpoch()
        val rotation=phone.rotation()
        val origin=phone.windowId()
        fun reject(reason:String):Editor? {
            d?.mark("local_stop",reason)
            return null
        }
        if(!safe(shown,pkg) || origin<0 || limit<=0) return reject("unsafe")
        val entry=SearchRegion.entry(shown,origin) ?: return reject("no_entry")
        d?.mark("local_stage","entry")
        check()
        if(!entry.editable) {
            if(shown.items.any { it.editable && it.focused } ||
                SearchRegion.center(shown,origin,entry.centerX,entry.centerY)!=entry ||
                phone.windowId()!=origin || phone.activePackage()!=pkg || phone.touchEpoch()!=touch)
                return reject("ambiguous_entry")
            if(phone.tap(entry.centerX,entry.centerY,TapKind.Single,entry)==null) return reject("tap")
            d?.mark("local_entry_tapped",true)
        }
        val until=started+limit.coerceIn(0,1800)
        var requested=false
        while(clock.nowMs()<=until) {
            check()
            if(phone.touchEpoch()!=touch || phone.activePackage()!=pkg || rotation!=phone.rotation()) return reject("context")
            val window=phone.windowId()
            val event=phone.lastEventMs()
            val s=phone.snapshot()
            if(s!=null && (s.packageName!=pkg || s.protectedContent || s.items.any { it.password || it.dialogPart!=null } ||
                ScreenSafety.privateWindow(s.visiblePackages,pkg) || ScreenSafety.risky(s.items))) return reject("guard")
            if(s!=null && safe(s,pkg) && window>=0 && window==phone.windowId() && event==phone.lastEventMs()) {
                val editors=s.items.filter { it.editable && it.enabled }
                if(editors.size>1) return reject("ambiguous_editor")
                val item=editors.singleOrNull()
                if(item!=null && item.app==pkg && item.windowId==window && item.ref!=null &&
                    SearchRegion.editor(item,s) && ScreenSafety.yellowAction(item)==null) {
                    val field=phone.focusedField()
                    if(field!=null && !field.password && phone.matchesFocus(item,field) &&
                        phone.windowId()==window && phone.activePackage()==pkg && phone.touchEpoch()==touch) {
                        d?.mark("local_window_changed",origin!=window)
                        d?.mark("local_focus_ms",clock.nowMs()-started)
                        d?.mark("local_stage","focused")
                        return Editor(item,field,pkg,window,touch)
                    }
                    if(!requested && field==null && item.safeFocus(pkg,window)) {
                        requested=true
                        check()
                        if(phone.requestFocus(item)) continue
                    }
                }
            }
            val left=until-clock.nowMs()
            if(left<=0) break
            phone.awaitChange(clock,phone.lastEventMs(),minOf(left,90L))
        }
        return reject("focus_timeout")
    }

    suspend fun confirmed(e:Editor,text:String):TextField? {
        val current=phone.focusedField() ?: return null
        return current.takeIf { !it.password && it.text==text && phone.matchesFocus(e.item,it) &&
            e.pkg==phone.activePackage() && e.window==phone.windowId() && e.touch==phone.touchEpoch() }
    }
}
