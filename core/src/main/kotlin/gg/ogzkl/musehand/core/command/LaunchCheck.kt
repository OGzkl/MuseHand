// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.command.ActionResults.Companion.fail
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class LaunchCheckResult(val error: JsonObject? = null, val usableSnap: ScreenSnapshot? = null, val eventAt: Long = 0L)

/** One launch, followed only by passive foreground checks; hands off first usable sample to avoid duplicate probes (#18). */
internal suspend fun verifyLaunch(phone: PhoneActions, clock: Clock, results: ActionResults,
    owner: () -> OwnerPolicy, app: LauncherApp, name: String, start: Long,
    awaitForeground: suspend () -> Boolean): LaunchCheckResult {
    val d = phone.diagnostics
    if (!phone.launch(app)) {
        d?.mark("launch_stage", "rejected")
        return LaunchCheckResult(error = fail("could not open $name: appLaunchRejected"))
    }
    d?.mark("launch_stage", "submitted")
    val reached = awaitForeground()
    if (!reached) {
        // A cold launch may still be replacing its splash window. Never launch twice.
        if (owner().paused || owner().blocksAny(phone.visiblePackages())) return LaunchCheckResult(error = fail(ActionCommands.BLOCKED))
        d?.mark("launch_stage", "recheck")
        var fresh = results.readable()
        for (wait in listOf(200L, 400L, 600L)) {
            if (fresh?.packageName == app.packageName && fresh.incomplete == false && phone.activePackage() == app.packageName) break
            clock.sleep(wait)
            if (owner().paused || owner().blocksAny(phone.visiblePackages())) return LaunchCheckResult(error = fail(ActionCommands.BLOCKED))
            if (phone.activePackage() == app.packageName) fresh = results.readable()
        }
        if (fresh?.packageName != app.packageName || fresh.incomplete || phone.activePackage() != app.packageName) {
            d?.mark("launch_ms", clock.nowMs() - start)
            return LaunchCheckResult(error = fail("could not open $name: appNotOpened", mapOf(
                "launch_submitted" to JsonPrimitive(true), "next" to JsonPrimitive("read_screen_before_retry"))))
        }
    }
    val fgMs = (clock.nowMs() - start).coerceAtLeast(0L)
    d?.mark("foreground_reached_ms", fgMs)
    d?.mark("launch_stage", if (reached) "foreground" else "recovered")
    val wantSearch = phone.taskAdvice?.canPrepareSearch() == true
    var usableSnap: ScreenSnapshot? = null
    var usableEvent = 0L
    if (wantSearch && !owner().paused && !owner().blocksAny(phone.visiblePackages())) {
        var usableMs: Long? = null
        for (wait in listOf(0L, 180L, 260L)) {
            if (wait > 0L) {
                val seen = phone.lastEventMs()
                phone.awaitChange(clock, seen, wait)
            }
            if (phone.activePackage() != app.packageName || owner().paused) break
            val evBefore = phone.lastEventMs()
            val snap = results.readable() ?: continue
            val win = phone.windowId()
            val ready = !snap.incomplete && !snap.protectedContent && !snap.isLoading() &&
                snap.packageName == app.packageName && phone.lastEventMs() == evBefore &&
                !ContentReadiness.pending(snap, true) && SearchRegion.entry(snap, win)?.enabled == true
            if (ready) {
                usableMs = (clock.nowMs() - start).coerceAtLeast(0L)
                usableSnap = snap
                usableEvent = evBefore
                break
            }
        }
        usableMs?.let { d?.mark("first_usable_target_ms", it) }
    }
    val retMs = (clock.nowMs() - start).coerceAtLeast(0L)
    d?.mark("launch_return_ms", retMs)
    d?.mark("launch_ms", retMs)
    return LaunchCheckResult(usableSnap = usableSnap, eventAt = usableEvent)
}
