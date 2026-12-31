// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui.motion

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import gg.ogzkl.musehand.ui.theme.PortraitLayout

/** Pure geometry & transition calculations for Home avatar, stage transitions, and button interactions (P0-03, P0-04, P1-01). */
internal object HomeTransition {
    /**
     * Computes visual scale and top offset for the Home avatar strictly from [geometry] and [lift] (0f..1f),
     * keeping the underlying TextureView buffer size constant so zero re-measurement occurs per animation frame.
     */
    data class AvatarFrame(
        val diameterDp: Float,
        val scale: Float,
        val topOffsetDp: Float,
    )

    fun avatarFrame(geometry: PortraitLayout, renderSizeDp: Float, lift: Float): AvatarFrame {
        val t = lift.coerceIn(0f, 1f)
        val diameter = geometry.large - (geometry.large - geometry.small) * t
        val clampedRender = renderSizeDp.coerceAtLeast(1f)
        val topCompact = minOf(geometry.top, 12f)
        val top = geometry.top * (1f - t) + topCompact * t
        return AvatarFrame(
            diameterDp = diameter,
            scale = (diameter / clampedRender).coerceIn(0.1f, 2f),
            topOffsetDp = top,
        )
    }

    fun chatTopGap(availableHeight: Dp, diameter: Dp): Dp =
        minOf((availableHeight - diameter).coerceAtLeast(0.dp) * 0.05f, 16.dp)

    fun chatBottomGap(availableHeight: Dp, diameter: Dp): Dp =
        minOf((availableHeight - diameter).coerceAtLeast(0.dp) * 0.05f, 14.dp)

    /** Stable composer action button minimum width so typing the first character never shifts the text field. */
    fun stableComposerActionMinWidth(fontScale: Float): Dp =
        (76f * fontScale.coerceIn(1f, 1.45f)).dp
}
