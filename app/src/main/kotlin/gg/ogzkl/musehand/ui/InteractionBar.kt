package gg.ogzkl.musehand.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.core.muse.Interaction
import gg.ogzkl.musehand.ui.theme.LocalPalette
import gg.ogzkl.musehand.ui.theme.MuseType

@Composable
internal fun InteractionBar(prompt: Interaction, progress: Pair<Int, Int?>, emptyDraft: Boolean,
                            choose: (String) -> Unit, newTask: () -> Unit) {
    val palette = LocalPalette.current
    val cardShape = RoundedCornerShape(18.dp)
    val rim = if (palette.dark) Color.White.copy(alpha = 0.08f) else palette.hairline
    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .background(palette.key.copy(alpha = if (palette.dark) 0.55f else 0.7f), cardShape)
            .border(0.75.dp, rim, cardShape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(if (prompt.options.isEmpty()) R.string.continue_previous else R.string.option_draft),
                    style = MuseType.small,
                    color = palette.ink,
                )
                if (progress.first > 0) Text(
                    progress.second?.let {
                        stringResource(R.string.card_target, progress.first, it)
                    } ?: stringResource(R.string.card_count, progress.first),
                    style = MuseType.small,
                    color = palette.ink2,
                )
            }
            TextButton(
                onClick = newTask,
                colors = ButtonDefaults.textButtonColors(contentColor = palette.ink2),
            ) { Text(stringResource(R.string.dialogue_new_task), style = MuseType.small) }
        }
        if (prompt.options.isNotEmpty()) Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (label in prompt.options) OutlinedButton(
                onClick = { choose(label) },
                enabled = emptyDraft,
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = palette.surface,
                    contentColor = palette.ink,
                ),
                border = BorderStroke(0.75.dp, rim),
            ) {
                Text(label, maxLines = 1, style = MuseType.small)
            }
        }
    }
}
