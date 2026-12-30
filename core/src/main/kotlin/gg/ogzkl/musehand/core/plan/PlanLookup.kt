package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*

internal class PlanLookup(private val phone:PhoneActions,
    private val ahead:PlanLookahead, private val labels:List<String>) {
        var semantic:ScreenItem?=null
        fun candidates(s:ScreenSnapshot):List<ScreenItem> {
            semantic=null
            if(SearchRegion.rating(s)) {
                phone.diagnostics?.mark("rating_dialog",true)
                if(labels.any { it.trim().lowercase() !in setOf("取消","关闭","暂不","以后再说","not now","later","close","cancel","no thanks") })
                    return emptyList()
            }
            val matches=ahead.match(s,labels,phone.activePackage())
            if(matches.isNotEmpty() || phone.strictFreshness || !SearchRegion.entryLabel(labels) ||
                s.packageName!=phone.activePackage() || s.isLoading()) return matches
            val bar=SearchRegion.entry(s,phone.windowId()) ?: return matches
            if(SearchRegion.center(s,phone.windowId(),bar.centerX,bar.centerY)!=bar) return matches
            semantic=bar
            phone.diagnostics?.mark("plan_search_entry",true)
            return listOf(bar)
        }
}

internal suspend fun pollPlan(phone:PhoneActions, clock:Clock, tuning:PlanExecutor.Tuning,
    preparation:Preparation?, check:()->Unit, snapshot:suspend ()->ScreenSnapshot?,
    matched:(Long)->Unit, ms:Long, stableMiss:Boolean, test:(ScreenSnapshot)->Boolean):ScreenSnapshot? {
        var stableSince=clock.nowMs()
        var fingerprint:Triple<String?,Int,Int>?=null
        var samples=0
        val until = clock.nowMs() + ms
        while (true) {
            check()
            val priorEvent = phone.lastEventMs()
            val snap=snapshot()
            if(snap!=null && test(snap)) { matched(priorEvent); return snap }
            if(stableMiss && !phone.strictFreshness && phone.taskAdvice?.feature("stable_plan_miss")!=false) {
                if(snap==null || snap.incomplete || snap.protectedContent || snap.visualFallbackSuggested ||
                    snap.isLoading() || snap.items.size<3 || snap.packageName!=phone.activePackage() ||
                    phone.lastEventMs()!=priorEvent) {
                    fingerprint=null
                    samples=0
                } else {
                    val key=Triple(snap.packageName,phone.windowId(),TreeSignature.of(snap))
                    if(key!=fingerprint) { stableSince=clock.nowMs(); samples=0; fingerprint=key }
                    val rating=SearchRegion.rating(snap)
                    if(++samples>=3 && clock.nowMs()-stableSince >= (if(rating) 400L else 1600L) &&
                        clock.nowMs()-phone.lastStructuralMs()>=350L) {
                        phone.diagnostics?.mark("plan_missing",if(rating) "rating_dialog" else "stable")
                        return null
                    }
                }
            }
            if (clock.nowMs() >= until) return null
            val interval = when (phone.speed) {
                ActionSpeed.STABLE -> tuning.pollMs
                ActionSpeed.BALANCED -> minOf(tuning.pollMs, 100L)
                ActionSpeed.FAST -> minOf(tuning.pollMs, 75L)
            }
            phone.awaitChange(clock, priorEvent, minOf(preparation?.interval(interval,snap?.items?.size ?: 0,samples) ?: interval, (until - clock.nowMs()).coerceAtLeast(1)))
        }
    }
