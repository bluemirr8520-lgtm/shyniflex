package io.mirr.shynigsy.plex

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.mirr.shynigsy.data.*
import io.mirr.shynigsy.isTelevision
import io.mirr.shynigsy.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class BrowserMenu { LIBRARIES, MORE, APPEARANCE, ORDER, ACCOUNT, STUDY, COLLECTIONS }

internal fun showPlexConnectionForm(television: Boolean, restoringSession: Boolean, switchingServer: Boolean) =
    !television || !restoringSession || switchingServer

@Composable
internal fun PlexBrowser(appName: String, model: PlexBrowseModel, play: (MediaItem, Boolean) -> Unit, onUpdate: () -> Unit) {
    val config = LocalConfiguration.current
    val smallestWidth = config.smallestScreenWidthDp.takeIf { it > 0 } ?: minOf(config.screenWidthDp, config.screenHeightDp)
    val television = LocalContext.current.isTelevision()
    val tablet = !television && smallestWidth >= 600
    if (model.page == PlexPage.Login) {
        Surface(Modifier.fillMaxSize()) {
            // A transient, focusable address field can open the TV keyboard on launch.
            if (showPlexConnectionForm(television, model.restoringSession, model.switchingServer)) {
                ConnectionScreen(appName, model, onUpdate, tablet)
            } else Box(Modifier.fillMaxSize().testTag("plex-restoring-session"), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
        return
    }
    key(model.artworkSession) { PlexSessionBrowser(appName, model, play, onUpdate, tablet) }
}

@Composable
internal fun PlexTabletUpdateButton(onUpdate: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(onClick = onUpdate, modifier = modifier.heightIn(min = 48.dp).testTag("plex-tablet-update"),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
        CinemaIcon(CinemaGlyph.Update, null, Modifier.size(20.dp))
        Spacer(Modifier.width(6.dp))
        Text("업데이트 확인")
    }
}

@Composable
private fun PlexSessionBrowser(appName: String, model: PlexBrowseModel, play: (MediaItem, Boolean) -> Unit,
    onUpdate: () -> Unit, tablet: Boolean) {
    val page = model.page
    val context = LocalContext.current
    val television = context.isTelevision()
    val appearance = LocalCinemaAppearance.current
    var menu by rememberSaveable { mutableStateOf<BrowserMenu?>(null) }
    var watchItem by remember { mutableStateOf<MediaItem?>(null) }
    val collectionStore = remember(context) { WatchedCollectionStore(context) }
    var collectionSettings by remember(collectionStore) { mutableStateOf(collectionStore.read()) }
    var collectionSaving by remember { mutableStateOf(false) }
    var collectionError by remember { mutableStateOf<String?>(null) }
    val collectionSaveScope = rememberCoroutineScope()
    val openCollections: () -> Unit = {
        collectionSettings = collectionStore.read()
        collectionError = null
        menu = BrowserMenu.COLLECTIONS
    }
    val orders = remember(context) { LibraryOrderStore(context) }
    val scope = model.libraryOrderScope
    var orderRevision by remember(scope) { mutableIntStateOf(0) }
    val order = remember(scope, orderRevision) { orders.read(scope) }
    val libraries = remember(model.libraries, order) { applyLibraryOrder(model.libraries, order) }
    val orderAction: (() -> Unit)? = if (scope != null) ({ menu = BrowserMenu.ORDER }) else null
    val libraryId = when (page) {
        is PlexPage.Shelf -> page.library.id
        is PlexPage.Detail -> page.item.libraryId
        else -> null
    }
    val home = page is PlexPage.Home
    val mobileDetail = !television && page is PlexPage.Detail
    val search = page is PlexPage.Search
    val title = when (page) {
        is PlexPage.Detail -> page.item.title
        is PlexPage.Shelf -> page.library.title
        is PlexPage.Search -> "검색"
        else -> appName
    }
    val screenKey = when (page) {
        is PlexPage.Detail -> "detail-${page.item.libraryId}-${page.item.id}"
        is PlexPage.Shelf -> "library-${page.library.id}"
        is PlexPage.Search -> "search"
        else -> "home"
    }
    BackHandler(enabled = !home && menu == null && watchItem == null) { model.back() }
    val screens = rememberSaveableStateHolder()
    Scaffold(
        contentWindowInsets = if (mobileDetail || (!television && home)) WindowInsets(0, 0, 0, 0)
            else WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
        topBar = {
            if (!home && !mobileDetail && !television) {
                PlezyBrowseHeader(title, model::back, if (search) null else ({ menu = BrowserMenu.LIBRARIES }), model::reload)
            } else if (!home && !mobileDetail) {
                Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 28.dp, end = 36.dp, top = 16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = model::back, modifier = Modifier.tvOnlyFocus()) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "뒤로")
                    }
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (television && page is PlexPage.Shelf) LibraryHomeButton(model::goHome)
                }
            }
        },
        bottomBar = {
            if (!television && (!mobileDetail || tablet)) {
                Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
                    verticalAlignment = Alignment.CenterVertically) {
                    CinemaHomeBottomNavigation(
                        homeSelected = home && menu == null, searchSelected = search && menu == null,
                        librarySelected = menu == BrowserMenu.LIBRARIES || (page is PlexPage.Shelf && menu == null),
                        onHome = model::goHome, onSearch = { if (!search) model.openSearch() },
                        onLibraries = { menu = BrowserMenu.LIBRARIES }, onMore = { menu = BrowserMenu.MORE },
                        moreSelected = menu == BrowserMenu.MORE, modifier = Modifier.weight(1f),
                    )
                    if (tablet) PlexTabletUpdateButton(onUpdate, Modifier.padding(end = 12.dp))
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            val content: @Composable () -> Unit = {
                screens.SaveableStateProvider(screenKey) {
                    when (page) {
                        is PlexPage.Home -> if (television) PlexCinemaHome(appName, page, model, libraries, play,
                            onAppearance = { menu = BrowserMenu.APPEARANCE }, onWatch = { watchItem = it })
                        else PlezyHome(
                            state = io.mirr.shynigsy.AppState(libraries = libraries, continueItems = page.ongoing,
                                recentItems = page.recent, busy = model.busy, error = model.error,
                                continueLoading = page.continueLoading, continueError = page.continueError,
                                recentLibraryStatus = page.recentLibraryStatus),
                            onResume = { play(it, false) }, onOpen = model::openItem,
                            onSelect = model::selectContinueItem, onLibrary = model::openLibrary,
                            onWatch = { watchItem = it }, refresh = model::reload, retryContinue = model::retryContinue,
                            retryRecent = { id -> libraries.firstOrNull { it.id == id }?.let(model::retryRecentLibrary) },
                            onAppearance = { menu = BrowserMenu.APPEARANCE }, onMore = { menu = BrowserMenu.MORE },
                            artwork = { _, url, modifier, hero ->
                                PlexArtwork(url, model, modifier, backdrop = hero, alignment = Alignment.Center)
                            })
                        is PlexPage.Shelf -> if (television) PlexCatalog(page, model, play) { watchItem = it }
                            else PlezyPlexLibrary(page, model, play) { watchItem = it }
                        is PlexPage.Search -> GlobalSearchContent(page.query, page.items, libraries,
                            model.busy, model.error, page.failedLibraryCount, false, model::search, model::openItem, { watchItem = it },
                            artwork = { item, modifier -> PlexMediaArtwork(item, model, modifier) },
                            searchHydrating = model.busy && page.items.isNotEmpty(),
                            allowUnscopedResults = true, searchLabel = "제목·인물 이름 검색",
                            searchPrompt = "제목이나 배우·감독 이름을 입력해 검색하세요")
                        is PlexPage.Detail -> PlexDetails(page, model, play) { watchItem = it }
                        PlexPage.Login -> Unit
                    }
                }
            }
            if (television) TvSidebarDrawer(screenKey = screenKey, sidebar = { close ->
                TvSidebar(onLibraries = { close(); menu = BrowserMenu.LIBRARIES },
                    onRefresh = { close(); model.reload() }, onLogout = { close(); menu = BrowserMenu.ACCOUNT },
                    libraries = libraries, selectedLibraryId = libraryId, homeSelected = home,
                    onHome = { close(); model.goHome() }, onLibrary = { close(); model.openLibrary(it) },
                    onUpdate = { close(); onUpdate() }, onSearch = { close(); if (!search) model.openSearch() }, searchSelected = search,
                    onAppearance = { close(); menu = BrowserMenu.APPEARANCE },
                    onLibraryOrder = orderAction?.let { action -> { close(); action() } }, appName = appName,
                    onServerConnection = { close(); model.switchServer() },
                    onWatchedCollections = { close(); openCollections() })
            }, content = content)
            else MobilePullToRefresh(screenKey, model.busy, model::reload, content)
        }
    }
    when (menu) {
        BrowserMenu.LIBRARIES -> LibraryPicker(libraries, libraryId, model.busy, { menu = null },
            { menu = null; model.openLibrary(it) }, false, false, false, null, {}, {}, onLibraryOrder = orderAction,
            showSpoilerControl = false)
        BrowserMenu.MORE -> MobileMoreMenu(false, { menu = null }, model::reload, { menu = BrowserMenu.APPEARANCE },
            onLibraryOrder = orderAction, onUpdate = onUpdate, onTvQrScan = null,
            onLogout = { menu = BrowserMenu.ACCOUNT }, onSpoilerAccess = null, onServerConnection = model::switchServer,
            onLanguageStudy = { menu = BrowserMenu.STUDY }, onWatchedCollections = openCollections)
        BrowserMenu.STUDY -> LanguageStudyPreferencesDialog(onDismiss = { menu = null })
        BrowserMenu.COLLECTIONS -> CollectionSettingsDialog(collectionSettings, collectionSaving,
            onSave = { settings ->
                if (!collectionSaving) {
                    collectionSaving = true
                    collectionError = null
                    collectionSaveScope.launch {
                        try {
                            collectionSettings = withContext(Dispatchers.IO) { collectionStore.save(settings) }
                            menu = null
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            collectionError = "컬렉션 이름 설정을 저장하지 못했습니다. 다시 시도해 주세요."
                        } finally { collectionSaving = false }
                    }
                }
            }, onDismiss = { if (!collectionSaving) menu = null }, error = collectionError)
        BrowserMenu.APPEARANCE -> CinemaAppearanceSettings(appearance.backgroundArgb, { menu = null },
            { appearance.save(it); menu = null })
        BrowserMenu.ORDER -> if (scope != null) LibraryOrderDialog(libraries, false, order.isNotEmpty(),
            onMove = { id, direction ->
                orders.save(scope, moveVisibleLibraryOrder(order, libraries.map { it.id }, id, direction))
                orderRevision++
            }, onReset = { orders.reset(scope); orderRevision++ }, onDismiss = { menu = null })
        BrowserMenu.ACCOUNT -> AlertDialog(onDismissRequest = { menu = null }, title = { Text("Plex 계정") },
            text = { Text(model.savedServer) },
            confirmButton = { TextButton(onClick = { menu = null; model.disconnect() }) { Text("로그아웃") } },
            dismissButton = { TextButton(onClick = { menu = null }) { Text("닫기") } })
        null -> Unit
    }
    watchItem?.let { item ->
        WatchedOptionsDialog(item, { watchItem = null }) { watched ->
            watchItem = null
            model.setWatched(item, watched)
        }
    }
}
