package io.mirr.shynigsy.plex

import android.app.Application
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.ActorWorks
import io.mirr.shynigsy.data.CastMember
import io.mirr.shynigsy.data.actorLibraryWorks
import io.mirr.shynigsy.data.LibraryContentType
import io.mirr.shynigsy.data.LibrarySort
import io.mirr.shynigsy.data.LibraryWatchFilter
import io.mirr.shynigsy.data.LibraryTitleIndexEntry
import io.mirr.shynigsy.data.LibraryTitleIndexState
import io.mirr.shynigsy.data.MediaFileInfo
import io.mirr.shynigsy.data.MediaVersion
import io.mirr.shynigsy.data.MediaWatchState
import io.mirr.shynigsy.data.RecentLibraryStatus
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.currentPlaybackNetwork
import io.mirr.shynigsy.data.PlexClient
import io.mirr.shynigsy.data.PlexInteractiveRequest
import io.mirr.shynigsy.data.PlexCollectionOwnership
import io.mirr.shynigsy.data.PlexCollectionUpdates
import io.mirr.shynigsy.data.SessionStore
import io.mirr.shynigsy.player.PlaybackCompletionSignals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID

internal sealed interface PlexPage {
    data object Login : PlexPage
    data class Home(val libraries: List<Library>, val ongoing: List<MediaItem> = emptyList(),
        val recent: List<MediaItem> = emptyList(), val recentLibraryStatus: Map<Int, RecentLibraryStatus> = emptyMap(),
        val continueLoading: Boolean = false, val continueError: String? = null) : PlexPage
    data class Shelf(val library: Library, val items: List<MediaItem> = emptyList(),
        val nextOffset: Int = 0, val hasMore: Boolean = false, val total: Int = 0,
        val contentType: LibraryContentType = LibraryContentType.defaultFor(library),
        val sort: LibrarySort = LibrarySort.defaultFor(contentType), val watchFilter: LibraryWatchFilter = LibraryWatchFilter.ALL,
        val query: String = "", val needsRefresh: Boolean = false, val personSearchIncomplete: Boolean = false,
        val startOffset: Int = 0, val indexJumpRevision: Int = 0) : PlexPage
    data class Search(val query: String = "", val items: List<MediaItem> = emptyList(),
        val finished: Boolean = false, val failedLibraryCount: Int = 0) : PlexPage
    data class Detail(val item: MediaItem, val children: List<MediaItem> = emptyList(),
        val seasons: List<MediaItem> = emptyList(), val selectedSeasonId: Int? = null,
        val versions: List<MediaVersion> = emptyList(), val selectedPartId: Int? = null,
        val cast: List<CastMember> = emptyList(), val files: List<MediaFileInfo> = emptyList(),
        val childrenLoading: Boolean = false) : PlexPage
}

internal class PlexBrowseModel(application: Application) : AndroidViewModel(application) {
    private val sessions = SessionStore(application)
    private val accountStore = PlexAccountStore(application)
    private val settings = application.getSharedPreferences("gsy_settings", Application.MODE_PRIVATE)
    val deviceId: String = settings.getString("device_id", null) ?: UUID.randomUUID().toString().also {
        settings.edit().putString("device_id", it).apply()
    }
    var page: PlexPage by mutableStateOf(PlexPage.Login)
        private set
    var restoringSession by mutableStateOf(true)
        private set
    var busy by mutableStateOf(true)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var savedServer by mutableStateOf("")
        private set
    var switchingServer by mutableStateOf(false)
        private set
    var searchText by mutableStateOf("")
    var libraryIndex: LibraryTitleIndexState? by mutableStateOf(null)
        private set
    private var libraryIndexRequest: Job? = null
    private var libraryIndexGeneration = 0L
    private var libraryIndexSource: PlexPage.Shelf? = null
    private var libraryIndexClient: PlexClient? = null
    // A new artwork cache namespace also isolates different Plex users on the same server.
    var artworkSession by mutableStateOf("")
        private set
    private val history = mutableListOf<PlexPage>()
    private var client: PlexClient? = null
    private var request: Job? = null
    private var requestRevision = 0L
    private var interruptibleShelfRead = false
    private var ongoingRequest: Job? = null
    private var heroRequest: Job? = null
    private var selectedHeroId: Int? = null
    private var recentRequest: Job? = null
    private var recentGeneration = 0L
    private var home: PlexPage.Home? by mutableStateOf(null)
    val libraries: List<Library> get() = home?.libraries.orEmpty()
    fun libraryContinue(libraryId: Int): List<MediaItem> = plexLibraryContinue(home?.ongoing.orEmpty(), libraryId)
    var libraryOrderScope: String? by mutableStateOf(null)
        private set
    private var launchedItem: MediaItem? = null
    private var playbackRefresh: Job? = null
    private var foregroundRequest: Job? = null
    private val ongoingSync = PlexSyncWindow(15_000)
    private val catalogSync = PlexSyncWindow(60_000)
    private val syncLimit = Semaphore(2)

    init {
        reconnect()
        viewModelScope.launch {
            PlaybackCompletionSignals.changes.collect {
                discardPlaybackHint()
                ongoingSync.invalidate()
                catalogSync.invalidate()
            }
        }
    }

