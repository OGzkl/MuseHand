package gg.ogzkl.musehand.core.command

internal data class SearchProbeResult(
    val snap: ScreenSnapshot?,
    val stable: Boolean,
    val focusedReady: Boolean,
    val sameWindowSafe: Boolean,
    val ownerTouched: Boolean,
) {
    val first: ScreenSnapshot? get() = snap
    val second: Boolean get() = stable
}

/** One read-only recheck of a transitioning search page, within the action settle budget. */
internal suspend fun searchProbe(phone:PhoneActions,clock:Clock,start:Long,s:ScreenSnapshot,
    target:ScreenItem?,launch:String?,owner:()->OwnerPolicy,read:suspend ()->ScreenSnapshot?):SearchProbeResult? {
    if(phone.taskAdvice?.canPrepareSearch()!=true || phone.strictFreshness) return null
    val pkg=launch ?: target?.takeIf(SearchRegion::header)?.app ?: return null
    val touch=phone.touchEpoch()
    fun allowed()=phone.activePackage()==pkg && phone.touchEpoch()==touch &&
        owner().let { !it.paused && !it.guideOnly && !it.blocksAny(phone.visiblePackages()+pkg) }
    if(s.packageName!=pkg || s.protectedContent || s.items.any { it.password || it.dialogPart!=null || it.guardedClick } ||
        !allowed() || ScreenSafety.risky(s.items) || SearchRegion.rating(s)) return null
    val entry=SearchRegion.entry(s,phone.windowId())
    val d=phone.diagnostics
    if(entry!=null && (launch!=null || entry.editable && entry.focused)) {
        d?.mark("search_probe","ready")
        return null
    }
    if(launch!=null && !s.visualFallbackSuggested && !s.incomplete && !s.isLoading() && s.items.size>=4) return null
    val began=clock.nowMs()
    val budget=minOf(300L,Settle.CAP_MS-(began-start))
    if(budget<=0) { d?.mark("search_probe","budget"); return null }
    if(phone.diagnostics?.snapshot()?.get("tree_remote_ms")?.toLongOrNull()?.let { it>=250 }==true &&
        phone.lastEventMs()<=start) { d?.mark("search_probe","slow_tree"); return null }
    val event=phone.lastEventMs()
    phone.awaitChange(clock,event,budget)
    if(!allowed()) return SearchProbeResult(null, false, false, false, phone.touchEpoch() != touch)
    if(event==phone.lastEventMs() && phone.diagnostics?.snapshot()?.containsKey("tree_remote_ms")==true) {
        d?.mark("search_probe","remote_unchanged")
        return null
    }
    val before=phone.lastEventMs()
    val window=phone.windowId()
    val fresh=read()
    d?.mark("search_probe_ms",clock.nowMs()-began)
    if(!allowed() || fresh?.packageName!=pkg) return SearchProbeResult(null, false, false, false, phone.touchEpoch() != touch)
    val safe = !fresh.protectedContent && !ScreenSafety.risky(fresh.items) &&
        !ScreenSafety.privateWindow(fresh.visiblePackages, fresh.packageName) &&
        fresh.items.none { it.password || it.dialogPart != null || it.guardedClick } && !SearchRegion.rating(fresh)
    val ready=SearchRegion.entry(fresh,window)
    val focusedReady = ready?.editable == true && ready.focused
    val stable=safe && window>=0 && window==phone.windowId() && before==phone.lastEventMs() &&
        !fresh.isLoading() && !fresh.incomplete && !fresh.visualFallbackSuggested &&
        (launch!=null || focusedReady)
    d?.mark("search_probe",when { !stable -> "unstable";ready==null -> "no_entry";else -> "refreshed" })
    return SearchProbeResult(fresh, stable, focusedReady, safe && window>=0 && window==phone.windowId(), phone.touchEpoch() != touch)
}
