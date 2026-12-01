package io.mirr.shynigsy.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.mirr.shynigsy.data.LibraryTitleIndexEntry
import io.mirr.shynigsy.data.LibraryTitleIndexState

@Composable
internal fun LibraryTitleIndexDialog(
    state: LibraryTitleIndexState,
    onSelect: (LibraryTitleIndexEntry) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val first = remember { FocusRequester() }
    val close = remember { FocusRequester() }
    val grid = rememberLazyGridState()
    var initialFocusRequested by remember { mutableStateOf(false) }
    LaunchedEffect(state.loading, state.entries.isNotEmpty()) {
        if (state.loading || state.entries.isEmpty()) {
            initialFocusRequested = false
            withFrameNanos { }
            close.requestFocus()
        } else if (!initialFocusRequested) {
            grid.scrollToItem(0)
            withFrameNanos { }
            if (!runCatching { first.requestFocus() }.getOrDefault(false)) close.requestFocus()
            initialFocusRequested = true
        }
    }
    AlertDialog(onDismissRequest = onDismiss, modifier = Modifier.testTag("library-index-dialog"),
        title = { Text("작품 인덱스") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("원하는 문자를 누르면 제목순으로 이동합니다.", style = MaterialTheme.typography.bodySmall)
                state.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("library-index-loading"))
                state.error?.let { message ->
                    Text(message, color = MaterialTheme.colorScheme.error)
                    TvAction("다시 시도", Modifier.testTag("library-index-retry"), enabled = !state.loading, onClick = onRetry)
                }
                if (!state.loading && state.error == null && state.entries.isEmpty()) Text("표시할 작품이 없습니다.")
                if (state.entries.isNotEmpty()) BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val columns = ((maxWidth + 4.dp) / 52.dp).toInt().coerceAtLeast(1)
                    val lastRow = (state.entries.lastIndex / columns) * columns
                    LazyVerticalGrid(GridCells.Fixed(columns), Modifier.fillMaxWidth().heightIn(max = 280.dp)
                        .testTag("library-index-letters"), horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp), state = grid) {
                        itemsIndexed(state.entries, key = { _, entry -> entry.key }) { index, entry ->
                            CompactMenuAction(onClick = { onSelect(entry) }, enabled = !state.loading,
                                contentPadding = PaddingValues(2.dp),
                                modifier = Modifier.fillMaxWidth().testTag("library-index-letter-${entry.key}")
                                    .semantics { contentDescription = "${entry.label} 인덱스로 이동" }
                                    .then(if (index == 0) Modifier.focusRequester(first) else Modifier)
                                    .focusProperties { if (index >= lastRow) down = close }) {
                                Text(entry.label, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            state.entries.firstOrNull { it.offset == 0 }?.let { entry ->
                TvAction("맨 처음", Modifier.testTag("library-index-start"), enabled = !state.loading) { onSelect(entry) }
            }
        },
        confirmButton = { TvAction("닫기", Modifier.focusRequester(close).testTag("library-index-close"), onClick = onDismiss) })
}
