// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.ActionFeedback
import gg.ogzkl.musehand.core.command.Clock
import gg.ogzkl.musehand.core.command.OwnerPolicy
import gg.ogzkl.musehand.core.command.PhoneActions
import gg.ogzkl.musehand.core.command.ScreenSafety
import gg.ogzkl.musehand.core.command.ScreenSnapshot
import gg.ogzkl.musehand.core.command.Settle
import gg.ogzkl.musehand.core.command.TapKind
import gg.ogzkl.musehand.core.command.TargetResolver
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import gg.ogzkl.musehand.core.plan.RunReport.Reason

internal object PlanGuards {
    enum class OptTapOutcome(val skipped: Boolean, val detail: String) {
        EXECUTED(false, "executed"),
        SKIPPED_ABSENT(true, "skipped_absent"),
        SKIPPED_RISKY(true, "skipped_risky"),
        SKIPPED_NO_SCREEN(true, "skipped_no_screen"),
    }

    suspend fun optTap(
        phone: PhoneActions,
        clock: Clock,
        owner: () -> OwnerPolicy,
        labels: List<String>,
        next: Step?,
        check: () -> Unit,
        snapshot: suspend () -> ScreenSnapshot?,
    ): OptTapOutcome {
        check()
        val snap = snapshot() ?: return OptTapOutcome.SKIPPED_NO_SCREEN
        val window = phone.windowId()
        val beforePkg = snap.packageName
        val target = when (val resolved = TargetResolver.resolveLabels(snap, labels, phone.activePackage(), window)) {
            is TargetResolver.Result.Hit -> resolved.item
            TargetResolver.Result.PolicyBlocked -> throw PlanExecutor.Stop(Reason.POLICY)
            else -> return OptTapOutcome.SKIPPED_ABSENT
        }
        // Conditional guard never clicks yellow-tier irreversible actions automatically.
        if (ScreenSafety.yellowAction(target) != null) return OptTapOutcome.SKIPPED_RISKY
        val start = clock.nowMs()
        if (phone.tap(target.centerX, target.centerY, TapKind.Single, target) == null) {
            throw PlanExecutor.Stop(Reason.INPUT_FAILED)
        }
        Settle.waitForQuiet(phone, clock, start)
        guardAppSwitch(phone, owner, beforePkg, next)
        return OptTapOutcome.EXECUTED
    }

    fun guardAppSwitch(phone: PhoneActions, owner: () -> OwnerPolicy, beforePkg: String?, next: Step?) {
        if (beforePkg == null || next is Step.Home || next is Step.Open || next is Step.OpenPage || next is Step.OpenUri || next is Step.Back) return
        val policy = owner()
        // Let the next step's policy gate report Reason.POLICY if the landing app is owner-blocked or paused.
        if (policy.paused || policy.blocksAny(phone.visiblePackages())) return
        val afterPkg = phone.activePackage() ?: return
        if (ActionFeedback.isUnexpectedAppSwitch(beforePkg, afterPkg, phone.homePackages())) {
            throw PlanExecutor.Stop(Reason.UNEXPECTED_APP_SWITCH)
        }
    }
}