package gg.ogzkl.musehand.core.command

/** Semantic labels are for uniquely identifiable, editable title/body fields only. */
internal object FormFields {
    private val titles=setOf("title","标题","笔记标题","note title","标题（选填）","添加标题")
    private val bodies=setOf("body","正文","笔记正文","note body","开始书写","开始书写或","输入正文","内容")
    private fun role(s:String?)=when(s?.trim()?.lowercase()) {
        in titles -> "note title"
        in bodies -> "note body"
        else -> null
    }
    fun identify(n:ScreenItem):String? {
        val id=n.resourceId?.substringAfterLast('/')?.replace("_","")?.lowercase()
        val byId=when(id) {
            "title","notetitle","edittitle","titleedittext","titleinput","titleedit","inputtitle","ettitle","notetitleedittext" -> "note title"
            "body","notebody","notecontent","editcontent","bodyedittext","bodyinput","contentedit","contentedittext","etcontent","inputcontent","notebodyedittext" -> "note body"
            else -> null
        }
        return listOfNotNull(byId,role(n.placeholder),role(n.description),if(n.hint) role(n.text) else null)
            .distinct().singleOrNull()
    }
    fun safe(s:ScreenSnapshot)=s.packageName!=null && !s.incomplete && !s.protectedContent &&
        !s.visualFallbackSuggested && !s.isLoading() && !ScreenSafety.risky(s.items) &&
        !ScreenSafety.privateWindow(s.visiblePackages,s.packageName) &&
        s.items.none { it.password || it.guardedClick || it.dialogPart!=null }
    fun fields(s:ScreenSnapshot,window:Int)=s.items.filter {
        it.app==s.packageName && it.windowId==window && it.enabled && it.editable && !it.password &&
            it.ref!=null && !it.guardedClick && it.dialogPart==null && it.width>0 && it.height>0 &&
            ScreenSafety.yellowAction(it)==null
    }
    fun roles(s:ScreenSnapshot,window:Int):List<String> {
        val names=fields(s,window).mapNotNull(::identify)
        return names.filter { role -> names.count { it==role }==1 }.sortedBy { it!="note title" }
    }
    fun resolve(s:ScreenSnapshot,window:Int,labels:List<String>):ScreenItem? {
        val expected=role(labels.singleOrNull()) ?: return null
        if(!safe(s)) return null
        return fields(s,window).singleOrNull { identify(it)==expected }
    }
}
