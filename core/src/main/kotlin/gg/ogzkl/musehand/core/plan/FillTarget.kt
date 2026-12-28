// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.RunReport.Reason

internal suspend fun fillTarget(
    phone: PhoneActions, clock: Clock, typer: TextTyper, text: String,
    shown: ScreenSnapshot, found: List<ScreenItem>, window: Int,
    pollMs: Long, remaining: () -> Long, check: () -> Unit,
) {
    val candidates = found.distinctBy { it.centerX.toInt() to it.centerY.toInt() }
    if (candidates.size > 1) throw PlanExecutor.Stop(Reason.LABEL_AMBIGUOUS)
    val target = candidates.singleOrNull() ?: throw PlanExecutor.Stop(Reason.LABEL_NOT_FOUND)
    if (window != phone.windowId() || !TargetResolver.isTargetValid(target, shown, phone.activePackage(), window)) {
        throw PlanExecutor.Stop(Reason.POLICY)
    }

    check()
    val beforeFocus = phone.focusedField()
    val beforeEpoch = phone.inputEpoch()
    val start = clock.nowMs()
    phone.tap(target.centerX, target.centerY, TapKind.Single, target) ?: throw PlanExecutor.Stop(Reason.INPUT_FAILED)
    val waitMs = if (beforeFocus == null) minOf(500L, remaining()) else minOf(phone.speed.quietMs, 250L, remaining())
    TargetResolver.awaitFocusArrival(phone, clock, beforeFocus, beforeEpoch, waitMs, pollMs)
    val field = typer.focused(minOf(TextTyper.FOCUS_WAIT_MS, remaining())) ?: throw PlanExecutor.Stop(Reason.INPUT_FAILED)
    if (field.password || phone.activePackage() != shown.packageName || phone.windowId() != window) throw PlanExecutor.Stop(Reason.POLICY)
    check()
    val ok = typer.type(field, text, TypeMethod.chain(null, phone.readiness().imeAccess)!!, clear = false).committed
    if (!ok) throw PlanExecutor.Stop(Reason.INPUT_FAILED)
    Settle.waitForQuiet(phone, clock, start, verified = true)
}

internal suspend fun scrollUntilTarget(
    phone: PhoneActions,
    clock: Clock,
    labels: List<String>,
    maxScrolls: Int,
    check: () -> Unit,
    snapshot: suspend () -> ScreenSnapshot?,
    scrollDown: suspend () -> Boolean,
) {
    val current = snapshot() ?: throw PlanExecutor.Stop(Reason.LABEL_NOT_FOUND)
    if (TargetResolver.matchSelectors(current, labels, phone.activePackage()).isNotEmpty()) return
    var lastSig = TreeSignature.structural(current)
    val visited = mutableSetOf(TreeSignature.of(current))
    repeat(maxScrolls) {
        check()
        val start = clock.nowMs()
        if (!scrollDown()) throw PlanExecutor.Stop(Reason.LABEL_NOT_FOUND)
        Settle.waitForQuiet(phone, clock, start, beforeStructural = lastSig)
        val snap = snapshot() ?: throw PlanExecutor.Stop(Reason.LABEL_NOT_FOUND)
        if (TargetResolver.matchSelectors(snap, labels, phone.activePackage()).isNotEmpty()) return
        val sig = TreeSignature.structural(snap)
        if (!visited.add(TreeSignature.of(snap))) throw PlanExecutor.Stop(Reason.LABEL_NOT_FOUND)
        lastSig = sig
    }
    throw PlanExecutor.Stop(Reason.LABEL_NOT_FOUND)
}

internal suspend fun verifyTargetWindow(
    phone: PhoneActions,
    clock: Clock,
    start: Long,
    timeout: Long,
    pollMs: Long,
    failure: Reason,
    remaining: () -> Long,
    check: () -> Unit,
    matches: (String) -> Boolean,
) {
    val until = clock.nowMs() + timeout
    while (true) {
        val waitUntil = clock.nowMs() + minOf((until - clock.nowMs()).coerceAtLeast(0), remaining())
        var matched = false
        while (true) {
            check()
            if (phone.activePackage()?.let(matches) == true) { matched = true; break }
            val left = waitUntil - clock.nowMs()
            if (left <= 0) break
            val seen = phone.lastEventMs()
            phone.awaitChange(clock, seen, minOf(pollMs, left))
        }
        if (!matched) throw PlanExecutor.Stop(failure)
        Settle.waitForQuiet(phone, clock, start, verified = true)
        check()
        if (phone.activePackage()?.let(matches) == true) return
        if (clock.nowMs() >= until) throw PlanExecutor.Stop(failure)
    }
}