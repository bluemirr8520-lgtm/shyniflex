package io.mirr.shynigsy

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.mirr.shynigsy.data.*
import io.mirr.shynigsy.player.PlaybackCompletionSignals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.UUID

data class AppState(
    val loggedIn: Boolean = false,
    val restoringSession: Boolean = false,
    val server: String = "",
    val userName: String = "",
    val busy: Boolean = false,
    val error: String? = null,
    val homeLoading: Boolean = false,
    val continueLoading: Boolean = false,
    val continueError: String? = null,
    val recentLoading: Boolean = false,
    val recentLibraryStatus: Map<Int, RecentLibraryStatus> = emptyMap(),
    val libraries: List<Library> = emptyList(),
    val recentItems: List<MediaItem> = emptyList(),
    val continueItems: List<MediaItem> = emptyList(),
    val continueDetails: MediaItem? = null,
    val library: Library? = null,
    val items: List<MediaItem> = emptyList(),
    val total: Int = 0,
    val query: String = "",
    val searchOpen: Boolean = false,
    val searchQuery: String = "",
    val searchItems: List<MediaItem> = emptyList(),
    val searchFailureCount: Int = 0,
    val searchHydrating: Boolean = false,
    val librarySort: LibrarySort = LibrarySort.TITLE_ASC,
    val libraryStartOffset: Int = 0,
    val libraryIndex: LibraryTitleIndexState? = null,
    val libraryIndexJumpRevision: Long = 0,
    val libraryContentType: LibraryContentType = LibraryContentType.MOVIES,
    val libraryBrowseRevision: Long = 0,
    val detailStack: List<MediaDetails> = emptyList(),
    val versions: List<MediaVersion> = emptyList(),
    val selectedPartId: Int? = null,
    val playbackResolution: PlaybackResolutionChoice? = null,
    val totpChallenge: String? = null,
    val tvQrLogin: TvQrLoginState = TvQrLoginState(),
    val tvLoginApproval: TvLoginApprovalState? = null,
    val playback: PlaybackSpec? = null,
    val completedEpisodePending: MediaItem? = null,
    val spoilerAvailable: Boolean = false,
    val spoilerPinEnabled: Boolean = true,
    val spoilerUnlocked: Boolean = false,
    val spoilerBusy: Boolean = false,
    val spoilerStatusLoading: Boolean = false,
    val spoilerLibrariesLoading: Boolean = false,
    val spoilerPromptOpen: Boolean = false,
    val spoilerError: String? = null,
    val seriesCountRevision: Int = 0,
    val detailDiscovery: Map<String, DetailDiscoveryState> = emptyMap(),
)

/** A first launch has no server; only a user's previously saved address can restore one. */
internal fun initialServerAddress(savedAddress: String?, sessionAddress: String?): String =
    savedAddress?.takeIf { it.isNotBlank() } ?: sessionAddress?.takeIf { it.isNotBlank() } ?: ""

/** Show an actionable PIN result without echoing a server response or submitted credentials. */
internal fun spoilerUnlockFailureMessage(error: Exception, unlocked: Boolean): String {
    if (unlocked) return "비공개 목록을 불러오지 못했습니다. 새로고침해 주세요."
    return when ((error as? ApiException)?.status) {
        401 -> "로그인이 만료되었습니다. 다시 로그인한 뒤 PIN을 입력해 주세요."
        403 -> "PIN이 올바르지 않거나 접근이 허용되지 않습니다. PIN을 확인하고 다시 시도하세요."
        408 -> "PIN 확인 응답이 늦어 중단했습니다. 서버 상태를 확인한 뒤 다시 시도하세요."
        429 -> "PIN 확인 요청이 너무 많습니다. 잠시 후 다시 시도하세요."
        in 500..599 -> "서버가 PIN 확인을 처리하지 못했습니다. 잠시 후 다시 시도하세요."
        else -> "PIN을 확인하지 못했습니다. PIN과 서버 연결 상태를 확인하고 다시 시도하세요."
    }
}

/** An optional catalog status timeout must not remove explicit PIN entry. */
internal fun spoilerUnlockPromptState(state: AppState, hasClient: Boolean): AppState {
    if (!state.loggedIn || !hasClient || state.spoilerBusy) return state
    return state.copy(spoilerPromptOpen = true, spoilerError = if (!state.spoilerPinEnabled)
        "서버에서 비공개 PIN을 먼저 설정해 주세요." else null)
}

/** Prefer the ordinary first season; specials remain selectable without a detour. */
internal fun initialEpisodeSeason(seasons: List<MediaItem>): MediaItem? {
    val available = seasons.filter { it.episodeCount != 0 }.ifEmpty { seasons }
    return available.firstOrNull { it.seasonNumber == 1 }
        ?: available.filter { (it.seasonNumber ?: -1) > 0 }.minByOrNull { it.seasonNumber!! }
        ?: available.firstOrNull()
}

/** A repeated or empty page ends this snapshot instead of making automatic paging loop. */
internal fun appendLibraryPage(existing: List<MediaItem>, page: MediaPage, startOffset: Int = 0): MediaPage {
    val merged = (existing + page.items).distinctBy { it.id }
    val end = startOffset.coerceAtLeast(0) + merged.size
    return page.copy(items = merged, total = if (merged.size <= existing.size) end else maxOf(end, page.total))
}

/** A version chosen in one detail screen must never select a different item's file. */
internal fun selectedVersionForPlayback(state: AppState, item: MediaItem): Int? {
    val detail = state.detailStack.lastOrNull()?.item ?: return null
    return state.selectedPartId.takeIf {
        detail.playable && detail.id == item.id && detail.libraryId == item.libraryId &&
            detail.viewItemId == item.viewItemId && detail.type == item.type && detail.isSpoiler == item.isSpoiler &&
            it != null && it > 0 && state.versions.any { version -> version.partId == it }
    }
}

/** Preserve a browse filter only when playback starts from that same visible source list. */
internal fun navigationQueryForPlayback(state: AppState, item: MediaItem): String =
    state.query.takeIf {
        state.library?.id == item.libraryId && state.items.any { candidate ->
            candidate.id == item.id && candidate.libraryId == item.libraryId &&
                candidate.type == item.type && candidate.viewItemId == item.viewItemId
        }
    }.orEmpty()

/** Revocation removes private data while preserving an unrelated public browse session. */
internal fun withoutSpoilerContent(state: AppState): AppState {
    val privateScreen = state.library?.isSpoiler == true || state.detailStack.any { it.item.isSpoiler }
    return state.copy(spoilerUnlocked = false, spoilerBusy = false, spoilerLibrariesLoading = false,
        spoilerPromptOpen = false, spoilerError = null,
        seriesCountRevision = state.seriesCountRevision + 1,
        libraries = state.libraries.filterNot { it.isSpoiler }, recentItems = state.recentItems.filterNot { it.isSpoiler },
        recentLibraryStatus = state.recentLibraryStatus.filterKeys { id -> state.libraries.any { it.id == id && !it.isSpoiler } },
        continueItems = state.continueItems.filterNot { it.isSpoiler },
        searchItems = state.searchItems.filterNot { it.isSpoiler }, searchFailureCount = 0, searchHydrating = false,
        continueDetails = state.continueDetails?.takeUnless { it.isSpoiler },
        library = state.library?.takeUnless { it.isSpoiler },
        items = if (privateScreen) emptyList() else state.items.filterNot { it.isSpoiler },
        total = if (privateScreen) 0 else state.total,
        libraryIndex = null,
        libraryStartOffset = if (privateScreen) 0 else state.libraryStartOffset,
        detailStack = if (privateScreen) emptyList() else state.detailStack.map { detail ->
            detail.copy(children = detail.children.filterNot { it.isSpoiler }, seasons = detail.seasons.filterNot { it.isSpoiler })
        },
        detailDiscovery = if (privateScreen) emptyMap() else state.detailDiscovery
            .filterValues { !it.parent.isSpoiler }.mapValues { it.value.withoutPrivateWorks() },
        versions = if (privateScreen) emptyList() else state.versions,
        selectedPartId = if (privateScreen) null else state.selectedPartId,
        playbackResolution = null,
        query = if (privateScreen) "" else state.query,
        playback = state.playback?.takeUnless { it.sourceItem?.isSpoiler == true }, busy = false,
        completedEpisodePending = null,
        error = if (privateScreen) null else state.error,
        homeLoading = false, continueLoading = false, continueError = null, recentLoading = false)
}

