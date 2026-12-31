// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui.motion

import android.animation.ValueAnimator
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import gg.ogzkl.musehand.a11y.shizuku.ShizukuBridge

/** Unified easing curves and animation-policy helper distinguishing user settings vs Shizuku task boost (P1-01, P1-08). */
object MotionEasing {
    val Emphasized: Easing = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)
    val Standard: Easing = CubicBezierEasing(0.2f, 0.0f, 0.2f, 1.0f)
    val Decelerate: Easing = LinearOutSlowInEasing

    fun pressSpring(): SpringSpec<Float> = spring(dampingRatio = 0.78f, stiffness = 480f)
    fun subtleSpring(): SpringSpec<Float> = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 420f)

    fun liftTween(entered: Boolean): TweenSpec<Float> = tween(
        durationMillis = if (entered) MotionTokens.AVATAR_LIFT_MS else MotionTokens.AVATAR_RESTORE_MS,
        easing = Emphasized,
    )

    fun welcomeEntranceTween(): TweenSpec<Float> = tween(
        durationMillis = MotionTokens.WELCOME_ENTRANCE_MS,
        delayMillis = MotionTokens.WELCOME_DELAY_MS,
        easing = Emphasized,
    )

    fun welcomeFadeOutTween(): TweenSpec<Float> = tween(
        durationMillis = MotionTokens.WELCOME_FADE_OUT_MS,
        easing = Standard,
    )

    fun readyFadeInTween(): TweenSpec<Float> = tween(
        durationMillis = MotionTokens.READY_FADE_IN_MS,
        easing = Emphasized,
    )

    fun avatarReboundTween(): TweenSpec<Float> = tween(
        durationMillis = MotionTokens.AVATAR_REBOUND_MS,
        easing = Decelerate,
    )

    /**
     * Returns true when MuseHand's own UI/overlay/avatar animations should run (P1-08).
     * Respects the user's "Remove animations" system accessibility setting while preventing
     * MuseHand's own temporary Shizuku task animation boost (`scale = 0`) from killing its own overlays/video.
     */
    fun shouldAnimate(
        systemAnimatorsEnabled: Boolean = runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true),
        shizukuTaskBoostActive: Boolean = ShizukuBridge.taskAnimationBoostActive.value,
        userDisabledBeforeBoost: Boolean = ShizukuBridge.userDisabledAnimationsBeforeBoost,
    ): Boolean {
        if (systemAnimatorsEnabled) return true
        return shizukuTaskBoostActive && !userDisabledBeforeBoost
    }
}
