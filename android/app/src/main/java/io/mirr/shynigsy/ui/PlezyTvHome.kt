package io.mirr.shynigsy.ui

import android.view.KeyEvent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.mirr.shynigsy.AppState
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.RecentLibraryStatus
import io.mirr.shynigsy.isTelevision
import kotlinx.coroutines.launch

/** A poster gets focus by media identity. The artwork timer never changes that selection. */
@OptIn(ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun PlezyTvHome(
    state: AppState, appName: String, onResume: (MediaItem) -> Unit, onOpen: (MediaItem) -> Unit,
    onSelect: (MediaItem) -> Unit, onLibrary: (Library) -> Unit, onWatch: (MediaItem) -> Unit,
    retryContinue: () -> Unit, retryRecent: (Int) -> Unit, onAppearance: () -> Unit, onSearch: () -> Unit,
    artwork: @Composable (MediaItem, String?, Modifier, Boolean) -> Unit,
    remainingCount: @Composable (MediaItem) -> Int? = { null },
    showWelcome: Boolean = true,
) {
    val tv = LocalContext.current.isTelevision()
    val rows = remember(state.libraries, state.continueItems, state.recentItems, state.spoilerUnlocked) {
        plezyRows(state.libraries, state.continueItems, state.recentItems, state.spoilerUnlocked)
    }
    val continuing = rows.continuing.isNotEmpty()
    val busy = state.busy && !state.homeLoading
    val keys = remember(rows.featured) { rows.featured.map(::tvMediaKey) }
    var heroKey by rememberSaveable { mutableStateOf("") }
    var selectedKey by rememberSaveable { mutableStateOf("") }
    var selectedShelf by rememberSaveable { mutableStateOf("continue") }
    var rotate by rememberSaveable { mutableStateOf(true) }
    var visible by remember { mutableStateOf(false) }
    var actionFocused by remember { mutableStateOf(false) }
    var interaction by remember { mutableIntStateOf(0) }
    val row = rememberLazyListState()
    val scroll = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val source = rows.featured.firstOrNull { tvMediaKey(it) == heroKey } ?: rows.featured.firstOrNull()
    val details = state.continueDetails?.takeIf {
        continuing && source != null && (state.spoilerUnlocked || !it.isSpoiler) && tvMediaKey(it) == tvMediaKey(source)
    } ?: source
    val shownKey = source?.let(::tvMediaKey).orEmpty()
    val session = LocalTvHomeFocusSession.current ?: remember { TvHomeFocusSession(mutableStateOf(false)) }
    LaunchedEffect(keys) {
        if (heroKey !in keys) heroKey = keys.firstOrNull().orEmpty()
        if (keys.isEmpty()) actionFocused = false
    }
    rememberContinueBackdropRotation(keys, shownKey,
        enabled = rotate && visible && !busy && !actionFocused && !row.isScrollInProgress &&
            !scroll.isScrollInProgress && !session.drawerOpen.value,
        interactionRevision = interaction, onAdvance = { heroKey = it })

    val motion = remember { MobileContinueBackdropState() }
    if (!tv) ObserveMobileContinueShelf(row, if (continuing) keys else emptyList(), enabled = !busy,
        onBrowse = { selectedKey = it; heroKey = it; interaction++ },
        onSettled = { key -> rows.continuing.firstOrNull { tvMediaKey(it) == key }?.let(onSelect) },
        backdrop = motion)

    val shelfFocus = remember { FocusRequester() }
    val restoreShelf = selectedShelf.takeIf { name ->
        if (name == "continue") continuing
        else rows.libraries.any { "recent-${it.id}" == name && !rows.recent[it.id].isNullOrEmpty() }
    } ?: if (continuing) "continue" else rows.libraries.firstOrNull { !rows.recent[it.id].isNullOrEmpty() }
        ?.let { "recent-${it.id}" }
    var requested by remember { mutableStateOf(false) }
    var attached by remember(restoreShelf) { mutableStateOf(false) }
    fun canFocus() = shouldFocusInitialHomeShelf(tv, attached, requested, session.interacted.value, session.drawerOpen.value)
    LaunchedEffect(restoreShelf, attached, session.interacted.value, session.drawerOpen.value) {
        if (canFocus()) {
            withFrameNanos { }
            if (canFocus()) requested = runCatching { shelfFocus.requestFocus(FocusDirection.Enter) }.getOrDefault(false)
        }
    }
    fun Modifier.restore(name: String) = if (restoreShelf == name)
        focusRequester(shelfFocus).onGloballyPositioned { attached = true } else this
    val reveal = remember { object : BringIntoViewSpec {
        override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) = when {
            offset < 0f -> offset
            offset + size > containerSize -> offset + size - containerSize
            else -> 0f
        }
    } }
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
        .testTag("tv-home").onPreviewKeyEvent {
            if (it.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) session.interacted.value = true
            false
        }) {
        val compact = maxWidth < 600.dp
        val inset = if (compact) 20.dp else 36.dp
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val style = LocalCinemaStyle.current
        val cardWidth = when (style) {
            CinemaStyle.CINEMA -> maxWidth * .209f
            CinemaStyle.OTT -> maxWidth * .226f
            CinemaStyle.LOUNGE -> maxWidth * .194f
        }.coerceIn(158.dp, 282.dp)
        val posterWidth = (cardWidth * .57f).coerceAtLeast(102.dp)
        val shelfHeight = cardWidth * (9f / 16f) + 65.dp + 44.dp * scale
        // Keep the next shelf heading below the fold on a standard 16:9 TV.
        val heroHeight = (maxHeight - shelfHeight).coerceIn(80.dp + 204.dp * scale, 490.dp)
        CompositionLocalProvider(LocalBringIntoViewSpec provides reveal) {
            LazyColumn(Modifier.fillMaxSize(), state = scroll, contentPadding = PaddingValues(bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                item(key = "feature") {
                    Box(Modifier.fillMaxWidth().testTag("tv-continue-section")) {
                        CinemaHomeBackdrop(details, artwork = { item ->
                            val url = item.backdrop ?: source?.backdrop ?: item.thumbnail ?: item.poster ?: source?.poster
                            key(tvMediaKey(item), url) {
                                artwork(item, url, Modifier.fillMaxSize().testTag("cinema-hero-art-${item.libraryId}-${item.id}"), true)
                            }
                        }, heroHeight = heroHeight, wide = !compact, modifier = Modifier.matchParentSize(),
                            motion = motion.takeUnless { tv || busy }, motionItems = rows.continuing)
                        Column(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                            Column(Modifier.fillMaxWidth().height(heroHeight)
                                .onGloballyPositioned { visible = isContinueBackdropVisible(it) }.testTag("tv-continue-hero")) {
                                CinemaHomeHeader(compact, onAppearance, onSearch,
                                    Modifier.fillMaxWidth().padding(top = 16.dp).height(56.dp), appName = appName)
                                if (source != null && details != null) {
                                    Box(Modifier.fillMaxSize()) {
                                        CinemaHomeHeroContent(details, source, compact, busy, onResume,
                                            onResumeFocus = { actionFocused = it }, modifier = Modifier.fillMaxSize(),
                                            onDetails = onOpen, continuing = continuing)
                                        if (keys.size > 1 && !compact) TvRotationControl(
                                            keys.indexOf(shownKey).coerceAtLeast(0), keys.size, rotate,
                                            Modifier.align(Alignment.BottomEnd).padding(end = inset, bottom = 12.dp),
                                        ) { rotate = !rotate }
                                    }
                                } else if (showWelcome) CinemaHomeWelcome(compact, onSearch, Modifier.fillMaxSize())
                            }
                            if (continuing) PlezyTvShelf("계속 시청", rows.continuing, cardWidth, inset,
                                Modifier.testTag("home-continue-row").restore("continue"), selectedKey,
                                onSelect = { item ->
                                    selectedKey = tvMediaKey(item)
                                    heroKey = selectedKey
                                    selectedShelf = "continue"
                                    interaction++
                                    onSelect(item)
                                    if (scroll.firstVisibleItemIndex != 0 || scroll.firstVisibleItemScrollOffset != 0)
                                        scope.launch { scroll.animateScrollToItem(0) }
                                },
                                onClick = { item ->
                                    if (!tv) { selectedKey = tvMediaKey(item); heroKey = selectedKey; interaction++ }
                                    onResume(item)
                                }, onWatch, artwork, remainingCount, row = row, highlight = if (tv) "" else shownKey)
                            else if (state.continueError != null || state.continueLoading) {
                                Row(Modifier.padding(horizontal = inset), verticalAlignment = Alignment.CenterVertically) {
                                    Text(if (state.continueError != null) "이어보기를 불러오지 못했습니다" else "이어보기를 불러오는 중입니다",
                                        Modifier.weight(1f), color = MaterialTheme.colorScheme.onBackground)
                                    if (state.continueError != null) TvAction("다시 시도", onClick = retryContinue)
                                }
                            }
                        }
                    }
                }
                rows.libraries.forEach { library ->
                    val name = "recent-${library.id}"
                    val media = rows.recent[library.id].orEmpty()
                    val status = state.recentLibraryStatus[library.id]
                        ?: if (state.recentLoading) RecentLibraryStatus.LOADING else RecentLibraryStatus.ERROR
                    item(key = name) {
                        if (media.isEmpty()) HomeRecentLibraryStatus(library.title, status,
                            onRetry = { retryRecent(library.id) },
                            modifier = Modifier.testTag("home-recent-status-${library.id}"))
                        else Column {
                            PlezyTvShelf("최근 추가된 작품 · ${library.title}", media, posterWidth, inset,
                                Modifier.restore(name), selectedKey, onSelect = {
                                    selectedKey = tvMediaKey(it)
                                    selectedShelf = name
                                }, onOpen, onWatch, artwork, remainingCount, library = library,
                                onLibrary = { onLibrary(library) })
                            if (status == RecentLibraryStatus.ERROR) HomeRecentLibraryRetry(onRetry = { retryRecent(library.id) })
                        }
                    }
                }
                state.error?.let { message -> item { Text(message, Modifier.padding(horizontal = inset),
                    color = MaterialTheme.colorScheme.error) } }
            }
        }
    }
}

