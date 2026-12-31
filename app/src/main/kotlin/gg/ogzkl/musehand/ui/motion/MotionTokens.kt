// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui.motion

/** Unified animation duration, VSync cadence, and smoothing tokens for MuseHand 15.16 (P1-01, P1-02, P1-04). */
object MotionTokens {
    // Tactile press / rebound feedback
    const val AVATAR_PRESS_MS = 80
    const val AVATAR_REBOUND_MS = 220
    const val KEY_PRESS_MS = 70
    const val KEY_RELEASE_MS = 180

    // Home stage & welcome transitions
    const val AVATAR_LIFT_MS = 480
    const val AVATAR_RESTORE_MS = 380
    const val WELCOME_ENTRANCE_MS = 640
    const val WELCOME_DELAY_MS = 120
    const val WELCOME_FIRST_FRAME_WAIT_MS = 550L
    const val WELCOME_FADE_OUT_MS = 400
    const val READY_FADE_IN_MS = 480
    const val PORTRAIT_CROSSFADE_MS = 340

    // Native portrait video transitions
    const val VIDEO_REVEAL_MS = 420
    const val VIDEO_END_FADE_MS = 240

    // Overlay gestures & VSync cadences
    const val DOCK_GUIDE_FADE_MS = 180
    const val DOCK_SNAP_MS = 180L
    const val OVERLAY_ACTIVE_INTERVAL_MS = 16L
    const val OVERLAY_STEADY_INTERVAL_MS = 33L

    // Time-based exponential smoothing constants for MicWave (invariant across refresh rates)
    const val MIC_WAVE_ATTACK_TAU_MS = 35f
    const val MIC_WAVE_RELEASE_TAU_MS = 140f
}
