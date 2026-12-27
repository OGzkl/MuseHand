package gg.neighbor.musedive.a11y

import android.os.SystemClock
import gg.neighbor.musedive.core.command.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal class ObservationBuffer(private val base:PhoneActions, private val eligible:()->Boolean,
    private val generation:()->Long, private val allowed:(String)->Boolean,
    private val report:(String,PageState?,Long)->Unit = {_,_,_->},
    private val serviceEvents:()->StateFlow<Long>? = { PilotAccessibilityService.current?.changes },
    private val refresh:()->Unit = { PilotAccessibilityService.current?.freshWindowState() }
) : PhoneActions by base, PageObserver {
    private data class Stamp(val pkg:String,val window:Int,val rotation:Int,val touch:Long,val generation:Long,
        val event:Long,val visible:Set<String>)
    private data class Entry(val stamp:Stamp,val snapshot:ScreenSnapshot,val state:PageState)
    private val timeline=PageTimeline()
    private var slot:Entry?=null
    private var listeningSlot:Entry?=null
    private var read:Entry?=null
    private var published:Entry?=null
    private var lastStamp:Stamp?=null
    private var pixels:IntArray?=null
    private var session=0L
    private var revision=0L
    @Volatile private var running=false
    @Synchronized override fun forget() {
        published=null
        read=null
    }
    private fun now()=SystemClock.uptimeMillis()

    private fun rawStamp():Stamp? {
        refresh()
        val pkg=base.activePackage() ?: return null
        val visible=base.visiblePackages().toSet()
        if(pkg !in visible || visible.any { !allowed(it) } || ScreenSafety.privateWindow(visible,pkg)) return null
        val w=base.windowId()
        if(w<0) return null
        return Stamp(pkg,w,base.rotation(),base.touchEpoch(),generation(),base.lastEventMs(),visible)
    }

    private fun stamp():Stamp? {
        if(!running || !eligible()) return null
        return rawStamp()
    }

    /** Zero-side-effect foreground snapshot prewarm during the voice listening window. */
    suspend fun warmListening() {
        val key = rawStamp() ?: return
        val snap = base.snapshot() ?: return
        if (snap.incomplete || snap.protectedContent || snap.items.isEmpty() || snap.packageName != key.pkg ||
            ScreenSafety.privateWindow(snap.visiblePackages, snap.packageName) || ScreenSafety.risky(snap.items)) return
        val afterKey = rawStamp() ?: return
        if (afterKey != key) return
        val at = now()
        val state = PageState(0L, "listening_warm", snap.items.size, 0, true, false,
            snap.items.any { it.dialogPart != null }, snap.keyboardVisible, LISTENING_WARM_TTL_MS, at)
        synchronized(this) {
            if (!running) listeningSlot = Entry(key, snap, state)
        }
    }

    @Synchronized private fun clear(end:Boolean) {
        revision++
        slot=null
        listeningSlot=null
        read=null
        published=null
        pixels=null
        lastStamp=null
        if(end) {
            running=false
            session++
            timeline.reset()
        } else timeline.invalidate()
    }

    @Synchronized private fun observe(s:ScreenSnapshot?, key:Stamp?, start:Long, background:Boolean):PageState? {
        revision++
        slot=null
        if(!background) read=null
        if(key==null || s==null || s.packageName!=key.pkg || key!=stamp()) {
            timeline.invalidate()
            if(running) report("invalid",null,now()-start)
            return null
        }
        val interrupted=key!=lastStamp
        if(lastStamp?.copy(event=key.event)!=key) pixels=null
        lastStamp=key
        val state=timeline.record(s,key.window,now(),interrupted)
        if(state.change=="protected") {
            pixels=null
            published=null
            read=null
        } else {
            val entry=Entry(key,s,state)
            if(background && state.stable) slot=entry
            if(!background) read=entry
        }
        report(if(background) "sample" else "read",state,now()-start)
        if(interrupted && key.event>0 && now()-key.event in 0..5000)
            report("event_lag",state,now()-key.event)
        return state
    }

    // An event invalidates immediately via stamp. Coalesce scroll bursts, then verify a second frame.
    fun watch(scope:CoroutineScope,active:Flow<Boolean>) = scope.launch {
        active.distinctUntilChanged().collectLatest { on ->
            if(!on) return@collectLatest
            running=true
            try {
                var next=0L
                var wait=150L
                while(isActive) {
                    try {
                        val events=serviceEvents()
                        if(events==null || !eligible()) {
                            synchronized(this@ObservationBuffer) { if(lastStamp!=null) clear(false) }
                            delay(1000)
                            continue
                        }
                        val event=events.value
                        val changed=withTimeoutOrNull(maxOf(wait,next-now())) { events.first { it!=event } }
                        if(changed!=null) { wait=150; continue }
                        val start=now()
                        val token=synchronized(this@ObservationBuffer) { revision }
                        val key=stamp()
                        if(key==null) {
                            synchronized(this@ObservationBuffer) { if(token==revision) clear(false) }
                            wait=1000
                            continue
                        }
                        val snap=base.snapshot()
                        currentCoroutineContext().ensureActive()
                        val state=synchronized(this@ObservationBuffer) {
                            if(revision==token) observe(snap,key,start,true) else null
                        }
                        next=start+250
                        wait=when {
                            now()-start>180 -> 3000
                            state==null -> 500
                            state.stable -> state.ttl
                            state.change=="protected" || state.change=="metadata" || state.popup -> 3000
                            state.loading || state.change=="unchanged" -> 1000
                            else -> 150
                        }
                    } catch(e:CancellationException) { throw e }
                    catch(_:Exception) {
                        clear(false)
                        report("error",null,0)
                        delay(1500)
                    }
                }
            } finally { clear(true) }
        }
    }

    override suspend fun snapshot():ScreenSnapshot? {
        if(!running || !eligible()) return base.snapshot()
        val start=now()
        val token=synchronized(this) { session }
        val key=stamp()
        val s=base.snapshot()
        synchronized(this) { if(session==token) observe(s,key,start,false) }
        return s
    }

    @Synchronized override fun preview():ScreenSnapshot? {
        val warm = listeningSlot
        listeningSlot = null
        if (warm != null) {
            val warmAge = now() - warm.state.at
            if (warmAge in 0..warm.state.ttl && warm.stamp == rawStamp()) {
                diagnostics?.mark("preview_change", warm.state.change)
                diagnostics?.mark("preview_age_ms", warmAge)
                report("hit", warm.state, warmAge)
                return warm.snapshot
            }
        }
        if(!running || !eligible()) return null
        val e=slot
        slot=null
        val age=if(e==null) 0L else now()-e.state.at
        if(e==null || age !in 0..e.state.ttl || e.stamp!=stamp()) {
            report(if(e==null) "miss" else "expired",e?.state,age)
            return null
        }
        read=e
        revision++
        diagnostics?.mark("preview_change",e.state.change)
        diagnostics?.mark("preview_age_ms",age)
        report("hit",e.state,age)
        return e.snapshot
    }

    @Synchronized override fun completed(command:String,ok:Boolean,attempted:Boolean) {
        if(!running || !eligible()) { read=null; published=null; return }
        if(command=="phone.screen") {
            published=if(ok) read?.takeIf { it.state.change!="metadata" }?.let { e ->
                val safe=e.snapshot.items.filter { !it.editable && !it.password }.take(400).map { it.copy(ref=null) }
                e.copy(snapshot=e.snapshot.copy(items=safe))
            } else null
            report(if(ok) "screen" else "failed",read?.state,0)
        } else if(attempted) {
            report(if(ok) "action_ok" else "action_failed",read?.state,0)
            published=null
            slot=null
            revision++
        }
        read=null
    }

    // Preserve existing strict observation_id/frame validation. A bare label may only move uniquely.
    @Synchronized override fun accepts(target:ScreenItem?):Boolean {
        val prior=published ?: return true
        if(!running || !eligible()) return true
        val fresh=read
        val valid=fresh!=null && fresh.stamp==stamp() &&
            prior.stamp.copy(event=fresh.stamp.event)==fresh.stamp && !fresh.state.loading &&
            prior.state.popup==fresh.state.popup && prior.state.keyboard==fresh.state.keyboard
        if(valid) {
            if(prior.state.version==fresh.state.version) return true
            if(target!=null && !target.editable && target.text.isNotBlank()) {
                fun matches(n:ScreenItem)=n.text==target.text && n.resourceId==target.resourceId &&
                    n.app==target.app && n.role==target.role && n.enabled && n.within==target.within &&
                    n.description==target.description && n.listKey==target.listKey && n.row==target.row
                val before=prior.snapshot.items.singleOrNull(::matches)
                if(before!=null && before.checked==target.checked && before.selected==target.selected &&
                    before.clickable==target.clickable && before.dialogPart==target.dialogPart &&
                    fresh.snapshot.items.count(::matches)==1) {
                    report("revalidated",fresh.state,prior.state.version)
                    return true
                }
            }
            if(prior.snapshot==fresh.snapshot.copy(items=fresh.snapshot.items.map { it.copy(ref=null) })) return true
        }
        report("stale",fresh?.state,prior.state.version)
        return false
    }

    override suspend fun screenshot(request:ShotRequest):Screenshot {
        val key=stamp()
        val result=base.screenshot(request)
        val grid=request.vision?.grid
        if(key!=null && grid?.size==384 && request.crop==null && key==stamp()) synchronized(this) {
            if(lastStamp==key && read?.state?.change !in listOf(null,"protected","metadata")) {
                val old=pixels
                if(old!=null) {
                    val delta=grid.indices.count { (old[it] and 0xf0f0f0)!=(grid[it] and 0xf0f0f0) }
                    if(delta>0) {
                        slot=null
                        timeline.invalidate()
                        revision++
                        report("visual",timeline.current,delta.toLong())
                    }
                }
                pixels=grid.copyOf()
            }
        }
        return result
    }

    private companion object {
        const val LISTENING_WARM_TTL_MS = 2_500L
    }
}
