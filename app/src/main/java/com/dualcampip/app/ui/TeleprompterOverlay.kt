package com.dualcampip.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dualcampip.app.R
import com.dualcampip.app.teleprompter.ScriptToken
import com.dualcampip.app.teleprompter.ScriptTokenizer
import com.dualcampip.app.ui.theme.Ink
import com.dualcampip.app.ui.theme.Line
import com.dualcampip.app.ui.theme.Muted
import com.dualcampip.app.ui.theme.Paper
import com.dualcampip.app.ui.theme.RecordRed
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Preview-only teleprompter. It reads the script, highlights the token the speaker should
 * be on, and scrolls when the tracker moves forward. It is deliberately not part of the
 * GL composition, so the MP4 stays clean.
 */
@Composable
fun TeleprompterOverlay(
    state: TeleprompterUi,
    onEdit: () -> Unit,
    onClose: () -> Unit,
    onSeek: (Int) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = remember(state.script) { ScriptTokenizer.tokenize(state.script) }
    val lines = remember(state.script) { state.script.split('\n') }
    val lineStarts = remember(lines) {
        var offset = 0
        lines.map { line ->
            val start = offset
            offset += line.length + 1
            start
        }
    }
    val tokensByLine = remember(tokens, lineStarts) {
        val grouped = List(lines.size) { mutableListOf<IndexedValue<ScriptToken>>() }
        tokens.forEachIndexed { index, token ->
            val line = lineIndexFor(token.start, lineStarts)
            if (line in grouped.indices) grouped[line] += IndexedValue(index, token)
        }
        grouped
    }
    var fontSize by remember { mutableFloatStateOf(21f) }
    val listState = rememberLazyListState()

    val activeLine = remember(tokens, state.cursor, lineStarts) {
        val token = tokens.getOrNull(state.cursor) ?: tokens.lastOrNull()
        token?.let { lineIndexFor(it.start, lineStarts) } ?: 0
    }

    // 让当前行始终留在视口里。
    //
    // 原来这里是 animateScrollToItem(activeLine - 1)。animateScrollToItem 是挂起动画，
    // 而 LaunchedEffect 的 key 是 activeLine —— 识别结果每几百毫秒来一次，游标一跨行
    // 就取消上一个协程，动画永远走不完。表现就是列表卡在半路（上一行被裁掉半截）、
    // 当前行一路往下跑，最后整行滑出屏幕，用户看不到下一句该念什么。
    //
    // 现在改成一次定位到「视口上部四分之一」：不追动画就不会被打断，
    // 而且当前行上方留出上一句的上下文，下方留出六到七行后文。
    val latestLine = rememberUpdatedState(activeLine)

    LaunchedEffect(listState, lines.size) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                // 手指滑走以后，光标行可能跑到屏幕外；停手就把它拉回来。
                if (!scrolling) ensureLineVisible(listState, latestLine.value)
            }
    }

    LaunchedEffect(listState, activeLine) {
        ensureLineVisible(listState, activeLine)
    }

    // 「上一句 / 下一句」按整行跳。原来一次只挪 6 个 token，中文里就是 6 个汉字，
    // 而一行有二十来个字——点一下连三分之一行都不到，看起来像没反应。
    // 空行（只有换行符）会被跳过，直接落到上下一个真正有字的行。
    fun firstTokenIn(range: IntProgression): Int? {
        for (line in range) {
            val first = tokensByLine.getOrNull(line)?.firstOrNull()
            if (first != null) return first.index
        }
        return null
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight(0.46f)
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Ink.copy(alpha = 0.82f))
            .border(1.dp, Line, RoundedCornerShape(18.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.teleprompter),
                style = MaterialTheme.typography.labelLarge,
                color = Paper,
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = statusText(state),
                style = MaterialTheme.typography.bodySmall,
                color = if (state.phase == TeleprompterPhase.Error) RecordRed else Muted,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            CompactTextButton(stringResource(R.string.teleprompter_smaller)) {
                fontSize = (fontSize - 2f).coerceAtLeast(14f)
            }
            CompactTextButton(stringResource(R.string.teleprompter_larger)) {
                fontSize = (fontSize + 2f).coerceAtMost(36f)
            }
            CompactTextButton(stringResource(R.string.teleprompter_edit), onClick = onEdit)
            CompactTextButton(stringResource(R.string.teleprompter_close), onClick = onClose)
        }

        if (tokens.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.teleprompter_empty),
                    color = Muted,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().weight(1f).padding(vertical = 6.dp),
            ) {
                itemsIndexed(lines) { index, line ->
                    val annotated = buildLine(
                        line = line,
                        lineStart = lineStarts[index],
                        tokens = tokensByLine[index],
                        cursor = state.cursor,
                    )
                    Text(
                        text = annotated,
                        color = Paper,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = fontSize.sp,
                            lineHeight = (fontSize * 1.55f).sp,
                        ),
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompactTextButton(stringResource(R.string.teleprompter_prev)) {
                firstTokenIn((activeLine - 1) downTo 0)?.let(onSeek)
            }
            CompactTextButton(stringResource(R.string.teleprompter_next)) {
                firstTokenIn((activeLine + 1)..lines.lastIndex)?.let(onSeek)
            }
            CompactTextButton(stringResource(R.string.teleprompter_restart), onClick = onReset)
            Spacer(Modifier.weight(1f))
            if (state.phase == TeleprompterPhase.Running && state.heard.isNotBlank()) {
                Text(
                    text = state.heard,
                    color = Muted,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun statusText(state: TeleprompterUi): String = when (state.phase) {
    TeleprompterPhase.Loading -> stringResource(R.string.teleprompter_loading)
    TeleprompterPhase.Running -> if (state.tokenCount > 0) {
        stringResource(R.string.teleprompter_score, (state.score * 100).roundToInt())
    } else {
        stringResource(R.string.teleprompter_empty)
    }
    TeleprompterPhase.Error -> state.message ?: stringResource(R.string.teleprompter_model_failed)
    TeleprompterPhase.Off -> state.message ?: stringResource(R.string.teleprompter_idle)
}

private fun lineIndexFor(offset: Int, lineStarts: List<Int>): Int {
    var index = 0
    for (i in lineStarts.indices) {
        if (lineStarts[i] <= offset) index = i else break
    }
    return index
}

/**
 * Puts [line] at roughly a quarter of the viewport height, and leaves it alone while it
 * already sits in the comfortable band. Uses an instant scroll on purpose: recognition
 * updates keep arriving, and every animateScrollToItem would be cancelled by the next
 * one, leaving the list frozen halfway and the current line drifting off screen.
 */
private suspend fun ensureLineVisible(listState: LazyListState, line: Int) {
    val info = listState.layoutInfo
    val height = info.viewportEndOffset - info.viewportStartOffset
    if (height <= 0) return

    val anchor = height / 4
    val item = info.visibleItemsInfo.firstOrNull { it.index == line }

    if (item == null) {
        listState.scrollToItem(line, -anchor)
        return
    }

    val top = item.offset
    val bottom = item.offset + item.size
    val comfortablyTop = info.viewportStartOffset + height / 5
    val comfortablyBottom = info.viewportEndOffset - height / 5

    val outside = top < info.viewportStartOffset || bottom > info.viewportEndOffset
    val tooLow = top < comfortablyTop || bottom > comfortablyBottom

    if (outside || tooLow) {
        listState.scrollToItem(line, -anchor)
    }
}

private fun buildLine(
    line: String,
    lineStart: Int,
    tokens: List<IndexedValue<ScriptToken>>,
    cursor: Int,
): AnnotatedString = buildAnnotatedString {
    var position = lineStart
    val lineEnd = lineStart + line.length
    for (indexed in tokens) {
        val token = indexed.value
        if (token.start < lineStart || token.end > lineEnd) continue
        if (token.start > position) {
            append(line.substring(position - lineStart, token.start - lineStart))
        }
        val style = when {
            indexed.index < cursor -> SpanStyle(color = Muted)
            indexed.index == cursor -> SpanStyle(color = Color.White, background = RecordRed)
            else -> SpanStyle(color = Paper.copy(alpha = 0.82f))
        }
        withStyle(style) { append(token.text) }
        position = token.end
    }
    if (position < lineEnd) {
        append(line.substring(position - lineStart))
    }
}

@Composable
private fun CompactTextButton(label: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
    ) {
        Text(
            label,
            color = Paper,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** Edit sheet for the script. Saved locally; nothing leaves the device. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScriptEditorSheet(
    script: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var draft by remember(script) { mutableStateOf(script) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text(
                text = stringResource(R.string.teleprompter_script_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.teleprompter_script_hint),
                style = MaterialTheme.typography.bodySmall,
                color = Muted,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.fillMaxWidth().height(260.dp),
                placeholder = { Text(stringResource(R.string.teleprompter_script_placeholder)) },
                textStyle = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { draft = "" }) {
                    Text(stringResource(R.string.teleprompter_clear), color = Muted)
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.teleprompter_cancel), color = Paper)
                }
                TextButton(onClick = { onSave(draft) }) {
                    Text(stringResource(R.string.teleprompter_save), color = Paper)
                }
            }
        }
    }
}

/** Small pill that opens the teleprompter without taking space over the preview. */
@Composable
fun TeleprompterPill(
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(Ink.copy(alpha = 0.72f))
            .border(1.dp, Line, RoundedCornerShape(18.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = stringResource(R.string.teleprompter),
            color = Paper,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