@Composable
private fun TvRotationControl(index: Int, count: Int, rotate: Boolean, modifier: Modifier, onToggle: () -> Unit) {
    Row(modifier.background(Color.Black.copy(.48f), CircleShape).padding(start = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        for (page in plezyPageWindow(index, count)) {
            Box(Modifier.size(if (page == index) 16.dp else 6.dp, 6.dp)
                .background(if (page == index) Color.White else Color.White.copy(.45f), CircleShape))
        }
        var focused by remember { mutableStateOf(false) }
        IconButton(onClick = onToggle, modifier = Modifier.size(46.dp).testTag("plezy-tv-rotation")
            .onFocusChanged { focused = it.isFocused }
            .background(if (focused) Color.White else Color.Transparent, CircleShape)) {
            Icon(if (rotate) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                if (rotate) "배경 자동 전환 멈춤" else "배경 자동 전환 시작",
                tint = if (focused) Color.Black else Color.White, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun PlezyTvShelf(
    title: String, items: List<MediaItem>, width: Dp, inset: Dp, modifier: Modifier, restoreKey: String,
    onSelect: (MediaItem) -> Unit, onClick: (MediaItem) -> Unit, onWatch: (MediaItem) -> Unit,
    artwork: @Composable (MediaItem, String?, Modifier, Boolean) -> Unit,
    remainingCount: @Composable (MediaItem) -> Int?,
    row: LazyListState = rememberLazyListState(), library: Library? = null, onLibrary: () -> Unit = {},
    highlight: String = "",
) {
    val wide = library == null
    val fallback = remember { FocusRequester() }
    val target = remember(items, restoreKey) { items.firstOrNull { tvMediaKey(it) == restoreKey } ?: items.first() }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.padding(horizontal = inset).then(if (library == null) Modifier else Modifier
            .testTag("plezy-tv-library-${library.id}").tvFocus().clickable(onClick = onLibrary))
            .heightIn(min = if (wide) 32.dp else 40.dp).padding(horizontal = 3.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val color = MaterialTheme.colorScheme.onBackground
            Icon(if (wide) Icons.Rounded.PlayCircle else Icons.Rounded.AutoAwesome, null,
                Modifier.size(19.dp), tint = color)
            Text(title, Modifier.weight(1f, fill = false), color = color, fontSize = 17.sp, lineHeight = 21.sp,
                fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!wide) Icon(Icons.Rounded.ChevronRight, "라이브러리 열기", Modifier.size(20.dp), tint = color)
        }
        LazyRow(modifier.focusRestorer(fallback).focusGroup(), state = row,
            contentPadding = PaddingValues(horizontal = inset, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(items, key = ::tvMediaKey) { item ->
                val url = if (!wide) item.poster ?: item.thumbnail ?: item.backdrop
                    else if (item.type == "episode") item.thumbnail ?: item.backdrop ?: item.poster
                    else item.backdrop ?: item.thumbnail ?: item.poster
                val remaining = if (item.type in setOf("show", "tv", "season")) remainingCount(item) else null
                PlezyTvCatalogCard(item, Modifier.width(width).then(
                    if (item == target) Modifier.focusRequester(fallback) else Modifier),
                    wide = wide, selected = tvMediaKey(item) == highlight, remaining = remaining,
                    onSelect = { onSelect(item) }, onClick = { onClick(item) }, onWatchOptions = { onWatch(item) }) {
                    artwork(item, url, Modifier.fillMaxSize(), false)
                }
            }
        }
    }
}
