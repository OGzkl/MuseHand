// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.plan

import gg.neighbor.musedive.core.command.ActionFeedback
import gg.neighbor.musedive.core.command.Clock
import gg.neighbor.musedive.core.command.OwnerPolicy
import gg.neighbor.musedive.core.command.PhoneActions
import gg.neighbor.musedive.core.command.ScreenSafety
import gg.neighbor.musedive.core.command.ScreenSnapshot
import gg.neighbor.musedive.core.command.Settle
import gg.neighbor.musedive.core.command.TapKind
import gg.neighbor.musedive.core.command.TargetResolver
import gg.neighbor.musedive.core.plan.PilotPlan.Step
import gg.neighbor.musedive.core.plan.RunReport.Reason

internal object PlanGuards {
    suspend fun optTap(
        phone: PhoneActions,
        clock: Clock,
        owner: () -> OwnerPolicy,
        labels: List<String>,
        next: Step?,
        check: () -> Unit,
        snapshot: suspend () -> ScreenSnapshot?,
    ) {
        check()
        val snap = snapshot() ?: return
        val window = phone.windowId()
        val beforePkg = snap.packageName
        val target = when (val resolved = TargetResolver.resolveLabels(snap, labels, phone.activePackage(), window)) {
            is TargetResolver.Result.Hit -> resolved.item
            else -> return
        }
        // Conditional guard never clicks yellow-tier irreversible actions automatically.
        if (ScreenSafety.yellowAction(target) != null) return
        val start = clock.nowMs()
        if (phone.tap(target.centerX, target.centerY, TapKind.Single, target) == null) return
        Settle.waitForQuiet(phone, clock, start)
        guardAppSwitch(phone, owner, beforePkg, next)
    }

    fun guardAppSwitch(phone: PhoneActions, owner: () -> OwnerPolicy, beforePkg: String?, next: Step?) {
        if (beforePkg == null || next is Step.Home || next is Step.Open || next is Step.OpenPage || next is Step.Back) return
        val policy = owner()
        // Let the next step's policy gate report Reason.POLICY if the landing app is owner-blocked or paused.
        if (policy.paused || policy.blocksAny(phone.visiblePackages())) return
        val afterPkg = phone.activePackage() ?: return
        if (ActionFeedback.isUnexpectedAppSwitch(beforePkg, afterPkg, phone.homePackages())) {
            throw PlanExecutor.Stop(Reason.UNEXPECTED_APP_SWITCH)
        }
    }
}