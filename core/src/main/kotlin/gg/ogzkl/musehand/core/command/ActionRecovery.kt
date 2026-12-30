// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.command.ActionResults.Companion.fail
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Recovery helpers for:
 * - #21: Recovering `settled` after a search-page recheck ONLY when prior instability was a
 *   benign transition (`loading` / `splash`), never erasing timeout, owner touch, or risky state.
 * - #23: Attaching a compact, safe fresh observation snapshot when a stale ref is rejected before
 *   delivery (`delivery = "not_sent"`, `repeat_input = false`), eliminating one extra `phone.screen`
 *   round-trip without ever auto-replaying the rejected tap.
 */
internal object ActionRecovery {
    fun resolveSettledAfterProbe(
        priorSettled: Boolean,
        unstableReason: String?,
        probe: SearchProbeResult,
        ownerTouchChanged: Boolean,
        d: InputDiagnostics?,
    ): Boolean {
        if (ownerTouchChanged) return false
        if (priorSettled) return probe.stable
        val recoverableTransition = unstableReason in setOf("loading", "splash")
        if (recoverableTransition && probe.stable && probe.sameWindowSafe) {
            d?.mark("settled_recovered_by_probe", true)
            return true
        }
        return false
    }

    suspend fun staleObservationReply(
        phone: PhoneActions,
        clock: Clock,
        owner: () -> OwnerPolicy,
        frames: VisualFrame,
        results: ActionResults,
    ): JsonObject {
        val base = fail(
            "stale observation; read screen again",
            mapOf(
                "delivery" to JsonPrimitive("not_sent"),
                "repeat_input" to JsonPrimitive(false),
            ),
        )
        val policy = owner()
        if (policy.paused || policy.guideOnly || !phone.readiness().accessibility) return base
        val beforeEvent = phone.lastEventMs()
        val beforeWin = phone.windowId()
        val start = clock.nowMs()
        val snap = results.readable() ?: return base
        val age = clock.nowMs() - start
        if (age !in 0L..450L || beforeEvent != phone.lastEventMs() || beforeWin != phone.windowId()) return base
        if (snap.isLoading() || snap.incomplete || snap.protectedContent || snap.visualFallbackSuggested ||
            snap.keyboardVisible || snap.items.size !in 1..60 ||
            ScreenSafety.privateWindow(snap.visiblePackages, snap.packageName) ||
            ScreenSafety.risky(snap.items) ||
            snap.items.any { it.password || it.isActiveInput() || ScreenSafety.yellowAction(it) != null }) {
            return base
        }
        val texts = ScreenItems.toJson(snap.items, height = snap.height, compact = true, pkg = snap.packageName)
        if (texts.toString().length > 5_000) return base
        val obsId = frames.observe(snap) ?: return base
        phone.diagnostics?.mark("stale_recovery_screen", true)
        return fail(
            "stale observation; use returned fresh screen before retrying",
            mapOf(
                "delivery" to JsonPrimitive("not_sent"),
                "repeat_input" to JsonPrimitive(false),
                "observation_id" to JsonPrimitive(obsId),
                "texts" to texts,
                "width" to JsonPrimitive(snap.width.toInt()),
                "height" to JsonPrimitive(snap.height.toInt()),
                "settled" to JsonPrimitive(true),
                "next" to JsonPrimitive("replan_from_returned_screen"),
            ),
        )
    }
}
