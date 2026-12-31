// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * Unified MuseHand dialog card matching the warm paper / obsidian instrument aesthetic:
 * continuous squircle shell, delicate warm hairline rim, diffused shadow, and pill keys.
 */
@Composable
fun MuseDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(usePlatformDefaultWidth = false),
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = LocalPalette.current
    val shape = ContinuousShape(28.dp)
    val cardBg = if (palette.dark) Color(0xFF26231F) else Color(0xFFFDFBF7)
    val rim = if (palette.dark) Color.White.copy(alpha = 0.10f) else palette.hairline
    val shadowTint = if (palette.dark) Color.Black.copy(alpha = 0.65f) else Color(0xFF2B231B).copy(alpha = 0.24f)

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = properties,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .widthIn(max = 368.dp)
                .shadow(
                    elevation = 16.dp,
                    shape = shape,
                    ambientColor = shadowTint,
                    spotColor = shadowTint,
                )
                .background(cardBg, shape)
                .border(0.75.dp, rim, shape)
                .clip(shape)
                .padding(horizontal = 22.dp, vertical = 22.dp),
            content = content,
        )
    }
}

/**
 * Standard MuseHand confirmation dialog with optional title, body, calm stone cancel key,
 * and either hero-ink or refined warm-crimson destructive confirm key.
 */
@Composable
fun MuseConfirmDialog(
    onDismissRequest: () -> Unit,
    body: String,
    confirmLabel: String,
    dismissLabel: String,
    onConfirm: () -> Unit,
    title: String? = null,
    destructive: Boolean = false,
) {
    val palette = LocalPalette.current

    MuseDialog(onDismissRequest = onDismissRequest) {
        if (!title.isNullOrBlank()) {
            Text(
                text = title,
                style = MuseType.headline.copy(fontSize = 19.sp, lineHeight = 25.sp),
                color = palette.ink,
            )
            Spacer(Modifier.height(10.dp))
        }
        Text(
            text = body,
            style = MuseType.note.copy(lineHeight = 22.sp),
            color = if (title.isNullOrBlank()) palette.ink else palette.ink2,
        )
        Spacer(Modifier.height(22.dp))
        ActionGroup(2) { item ->
            Key(
                text = dismissLabel,
                onClick = onDismissRequest,
                modifier = item,
                style = MuseType.keySmall,
            )
            Key(
                text = confirmLabel,
                onClick = onConfirm,
                modifier = item,
                fill = Signal.hero,
                style = MuseType.keySmall,
            )
        }
    }
}
