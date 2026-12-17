package io.mirr.shynigsy.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.mirr.shynigsy.data.*

/** Keep the two leading grid slots required by LibraryAutoLoad, including when resuming a page. */
@Composable
internal fun PlezyBrowseGrid(
    library: Library,
    media: List<MediaItem>,
    total: Int,
    loaded: Int,
    offset: Int,
    dataset: List<Any>,
    busy: Boolean,
    error: String?,
    sort: LibrarySort,
    contentType: LibraryContentType,
    query: String,
    onType: (LibraryContentType) -> Unit,
    onSort: (LibrarySort) -> Unit,
    onSearch: (String) -> Unit,
    onLoadMore: () -> Unit,
    index: LibraryTitleIndexState?,
    onJump: (LibraryTitleIndexEntry) -> Unit,
    onRetryIndex: () -> Unit,
    watchFilter: LibraryWatchFilter? = null,
    onWatchFilter: (LibraryWatchFilter) -> Unit = {},
    onRetry: (() -> Unit)? = null,
    continueRow: @Composable () -> Unit = {},
    notices: @Composable () -> Unit = {},
    card: @Composable (MediaItem) -> Unit,
) {
    // Reposition the grid on a jump without losing the rail's selection or scroll position.
    val grid = key(dataset) { rememberLazyGridState() }
    LibraryAutoLoad(grid, dataset, loaded, media.size, total, busy, error != null, onLoadMore)
    Row(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
            val columns = when {
                maxWidth < 270.dp -> 2
                maxWidth < 470.dp -> 3
                else -> (maxWidth.value / 120f).toInt().coerceAtLeast(4)
            }
            LazyVerticalGrid(GridCells.Fixed(columns), state = grid,
                contentPadding = PaddingValues(start = 13.dp, end = 3.dp, top = 4.dp, bottom = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
                modifier = Modifier.fillMaxSize().testTag("tv-library")) {
                item(key = "views", span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        continueRow()
                        PlezyViewTabs(contentType, sort, busy, onSort)
                    }
                }
                item(key = "controls", span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        PlezyBrowseActions(library, contentType, sort, query, watchFilter, busy,
                            onType, onSort, onWatchFilter, onSearch,
                            count = if (offset > 0 && media.isNotEmpty()) "총 ${total}개 · ${offset + 1}번째부터" else "${total}개")
                        notices()
                    }
                }
                if (error != null) item(span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        Text(error, color = MaterialTheme.colorScheme.error)
                        if (onRetry != null) TextButton(onClick = onRetry, enabled = !busy) { Text("다시 시도") }
                    }
                }
                if (media.isEmpty() && error == null) item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 42.dp), contentAlignment = Alignment.Center) {
                        Text(when {
                            busy -> "작품을 불러오는 중입니다"
                            query.isNotBlank() -> "검색 결과가 없습니다"
                            else -> "표시할 작품이 없습니다"
                        }, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                    }
                }
                items(media, key = ::tvMediaKey) { card(it) }
                if (busy && media.isNotEmpty() && loaded < total) item(span = { GridItemSpan(maxLineSpan) }) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                }
            }
        }
        LibraryTitleIndexRail(index, busy, onJump, onRetryIndex, modifier = Modifier.width(32.dp))
    }
}

@Composable
private fun PlezyViewTabs(type: LibraryContentType, sort: LibrarySort, busy: Boolean, onSort: (LibrarySort) -> Unit) {
    // Shortcuts always sort the entire server catalog, never just the loaded page.
    val shortcuts = remember(type) {
        val views = mutableListOf("둘러보기" to LibrarySort.TITLE_ASC, "최근 추가" to LibrarySort.RECENT)
        when (type) {
            LibraryContentType.SHOWS, LibraryContentType.EPISODES -> views += "최근 에피소드" to LibrarySort.LATEST_EPISODE
            LibraryContentType.MOVIES -> views += "평점순" to LibrarySort.RATING
            LibraryContentType.SEASONS -> Unit
        }
        views
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        shortcuts.forEach { (label, order) ->
            val active = order == sort
            val bg = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = .055f)
            val fg = if (active) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurface
            Box(Modifier.semantics { selected = active }.clip(CircleShape).background(bg)
                .clickable(enabled = !busy, role = Role.Tab) { if (!active) onSort(order) }
                .padding(horizontal = 16.dp, vertical = 9.dp)) {
                Text(label, color = fg, fontSize = 14.sp, lineHeight = 19.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, maxLines = 1)
            }
        }
    }
}

