package gg.ogzkl.musehand.core.command

/** Static search chrome only. A suggestion, a submit button and an editor are distinct actions. */
object SearchRegion {
    private val ids=setOf("searchbar","searchbox","searchentry","searchcontainer","searchfield","searchinput","searchedittext","searchview","searchsrctext","searchedit","searcheditor","searchinputtext","searchkeyword","searchtext","searchquery")
    private val labels=setOf("搜索框","搜索栏","搜索入口","search box","search bar","検索欄")
    private fun id(n:ScreenItem)=n.resourceId?.substringAfterLast('/')?.lowercase()?.replace("_","")
    private val barId=Regex("""(?:top|header|home|main|global|toolbar)?search(?:bar|header|layout|wrapper|area|panel|entrance|container|box|input|edit|field|view)(?:view|layout|container)?""")
    private val searchWords=setOf("搜索","查找","search","検索","搜索框","search box")
    private fun role(n:ScreenItem,s:ScreenSnapshot):Boolean {
        val key=id(n).orEmpty()
        if(key in ids || barId.matches(key)) return true
        if(listOf(n.placeholder,n.description,if(!n.editable || n.hint) n.text else null)
                .any { it?.trim()?.lowercase() in searchWords }) return true
        if(!n.editable || !n.focused || n.ref==null || s.items.count { it.editable }!=1) return false
        fun has(words:Set<String>)=s.items.any { it.app==n.app && it.windowId==n.windowId &&
            !it.editable && it.text.trim().lowercase() in words }
        return has(setOf("取消","cancel","キャンセル")) &&
            has(setOf("历史","搜索历史","最近搜索","热门搜索","search history","recent searches","検索履歴"))
    }
    internal fun editor(n:ScreenItem,s:ScreenSnapshot):Boolean {
        val key=id(n).orEmpty()
        return n.editable && n.enabled && n.listKey==null && n.row==null && n.width>=s.width*.2 &&
            n.centerY in 0.0..s.height*.30 && (role(n,s) ||
            key in setOf("searchedit","searchsrctext","searcheditor","searchtext","searchkeyword","searchinputtext") ||
            n.placeholder?.trim()?.lowercase() in setOf("搜索","搜索框","search","検索"))
    }
    internal fun focused(n:ScreenItem,s:ScreenSnapshot,phone:PhoneActions,field:TextField?):Boolean {
        if(field==null || field.password || !n.focused || !editor(n,s) ||
            n!=entry(s,phone.windowId()) || !phone.matchesFocus(n,field)) return false
        phone.diagnostics?.mark("focused_reused",true)
        return true
    }
    fun entryLabel(words:List<String>)=words.size==1 && words.first().trim().lowercase() in labels
    fun entry(s:ScreenSnapshot, window:Int):ScreenItem? = when {
        s.activeWindow == null -> find(s,window)
        s.activeWindow == window -> s.index.search
        else -> null
    }
    internal fun find(s:ScreenSnapshot, window:Int):ScreenItem? {
        val pkg=s.packageName ?: return null
        if(window<0 || rating(s) || s.isLoading() || s.incomplete || s.protectedContent || s.visualFallbackSuggested ||
            ScreenSafety.risky(s.items) || ScreenSafety.privateWindow(s.visiblePackages,pkg) ||
            s.items.any { it.dialogPart!=null || it.password || it.guardedClick }) return null
        return s.items.singleOrNull { n ->
            n.app==pkg && n.windowId==window && role(n,s) && n.enabled &&
                (n.clickable || n.editable) && n.listKey==null && n.row==null && !n.scrollable &&
                n.width>=s.width*.30 && n.height in 18.0..100.0 && n.top>=0 && n.centerY<s.height*.25 &&
                n.left>=0 && n.right<=s.width && ScreenSafety.yellowAction(n)==null
        }
    }
    internal fun header(n:ScreenItem)=!n.editable && n.clickable &&
        (id(n) in ids || barId.matches(id(n).orEmpty()))
    fun rematch(old:ScreenSnapshot, fresh:ScreenSnapshot, window:Int, target:ScreenItem):Boolean {
        if(old.packageName!=fresh.packageName || old.visiblePackages!=fresh.visiblePackages ||
            old.keyboardVisible!=fresh.keyboardVisible || old.width!=fresh.width || old.height!=fresh.height) return false
        val a=entry(old,window) ?: return false
        val b=entry(fresh,window) ?: return false
        if(target.copy(ref=null)!=b.copy(ref=null)) return false
        if((!header(a) || !header(b)) && a.copy(ref=null)!=b.copy(ref=null)) return false
        if(a.copy(ref=null,text=b.text,description=b.description)!=b.copy(ref=null)) return false
        fun clear(s:ScreenSnapshot,n:ScreenItem)=s.items.none { it!==n && it.top<n.bottom && it.bottom>n.top &&
            it.left<n.right && it.right>n.left && (it.clickable || it.editable || it.scrollable || it.guardedClick) }
        return clear(old,a) && clear(fresh,b)
    }
    internal fun coordinates(p:Params,s:ScreenSnapshot,window:Int):ScreenItem? {
        if(listOf("image_x","image_y","frame_id","resource_id","index","label","handle","ref").any(p::has)) return null
        return center(s,window,p.number("x") ?: return null,p.number("y") ?: return null)
    }
    internal fun fallback(p:Params,s:ScreenSnapshot,window:Int):List<ScreenItem> {
        if(p.has("index") || s.isLoading() || !entryLabel(listOfNotNull(p.label()))) return emptyList()
        val bar=entry(s,window) ?: return emptyList()
        return listOfNotNull(center(s,window,bar.centerX,bar.centerY))
    }
    fun center(s:ScreenSnapshot,window:Int,x:Double,y:Double):ScreenItem? {
        val n=entry(s,window) ?: return null
        if(n.editable || kotlin.math.abs(n.centerX-x)>1 || kotlin.math.abs(n.centerY-y)>1) return null
        return n.takeUnless { s.items.any { it!==n && (it.clickable || it.editable) &&
            x in it.left..it.right && y in it.top..it.bottom } }
    }
    fun rating(s:ScreenSnapshot):Boolean {
        val texts=s.items.map { it.text.trim().lowercase() }
        return texts.any { "五星好评" in it || "rate this app" in it || "rate us"==it } &&
            texts.any { it in setOf("我要吐槽","喜欢，去鼓励","以后再说","暂不","not now","later","no thanks") }
    }
}