    fun reconnect() = runRequest {
        try {
            val saved = withContext(Dispatchers.IO) { sessions.loadLast() } ?: return@runRequest
            savedServer = saved.server
            val active = PlexClient(saved.server, saved.token, deviceId)
            val libraries = withTimeoutOrNull(5_000) { active.libraries() }
                ?: throw java.io.IOException("이전 서버 주소가 응답하지 않습니다. 연결할 수 있는 주소를 확인해 주세요.")
            finishSession(active, libraries, saved.token, save = false)
        } finally {
            // Only the first automatic restore precedes the user's connection form.
            restoringSession = false
        }
    }

    fun connect(server: String, token: String) = runRequest {
        openSession(server.trim(), token.trim(), save = true)
    }

    fun connect(server: PlexServerResource, preferred: String) = runRequest {
        val (active, libraries) = server.connectFirstAvailable(preferred) { url ->
            val candidate = PlexClient(url, server.token, deviceId)
            candidate to candidate.libraries()
        }
        finishSession(active, libraries, server.token, save = true, machineId = server.id, owned = server.owned)
    }

    private suspend fun openSession(server: String, token: String, save: Boolean) {
        val client = PlexClient(server, token, deviceId)
        finishSession(client, client.libraries(), token, save)
    }

    private suspend fun finishSession(active: PlexClient, libraries: List<Library>, token: String,
                                     save: Boolean, machineId: String? = null, owned: Boolean? = null) {
        val switching = switchingServer
        if (save) PlexCollectionUpdates.invalidateAccount()
        if (save) withContext(Dispatchers.IO) {
            sessions.save(active.server, token, "Plex")
            PlexCollectionOwnership(getApplication()).save(active.server, token, owned)
            when {
                machineId != null -> accountStore.rememberServer(machineId)
                switching -> accountStore.rememberServer("")
                else -> accountStore.clear()
            }
            if (savedServer.isNotBlank() && savedServer != active.server) sessions.clear(savedServer)
        }
        switchingServer = false
        stopVisibleSync()
        ongoingRequest?.cancel()
        recentRequest?.cancel()
        ongoingSync.reset()
        catalogSync.reset()
        savedServer = active.server
        discardPlaybackHint()
        client = active
        artworkSession = UUID.randomUUID().toString()
        history.clear()
        showHome(active, libraries)
    }

    fun switchServer() {
        if (home == null || busy) return
        discardPlaybackHint()
        dismissLibraryIndex()
        stopVisibleSync()
        error = null
        switchingServer = true
        page = PlexPage.Login
    }

    fun cancelSwitch() {
        if (!switchingServer || busy) return
        switchingServer = false
        goHome()
    }

    fun disconnect() {
        PlexCollectionUpdates.invalidateAccount()
        dismissLibraryIndex()
        stopVisibleSync()
        cancelRequest()
        ongoingRequest?.cancel()
        recentRequest?.cancel()
        playbackRefresh?.cancel()
        discardPlaybackHint()
        home = null
        client = null
        artworkSession = ""
        history.clear()
        val previous = savedServer
        savedServer = ""
        switchingServer = false
        page = PlexPage.Login
        runRequest { withContext(Dispatchers.IO) {
            if (previous.isNotBlank()) sessions.clear(previous)
            accountStore.clear()
        } }
    }

    fun headersFor(url: String) = client?.headersFor(url).orEmpty()

    suspend fun actorWorks(actor: CastMember, interactive: Boolean = false): ActorWorks {
        val active = client ?: return ActorWorks(emptyList())
        val scope = libraries
        return if (interactive) withContext(PlexInteractiveRequest) { active.actorLibraryWorks(actor, scope) }
            else active.actorLibraryWorks(actor, scope)
    }

    private fun showHome(active: PlexClient, libraries: List<Library>) {
        dismissLibraryIndex()
        libraryOrderScope = PlaybackCompletionSignals.scope(active.server, active.headers.getValue("X-Plex-Token"))
        launchedItem = null
        playbackRefresh?.cancel()
        val initial = PlexPage.Home(libraries)
        home = initial
        page = initial
        catalogSync.finish(SystemClock.elapsedRealtime(), success = true)
        refreshOngoing()
        refreshRecent(active, libraries)
    }

    private fun updateHome(transform: (PlexPage.Home) -> PlexPage.Home) {
        val current = home ?: return
        val latest = transform(current)
        home = latest
        if (page is PlexPage.Home) page = latest
        history.indices.filter { history[it] is PlexPage.Home }.forEach { history[it] = latest }
    }

    fun goHome() {
        val current = home ?: return
        discardPlaybackHint()
        dismissLibraryIndex()
        stopVisibleSync()
        cancelRequest()
        history.clear()
        page = current
        busy = false
        error = null
    }

    fun openLibrary(library: Library) {
        goHome()
        history.add(page)
        page = PlexPage.Shelf(library)
        reload()
    }

    fun openItem(item: MediaItem) {
        history.add(page)
        page = PlexPage.Detail(item)
        reload()
    }

    fun openSearch() {
        if (page is PlexPage.Search || page == PlexPage.Login) return
        goHome()
        history.add(page)
        busy = false
        error = null
        searchText = ""
        page = PlexPage.Search()
    }