@Composable
private fun PlezyBrowseActions(
    library: Library, type: LibraryContentType, sort: LibrarySort, query: String,
    filter: LibraryWatchFilter?, busy: Boolean, onType: (LibraryContentType) -> Unit,
    onSort: (LibrarySort) -> Unit, onWatchFilter: (LibraryWatchFilter) -> Unit,
    onSearch: (String) -> Unit, count: String,
) {
    val types = LibraryContentType.availableFor(library)
    var searching by rememberSaveable(library.id, type, query) { mutableStateOf(query.isNotBlank()) }
    var text by rememberSaveable(library.id, type, query) { mutableStateOf(query) }
    Row(Modifier.fillMaxWidth().testTag("library-toolbar").horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        if (types.size > 1) PlezyMenu(Icons.Rounded.Category, type.label, "library-type", !busy,
            types.map { it.label }, types.indexOf(type)) { if (types[it] != type) onType(types[it]) }
        if (filter != null) {
            val filters = LibraryWatchFilter.entries
            PlezyMenu(Icons.Rounded.FilterAlt, if (filter == LibraryWatchFilter.ALL) "시청 상태" else filter.label,
                "library-watch", !busy, filters.map { it.label }, filters.indexOf(filter)) {
                if (filters[it] != filter) onWatchFilter(filters[it])
            }
        }
        val fields = LibrarySortField.availableFor(type)
        val arrow = if (!sort.field.isReversible) "" else if (sort.isAscending) " ↑" else " ↓"
        PlezyMenu(Icons.AutoMirrored.Rounded.Sort, sort.field.label + arrow, "library-sort", !busy,
            fields.map { it.label + if (it == sort.field) arrow else "" }, fields.indexOf(sort.field)) {
            val field = fields[it]
            val next = if (field == sort.field) sort.reversedDirection() else field.defaultSort
            if (next != sort) onSort(next)
        }
        IconButton(onClick = {
            if (searching) {
                text = ""
                if (query.isNotBlank()) onSearch("")
            }
            searching = !searching
        }, enabled = !busy,
            modifier = Modifier.size(34.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = .055f), CircleShape)) {
            if (searching) Icon(Icons.Rounded.Close, "라이브러리 검색 닫기", Modifier.size(19.dp))
            else Icon(Icons.Rounded.Search, "라이브러리에서 검색", Modifier.size(19.dp))
        }
        Text(count, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, maxLines = 1)
    }
    if (searching) {
        val label = if (filter != null && type in setOf(LibraryContentType.MOVIES, LibraryContentType.SHOWS))
            "제목·인물 이름 검색" else "제목 검색"
        PlezySearchField(text, { text = it }, label, !busy, "library-search",
            onClear = { text = ""; if (query.isNotBlank()) onSearch("") },
            onSearch = { onSearch(text.trim()) },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
    }
}

@Composable
private fun PlezyMenu(icon: ImageVector, title: String, tag: String, enabled: Boolean,
    options: List<String>, current: Int, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.testTag(tag).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = .055f))
            .clickable(enabled = enabled, role = Role.Button) { open = true }
            .padding(horizontal = 11.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(icon, null, Modifier.size(17.dp))
            Text(title, fontSize = 12.sp, lineHeight = 17.sp, maxLines = 1, fontWeight = FontWeight.Medium)
        }
        DropdownMenu(expanded = open && enabled, onDismissRequest = { open = false }, shape = RoundedCornerShape(16.dp)) {
            options.forEachIndexed { index, label ->
                DropdownMenuItem(text = { Text(label, fontSize = 15.sp) },
                    trailingIcon = { if (index == current) Icon(Icons.Rounded.Check, null, Modifier.size(18.dp)) },
                    onClick = { open = false; onSelect(index) })
            }
        }
    }
}

