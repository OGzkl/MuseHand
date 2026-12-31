// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/**
 * Snapshot of safety conditions checked immediately before any physical input injection (#05).
 * Covers owner pause, owner touch, voice steering revision, screen lock, Muse connection,
 * gate generation epoch, and coroutine liveness.
 */
data class PermitState(
    val paused: Boolean,
    val touchEpoch: Long,
    val touchAtStart: Long,
    val steeringVersion: Long,
    val steeringAtStart: Long,
    val screenLocked: Boolean,
    val museConnected: Boolean,
    val generation: Long,
    val epoch: Long,
    val coroutineActive: Boolean,
)

sealed class PermitVerdict {
    data object Allowed : PermitVerdict()
    data class Denied(val reason: String, val requiresHuman: Boolean = false) : PermitVerdict()
}

/**
 * Centralized execution permit guard and isolated cleanup helper (#05).
 */
object ExecutionPermit {
    fun checkBeforeInput(state: PermitState): PermitVerdict = when {
        !state.coroutineActive -> PermitVerdict.Denied("coroutine_cancelled")
        state.touchEpoch != state.touchAtStart -> PermitVerdict.Denied("owner_touch", requiresHuman = true)
        state.paused -> PermitVerdict.Denied("owner_paused")
        state.screenLocked -> PermitVerdict.Denied("screen_locked")
        !state.museConnected -> PermitVerdict.Denied("muse_disconnected")
        state.steeringVersion != state.steeringAtStart -> PermitVerdict.Denied("owner_steered")
        state.generation != state.epoch -> PermitVerdict.Denied("generation_changed")
        else -> PermitVerdict.Allowed
    }

    /**
     * Runs each cleanup action independently so an exception in an earlier cleanup step
     * (e.g. control light or cache teardown) can NEVER prevent later mandatory cleanup
     * such as releasing [CommandGate.leave].
     */
    fun runIsolatedCleanup(vararg steps: () -> Unit) {
        for (step in steps) {
            runCatching { step() }
        }
    }
}
