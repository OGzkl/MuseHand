// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Refined dual-tone horizontal oval switch connecting Home (left half deeper, progress = 0f)
 * and Settings (right half deeper, progress = 1f), harmonizing with MuseHand's warm parchment palette.
 *
 * Tracks [progress] in draw / [graphicsLayer] phases so horizontal pager drags glide 1:1 with zero recomposition.
 */
@Composable
fun PageSwitchCapsule(
    progress: () -> Float,
    onToggle: () -> Unit,
    description: String,
    modifier: Modifier = Modifier,
) {
    val palette = LocalPalette.current
    val haptics = LocalHapticFeedback.current
    val trackWidth = 76.dp
    val trackHeight = 32.dp
    val inset = 3.dp
    val thumbWidth = (trackWidth - inset * 2) / 2
    val trackBg = if (palette.dark) Color(0xFF26231F) else Color(0xFFFDFBF7)
    val trackRim = if (palette.dark) Color.White.copy(alpha = 0.10f) else palette.hairline
    val trackShadow = if (palette.dark) Color.Black.copy(alpha = 0.30f) else Color(0xFF3A3026).copy(alpha = 0.08f)
    val thumbBg = palette.ink
    val thumbRim = if (palette.dark) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.08f)
    val activeGlyph = palette.paper
    val inactiveGlyph = palette.ink2.copy(alpha = if (palette.dark) 0.52f else 0.48f)

    Box(
        modifier = modifier
            .testTag("page-switch-capsule")
            .size(width = trackWidth, height = trackHeight)
            .shadow(1.5.dp, CircleShape, ambientColor = trackShadow, spotColor = trackShadow)
            .clip(CircleShape)
            .background(trackBg, CircleShape)
            .border(0.75.dp, trackRim, CircleShape)
            .semantics { contentDescription = description }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Switch,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                    onToggle()
                },
            )
            .padding(inset),
        contentAlignment = Alignment.CenterStart,
    ) {
        // Active half matches the exact MuseHand title ink color and glides 1:1 with pager progress
        Box(
            Modifier
                .width(thumbWidth)
                .fillMaxHeight()
                .graphicsLayer {
                    val p = progress().coerceIn(0f, 1f)
                    translationX = p * thumbWidth.toPx()
                }
                .background(thumbBg, CircleShape)
                .border(0.5.dp, thumbRim, CircleShape),
        )
        // Crisp minimalist chat bubble (left) & fine slider bars (right)
        Canvas(Modifier.fillMaxSize()) {
            val p = progress().coerceIn(0f, 1f)
            val leftColor = lerp(activeGlyph, inactiveGlyph, p)
            val rightColor = lerp(inactiveGlyph, activeGlyph, p)
            val stroke = 1.4.dp.toPx()
            val cy = size.height / 2f

            // Left half: clean rounded speech bubble with subtle bottom-left tail
            val lx = size.width * 0.25f
            val bw = 11.2.dp.toPx()
            val bh = 8.4.dp.toPx()
            val r = 3.2.dp.toPx()
            val left = lx - bw / 2f
            val top = cy - bh / 2f - 0.5.dp.toPx()
            val right = lx + bw / 2f
            val bottom = top + bh
            val tailDrop = 2.0.dp.toPx()
            val bubble = Path().apply {
                moveTo(left + r, top)
                lineTo(right - r, top)
                quadraticTo(right, top, right, top + r)
                lineTo(right, bottom - r)
                quadraticTo(right, bottom, right - r, bottom)
                lineTo(left + 3.2.dp.toPx(), bottom)
                lineTo(left + 0.6.dp.toPx(), bottom + tailDrop)
                lineTo(left + 1.0.dp.toPx(), bottom - 1.4.dp.toPx())
                quadraticTo(left, bottom - 2.0.dp.toPx(), left, bottom - r)
                lineTo(left, top + r)
                quadraticTo(left, top, left + r, top)
                close()
            }
            drawPath(
                path = bubble,
                color = leftColor,
                style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )

            // Right half: two crisp horizontal control sliders with balanced circular knobs
            val rx = size.width * 0.75f
            val halfSpan = 5.4.dp.toPx()
            val rowGap = 2.9.dp.toPx()
            val knobR = 1.7.dp.toPx()
            val topY = cy - rowGap
            val botY = cy + rowGap
            val topKnobX = rx + halfSpan * 0.36f
            val botKnobX = rx - halfSpan * 0.36f

            drawLine(rightColor, Offset(rx - halfSpan, topY), Offset(topKnobX - knobR, topY), stroke, StrokeCap.Round)
            drawLine(rightColor, Offset(topKnobX + knobR, topY), Offset(rx + halfSpan, topY), stroke, StrokeCap.Round)
            drawCircle(rightColor, knobR, Offset(topKnobX, topY), style = Stroke(width = stroke))

            drawLine(rightColor, Offset(rx - halfSpan, botY), Offset(botKnobX - knobR, botY), stroke, StrokeCap.Round)
            drawLine(rightColor, Offset(botKnobX + knobR, botY), Offset(rx + halfSpan, botY), stroke, StrokeCap.Round)
            drawCircle(rightColor, knobR, Offset(botKnobX, botY), style = Stroke(width = stroke))
        }
    }
}

