package io.mirr.shynigsy.ui

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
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
    this.onFocusChanged { focused = it.hasFocus }
        .border(2.dp, if (focused) accent else Color.Transparent, RectangleShape)
        .background(if (focused) accent.copy(alpha = .14f) else Color.Transparent, RectangleShape)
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
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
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
    val highlighted = selected || focused
    val accent = MaterialTheme.colorScheme.primary
    val foreground = cinemaReadableColor(if (highlighted) accent else MaterialTheme.colorScheme.onSurfaceVariant,
        MaterialTheme.colorScheme.background)
    Surface(modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
        .semantics { this.selected = selected }
        .onFocusChanged { focused = it.isFocused }
        .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        shape = RectangleShape,
        color = Color.Transparent) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.width(2.dp).height(if (focused) 24.dp else 18.dp)
                .background(if (highlighted) accent else Color.Transparent))
            Icon(icon, null, Modifier.size(24.dp), tint = foreground)
            Text(label, modifier = Modifier.weight(1f), color = foreground, style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (focused) FontWeight.Bold else FontWeight.Normal,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun TvHome(state: AppState, model: AppViewModel, onWatchOptions: (MediaItem) -> Unit,
    onAppearance: () -> Unit = {}, onSearch: () -> Unit = {}) {
    CinemaHome(state, "SHYNIFLEX", model::playContinue, model::openItem, model::selectContinueItem,
        model::refresh, model::retryRecentLibrary, onAppearance, onSearch,
        backdrop = { CinemaBackdropArtwork(it, model) },
        card = { item, modifier, selected, onSelect, onClick ->
            TvMediaCard(item, model, modifier, cinematic = true, selected = selected,
                onSelect = onSelect, onClick = onClick, onWatchOptions = { onWatchOptions(item) })
        })
}

internal typealias CinemaShelfCard = @Composable (MediaItem, Modifier, Boolean, () -> Unit, () -> Unit) -> Unit

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun CinemaHome(state: AppState, appName: String, onResume: (MediaItem) -> Unit,
    onOpen: (MediaItem) -> Unit, onSelectContinue: (MediaItem) -> Unit, retryContinue: () -> Unit,
    retryRecent: (Int) -> Unit, onAppearance: () -> Unit, onSearch: () -> Unit,
    backdrop: @Composable (MediaItem) -> Unit, card: CinemaShelfCard) {
    val modelIsTelevision = LocalContext.current.isTelevision()
    val controlsBusy = state.busy && !state.homeLoading
    val style = LocalCinemaStyle.current
    val continuing = remember(state.continueItems, state.spoilerUnlocked) {
        state.continueItems.filter { state.spoilerUnlocked || !it.isSpoiler }
    }
    val recent = remember(state.recentItems, state.spoilerUnlocked) {
        state.recentItems.filter { state.spoilerUnlocked || !it.isSpoiler }
    }
    val libraries = remember(state.libraries, state.spoilerUnlocked) {
        state.libraries.filter { state.spoilerUnlocked || !it.isSpoiler }
    }
    val recentByLibrary = remember(recent) { recent.groupBy { it.libraryId } }
    var selectedKey by rememberSaveable { mutableStateOf("") }
    var selectedShelf by rememberSaveable { mutableStateOf("continue") }
    // Background rotation owns a separate key; it never changes the focused card or its restore target.
    var heroKey by rememberSaveable { mutableStateOf("") }
    val continueKeys = continuing.map(::tvMediaKey)
    val continueRow = rememberLazyListState()
    val mobileBackdrop = remember { MobileContinueBackdropState() }
    var heroVisible by remember { mutableStateOf(false) }
    var heroResumeFocused by remember { mutableStateOf(false) }
    var touchingContinue by remember { mutableStateOf(false) }
    var interactionRevision by remember { mutableIntStateOf(0) }
    val continueInteraction = remember { MutableInteractionSource() }
    val hoveringContinue by continueInteraction.collectIsHoveredAsState()
    val heroItem = continuing.firstOrNull { tvMediaKey(it) == heroKey } ?: continuing.firstOrNull()
    val hero = state.continueDetails?.takeIf { heroItem != null && tvMediaKey(it) == tvMediaKey(heroItem) } ?: heroItem
    fun selectMobilePoster(key: String) {
        if (continuing.none { tvMediaKey(it) == key }) return
        selectedKey = key
        heroKey = key
        selectedShelf = "continue"
        interactionRevision++
    }
    ObserveMobileContinueShelf(continueRow, continueKeys, enabled = !modelIsTelevision && !controlsBusy,
        onBrowse = ::selectMobilePoster,
        onSettled = { key -> continuing.firstOrNull { tvMediaKey(it) == key }?.let(onSelectContinue) },
        backdrop = mobileBackdrop)
    LaunchedEffect(continueKeys) {
        if (heroKey !in continueKeys) heroKey = continueKeys.firstOrNull().orEmpty()
        if (continueKeys.isEmpty()) heroResumeFocused = false
    }
    rememberContinueBackdropRotation(keys = continueKeys, selectedKey = heroItem?.let(::tvMediaKey).orEmpty(),
        enabled = heroVisible && !controlsBusy && !hoveringContinue && !touchingContinue && !heroResumeFocused &&
            !continueRow.isScrollInProgress,
        interactionRevision = interactionRevision,
        onAdvance = { heroKey = it })
    val shelfFocus = remember { FocusRequester() }
    val restoreShelf = selectedShelf.takeIf { key ->
        if (key == "continue") continuing.isNotEmpty()
        else libraries.any { "recent-${it.id}" == key && recentByLibrary[it.id].orEmpty().isNotEmpty() }
    } ?: if (continuing.isNotEmpty()) "continue" else libraries.firstOrNull { recentByLibrary[it.id].orEmpty().isNotEmpty() }
        ?.let { "recent-${it.id}" }
    val fallbackFocusSession = remember { TvHomeFocusSession(mutableStateOf(false)) }
    val focusSession = LocalTvHomeFocusSession.current ?: fallbackFocusSession
    var focusRequested by remember { mutableStateOf(false) }
    var shelfAttached by remember(restoreShelf) { mutableStateOf(false) }
    LaunchedEffect(restoreShelf, shelfAttached, focusSession.interacted.value, focusSession.drawerOpen.value) {
        if (shouldFocusInitialHomeShelf(modelIsTelevision, shelfAttached, focusRequested,
                focusSession.interacted.value, focusSession.drawerOpen.value)) {
            withFrameNanos { }
            // A key press or drawer opening while awaiting a frame wins over the late response.
            if (shouldFocusInitialHomeShelf(modelIsTelevision, shelfAttached, focusRequested,
                    focusSession.interacted.value, focusSession.drawerOpen.value)) {
                if (runCatching { shelfFocus.requestFocus(FocusDirection.Enter) }.getOrDefault(false)) focusRequested = true
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).testTag("tv-home")
        .onPreviewKeyEvent { event ->
            if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) focusSession.interacted.value = true
            false
        }) {
        val compact = maxWidth < 600.dp
        val homeCardWidth = when (style) {
            CinemaStyle.CINEMA -> if (compact) ((maxWidth - 60.dp) / 2.6f).coerceIn(108.dp, 148.dp)
                else (maxWidth * .14f).coerceIn(118.dp, 142.dp)
            CinemaStyle.OTT -> if (compact) ((maxWidth - 60.dp) / 2.3f).coerceIn(120.dp, 164.dp)
                else (maxWidth * .16f).coerceIn(134.dp, 160.dp)
            CinemaStyle.LOUNGE -> if (compact) ((maxWidth - 72.dp) / 2.5f).coerceIn(110.dp, 150.dp)
                else (maxWidth * .135f).coerceIn(116.dp, 140.dp)
        }
        val shelfHeight = homeCardWidth * 1.5f + 88.dp
        val headerHeight = 56.dp
        val baseHeroHeight = when (style) {
            CinemaStyle.CINEMA -> if (compact) (maxHeight * .50f).coerceIn(310.dp, 392.dp)
                else (maxHeight - shelfHeight).coerceIn(260.dp, 390.dp)
            CinemaStyle.OTT -> if (compact) (maxHeight * .55f).coerceIn(334.dp, 424.dp)
                else (maxHeight - shelfHeight + 24.dp).coerceIn(284.dp, 420.dp)
            CinemaStyle.LOUNGE -> if (compact) (maxHeight * .56f).coerceIn(348.dp, 432.dp)
                else (maxHeight - shelfHeight + 16.dp).coerceIn(292.dp, 416.dp)
        }
        val heroHeight = baseHeroHeight + 180.dp * (LocalDensity.current.fontScale - 1f).coerceAtLeast(0f)
        val scroll = rememberLazyListState()
        val homeScope = rememberCoroutineScope()
        // TV's default focus pivot scrolls an already visible poster upward and clips its hero.
        val reveal = remember { object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = when {
                offset < 0f -> offset
                offset + size > containerSize -> offset + size - containerSize
                else -> 0f
            }
        } }
        CompositionLocalProvider(LocalBringIntoViewSpec provides reveal) {
        LazyColumn(Modifier.fillMaxSize(), state = scroll, contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(if (style == CinemaStyle.LOUNGE) 32.dp else if (style == CinemaStyle.OTT) 24.dp else 20.dp)) {
            item(key = "continue") {
                // The backdrop belongs only to this section; other shelves keep a plain background.
                Box(Modifier.fillMaxWidth().testTag("tv-continue-section").hoverable(continueInteraction)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            touchingContinue = true
                            try {
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                } while (event.changes.any { it.pressed })
                            }
                            finally { touchingContinue = false; interactionRevision++ }
                        }
                    }) {
                    CinemaHomeBackdrop(hero, backdrop, heroHeight, wide = !compact, modifier = Modifier.matchParentSize(),
                        motion = mobileBackdrop.takeUnless { modelIsTelevision || controlsBusy }, motionItems = continuing)
                    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                        Column(Modifier.fillMaxWidth().height(heroHeight)
                            .onGloballyPositioned { heroVisible = isContinueBackdropVisible(it) }
                            .testTag("tv-continue-hero")) {
                            CinemaHomeHeader(compact, onAppearance, onSearch,
                                Modifier.fillMaxWidth().height(headerHeight), appName = appName)
                            if (hero != null && heroItem != null) {
                                CinemaHomeHeroContent(hero = hero, source = heroItem, compact = compact,
                                    busy = controlsBusy, onResume = onResume,
                                    onResumeFocus = { heroResumeFocused = it }, modifier = Modifier.fillMaxSize(),
                                    onDetails = onOpen)
                            } else CinemaHomeWelcome(compact, onSearch, Modifier.fillMaxSize())
                        }
                        if (continuing.isNotEmpty()) TvShelf("계속 시청", continuing, card,
                            state = continueRow,
                            modifier = Modifier.testTag("home-continue-row").then(
                                if (restoreShelf == "continue") Modifier.focusRequester(shelfFocus)
                                    .onGloballyPositioned { shelfAttached = true } else Modifier),
                            titleColor = cinemaHeroForeground,
                            cinematic = true, cardWidth = homeCardWidth,
                            highlightKey = if (!modelIsTelevision) heroItem?.let(::tvMediaKey).orEmpty() else "",
                            restoreKey = selectedKey, onSelect = {
                                selectedKey = tvMediaKey(it); heroKey = tvMediaKey(it); interactionRevision++
                                selectedShelf = "continue"; onSelectContinue(it)
                                if (scroll.firstVisibleItemIndex != 0 || scroll.firstVisibleItemScrollOffset != 0) {
                                    homeScope.launch { scroll.animateScrollToItem(0) }
                                }
                            }, onClick = {
                                if (!modelIsTelevision) selectMobilePoster(tvMediaKey(it))
                                onResume(it)
                            })
                        else Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                            .padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("계속 시청", style = MaterialTheme.typography.titleMedium)
                            Text(when {
                                state.continueLoading -> "이어보기를 불러오는 중입니다"
                                state.continueError != null -> "이어보기를 불러오지 못했습니다"
                                else -> "이어볼 영상이 없습니다"
                            })
                            if (state.continueError != null) TvAction("다시 시도", onClick = retryContinue)
                        }
                    }
                }
            }
            libraries.forEach { library ->
                val media = recentByLibrary[library.id].orEmpty()
                val status = state.recentLibraryStatus[library.id]
                    ?: if (state.recentLoading) RecentLibraryStatus.LOADING else RecentLibraryStatus.ERROR
                item(key = "recent-${library.id}") {
                    if (media.isEmpty()) HomeRecentLibraryStatus(library.title, status,
                        onRetry = { retryRecent(library.id) },
                        modifier = Modifier.testTag("home-recent-status-${library.id}"))
                    else Column {
                        TvShelf("최근 추가된 작품 · ${library.title}", media, card,
                            modifier = if (restoreShelf == "recent-${library.id}") Modifier.focusRequester(shelfFocus)
                                .onGloballyPositioned { shelfAttached = true } else Modifier,
                            restoreKey = selectedKey,
                            cinematic = true, cardWidth = homeCardWidth,
                            onSelect = { selectedKey = tvMediaKey(it); selectedShelf = "recent-${library.id}" }, onClick = onOpen)
                        if (status == RecentLibraryStatus.ERROR) HomeRecentLibraryRetry(
                            onRetry = { retryRecent(library.id) })
                    }
                }
            }
            state.error?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
        }
        }
    }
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
private fun TvShelf(title: String, media: List<MediaItem>, card: CinemaShelfCard, modifier: Modifier = Modifier,
    onSelect: (MediaItem) -> Unit, onClick: (MediaItem) -> Unit, wide: Boolean = false, restoreKey: String = "",
    titleColor: Color = MaterialTheme.colorScheme.onSurface, cinematic: Boolean = false, cardWidth: Dp? = null,
    state: LazyListState = rememberLazyListState(), highlightKey: String = "") {
    val style = LocalCinemaStyle.current
    val sidePadding = if (cinematic && style == CinemaStyle.LOUNGE) 32.dp else 24.dp
    val fallback = remember { FocusRequester() }
    val hasRestoreKey = remember(media, restoreKey) { media.any { tvMediaKey(it) == restoreKey } }
    Column(verticalArrangement = Arrangement.spacedBy(if (cinematic && style == CinemaStyle.LOUNGE) 14.dp else if (cinematic) 10.dp else 4.dp)) {
        Text(title, Modifier.padding(horizontal = sidePadding), color = titleColor,
            style = MaterialTheme.typography.titleMedium,
            fontFamily = if (cinematic && style == CinemaStyle.LOUNGE) FontFamily.Serif else FontFamily.SansSerif,
            fontWeight = if (cinematic && style == CinemaStyle.LOUNGE) FontWeight.Medium else FontWeight.Bold)
        LazyRow(modifier.focusRestorer(fallback).focusGroup(), state = state,
            contentPadding = PaddingValues(horizontal = sidePadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(if (cinematic && style == CinemaStyle.LOUNGE) 18.dp else if (cinematic) 12.dp else 6.dp)) {
            items(media, key = ::tvMediaKey) { item ->
                card(item, Modifier.width(cardWidth ?: if (wide) 200.dp else 114.dp)
                    .then(if (tvMediaKey(item) == restoreKey || (!hasRestoreKey && item == media.first())) Modifier.focusRequester(fallback) else Modifier),
                    tvMediaKey(item) == highlightKey, { onSelect(item) }, { onClick(item) })
            }
        }
    }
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
