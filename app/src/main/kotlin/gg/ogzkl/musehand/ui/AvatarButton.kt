package gg.ogzkl.musehand.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import gg.ogzkl.musehand.ui.motion.MotionEasing
import gg.ogzkl.musehand.ui.motion.MotionTokens
import gg.ogzkl.musehand.ui.theme.LocalPalette
import kotlinx.coroutines.launch

@Composable
internal fun AvatarButton(modifier: Modifier, label: String, enabled: Boolean, press: () -> Unit,
                          renderSize: Dp, listening: Boolean = false, onReleaseListening: () -> Unit = {},
                          framed: Boolean = true,
                          content: @Composable () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val held by source.collectIsPressedAsState()
    var pressedAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(held, listening) {
        if (held) {
            if (pressedAt == 0L) pressedAt = android.os.SystemClock.uptimeMillis()
        } else if (pressedAt > 0L) {
            val duration = android.os.SystemClock.uptimeMillis() - pressedAt
            pressedAt = 0L
            if (listening && duration >= 450L) onReleaseListening()
        }
    }
    val focused by source.collectIsFocusedAsState()
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val pulse = remember { Animatable(0f) }
    val depth = animateFloatAsState(
        targetValue = if (held && enabled) 1f else 0f,
        animationSpec = if (held) tween(MotionTokens.AVATAR_PRESS_MS) else MotionEasing.pressSpring(),
        label = "avatarPress",
    )

    val palette = LocalPalette.current
    val ringShadow = if (palette.dark) Color.Black.copy(alpha = 0.50f) else Color(0xFF3A3026).copy(alpha = 0.16f)
    val rimColor = if (palette.dark) Color.White.copy(alpha = 0.12f) else palette.hairline

    val frameModifier = if (framed) {
        Modifier
            .shadow(
                elevation = if (palette.dark) 6.dp else 8.dp,
                shape = CircleShape,
                ambientColor = ringShadow,
                spotColor = ringShadow,
            )
            .border(1.dp, rimColor, CircleShape)
    } else Modifier

    Box(modifier) {
        // Keep the TextureView buffer stable while the keyboard changes the available height.
        Box(
            Modifier
                .matchParentSize()
                .then(frameModifier)
                .layout { measurable, constraints ->
                    val side = renderSize.roundToPx().coerceAtLeast(1)
                    val face = measurable.measure(Constraints.fixed(side, side))
                    val target = constraints.maxWidth
                    layout(target, target) {
                        face.placeWithLayer(0, 0) {
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
                            scaleX = target.toFloat() / side
                            scaleY = scaleX
                        }
                    }
                }
                .graphicsLayer {
                    val scale = 1f - maxOf(depth.value * .045f, pulse.value * .032f)
                    scaleX = scale
                    scaleY = scale
                },
        ) { content() }

        // Keep the target fixed above the video while the portrait moves.
        val action = if (!enabled) Modifier else Modifier.clickable(
            interactionSource = source, indication = null, role = Role.Button, onClickLabel = label
        ) {
            haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
            // A quick tap in a scrolling parent can skip the held state.
            scope.launch {
                if (MotionEasing.shouldAnimate()) {
                    pulse.snapTo(1f)
                    pulse.animateTo(0f, MotionEasing.avatarReboundTween())
                } else {
                    pulse.snapTo(0f)
                }
            }
            press()
        }
        Box(Modifier.matchParentSize().testTag("home-avatar")
            .drawBehind {
                val strength = maxOf(depth.value, pulse.value, if (focused && enabled) .8f else 0f)
                if (strength > 0f) {
                    val radius = size.minDimension / 2
                    drawCircle(Color(0xFF46B59B), radius + 1.dp.toPx() + (1f - strength) * radius * .09f,
                        alpha = .65f * strength, style = Stroke(2.dp.toPx()))
                    drawCircle(Color.White, radius * .955f, alpha = .10f * strength)
                }
            }
            .clip(CircleShape).semantics { contentDescription = label }.then(action))
    }
}