    fun search(text: String) {
        val active = client ?: return
        val query = text.trim().takeIf { it.isNotEmpty() } ?: return
        page = PlexPage.Search(query)
        runRequest {
            val result = active.searchWithStatus(query, libraries) { initial ->
                currentCoroutineContext().ensureActive()
                if (active === client && (page as? PlexPage.Search)?.query == query)
                    page = PlexPage.Search(query, initial)
            }
            currentCoroutineContext().ensureActive()
            if (active === client && (page as? PlexPage.Search)?.query == query)
                page = PlexPage.Search(query, result.items, finished = true, failedLibraryCount = result.failedLibraryCount)
        }
    }

    fun back() {
        if (history.isEmpty()) return
        discardPlaybackHint()
        dismissLibraryIndex()
        stopVisibleSync()
        cancelRequest()
        busy = false
        error = null
        page = history.removeAt(history.lastIndex)
        prepareLibraryIndex()
        if ((page as? PlexPage.Shelf)?.needsRefresh == true) reload()
        else if ((page as? PlexPage.Detail)?.childrenLoading == true) reload()
    }

    fun playerReturned(returned: MediaItem?) {
        discardPlaybackHint()
        val active = client ?: return
        val launched = launchedItem ?: (page as? PlexPage.Detail)?.item?.takeIf { it.playable } ?: return
        launchedItem = null
        val last = returned?.takeIf { it.playable && it.id > 0 && it.libraryId == launched.libraryId } ?: launched
        val affectedSeasons = mutableListOf<MediaItem>()
        fun PlexPage.followSeason(): PlexPage {
            if (this !is PlexPage.Detail) return this
            if (item.type == "season") affectedSeasons.add(item)
            if (item.type != "show" || item.id != last.showId) return this
            val selected = seasons.firstOrNull { it.id == selectedSeasonId }
            val target = seasons.firstOrNull { it.seasonNumber == last.seasonNumber } ?: selected ?: return this
            affectedSeasons.add(target)
            return if (target.id == selectedSeasonId) this else copy(selectedSeasonId = target.id, children = emptyList())
        }
        page = page.followSeason()
        history.indices.forEach { history[it] = history[it].followSeason() }
        val movedToLast = last.id != launched.id && (page as? PlexPage.Detail)?.item?.id == launched.id
        if (movedToLast) {
            page = PlexPage.Detail(last)
        }
        playbackRefresh?.cancel()
        playbackRefresh = viewModelScope.launch {
            PlaybackCompletionSignals.progressWriters.first { it == 0 }
            if (client !== active) return@launch
            // A continue-row tap can preempt an unfinished shelf request.
            (page as? PlexPage.Shelf)?.takeIf { it.needsRefresh }?.let { interrupted ->
                runRequest(interruptibleShelfRead = true) { page = refreshPlexShelfPrefix(interrupted) { shelf, append, limit ->
                    readShelf(active, shelf, append, limit)
                } }
            }
            // The continue hub is independent of season/detail hydration. Let it update
            // immediately after final writes drain, even when a large season is slow.
            refreshOngoing()
            // Continuous play can update every intervening episode, including siblings of the original item.
            coroutineScope {
                for (season in affectedSeasons.distinctBy { it.id }) launch { syncLimit.withPermit {
                    val children = try { active.children(season) } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) { return@withPermit }
                    if (client !== active) return@withPermit
                    updateCachedItems(children, season.id)
                } }
                for (item in listOf(launched, last).distinctBy { it.id }) launch { syncLimit.withPermit {
                    val latest = try {
                        if (movedToLast && last.id == item.id) {
                            val info = active.itemInfo(item)
                            val current = page as? PlexPage.Detail
                            if (client === active && current?.item?.id == item.id) {
                                page = current.copy(versions = info.versions,
                                    selectedPartId = preservedPlexPartSelection(info.versions, current.selectedPartId, info.item.playbackPartId),
                                    cast = info.cast, files = info.files)
                            }
                            info.item
                        } else active.detail(item)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (failure: Exception) {
                        if (client === active && (page as? PlexPage.Detail)?.item?.id == item.id) error = readableError(failure)
                        return@withPermit
                    }
                    if (client !== active) return@withPermit
                    updateCachedItems(listOf(latest))
                } }
            }
            invalidateWatchFilters()
        }
    }

    private fun updateCachedItems(updates: List<MediaItem>, seasonId: Int? = null) {
        val updated = updates.associateBy { it.id }
        fun List<MediaItem>.refresh() = map { updated[it.id] ?: it }
        fun PlexPage.refresh(): PlexPage = when (this) {
            is PlexPage.Shelf -> copy(items = items.refresh())
            is PlexPage.Search -> copy(items = items.refresh())
            is PlexPage.Home -> copy(ongoing = ongoing.refresh(), recent = recent.refresh())
            is PlexPage.Detail -> copy(item = updated[item.id] ?: item,
                children = if (seasonId != null && (item.id == seasonId || selectedSeasonId == seasonId)) updates else children.refresh(),
                seasons = seasons.refresh())
            else -> this
        }
        page = page.refresh()
        history.indices.forEach { i -> history[i] = history[i].refresh() }
        home = home?.let { it.copy(ongoing = it.ongoing.refresh(), recent = it.recent.refresh()) }
    }