/** Quiet warm hairline divider between rows inside a settings card. */
@Composable
fun SettingDivider(modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    val color = if (palette.dark) Color.White.copy(alpha = 0.07f) else palette.hairline.copy(alpha = 0.72f)
    Box(modifier.fillMaxWidth().padding(vertical = 2.dp).height(0.5.dp).background(color))
}

/** Harmonized warm-toned switch matching MuseHand's parchment / obsidian palette. */
@Composable
fun MuseSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val palette = LocalPalette.current
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = palette.paper,
            checkedTrackColor = palette.ink,
            checkedBorderColor = Color.Transparent,
            uncheckedThumbColor = if (palette.dark) Color(0xFFB5AFA6) else Color(0xFF7B746B),
            uncheckedTrackColor = palette.key,
            uncheckedBorderColor = if (palette.dark) Color.White.copy(alpha = 0.14f) else palette.hairline,
            disabledCheckedThumbColor = palette.paper.copy(alpha = 0.6f),
            disabledCheckedTrackColor = palette.ink.copy(alpha = 0.4f),
            disabledUncheckedThumbColor = palette.ink2.copy(alpha = 0.4f),
            disabledUncheckedTrackColor = palette.key.copy(alpha = 0.5f),
        ),
    )
}

/** Recessed warm-stone segmented pill control with an elevated active surface pill (stacks vertically on narrow/large-font displays). */
@Composable
fun <T> MuseSegmentedControl(
    options: List<Pair<T, String>>,
    selectedValue: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val layout = LocalLayout.current
    val palette = LocalPalette.current
    val haptics = LocalHapticFeedback.current
    val trackShape = RoundedCornerShape(18.dp)
    val thumbShape = RoundedCornerShape(14.dp)
    val rim = if (palette.dark) Color.White.copy(alpha = 0.08f) else palette.hairline.copy(alpha = 0.85f)
    val thumbBg = if (palette.dark) Color(0xFF3E3832) else palette.surface
    val thumbShadow = if (palette.dark) Color.Black.copy(alpha = 0.35f) else Color(0xFF3A3026).copy(alpha = 0.10f)

    @Composable
    fun SegmentItem(value: T, label: String, itemModifier: Modifier) {
        val active = value == selectedValue
        Box(
            itemModifier
                .defaultMinSize(minHeight = 40.dp)
                .then(
                    if (active) {
                        Modifier
                            .shadow(1.5.dp, thumbShape, ambientColor = thumbShadow, spotColor = thumbShadow)
                            .background(thumbBg, thumbShape)
                            .border(0.5.dp, rim, thumbShape)
                    } else Modifier
                )
                .clip(thumbShape)
                .semantics { selected = active }
                .selectable(
                    selected = active,
                    role = Role.RadioButton,
                    onClick = {
                        if (!active) haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                        onSelect(value)
                    },
                )
                .padding(horizontal = 8.dp, vertical = 9.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MuseType.small.copy(
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = if (active) palette.ink else palette.ink2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }

    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .selectableGroup()
            .background(palette.key.copy(alpha = if (palette.dark) 0.80f else 0.92f), trackShape)
            .border(0.75.dp, rim, trackShape)
            .padding(3.dp),
    ) {
        val required = (if (options.size == 2) 108 else 68) * layout.fontScale.coerceAtLeast(1f)
        val stack = maxWidth < required.dp * options.size + 3.dp * (options.size - 1)
        if (stack) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                for ((value, label) in options) SegmentItem(value, label, Modifier.fillMaxWidth())
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for ((value, label) in options) SegmentItem(value, label, Modifier.weight(1f))
            }
        }
    }
}
