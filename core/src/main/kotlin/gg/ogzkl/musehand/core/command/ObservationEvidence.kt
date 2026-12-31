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

    fun compare(old:List<Anchor>,fresh:List<Anchor>,direction:String,diag:InputDiagnostics?): Boolean? {
        if (old.isEmpty() || fresh.isEmpty() || direction !in setOf("down","up")) return null
        val prior=old.associateBy { it.key }
        val shifts=fresh.mapNotNull { a -> prior[a.key]?.let { a.container to it.y-a.y } }
        diag?.mark("new_anchors",fresh.size-shifts.size)
        val groups=shifts.filter { abs(it.second)>=6 }.groupBy { it.first }.values.filter { it.size>=2 }
        val match=groups.singleOrNull() ?: return null
        val offsets=match.map { it.second }.sorted()
        val median=offsets[offsets.size/2]
        if (offsets.count { abs(it-median)<=8 }*4 < offsets.size*3) return null
        diag?.mark("distance_dp",median)
        diag?.mark("movement",if ((median>0)==(direction=="down")) "aligned" else "opposite")
        return (median > 0) == (direction == "down")
    }

    fun advanced(old: List<Anchor>, fresh: ScreenSnapshot, direction: String, start: Long, phone: PhoneActions): Boolean {
        if (fresh.incomplete || fresh.protectedContent || fresh.isLoading() || direction !in setOf("up", "down")) return false
        val next = anchors(fresh)
        val aligned = compare(old, next, direction, phone.diagnostics)
        val e = phone.scrollEvidence()?.takeIf { it.time > start && it.window == phone.windowId() && it.pkg == fresh.packageName }
        val delta = e?.deltaY?.takeIf { it != 0 }
        if (aligned == false || (delta != null && (delta > 0) != (direction == "down"))) return false
        if (aligned == true) return true
        val prior = old.mapTo(hashSetOf()) { it.key }
        return delta != null && prior.isNotEmpty() && next.any { it.key !in prior }
    }
    fun confirmStep(phone: PhoneActions, before: ScreenSnapshot, after: ScreenSnapshot, direction: String, start: Long): Boolean {
        val advice = phone.taskAdvice ?: return true
        val policy = advice.swipePolicy()
        if (policy.stopReason == "sequence_mismatch") return false
        if (!policy.requiresProgress) return true
        val progress = !before.incomplete && !before.protectedContent && !before.isLoading() &&
            advanced(anchors(before), after, direction, start, phone)
        advice.confirmPage(progress, phone.diagnostics)
        return progress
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

/** Stable structural identity for a target region candidate across consecutive samples (#19). */
internal data class RegionTargetKey(
    val pkg: String?,
    val window: Int,
    val role: String?,
    val resourceId: String?,
    val containerKey: String?,
    val row: Int?,
    val text: String,
    val bounds: List<Int>,
    val nodeIdentity: String? = null,
) {
    fun sameCandidate(other: RegionTargetKey, maxDriftDp: Int = 8): Boolean {
        if (pkg != other.pkg || window != other.window) return false
        if (nodeIdentity != null && nodeIdentity != other.nodeIdentity) return false
        if (role != other.role || resourceId != other.resourceId) return false
        if (containerKey != other.containerKey || row != other.row) return false
        if (text != other.text) return false
        if (bounds.size != 4 || other.bounds.size != 4) return false
        return abs(bounds[0] - other.bounds[0]) <= maxDriftDp &&
            abs(bounds[1] - other.bounds[1]) <= maxDriftDp &&
            abs(bounds[2] - other.bounds[2]) <= maxDriftDp &&
            abs(bounds[3] - other.bounds[3]) <= maxDriftDp
    }

    companion object {
        fun of(item: ScreenItem, pkg: String?, window: Int): RegionTargetKey = RegionTargetKey(
            nodeIdentity = item.nodeIdentity,
            pkg = item.app ?: pkg,
            window = item.windowId ?: window,
            role = item.role,
            resourceId = item.resourceId,
            containerKey = item.listKey ?: item.within,
            row = item.row,
            text = ScreenText.fold(item.text),
            bounds = listOf(item.left.toInt(), item.top.toInt(), item.right.toInt(), item.bottom.toInt()),
        )
    }
}

/** Target-region stability gate with full-page safety, occlusion checks, and distinct-sample proof (#19). */
internal object RegionStability {
    private val overlayTokens = setOf("overlay", "mask", "popup", "toast", "banner", "snackbar", "sheet", "cover")

    fun pageSafe(obs: ObservedSnapshot, phone: PhoneActions): Boolean {
        val s = obs.snap
        if (obs.windowBefore != obs.windowAfter || obs.rotationBefore != obs.rotationAfter ||
            obs.touchBefore != obs.touchAfter || obs.inputEpochBefore != obs.inputEpochAfter
        ) return false
        if (s.packageName == null || s.packageName != obs.pkg || s.packageName != phone.activePackage()) return false
        if (obs.windowAfter < 0 || obs.windowAfter != phone.windowId()) return false
        if (s.activeWindow != null && s.activeWindow != obs.windowAfter) return false
        if (phone.rotation() != obs.rotationAfter || phone.touchEpoch() != obs.touchAfter) return false
        if (phone.visiblePackages() != obs.visible) return false
        if (s.incomplete || s.protectedContent || s.isLoading()) return false
        if (ScreenSafety.privateWindow(s.visiblePackages, s.packageName) || ScreenSafety.risky(s.items)) return false
        if (s.items.any { it.password || it.dialogPart != null }) return false
        return true
    }

    fun unoccluded(snap: ScreenSnapshot, target: ScreenItem): Boolean {
        if (target.width <= 0.0 || target.height <= 0.0) return false
        return snap.items.none { other ->
            if (other === target) return@none false
            if (other.dialogPart != null) return@none true
            if (!overlaps(other, target)) return@none false
            if (other.windowId != null && target.windowId != null && other.windowId != target.windowId) return@none true
            if (other.guardedClick) return@none true
            if (isOverlayNode(other)) return@none true
            val nested = contains(other, target) || contains(target, other)
            val sameRow = target.listKey != null && other.listKey == target.listKey && target.row != null && other.row == target.row
            !nested && !sameRow && (other.clickable || other.editable) &&
                target.centerX in other.left..other.right && target.centerY in other.top..other.bottom
        }
    }

    fun pairStable(
        a: ObservedSnapshot,
        b: ObservedSnapshot,
        keyA: RegionTargetKey,
        keyB: RegionTargetKey,
        phone: PhoneActions,
        minGapMs: Long = 0L,
    ): Boolean {
        if (!b.isDistinctSampleFrom(a)) return false
        if (b.source == SnapshotSource.PREVIEW_CACHE) return false
        if (!pageSafe(a, phone) || !pageSafe(b, phone)) return false
        if (a.pkg != b.pkg || a.windowAfter != b.windowAfter || a.rotationAfter != b.rotationAfter ||
            a.touchAfter != b.touchAfter || a.visible != b.visible
        ) return false
        if (b.readEnd - a.readEnd < minGapMs) return false
        return keyA.sameCandidate(keyB)
    }

    private fun overlaps(a: ScreenItem, b: ScreenItem): Boolean =
        a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top

    private fun contains(outer: ScreenItem, inner: ScreenItem): Boolean =
        outer.left <= inner.left + 1.0 && outer.right >= inner.right - 1.0 &&
            outer.top <= inner.top + 1.0 && outer.bottom >= inner.bottom - 1.0

    private fun isOverlayNode(item: ScreenItem): Boolean {
        val role = item.role?.lowercase().orEmpty()
        val id = item.resourceId?.lowercase().orEmpty()
        return overlayTokens.any { it in role || it in id }
    }
}