    fun selectSeason(season: MediaItem) {
        val current = page as? PlexPage.Detail ?: return
        val active = client ?: return
        if (current.seasons.none { it.id == season.id } || current.selectedSeasonId == season.id) return
        val next = current.copy(selectedSeasonId = season.id, children = emptyList(), childrenLoading = true)
        page = next
        runRequest(blocking = false) {
            val revision = requestRevision
            val children = active.children(season)
            currentCoroutineContext().ensureActive()
            val shown = page as? PlexPage.Detail
            if (revision == requestRevision && active === client && detailRequestMatches(next, shown))
                page = shown!!.copy(children = children, childrenLoading = false)
        }
    }

    fun selectVersion(partId: Int?) {
        val current = page as? PlexPage.Detail ?: return
        if (partId == null || current.versions.any { it.partId == partId }) page = current.copy(selectedPartId = partId)
    }

    private fun invalidateWatchFilters() {
        history.indices.forEach { i ->
            val shelf = history[i] as? PlexPage.Shelf
            if (shelf != null && shelf.watchFilter != LibraryWatchFilter.ALL) history[i] = shelf.copy(needsRefresh = true)
        }
    }

    fun setWatched(item: MediaItem, watched: Boolean) {
        val active = client ?: return
        if (busy || !(item.playable || item.type in setOf("show", "season"))) return
        val interruptedDetail = (page as? PlexPage.Detail)?.takeIf { it.childrenLoading }
        playbackRefresh?.cancel()
        ongoingRequest?.cancel()
        PlaybackCompletionSignals.invalidateForManualChoice(libraryOrderScope, item)
        val choiceRevision = PlaybackCompletionSignals.choiceRevision()
        runRequest {
            PlaybackCompletionSignals.withWatchMutation { active.setWatched(item.id, watched) }
            if (watched && active === client) {
                val saved = withContext(Dispatchers.IO) { sessions.loadLast() }
                if (saved != null && saved.server == active.server &&
                    PlaybackCompletionSignals.scope(saved.server, saved.token) == libraryOrderScope)
                    PlexCollectionUpdates.enqueue(getApplication(), saved.server, saved.token, deviceId,
                        item, choiceRevision)
            }
            val visible = (history + page).flatMap {
                when (it) {
                    is PlexPage.Home -> it.recent + it.ongoing
                    is PlexPage.Shelf -> it.items
                    is PlexPage.Search -> it.items
                    is PlexPage.Detail -> it.children + it.seasons + it.item
                    PlexPage.Login -> emptyList()
                }
            }
            val changed = (visible + item).filter {
                it.id == item.id || (item.type == "show" && it.showId == item.id) ||
                    (item.type == "season" && it.type == "episode" && it.folderKey == "/library/metadata/${item.id}/children")
            }.map { it.copy(watched = watched, resumeMs = 0,
                watchState = if (watched) MediaWatchState.WATCHED else MediaWatchState.UNWATCHED) }
            updateCachedItems(changed)
            val changedIds = changed.mapTo(HashSet()) { it.id }
            updateHome { it.copy(ongoing = it.ongoing.filterNot { row -> row.id in changedIds }) }
            invalidateWatchFilters()
            refreshOngoing()
            // A watched episode can also change the badges of its season and series.
            val parents = visible.filter { p -> p.id == item.showId ||
                (item.type == "episode" && p.type == "season" && item.showId != null &&
                    p.showId == item.showId && p.seasonNumber == item.seasonNumber) }
            for (parent in parents.distinctBy { it.id }) updateCachedItems(listOf(active.detail(parent)))
            val shelf = page as? PlexPage.Shelf
            if (shelf != null && shelf.watchFilter != LibraryWatchFilter.ALL) page = readShelf(active, shelf, false)
            if (interruptedDetail != null && detailRequestMatches(interruptedDetail, page as? PlexPage.Detail)) reload()
        }
    }

    fun reload() {
        val active = client ?: return
        when (val current = page) {
            PlexPage.Login -> reconnect()
            is PlexPage.Home -> runRequest {
                val libraries = active.libraries()
                reconcileLibraries(libraries)
                refreshOngoing()
                refreshRecent(active, libraries)
                catalogSync.finish(SystemClock.elapsedRealtime(), success = true)
            }
            is PlexPage.Shelf -> {
                prepareLibraryIndex(force = true)
                loadShelf(active, current, append = false)
            }
            is PlexPage.Search -> if (current.query.isNotBlank()) search(current.query)
            is PlexPage.Detail -> runRequest {
                val revision = requestRevision
                fun currentDetail(): PlexPage.Detail? = (page as? PlexPage.Detail)?.takeIf {
                    revision == requestRevision && active === client && detailRequestMatches(current, it)
                }
                val info = active.selectedItemInfo(current.item)
                currentCoroutineContext().ensureActive()
                if (currentDetail() == null) return@runRequest
                val details = current.copy(item = info.item, versions = info.versions, cast = info.cast, files = info.files,
                    selectedPartId = preservedPlexPartSelection(info.versions, current.selectedPartId, info.item.playbackPartId),
                    childrenLoading = info.item.type in setOf("show", "season"))
                page = details
                updateCachedItems(listOf(info.item))
                busy = false
                if (info.item.type == "show") {
                    val seasons = active.children(info.item)
                    currentCoroutineContext().ensureActive()
                    val shown = currentDetail() ?: return@runRequest
                    val resume = home?.ongoing?.firstOrNull { it.showId == info.item.id }
                    val selected = seasons.firstOrNull { it.id == current.selectedSeasonId } ?:
                        seasons.firstOrNull { it.seasonNumber == resume?.seasonNumber } ?:
                        seasons.firstOrNull { (it.seasonNumber ?: 0) > 0 } ?: seasons.firstOrNull()
                    val overview = shown.copy(seasons = seasons, selectedSeasonId = selected?.id,
                        childrenLoading = selected != null)
                    page = overview
                    if (selected != null) {
                        val children = active.children(selected)
                        currentCoroutineContext().ensureActive()
                        val latest = page as? PlexPage.Detail
                        if (revision == requestRevision && active === client && detailRequestMatches(overview, latest))
                            page = latest!!.copy(children = children, childrenLoading = false)
                    }
                } else if (info.item.type == "season") {
                    val children = active.children(info.item)
                    currentCoroutineContext().ensureActive()
                    currentDetail()?.let { page = it.copy(children = children, childrenLoading = false) }
                }
            }
        }
    }