@Composable
internal fun PlezyPosterTile(
    item: MediaItem,
    onOpen: () -> Unit,
    onWatch: () -> Unit,
    remaining: Int? = null,
    artwork: @Composable (Modifier) -> Unit,
) {
    Column(Modifier.fillMaxWidth().testTag("tv-media-${item.libraryId}-${item.id}")
        .combinedClickable(onClick = onOpen, onLongClickLabel = "시청 상태 변경",
            onLongClick = if (canChangeWatchState(item)) onWatch else null)) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp))) {
            artwork(Modifier.fillMaxSize())
            if (item.watched && (remaining ?: 0) == 0) {
                WatchedBadge(Modifier.align(Alignment.TopEnd).padding(4.dp), compact = true)
            } else {
                UnwatchedCountBadge(remaining, Modifier.align(Alignment.TopEnd).padding(4.dp))
                continuePlaybackProgress(item.durationMs, item.resumeMs)?.let { progress ->
                    LinearProgressIndicator(progress = { progress.fraction }, color = androidx.compose.ui.graphics.Color.White,
                        trackColor = androidx.compose.ui.graphics.Color.Black.copy(alpha = .5f),
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp))
                }
            }
        }
        Text(item.showTitle ?: item.title, fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 3.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        val subline = if (item.type == "episode") episodeLabel(item) else item.year?.toString()
            ?: item.displaySubtitle?.takeIf { it.isNotBlank() } ?: item.genres.firstOrNull()
        if (!subline.isNullOrBlank()) Text(subline, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp,
            lineHeight = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun PlezyLibrary(state: io.mirr.shynigsy.AppState, model: io.mirr.shynigsy.AppViewModel,
    onWatchOptions: (MediaItem) -> Unit) {
    val library = state.library ?: return
    if (library.isSpoiler && !state.spoilerUnlocked) return
    val visible = remember(state.items, state.spoilerUnlocked) {
        state.items.filter { !it.isSpoiler || state.spoilerUnlocked }
    }
    LaunchedEffect(library, state.libraryContentType, state.libraryIndex == null, state.busy) {
        if (!state.busy && state.libraryIndex == null) model.ensureLibraryIndex()
    }
    val dataset = listOf(library.id, state.libraryBrowseRevision, state.query,
        state.librarySort, state.libraryContentType, state.spoilerUnlocked,
        state.libraryStartOffset, state.libraryIndexJumpRevision)
    key(state.server, state.userName, library.id, library.type, library.isSpoiler,
        state.libraryContentType, state.spoilerUnlocked) {
        PlezyBrowseGrid(
            library = library, media = visible, total = state.total, loaded = state.libraryStartOffset + state.items.size,
            offset = state.libraryStartOffset, dataset = dataset, busy = state.busy, error = state.error,
            sort = state.librarySort, contentType = state.libraryContentType, query = state.query,
            onType = { model.setLibraryOptions(contentType = it) }, onSort = { model.setLibraryOptions(sort = it) },
            onSearch = model::search, onLoadMore = model::loadMore, index = state.libraryIndex,
            onJump = model::jumpLibraryIndex, onRetryIndex = model::retryLibraryIndex,
        ) { item ->
            val url = item.poster ?: item.thumbnail
            val settled = remember(item, url) {
                kotlinx.coroutines.CompletableDeferred<Unit>().apply { if (url.isNullOrBlank()) complete(Unit) }
            }
            val remaining by produceState<Int?>(null, settled, state.seriesCountRevision) {
                value = null
                if (item.type in setOf("show", "tv", "season")) {
                    awaitLibraryArtwork(settled)
                    value = model.seriesUnwatchedCount(item)
                }
            }
            PlezyPosterTile(item, { model.openItem(item) }, { onWatchOptions(item) }, remaining) { modifier ->
                Poster(item, model, modifier, imageUrl = url, onArtworkSettled = { settled.complete(Unit) })
            }
        }
    }
}
