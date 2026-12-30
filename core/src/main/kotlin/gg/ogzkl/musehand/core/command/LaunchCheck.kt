// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.command.ActionResults.Companion.fail
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One launch, followed only by passive foreground checks. */
internal suspend fun verifyLaunch(phone: PhoneActions, clock: Clock, results: ActionResults,
    owner: () -> OwnerPolicy, app: LauncherApp, name: String, start: Long,
    awaitForeground: suspend () -> Boolean): JsonObject? {
    val d = phone.diagnostics
    if (!phone.launch(app)) {
        d?.mark("launch_stage", "rejected")
        return fail("could not open $name: appLaunchRejected")
    }
    d?.mark("launch_stage", "submitted")
    val reached = awaitForeground()
    if (!reached) {
        // A cold launch may still be replacing its splash window. Never launch twice.
        if (owner().paused || owner().blocksAny(phone.visiblePackages())) return fail(ActionCommands.BLOCKED)
        d?.mark("launch_stage", "recheck")
        var fresh = results.readable()
        for (wait in listOf(200L, 400L, 600L)) {
            if (fresh?.packageName == app.packageName && fresh.incomplete == false && phone.activePackage() == app.packageName) break
            clock.sleep(wait)
            if (owner().paused || owner().blocksAny(phone.visiblePackages())) return fail(ActionCommands.BLOCKED)
            if (phone.activePackage() == app.packageName) fresh = results.readable()
        }
        if (fresh?.packageName != app.packageName || fresh.incomplete || phone.activePackage() != app.packageName) {
            d?.mark("launch_ms", clock.nowMs() - start)
            return fail("could not open $name: appNotOpened", mapOf(
                "launch_submitted" to JsonPrimitive(true), "next" to JsonPrimitive("read_screen_before_retry")))
        }
    }
    val fgMs = (clock.nowMs() - start).coerceAtLeast(0L)
    d?.mark("foreground_reached_ms", fgMs)
    d?.mark("launch_stage", if (reached) "foreground" else "recovered")
    val wantSearch = phone.taskAdvice?.canPrepareSearch() == true
    if (wantSearch && !owner().paused && !owner().blocksAny(phone.visiblePackages())) {
        var usableMs: Long? = null
        for (wait in listOf(0L, 180L, 260L)) {
            if (wait > 0L) {
                val seen = phone.lastEventMs()
                phone.awaitChange(clock, seen, wait)
            }
            if (phone.activePackage() != app.packageName || owner().paused) break
            val snap = results.readable() ?: continue
            val win = phone.windowId()
            val ready = !snap.incomplete && !snap.protectedContent && !snap.isLoading() &&
                snap.packageName == app.packageName &&
                (SearchRegion.entry(snap, win) != null || snap.items.any { it.text.isNotBlank() || it.editable })
            if (ready) {
                usableMs = (clock.nowMs() - start).coerceAtLeast(0L)
                break
            }
        }
        usableMs?.let { d?.mark("first_usable_target_ms", it) }
    }
    val retMs = (clock.nowMs() - start).coerceAtLeast(0L)
    d?.mark("launch_return_ms", retMs)
    d?.mark("launch_ms", retMs)
    return null
}