    fun loadMore() {
        val current = page as? PlexPage.Shelf ?: return
        if (!busy && current.hasMore) client?.let { loadShelf(it, current, append = true) }
    }

    /** The permanent rail belongs to a query scope, not to a loaded page or scroll position. */
    fun prepareLibraryIndex(force: Boolean = false) {
        val active = client
        val current = page as? PlexPage.Shelf
        if (active == null || current == null) { dismissLibraryIndex(); return }
        val source = libraryIndexSource
        val sameScope = active === libraryIndexClient && source != null && sameLibraryIndexScope(source, current)
        if (!force && libraryIndex != null && sameScope) return
        val previous = libraryIndex?.takeIf { sameScope && it.entries.isNotEmpty() }
        libraryIndexRequest?.cancel()
        val generation = ++libraryIndexGeneration
        libraryIndexSource = current
        libraryIndexClient = active
        // A scheduled refresh must not remove letters or disable a focused remote-control target.
        libraryIndex = previous?.copy(loading = false, error = null) ?: LibraryTitleIndexState(loading = true)
        libraryIndexRequest = viewModelScope.launch {
            fun currentScope() = generation == libraryIndexGeneration && client === active &&
                libraryIndexSource === current && sameLibraryIndexScope(current, page)
            try {
                withTimeout(20_000) {
                    val snapshot = active.titleIndexSnapshot(current.library, current.contentType, current.watchFilter,
                        current.query, searchPeople = true)
                    if (!currentScope()) return@withTimeout
                    if (previous == null || snapshot.unknownRanges.isEmpty())
                        libraryIndex = LibraryTitleIndexState(entries = snapshot.entries,
                            notice = if (snapshot.unknownRanges.isNotEmpty()) "일부 제목은 #에서 찾을 수 있습니다." else null)
                    val refined = active.refineTitleIndex(snapshot) ?: snapshot.entries
                    if (currentScope()) libraryIndex = LibraryTitleIndexState(entries = refined,
                        notice = if (refined.any { it.key == "#" }) "일부 제목은 #에서 찾을 수 있습니다." else null)
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                if (currentScope() && libraryIndex?.loading == true)
                    libraryIndex = LibraryTitleIndexState(error = "인덱스를 불러오는 시간이 초과됐습니다. 다시 시도해 주세요.")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (currentScope() && libraryIndex?.loading == true)
                    libraryIndex = LibraryTitleIndexState(error = readableError(failure))
            }
        }
    }

    fun retryLibraryIndex() = prepareLibraryIndex(force = true)

    fun dismissLibraryIndex() {
        libraryIndexGeneration++
        libraryIndexRequest?.cancel()
        libraryIndexRequest = null
        libraryIndexSource = null
        libraryIndexClient = null
        libraryIndex = null
    }

    fun jumpLibraryIndex(entry: LibraryTitleIndexEntry) {
        if (busy) return
        val active = client ?: return
        val current = page as? PlexPage.Shelf ?: return
        val source = libraryIndexSource ?: return
        if (active !== libraryIndexClient || !sameLibraryIndexScope(source, current) ||
            entry !in libraryIndex?.entries.orEmpty() || entry.offset < 0) return
        val shelf = current.copy(items = emptyList(), sort = LibrarySort.TITLE_ASC,
            startOffset = entry.offset, nextOffset = entry.offset, hasMore = false,
            needsRefresh = false, personSearchIncomplete = false,
            indexJumpRevision = current.indexJumpRevision + 1)
        page = shelf
        loadShelf(active, shelf, append = false)
    }

    private fun sameLibraryIndexScope(source: PlexPage.Shelf, destination: PlexPage): Boolean =
        destination is PlexPage.Shelf && source.library.id == destination.library.id &&
            source.contentType == destination.contentType && source.watchFilter == destination.watchFilter &&
            source.query == destination.query

    fun setLibraryOptions(sort: LibrarySort? = null, contentType: LibraryContentType? = null,
        watchFilter: LibraryWatchFilter? = null, query: String? = null) {
        val active = client ?: return
        val current = page as? PlexPage.Shelf ?: return
        val type = contentType ?: current.contentType
        if (type !in LibraryContentType.availableFor(current.library)) return
        val order = sort ?: if (type == current.contentType) current.sort else LibrarySort.defaultFor(type)
        val shelf = PlexPage.Shelf(current.library, contentType = type, sort = order.forContentType(type),
            watchFilter = watchFilter ?: current.watchFilter, query = query?.trim() ?: current.query)
        page = shelf
        loadShelf(active, shelf, append = false)
    }

    private fun loadShelf(active: PlexClient, shelf: PlexPage.Shelf, append: Boolean) =
        runRequest(interruptibleShelfRead = true) { page = readShelf(active, shelf, append) }

    private suspend fun readShelf(active: PlexClient, shelf: PlexPage.Shelf, append: Boolean,
        limit: Int = 60): PlexPage.Shelf {
        val offset = if (append) shelf.nextOffset else shelf.startOffset
        val batch = active.page(shelf.library, offset, limit = limit, contentType = shelf.contentType, sort = shelf.sort,
            watchFilter = shelf.watchFilter, title = shelf.query, searchPeople = true)
        // A failed lookup may fall back to title-only results. Do not append a different
        // query's page or skip its earlier people results on the next pagination request.
        if (append && batch.personSearchIncomplete) return shelf.copy(hasMore = false, personSearchIncomplete = true)
        val next = batch.nextOffset
        val items = if (append) (shelf.items + batch.items).distinctBy { it.id } else batch.items
        return shelf.copy(items = items, nextOffset = next,
            hasMore = !batch.personSearchIncomplete && next > offset && next < batch.total,
            total = batch.total, needsRefresh = false, personSearchIncomplete = batch.personSearchIncomplete)
    }

    fun retryContinue() = refreshOngoing()

    fun discardPlaybackHint() {
        heroRequest?.cancel()
        heroRequest = null
        selectedHeroId = null
        client?.playbackHint?.invalidate()
    }

    fun selectContinueItem(item: MediaItem) {
        val active = client ?: return
        val row = (page as? PlexPage.Home)?.ongoing?.firstOrNull { samePlexContinueItem(it, item) } ?: return
        if (selectedHeroId == row.id) return
        discardPlaybackHint()
        selectedHeroId = row.id
        val needsArtwork = row.summary.isBlank() || row.backdrop == null
        heroRequest = viewModelScope.launch {
            delay(if (needsArtwork) 200L else 350L)
            if (busy || client !== active || selectedHeroId != row.id || page !is PlexPage.Home) return@launch
            // Reuse existing artwork reads on any network. Speculative reads are
            // metadata only and limited to the one card the user settled on.
            if (!needsArtwork && (!row.playable || row.isSpoiler ||
                !io.mirr.shynigsy.player.fastOriginalNetwork(getApplication(), conversion = false))) return@launch
            val detail = try { active.selectedItemInfo(row).item } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) { return@launch }
            if (needsArtwork && client === active && selectedHeroId == row.id) updateHome { current ->
                current.copy(ongoing = current.ongoing.map {
                    if (it.id != row.id) it else it.copy(summary = detail.summary.ifBlank { it.summary },
                        backdrop = detail.backdrop ?: it.backdrop, poster = detail.poster ?: it.poster)
                })
            }
        }
    }

