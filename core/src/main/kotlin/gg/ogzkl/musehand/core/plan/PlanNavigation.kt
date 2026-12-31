// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import gg.ogzkl.musehand.core.plan.RunReport.Reason
import gg.ogzkl.musehand.core.plan.PlanExecutor.Stop

internal class PlanNavigation(
    private val phone: PhoneActions, private val clock: Clock, private val owner: () -> OwnerPolicy,
    private val tuning: PlanExecutor.Tuning, private val remaining: () -> Long,
    private val check: () -> Unit, private val navigateComplete: (Step, Long) -> Unit,
    private val launched: (String) -> Unit,
) {
    suspend fun home() {
        val start = clock.nowMs(); if (!phone.global(GlobalAction.HOME)) throw Stop(Reason.INPUT_FAILED)
        verifyWindow(start, minOf(remaining(), tuning.loadMs), Reason.HOME_NOT_REACHED, phone.homePackages()::contains)
        navigateComplete(Step.Home, start)
    }
    suspend fun open(names: List<String>) {
        val app = names.firstNotNullOfOrNull { (AppMatcher.match(phone.launcherApps(), it) as? AppMatcher.Result.Found)?.app } ?: throw Stop(Reason.APP_NOT_FOUND)
        if (app.packageName in owner().blockedPackages) throw Stop(Reason.POLICY)
        val start = clock.nowMs(); if (!phone.launch(app)) throw Stop(Reason.APP_NOT_OPENED)
        verifyWindow(start, minOf(remaining(), tuning.openMs), Reason.APP_NOT_OPENED) { it == app.packageName }
        launched(app.packageName); navigateComplete(Step.Open(names), start)
    }
    suspend fun openPage(page: SystemPage) {
        if (page.pkg in owner().blockedPackages) throw Stop(Reason.POLICY)
        val start = clock.nowMs(); if (!phone.openPage(page)) throw Stop(Reason.APP_NOT_OPENED)
        verifyWindow(start, minOf(remaining(), tuning.openMs), Reason.APP_NOT_OPENED) { phone.trustedDestination(page, it) }
        navigateComplete(Step.OpenPage(page), start)
    }
    suspend fun openUri(route: DirectRoute, uri: String) {
        if (route.pkg in owner().blockedPackages) throw Stop(Reason.POLICY)
        val start = clock.nowMs(); if (!phone.openRoute(route, uri)) throw Stop(Reason.APP_NOT_OPENED)
        verifyWindow(start, minOf(remaining(), tuning.openMs), Reason.APP_NOT_OPENED) { it == route.pkg }
        navigateComplete(Step.OpenUri(route, uri), start)
    }
    private suspend fun verifyWindow(start: Long, timeout: Long, failure: Reason, matches: (String) -> Boolean) =
        verifyTargetWindow(phone, clock, start, timeout, tuning.pollMs, failure, remaining, check, matches)
}