/** A rotated grant must revalidate Home names and rows without interrupting playback. */
internal fun withoutStalePrivateHomeContent(state: AppState): AppState = state.copy(
    libraries = state.libraries.filterNot { it.isSpoiler },
    recentItems = state.recentItems.filterNot { it.isSpoiler },
    recentLibraryStatus = state.recentLibraryStatus.filterKeys { id -> state.libraries.any { it.id == id && !it.isSpoiler } },
    continueItems = state.continueItems.filterNot { it.isSpoiler },
    continueDetails = state.continueDetails?.takeUnless { it.isSpoiler },
)

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val settings = application.getSharedPreferences("gsy_settings", Application.MODE_PRIVATE)
    private val sessionStore = SessionStore(application)
    private val multipartResumeStore = MultipartResumeStore(application)
    private val deviceId = settings.getString("device_id", null) ?: UUID.randomUUID().toString().also {
        settings.edit().putString("device_id", it).apply()
    }
    private val deviceName by lazy { deviceDisplayName(android.os.Build.MANUFACTURER, android.os.Build.MODEL, application.isTelevision()) }
    private val initialState = AppState(server = initialServerAddress(settings.getString("server", null), null))
    private val mutableState = MutableStateFlow(initialState.copy(restoringSession = true))
    private var client: ShyniClient? = null
    private val homeDeniedViewIds = mutableSetOf<Int>()
    private val confirmedPlaybackWatches = linkedMapOf<Long, PlaybackCompletionSignals.ConfirmedWatch>()
    // Local cards are presentation-only and must never enter the server Home snapshot.
    private val multipartResumeHome = MutableStateFlow<MultipartResumeHomeSnapshot?>(null)
    // Pending completion is presentation only: persisted Home data still uses mutableState.
    val state: StateFlow<AppState> = combine(mutableState, PlaybackCompletionSignals.presentation,
        SpoilerAccessRegistry.changes, multipartResumeHome) { base, receipts, grant, local ->
        val active = client
        val scope = active?.takeIf { base.loggedIn }?.let { PlaybackCompletionSignals.scope(it.server, it.token) }
        val merged = base.copy(continueItems = mergeMultipartResumeHome(base.continueItems, local, scope,
            base.libraries, base.spoilerUnlocked && active?.spoilerUnlocked == true, grant, homeDeniedViewIds))
        applyLocalPlaybackCompletions(applyConfirmedPlaybackWatch(merged), receipts) { event ->
            base.loggedIn && isCurrentLocalPlaybackCompletion(event, scope,
                PlaybackCompletionSignals.isChoiceCurrent(event.scope, event.item, event.choiceRevision),
                grant, base.spoilerUnlocked && active?.spoilerUnlocked == true)
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, mutableState.value)
    private var requestJob: Job? = null
    private var libraryIndexJob: Job? = null
    private var libraryIndexRequest = 0L
    private var libraryIndexNeedsRefresh = false
    private var tvQrLoginJob: Job? = null
    private var tvQrLoginRevision = 0L
    private var tvApprovalJob: Job? = null
    private var tvApprovalRevision = 0L
    private var refreshJob: Job? = null
    private var pendingCatalogRefresh = false
    private var automaticSyncJob: Job? = null
    private var automaticMultipartSyncJob: Job? = null
    private val serverSyncSchedule = ServerSyncSchedule()
    private var lastPlaybackItem: MediaItem? = null
    private var multipartResumeHomeJob: Job? = null
    private var revision = 0
    private var homeRefreshRevision = 0
    private val recentRetryJobs = mutableMapOf<Int, Job>()
    private val recentRetryOwners = mutableMapOf<Int, Long>()
    private val recentRetryScopes = mutableMapOf<Int, Library>()
    private var recentRetryRevision = 0L
    private var continueOwner: HomeContinueOwner? = null
    private var recentOwner: HomeContinueOwner? = null
    private val homeSnapshotStore = HomeSnapshotStore(application)
    private var homeSnapshotOwner: HomeContinueOwner? = null
    private var homeSnapshotKey: String? = null
    private var startupTvLoginLink: TvLoginLink? = null
    private val homeSnapshots = HomeSnapshotPersistence(viewModelScope,
        write = { key, snapshot -> withContext(Dispatchers.IO) { homeSnapshotStore.write(key, snapshot) } },
        clear = { withContext(Dispatchers.IO) { homeSnapshotStore.clear() } })
    private data class ContinueIdentity(val libraryId: Int, val id: Int, val type: String, val viewItemId: Int?, val isSpoiler: Boolean)
    private fun continueIdentity(item: MediaItem) = ContinueIdentity(item.libraryId, item.id, item.type, item.viewItemId, item.isSpoiler)
    private var continueDetailsJob: Job? = null
    private var continueDetailsRevision = 0
    private var selectedContinueIdentity: ContinueIdentity? = null
    private var playbackOwner: HomeContinueOwner? = null
    private var playbackGrantRevision: Long? = null
    private data class PendingResolutionRequest(
        val choice: PlaybackResolutionChoice,
        val owner: HomeContinueOwner,
        val revision: Int,
        val grant: Long,
        val source: PlaybackSelectionSource,
    )
    private var pendingResolutionRequest: PendingResolutionRequest? = null
    private var detailVersionsOwner: HomeContinueOwner? = null
    private var detailVersionsIdentity: ContinueIdentity? = null
    private var detailVersionsGrant: Long? = null
    private var detailVersionsSnapshot: List<MediaVersion>? = null
    private val detailVersionsHandoff = PlaybackVersionsHandoff(viewModelScope)
    private val continueVersions = ContinueVersionsPrefetch(viewModelScope)
    private val continueDetailsCache = linkedMapOf<ContinueIdentity, MediaItem>()
    private data class CollectionWatchOverride(val first: MediaItem, val second: Boolean,
        val savedAt: Long = android.os.SystemClock.elapsedRealtime())
    private val collectionWatch = linkedMapOf<ContinueIdentity, CollectionWatchOverride>()
    private var lastPlaybackConfirmation = 0L
    private val reportedCompletionFailures = linkedSetOf<Long>()

    internal fun applyConfirmedPlaybackWatch(state: AppState): AppState {
        val active = client ?: return state
        if (!state.loggedIn) return state
        val scope = PlaybackCompletionSignals.scope(active.server, active.token)
        return applyConfirmedPlaybackWatches(state, confirmedPlaybackWatches.values) { event ->
            isCurrentPlaybackConfirmation(event, scope,
                    PlaybackCompletionSignals.isChoiceCurrent(event.scope, event.item, event.choiceRevision),
                    SpoilerAccessRegistry.changes.value, state.spoilerUnlocked && active.spoilerUnlocked)
        }
    }

    fun acceptPlaybackConfirmations(events: List<PlaybackCompletionSignals.ConfirmedWatch>) {
        val active = client ?: return
        var changed = false
        for (event in events) {
            if (event.sequence <= lastPlaybackConfirmation) continue
            lastPlaybackConfirmation = event.sequence
            if (!mutableState.value.loggedIn || !isCurrentPlaybackConfirmation(event,
                    PlaybackCompletionSignals.scope(active.server, active.token),
                    PlaybackCompletionSignals.isChoiceCurrent(event.scope, event.item, event.choiceRevision),
                    SpoilerAccessRegistry.changes.value, mutableState.value.spoilerUnlocked && active.spoilerUnlocked)) continue
            confirmedPlaybackWatches[event.sequence] = event
            while (confirmedPlaybackWatches.size > 32) confirmedPlaybackWatches.remove(confirmedPlaybackWatches.keys.first())
            mutableState.update(::applyConfirmedPlaybackWatch)
            changed = true
        }
        if (changed) saveHomeSnapshot()
    }

    fun acceptPlaybackCompletionFailures(events: List<PlaybackCompletionSignals.LocalCompletion>) {
        val active = client ?: return
        val base = mutableState.value
        if (!base.loggedIn) return
        val scope = PlaybackCompletionSignals.scope(active.server, active.token)
        val failed = events.filter { event ->
            event.status == PlaybackCompletionSignals.LocalCompletionStatus.FAILED &&
                event.sequence !in reportedCompletionFailures &&
                isCurrentLocalPlaybackCompletion(event, scope,
                    PlaybackCompletionSignals.isChoiceCurrent(event.scope, event.item, event.choiceRevision),
                    SpoilerAccessRegistry.changes.value, base.spoilerUnlocked && active.spoilerUnlocked)
        }
        if (failed.isEmpty()) return
        reportedCompletionFailures.addAll(failed.map { it.sequence })
        while (reportedCompletionFailures.size > 32) reportedCompletionFailures.remove(reportedCompletionFailures.first())
        mutableState.update { it.copy(error = "시청 완료 상태를 서버에 저장하지 못했습니다. 연결을 확인한 뒤 다시 시도해 주세요.") }
    }
    private var privateViewOwner: HomeContinueOwner? = null
    private val knownPrivateViewIds = mutableSetOf<Int>()
    private var observedHomeGrantRevision = SpoilerAccessRegistry.changes.value
    private val privateHomeScope = PrivateHomeGrantScope()

    private fun rememberPrivateViews(active: ShyniClient, libraries: List<Library>) {
        if (privateViewOwner?.matches(active, active.token) != true) {
            knownPrivateViewIds.clear()
            privateViewOwner = HomeContinueOwner(active, active.token)
        }
        knownPrivateViewIds.addAll(libraries.filter { it.isSpoiler }.map { it.id })
    }

    /** Fence old private Home data before a new account/grant can capture or publish it. */
    private fun enterPrivateHomeScope(active: ShyniClient, grantRevision: Long) {
        val sameAccount = privateHomeScope.belongsTo(active, active.token)
        if (!privateHomeScope.advance(active, active.token, grantRevision)) return
        multipartResumeHomeJob?.cancel(); multipartResumeHomeJob = null
        multipartResumeHome.value = multipartResumeHome.value?.let { snapshot ->
            snapshot.copy(cards = snapshot.cards.filterNot { it.isSpoiler })
        }
        if (sameAccount) rememberPrivateViews(active, mutableState.value.libraries)
        collectionWatch.entries.removeAll { it.value.first.isSpoiler }
        mutableState.update(::withoutStalePrivateHomeContent)
    }
    private var relatedWorksJob: Job? = null
    private var actorWorksJob: Job? = null
    private var relatedWorksRevision = 0
    private var actorWorksRevision = 0

    private fun collectionWatchState(item: MediaItem): MediaItem {
        val result = collectionWatch[continueIdentity(item)]?.takeIf { it.first.isSpoiler == item.isSpoiler } ?: return item
        if (!retainCollectionWatchOverride(result.savedAt, android.os.SystemClock.elapsedRealtime())) {
            collectionWatch.remove(continueIdentity(item))
            return item
        }
        return item.copy(watched = result.second, resumeMs = 0)
    }

    private fun collectionWatchState(details: MediaDetails) = details.copy(item = collectionWatchState(details.item),
        children = details.children.map(::collectionWatchState), seasons = details.seasons.map(::collectionWatchState))

    private fun invalidateCollectionWatch(episode: MediaItem) {
        if (episode.type != "episode") return
        collectionWatch.entries.removeAll { (_, result) ->
            val parent = result.first
            parent.libraryId == episode.libraryId && parent.isSpoiler == episode.isSpoiler &&
                (episode.showId == null || (if (parent.type == "show" || parent.type == "tv") parent.id == episode.showId
                    else parent.showId == null || (parent.showId == episode.showId &&
                        (episode.seasonNumber == null || parent.seasonNumber == null || parent.seasonNumber == episode.seasonNumber))))
        }
    }
    private var spoilerJob: Job? = null
    private var spoilerExpiryJob: Job? = null
    private var spoilerRevision = 0
    private var spoilerStatusJob: Job? = null
    private var spoilerStatusOwner: HomeContinueOwner? = null
    private var spoilerStatusAttemptAt: Long? = null
    private var spoilerStatusRevision = 0

    /** Capability discovery is independent of slow Home shelves and never grants private access. */
    fun refreshSpoilerStatus(force: Boolean = false) {
        val active = client ?: return
        val snapshot = mutableState.value
        val account = active.token ?: return
        if (!snapshot.loggedIn || snapshot.spoilerBusy || snapshot.playback != null) return
        if (spoilerStatusOwner?.matches(active, account) != true) {
            cancelSpoilerStatusRefresh()
            spoilerStatusOwner = HomeContinueOwner(active, account)
        }
        if (spoilerStatusJob?.isActive == true) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && spoilerStatusAttemptAt?.let { now - it in 0 until 15_000L } == true) return
        spoilerStatusAttemptAt = now
        val generation = ++spoilerStatusRevision
        val accessRevision = spoilerRevision
        val grantRevision = SpoilerAccessRegistry.changes.value
        fun current(): Boolean = generation == spoilerStatusRevision && active === client &&
            active.token == account && mutableState.value.loggedIn && accessRevision == spoilerRevision &&
            grantRevision == SpoilerAccessRegistry.changes.value && !mutableState.value.spoilerBusy
        mutableState.update { it.copy(spoilerStatusLoading = true) }
        spoilerStatusJob = viewModelScope.launch {
            try {
                val status = withTimeoutOrNull(3_000L) { active.spoilerStatus() } ?: return@launch
                if (!current()) return@launch
                mutableState.update { state ->
                    val pinEnabled = status.pinEnabled != false
                    val configurationError = "서버에서 비공개 PIN을 먼저 설정해 주세요."
                    state.copy(spoilerAvailable = status.available, spoilerPinEnabled = pinEnabled,
                        spoilerError = when {
                            state.spoilerPromptOpen && !pinEnabled -> configurationError
                            state.spoilerError == configurationError -> null
                            else -> state.spoilerError
                        })
                }
                if (active.spoilerUnlocked) scheduleSpoilerExpiry(active)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (current() && error is ApiException && error.status == 401) expireSession()
                // Optional status failures preserve the PIN entry and the last known capability.
            } finally {
                if (generation == spoilerStatusRevision) {
                    spoilerStatusJob = null
                    mutableState.update { it.copy(spoilerStatusLoading = false) }
                }
            }
        }
    }

    private fun cancelSpoilerStatusRefresh() {
        spoilerStatusRevision++
        spoilerStatusJob?.cancel(); spoilerStatusJob = null
        spoilerStatusOwner = null; spoilerStatusAttemptAt = null
        mutableState.update { it.copy(spoilerStatusLoading = false) }
    }

    init {
        viewModelScope.launch {
            SpoilerAccessRegistry.changes.collect {
                // A collector may run after a newer Home fetch has already published.
                val grantRevision = SpoilerAccessRegistry.changes.value
                val grantChanged = grantRevision != observedHomeGrantRevision
                observedHomeGrantRevision = grantRevision
                cancelDetailDiscoveryJobs()
                mutableState.update { state -> state.copy(detailDiscovery = state.detailDiscovery
                    .mapValues { it.value.withoutPrivateWorks() }) }
                val active = client
                val snapshot = mutableState.value
                if (grantChanged && active != null && active.spoilerUnlocked) {
                    enterPrivateHomeScope(active, grantRevision)
                }
                if (active != null && !active.spoilerUnlocked &&
                    (snapshot.spoilerUnlocked || snapshot.spoilerPromptOpen || snapshot.spoilerBusy ||
                        snapshot.libraries.any { it.isSpoiler } || snapshot.recentItems.any { it.isSpoiler } ||
                        snapshot.continueItems.any { it.isSpoiler } || snapshot.searchItems.any { it.isSpoiler } || snapshot.library?.isSpoiler == true ||
                        snapshot.detailStack.any { it.item.isSpoiler })) clearSpoilerUi()
            }
        }
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { sessionStore.loadLast() }
            // A user-started login/QR operation wins over a late disk read.
            if (revision != 0 || client != null || mutableState.value.loggedIn) {
                startupTvLoginLink = null
                mutableState.update { it.copy(restoringSession = false) }
                return@launch
            }
            if (saved == null) {
                mutableState.update { it.copy(restoringSession = false) }
                deliverStartupTvLoginLink()
            } else launchRequest {
              try {
                val active = ShyniClient(saved.server, saved.token, deviceId = deviceId)
                requireHttps(saved.server)
                client = active
                mutableState.update { it.copy(loggedIn = true, server = saved.server, userName = saved.userName) }
                deliverStartupTvLoginLink()
                val navigation = revision
                val key = homeSnapshotScope(active.server, active.token)
                val cached = key?.let { withContext(Dispatchers.IO) { homeSnapshotStore.read(it) } }
                if (active !== client || navigation != revision || !mutableState.value.loggedIn) return@launchRequest
                activateHomeSnapshot(active)
                if (cached != null) {
                    continueOwner = HomeContinueOwner(active, active.token)
                    recentOwner = HomeContinueOwner(active, active.token)
                    mutableState.update { applyConfirmedPlaybackWatch(restoreHomeSnapshot(it, cached)) }
                    if (confirmedPlaybackWatches.isNotEmpty()) saveHomeSnapshot()
                }
                loadHome(active, refreshUserName = true, recoverStartup = true)
              } finally {
                deliverStartupTvLoginLink()
              }
            }
        }
    }

    private fun deliverStartupTvLoginLink() {
        val link = startupTvLoginLink ?: return
        startupTvLoginLink = null
        receiveTvLoginLink(link)
    }

    private fun activateHomeSnapshot(active: ShyniClient) {
        serverSyncSchedule.reset()
        lastPlaybackItem = null
        homeSnapshotOwner = HomeContinueOwner(active, active.token)
        homeSnapshotKey = homeSnapshotScope(active.server, active.token)
    }

    private fun saveHomeSnapshot() {
        val active = client ?: return
        val key = homeSnapshotKey ?: return
        if (!mutableState.value.loggedIn || homeSnapshotOwner?.matches(active, active.token) != true) return
        val privateIds = if (privateViewOwner?.matches(active, active.token) == true) knownPrivateViewIds else emptySet()
        homeSnapshots.save(key, homeSnapshotForPersistence(
            withoutDeniedHomeRows(mutableState.value, homeDeniedViewIds), privateIds, System.currentTimeMillis()))
    }

    private fun clearHomeSnapshot() {
        multipartResumeHomeJob?.cancel(); multipartResumeHomeJob = null
        multipartResumeHome.value = null
        homeSnapshotOwner = null
        homeSnapshotKey = null
        homeSnapshots.clear()
    }

    /** Server rows are authoritative; local entries exist only in the presentation state. */
    private fun visibleHomeContinue(state: AppState): List<MediaItem> {
        val active = client
        val scope = active?.takeIf { state.loggedIn }?.let { PlaybackCompletionSignals.scope(it.server, it.token) }
        return mergeMultipartResumeHome(state.continueItems, multipartResumeHome.value, scope, state.libraries,
            state.spoilerUnlocked && active?.spoilerUnlocked == true, SpoilerAccessRegistry.changes.value, homeDeniedViewIds)
    }

    private fun removeLocalHomeCard(item: MediaItem) {
        multipartResumeHome.value = multipartResumeHome.value?.let { snapshot ->
            snapshot.copy(cards = snapshot.cards.filterNot {
                it.libraryId == item.libraryId && it.viewItemId == item.viewItemId &&
                    it.type == item.type && it.isSpoiler == item.isSpoiler
            })
        }
    }

    /** Hydration is detached from server shelves so a slow local card cannot delay Home. */
    private fun scheduleMultipartResumeHome(active: ShyniClient, homeRevision: Int, grantRevision: Long,
        libraries: List<Library>, denied: Set<Int>, automatic: Boolean = false) {
        multipartResumeHomeJob?.cancel()
        multipartResumeHome.value = null
        val account = active.token?.takeIf { it.isNotBlank() } ?: return
        val scope = PlaybackCompletionSignals.scope(active.server, account) ?: return
        val choiceRevision = PlaybackCompletionSignals.choiceRevision()
        val privateGranted = mutableState.value.spoilerUnlocked && active.spoilerUnlocked &&
            SpoilerAccessRegistry.changes.value == grantRevision
        fun current(): Boolean = active === client && active.token == account && mutableState.value.loggedIn &&
            homeRefreshRevision == homeRevision && SpoilerAccessRegistry.changes.value == grantRevision &&
            PlaybackCompletionSignals.choiceRevision() == choiceRevision
        fun allowed(entry: MultipartResumeEntry): Boolean {
            val currentLibraries = mutableState.value.libraries.filter { it.id == entry.libraryId }
            return entry.libraryId !in denied && entry.libraryId !in homeDeniedViewIds &&
                currentLibraries.singleOrNull()?.let { it.type == "movie" && it.isSpoiler == entry.isSpoiler } == true &&
                libraries.singleOrNull { it.id == entry.libraryId }?.let {
                    it.type == "movie" && it.isSpoiler == entry.isSpoiler
                } == true && (!entry.isSpoiler || (privateGranted && mutableState.value.spoilerUnlocked && active.spoilerUnlocked))
        }
        multipartResumeHomeJob = viewModelScope.launch {
            val entries = withContext(Dispatchers.IO) { multipartResumeStore.list(active.server, account, privateGranted) }
            if (!current()) return@launch
            val candidates = entries.filter(::allowed).take(30)
            val gate = Semaphore(2)
            val cards = linkedMapOf<MultipartResumeEntry, MediaItem>()
            coroutineScope {
                candidates.forEach { entry -> launch {
                    gate.withPermit {
                        if (!current() || !allowed(entry)) return@withPermit
                        val card = try { withTimeoutOrNull(8_000L) { active.localResumeHomeItem(entry) } }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { null }
                        if (card == null || !current() || !allowed(entry)) return@withPermit
                        val unchanged = withContext(Dispatchers.IO) {
                            multipartResumeStore.load(active.server, account, entry.libraryId, entry.viewItemId,
                                entry.itemId, entry.isSpoiler, !entry.isSpoiler || (privateGranted && active.spoilerUnlocked)) == entry.resume
                        }
                        if (!unchanged || !current() || !allowed(entry)) return@withPermit
                        cards[entry] = card
                        multipartResumeHome.value = MultipartResumeHomeSnapshot(scope, grantRevision,
                            cards.entries.sortedByDescending { it.key.resume.savedAtMs }.map { it.value })
                    }
                } }
            }
        }
        if (automatic) automaticMultipartSyncJob = multipartResumeHomeJob
    }

    private fun requireHttps(server: String) {
        require(server.isNotBlank()) { "서버 주소를 입력하세요." }
        require(server.trim().startsWith("https://", ignoreCase = true)) {
            "HTTPS 서버 주소를 입력하세요."
        }
    }

    private fun launchRequest(keepCompletedEpisodePending: Boolean = false, quiet: Boolean = false, block: suspend () -> Unit): Job {
        cancelContinuePrefetch()
        dismissPlaybackResolution()
        requestJob?.cancel()
        val current = ++revision
        mutableState.update { it.copy(busy = !quiet, restoringSession = false, error = if (quiet) it.error else null, homeLoading = false, searchHydrating = false,
            completedEpisodePending = if (keepCompletedEpisodePending) it.completedEpisodePending else null) }
        requestJob = viewModelScope.launch {
            try {
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (current == revision) {
                    if (error is ApiException && error.status == 401 &&
                        (mutableState.value.loggedIn || !client?.token.isNullOrBlank())) {
                        expireSession()
                    } else mutableState.update { it.copy(error = error.message ?: "요청을 처리하지 못했습니다.") }
                }
            } finally {
                if (current == revision) mutableState.update { it.copy(busy = false, searchHydrating = false) }
            }
        }
        return requireNotNull(requestJob)
    }

    private fun expireSession() {
        clearHomeSnapshot()
        cancelTvQrLogin()
        dismissTvLoginApproval()
        client?.let { sessionStore.clear(it.server) }
        continueOwner = null
        recentOwner = null
        collectionWatch.clear()
        client?.clearSpoilerGrant()
        clearSpoilerUi()
        clearContinueSelection()
        client = null
        mutableState.value = initialState.copy(server = mutableState.value.server,
            error = "로그인이 만료되었습니다. 다시 로그인하세요.")
    }

    fun login(server: String, user: String, password: String) {
        cancelTvQrLogin()
        if (server.isBlank()) {
            mutableState.update { it.copy(error = "서버 주소를 입력하세요.") }
            return
        }
        if (user.isBlank() || password.isBlank()) {
            mutableState.update { it.copy(error = "아이디와 비밀번호를 입력하세요.") }
            return
        }
        clearHomeSnapshot()
        mutableState.value.tvLoginApproval?.let {
            if (!sameTvLoginServer(it.link.server, server)) dismissTvLoginApproval()
        }
        cancelDetailDiscoveryJobs(clear = true)
        collectionWatch.clear()
        continueOwner = null
        recentOwner = null
        client?.clearSpoilerGrant()
        clearSpoilerUi()
        clearContinueSelection()
        mutableState.update { it.copy(libraries = emptyList(), recentItems = emptyList(), recentLibraryStatus = emptyMap(),
            continueItems = emptyList(), continueError = null) }
        launchRequest {
            val address = server.trim().trimEnd('/')
            requireHttps(address)
            val active = ShyniClient(address, deviceId = deviceId)
            client = active
            mutableState.update { it.copy(server = address, totpChallenge = null) }
            acceptLogin(active, active.login(user, password, deviceName))
        }
    }

    /** The relay job never becomes the ordinary home-loading job. */
    fun startTvQrLogin(server: String) {
        if (server.isBlank()) { startLocalTvQrLogin(); return }
        cancelTvQrLogin()
        if (mutableState.value.loggedIn || mutableState.value.busy || mutableState.value.totpChallenge != null) return
        val address = server.trim().trimEnd('/')
        val active = runCatching {
            requireHttps(address)
            ShyniClient(address, deviceId = deviceId)
        }.getOrElse {
            mutableState.update { state -> state.copy(tvQrLogin = TvQrLoginState(
                phase = TvQrLoginPhase.ERROR, message = "올바른 HTTPS 서버 주소를 입력하세요.")) }
            return
        }
        cancelDetailDiscoveryJobs(clear = true)
        requestJob?.cancel(); revision++
        client?.clearSpoilerGrant()
        client = null
        continueOwner = null
        recentOwner = null
        collectionWatch.clear()
        clearSpoilerUi()
        clearContinueSelection()
        val generation = ++tvQrLoginRevision
        mutableState.update { it.copy(server = address, error = null, busy = false,
            tvQrLogin = TvQrLoginState(phase = TvQrLoginPhase.CREATING)) }
        fun current(): Boolean = generation == tvQrLoginRevision && !mutableState.value.loggedIn &&
            mutableState.value.totpChallenge == null && sameTvLoginServer(address, mutableState.value.server)
        tvQrLoginJob = viewModelScope.launch {
            try {
                val result = awaitTvPairing(active, deviceName,
                    qrUrlForNonce = { tvLoginQrUrl(address, it) },
                    onState = { status -> if (current()) mutableState.update { it.copy(tvQrLogin = status) } })
                currentCoroutineContext().ensureActive()
                if (!current()) return@launch
                // LoginScreen leaves composition after acceptLogin. Its disposal must not cancel Home.
                tvQrLoginJob = null
                tvQrLoginRevision++
                mutableState.update { it.copy(tvQrLogin = TvQrLoginState()) }
                active.token = result.token
                client = active
                launchRequest { acceptLogin(active, result) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (current() && mutableState.value.tvQrLogin.phase !in setOf(TvQrLoginPhase.ERROR, TvQrLoginPhase.EXPIRED))
                    mutableState.update { it.copy(tvQrLogin = TvQrLoginState(phase = TvQrLoginPhase.ERROR,
                        message = "QR 로그인을 완료하지 못했습니다. 새 코드로 다시 시도하세요.")) }
            } finally {
                if (generation == tvQrLoginRevision) tvQrLoginJob = null
            }
        }
    }

    /** Bootstrap the trusted server over an authenticated, encrypted one-use LAN connection. */
    private fun startLocalTvQrLogin() {
        cancelTvQrLogin()
        if (mutableState.value.loggedIn || mutableState.value.busy || mutableState.value.totpChallenge != null) return
        val generation = ++tvQrLoginRevision
        mutableState.update { it.copy(error = null, tvQrLogin = TvQrLoginState(phase = TvQrLoginPhase.CREATING)) }
        fun current(): Boolean = generation == tvQrLoginRevision && !mutableState.value.loggedIn &&
            mutableState.value.totpChallenge == null
        tvQrLoginJob = viewModelScope.launch {
            try {
                val accepted = withContext(Dispatchers.IO) {
                    LocalTvPairing.create(getApplication()).use { local ->
                        if (current()) mutableState.update { it.copy(tvQrLogin = TvQrLoginState(
                            phase = TvQrLoginPhase.WAITING, qrUrl = local.qrUrl, remainingSeconds = 120)) }
                        local.accept { address, sendLink ->
                            currentCoroutineContext().ensureActive()
                            if (!current()) throw CancellationException()
                            val active = ShyniClient(address, deviceId = deviceId)
                            mutableState.update { it.copy(server = address) }
                            val result = awaitTvPairing(active, deviceName,
                                qrUrlForNonce = { nonce -> tvLoginQrUrl(address, nonce).also(sendLink) },
                                onState = { status -> if (current()) mutableState.update { it.copy(tvQrLogin =
                                    if (status.phase == TvQrLoginPhase.WAITING) status.copy(qrUrl = null,
                                        message = "휴대폰에서 TV 연결을 승인해 주세요.") else status) } })
                            currentCoroutineContext().ensureActive()
                            if (!current()) throw CancellationException()
                            active to result
                        }
                    }
                }
                if (!current()) return@launch
                tvQrLoginJob = null
                tvQrLoginRevision++
                mutableState.update { it.copy(tvQrLogin = TvQrLoginState()) }
                val (active, result) = accepted
                active.token = result.token
                client = active
                launchRequest { acceptLogin(active, result) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (current() && mutableState.value.tvQrLogin.phase !in setOf(TvQrLoginPhase.ERROR, TvQrLoginPhase.EXPIRED))
                    mutableState.update { it.copy(tvQrLogin = if (error is LocalPairingExpired)
                        TvQrLoginState(phase = TvQrLoginPhase.EXPIRED) else TvQrLoginState(phase = TvQrLoginPhase.ERROR,
                            message = "TV와 휴대폰을 같은 네트워크에 연결하고 다시 시도하세요.")) }
            } finally {
                if (generation == tvQrLoginRevision) tvQrLoginJob = null
            }
        }
    }

    /** A scan exchanges only the current server origin; approval still needs an explicit tap. */
    fun receiveLocalTvQr(value: String) {
        val local = parseLocalTvQr(value) ?: return
        val active = client ?: return
        val accountToken = active.token ?: return
        if (!mutableState.value.loggedIn) return
        dismissTvLoginApproval()
        val generation = ++tvApprovalRevision
        tvApprovalJob = viewModelScope.launch {
            try {
                val link = connectLocalTv(local, active.server)
                currentCoroutineContext().ensureActive()
                if (generation == tvApprovalRevision && active === client && active.token == accountToken && mutableState.value.loggedIn) {
                    tvApprovalJob = null
                    receiveTvLoginLink(link)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                if (generation == tvApprovalRevision && active === client && mutableState.value.loggedIn) {
                    android.widget.Toast.makeText(getApplication(), "TV 연결에 실패했습니다. 같은 네트워크인지 확인하고 새 QR을 스캔하세요.",
                        android.widget.Toast.LENGTH_LONG).show()
                }
            } finally {
                local.secret.fill(0)
                if (generation == tvApprovalRevision) tvApprovalJob = null
            }
        }
    }

    fun cancelTvQrLogin() {
        if (tvQrLoginJob == null && mutableState.value.tvQrLogin.phase == TvQrLoginPhase.IDLE) return
        tvQrLoginRevision++
        tvQrLoginJob?.cancel()
        tvQrLoginJob = null
        mutableState.update { it.copy(tvQrLogin = TvQrLoginState()) }
    }

    /** A scanned link only stages an explicit phone confirmation; it never approves by itself. */
    fun receiveTvLoginLink(link: TvLoginLink) {
        val checked = runCatching { parseTvLoginLink(tvLoginQrUrl(link.server, link.nonce)) }.getOrNull() ?: return
        if (mutableState.value.restoringSession) {
            startupTvLoginLink = checked
            return
        }
        cancelTvQrLogin()
        dismissTvLoginApproval()
        if (!mutableState.value.loggedIn) {
            requestJob?.cancel(); revision++
            client?.clearSpoilerGrant()
            client = null
            mutableState.update { it.copy(server = checked.server, totpChallenge = null, busy = false, error = null) }
        }
        mutableState.update { it.copy(tvLoginApproval = TvLoginApprovalState(checked,
            android.os.SystemClock.elapsedRealtime() + 120_000L)) }
    }

    fun dismissTvLoginApproval() {
        tvApprovalRevision++
        tvApprovalJob?.cancel()
        tvApprovalJob = null
        mutableState.update { it.copy(tvLoginApproval = null) }
    }

    fun approveTvLogin() {
        val pending = mutableState.value.tvLoginApproval?.takeUnless { it.busy || it.approved } ?: return
        val active = client ?: return
        if (!mutableState.value.loggedIn) return
        if (!sameTvLoginServer(active.server, pending.link.server)) {
            mutableState.update { it.copy(tvLoginApproval = pending.copy(error = "QR 코드의 서버와 현재 로그인한 서버가 다릅니다.")) }
            return
        }
        if (android.os.SystemClock.elapsedRealtime() >= pending.expiresAtMs) {
            mutableState.update { it.copy(tvLoginApproval = pending.copy(error = "QR 코드가 만료되었습니다. TV에서 새 코드를 만들어 주세요.")) }
            return
        }
        val accountToken = active.token
        val generation = ++tvApprovalRevision
        mutableState.update { it.copy(tvLoginApproval = pending.copy(busy = true, error = null)) }
        fun current(): Boolean = generation == tvApprovalRevision && active === client &&
            active.token == accountToken && mutableState.value.loggedIn &&
            mutableState.value.tvLoginApproval?.link == pending.link
        tvApprovalJob = viewModelScope.launch {
            try {
                kotlinx.coroutines.withTimeout(20_000L) { active.approveTvPairing(pending.link.nonce) }
                currentCoroutineContext().ensureActive()
                if (current()) mutableState.update { it.copy(tvLoginApproval = pending.copy(approved = true)) }
            } catch (cancel: CancellationException) {
                if (cancel is kotlinx.coroutines.TimeoutCancellationException && current()) {
                    mutableState.update { it.copy(tvLoginApproval = pending.copy(error = "응답이 지연됩니다. TV의 연결 상태를 확인하고 새 코드로 다시 시도하세요.")) }
                } else throw cancel
            } catch (_: Exception) {
                if (current()) mutableState.update { it.copy(tvLoginApproval = pending.copy(
                    error = "TV 연결을 승인하지 못했습니다. 로그인 상태를 확인하고 TV에서 새 코드를 만들어 주세요.")) }
            } finally {
                if (generation == tvApprovalRevision) tvApprovalJob = null
            }
        }
    }

    private suspend fun acceptLogin(active: ShyniClient, result: LoginOutcome) {
        when (result) {
            is LoginOutcome.NeedsTotp -> mutableState.update { it.copy(totpChallenge = result.challenge) }
            is LoginOutcome.Success -> {
                clearContinueSelection()
                activateHomeSnapshot(active)
                sessionStore.save(active.server, result.token, result.userName)
                settings.edit().putString("server", active.server).apply()
                mutableState.update { it.copy(loggedIn = true, userName = result.userName,
                    server = active.server, totpChallenge = null, library = null, detailStack = emptyList()) }
                loadHome(active)
            }
        }
    }

    fun submitTotp(code: String) {
        val challenge = mutableState.value.totpChallenge ?: return
        val active = client ?: return
        launchRequest { acceptLogin(active, active.completeTotp(challenge, code)) }
    }

    fun cancelTotp() {
        cancelTvQrLogin()
        cancelDetailDiscoveryJobs(clear = true)
        requestJob?.cancel(); revision++
        client?.clearSpoilerGrant()
        clearSpoilerUi()
        clearContinueSelection()
        client = null
        mutableState.update { it.copy(totpChallenge = null, busy = false, error = null) }
    }

    private suspend fun loadHome(active: ShyniClient, refreshUserName: Boolean = false,
        recoverStartup: Boolean = false,
        allowHomeInteraction: Boolean = true,
        prioritizePrivateCatalog: Boolean = false,
        automatic: Boolean = false,
        reconcile: (AppState) -> AppState = { it }) {
        refreshSpoilerStatus()
        val startupWindow = recoverStartup || (automatic && serverSyncSchedule.recoveringStartup)
        var transientFailure = false
        serverSyncSchedule.started(android.os.SystemClock.elapsedRealtime(), catalog = true)
        var syncSucceeded = false
        var syncCancelled = false
        cancelRecentRetries()
        val homeRevision = ++homeRefreshRevision
        val navigationRevision = revision
        val accessRevision = spoilerRevision
        val grantRevision = SpoilerAccessRegistry.changes.value
        val homeAccountToken = active.token
        // The collector can be scheduled after this fetch. Do not snapshot old
        // private rows under a new grant while waiting for it.
        enterPrivateHomeScope(active, grantRevision)
        val previousContinue = mutableState.value.continueItems
        val previousRecent = mutableState.value.recentItems
        val previousOwnerMatches = continueOwner?.matches(active, homeAccountToken) == true
        val previousRecentOwnerMatches = recentOwner?.matches(active, homeAccountToken) == true
        val knownPrivateIds = if (privateViewOwner?.matches(active, homeAccountToken) == true)
            knownPrivateViewIds.toSet() else emptySet()
        val prioritizingPrivate = prioritizePrivateCatalog && active.spoilerUnlocked
        // PIN entry already has a same-account public catalog. Reuse only those names so a
        // fresh private catalog need not wait for an unrelated public refresh to be shown.
        var ordinary: List<Library>? = if (prioritizingPrivate)
            mutableState.value.libraries.filterNot { it.isSpoiler } else null
        var publicLibrariesLoaded = false
        // Until its replacement arrives, known private Views still exclude public duplicates.
        var privateLibraries = mutableState.value.libraries.filter { it.isSpoiler && active.spoilerUnlocked }
        var publicContinue: HomeContinueLoad? = null
        var privateContinue: HomeContinueLoad? = if (active.spoilerUnlocked) null else HomeContinueLoad.Success(emptyList())
        var publicRecent: Pair<List<MediaItem>, String?>? = null
        var privateRecent: List<MediaItem>? = if (active.spoilerUnlocked) null else emptyList()
        var publicRecentStatus = emptyMap<Int, RecentLibraryStatus>()
        var privateRecentStatus = emptyMap<Int, RecentLibraryStatus>()
        val publicRecentDenials = mutableSetOf<Int>()
        val privateRecentDenials = mutableSetOf<Int>()
        var publicRecentComplete = false
        var privateRecentComplete = !active.spoilerUnlocked
        var localResumeScheduleKey: String? = null
        fun canPublishHome(): Boolean {
            // Opening a library must not discard an independent unlock-time Home fetch.
            if (active !== client || active.token != homeAccountToken ||
                homeRevision != homeRefreshRevision || accessRevision != spoilerRevision ||
                !mutableState.value.loggedIn) return false
            // An expired grant can be noticed by a response before the expiry ticker.
            if (!active.spoilerUnlocked && mutableState.value.spoilerUnlocked) {
                clearSpoilerUi()
                return false
            }
            return true
        }
        suspend fun <T> privateCatalog(fallback: T, block: suspend () -> T): T = try { block() }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            if (error is ApiException && error.status == 401) throw error
            if (canPublishHome() && active.spoilerUnlocked &&
                grantRevision == SpoilerAccessRegistry.changes.value) mutableState.update {
                it.copy(spoilerError = "비공개 목록을 불러오지 못했습니다. 새로고침해 주세요.")
            }
            fallback
        }
        fun homeLibraries(): List<Library> {
            return homeLibrariesForGrant(ordinary.orEmpty(), privateLibraries, knownPrivateIds,
                active.spoilerUnlocked && accessRevision == spoilerRevision &&
                    grantRevision == SpoilerAccessRegistry.changes.value)
        }
        fun homeRecentStatus(): Map<Int, RecentLibraryStatus> = homeLibraries().associate { library ->
            val status = (if (library.isSpoiler) privateRecentStatus else publicRecentStatus)[library.id]
            val complete = if (library.isSpoiler) privateRecentComplete else publicRecentComplete
            library.id to (if (library.id in protectedRecentViews(listOf(library))) mutableState.value.recentLibraryStatus[library.id]
                ?: RecentLibraryStatus.ERROR else status ?: if (complete) RecentLibraryStatus.ERROR else RecentLibraryStatus.LOADING)
        }
        fun publishContinue() {
            val publicLoad = publicContinue ?: return
            if (!publicLibrariesLoaded || ordinary == null || !canPublishHome()) return
            val unlocked = active.spoilerUnlocked
            val continueItems = resolveHomeContinueWatching(publicLoad,
                privateContinue ?: HomeContinueLoad.Failure(transient = true), previousContinue,
                homeLibraries(), unlocked, sameAccountScope = active === client && mutableState.value.loggedIn,
                privateGrantUnchanged = accessRevision == spoilerRevision && grantRevision == SpoilerAccessRegistry.changes.value,
                previousOwnerMatches = previousOwnerMatches, deniedViewIds = homeDeniedViewIds)
            val continueError = homeContinueLoadError(publicLoad, privateContinue ?: HomeContinueLoad.Success(emptyList()))
            val visibleItems = mergeMultipartResumeHome(continueItems, multipartResumeHome.value,
                PlaybackCompletionSignals.scope(active.server, active.token), homeLibraries(), unlocked,
                SpoilerAccessRegistry.changes.value, homeDeniedViewIds)
            if (selectedContinueIdentity != null && visibleItems.none { continueIdentity(it) == selectedContinueIdentity }) {
                clearContinueSelection(clearCache = false)
            }
            continueOwner = HomeContinueOwner(active, homeAccountToken)
            mutableState.update { state ->
                val selected = visibleItems.firstOrNull { continueIdentity(it) == selectedContinueIdentity }
                reconcile(state.copy(continueItems = continueItems, spoilerUnlocked = unlocked,
                    continueLoading = false, continueError = continueError,
                    continueDetails = selected?.let { row -> state.continueDetails?.let { continueMetadata(row, it) } },
                    error = if (navigationRevision == revision && !state.searchOpen && state.library == null && state.detailStack.isEmpty())
                        listOfNotNull(publicRecent?.second, continueError).distinct().joinToString("\n").ifBlank { null } else state.error))
            }
            saveHomeSnapshot()
            val authorizedLibraries = homeLibraries()
            val scheduleKey = "$grantRevision:" + authorizedLibraries.sortedWith(compareBy<Library> { it.id }.thenBy { it.isSpoiler })
                .joinToString("|") { "${it.id}:${it.type}:${it.isSpoiler}" }
            if (localResumeScheduleKey != scheduleKey) {
                localResumeScheduleKey = scheduleKey
                scheduleMultipartResumeHome(active, homeRevision, grantRevision, authorizedLibraries, homeDeniedViewIds.toSet(), automatic)
            }
        }
        fun publishRecent() {
            val publicLoad = publicRecent ?: return
            if (!publicLibrariesLoaded || ordinary == null || !canPublishHome()) return
            val privateGrantCurrent = active.spoilerUnlocked && accessRevision == spoilerRevision &&
                grantRevision == SpoilerAccessRegistry.changes.value
            val retainedPrivate = if (previousRecentOwnerMatches && privateGrantCurrent)
                previousRecent.filter { it.isSpoiler } else emptyList()
            val rows = visibleContinueWatching(publicLoad.first,
                if (privateGrantCurrent) privateRecent ?: retainedPrivate else emptyList(),
                homeLibraries(), privateGrantCurrent).map(::collectionWatchState)
            recentOwner = HomeContinueOwner(active, homeAccountToken)
            mutableState.update { state -> reconcile(state.copy(recentItems =
                mergeRetriedHomeRecent(rows, state.recentItems, homeLibraries(), protectedRecentViews(homeLibraries())),
                recentLibraryStatus = homeRecentStatus(),
                recentLoading = !publicRecentComplete || !privateRecentComplete,
                error = if (navigationRevision == revision && !state.searchOpen && state.library == null && state.detailStack.isEmpty())
                    listOfNotNull(publicLoad.second, state.continueError).distinct().joinToString("\n").ifBlank { null } else state.error)) }
            saveHomeSnapshot()
        }
        fun publishLibraries() {
            if (ordinary == null || !canPublishHome()) return
            mutableState.update { reconcileHomeLibraryAccess(it, homeLibraries()).copy(recentLibraryStatus = homeRecentStatus()) }
            saveHomeSnapshot()
            // A new private catalog can disqualify a previously known public View.
            publishContinue()
            publishRecent()
        }
        mutableState.update { it.copy(homeLoading = allowHomeInteraction, continueLoading = true,
            continueError = null, recentLoading = true, spoilerLibrariesLoading = active.spoilerUnlocked,
            recentLibraryStatus = it.libraries.associate { library -> library.id to RecentLibraryStatus.LOADING }) }
        try {
            coroutineScope {
                // Enqueue the requested private names before public shelves occupy the catalog lane.
                val priorityPrivate = if (prioritizingPrivate)
                    startPriorityHomeCatalog { active.spoilerLibraries() } else null
                val publicLibraries = async {
                    val allowed = try { active.libraries(recoverStartup).filterNot { it.isSpoiler } }
                    catch (error: ApiException) {
                        if (error.status == 403 && canPublishHome()) {
                            ordinary = emptyList()
                            publicLibrariesLoaded = true
                            publishLibraries()
                        }
                        throw error
                    }
                    allowed.also {
                        if (canPublishHome()) {
                            ordinary = it
                            publicLibrariesLoaded = true
                            publishLibraries()
                        }
                    }
                }
                loadHomeSections(
                    loadContinue = {
                        publicContinue = try { HomeContinueLoad.Success(active.continueWatching(recoverStartup)) }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) {
                            if (error.isTransientHomeFailure()) transientFailure = true
                            failedHomeContinueLoad(error)
                        }
                        publicLibraries.await()
                        publishContinue()
                    },
                    loadRecent = {
                        val libraries = publicLibraries.await()
                        publicRecent = try {
                            active.recentlyAdded(libraries, recoverStartup = recoverStartup, onArtworkReady = { update ->
                                withContext(Dispatchers.Main.immediate) {
                                    if (canPublishHome()) {
                                        denyRecentLibraries(update.deniedViewIds - publicRecentDenials)
                                        publicRecentDenials.addAll(update.deniedViewIds)
                                        if (update.transientViewIds.isNotEmpty()) transientFailure = true
                                        publicRecentStatus = update.startupStatuses(startupWindow)
                                        publicRecent = mergeHomeRecent(update.items, previousRecent, libraries,
                                            update.retainViewIds, previousRecentOwnerMatches) to null
                                        publishRecent()
                                    }
                                }
                            }) to null
                        }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) {
                            if (error is ApiException && error.status == 401) throw error
                            if (error.isTransientHomeFailure()) transientFailure = true
                            if (error is ApiException && error.status == 403 && canPublishHome()) {
                                denyRecentLibraries(libraries.map { it.id }.toSet())
                                publicRecentStatus = libraries.associate { it.id to RecentLibraryStatus.ERROR }
                            }
                            // Already completed shelves belong to this request;
                            // a slow/failed sibling must not erase them.
                            (if (error is ApiException && error.status == 403) emptyList() else publicRecent?.first.orEmpty()) to
                                "최근 추가된 작품을 불러오지 못했습니다."
                        }
                        publicRecentComplete = true
                        publishRecent()
                    },
                    loadSupplemental = {
                        coroutineScope {
                            if (refreshUserName) launch {
                                val name = try { withTimeoutOrNull(5_000) { active.me() } }
                                catch (cancel: CancellationException) { throw cancel }
                                catch (error: Exception) {
                                    if (error is ApiException && error.status == 401) throw error
                                    null
                                }
                                if (name != null && canPublishHome()) mutableState.update { it.copy(userName = name) }
                            }
                            if (active.spoilerUnlocked) launch privateCatalogLoad@ {
                                val loadedPrivateLibraries = privateCatalog(emptyList()) {
                                    if (priorityPrivate != null) priorityPrivate.await().getOrThrow()
                                    else active.spoilerLibraries()
                                }
                                if (!canPublishHome()) return@privateCatalogLoad
                                mutableState.update { it.copy(spoilerLibrariesLoading = false) }
                                // A late response from a replaced grant cannot populate the picker.
                                if (grantRevision != SpoilerAccessRegistry.changes.value) return@privateCatalogLoad
                                privateLibraries = loadedPrivateLibraries
                                rememberPrivateViews(active, privateLibraries)
                                publishLibraries()
                                if (privateLibraries.isEmpty()) {
                                    privateContinue = HomeContinueLoad.Success(emptyList())
                                    privateRecent = emptyList()
                                    privateRecentComplete = true
                                    publishContinue(); publishRecent()
                                } else loadHomeSections(
                                    loadContinue = {
                                        privateContinue = try { HomeContinueLoad.Success(active.spoilerContinueWatching()) }
                                        catch (cancel: CancellationException) { throw cancel }
                                        catch (error: Exception) { failedHomeContinueLoad(error) }
                                        publishContinue()
                                    },
                                    loadRecent = {
                                        privateCatalog(Unit) {
                                            privateRecent = try {
                                                active.recentlyAdded(privateLibraries, onArtworkReady = { update ->
                                                    withContext(Dispatchers.Main.immediate) {
                                                        if (canPublishHome() && active.spoilerUnlocked &&
                                                            grantRevision == SpoilerAccessRegistry.changes.value) {
                                                            denyRecentLibraries(update.deniedViewIds - privateRecentDenials)
                                                            privateRecentDenials.addAll(update.deniedViewIds)
                                                            privateRecentStatus = update.statuses
                                                            privateRecent = mergeHomeRecent(update.items, previousRecent, privateLibraries,
                                                                update.retainViewIds, previousRecentOwnerMatches &&
                                                                    grantRevision == SpoilerAccessRegistry.changes.value)
                                                            publishRecent()
                                                        }
                                                    }
                                                })
                                            } catch (error: ApiException) {
                                                // An explicit private denial is not a transient
                                                // slow shelf; do not retain its earlier rows.
                                                if (error.status == 403) {
                                                    privateRecent = emptyList()
                                                    if (canPublishHome()) {
                                                        denyRecentLibraries(privateLibraries.map { it.id }.toSet())
                                                        privateRecentStatus = privateLibraries.associate { it.id to RecentLibraryStatus.ERROR }
                                                    }
                                                }
                                                throw error
                                            }
                                        }
                                        privateRecent = privateRecent.orEmpty()
                                        privateRecentComplete = true
                                        publishRecent()
                                    },
                                )
                            }
                        }
                    },
                )
            }
            syncSucceeded = publicContinue is HomeContinueLoad.Success && privateContinue is HomeContinueLoad.Success &&
                publicRecent?.second == null && homeRecentStatus().values.none { it == RecentLibraryStatus.ERROR }
        } catch (cancel: CancellationException) {
            // Leaving the screen is not a server failure; the automatic time budget is.
            syncCancelled = cancel !is kotlinx.coroutines.TimeoutCancellationException
            if (!syncCancelled) transientFailure = true
            throw cancel
        } catch (error: Exception) {
            transientFailure = error.isTransientHomeFailure()
            if (canPublishHome()) mutableState.update { it.copy(continueError = "이어보기를 불러오지 못했습니다. 새로고침해 주세요.") }
            throw error
        } finally {
            if (active === client && homeRevision == homeRefreshRevision) {
                if (!syncCancelled) serverSyncSchedule.finished(android.os.SystemClock.elapsedRealtime(), catalog = true,
                    success = syncSucceeded, startupFailure = startupWindow && transientFailure)
                mutableState.update { state ->
                    val recovering = !syncCancelled && startupWindow && serverSyncSchedule.recoveringStartup
                    state.copy(homeLoading = false, continueLoading = false, recentLoading = false,
                        recentLibraryStatus = state.recentLibraryStatus.mapValues { (id, status) ->
                            val pending = recovering && state.libraries.any { it.id == id && !it.isSpoiler }
                            if (status == RecentLibraryStatus.LOADING && id !in recentRetryOwners && !pending)
                                RecentLibraryStatus.ERROR else status
                        },
                        spoilerLibrariesLoading = false)
                }
            }
        }
    }

    private fun cancelRecentRetries() {
        val jobs = recentRetryJobs.values.toList()
        recentRetryOwners.clear()
        recentRetryJobs.clear()
        recentRetryScopes.clear()
        homeDeniedViewIds.clear()
        jobs.forEach { it.cancel() }
        mutableState.update { state -> state.copy(recentLibraryStatus = state.recentLibraryStatus.mapValues { (_, status) ->
            if (status == RecentLibraryStatus.LOADING) RecentLibraryStatus.ERROR else status
        }) }
    }

    private fun protectedRecentViews(libraries: List<Library>): Set<Int> = libraries.filter { library ->
        recentRetryScopes[library.id]?.let { it.type == library.type && it.isSpoiler == library.isSpoiler } == true
    }.map { it.id }.toSet()

    private fun denyRecentLibraries(ids: Set<Int>) {
        if (ids.isEmpty()) return
        homeDeniedViewIds.addAll(ids)
        val libraries = mutableState.value.libraries
        ids.forEach { id ->
            recentRetryOwners.remove(id)
            // Fence an explicit denial against an older full-load response too.
            // A new refresh or user retry starts a new authorization attempt.
            val library = libraries.firstOrNull { it.id == id }
            if (library == null) recentRetryScopes.remove(id) else recentRetryScopes[id] = library
            recentRetryJobs.remove(id)?.cancel()
        }
        continueDetailsCache.keys.removeAll { it.libraryId in ids }
        if (selectedContinueIdentity?.libraryId in ids) clearContinueSelection(clearCache = false)
        mutableState.update { state -> withoutDeniedHomeRows(state, ids).copy(
            recentLibraryStatus = state.recentLibraryStatus.mapValues { (id, status) ->
                if (id in ids) RecentLibraryStatus.ERROR else status
            }) }
        saveHomeSnapshot()
    }

    /** Retry only this authorized shelf, independently of navigation and sibling requests. */
    fun retryRecentLibrary(libraryId: Int) {
        val active = client ?: return
        val grantRevision = SpoilerAccessRegistry.changes.value
        enterPrivateHomeScope(active, grantRevision)
        val before = mutableState.value
        val library = before.libraries.firstOrNull { it.id == libraryId && it.id > 0 && it.type in setOf("movie", "tv") } ?: return
        if (!before.loggedIn || (library.isSpoiler && (!before.spoilerUnlocked || !active.spoilerUnlocked))) return
        val account = active.token
        val previousOwnerMatches = recentOwner?.matches(active, account) == true
        val homeRevision = homeRefreshRevision
        val owner = ++recentRetryRevision
        recentRetryJobs.remove(libraryId)?.cancel()
        recentRetryOwners[libraryId] = owner
        recentRetryScopes[libraryId] = library
        fun current(): Boolean {
            val state = mutableState.value
            return active === client && active.token == account && state.loggedIn &&
                homeRevision == homeRefreshRevision && recentRetryOwners[libraryId] == owner &&
                state.libraries.any { it.id == library.id && it.type == library.type && it.isSpoiler == library.isSpoiler } &&
                (!library.isSpoiler || (state.spoilerUnlocked && active.spoilerUnlocked &&
                    grantRevision == SpoilerAccessRegistry.changes.value))
        }
        mutableState.update { it.copy(recentLibraryStatus = it.recentLibraryStatus + (libraryId to RecentLibraryStatus.LOADING)) }
        recentRetryJobs[libraryId] = viewModelScope.launch {
            try {
                active.recentlyAdded(listOf(library), onArtworkReady = { update ->
                    withContext(Dispatchers.Main.immediate) {
                        if (current()) {
                            if (libraryId in update.deniedViewIds) {
                                denyRecentLibraries(setOf(libraryId))
                                return@withContext
                            }
                            if (update.statuses[libraryId] in setOf(RecentLibraryStatus.READY, RecentLibraryStatus.EMPTY))
                                homeDeniedViewIds.remove(libraryId)
                            val rows = mergeHomeRecent(update.items, before.recentItems, listOf(library),
                                update.retainViewIds, previousOwnerMatches).map(::collectionWatchState)
                            recentOwner = HomeContinueOwner(active, account)
                            mutableState.update { state -> state.copy(
                                recentItems = mergeRetriedHomeRecent(state.recentItems, rows, state.libraries, setOf(libraryId)),
                                recentLibraryStatus = state.recentLibraryStatus +
                                    (libraryId to (update.statuses[libraryId] ?: RecentLibraryStatus.ERROR))) }
                            saveHomeSnapshot()
                        }
                    }
                })
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (current() && error is ApiException && error.status == 401) {
                    expireSession()
                    return@launch
                }
                if (current()) mutableState.update { state ->
                    val denied = error is ApiException && error.status in setOf(401, 403)
                    state.copy(recentItems = if (denied) state.recentItems.filterNot { it.libraryId == libraryId } else state.recentItems,
                        recentLibraryStatus = state.recentLibraryStatus + (libraryId to
                            if (!denied && state.recentLibraryStatus[libraryId] in setOf(RecentLibraryStatus.READY, RecentLibraryStatus.EMPTY))
                                state.recentLibraryStatus.getValue(libraryId) else RecentLibraryStatus.ERROR))
                }
            } finally {
                if (recentRetryOwners[libraryId] == owner) {
                    if (!current()) recentRetryScopes.remove(libraryId)
                    if (current()) mutableState.update { state -> state.copy(recentLibraryStatus = state.recentLibraryStatus +
                        (libraryId to (state.recentLibraryStatus[libraryId]?.takeUnless { it == RecentLibraryStatus.LOADING }
                            ?: RecentLibraryStatus.ERROR))) }
                    recentRetryOwners.remove(libraryId)
                    recentRetryJobs.remove(libraryId)
                }
            }
        }
    }

    fun requestSpoilerUnlock() {
        mutableState.update { spoilerUnlockPromptState(it, hasClient = client != null) }
        if (mutableState.value.spoilerPromptOpen) refreshSpoilerStatus(force = true)
    }

    fun dismissSpoilerUnlock() {
        cancelSpoilerStatusRefresh()
        spoilerJob?.cancel(); spoilerRevision++
        val clearPendingGrant = !mutableState.value.spoilerUnlocked
        mutableState.update { it.copy(spoilerPromptOpen = false, spoilerBusy = false, spoilerError = null) }
        if (clearPendingGrant) client?.clearSpoilerGrant()
    }

    fun unlockSpoiler(pin: String) {
        val active = client ?: return
        if (!mutableState.value.loggedIn || mutableState.value.spoilerBusy) return
        cancelSpoilerStatusRefresh()
        spoilerJob?.cancel()
        val current = ++spoilerRevision
        mutableState.update { it.copy(spoilerBusy = true, spoilerError = null) }
        spoilerJob = viewModelScope.launch {
            try {
                val status = active.unlockSpoiler(pin)
                if (active !== client || current != spoilerRevision || !mutableState.value.loggedIn) {
                    active.clearSpoilerGrant(); return@launch
                }
                check(status.unlocked && active.spoilerUnlocked)
                requestJob?.cancel(); revision++
                mutableState.update { it.copy(spoilerUnlocked = true, spoilerPromptOpen = false, spoilerBusy = false, searchHydrating = false,
                    spoilerAvailable = status.available, spoilerPinEnabled = status.pinEnabled != false, busy = false,
                    completedEpisodePending = null) }
                scheduleSpoilerExpiry(active)
                loadHome(active, prioritizePrivateCatalog = true)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (active === client && current == spoilerRevision) {
                    mutableState.update { it.copy(spoilerError = spoilerUnlockFailureMessage(error, active.spoilerUnlocked)) }
                }
            } finally {
                if (active === client && current == spoilerRevision) mutableState.update { it.copy(spoilerBusy = false) }
            }
        }
    }

    fun lockSpoiler() {
        val active = client
        spoilerJob?.cancel()
        // The client captures then clears its in-memory grant before suspending for server revocation.
        active?.let { viewModelScope.launch { runCatching { it.lockSpoiler() } } }
        active?.clearSpoilerGrant()
        clearSpoilerUi()
    }

    private fun scheduleSpoilerExpiry(active: ShyniClient) {
        spoilerExpiryJob?.cancel()
        spoilerExpiryJob = viewModelScope.launch {
            // Recheck the registry's monotonic deadline even when the wall clock changes.
            while (active === client && active.spoilerUnlocked) {
                delay((active.spoilerExpiresAtMs - System.currentTimeMillis()).coerceIn(100, 1000))
            }
            if (active === client && !active.spoilerUnlocked) clearSpoilerUi()
        }
    }

    /** Drop every private screen/result before a revoked grant can leave stale content visible. */
    private fun clearSpoilerUi() {
        cancelSpoilerStatusRefresh()
        clearLibraryIndex()
        multipartResumeHomeJob?.cancel(); multipartResumeHomeJob = null
        multipartResumeHome.value = multipartResumeHome.value?.let { snapshot ->
            snapshot.copy(cards = snapshot.cards.filterNot { it.isSpoiler })
        }
        cancelRecentRetries()
        cancelDetailDiscoveryJobs()
        detailVersionsOwner = null
        detailVersionsIdentity = null
        detailVersionsGrant = null
        detailVersionsSnapshot = null
        spoilerJob?.cancel(); spoilerJob = null; spoilerRevision++
        spoilerExpiryJob?.cancel(); spoilerExpiryJob = null
        requestJob?.cancel(); revision++
        collectionWatch.entries.removeAll { it.value.first.isSpoiler }
        privateHomeScope.reset()
        clearContinueSelection()
        mutableState.update(::withoutSpoilerContent)
        saveHomeSnapshot()
    }

    private fun cancelDetailDiscoveryJobs(clear: Boolean = false, keepLibraryIndex: Boolean = false) {
        clearLibraryIndex(keepEntries = keepLibraryIndex)
        dismissPlaybackResolution()
        relatedWorksRevision++; actorWorksRevision++
        relatedWorksJob?.cancel(); relatedWorksJob = null
        actorWorksJob?.cancel(); actorWorksJob = null
        mutableState.update { state -> state.copy(detailDiscovery = if (clear) emptyMap() else
            state.detailDiscovery.mapValues { it.value.withInterruptedLoads() }) }
    }

    private fun discoveryCurrent(active: ShyniClient, account: String?, grantRevision: Long, parent: MediaItem): Boolean {
        val snapshot = mutableState.value
        return active === client && active.token == account && snapshot.loggedIn &&
            SpoilerAccessRegistry.changes.value == grantRevision &&
            snapshot.detailStack.lastOrNull()?.item?.let(::detailDiscoveryKey) == detailDiscoveryKey(parent) &&
            (!parent.isSpoiler || (snapshot.spoilerUnlocked && active.spoilerUnlocked))
    }

    /** Essential detail and file-version jobs stay independent from optional discovery. */
    private fun loadDetailDiscovery(active: ShyniClient, detail: MediaDetails,
        reconcile: (AppState) -> AppState = { it }) {
        val parent = detail.item
        val key = detailDiscoveryKey(parent)
        if (active !== client || mutableState.value.detailStack.lastOrNull()?.item?.let(::detailDiscoveryKey) != key) return
        mutableState.update { state ->
            val frameKeys = state.detailStack.map { detailDiscoveryKey(it.item) }.toSet()
            val previous = state.detailDiscovery[key] ?: DetailDiscoveryState(parent)
            val current = if (previous.selectedActor != null && detail.castMembers.none { it.key == previous.selectedActor.key })
                previous.copy(selectedActor = null, actorItems = emptyList(), actorLoading = false, actorLoaded = false,
                    actorError = null, actorIncomplete = false, actorChecked = 0, actorTotal = null,
                    movieSearchAvailable = false, movieSearchRunning = false, movieSearchRetry = false)
                else previous
            state.copy(detailDiscovery = state.detailDiscovery.filterKeys { it in frameKeys } +
                (key to current.copy(parent = parent)))
        }
        val previous = mutableState.value.detailDiscovery[key] ?: return
        // Related-work retries are queued behind an active actor lookup as
        // well; they will be started when that foreground lookup finishes.
        if (!previous.actorLoading && !previous.relatedLoaded && !previous.relatedLoading && previous.relatedError == null) {
            val seriesParent = parent.type in setOf("show", "tv", "season", "episode")
            if (detail.castMembers.none { (it.tmdbId ?: 0) > 0 || (seriesParent && hasActorLocalIdentity(it)) }) {
                mutableState.update { state -> state.copy(detailDiscovery = state.detailDiscovery +
                    (key to (state.detailDiscovery[key] ?: previous).copy(relatedLoaded = true))) }
            } else {
                relatedWorksJob?.cancel()
                val requestRevision = ++relatedWorksRevision
                val account = active.token
                val grant = SpoilerAccessRegistry.changes.value
                val libraries = mutableState.value.libraries
                mutableState.update { state -> state.copy(detailDiscovery = state.detailDiscovery +
                    (key to (state.detailDiscovery[key] ?: previous).copy(relatedLoading = true, relatedError = null))) }
                relatedWorksJob = viewModelScope.launch {
                    fun current() = requestRevision == relatedWorksRevision && discoveryCurrent(active, account, grant, parent)
                    try {
                        var partialResult = false
                        val result = withTimeoutOrNull(20_000) {
                            active.relatedWorks(parent, detail.castMembers, libraries,
                                onIncomplete = { partialResult = true }) { partial ->
                                if (current()) mutableState.update { state ->
                                    if (!current()) return@update state
                                    val frame = state.detailDiscovery[key] ?: return@update state
                                    val rows = visibleDetailWorks(retainKnownDetailWatchState(partial, state), state.libraries,
                                        state.spoilerUnlocked && active.spoilerUnlocked).map(::collectionWatchState)
                                    reconcile(state.copy(detailDiscovery = state.detailDiscovery +
                                        (key to frame.copy(relatedItems = rows))))
                                }
                            }
                        }
                            ?: throw ApiException("관련 작품을 불러오지 못했습니다.")
                        if (!current()) return@launch
                        mutableState.update { state ->
                            val frame = state.detailDiscovery[key] ?: return@update state
                            val rows = visibleDetailWorks(retainKnownDetailWatchState(result, state), state.libraries,
                                state.spoilerUnlocked && active.spoilerUnlocked).map(::collectionWatchState)
                            reconcile(state.copy(detailDiscovery = state.detailDiscovery +
                                (key to frame.copy(relatedItems = rows, relatedLoading = false, relatedLoaded = true,
                                    relatedError = if (partialResult) "일부 관련 작품을 불러오지 못했습니다." else null))))
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        if (current()) {
                            if (error is ApiException && error.status == 401) {
                                mutableState.update { state ->
                                    val frame = state.detailDiscovery[key] ?: return@update state
                                    state.copy(detailDiscovery = state.detailDiscovery +
                                        (key to frame.copy(relatedItems = emptyList(), relatedLoading = false)))
                                }
                                launchRequest { throw error }
                            } else mutableState.update { state ->
                                val frame = state.detailDiscovery[key] ?: return@update state
                                val keepPartial = error !is ApiException || error.status !in setOf(401, 403)
                                state.copy(detailDiscovery = state.detailDiscovery + (key to frame.copy(
                                    relatedItems = if (keepPartial) frame.relatedItems else emptyList(),
                                    relatedError = if (keepPartial && frame.relatedItems.isNotEmpty())
                                        "일부 관련 작품을 불러오지 못했습니다." else "관련 작품을 불러오지 못했습니다.", relatedLoading = false)))
                            }
                        }
                    } finally {
                        if (requestRevision == relatedWorksRevision) {
                            relatedWorksJob = null
                            mutableState.update { state ->
                                val frame = state.detailDiscovery[key] ?: return@update state
                                state.copy(detailDiscovery = state.detailDiscovery + (key to frame.copy(relatedLoading = false)))
                            }
                        }
                    }
                }
            }
        }
        val selected = mutableState.value.detailDiscovery[key]?.takeIf {
            !it.actorLoaded && !it.actorLoading && it.actorError == null
        }?.selectedActor
        if (selected != null) selectDetailActor(selected, reconcile = reconcile)
    }

    fun retryRelatedWorks() {
        val active = client ?: return
        val detail = mutableState.value.detailStack.lastOrNull() ?: return
        val key = detailDiscoveryKey(detail.item)
        mutableState.update { state ->
            val frame = state.detailDiscovery[key] ?: return@update state
            state.copy(detailDiscovery = state.detailDiscovery + (key to frame.copy(relatedError = null, relatedLoaded = false)))
        }
        loadDetailDiscovery(active, detail)
    }

    fun selectDetailActor(actor: CastMember) {
        val snapshot = mutableState.value
        if (snapshot.busy && !snapshot.homeLoading) return
        selectDetailActor(actor) { it }
    }

    /** Movie detail scans are costly, and only run after an explicit request. */
    fun searchDetailActorMovies() {
        val snapshot = mutableState.value
        if (snapshot.busy && !snapshot.homeLoading) return
        val detail = snapshot.detailStack.lastOrNull() ?: return
        val frame = snapshot.detailDiscovery[detailDiscoveryKey(detail.item)] ?: return
        val selected = frame.selectedActor ?: return
        if (!frame.movieSearchAvailable || frame.actorLoading) return
        selectDetailActor(selected, searchMovies = true) { it }
    }

    fun cancelDetailActorMovieSearch() {
        val detail = mutableState.value.detailStack.lastOrNull() ?: return
        val key = detailDiscoveryKey(detail.item)
        val frame = mutableState.value.detailDiscovery[key] ?: return
        if (!frame.movieSearchRunning) return
        actorWorksRevision++
        actorWorksJob?.cancel()
        actorWorksJob = null
        mutableState.update { state ->
            val latest = state.detailDiscovery[key] ?: return@update state
            state.copy(detailDiscovery = state.detailDiscovery + (key to latest.copy(
                actorLoading = false, actorLoaded = true, actorChecked = 0, actorTotal = null,
                movieSearchAvailable = true, movieSearchRunning = false, movieSearchRetry = false)))
        }
        client?.let { loadDetailDiscovery(it, detail) }
    }

    private fun selectDetailActor(actor: CastMember, searchMovies: Boolean = false, reconcile: (AppState) -> AppState) {
        val active = client ?: return
        val snapshot = mutableState.value
        val detail = snapshot.detailStack.lastOrNull() ?: return
        val selected = detail.castMembers.firstOrNull { it.key == actor.key && it.canLoadWorks } ?: return
        val parent = detail.item
        if (!canDiscoverActorWorks(selected, parent, snapshot.libraries,
                snapshot.spoilerUnlocked && active.spoilerUnlocked)) return
        if (parent.isSpoiler && !active.spoilerUnlocked) { clearSpoilerUi(); return }
        val key = detailDiscoveryKey(parent)
        val frame = snapshot.detailDiscovery[key] ?: DetailDiscoveryState(parent)
        if (!searchMovies && frame.selectedActor?.key == selected.key &&
            (frame.actorLoading || (frame.actorLoaded && !frame.actorIncomplete))) return
        if (searchMovies && (frame.selectedActor?.key != selected.key || !frame.movieSearchAvailable || frame.actorLoading)) return
        val retained = if (searchMovies) frame.actorItems else emptyList()
        // An explicit actor selection is foreground work. Do not let optional
        // related-work searches occupy the same small catalog queue while it
        // runs. Keep any partial cards and resume discovery after it finishes.
        if (relatedWorksJob != null) {
            relatedWorksRevision++
            relatedWorksJob?.cancel()
            relatedWorksJob = null
            mutableState.update { state ->
                val current = state.detailDiscovery[key] ?: return@update state
                state.copy(detailDiscovery = state.detailDiscovery + (key to current.copy(relatedLoading = false)))
            }
        }
        actorWorksJob?.cancel()
        val requestRevision = ++actorWorksRevision
        val account = active.token
        val grant = SpoilerAccessRegistry.changes.value
        mutableState.update { state -> state.copy(detailDiscovery = state.detailDiscovery + (key to
            (state.detailDiscovery[key] ?: frame).copy(selectedActor = selected, actorItems = retained,
                actorLoading = true, actorLoaded = false, actorError = null, actorIncomplete = false,
                actorChecked = 0, actorTotal = null,
                currentLibraryOnly = false, tvLibrariesOnly = false,
                movieSearchAvailable = false, movieSearchRunning = searchMovies, movieSearchRetry = false))) }
        actorWorksJob = viewModelScope.launch {
            fun current() = requestRevision == actorWorksRevision && discoveryCurrent(active, account, grant, parent) &&
                mutableState.value.detailDiscovery[key]?.selectedActor?.key == selected.key
            data class Progress(val items: List<MediaItem>, val checked: Int, val total: Int)
            // Callbacks can arrive on a network worker; coalesce them and publish on the UI scope.
            val progressEvents = Channel<Progress>(Channel.CONFLATED)
            val progressJob = launch {
                for (progress in progressEvents) {
                    if (!current()) continue
                    mutableState.update { state ->
                        if (!current()) return@update state
                        val latest = state.detailDiscovery[key] ?: return@update state
                        if (!latest.actorLoading || progress.checked < latest.actorChecked) return@update state
                        val incoming = if (searchMovies) mergeActorWorks(retained, progress.items) else progress.items
                        val rows = visibleDetailWorks(retainKnownDetailWatchState(incoming, state), state.libraries,
                            state.spoilerUnlocked && active.spoilerUnlocked).map(::collectionWatchState)
                        reconcile(state.copy(detailDiscovery = state.detailDiscovery + (key to latest.copy(
                            actorItems = rows, actorChecked = progress.checked, actorTotal = progress.total))))
                    }
                }
            }
            try {
                val result = if (!hasActorLocalIdentity(selected))
                    withTimeoutOrNull(20_000L) { active.actorWorks(selected, parent, snapshot.libraries) }
                        ?: throw ApiException("배우의 작품을 불러오지 못했습니다.")
                else active.actorWorks(selected, parent, snapshot.libraries, allowLocalFallback = true,
                    scanMovieDetails = searchMovies, includeExtraMovieScan = searchMovies) { items, checked, total ->
                    progressEvents.trySend(Progress(items, checked, total))
                }
                if (!current()) return@launch
                mutableState.update { state ->
                    val latest = state.detailDiscovery[key] ?: return@update state
                    val incoming = if (searchMovies) mergeActorWorks(retained, result.items) else result.items
                    val rows = visibleDetailWorks(retainKnownDetailWatchState(incoming, state), state.libraries,
                        state.spoilerUnlocked && active.spoilerUnlocked).map(::collectionWatchState)
                    reconcile(state.copy(detailDiscovery = state.detailDiscovery + (key to latest.copy(actorItems = rows,
                        actorLoading = false, actorLoaded = true, actorError = null,
                        currentLibraryOnly = result.currentLibraryOnly, tvLibrariesOnly = result.tvLibrariesOnly,
                        actorIncomplete = result.incomplete,
                        movieSearchAvailable = result.movieSearchAvailable || (searchMovies && result.incomplete),
                        movieSearchRunning = false, movieSearchRetry = searchMovies && result.incomplete))))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (current()) {
                    if (error is ApiException && error.status == 401) launchRequest { throw error }
                    else mutableState.update { state ->
                        val latest = state.detailDiscovery[key] ?: return@update state
                        state.copy(detailDiscovery = state.detailDiscovery + (key to latest.copy(
                            actorLoading = false, actorLoaded = searchMovies,
                            movieSearchAvailable = searchMovies, movieSearchRunning = false, movieSearchRetry = searchMovies,
                            actorError = if (searchMovies) "영화 출연작을 불러오지 못했습니다." else "배우의 작품을 불러오지 못했습니다.")))
                    }
                }
            } finally {
                progressEvents.close()
                progressJob.cancel()
                if (requestRevision == actorWorksRevision) {
                    actorWorksJob = null
                    mutableState.update { state ->
                        val latest = state.detailDiscovery[key] ?: return@update state
                        state.copy(detailDiscovery = state.detailDiscovery + (key to latest.copy(
                            actorLoading = false, movieSearchRunning = false)))
                    }
                    // Resume only while this same account, grant and detail
                    // screen are still current. An error remains visible and is
                    // retried only by the user; navigation never restarts work.
                    val latest = mutableState.value.detailDiscovery[key]
                    if (current() && (latest?.actorLoaded == true || latest?.actorError != null))
                        loadDetailDiscovery(active, detail, reconcile)
                }
            }
        }
    }

    fun cancelContinuePrefetch() = continueVersions.clear()

    private fun scheduleContinuePrefetch(active: ShyniClient, source: MediaItem) {
        val account = active.token
        if (account.isNullOrBlank() || !source.playable || source.id <= 0 || source.libraryId <= 0 ||
            (source.viewItemId ?: 0) <= 0) return cancelContinuePrefetch()
        val key = continueIdentity(source)
        val owner = PlaybackVersionsOwner.capture(active, source, SpoilerAccessRegistry.changes.value)
        continueVersions.select(owner, isCurrent = {
            val now = mutableState.value
            active === client && now.loggedIn && now.library == null && !now.searchOpen && now.detailStack.isEmpty() &&
                now.playback == null && now.playbackResolution == null && (!now.busy || now.homeLoading) &&
                selectedContinueIdentity == key && (!source.isSpoiler || (now.spoilerUnlocked && active.spoilerUnlocked)) &&
                visibleHomeContinue(now).firstOrNull { continueIdentity(it) == key }?.let {
                    PlaybackVersionsOwner.capture(active, it, SpoilerAccessRegistry.changes.value)
                } == owner
        }, canStart = {
            val app = getApplication<Application>()
            when (currentPlaybackNetwork(app)) {
                PlaybackNetwork.WIFI, PlaybackNetwork.OTHER -> runCatching {
                    app.getSystemService(android.net.ConnectivityManager::class.java)?.isActiveNetworkMetered == false
                }.getOrDefault(false)
                else -> false
            }
        }) { active.versions(source, expectedToken = account) }
    }

    /** Hover/focus enriches the hero independently of navigation and playback requests. */
    fun selectContinueItem(item: MediaItem) {
        val active = client ?: return
        val snapshot = mutableState.value
        if (!snapshot.loggedIn || !item.playable) return
        if (item.isSpoiler && !active.spoilerUnlocked) { clearSpoilerUi(); return }
        val key = continueIdentity(item)
        val source = visibleHomeContinue(snapshot).firstOrNull { continueIdentity(it) == key } ?: return
        scheduleContinuePrefetch(active, source)
        if (selectedContinueIdentity == key &&
            (continueDetailsJob?.isActive == true || key in continueDetailsCache)) {
            snapshot.continueDetails?.let { details ->
                mutableState.update { it.copy(continueDetails = continueMetadata(source, details)) }
            }
            return
        }
        continueDetailsJob?.cancel()
        continueDetailsJob = null
        val current = ++continueDetailsRevision
        selectedContinueIdentity = key
        val cached = continueDetailsCache.remove(key)?.also { continueDetailsCache[key] = it }
        mutableState.update { it.copy(continueDetails = cached?.let { details -> continueMetadata(source, details) } ?: source) }
        if (cached != null) return
        continueDetailsJob = viewModelScope.launch {
            try {
                // A quick swipe/focus change should not send metadata work to a busy server.
                delay(180)
                if (active !== client || current != continueDetailsRevision || selectedContinueIdentity != key) return@launch
                val details = active.details(source).item
                if (active !== client || current != continueDetailsRevision || selectedContinueIdentity != key) return@launch
                val now = mutableState.value
                if (source.isSpoiler && (!now.spoilerUnlocked || !active.spoilerUnlocked)) {
                    clearSpoilerUi(); return@launch
                }
                val latest = visibleHomeContinue(now).firstOrNull { continueIdentity(it) == key }
                    ?.takeIf { now.loggedIn } ?: return@launch
                // Detail routes may fill missing optional view IDs, but cannot change the selected work.
                if (details.id != source.id || details.libraryId != source.libraryId || details.type != source.type ||
                    (source.viewItemId != null && details.viewItemId != null && details.viewItemId != source.viewItemId)) return@launch
                val enriched = continueMetadata(latest, details)
                continueDetailsCache.remove(key)
                continueDetailsCache[key] = enriched
                while (continueDetailsCache.size > 5) continueDetailsCache.remove(continueDetailsCache.keys.first())
                mutableState.update { it.copy(continueDetails = enriched) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // The original row remains useful while metadata is unavailable.
            }
        }
    }

    /** Keep current progress and row identity when reusing cached descriptive metadata. */
    private fun continueMetadata(source: MediaItem, details: MediaItem) = source.copy(
        title = details.title.ifBlank { source.title },
        summary = details.summary.ifBlank { source.summary },
        poster = details.poster ?: source.poster,
        backdrop = details.backdrop ?: source.backdrop,
        thumbnail = details.thumbnail ?: source.thumbnail,
        durationMs = details.durationMs.takeIf { it > 0 } ?: source.durationMs,
        seasonNumber = details.seasonNumber ?: source.seasonNumber,
        episodeNumber = details.episodeNumber ?: source.episodeNumber,
        showId = details.showId ?: source.showId,
        showTitle = details.showTitle ?: source.showTitle,
        displaySubtitle = details.displaySubtitle ?: source.displaySubtitle,
    )

    private fun clearContinueSelection(clearCache: Boolean = true) {
        cancelContinuePrefetch()
        continueDetailsJob?.cancel()
        continueDetailsJob = null
        continueDetailsRevision++
        selectedContinueIdentity = null
        if (clearCache) continueDetailsCache.clear()
        mutableState.update { it.copy(continueDetails = null) }
    }

    /** Publish poster rows before optional history, only into the navigation that requested them. */
    private fun libraryPagePublisher(active: ShyniClient, owner: AppState,
        prefix: List<MediaItem> = emptyList(), reconcile: (AppState) -> AppState = { it }): suspend (MediaPage) -> Unit {
        val navigation = revision
        val account = active.token
        val accessRevision = SpoilerAccessRegistry.changes.value
        return { page ->
            withContext(Dispatchers.Main.immediate) {
                currentCoroutineContext().ensureActive()
                val current = mutableState.value
                val library = owner.library
                if (active !== client || active.token != account || navigation != revision || !current.loggedIn ||
                    library == null || current.library != library || current.query != owner.query ||
                    current.librarySort != owner.librarySort || current.libraryContentType != owner.libraryContentType ||
                    current.libraryBrowseRevision != owner.libraryBrowseRevision ||
                    current.libraryStartOffset != owner.libraryStartOffset || current.searchOpen ||
                    current.detailStack.isNotEmpty() ||
                    ((library.isSpoiler || page.items.any { it.isSpoiler }) &&
                        (accessRevision != SpoilerAccessRegistry.changes.value ||
                            !current.spoilerUnlocked || !active.spoilerUnlocked))) {
                    throw CancellationException("목록 요청이 종료되었습니다.")
                }
                // Use the original prefix for both stages. Appending the final page to its
                // preliminary copy would keep unknown badges and incorrectly end pagination.
                val displayed = if (prefix.isEmpty()) page else appendLibraryPage(prefix, page, owner.libraryStartOffset)
                mutableState.update { reconcile(it.copy(items = displayed.items.map(::collectionWatchState), total = displayed.total)) }
                // The complete catalog is cached before this first publication. Build the
                // resident rail once from that snapshot, without another catalog download.
                ensureLibraryIndex()
            }
        }
    }

    fun ensureLibraryIndex(refresh: Boolean = false) {
        val active = client ?: return
        val owner = mutableState.value
        val library = owner.library ?: return
        if (!owner.loggedIn || (owner.libraryIndex != null && !libraryIndexNeedsRefresh) ||
            owner.searchOpen || owner.detailStack.isNotEmpty()) return
        if (library.isSpoiler && (!owner.spoilerUnlocked || !active.spoilerUnlocked)) { clearSpoilerUi(); return }
        val request = ++libraryIndexRequest
        libraryIndexNeedsRefresh = false
        val account = active.token
        val grant = SpoilerAccessRegistry.changes.value
        fun current(): Boolean {
            val state = mutableState.value
            return request == libraryIndexRequest && active === client && account == active.token &&
                state.loggedIn && state.library == library &&
                state.libraryContentType == owner.libraryContentType && !state.searchOpen && state.detailStack.isEmpty() &&
                grant == SpoilerAccessRegistry.changes.value &&
                (!library.isSpoiler || (state.spoilerUnlocked && active.spoilerUnlocked))
        }
        val previousEntries = owner.libraryIndex?.entries.orEmpty()
        mutableState.update { it.copy(libraryIndex = LibraryTitleIndexState(entries = previousEntries, loading = true)) }
        libraryIndexJob = viewModelScope.launch {
            try {
                val entries = withTimeoutOrNull(15_000L) { active.libraryTitleIndex(library, owner.libraryContentType,
                    refresh = refresh || owner.librarySort != LibrarySort.TITLE_ASC || owner.query.isNotBlank()) }
                    ?: throw ApiException("인덱스 조회가 지연됩니다. 잠시 후 다시 시도해 주세요.")
                if (current()) mutableState.update { it.copy(libraryIndex = LibraryTitleIndexState(entries = entries)) }
            } catch (cancel: CancellationException) { throw cancel }
              catch (error: Exception) {
                if (current()) {
                    if (error is ApiException && error.status == 401) expireSession()
                    else if (error is ApiException && error.status == 403 && library.isSpoiler) clearSpoilerUi()
                    else mutableState.update { it.copy(libraryIndex = LibraryTitleIndexState(entries = previousEntries,
                        error = "인덱스를 불러오지 못했습니다. 다시 시도해 주세요.")) }
                }
            }
        }
    }

    fun retryLibraryIndex() {
        if (mutableState.value.busy) return
        clearLibraryIndex(keepEntries = true)
        ensureLibraryIndex(refresh = true)
    }

    private fun clearLibraryIndex(keepEntries: Boolean = false) {
        libraryIndexRequest++
        libraryIndexJob?.cancel()
        libraryIndexJob = null
        libraryIndexNeedsRefresh = keepEntries
        mutableState.update { state ->
            if (state.libraryIndex == null) state
            else state.copy(libraryIndex = if (keepEntries) state.libraryIndex.copy(loading = true, error = null) else null)
        }
    }

    fun jumpLibraryIndex(entry: LibraryTitleIndexEntry) {
        val active = client ?: return
        val snapshot = mutableState.value
        val library = snapshot.library ?: return
        if (snapshot.busy || snapshot.searchOpen || snapshot.detailStack.isNotEmpty() ||
            snapshot.libraryIndex?.entries?.none { it.key == entry.key } != false) return
        if (library.isSpoiler && (!snapshot.spoilerUnlocked || !active.spoilerUnlocked)) { clearSpoilerUi(); return }
        // A rail refresh may still be running when an existing letter is selected.
        // Do not let its later catalog replace the snapshot used by this jump.
        libraryIndexRequest++
        libraryIndexJob?.cancel(); libraryIndexJob = null
        libraryIndexNeedsRefresh = false
        mutableState.update { it.copy(query = "", librarySort = LibrarySort.TITLE_ASC,
            items = emptyList(), total = 0, libraryStartOffset = entry.offset,
            libraryIndex = it.libraryIndex?.copy(loading = false, error = null),
            libraryBrowseRevision = it.libraryBrowseRevision + 1,
            libraryIndexJumpRevision = it.libraryIndexJumpRevision + 1) }
        val owner = mutableState.value
        launchRequest {
            val navigation = revision
            val account = active.token
            val grant = SpoilerAccessRegistry.changes.value
            suspend fun publish(result: IndexedLibraryPage) = withContext(Dispatchers.Main.immediate) {
                currentCoroutineContext().ensureActive()
                val state = mutableState.value
                if (active !== client || account != active.token || navigation != revision ||
                    !state.loggedIn || state.library != library || state.libraryContentType != owner.libraryContentType ||
                    state.libraryBrowseRevision != owner.libraryBrowseRevision || state.searchOpen || state.detailStack.isNotEmpty() ||
                    grant != SpoilerAccessRegistry.changes.value) throw CancellationException("목록 요청이 종료되었습니다.")
                // A refreshed cache may move the letter's boundary since the dialog opened.
                mutableState.update { it.copy(libraryStartOffset = result.offset) }
                libraryPagePublisher(active, owner.copy(libraryStartOffset = result.offset))(result.page)
            }
            val page = active.indexedItems(library, entry.key, owner.libraryContentType, onCatalogReady = ::publish)
            publish(page)
        }
    }

    fun selectLibrary(library: Library) {
        val active = client ?: return
        if (library.isSpoiler && !active.spoilerUnlocked) { clearSpoilerUi(); return }
        cancelDetailDiscoveryJobs(clear = true)
        mutableState.update { it.copy(library = library, items = emptyList(), total = 0, libraryStartOffset = 0,
            searchOpen = false, searchQuery = "", searchItems = emptyList(), searchFailureCount = 0,
            query = "", librarySort = LibrarySort.TITLE_ASC,
            libraryContentType = LibraryContentType.defaultFor(library),
            libraryBrowseRevision = it.libraryBrowseRevision + 1,
            detailStack = emptyList(), versions = emptyList(), selectedPartId = null) }
        launchRequest {
            val publish = libraryPagePublisher(active, mutableState.value)
            val page = active.items(library, onCatalogReady = publish)
            publish(page)
        }
    }

    fun loadMore() {
        val snapshot = mutableState.value
        val active = client ?: return
        val library = snapshot.library ?: return
        if (snapshot.busy || snapshot.detailStack.isNotEmpty() ||
            snapshot.libraryStartOffset + snapshot.items.size >= snapshot.total) return
        launchRequest {
            val publish = libraryPagePublisher(active, snapshot, prefix = snapshot.items)
            val page = active.items(library, offset = snapshot.libraryStartOffset + snapshot.items.size, query = snapshot.query, sort = snapshot.librarySort,
                contentType = snapshot.libraryContentType, onCatalogReady = publish)
            publish(page)
        }
    }

    fun search(query: String) {
        val active = client ?: return
        val snapshot = mutableState.value
        val library = snapshot.library ?: return
        clearLibraryIndex(keepEntries = true)
        mutableState.update { it.copy(query = query, items = emptyList(), total = 0, libraryStartOffset = 0,
            libraryBrowseRevision = it.libraryBrowseRevision + 1) }
        launchRequest {
            val publish = libraryPagePublisher(active, mutableState.value)
            val page = active.items(library, query = query, sort = snapshot.librarySort,
                contentType = snapshot.libraryContentType, onCatalogReady = publish)
            publish(page)
        }
    }

    fun setLibraryOptions(sort: LibrarySort = mutableState.value.librarySort,
        contentType: LibraryContentType = mutableState.value.libraryContentType) {
        val active = client ?: return
        val snapshot = mutableState.value
        val library = snapshot.library ?: return
        if (contentType !in LibraryContentType.availableFor(library)) return
        val selectedSort = if (contentType != snapshot.libraryContentType) LibrarySort.defaultFor(contentType)
            else sort.forContentType(contentType)
        clearLibraryIndex(keepEntries = contentType == snapshot.libraryContentType)
        mutableState.update { it.copy(librarySort = selectedSort, libraryContentType = contentType, items = emptyList(), total = 0, libraryStartOffset = 0,
            libraryBrowseRevision = it.libraryBrowseRevision + 1) }
        launchRequest {
            val publish = libraryPagePublisher(active, mutableState.value)
            val page = active.items(library, query = snapshot.query, sort = selectedSort, contentType = contentType,
                onCatalogReady = publish)
            publish(page)
        }
    }

    fun openItem(item: MediaItem) {
        val active = client ?: return
        val snapshot = mutableState.value
        if (snapshot.searchOpen && snapshot.searchHydrating && snapshot.detailStack.isEmpty() &&
            snapshot.searchItems.none { detailDiscoveryKey(it) == detailDiscoveryKey(item) }) return
        if (item.isSpoiler && !active.spoilerUnlocked) { clearSpoilerUi(); return }
        cancelDetailDiscoveryJobs()
        mutableState.update { it.copy(detailStack = it.detailStack + MediaDetails(item),
            versions = emptyList(), selectedPartId = null, searchHydrating = false) }
        launchRequest {
            val detail = collectionWatchState(episodeListDetails(active, active.details(item)))
            // File-version labels are supplemental; the selected title/episodes are already usable.
            mutableState.update { it.copy(detailStack = it.detailStack.dropLast(1) + detail, busy = false) }
            loadDetailDiscovery(active, detail)
            if (detail.item.playable) {
                loadDetailVersions(active, detail.item)
            }
        }
    }

    private suspend fun episodeListDetails(active: ShyniClient, details: MediaDetails): MediaDetails {
        if (details.item.type !in setOf("show", "tv")) return details
        val seasons = details.children.filter { it.type == "season" }
        val selected = initialEpisodeSeason(seasons)
        val episodes = selected?.let { active.details(it).children }.orEmpty()
        return details.copy(children = episodes, seasons = seasons, selectedSeasonId = selected?.id)
    }

    fun selectSeason(season: MediaItem) {
        val active = client ?: return
        val snapshot = mutableState.value
        val detail = snapshot.detailStack.lastOrNull() ?: return
        val selected = detail.seasons.firstOrNull { it.id == season.id && it.libraryId == season.libraryId &&
            it.viewItemId == season.viewItemId && it.isSpoiler == season.isSpoiler } ?: return
        if (detail.selectedSeasonId == selected.id || detail.item.type !in setOf("show", "tv")) return
        if (selected.isSpoiler && !active.spoilerUnlocked) { clearSpoilerUi(); return }
        launchRequest {
            val episodes = active.details(selected).children.map(::collectionWatchState)
            mutableState.update { state ->
                val current = state.detailStack.lastOrNull()
                if (current != null && current.item == detail.item) state.copy(detailStack = state.detailStack.dropLast(1) +
                    current.copy(children = episodes, selectedSeasonId = selected.id)) else state
            }
        }
    }

    fun selectVersion(partId: Int?) {
        if (partId == null || partId <= 0 || mutableState.value.versions.none { it.partId == partId }) return
        dismissPlaybackResolution()
        mutableState.update { it.copy(selectedPartId = partId) }
    }

    private suspend fun loadDetailVersions(active: ShyniClient, item: MediaItem) {
        val owner = HomeContinueOwner(active, active.token)
        val grant = SpoilerAccessRegistry.changes.value
        val requestRevision = revision
        val pending = detailVersionsHandoff.start(PlaybackVersionsOwner.capture(active, item, grant)) { active.versions(item) }
        val versions = detailVersionsHandoff.awaitDetail(pending)
        currentCoroutineContext().ensureActive()
        if (active !== client || !owner.matches(active, active.token) || !mutableState.value.loggedIn ||
            requestRevision != revision || grant != SpoilerAccessRegistry.changes.value ||
            mutableState.value.detailStack.lastOrNull()?.item?.let(::continueIdentity) != continueIdentity(item) ||
            (item.isSpoiler && !active.spoilerUnlocked)) return
        detailVersionsOwner = owner
        detailVersionsIdentity = continueIdentity(item)
        detailVersionsGrant = grant
        detailVersionsSnapshot = versions
        mutableState.update { it.copy(versions = versions,
            selectedPartId = it.selectedPartId?.takeIf { id -> versions.any { version -> version.partId == id } }) }
    }

    /** Supplemental file metadata never blocks opening the title or starting playback. */
    internal suspend fun detailFileInformation(item: MediaItem, partId: Int?): List<MediaFileInfo> {
        val active = client ?: throw ApiException("로그인이 필요합니다.", 401)
        val account = active.token
        val identity = detailDiscoveryKey(item)
        val privateFile = item.isSpoiler || mutableState.value.libraries.any { it.id == item.libraryId && it.isSpoiler }
        fun validate() {
            val current = mutableState.value
            val visible = current.detailStack.lastOrNull()?.item
            if (client !== active || active.token != account || !current.loggedIn ||
                visible == null || detailDiscoveryKey(visible) != identity || current.selectedPartId != partId)
                throw CancellationException("파일 정보 화면이 변경되었습니다.")
            if (!item.playable || current.libraries.none { it.id == item.libraryId &&
                    it.type == (if (item.type == "movie") "movie" else "tv") })
                throw ApiException("파일 정보를 확인할 수 없습니다.", 403)
            if ((item.isSpoiler || current.libraries.any { it.id == item.libraryId && it.isSpoiler }) &&
                (!current.spoilerUnlocked || !active.spoilerUnlocked))
                throw ApiException("스포일러 표시가 잠겼습니다.", 403)
            if (partId != null && current.versions.none { it.partId == partId })
                throw ApiException("선택한 파일 정보를 확인할 수 없습니다.")
        }
        validate()
        val result = withTimeoutOrNull(15_000L) { active.detailFileInfo(item.copy(isSpoiler = privateFile), partId) }
            ?: throw ApiException("파일 정보 응답이 늦습니다. 다시 시도해 주세요.", 408)
        validate()
        return result
    }

    fun setWatched(item: MediaItem, watched: Boolean) {
        val active = client ?: return
        val snapshot = mutableState.value
        if ((!item.playable && item.type !in setOf("show", "tv", "season")) ||
            (snapshot.busy && !snapshot.homeLoading)) return
        if (item.isSpoiler && !active.spoilerUnlocked) { clearSpoilerUi(); return }
        val watchScope = PlaybackCompletionSignals.scope(active.server, active.token)
        val watchToken = active.token
        PlaybackCompletionSignals.invalidateForManualChoice(watchScope, item)
        if (item.type == "movie") removeLocalHomeCard(item)
        cancelDetailDiscoveryJobs()
        launchRequest {
            val view = item.viewItemId?.takeIf { it > 0 }
            val oldLocal = if (item.type == "movie" && view != null && watchToken != null &&
                (!item.isSpoiler || active.spoilerUnlocked)) withContext(Dispatchers.IO) {
                multipartResumeStore.list(active.server, watchToken, active.spoilerUnlocked).filter {
                    it.libraryId == item.libraryId && it.viewItemId == view && it.isSpoiler == item.isSpoiler
                }
            } else emptyList()
            val changed = try {
                PlaybackCompletionSignals.withWatchMutation {
                    if (client !== active || watchScope != PlaybackCompletionSignals.scope(active.server, active.token) ||
                        !mutableState.value.loggedIn || (item.isSpoiler && !active.spoilerUnlocked))
                        throw CancellationException("시청 상태 변경 계정이 바뀌었습니다.")
                    if (item.playable) {
                        active.setWatched(item, watched)
                        listOf(item.copy(watched = watched, resumeMs = 0))
                    } else active.setCollectionWatched(item, watched)
                }
            } catch (error: Exception) {
                if (!item.playable) {
                    val previous = collectionWatch.keys.toSet()
                    invalidateCollectionWatch(item.copy(type = "episode",
                        showId = if (item.type == "show" || item.type == "tv") item.id else item.showId))
                    val invalidated = previous - collectionWatch.keys
                    fun uncertain(candidate: MediaItem) = if (continueIdentity(candidate) in invalidated)
                        candidate.copy(watched = false) else candidate
                    mutableState.update { state -> state.copy(items = state.items.map(::uncertain), searchItems = state.searchItems.map(::uncertain),
                        recentItems = state.recentItems.map(::uncertain), detailStack = state.detailStack.map { detail ->
                            detail.copy(item = uncertain(detail.item), children = detail.children.map(::uncertain))
                        }, detailDiscovery = state.detailDiscovery.mapValues { (_, frame) -> frame.copy(
                            parent = uncertain(frame.parent), relatedItems = frame.relatedItems.map(::uncertain),
                            actorItems = frame.actorItems.map(::uncertain)) }) }
                }
                throw error
            }
            if (oldLocal.isNotEmpty() && view != null && watchToken != null && client === active && active.token == watchToken) {
                withContext(Dispatchers.IO) {
                    oldLocal.forEach { entry -> multipartResumeStore.clearIfOwned(active.server, watchToken,
                        entry.libraryId, entry.viewItemId, entry.itemId, entry.isSpoiler, entry.resume.ownerSessionId) }
                }
            }
            val previousAggregates = collectionWatch.keys.toSet()
            changed.forEach(::invalidateCollectionWatch)
            val invalidatedAggregates = previousAggregates - collectionWatch.keys
            if (!item.playable) {
                val key = continueIdentity(item)
                collectionWatch.remove(key)
                collectionWatch[key] = CollectionWatchOverride(item, watched)
                while (collectionWatch.size > 32) collectionWatch.remove(collectionWatch.keys.first())
            }
            val accountToken = active.token
            val accessRevision = spoilerRevision
            // Every refreshed section publishes the acknowledged change atomically.
            // A slow or failed sibling request must not expose the pre-write state.
            val applyResult: (AppState) -> AppState = { state ->
                if (client !== active || active.token != accountToken || !state.loggedIn ||
                    (item.isSpoiler && (accessRevision != spoilerRevision ||
                        !state.spoilerUnlocked || !active.spoilerUnlocked))) state
                else applyExplicitWatchState(state, item, changed, watched) { candidate ->
                    continueIdentity(candidate) in invalidatedAggregates
                }
            }
            clearContinueSelection()
            mutableState.update(applyResult)
            saveHomeSnapshot()
            // A queued playback-completion refresh waits until this confirmed change
            // has finished publishing instead of cancelling its reconciliation.
            refreshCurrent(applyResult, allowHomeInteraction = false, watchOnly = true)
        }
    }

    fun play(item: MediaItem, startOver: Boolean = false) {
        val snapshot = mutableState.value
        requestPlayback(item, startOver, selectedVersionForPlayback(snapshot, item), navigationQueryForPlayback(snapshot, item))
    }

    /** Home posters never inherit a different detail screen's file selection. */
    fun playContinue(item: MediaItem) {
        requestPlayback(item, startOver = false, partId = null, navigationQuery = "")
    }

    private fun requestPlayback(item: MediaItem, startOver: Boolean, partId: Int?, navigationQuery: String) {
        val active = client ?: return
        if (item.isSpoiler && !active.spoilerUnlocked) { clearSpoilerUi(); return }
        val snapshot = mutableState.value
        if (!item.playable || (snapshot.busy && !snapshot.homeLoading)) return
        io.mirr.shynigsy.player.warmSelectedEngine(viewModelScope, getApplication())
        cancelDetailDiscoveryJobs()
        continueDetailsJob?.cancel()
        continueDetailsJob = null
        continueDetailsRevision++
        val cachedVersions = snapshot.versions.takeIf {
            it.isNotEmpty() && it === detailVersionsSnapshot &&
                snapshot.detailStack.lastOrNull()?.item?.let(::continueIdentity) == continueIdentity(item) &&
                detailVersionsIdentity == continueIdentity(item) && detailVersionsOwner?.matches(active, active.token) == true &&
                detailVersionsGrant == SpoilerAccessRegistry.changes.value
        }
        // A quick Play click must not cancel and restart the identical in-flight
        // detail lookup. Take ownership before launchRequest cancels the detail job.
        val versionsOwner = PlaybackVersionsOwner.capture(active, item, SpoilerAccessRegistry.changes.value)
        val pendingVersions = if (cachedVersions == null &&
            snapshot.detailStack.lastOrNull()?.item?.let(::continueIdentity) == continueIdentity(item)) {
            detailVersionsHandoff.take(versionsOwner)
        } else if (cachedVersions == null && snapshot.detailStack.isEmpty()) {
            continueVersions.take(versionsOwner)
        } else null
        val playbackRequest = launchRequest {
            val owner = HomeContinueOwner(active, active.token)
            val requestRevision = revision
            val grant = SpoilerAccessRegistry.changes.value
            val source = playbackSelectionSource(mutableState.value)
            fun current() = playbackSelectionCurrent(owner, requestRevision, grant, source, item) &&
                (pendingVersions == null || versionsOwner ==
                    PlaybackVersionsOwner.capture(active, item, SpoilerAccessRegistry.changes.value))
            if (!current()) return@launchRequest
            val versions = cachedVersions ?: pendingVersions?.await() ?: active.versions(item)
            currentCoroutineContext().ensureActive()
            if (!current()) return@launchRequest
            val plan = resolutionPlaybackPlan(versions, partId)
            if (plan.needsChoice) {
                val choice = PlaybackResolutionChoice(item, versions.filter { it.partId > 0 }.distinctBy { it.partId }, startOver, navigationQuery)
                pendingResolutionRequest = PendingResolutionRequest(choice, owner, requestRevision, grant, source)
                mutableState.update { it.copy(playbackResolution = choice) }
            } else resolveSelectedPlayback(active, item, plan.partId, startOver, navigationQuery,
                explicitFile = partId != null || item.navigationPartId != null, current = ::current)
        }
        // Also covers cancellation before the new coroutine enters its body.
        pendingVersions?.cancelWhenFinished(playbackRequest)
    }

    private fun playbackSelectionCurrent(owner: HomeContinueOwner, requestRevision: Int, grant: Long,
        source: PlaybackSelectionSource, item: MediaItem): Boolean {
        val active = client ?: return false
        val snapshot = mutableState.value
        return owner.matches(active, active.token) && snapshot.loggedIn && requestRevision == revision &&
            grant == SpoilerAccessRegistry.changes.value && source == playbackSelectionSource(snapshot) &&
            (!item.isSpoiler || (snapshot.spoilerUnlocked && active.spoilerUnlocked))
    }

    fun dismissPlaybackResolution() {
        pendingResolutionRequest = null
        mutableState.update { if (it.playbackResolution == null) it else it.copy(playbackResolution = null) }
    }

    fun selectPlaybackResolution(partId: Int) {
        val pending = pendingResolutionRequest ?: return
        val choice = pending.choice
        val active = client ?: return
        if (mutableState.value.playbackResolution !== choice || partId <= 0 || choice.versions.none { it.partId == partId } ||
            !playbackSelectionCurrent(pending.owner, pending.revision, pending.grant, pending.source, choice.item)) {
            dismissPlaybackResolution()
            return
        }
        launchRequest {
            val requestRevision = revision
            fun current() = playbackSelectionCurrent(pending.owner, requestRevision, pending.grant, pending.source, choice.item)
            if (current()) resolveSelectedPlayback(active, choice.item, partId, choice.startOver, choice.navigationQuery,
                explicitFile = true, current = ::current)
        }
    }

    private suspend fun resolveSelectedPlayback(active: ShyniClient, item: MediaItem, partId: Int?, startOver: Boolean,
        navigationQuery: String, explicitFile: Boolean, current: () -> Boolean) {
        val account = active.token ?: throw ApiException("로그인이 필요합니다.", 401)
        val view = item.viewItemId?.takeIf { it > 0 }
        val privacyConsistent = mutableState.value.libraries.none { it.id == item.libraryId && it.isSpoiler != item.isSpoiler }
        val canResumeLocal = privacyConsistent && mayRestoreMultipartResume(item, startOver, explicitFile, active.spoilerUnlocked)
        val canInspectForRestart = privacyConsistent && startOver && !explicitFile && item.type == "movie" &&
            (!item.isSpoiler || active.spoilerUnlocked)
        val canInspectForClear = privacyConsistent && (startOver || explicitFile || item.watched) && item.type == "movie" &&
            (!item.isSpoiler || active.spoilerUnlocked)
        val saved = if ((canResumeLocal || canInspectForClear) && view != null) withContext(Dispatchers.IO) {
            multipartResumeStore.load(active.server, account, item.libraryId, view, item.id,
                item.isSpoiler, active.spoilerUnlocked)
        } else null
        currentCoroutineContext().ensureActive()
        if (!current() || active.token != account) return
        val preparedSessions = mutableListOf<PlaybackSpec>()
        var publishedSessionId: String? = null
        val cellularEpisode = item.type == "episode" &&
            currentPlaybackNetwork(getApplication()) == PlaybackNetwork.CELLULAR
        suspend fun prepare(part: Int?): PlaybackSpec = active.playback(item, part, deferSubtitles = true,
            deferHlsTransport = true, initialCellular480 = cellularEpisode).also { preparedSessions += it }
        try {
            var resolved = prepare(partId)
            currentCoroutineContext().ensureActive()
            if (!current() || active.token != account) return
            if (partId != null && resolved.partId != partId) {
                throw ApiException("선택한 해상도의 파일이 변경되었습니다. 목록을 다시 불러오세요.", 403)
            }
            suspend fun moviePartsOrNull(): VerifiedMovieParts? = try {
                withTimeoutOrNull(5_000L) { active.movieParts(resolved) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: ApiException) {
                if (error.status == 401 || error.status == 403) throw error
                null
            } catch (_: java.io.IOException) {
                null
            }
            if (canInspectForRestart && (saved != null || resolved.multipartServerPartId != null)) {
                val verified = moviePartsOrNull()
                currentCoroutineContext().ensureActive()
                if (!current() || active.token != account) return
                if (verified == null && saved != null) {
                    throw ApiException("분할 영상의 처음 파일을 확인하지 못했습니다. 다시 시도해 주세요.")
                }
                val first = verified?.takeIf { it.partIds.size > 1 }?.partIds?.firstOrNull()
                if (first != null && first != resolved.partId) {
                    val restarted = prepare(first)
                    currentCoroutineContext().ensureActive()
                    if (!current() || active.token != account) return
                    if (restarted.partId != first || restarted.itemId != resolved.itemId ||
                        restarted.libraryId != resolved.libraryId || restarted.viewItemId != resolved.viewItemId) {
                        throw ApiException("처음 재생할 파일이 변경되었습니다. 다시 시도해 주세요.")
                    }
                    resolved = restarted
                }
            }
            // A saved local position may be used only after the authenticated server
            // confirms that the same movie still contains that exact physical part.
            // A changed server revision means another client has changed progress;
            // in that case the server's part and position take precedence.
            val allowAutomaticPart = item.type == "movie" && !startOver && !explicitFile &&
                item.navigationPartId == null && resolved.sourceItem?.watched != true
            val record = saved?.takeIf { canResumeLocal && allowAutomaticPart }
            if (record != null && resolved.multipartServerRevision == null) {
                throw ApiException("서버의 이어보기 상태를 확인하지 못했습니다. 다시 시도하거나 처음부터 재생해 주세요.")
            }
            val useRecord = record?.takeIf { it.serverRevision == resolved.multipartServerRevision }
            if (record != null && useRecord == null && view != null) {
                // The authenticated server state changed on another client. Do not
                // let the stale local snapshot later resurrect its old position.
                withContext(Dispatchers.IO) {
                    multipartResumeStore.clearIfOwned(active.server, account, item.libraryId, view, item.id,
                        item.isSpoiler, record.ownerSessionId)
                }
                currentCoroutineContext().ensureActive()
                if (!current() || active.token != account) return
            }
            val serverPart = resolved.multipartServerPartId?.takeIf {
                allowAutomaticPart && resolved.multipartServerRevision != null && it != resolved.partId
            }
            val requestedResumePart = useRecord?.partId ?: serverPart
            if (requestedResumePart != null) {
                val verified = moviePartsOrNull()
                currentCoroutineContext().ensureActive()
                if (!current() || active.token != account) return
                if (verified == null && useRecord != null) {
                    throw ApiException("분할 영상의 이어보기 정보를 확인하지 못했습니다. 다시 시도하거나 처음부터 재생해 주세요.")
                }
                if (verified != null && useRecord != null &&
                    (verified.partIds.isEmpty() || requestedResumePart !in verified.partIds) && view != null) {
                    // The verified catalogue no longer contains the saved part.
                    withContext(Dispatchers.IO) {
                        multipartResumeStore.clearIfOwned(active.server, account, item.libraryId, view, item.id,
                            item.isSpoiler, useRecord.ownerSessionId)
                    }
                    currentCoroutineContext().ensureActive()
                    if (!current() || active.token != account) return
                }
                if (verified != null && verified.partIds.isNotEmpty() && requestedResumePart in verified.partIds) {
                    if (requestedResumePart != resolved.partId) {
                        val oldRevision = resolved.multipartServerRevision
                        val resumed = prepare(requestedResumePart)
                        currentCoroutineContext().ensureActive()
                        if (!current() || active.token != account) return
                        if (resumed.partId != requestedResumePart || resumed.libraryId != resolved.libraryId ||
                            resumed.viewItemId != resolved.viewItemId || resumed.itemId != resolved.itemId ||
                            resumed.multipartServerRevision == null || resumed.multipartServerRevision != oldRevision) {
                            throw ApiException("서버의 재생 파일 또는 이어보기 기록이 변경되었습니다. 다시 시도해 주세요.")
                        }
                        resolved = resumed
                    }
                    if (useRecord != null) {
                        val position = verifiedMultipartResumePosition(useRecord, verified, resolved.partId,
                            resolved.durationMs, resolved.multipartServerRevision)
                            ?: throw ApiException("저장된 이어보기 위치를 확인하지 못했습니다. 처음부터 재생해 주세요.")
                        resolved = resolved.copy(resumeMs = position,
                            sourceItem = resolved.sourceItem?.copy(resumeMs = position))
                    }
                }
            }
            // Restarting or explicitly selecting a file intentionally discards the old
            // local position only after the requested file was successfully authorized.
            if ((startOver || explicitFile || resolved.sourceItem?.watched == true) && view != null && saved != null) {
                withContext(Dispatchers.IO) {
                    multipartResumeStore.clearIfOwned(active.server, account, item.libraryId, view, item.id,
                        item.isSpoiler, saved.ownerSessionId)
                }
                currentCoroutineContext().ensureActive()
                if (!current() || active.token != account) return
                removeLocalHomeCard(item)
            }
            val prepared = resolved.copy(sourceItem = resolved.sourceItem ?: item, navigationQuery = navigationQuery,
                resumeMs = if (startOver) 0 else resolved.resumeMs,
                multipartAutoResume = item.type == "movie" && !startOver && !explicitFile && item.navigationPartId == null)
            val quality = applyPlaybackNetworkQuality(prepared, currentPlaybackNetwork(getApplication())) { source, height, position ->
                active.convertInitialPlayback(source, height, position).also { preparedSessions += it }
            }
            currentCoroutineContext().ensureActive()
            if (!current() || active.token != account) return
            val playback = active.preparePlaybackTransport(quality).also { preparedSessions += it }
            currentCoroutineContext().ensureActive()
            if (!current() || active.token != account) return
            playbackOwner = HomeContinueOwner(active, active.token)
            lastPlaybackItem = playback.sourceItem
            playbackGrantRevision = SpoilerAccessRegistry.changes.value
            mutableState.update { it.copy(playback = playback) }
            publishedSessionId = playback.hlsSessionId
        } finally {
            preparedSessions.distinctBy { it.hlsSessionId }.filter {
                it.isHlsConversion && it.hlsSessionId != publishedSessionId
            }.forEach(active::discardHlsPlayback)
        }
    }

    fun consumePlayback() { mutableState.update { it.copy(playback = null) } }

    /** The launch failed before a player could take ownership of this exact HLS session. */
    fun playbackLaunchFailed(spec: PlaybackSpec) {
        val active = client ?: return
        if (playbackOwner?.matches(active, active.token) != true) return
        active.discardHlsPlayback(spec)
    }

    /** Natural episode completion returns to its verified series rather than its episode detail. */
    fun showCompletedEpisodeList(episode: MediaItem) {
        val active = client ?: return
        if (playbackOwner?.matches(active, active.token) != true || !mutableState.value.loggedIn) return
        if (episode.isSpoiler && !active.spoilerUnlocked) { clearSpoilerUi(); return }
        lastPlaybackItem = episode
        mutableState.update { it.copy(completedEpisodePending = episode, error = null) }
        val reuse = mayReuseCompletedSeries(episode, playbackGrantRevision, SpoilerAccessRegistry.changes.value)
        if (!reuse) {
            // The player can rotate a private grant while it is open. Discard old
            // private screens and revalidate the series under the current grant.
            mutableState.update { state ->
                val privateLibrary = state.library?.isSpoiler == true
                state.copy(detailStack = state.detailStack.filterNot { it.item.isSpoiler },
                    library = state.library?.takeUnless { it.isSpoiler },
                    items = if (privateLibrary) emptyList() else state.items,
                    total = if (privateLibrary) 0 else state.total)
            }
        }
        val stack = mutableState.value.detailStack
        val index = if (reuse) completedEpisodeSeriesIndex(stack, episode) else null
        if (index != null) {
            val series = stack[index]
            val season = episode.seasonNumber?.let { number -> series.seasons.firstOrNull { it.seasonNumber == number } }
            val restored = if (season != null && season.id != series.selectedSeasonId)
                series.copy(children = emptyList(), selectedSeasonId = season.id) else series
            cancelDetailDiscoveryJobs()
            requestJob?.cancel(); revision++
            mutableState.update { it.copy(detailStack = stack.take(index) + restored,
                versions = emptyList(), selectedPartId = null, busy = false, error = null, completedEpisodePending = null) }
            if (restored.children.isEmpty()) refresh() else refreshPlaybackState()
            return
        }
        if (episode.type != "episode" || episode.id <= 0 || episode.libraryId <= 0 ||
            episode.viewItemId?.let { it > 0 } != true) {
            requestJob?.cancel(); revision++
            mutableState.update { it.copy(busy = false, homeLoading = false,
                error = "완료한 회차의 시리즈 정보를 확인할 수 없습니다.") }
            return
        }
        val accountToken = active.token
        val grant = SpoilerAccessRegistry.changes.value
        launchRequest(keepCompletedEpisodePending = true) {
            val navigationRevision = revision
            val restored = withTimeoutOrNull(20_000) {
                val series = episode.showId?.takeIf { it > 0 }?.let { showId ->
                    MediaItem(showId, episode.libraryId, episode.showTitle?.takeIf { it.isNotBlank() } ?: "시리즈",
                        "show", viewItemId = episode.viewItemId, isSpoiler = episode.isSpoiler)
                } ?: active.episodeSeries(episode) ?: throw ApiException("완료한 회차의 시리즈 정보를 확인할 수 없습니다.")
                val detail = active.details(series, preserveVerifiedShowIdentity = true)
                val completed = episode.copy(showId = series.id)
                val cachedSeasons = mutableMapOf<Int, List<MediaItem>>()
                suspend fun loadSeason(season: MediaItem): List<MediaItem> =
                    cachedSeasons[season.id] ?: active.details(season, preserveVerifiedShowIdentity = true,
                        completionShowScope = detail.completionShowScope).children
                        .also { cachedSeasons[season.id] = it }
                val exact = findCompletedEpisodeSeries(detail, completed, searchOtherSeasons = false, loadSeason = ::loadSeason)
                val fallback = if (exact == null) fallbackCompletedEpisodeSeries(detail, completed, ::loadSeason) else null
                val outcome = when {
                    exact != null -> "exact"
                    fallback != null -> "season_list"
                    else -> "unavailable"
                }
                // Diagnostics deliberately contain no IDs, titles, account data or URLs.
                if (!episode.isSpoiler) android.util.Log.i("ShyniCompletion", "stage=list_restore result=$outcome " +
                    "season_count=${detail.children.count { it.type == "season" }} season_hint=${completed.seasonNumber != null}")
                exact ?: fallback ?: throw ApiException("완료한 회차의 시리즈 목록을 확인할 수 없습니다.")
            } ?: run {
                if (!episode.isSpoiler) android.util.Log.i("ShyniCompletion", "stage=list_restore result=timeout")
                throw ApiException("회차 목록을 불러오는 시간이 초과됐습니다. 다시 열어 주세요.")
            }
            currentCoroutineContext().ensureActive()
            if (active !== client || active.token != accountToken || navigationRevision != revision || !mutableState.value.loggedIn ||
                (episode.isSpoiler && (!active.spoilerUnlocked || grant != SpoilerAccessRegistry.changes.value))) {
                if (navigationRevision == revision) mutableState.update { it.copy(completedEpisodePending = null) }
                return@launchRequest
            }
            mutableState.update { state ->
                val last = state.detailStack.lastOrNull()?.item
                val base = if (last?.type == "episode" && last.libraryId == episode.libraryId &&
                    last.viewItemId == episode.viewItemId && last.showId == episode.showId &&
                    last.isSpoiler == episode.isSpoiler) state.detailStack.dropLast(1) else state.detailStack
                applyConfirmedPlaybackWatch(state.copy(detailStack = base + collectionWatchState(restored),
                    versions = emptyList(), selectedPartId = null, busy = false, error = null, completedEpisodePending = null))
            }
            loadDetailDiscovery(active, restored)
        }
    }

    fun retryCompletedEpisodeList() {
        val episode = mutableState.value.completedEpisodePending ?: return
        if (!mutableState.value.busy) showCompletedEpisodeList(episode)
    }

    fun cancelCompletedEpisodeList() {
        if (mutableState.value.completedEpisodePending == null) return
        requestJob?.cancel(); revision++
        mutableState.update { it.copy(completedEpisodePending = null, busy = false, error = null) }
        refresh()
    }

    fun openSearch() {
        cancelDetailDiscoveryJobs(clear = true)
        requestJob?.cancel(); revision++
        clearContinueSelection(clearCache = false)
        mutableState.update { it.copy(searchOpen = true, searchHydrating = false, library = null, items = emptyList(), total = 0, libraryStartOffset = 0, query = "",
            detailStack = emptyList(), versions = emptyList(), selectedPartId = null, busy = false, error = null,
            homeLoading = false, completedEpisodePending = null) }
    }

    fun searchAll(query: String) {
        val active = client ?: return
        if (!mutableState.value.loggedIn || !mutableState.value.searchOpen) return
        dismissPlaybackResolution()
        val normalized = query.trim()
        mutableState.update { it.copy(searchQuery = normalized, searchItems = emptyList(), searchFailureCount = 0, searchHydrating = false,
            detailStack = emptyList(), versions = emptyList(), selectedPartId = null) }
        if (normalized.isEmpty()) {
            requestJob?.cancel(); revision++
            mutableState.update { it.copy(busy = false, error = null) }
            return
        }
        launchRequest { loadSearch(active, normalized) }
    }

    private suspend fun loadSearch(active: ShyniClient, query: String,
        reconcile: (AppState) -> AppState = { it }) {
        if (query.isBlank()) return
        val navigationRevision = revision
        val accountToken = active.token
        val accessRevision = spoilerRevision
        val grantRevision = SpoilerAccessRegistry.changes.value
        val publicLibraries = active.libraries().filterNot { it.isSpoiler }
        var privateCatalogFailed = false
        val privateLibraries = if (active.spoilerUnlocked) try { active.spoilerLibraries() }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                if (error is ApiException && error.status == 401) throw error
                privateCatalogFailed = true
                emptyList()
            } else emptyList()
        val privateIds = privateLibraries.map { it.id }.toSet() + mutableState.value.libraries.filter { it.isSpoiler }.map { it.id }
        val libraries = (publicLibraries.filterNot { it.id in privateIds } + privateLibraries).distinctBy { it.id }
        fun publish(items: List<MediaItem>, failedCount: Int, hydrating: Boolean) {
            if (active !== client || active.token != accountToken || navigationRevision != revision ||
                accessRevision != spoilerRevision || grantRevision != SpoilerAccessRegistry.changes.value) return
            mutableState.update { state ->
                if (!state.loggedIn || !state.searchOpen || state.searchQuery != query) state
                else reconcile(state.copy(libraries = libraries.filter { !it.isSpoiler || active.spoilerUnlocked },
                    searchItems = items.filter { !it.isSpoiler || (state.spoilerUnlocked && active.spoilerUnlocked) }
                        .map(::collectionWatchState), searchFailureCount = failedCount + if (privateCatalogFailed) 1 else 0,
                    searchHydrating = hydrating))
            }
        }
        try {
            val result = active.searchLibrariesUnified(libraries, query) { items ->
                withContext(Dispatchers.Main.immediate) { publish(items, 0, true) }
            }
            publish(result.items, result.failedLibraryCount, false)
        } finally {
            if (active === client && active.token == accountToken && navigationRevision == revision &&
                accessRevision == spoilerRevision && grantRevision == SpoilerAccessRegistry.changes.value) {
                mutableState.update { state ->
                    if (!state.searchOpen || state.searchQuery != query) state else state.copy(searchHydrating = false)
                }
            }
        }
    }

    fun openHome() {
        cancelDetailDiscoveryJobs(clear = true)
        requestJob?.cancel(); revision++
        mutableState.update { it.copy(detailStack = emptyList(), library = null, items = emptyList(), libraryStartOffset = 0,
            total = 0, query = "", searchOpen = false, searchQuery = "", searchItems = emptyList(), searchFailureCount = 0, searchHydrating = false,
            busy = false, error = null, versions = emptyList(), selectedPartId = null, completedEpisodePending = null) }
        syncIfDue()
    }

    fun back() {
        if (mutableState.value.completedEpisodePending != null) { cancelCompletedEpisodeList(); return }
        cancelDetailDiscoveryJobs()
        requestJob?.cancel(); revision++
        mutableState.update {
            if (it.detailStack.isNotEmpty()) it.copy(detailStack = it.detailStack.dropLast(1),
                busy = false, versions = emptyList(), selectedPartId = null, error = null, searchHydrating = false)
            else it.copy(library = null, items = emptyList(), total = 0, libraryStartOffset = 0, query = "",
                searchOpen = false, searchQuery = "", searchItems = emptyList(), searchFailureCount = 0, busy = false, error = null, searchHydrating = false)
        }
        val detail = mutableState.value.detailStack.lastOrNull()
        if (detail == null) cancelDetailDiscoveryJobs(clear = true)
        else client?.let { loadDetailDiscovery(it, detail) }
    }

    suspend fun seriesUnwatchedCount(item: MediaItem): Int? {
        val active = client ?: return null
        val epoch = mutableState.value.seriesCountRevision
        if (item.isSpoiler && !mutableState.value.spoilerUnlocked) return null
        val result = withTimeoutOrNull(30_000) { active.unwatchedEpisodeCount(item) }
        return result.takeIf { active === client && epoch == mutableState.value.seriesCountRevision &&
            mutableState.value.loggedIn && (!item.isSpoiler || (mutableState.value.spoilerUnlocked && active.spoilerUnlocked)) }
    }

    fun refresh() {
        refreshSpoilerStatus(force = true)
        scheduleRefresh(catalog = true)
    }

    /** A player return/acknowledgement changes history, not every library's metadata. */
    fun refreshPlaybackState() = scheduleRefresh(catalog = false)

    private fun scheduleRefresh(catalog: Boolean) {
        if (mutableState.value.completedEpisodePending != null) return
        val active = client ?: return
        val navigationRevision = revision
        pendingCatalogRefresh = pendingCatalogRefresh || catalog
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            // Activity results and committed playback updates can describe the same change.
            // Coalesce that burst without letting it refresh a later navigation/session.
            delay(250)
            if (active !== client || navigationRevision != revision || mutableState.value.completedEpisodePending != null) {
                pendingCatalogRefresh = false
                return@launch
            }
            val fullCatalog = pendingCatalogRefresh
            pendingCatalogRefresh = false
            refreshJob = null
            refreshCurrent(reconcile = ::applyConfirmedPlaybackWatch, watchOnly = !fullCatalog, background = !fullCatalog)
        }
    }

    /** Called only by the resumed browse activity. Never restart active user work. */
    fun syncIfDue() {
        refreshSpoilerStatus()
        val current = mutableState.value
        if (client == null || !current.loggedIn || current.busy || current.homeLoading || current.spoilerBusy ||
            current.spoilerPromptOpen || current.playback != null || current.playbackResolution != null ||
            current.completedEpisodePending != null || requestJob?.isActive == true || refreshJob?.isActive == true ||
            current.tvLoginApproval != null || actorWorksJob?.isActive == true || relatedWorksJob?.isActive == true) return
        val now = android.os.SystemClock.elapsedRealtime()
        // Do not rebuild an open search or series detail merely because a timer elapsed.
        val catalog = current.library == null && !current.searchOpen && current.detailStack.isEmpty() && serverSyncSchedule.catalogDue(now)
        if (catalog || serverSyncSchedule.watchDue(now)) {
            refreshCurrent(reconcile = ::applyConfirmedPlaybackWatch, watchOnly = !catalog, background = true, automatic = true)
            automaticSyncJob = requestJob
        }
    }

    fun stopAutomaticSync() {
        cancelSpoilerStatusRefresh()
        automaticSyncJob?.cancel()
        automaticSyncJob = null
        automaticMultipartSyncJob?.cancel()
        automaticMultipartSyncJob = null
    }

    private fun refreshCurrent(reconcile: (AppState) -> AppState = { it },
        allowHomeInteraction: Boolean = true, watchOnly: Boolean = false, background: Boolean = false, automatic: Boolean = false) {
        val active = client ?: return
        if (!watchOnly) cancelDetailDiscoveryJobs(keepLibraryIndex = true)
        if (!watchOnly) {
            active.invalidateSeriesCounts()
            mutableState.update { it.copy(seriesCountRevision = it.seriesCountRevision + 1,
                libraryStartOffset = if (!background && it.library != null && it.detailStack.isEmpty()) 0 else it.libraryStartOffset,
                libraryIndexJumpRevision = it.libraryIndexJumpRevision +
                    if (!background && it.library != null && it.detailStack.isEmpty() && it.libraryStartOffset != 0) 1 else 0,
                libraryBrowseRevision = if (!background && it.library != null && it.detailStack.isEmpty())
                    it.libraryBrowseRevision + 1 else it.libraryBrowseRevision) }
        }
        val snapshot = mutableState.value
        launchRequest(quiet = background) {
            if (watchOnly && snapshot.libraries.isNotEmpty()) {
                loadWatchState(active, snapshot, reconcile, automatic)
                return@launchRequest
            }
            if (background && !watchOnly && snapshot.library == null && !snapshot.searchOpen && snapshot.detailStack.isEmpty()) {
                // Partial shelves already publish independently. Do not let a slow
                // full catalog prevent the next lightweight history refresh for minutes.
                withTimeoutOrNull(20_000L) {
                    loadHome(active, allowHomeInteraction = allowHomeInteraction, reconcile = reconcile, automatic = automatic)
                }
                return@launchRequest
            }
            coroutineScope {
                launch { loadHome(active, allowHomeInteraction = allowHomeInteraction, reconcile = reconcile, automatic = automatic) }
                if (snapshot.detailStack.isNotEmpty()) {
                    val item = snapshot.detailStack.last().item
                    var detail = active.details(item)
                    if (item.type in setOf("show", "tv")) {
                        val selectedId = snapshot.detailStack.last().selectedSeasonId
                        val seasons = detail.children.filter { it.type == "season" }
                        val selected = seasons.firstOrNull { it.id == selectedId } ?: initialEpisodeSeason(seasons)
                        detail = detail.copy(children = selected?.let { active.details(it).children }.orEmpty(),
                            seasons = seasons, selectedSeasonId = selected?.id)
                    }
                    detail = collectionWatchState(detail)
                    mutableState.update { reconcile(it.copy(detailStack = it.detailStack.dropLast(1) + detail)) }
                    loadDetailDiscovery(active, detail, reconcile)
                    if (item.playable) {
                        loadDetailVersions(active, item)
                    }
                } else if (snapshot.searchOpen) loadSearch(active, snapshot.searchQuery, reconcile)
                else snapshot.library?.let { library ->
                    if (background) {
                        val page = active.refreshedItemsWindow(library, snapshot.libraryStartOffset, snapshot.items.size,
                            query = snapshot.query, sort = snapshot.librarySort, contentType = snapshot.libraryContentType)
                        // Publish once after every visible row has refreshed; an intermediate
                        // first page would reset scroll/focus near the bottom of this window.
                        libraryPagePublisher(active, snapshot, reconcile = { state ->
                            reconcile(state.copy(libraryStartOffset = page.offset,
                                libraryIndexJumpRevision = state.libraryIndexJumpRevision +
                                    if (page.offset != snapshot.libraryStartOffset) 1 else 0))
                        })(page.page)
                    } else {
                        val publish = libraryPagePublisher(active, snapshot, reconcile = reconcile)
                        val page = active.items(library, query = snapshot.query, sort = snapshot.librarySort,
                            contentType = snapshot.libraryContentType, onCatalogReady = publish)
                        publish(page)
                    }
                }
            }
        }
    }

    private suspend fun loadWatchState(active: ShyniClient, snapshot: AppState, reconcile: (AppState) -> AppState,
        automatic: Boolean) {
        val navigation = revision
        val homeRevision = ++homeRefreshRevision
        val account = active.token
        val grant = SpoilerAccessRegistry.changes.value
        val privateAccess = snapshot.spoilerUnlocked && active.spoilerUnlocked
        val previousOwnerMatches = continueOwner?.matches(active, account) == true
        val libraries = snapshot.libraries.filter { !it.isSpoiler || privateAccess }
        val authorized = libraries.associateBy { it.id }
        val targets = watchSyncTargets(snapshot, lastPlaybackItem).filter {
            authorized[it.libraryId]?.isSpoiler == it.isSpoiler
        }
        var publicLoad: HomeContinueLoad? = null
        var privateLoad: HomeContinueLoad? = if (privateAccess) null else HomeContinueLoad.Success(emptyList())
        var progressSucceeded = false
        var succeeded = false
        var cancelled = false
        fun current(): Boolean = active === client && account == active.token && navigation == revision &&
            homeRevision == homeRefreshRevision && mutableState.value.loggedIn &&
            grant == SpoilerAccessRegistry.changes.value && privateAccess == (mutableState.value.spoilerUnlocked && active.spoilerUnlocked)
        fun publishContinue() {
            val ordinary = publicLoad ?: return
            if (!current()) return
            val rows = resolveHomeContinueWatching(ordinary,
                privateLoad ?: HomeContinueLoad.Failure(transient = true), snapshot.continueItems,
                libraries, privateAccess, sameAccountScope = true, privateGrantUnchanged = true,
                previousOwnerMatches = previousOwnerMatches, deniedViewIds = homeDeniedViewIds)
            val visibleRows = mergeMultipartResumeHome(rows, multipartResumeHome.value,
                PlaybackCompletionSignals.scope(active.server, account), libraries, privateAccess, grant, homeDeniedViewIds)
            continueOwner = HomeContinueOwner(active, account)
            mutableState.update { state ->
                val selected = visibleRows.firstOrNull { continueIdentity(it) == selectedContinueIdentity }
                reconcile(state.copy(continueItems = rows, continueLoading = false,
                    continueError = homeContinueLoadError(ordinary, privateLoad ?: HomeContinueLoad.Success(emptyList())),
                    continueDetails = selected?.let { row -> state.continueDetails?.let { continueMetadata(row, it) } }))
            }
            saveHomeSnapshot()
        }
        suspend fun fetchContinue(isPrivate: Boolean): HomeContinueLoad = try {
            HomeContinueLoad.Success(if (isPrivate) active.spoilerContinueWatching() else active.continueWatching())
        } catch (cancel: CancellationException) { throw cancel }
          catch (error: Exception) { failedHomeContinueLoad(error) }
        serverSyncSchedule.started(android.os.SystemClock.elapsedRealtime(), catalog = false)
        try {
            val finished = withTimeoutOrNull(12_000L) {
                coroutineScope {
                    launch { publicLoad = fetchContinue(false); publishContinue() }
                    if (privateAccess) launch { privateLoad = fetchContinue(true); publishContinue() }
                    launch {
                        try {
                            val updates = active.refreshVisibleProgress(targets)
                            currentCoroutineContext().ensureActive()
                            if (current()) {
                                mutableState.update { reconcile(applyWatchSync(it, updates)) }
                                saveHomeSnapshot()
                                progressSucceeded = true
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                          catch (error: Exception) {
                            if (error is ApiException && error.status == 401) throw error
                            // A missing optional history response retains the last known badges.
                        }
                    }
                }
                true
            } == true
            succeeded = finished && progressSucceeded && publicLoad is HomeContinueLoad.Success && privateLoad is HomeContinueLoad.Success
            if (current() && !automatic) {
                // These positions are device-local. Only playback/manual changes
                // need rehydration; a 20-second server poll must not make CD cards flicker.
                scheduleMultipartResumeHome(active, homeRevision, grant, libraries, homeDeniedViewIds.toSet())
            }
        } catch (cancel: CancellationException) {
            cancelled = true
            throw cancel
        } finally {
            if (current() && !cancelled) {
                serverSyncSchedule.finished(android.os.SystemClock.elapsedRealtime(), catalog = false, success = succeeded)
            }
            if (active === client && navigation == revision && homeRevision == homeRefreshRevision) {
                mutableState.update { it.copy(continueLoading = false) }
            }
        }
    }

    fun logout() {
        clearHomeSnapshot()
        cancelTvQrLogin()
        dismissTvLoginApproval()
        cancelDetailDiscoveryJobs(clear = true)
        requestJob?.cancel(); revision++
        continueOwner = null
        recentOwner = null
        collectionWatch.clear()
        client?.clearSpoilerGrant()
        clearSpoilerUi()
        clearContinueSelection()
        val active = client
        active?.let {
            it.token?.let { token -> multipartResumeStore.clearAccount(it.server, token) }
            sessionStore.clear(it.server)
        }
        client = null
        val snapshot = mutableState.value
        mutableState.value = initialState.copy(server = snapshot.server)
        active?.let { viewModelScope.launch { runCatching { it.logout() } } }
    }

    fun clearError() { mutableState.update { it.copy(error = null) } }

    fun posterHeaders(url: String): Map<String, String> = client?.headersFor(url) ?: emptyMap()

    private var posterAccountDigest: Pair<String, String>? = null

    fun posterCacheKey(url: String): String {
        val scope = client?.token.orEmpty()
        val digest = posterAccountDigest?.takeIf { it.first == scope }?.second
            ?: java.security.MessageDigest.getInstance("SHA-256")
                .digest(scope.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .also { posterAccountDigest = scope to it }
        return "$digest:$url"
    }
}