    private fun refreshOngoing() {
        val active = client ?: return
        ongoingRequest?.cancel()
        discardPlaybackHint()
        updateHome { it.copy(continueLoading = true, continueError = null) }
        ongoingRequest = viewModelScope.launch {
            // Some PMS versions do not provide the continue-watching hub.
            val items = try { active.continueWatching() } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (client === active) {
                    ongoingSync.finish(SystemClock.elapsedRealtime(), success = false)
                    updateHome { it.copy(continueLoading = false, continueError = readableError(failure)) }
                }
                return@launch
            }
            if (client === active) {
                ongoingSync.finish(SystemClock.elapsedRealtime(), success = true)
                updateHome { current -> current.copy(ongoing = mergePlexContinueSnapshot(items.filter { row ->
                    row.libraryId in current.libraries.map { it.id }
                }, current.ongoing), continueLoading = false) }
            }
        }
    }

    /** Called only while the browser Activity is resumed; no polling during playback. */
    fun syncVisible(): Job? {
        val active = client ?: return null
        val current = page
        if (foregroundRequest?.isActive == true || busy || request?.isActive == true ||
            playbackRefresh?.isActive == true || PlaybackCompletionSignals.progressWriters.value != 0 ||
            current is PlexPage.Login || current is PlexPage.Search) return foregroundRequest
        val now = SystemClock.elapsedRealtime()
        val watchAttempt = if (ongoingRequest?.isActive != true) ongoingSync.begin(now) else null
        val catalogAttempt = if (recentRequest?.isActive != true) catalogSync.begin(now) else null
        if (watchAttempt == null && catalogAttempt == null) return null
        return viewModelScope.launch {
            try {
                coroutineScope {
                    if (watchAttempt != null) launch { syncWindow(ongoingSync, watchAttempt, 10_000) {
                        val items = syncLimit.withPermit { active.continueWatching() }
                        if (client === active) updateHome { state ->
                            val allowed = state.libraries.mapTo(HashSet()) { it.id }
                            state.copy(ongoing = mergePlexContinueSnapshot(items.filter { it.libraryId in allowed }, state.ongoing),
                                continueError = null, continueLoading = false)
                        }
                    } }
                    if (catalogAttempt != null) launch { syncWindow(catalogSync, catalogAttempt, 20_000) {
                        val fresh = syncLimit.withPermit { active.libraries() }
                        if (client !== active) return@syncWindow
                        reconcileLibraries(fresh)
                        when (current) {
                            is PlexPage.Home -> {
                                val generation = ++recentGeneration
                                val loaded = coroutineScope {
                                    fresh.map { library -> async {
                                        syncLimit.withPermit { loadRecent(active, library, generation) }
                                    } }.awaitAll()
                                }
                                if (loaded.any { !it }) throw java.io.IOException("최근 작품 동기화가 완료되지 않았습니다.")
                            }
                            is PlexPage.Shelf -> if (current.query.isBlank() && current.library.id in fresh.map { it.id }) {
                                // Preserve the entire loaded prefix and LazyGrid's stable keys;
                                // a background refresh must not truncate a scrolled catalog.
                                val latest = syncLimit.withPermit {
                                    refreshPlexShelfPrefix(current) { shelf, append, limit -> readShelf(active, shelf, append, limit) }
                                }
                                if (client === active && page === current) {
                                    page = latest
                                    prepareLibraryIndex(force = true)
                                }
                            }
                            is PlexPage.Detail -> if (current.item.libraryId in fresh.map { it.id }) {
                                val latest = coroutineScope {
                                    val item = async { syncLimit.withPermit { active.detail(current.item) } }
                                    val childParent = if (current.item.type == "season") current.item
                                        else current.seasons.firstOrNull { it.id == current.selectedSeasonId }
                                    val children = async {
                                        childParent?.let { syncLimit.withPermit { active.children(it) } } ?: current.children
                                    }
                                    val seasons = async {
                                        if (current.item.type == "show") syncLimit.withPermit { active.children(current.item) }
                                        else current.seasons
                                    }
                                    current.copy(item = item.await(), children = children.await(), seasons = seasons.await())
                                }
                                if (client === active && page === current) {
                                    active.playbackHint.invalidate()
                                    page = latest
                                    updateCachedItems(listOf(latest.item) + latest.children + latest.seasons)
                                }
                            }
                            else -> Unit
                        }
                    } }
                }
            } finally {
                watchAttempt?.let(ongoingSync::cancel)
                catalogAttempt?.let(catalogSync::cancel)
            }
        }.also { foregroundRequest = it }
    }

    private suspend fun syncWindow(window: PlexSyncWindow, attempt: Long, budgetMs: Long, action: suspend () -> Unit) {
        try {
            withTimeout(budgetMs) { action() }
            window.finish(SystemClock.elapsedRealtime(), success = true, attempt = attempt)
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            window.finish(SystemClock.elapsedRealtime(), success = false, attempt = attempt)
        } catch (cancel: CancellationException) {
            window.cancel(attempt)
            throw cancel
        } catch (_: Exception) {
            // Keep the visible snapshot on transient failure, and avoid retry storms.
            window.finish(SystemClock.elapsedRealtime(), success = false, attempt = attempt)
        }
    }

    private fun reconcileLibraries(fresh: List<Library>) {
        val allowed = fresh.mapTo(HashSet()) { it.id }
        updateHome { it.copy(libraries = fresh, recent = it.recent.filter { row -> row.libraryId in allowed },
            ongoing = it.ongoing.filter { row -> row.libraryId in allowed },
            recentLibraryStatus = it.recentLibraryStatus.filterKeys(allowed::contains)) }
        history.removeAll { old -> when (old) {
            is PlexPage.Shelf -> old.library.id !in allowed
            is PlexPage.Detail -> old.item.libraryId !in allowed
            else -> false
        } }
        history.indices.forEach { index ->
            val old = history[index]
            if (old is PlexPage.Search) history[index] = old.copy(items = old.items.filter { it.libraryId in allowed })
        }
        val removed = when (val shown = page) {
            is PlexPage.Shelf -> shown.library.id !in allowed
            is PlexPage.Detail -> shown.item.libraryId !in allowed
            else -> false
        }
        if (removed) { dismissLibraryIndex(); history.clear(); home?.let { page = it } }
    }

    fun stopVisibleSync() {
        foregroundRequest?.cancel()
        foregroundRequest = null
    }

    private val recentLimit = Semaphore(3)
    private fun refreshRecent(active: PlexClient, libraries: List<Library>) {
        recentRequest?.cancel()
        val generation = ++recentGeneration
        updateHome { it.copy(recentLibraryStatus = libraries.associate { lib -> lib.id to RecentLibraryStatus.LOADING }) }
        recentRequest = viewModelScope.launch {
            for (library in libraries) launch { recentLimit.withPermit { loadRecent(active, library, generation) } }
        }
    }

    fun retryRecentLibrary(library: Library) {
        val active = client ?: return
        if (home?.recentLibraryStatus?.get(library.id) != RecentLibraryStatus.ERROR) return
        updateHome { it.copy(recentLibraryStatus = it.recentLibraryStatus + (library.id to RecentLibraryStatus.LOADING)) }
        val generation = recentGeneration
        viewModelScope.launch { recentLimit.withPermit { loadRecent(active, library, generation) } }
    }

    private suspend fun loadRecent(active: PlexClient, library: Library, generation: Long): Boolean {
        val items = try {
            active.page(library, limit = 12, sort = if (library.type == "tv") LibrarySort.LATEST_EPISODE else LibrarySort.RECENT).items
        } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) {
            if (client === active && generation == recentGeneration) updateHome {
                it.copy(recentLibraryStatus = it.recentLibraryStatus + (library.id to RecentLibraryStatus.ERROR))
            }
            return false
        }
        if (client === active && generation == recentGeneration && library in libraries) updateHome {
            it.copy(recent = it.recent.filterNot { row -> row.libraryId == library.id } + items,
                recentLibraryStatus = it.recentLibraryStatus + (library.id to if (items.isEmpty()) RecentLibraryStatus.EMPTY else RecentLibraryStatus.READY))
        }
        return true
    }

    suspend fun playback(item: MediaItem, fromStart: Boolean): Pair<String, PlaybackSpec>? {
        val active = client ?: return null
        val source = page
        val sourceShelf = source as? PlexPage.Shelf
        val continueItem = sourceShelf?.let { shelf -> libraryContinue(shelf.library.id)
            .firstOrNull { samePlexContinueItem(it, item) } }
        val canInterruptRead = continueItem != null && interruptibleShelfRead && request?.isActive == true
        if ((busy && !canInterruptRead) || !item.playable) return null
        val sourceDetail = source as? PlexPage.Detail
        val available = when (source) {
            is PlexPage.Home -> (source.ongoing + source.recent).any { it.id == item.id }
            is PlexPage.Detail -> source.item.id == item.id || source.children.any { it.id == item.id }
            is PlexPage.Shelf -> continueItem != null
            else -> false
        }
        if (!available) return null
        if (sourceShelf != null && canInterruptRead) page = sourceShelf.copy(needsRefresh = true)
        cancelRequest()
        (page as? PlexPage.Detail)?.let { page = it.copy(childrenLoading = false) }
        stopVisibleSync()
        val preparationRevision = requestRevision
        fun ownsPreparation() = preparationRevision == requestRevision && active === client
        fun current() = ownsPreparation() && when {
            sourceShelf != null -> (page as? PlexPage.Shelf)?.library?.id == sourceShelf.library.id &&
                libraryContinue(sourceShelf.library.id).any { samePlexContinueItem(it, item) }
            sourceDetail != null -> (page as? PlexPage.Detail)?.let {
                samePlexContinueItem(it.item, sourceDetail.item) } == true
            else -> page is PlexPage.Home
        }
        busy = true
        error = null
        var prepared = false
        return try {
            val spec = active.preparePlayback(continueItem ?: item, sourceDetail?.takeIf { it.item.id == item.id }?.selectedPartId,
                fromStart, { currentPlaybackNetwork(getApplication()) }) {
                if (!current()) throw CancellationException("Playback source changed")
            }
            currentCoroutineContext().ensureActive()
            if (!current()) return null
            launchedItem = spec.sourceItem ?: item
            prepared = true
            active.server to spec.copy(
                headers = emptyMap(), subtitles = spec.subtitles.map { it.copy(headers = emptyMap()) },
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            if (current()) error = readableError(failure)
            null
        } finally {
            if (ownsPreparation()) {
                busy = false
                // Failed or invalidated preparation never returns through the player Activity.
                if (!prepared) (page as? PlexPage.Shelf)?.takeIf { it.needsRefresh }?.let { interrupted ->
                    val preparationError = error
                    runRequest(interruptibleShelfRead = true) {
                        page = refreshPlexShelfPrefix(interrupted) { shelf, append, limit ->
                            readShelf(active, shelf, append, limit)
                        }
                        error = preparationError
                    }
                }
            }
        }
    }

    private fun cancelRequest() {
        requestRevision++
        request?.cancel()
        request = null
        interruptibleShelfRead = false
    }

    private fun runRequest(blocking: Boolean = true, interruptibleShelfRead: Boolean = false,
        action: suspend () -> Unit) {
        discardPlaybackHint()
        prepareLibraryIndex()
        stopVisibleSync()
        cancelRequest()
        val revision = requestRevision
        this.interruptibleShelfRead = interruptibleShelfRead
        error = null
        busy = blocking
        request = viewModelScope.launch {
            try {
                withContext(PlexInteractiveRequest) { action() }
                if (revision == requestRevision) busy = false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (revision == requestRevision) {
                    error = readableError(failure)
                    busy = false
                    (page as? PlexPage.Detail)?.let { page = it.copy(childrenLoading = false) }
                }
            } finally {
                if (revision == requestRevision) this@PlexBrowseModel.interruptibleShelfRead = false
            }
        }
    }
}

private fun readableError(error: Exception): String = when (error) {
    is UnknownHostException -> "서버 주소를 찾을 수 없습니다. 주소와 네트워크를 확인해 주세요."
    is SocketTimeoutException -> "서버 응답 시간이 초과되었습니다. 연결 상태를 확인한 뒤 다시 시도해 주세요."
    else -> error.message?.takeIf { message -> message.any { it in '가'..'힣' } }
        ?: "Plex 요청을 완료하지 못했습니다. 서버 주소와 연결 상태를 확인해 주세요."
}
