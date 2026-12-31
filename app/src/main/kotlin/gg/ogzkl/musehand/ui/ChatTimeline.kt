package gg.ogzkl.musehand.ui

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import gg.ogzkl.musehand.ChatLine
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.ui.motion.MotionEasing
import gg.ogzkl.musehand.ui.theme.*
import java.util.Date

@Composable
internal fun ClearChat(onClear: () -> Unit) {
    val palette = LocalPalette.current
    var confirm by remember { mutableStateOf(false) }
    TextButton(
        onClick = { confirm = true },
        colors = ButtonDefaults.textButtonColors(contentColor = palette.ink2),
    ) { Text(stringResource(R.string.chat_clear), style = MuseType.keySmall) }
    if (confirm) MuseConfirmDialog(
        onDismissRequest = { confirm = false },
        title = stringResource(R.string.chat_clear_title),
        body = stringResource(R.string.chat_retention),
        confirmLabel = stringResource(R.string.chat_clear),
        dismissLabel = stringResource(android.R.string.cancel),
        destructive = true,
        onConfirm = {
            confirm = false
            onClear()
        },
    )
}

@Composable
internal fun ChatTimeline(
    lines: List<ChatLine>,
    name: String,
    limit: Dp,
    modifier: Modifier,
    onClearHistory: (() -> Unit)? = null,
) {
    val palette = LocalPalette.current
    val state = rememberLazyListState()
    val context = LocalContext.current
    val time = remember(context) { DateFormat.getTimeFormat(context) }
    var confirmClear by remember { mutableStateOf(false) }
    if (confirmClear && onClearHistory != null) {
        MuseConfirmDialog(
            onDismissRequest = { confirmClear = false },
            title = stringResource(R.string.chat_clear_title),
            body = stringResource(R.string.chat_retention),
            confirmLabel = stringResource(R.string.chat_clear),
            dismissLabel = stringResource(android.R.string.cancel),
            destructive = true,
            onConfirm = {
                confirmClear = false
                onClearHistory()
            },
        )
    }
    val latest = lines.lastOrNull()
    var lastSeenId by rememberSaveable { mutableStateOf(latest?.id) }
    LaunchedEffect(latest?.id) {
        val current = latest ?: return@LaunchedEffect
        if (current.id == lastSeenId) return@LaunchedEffect
        lastSeenId = current.id
        // P0-07: Skip redundant scroll at bottom and never hijack scroll while the user reads older history.
        val alreadyAtBottom = state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0
        if (alreadyAtBottom) return@LaunchedEffect
        val nearBottom = state.firstVisibleItemIndex == 0 ||
            (state.firstVisibleItemIndex == 1 && state.firstVisibleItemScrollOffset == 0)
        if (!current.mine && (state.isScrollInProgress || !nearBottom)) return@LaunchedEffect
        if (MotionEasing.shouldAnimate()) state.animateScrollToItem(0) else state.scrollToItem(0)
    }
    val museShadow = if (palette.dark) Color.Black.copy(alpha = 0.30f) else Color(0xFF3A3026).copy(alpha = 0.10f)
    val userShadow = if (palette.dark) Color.Black.copy(alpha = 0.34f) else Color(0xFF1F1914).copy(alpha = 0.15f)
    val museBorder = if (palette.dark) Color.White.copy(alpha = 0.08f) else palette.hairline.copy(alpha = 0.9f)
    val userBorder = if (palette.dark) Color.White.copy(alpha = 0.10f) else Color.White.copy(alpha = 0.06f)
    val noticeBg = palette.key.copy(alpha = if (palette.dark) 0.56f else 0.72f)
    val noticeBorder = if (palette.dark) Color.White.copy(alpha = 0.06f) else palette.hairline.copy(alpha = 0.75f)
    val noticeShape = RoundedCornerShape(14.dp)

    Box(modifier) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = state,
            reverseLayout = true,
            contentPadding = PaddingValues(top = 6.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom),
        ) {
            items(lines.size, key = { lines[lines.lastIndex - it].id }) { position ->
                val index = lines.lastIndex - position
                val line = lines[index]
                val prev = lines.getOrNull(index - 1)
                val gap = prev == null || line.at - prev.at >= 5 * 60_000
                val mine = line.mine
                val groupedWithPrev = !gap && !line.notice && !prev.notice && prev.mine == mine
                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                    if (gap && line.at > 0) {
                        val formattedTime = remember(line.at, time) { time.format(Date(line.at)) }
                        Text(
                            formattedTime,
                            Modifier.align(Alignment.CenterHorizontally).padding(top = 4.dp, bottom = 8.dp),
                            style = MuseType.small,
                            color = palette.ink2.copy(alpha = 0.65f),
                        )
                    }
                    if (line.notice) {
                        SelectionContainer(
                            Modifier
                                .align(Alignment.CenterHorizontally)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                line.text,
                                Modifier
                                    .widthIn(max = limit * 1.08f)
                                    .background(noticeBg, noticeShape)
                                    .border(0.5.dp, noticeBorder, noticeShape)
                                    .padding(horizontal = 14.dp, vertical = 7.dp),
                                style = MuseType.small.copy(lineHeight = MuseType.note.lineHeight),
                                color = palette.ink2,
                                textAlign = TextAlign.Center,
                            )
                        }
                    } else {
                        if (!mine && (gap || prev.mine || prev.notice)) {
                            Text(
                                name,
                                Modifier.padding(start = 10.dp, bottom = 4.dp),
                                style = MuseType.small,
                                color = palette.ink2.copy(alpha = 0.78f),
                            )
                        }
                        val bubbleShape = RoundedCornerShape(
                            topStart = if (!mine && groupedWithPrev) 12.dp else 20.dp,
                            topEnd = if (mine && groupedWithPrev) 12.dp else 20.dp,
                            bottomStart = if (mine) 20.dp else 6.dp,
                            bottomEnd = if (mine) 6.dp else 20.dp,
                        )
                        SelectionContainer {
                            Text(
                                line.text,
                                Modifier
                                    .widthIn(max = limit)
                                    .shadow(
                                        elevation = if (mine) (if (palette.dark) 1.5.dp else 2.dp) else 1.5.dp,
                                        shape = bubbleShape,
                                        ambientColor = if (mine) userShadow else museShadow,
                                        spotColor = if (mine) userShadow else museShadow,
                                    )
                                    .background(if (mine) palette.ink else palette.surface, bubbleShape)
                                    .border(
                                        width = if (mine) 0.5.dp else 0.75.dp,
                                        color = if (mine) userBorder else museBorder,
                                        shape = bubbleShape,
                                    )
                                    .padding(horizontal = 16.dp, vertical = 11.dp),
                                style = MuseType.body,
                                color = if (mine) palette.paper else palette.ink,
                            )
                        }
                    }
                }
            }
            // Contextual clear-chat pill sits quietly at the very top of history (scroll-up end) with zero Home clutter.
            if (onClearHistory != null && lines.isNotEmpty()) {
                item(key = "__clear_history__") {
                    val pillShape = RoundedCornerShape(16.dp)
                    Box(
                        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            stringResource(R.string.chat_clear_action),
                            Modifier
                                .clip(pillShape)
                                .background(palette.key.copy(alpha = if (palette.dark) 0.56f else 0.72f), pillShape)
                                .border(0.5.dp, noticeBorder, pillShape)
                                .clickable(role = Role.Button) { confirmClear = true }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MuseType.small,
                            color = palette.ink2,
                        )
                    }
                }
            }
        }
        // Tight, subtle top & bottom edge feathering with a clean opaque lip to hide clipped borders.
        Box(
            Modifier
                .fillMaxWidth()
                .height(10.dp)
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(
                            palette.paper,
                            palette.paper.copy(alpha = 0.72f),
                            palette.paper.copy(alpha = 0f),
                        )
                    )
                ),
        )
        Box(
            Modifier
                .fillMaxWidth()
                .height(8.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(
                            palette.paper.copy(alpha = 0f),
                            palette.paper.copy(alpha = 0.72f),
                            palette.paper,
                        )
                    )
                ),
        )
    }
}
