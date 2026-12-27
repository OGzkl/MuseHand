// SPDX-License-Identifier: Apache-2.0
package gg.neighbor.musedive.core.command

/** Local only. Historical records never retain node handles, labels or pixels. */
data class PageState(val version:Long, val change:String, val nodes:Int, val changed:Int,
    val stable:Boolean, val loading:Boolean, val popup:Boolean, val keyboard:Boolean,
    val ttl:Long, val at:Long)

interface PageObserver {
    fun forget()
    fun completed(command:String, ok:Boolean, attempted:Boolean)
    fun accepts(target:ScreenItem?):Boolean
}

class PageTimeline {
    private var version=0L
    private var previous:ScreenSnapshot?=null
    private var window=-1
    private var first=0L
    private val history=ArrayDeque<PageState>()
    val current get()=history.lastOrNull()
    fun recent()=history.toList()
    fun invalidate() {
        previous=null
        window=-1
    }
    fun reset() {
        invalidate()
        version=0
        history.clear()
    }

    // Share only identical, detached nodes. A fresh full read is authoritative for removal and order.
    fun record(s:ScreenSnapshot, id:Int, now:Long, interrupted:Boolean=false):PageState {
        val old=previous
        val popup=s.items.any { it.dialogPart!=null }
        val loading=s.isLoading()
        val sensitive=s.incomplete || s.protectedContent || s.packageName==null ||
            ScreenSafety.privateWindow(s.visiblePackages,s.packageName) || ScreenSafety.risky(s.items)
        val structuralOnly=sensitive || s.keyboardVisible || s.items.size !in 1..400 ||
            s.items.any { it.editable || it.password || it.app!=s.packageName }
        val sameWindow=old!=null && id==window && old.packageName==s.packageName &&
            old.width==s.width && old.height==s.height && old.visiblePackages==s.visiblePackages
        val prior=old?.items.takeIf { sameWindow }.orEmpty()
        var changed=(prior.size-s.items.size).coerceAtLeast(0)
        val detached=if(structuralOnly) null else s.copy(items=s.items.mapIndexed { i,node ->
            val clean=node.copy(ref=null)
            prior.getOrNull(i)?.takeIf { it==clean } ?: clean.also { changed++ }
        })
        val change=when {
            sensitive -> "protected"
            structuralOnly -> "metadata"
            !sameWindow -> "window"
            prior.size!=s.items.size -> "structure"
            changed==0 && old==detached -> "unchanged"
            changed in 1..(s.items.size/4) -> "local"
            else -> "content"
        }
        if(change!="unchanged") version++
        if(interrupted || change!="unchanged") first=now
        val stable=change=="unchanged" && now-first>=120 && !loading && !popup && !s.visualFallbackSuggested
        val ttl=when {
            !stable -> 0L
            s.items.any { it.scrollable || it.listKey!=null } -> 650L
            s.packageName=="com.android.settings" -> 3000L
            else -> 1200L
        }
        previous=detached
        window=id
        val state=PageState(version,change,if(sensitive) 0 else s.items.size,
            if(structuralOnly) 0 else changed,stable,loading,popup,s.keyboardVisible,ttl,now)
        if(history.size==32) history.removeFirst()
        history.addLast(state)
        return state
    }
}
