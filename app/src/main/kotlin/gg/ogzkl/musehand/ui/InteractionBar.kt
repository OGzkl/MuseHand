package gg.ogzkl.musehand.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.core.muse.Interaction

@Composable
internal fun InteractionBar(prompt: Interaction, progress: Pair<Int,Int?>, emptyDraft: Boolean,
                            choose: (String)->Unit, newTask: ()->Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(if (prompt.options.isEmpty()) R.string.continue_previous else R.string.option_draft))
                if (progress.first > 0) Text(progress.second?.let {
                    stringResource(R.string.card_target,progress.first,it)
                } ?: stringResource(R.string.card_count,progress.first))
            }
            TextButton(onClick=newTask) { Text(stringResource(R.string.dialogue_new_task)) }
        }
        if (prompt.options.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            for (label in prompt.options) OutlinedButton(onClick={ choose(label) },enabled=emptyDraft) {
                Text(label,maxLines=1)
            }
        }
    }
}
