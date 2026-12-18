package io.mirr.shynigsy.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.mirr.shynigsy.AppState
import io.mirr.shynigsy.AppViewModel
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.isTelevision
import kotlinx.coroutines.launch

@Composable
internal fun GlobalSearchScreen(state: AppState, model: AppViewModel, onWatchOptions: (MediaItem) -> Unit) {
    GlobalSearchContent(state.searchQuery, state.searchItems, state.libraries, state.busy,
        state.error, state.searchFailureCount, state.spoilerUnlocked, model::searchAll, model::openItem,
        onWatchOptions, artwork = { item, modifier ->
            Poster(item, model, modifier, imageUrl = item.poster ?: item.thumbnail ?: item.backdrop)
        }, searchHydrating = state.searchHydrating)
}

/** Text edits remain local; only submit requests an authorized cross-library search. */
@Composable
internal fun GlobalSearchContent(
    query: String,
    items: List<MediaItem>,
    libraries: List<Library>,
    busy: Boolean,
    error: String?,
    failureCount: Int,
    spoilerUnlocked: Boolean,
    onSearch: (String) -> Unit,
    onOpen: (MediaItem) -> Unit,
    onWatchOptions: (MediaItem) -> Unit,
    artwork: @Composable (MediaItem, Modifier) -> Unit,
    modifier: Modifier = Modifier,
    searchHydrating: Boolean = false,
    allowUnscopedResults: Boolean = false,
    searchLabel: String = "제목 검색",
    searchPrompt: String = "제목을 입력해 검색하세요",
) {
    var text by rememberSaveable(query) { mutableStateOf(query) }
    val knownLibraries = remember(libraries, spoilerUnlocked) {
        libraries.filter { spoilerUnlocked || !it.isSpoiler }.associateBy { it.id to it.isSpoiler }
    }
    val visibleItems = remember(items, knownLibraries, spoilerUnlocked, allowUnscopedResults) {
        items.filter { (spoilerUnlocked || !it.isSpoiler) && ((it.libraryId to it.isSpoiler) in knownLibraries ||
            (allowUnscopedResults && it.libraryId == 0 && !it.isSpoiler)) }
    }
    val visibleKeys = remember(visibleItems) { visibleItems.mapTo(HashSet<String>(visibleItems.size), ::compactMediaIdentity) }
    var focusedKey by rememberSaveable(query) { mutableStateOf<String?>(null) }
    val restoreKey = focusedKey?.takeIf { it in visibleKeys }
        ?: visibleItems.firstOrNull()?.let(::compactMediaIdentity)
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val inputFocus = remember { FocusRequester() }
    val resultFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val television = LocalContext.current.isTelevision()
    val cleared = !television && query.isNotBlank() && text.isBlank()
    var focusRequested by remember(query) { mutableStateOf(false) }
    fun submit() {
        if ((!busy || searchHydrating) && text.isNotBlank()) {
            keyboard?.hide()
            focusManager.clearFocus()
            focusedKey = null
            focusRequested = false
            scope.launch { grid.scrollToItem(0) }
            onSearch(text.trim())
        }
    }
    LaunchedEffect(television, busy, searchHydrating, restoreKey) {
        if (television && (!busy || searchHydrating) && !focusRequested) {
            val index = visibleItems.indexOfFirst { compactMediaIdentity(it) == restoreKey }
            grid.scrollToItem(if (index >= 0) index + 2 else 0)
            withFrameNanos { }
            if (index >= 0) resultFocus.requestFocus() else inputFocus.requestFocus()
            focusRequested = true
        }
    }
    LazyVerticalGrid(if (television) GridCells.Adaptive(124.dp) else GridCells.Adaptive(345.dp), state = grid,
        modifier = modifier.fillMaxSize().testTag("global-search"),
        contentPadding = if (television) PaddingValues(start = 36.dp, top = 8.dp, end = 36.dp, bottom = 24.dp)
            else PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(if (television) 12.dp else 6.dp),
        verticalArrangement = Arrangement.spacedBy(if (television) 14.dp else 10.dp)) {
        item(span = { GridItemSpan(maxLineSpan) }, key = "search-input") {
            if (!television) {
                PlezySearchField(text, { text = it }, searchLabel, !busy || searchHydrating, "global-search",
                    onClear = { text = ""; inputFocus.requestFocus(); keyboard?.show() },
                    onSearch = ::submit, modifier = Modifier.fillMaxWidth(), focus = inputFocus)
            } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(text, { text = it }, label = { Text(searchLabel) }, singleLine = true,
                    leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(22.dp)) },
                    shape = CircleShape,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                        unfocusedBorderColor = Color.Transparent),
                    modifier = Modifier.weight(1f).focusRequester(inputFocus).testTag("global-search-input"),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { submit() }))
                PlezyTvAction("검색", Modifier.widthIn(min = 82.dp).testTag("global-search-submit"), primary = true,
                    enabled = (!busy || searchHydrating) && text.isNotBlank(), onClick = ::submit)
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }, key = "search-status") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                when {
                    busy -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("검색 중입니다", Modifier.testTag("global-search-status"), style = MaterialTheme.typography.bodySmall)
                    }
                    error != null -> Text(error, Modifier.testTag("global-search-error"),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    query.isBlank() || cleared -> Text(searchPrompt, Modifier.testTag("global-search-status"),
                        style = MaterialTheme.typography.bodySmall)
                    visibleItems.isEmpty() && failureCount > 0 -> Text("검색을 완료하지 못했습니다", Modifier.testTag("global-search-status"),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    visibleItems.isEmpty() -> Text("검색 결과가 없습니다", Modifier.testTag("global-search-status"),
                        style = MaterialTheme.typography.bodySmall)
                    else -> Text("${visibleItems.size}개", Modifier.testTag("global-search-status"),
                        style = MaterialTheme.typography.bodySmall)
                }
                if (!cleared && !busy && error == null && failureCount > 0 && visibleItems.isNotEmpty()) Text(
                    "${failureCount}개 라이브러리의 검색을 완료하지 못했습니다. 확인된 결과를 표시합니다.",
                    Modifier.testTag("global-search-partial"), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        if (!cleared) items(visibleItems, key = ::compactMediaIdentity) { item ->
            val identity = compactMediaIdentity(item)
            val interaction = Modifier.then(if (identity == restoreKey) Modifier.focusRequester(resultFocus) else Modifier)
                .then(if (television) Modifier.tvFocus() else Modifier.clip(RoundedCornerShape(12.dp)))
                .onFocusChanged { if (it.isFocused) focusedKey = identity }
                .onPreviewKeyEvent { event ->
                    if (!busy && canChangeWatchState(item) && event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_MENU) {
                        if (event.nativeKeyEvent.action == KeyEvent.ACTION_UP) onWatchOptions(item)
                        true
                    } else false
                }
                .combinedClickable(enabled = !busy || searchHydrating, onClick = { onOpen(item) },
                    onLongClickLabel = if (!busy && canChangeWatchState(item)) "시청 상태 변경" else null,
                    onLongClick = if (busy && searchHydrating) ({})
                        else if (!busy && canChangeWatchState(item)) ({ onWatchOptions(item) }) else null)
                .testTag("global-search-result-$identity")
            if (!television) {
                PlezySearchResult(item, knownLibraries[item.libraryId to item.isSpoiler], identity, interaction, artwork)
            } else Column(interaction.padding(4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainer)) {
                    artwork(item, Modifier.fillMaxSize())
                    if (item.watched) WatchedBadge(Modifier.align(Alignment.TopEnd).padding(4.dp), compact = true)
                }
                Text(item.title, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold,
                    minLines = 1, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (item.type == "episode") Text(episodeLabel(item), fontSize = 12.sp, lineHeight = 15.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (item.type != "episode" && item.year != null)
                        Text(item.year.toString(), fontSize = 12.sp, lineHeight = 15.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    knownLibraries[item.libraryId to item.isSpoiler]?.let { library ->
                        Text(library.title, Modifier.testTag("global-search-library-$identity"),
                            fontSize = 12.sp, lineHeight = 15.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlezySearchField(
    text: String,
    setText: (String) -> Unit,
    placeholder: String,
    enabled: Boolean,
    tag: String,
    onClear: () -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
    focus: FocusRequester = remember { FocusRequester() },
) {
    val manager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val foreground = MaterialTheme.colorScheme.onSurface
    val submitEnabled = enabled && text.isNotBlank()
    fun submitText() {
        if (!submitEnabled) return
        keyboard?.hide()
        manager.clearFocus()
        onSearch()
    }
    Row(modifier.clip(CircleShape).background(foreground.copy(alpha = .16f)).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = ::submitText, enabled = submitEnabled, modifier = Modifier.testTag("$tag-submit")) {
            Icon(Icons.Rounded.Search, "검색", Modifier.size(21.dp), tint = foreground.copy(alpha = .88f))
        }
        BasicTextField(
            value = text, onValueChange = setText, singleLine = true,
            modifier = Modifier.weight(1f).focusRequester(focus).testTag("$tag-input")
                .semantics { contentDescription = placeholder },
            cursorBrush = SolidColor(foreground),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = foreground, fontSize = 16.sp, lineHeight = 22.sp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submitText() }),
            decorationBox = { field ->
                Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                    if (text.isEmpty()) Text(placeholder, color = foreground.copy(alpha = .65f),
                        fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    field()
                }
            }
        )
        if (text.isNotEmpty()) {
            IconButton(onClick = onClear, enabled = enabled, modifier = Modifier.testTag("$tag-clear")) {
                Icon(Icons.Rounded.Close, "검색어 지우기", Modifier.size(19.dp), tint = foreground)
            }
        } else Spacer(Modifier.width(16.dp))
    }
}

@Composable
private fun PlezySearchResult(
    item: MediaItem,
    library: Library?,
    identity: String,
    modifier: Modifier,
    artwork: @Composable (MediaItem, Modifier) -> Unit,
) {
    Row(modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.width(94.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)) {
            artwork(item, Modifier.fillMaxSize())
            if (item.watched) WatchedBadge(Modifier.align(Alignment.TopEnd).padding(4.dp), compact = true)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(item.title, fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            val metadata = remember(item) {
                listOfNotNull(
                    when (item.type) {
                        "movie" -> "영화"
                        "tv", "show" -> "시리즈"
                        "season" -> item.seasonNumber?.let { "시즌 $it" } ?: "시즌"
                        "episode" -> episodeLabel(item).takeIf { it.isNotBlank() } ?: "에피소드"
                        else -> null
                    },
                    item.year?.toString(),
                    item.durationMs.takeIf { item.playable && it >= 60_000L }?.let { "${it / 60_000}분" },
                    item.genres.firstOrNull()
                ).joinToString(" · ")
            }
            if (metadata.isNotBlank()) Text(metadata, fontSize = 12.sp, lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = .87f),
                maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
            if (item.summary.isNotBlank()) Text(item.summary, fontSize = 13.sp, lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = .69f), maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (library != null) Text(library.title, Modifier.testTag("global-search-library-$identity"),
                fontSize = 11.sp, lineHeight = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
