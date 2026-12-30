package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.abs

/** Align unique visible labels in a single scrolling container. Never retain or log label text. */
internal object Movement {
    data class Anchor(val key:Int,val container:String?,val y:Int)
    fun anchors(s:ScreenSnapshot):List<Anchor> = s.items.asSequence()
        .filter { it.app==s.packageName && it.text.isNotBlank() && !it.password && !it.editable && it.dialogPart==null }
        .take(400).map { Anchor(listOf(it.text,it.resourceId,it.listKey).hashCode(),it.listKey,it.centerY.toInt()) }
        .groupBy { it.key }.values.mapNotNull { it.singleOrNull() }

    fun compare(old:List<Anchor>,fresh:List<Anchor>,direction:String,diag:InputDiagnostics?) {
        if (old.isEmpty() || fresh.isEmpty() || direction !in setOf("down","up")) return
        val prior=old.associateBy { it.key }
        val shifts=fresh.mapNotNull { a -> prior[a.key]?.let { a.container to it.y-a.y } }
        diag?.mark("new_anchors",fresh.size-shifts.size)
        val groups=shifts.filter { abs(it.second)>=6 }.groupBy { it.first }.values.filter { it.size>=2 }
        val match=groups.singleOrNull() ?: return
        val offsets=match.map { it.second }.sorted()
        val median=offsets[offsets.size/2]
        if (offsets.count { abs(it-median)<=8 }*4 < offsets.size*3) return
        diag?.mark("distance_dp",median)
        diag?.mark("movement",if ((median>0)==(direction=="down")) "aligned" else "opposite")
    }
}

internal data class ReadStamp(val window: Int, val event: Long, val rotation: Int, val touch: Long) {
    companion object {
        fun of(phone: PhoneActions) = ReadStamp(phone.windowId(), phone.lastEventMs(), phone.rotation(), phone.touchEpoch())
    }
}

internal object PopupPolicy {
    private val defer = Params(JsonObject(mapOf("dismiss_popup" to JsonPrimitive(true))))
    fun candidate(s:ScreenSnapshot, window:Int):ControlGoal? {
        if (s.incomplete || s.protectedContent || s.keyboardVisible || window<0 || s.activeWindow!=null && s.activeWindow!=window ||
            s.items.any { it.password || it.editable || it.app!=s.packageName || it.windowId!=window }) return null
        val title=s.items.singleOrNull { it.dialogPart=="android:id/alertTitle" } ?: return null
        val button=s.items.singleOrNull { it.dialogPart=="android:id/button2" } ?: return null
        if (title.app==null || button.ref==null || (button.resourceId!=null && button.resourceId!=button.dialogPart)) return null
        return ControlGoal.resolve(defer,s,button)
    }

    data class Result(val snapshot: ScreenSnapshot?, val verified: Boolean)

    suspend fun afterLaunch(phone:PhoneActions, clock:Clock, pkg:String, s:ScreenSnapshot, allowed:()->Boolean): Result? {
        if (!allowed() || pkg.startsWith("com.android.") || pkg=="android" || phone.activePackage()!=pkg) return null
        val window=phone.windowId()
        val touch=phone.touchEpoch()
        if (s.packageName!=pkg || s.items.none { it.dialogPart!=null }) return null
        val d=phone.diagnostics
        val goal=candidate(s,window) ?: return run { d?.mark("popup","manual_or_unknown"); null }
        val event=phone.lastEventMs()
        val fresh=phone.snapshot() ?: return null
        val item=candidate(fresh,window)?.item ?: return null
        if (TreeSignature.of(s)!=TreeSignature.of(fresh) || item.copy(ref=null)!=goal.item.copy(ref=null) || fresh.packageName!=pkg || phone.activePackage()!=pkg ||
            phone.windowId()!=window || phone.touchEpoch()!=touch || phone.lastEventMs()!=event || !allowed()) return null
        d?.mark("popup","defer_attempt")
        val at=clock.nowMs()
        phone.tap(item.centerX,item.centerY,TapKind.Single,item.copy(guardedClick=true)) ?: return Result(phone.snapshot(),false)
        var proof: ObservedSnapshot? = null
        val stable=Settle.waitForQuiet(phone,clock,at,onObserved={ proof=it })
        val after=proof?.takeIf { it.isReusable(phone,clock.nowMs()) }?.snap ?: phone.snapshot()
        val ok=stable && after!=null && goal.matches(after) && after.items.isNotEmpty() &&
            after.items.none { it.dialogPart!=null } && phone.activePackage()==pkg
        d?.mark("popup",if(ok) "deferred_verified" else "unverified")
        d?.mark("popup_ms",clock.nowMs()-at)
        return Result(after,ok)
    }
}
