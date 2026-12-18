package io.mirr.shynigsy.ui

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import io.mirr.shynigsy.AppState
import io.mirr.shynigsy.AppViewModel
import io.mirr.shynigsy.isTelevision
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.RecentLibraryStatus
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

/** Applied before clickable/focusable so the same focus target paints its outline. */
internal fun Modifier.tvFocus(): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    val accent = MaterialTheme.colorScheme.primary
    val shape = if (LocalContext.current.isTelevision()) RoundedCornerShape(8.dp) else RectangleShape
    this.onFocusChanged { focused = it.hasFocus }
        .border(2.dp, if (focused) accent else Color.Transparent, shape)
        .background(if (focused) accent.copy(alpha = .14f) else Color.Transparent, shape)
}

internal fun Modifier.tvOnlyFocus(): Modifier = composed {
    if (LocalContext.current.isTelevision()) this.tvFocus() else this
}

@Composable
internal fun TvAction(label: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    CompactMenuAction(onClick = onClick, enabled = enabled,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun TvHeader(title: String?, onHome: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 36.dp, end = 36.dp, top = 18.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title ?: "shyniflex", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (onHome != null) LibraryHomeButton(onHome)
    }
}

@Composable
internal fun LibraryHomeButton(onHome: () -> Unit) {
    CompactMenuAction(onClick = onHome,
        modifier = Modifier.testTag("library-home"),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
        Icon(cinemaIcon(CinemaGlyph.Home), contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text("홈", style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
internal fun TvSidebar(onLibraries: () -> Unit, onRefresh: () -> Unit, onLogout: () -> Unit,
    libraries: List<Library> = emptyList(), selectedLibraryId: Int? = null, homeSelected: Boolean = true,
    onHome: () -> Unit = {}, onLibrary: (Library) -> Unit = {}, showLocked: Boolean = false,
    spoilerUnlocked: Boolean = false, onLockSpoiler: () -> Unit = {}, onUpdate: (() -> Unit)? = {},
    onSearch: () -> Unit = {}, searchSelected: Boolean = false, onAppearance: () -> Unit = {},
    onLibraryOrder: (() -> Unit)? = null, appName: String = "SHYNIFLEX",
    onServerConnection: (() -> Unit)? = null, onWatchedCollections: (() -> Unit)? = null) {
    val fontScale = LocalDensity.current.fontScale
    val sidebarWidth = 216.dp + 64.dp * (fontScale - 1f).coerceIn(0f, 1f)
    // Keep focus indicators and headings inside the TV overscan-safe area.
    val sidebarPadding = PaddingValues(start = 48.dp, end = 12.dp, top = 27.dp, bottom = 27.dp)
    BoxWithConstraints(Modifier.width(sidebarWidth).fillMaxHeight().background(MaterialTheme.colorScheme.background)
        .focusRestorer().focusGroup().testTag("tv-sidebar")) {
        // A short window or a large system font must not squeeze the library list to zero height.
        // Every action remains a separate lazy item so D-pad focus can reveal its full touch target.
        if (maxHeight < 600.dp || fontScale > 1.15f) {
            LazyColumn(Modifier.fillMaxSize().testTag("tv-sidebar-scroll"),
                contentPadding = sidebarPadding,
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                item(key = "sidebar-brand") {
                    Text(appName, Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp).testTag("tv-sidebar-brand"),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelMedium, letterSpacing = 1.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                item(key = "sidebar-version") {
                    AppVersionLabel(Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp))
                }
                item(key = "sidebar-home") { TvSidebarItem("홈", cinemaIcon(CinemaGlyph.Home), homeSelected, onHome) }
                item(key = "sidebar-search") {
                    TvSidebarItem("검색", cinemaIcon(CinemaGlyph.Search), searchSelected, onSearch, Modifier.testTag("sidebar-search"))
                }
                if (onServerConnection != null) item(key = "sidebar-server") {
                    TvSidebarItem("서버 연결", cinemaIcon(CinemaGlyph.Settings), false, onServerConnection, Modifier.testTag("sidebar-server"))
                }
                item(key = "sidebar-library-heading") {
                    Text("라이브러리", Modifier.fillMaxWidth().padding(start = 8.dp, top = 10.dp, bottom = 4.dp).testTag("tv-sidebar-library-heading"),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                items(libraries, key = { "sidebar-library-${it.id}" }) { library ->
                    TvSidebarItem(library.title,
                        if (library.type == "movie") cinemaIcon(CinemaGlyph.Movie) else cinemaIcon(CinemaGlyph.Library),
                        selectedLibraryId == library.id, onClick = { onLibrary(library) })
                }
                if (showLocked || spoilerUnlocked) item(key = "sidebar-spoiler-access") {
                    TvSidebarItem(if (spoilerUnlocked) "스포일러 잠그기" else "잠긴 라이브러리",
                        cinemaIcon(CinemaGlyph.Lock), false, if (spoilerUnlocked) onLockSpoiler else onLibraries)
                }
                item(key = "sidebar-divider") {
                    HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
                }
                item(key = "sidebar-refresh") { TvSidebarItem("새로고침", cinemaIcon(CinemaGlyph.Refresh), false, onRefresh) }
                item(key = "sidebar-appearance") {
                    TvSidebarItem("화면 스타일", cinemaIcon(CinemaGlyph.Palette), false, onAppearance, Modifier.testTag("sidebar-appearance"))
                }
                if (onLibraryOrder != null) item(key = "sidebar-library-order") {
                    TvSidebarItem("라이브러리 순서", cinemaIcon(CinemaGlyph.Library), false, onLibraryOrder,
                        Modifier.testTag("sidebar-library-order"))
                }
                if (onWatchedCollections != null) item(key = "sidebar-watched-collections") {
                    TvSidebarItem("시청 완료 컬렉션", cinemaIcon(CinemaGlyph.Library), false, onWatchedCollections,
                        Modifier.testTag("sidebar-watched-collections"))
                }
                if (onUpdate != null) item(key = "sidebar-update") { TvSidebarItem("업데이트", cinemaIcon(CinemaGlyph.Update), false, onUpdate) }
                item(key = "sidebar-account") { TvSidebarItem("계정", cinemaIcon(CinemaGlyph.Account), false, onLogout) }
            }
        } else Column(Modifier.fillMaxSize().padding(sidebarPadding),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(appName, Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp).testTag("tv-sidebar-brand"),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelMedium, letterSpacing = 1.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            AppVersionLabel(Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp))
            TvSidebarItem("홈", cinemaIcon(CinemaGlyph.Home), homeSelected, onHome)
            TvSidebarItem("검색", cinemaIcon(CinemaGlyph.Search), searchSelected, onSearch, Modifier.testTag("sidebar-search"))
            if (onServerConnection != null) TvSidebarItem("서버 연결", cinemaIcon(CinemaGlyph.Settings), false,
                onServerConnection, Modifier.testTag("sidebar-server"))
            Text("라이브러리", Modifier.fillMaxWidth().padding(start = 8.dp, top = 10.dp, bottom = 4.dp).testTag("tv-sidebar-library-heading"),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(libraries, key = { it.id }) { library ->
                    TvSidebarItem(library.title,
                        if (library.type == "movie") cinemaIcon(CinemaGlyph.Movie) else cinemaIcon(CinemaGlyph.Library),
                        selectedLibraryId == library.id, onClick = { onLibrary(library) })
                }
                if (showLocked || spoilerUnlocked) item(key = "spoiler-access") {
                    TvSidebarItem(if (spoilerUnlocked) "스포일러 잠그기" else "잠긴 라이브러리",
                        cinemaIcon(CinemaGlyph.Lock), false, if (spoilerUnlocked) onLockSpoiler else onLibraries)
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
            TvSidebarItem("새로고침", cinemaIcon(CinemaGlyph.Refresh), false, onRefresh)
            TvSidebarItem("화면 스타일", cinemaIcon(CinemaGlyph.Palette), false, onAppearance, Modifier.testTag("sidebar-appearance"))
            if (onLibraryOrder != null) TvSidebarItem("라이브러리 순서", cinemaIcon(CinemaGlyph.Library), false,
                onLibraryOrder, Modifier.testTag("sidebar-library-order"))
            if (onWatchedCollections != null) TvSidebarItem("시청 완료 컬렉션", cinemaIcon(CinemaGlyph.Library), false,
                onWatchedCollections, Modifier.testTag("sidebar-watched-collections"))
            if (onUpdate != null) TvSidebarItem("업데이트", cinemaIcon(CinemaGlyph.Update), false, onUpdate)
            TvSidebarItem("계정", cinemaIcon(CinemaGlyph.Account), false, onLogout)
        }
    }
}

@Composable
private fun TvSidebarItem(label: String, icon: ImageVector, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    val foreground = when {
        focused -> colors.onSurface
        selected -> colors.primary
        else -> colors.onSurfaceVariant
    }
    Surface(modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
        .semantics { this.selected = selected }
        .onFocusChanged { focused = it.isFocused }
        .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = if (focused) colors.onSurface.copy(alpha = .15f) else Color.Transparent) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(icon, null, Modifier.size(22.dp), tint = foreground)
            Text(label, modifier = Modifier.weight(1f), color = foreground, style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (focused || selected) FontWeight.Bold else FontWeight.Normal,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun TvHome(state: AppState, model: AppViewModel, onWatchOptions: (MediaItem) -> Unit,
    onAppearance: () -> Unit = {}, onSearch: () -> Unit = {}) {
    PlezyTvHome(state, "SHYNIFLEX", model::playContinue, model::openItem, model::selectContinueItem,
        model::selectLibrary, onWatchOptions, model::refresh, model::retryRecentLibrary, onAppearance, onSearch,
        artwork = { item, url, modifier, hero ->
            Poster(item, model, modifier, imageUrl = url, transparentBackground = hero,
                imageAlignment = if (hero) Alignment.CenterEnd else Alignment.Center)
        }, remainingCount = { item ->
            produceState<Int?>(null, item, state.seriesCountRevision) {
                kotlinx.coroutines.delay(350)
                value = model.seriesUnwatchedCount(item)
            }.value
        })
}

@Composable
internal fun TvHomeClock(modifier: Modifier = Modifier, foreground: Color? = null) {
    val context = LocalContext.current
    val formatter = remember(context) { android.text.format.DateFormat.getTimeFormat(context) }
    val clock by produceState(formatter.format(java.util.Date()), formatter) {
        while (true) {
            value = formatter.format(java.util.Date())
            kotlinx.coroutines.delay(60_000L - System.currentTimeMillis().mod(60_000L))
        }
    }
    Text(clock, modifier.testTag("tv-home-clock").semantics { contentDescription = "현재 시각 $clock" },
        style = MaterialTheme.typography.titleMedium, color = foreground ?: MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight.Medium)
}

@Composable
internal fun TvMediaCard(item: MediaItem, model: AppViewModel, modifier: Modifier = Modifier,
    wide: Boolean = false, onSelect: () -> Unit = {}, onClick: () -> Unit, onWatchOptions: () -> Unit,
    cinematic: Boolean = false, selected: Boolean = false) {
    val artworkUrl = if (wide) item.thumbnail ?: item.backdrop ?: item.poster else item.poster
    val artworkSettled = remember(item.libraryId, item.id, item.type, item.viewItemId, artworkUrl, item.isSpoiler) {
        kotlinx.coroutines.CompletableDeferred<Unit>().apply { if (artworkUrl.isNullOrBlank()) complete(Unit) }
    }
    val countRevision by remember(model) { model.state.map { it.seriesCountRevision }.distinctUntilChanged() }.collectAsState(0)
    val remaining by produceState<Int?>(null, item, countRevision, artworkSettled) {
        value = null
        if (item.type in setOf("show", "tv", "season")) {
            awaitLibraryArtwork(artworkSettled)
            value = model.seriesUnwatchedCount(item)
        }
    }
    CinemaMediaCard(item, modifier, wide, onSelect, onClick, onWatchOptions, cinematic, selected, remaining) {
        Poster(item, model, Modifier.fillMaxSize(), imageUrl = artworkUrl,
            onArtworkSettled = { artworkSettled.complete(Unit) })
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun CinemaMediaCard(item: MediaItem, modifier: Modifier = Modifier, wide: Boolean = false,
    onSelect: () -> Unit = {}, onClick: () -> Unit, onWatchOptions: () -> Unit,
    cinematic: Boolean = false, selected: Boolean = false, remaining: Int? = null, artwork: @Composable () -> Unit) {
    val style = LocalCinemaStyle.current
    var focused by remember { mutableStateOf(false) }
    val highlighted = focused || selected
    val cardInteraction = remember { MutableInteractionSource() }
    val focusModifier = if (cinematic) modifier else modifier.tvFocus()
    Column(focusModifier.semantics { this.selected = highlighted }
        .onFocusChanged { focused = it.isFocused; if (it.isFocused) onSelect() }
        .onPreviewKeyEvent { event ->
            if (event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_MENU && canChangeWatchState(item)) {
                if (event.nativeKeyEvent.action == KeyEvent.ACTION_UP) onWatchOptions()
                true
            } else false
        }
        .combinedClickable(interactionSource = cardInteraction,
            indication = if (cinematic) null else LocalIndication.current,
            onClick = onClick, onLongClickLabel = "시청 상태 변경",
            onLongClick = if (canChangeWatchState(item)) onWatchOptions else null)
        .padding(if (cinematic) 0.dp else 3.dp).testTag("tv-media-${item.libraryId}-${item.id}"),
        verticalArrangement = Arrangement.spacedBy(if (cinematic && style == CinemaStyle.LOUNGE) 7.dp else if (cinematic) 5.dp else 2.dp)) {
        val shape = RoundedCornerShape(if (!cinematic) 0.dp else when (style) {
            CinemaStyle.CINEMA -> 6.dp; CinemaStyle.OTT -> 10.dp; CinemaStyle.LOUNGE -> 4.dp
        })
        val progress = continuePlaybackProgress(item.durationMs, item.resumeMs)
        Box(Modifier.fillMaxWidth().aspectRatio(if (wide) 16f / 9f else 2f / 3f)
            .then(if (cinematic) Modifier.border(if (highlighted) 2.dp else 1.dp,
                if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = .12f), shape)
                .clip(shape) else Modifier)) {
            artwork()
            if (focused && !cinematic) Surface(Modifier.align(Alignment.Center).size(46.dp),
                color = MaterialTheme.colorScheme.primary, shape = RoundedCornerShape(23.dp),
                border = androidx.compose.foundation.BorderStroke(2.dp, MaterialTheme.colorScheme.onPrimary)) {
                Icon(cinemaIcon(CinemaGlyph.Play), "이어보기 재생", Modifier.padding(9.dp), tint = MaterialTheme.colorScheme.onPrimary)
            }
            if (item.watched && (remaining == null || remaining == 0)) Text("보았음", Modifier.align(Alignment.TopEnd).background(MaterialTheme.colorScheme.surface.copy(alpha = .94f)).padding(6.dp),
                color = MaterialTheme.colorScheme.primary)
            UnwatchedCountBadge(remaining, Modifier.align(Alignment.TopEnd).padding(2.dp))
            if (!cinematic && !item.watched && progress != null) LinearProgressIndicator(
                progress = { progress.fraction }, color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .22f),
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(if (cinematic) 3.dp else 4.dp))
        }
        if (cinematic && !item.watched && progress != null) LinearProgressIndicator(
            progress = { progress.fraction }, color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .18f),
            modifier = Modifier.fillMaxWidth().height(3.dp))
        Text(item.showTitle ?: item.title, style = MaterialTheme.typography.labelLarge,
            fontFamily = if (cinematic && style == CinemaStyle.LOUNGE) FontFamily.Serif else FontFamily.SansSerif,
            fontWeight = if (cinematic && style == CinemaStyle.OTT) FontWeight.Bold else FontWeight.Medium,
            minLines = 1, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (item.type == "episode" || (cinematic && item.resumeMs > 0)) Text(
            if (cinematic) continueEpisodeCaption(item) else episodeLabel(item), style = MaterialTheme.typography.labelSmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun UnwatchedCountBadge(count: Int?, modifier: Modifier = Modifier) {
    if (count == null || count <= 0) return
    Surface(modifier.semantics { contentDescription = "미시청 ${count}편" }
        .size(if (count < 100) 20.dp else if (count < 1000) 26.dp else 34.dp),
        shape = CircleShape, color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary, shadowElevation = 2.dp) {
        Box(contentAlignment = Alignment.Center) {
            Text(count.toString(), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

@Composable
internal fun TvLibrary(state: AppState, model: AppViewModel, onWatchOptions: (MediaItem) -> Unit) {
    val library = state.library ?: return
    var focusedKey by rememberSaveable { mutableStateOf<String?>(null) }
    val initialFocus = remember { FocusRequester() }
    var focusRequested by remember { mutableStateOf(false) }
    val visibleItems = remember(state.items, state.spoilerUnlocked) {
        state.items.filter { state.spoilerUnlocked || !it.isSpoiler }
    }
    val visibleItemKeys = remember(state.items, state.spoilerUnlocked) {
        visibleItems.mapTo(HashSet<String>(visibleItems.size), ::tvMediaKey)
    }
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    fun changeOptions(change: () -> Unit) {
        focusedKey = null
        scope.launch { grid.scrollToItem(0) }
        change()
    }
    LibraryAutoLoad(grid, listOf(state.library?.id, state.libraryBrowseRevision, state.query,
        state.librarySort, state.libraryContentType, state.spoilerUnlocked), state.items.size, visibleItems.size,
        state.total, state.busy, state.error != null, model::loadMore)
    val restoreKey = focusedKey?.takeIf { it in visibleItemKeys }
        ?: visibleItems.firstOrNull()?.let(::tvMediaKey)
    val modelIsTelevision = LocalContext.current.isTelevision()
    LaunchedEffect(state.busy, state.items.isNotEmpty()) {
        if (modelIsTelevision && !state.busy && !focusRequested) {
            withFrameNanos { }
            initialFocus.requestFocus()
            focusRequested = true
        }
    }
    LazyVerticalGrid(GridCells.Adaptive(if (modelIsTelevision) 152.dp else 114.dp), Modifier.fillMaxSize().testTag("tv-library"),
        state = grid,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            PlexLibraryToolbar(library, state.librarySort, state.libraryContentType, state.busy, state.spoilerUnlocked,
                onSort = { changeOptions { model.setLibraryOptions(sort = it) } },
                onContentType = { changeOptions { model.setLibraryOptions(contentType = it) } },
                firstControlModifier = if (restoreKey == null) Modifier.focusRequester(initialFocus) else Modifier)
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("${state.total}개", style = MaterialTheme.typography.titleMedium)
            }
        }
        if (state.error != null) item(span = { GridItemSpan(maxLineSpan) }) { Text(state.error, color = MaterialTheme.colorScheme.error) }
        if (state.items.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Text(if (state.busy) "작품을 불러오는 중입니다" else "표시할 작품이 없습니다")
        }
        items(visibleItems, key = ::tvMediaKey) { item ->
            TvMediaCard(item, model, modifier = if (tvMediaKey(item) == restoreKey) Modifier.focusRequester(initialFocus) else Modifier,
                onSelect = { focusedKey = tvMediaKey(item) },
                onClick = { model.openItem(item) }, onWatchOptions = { onWatchOptions(item) })
        }
        if (state.busy && state.items.isNotEmpty() && state.items.size < state.total) item(span = { GridItemSpan(maxLineSpan) }) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
        }
    }
}

@Composable
internal fun TvDetail(state: AppState, model: AppViewModel, onWatchOptions: (MediaItem) -> Unit) {
    CompactDetailScreen(state, model, onWatchOptions)
}

@Composable
private fun TvSummaryDialog(title: String, summary: String, onDismiss: () -> Unit) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; focus.requestFocus() }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
        Text(summary, style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.focusRequester(focus).tvFocus().heightIn(max = 220.dp).verticalScroll(scroll)
                .onPreviewKeyEvent { event ->
                    val direction = when (event.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_DPAD_DOWN -> if (scroll.canScrollForward) 1 else 0
                        KeyEvent.KEYCODE_DPAD_UP -> if (scroll.canScrollBackward) -1 else 0
                        else -> 0
                    }
                    if (direction == 0) false else {
                        if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) scope.launch { scroll.animateScrollBy(100f * direction) }
                        true
                    }
                }.focusable())
    }, confirmButton = { TvAction("닫기", onClick = onDismiss) })
}

internal fun tvMediaKey(item: MediaItem) = "${item.libraryId}:${item.type}:${item.id}:${item.viewItemId}:${item.isSpoiler}"
