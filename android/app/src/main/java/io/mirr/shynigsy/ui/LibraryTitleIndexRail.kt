package io.mirr.shynigsy.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.mirr.shynigsy.data.LibraryTitleIndexEntry
import io.mirr.shynigsy.data.LibraryTitleIndexState

/** A reserved right column: it never covers posters or takes focus when data arrives. */
@Composable
internal fun LibraryTitleIndexRail(
    state: LibraryTitleIndexState?,
    busy: Boolean,
    onSelect: (LibraryTitleIndexEntry) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    contentFocusRequester: FocusRequester? = null,
) {
    val indexState = state ?: LibraryTitleIndexState(loading = true)
    val entries = indexState.entries
    val list = rememberLazyListState()
    var selection by remember { mutableStateOf<String?>(null) }
    val first = entries.firstOrNull { it.offset == 0 }
    BoxWithConstraints(modifier.fillMaxHeight().testTag("library-index-rail")
        .padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
        val cellCount = entries.size + (if (first != null) 1 else 0) + (if (indexState.error != null) 1 else 0)
        val cellHeight = (maxHeight / cellCount.coerceAtLeast(1))
            .coerceIn(22.dp, 32.dp)
        when {
            indexState.loading && entries.isEmpty() ->
                CircularProgressIndicator(Modifier.size(18.dp).testTag("library-index-loading")
                    .semantics { contentDescription = "작품 인덱스를 불러오는 중" }, strokeWidth = 2.dp)
            indexState.error != null && entries.isEmpty() -> IndexLetter("↻", "인덱스 다시 시도. ${indexState.error}",
                "library-index-retry", 40.dp, !busy, false, contentFocusRequester, true, true, onRetry)
            entries.isEmpty() -> Text("–", color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { contentDescription = "표시할 작품 인덱스 없음" })
            else -> LazyColumn(Modifier.fillMaxSize().testTag("library-index-letters"), state = list,
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                if (first != null) item(key = "start") {
                    IndexLetter("↑", "목록 맨 처음으로 이동", "library-index-start", cellHeight,
                        !busy, selection == "start", contentFocusRequester, true, false) {
                        selection = "start"
                        onSelect(first)
                    }
                }
                itemsIndexed(entries, key = { _, entry -> entry.key }) { index, entry ->
                    IndexLetter(entry.label, "${entry.label} 인덱스로 이동" +
                        if (entry.key == "#" && indexState.notice != null) ". ${indexState.notice}" else "",
                        "library-index-letter-${entry.key}", cellHeight, !busy,
                        selection == entry.key, contentFocusRequester, first == null && index == 0,
                        index == entries.lastIndex && indexState.error == null) {
                        selection = entry.key
                        onSelect(entry)
                    }
                }
                if (indexState.error != null) item(key = "retry") {
                    IndexLetter("↻", "인덱스 다시 시도. ${indexState.error}", "library-index-retry",
                        cellHeight, !busy, false, contentFocusRequester, false, true, onRetry)
                }
            }
        }
    }
}

@Composable
private fun IndexLetter(label: String, description: String, tag: String, height: Dp, enabled: Boolean,
    selected: Boolean, content: FocusRequester?, first: Boolean, last: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val highlighted = focused || selected
    Box(Modifier.fillMaxWidth().height(height).padding(horizontal = 2.dp)
        .testTag(tag).onFocusChanged { focused = it.isFocused }
        .onPreviewKeyEvent { event ->
            val returning = event.key == Key.DirectionLeft ||
                (first && event.key == Key.DirectionUp) || (last && event.key == Key.DirectionDown)
            // A refreshed grid may have recycled its previous poster. Let normal focus
            // search handle that case instead of targeting an unattached requester.
            if (event.type == KeyEventType.KeyDown && returning && content != null)
                runCatching { content.requestFocus() }.getOrDefault(false)
            else false
        }
        .background(if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = .16f) else Color.Transparent,
            RoundedCornerShape(8.dp))
        .semantics { contentDescription = description; this.selected = selected }
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Text(label, fontSize = if (label == "0–9") 10.sp else 12.sp, lineHeight = 14.sp,
            fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Medium,
            color = (if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                .copy(alpha = if (enabled) 1f else .4f), maxLines = 1)
    }
}
