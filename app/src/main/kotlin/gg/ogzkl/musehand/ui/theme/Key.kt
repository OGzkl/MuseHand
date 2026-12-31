// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui.theme

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import gg.ogzkl.musehand.ui.motion.MotionEasing
import gg.ogzkl.musehand.ui.motion.MotionTokens

/**
 * Primary actions use the foreground colour in either theme.
 */
@Composable
fun Key(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fill: Color? = null,
    enabled: Boolean = true,
    style: TextStyle = MuseType.keySmall,
    contentColor: Color? = null,
    borderColor: Color? = null,
    finish: Brush? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val palette = LocalPalette.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val down = pressed && enabled
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(down) { if (down) haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap) }
    val pressDepth = animateFloatAsState(
        targetValue = if (down) 1f else 0f,
        animationSpec = if (!MotionEasing.shouldAnimate()) snap()
            else tween(if (down) MotionTokens.KEY_PRESS_MS else MotionTokens.KEY_RELEASE_MS, easing = MotionEasing.Standard),
        label = "keyPress",
    )
    val shape = ContinuousShape(Radius.key)
    val isHero = fill == Signal.hero
    val subtleTonal = borderColor != null
    val keyShadow = if (palette.dark) Color.Black.copy(alpha = 0.42f) else Color(0xFF2B231B).copy(alpha = if (isHero) 0.20f else 0.10f)
    val keyRim = borderColor ?: when {
        isHero -> Color.White.copy(alpha = if (palette.dark) 0.12f else 0.08f)
        fill == null -> if (palette.dark) Color.White.copy(alpha = 0.08f) else palette.hairline.copy(alpha = 0.85f)
        else -> Color.White.copy(alpha = 0.12f)
    }
    Row(
        modifier
            .graphicsLayer {
                val p = pressDepth.value
                translationY = p * 1.dp.toPx()
                val s = 1f - p * 0.015f
                scaleX = s
                scaleY = s
                alpha = if (enabled) 1f else 0.5f
            }
            .shadow(
                elevation = if (!enabled) 0.dp else if (isHero) 4.dp else if (subtleTonal || fill == null) 1.5.dp else 3.dp,
                shape = shape,
                ambientColor = keyShadow,
                spotColor = keyShadow,
            )
            .then(if (finish != null) Modifier.background(finish, shape)
                else Modifier.background(if (isHero) palette.ink else fill ?: palette.key, shape))
            .border(0.75.dp, keyRim, shape)
            .clickable(source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .defaultMinSize(minHeight = 48.dp)
            .padding(horizontal = LocalLayout.current.keyPadding, vertical = LocalLayout.current.keyPadding),
        horizontalArrangement = Arrangement.spacedBy(Space.s, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val resolvedInk = contentColor ?: when (fill) {
            null -> palette.ink
            Signal.hero -> palette.paper
            else -> Color.Black
        }
        CompositionLocalProvider(
            LocalContentColor provides resolvedInk,
            LocalTextStyle provides style,
        ) { content() }
    }
}

@Composable
fun Key(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fill: Color? = null,
    enabled: Boolean = true,
    style: TextStyle = MuseType.keySmall,
    contentColor: Color? = null,
    borderColor: Color? = null,
) = Key(onClick, modifier, fill, enabled, style, contentColor, borderColor) { Text(text, textAlign = TextAlign.Center) }

@Composable
internal fun UnpairKey(text: String, onClick: () -> Unit, modifier: Modifier) {
    val palette = LocalPalette.current
    Key(
        text = text,
        onClick = onClick,
        modifier = modifier,
        fill = null,
        contentColor = palette.ink,
        borderColor = if (palette.dark) Color.White.copy(alpha = 0.08f) else palette.hairline,
        style = MuseType.keySmall,
    )
}
