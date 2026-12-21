package io.mirr.shynigsy.ui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.mirr.shynigsy.AppState
import io.mirr.shynigsy.AppViewModel
import io.mirr.shynigsy.DetailDiscoveryState
import io.mirr.shynigsy.detailDiscoveryKey
import io.mirr.shynigsy.data.CastMember
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaDetails
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.MediaVersion
import io.mirr.shynigsy.data.MediaFileInfo
import io.mirr.shynigsy.data.SpoilerAccessRegistry
import io.mirr.shynigsy.data.libraryOrderScope
import io.mirr.shynigsy.isTelevision
import kotlinx.coroutines.CancellationException

@Composable
internal fun CompactDetailScreen(state: AppState, model: AppViewModel, onWatchOptions: (MediaItem) -> Unit) {
    val detail = state.detailStack.lastOrNull() ?: return
    val grantRevision by SpoilerAccessRegistry.changes.collectAsState()
    val fileLibraries = state.libraries.filter { it.id == detail.item.libraryId &&
        it.type == (if (detail.item.type == "movie") "movie" else "tv") }
    val privateFile = detail.item.isSpoiler || state.libraries.any { it.id == detail.item.libraryId && it.isSpoiler }
    val fileAuthorized = state.loggedIn && detail.item.playable && fileLibraries.isNotEmpty() &&
        (!privateFile || state.spoilerUnlocked)
    val fileKey = listOf(state.server, state.userName, detailDiscoveryKey(detail.item), state.selectedPartId,
        detail.item.navigationPartId, detail.item.playbackPartId, privateFile, fileAuthorized,
        fileLibraries.map { it.id to it.isSpoiler }, if (privateFile) grantRevision else 0L)
    var files by remember(fileKey) { mutableStateOf<List<MediaFileInfo>>(emptyList()) }
    var filesLoading by remember(fileKey) { mutableStateOf(detail.item.playable) }
    var filesError by remember(fileKey) { mutableStateOf<String?>(null) }
    var filesRetry by remember(fileKey) { mutableStateOf(0) }
    val fileDetailsReady = fileAuthorized && !state.busy
    LaunchedEffect(fileKey, fileDetailsReady, filesRetry) {
        if (!detail.item.playable || !fileDetailsReady) return@LaunchedEffect
        filesLoading = true
        filesError = null
        try {
            files = model.detailFileInformation(detail.item, state.selectedPartId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            filesError = "파일 정보를 불러오지 못했습니다. 다시 시도해 주세요."
        } finally {
            filesLoading = false
        }
    }
    CompactDetailContent(detail = detail, versions = state.versions, selectedPartId = state.selectedPartId,
        busy = state.busy && !state.homeLoading, error = state.error, spoilerUnlocked = state.spoilerUnlocked,
        onPlay = { item, startOver -> model.play(item, startOver) }, onOpenItem = model::openItem,
        onSelectSeason = model::selectSeason, onSelectVersion = model::selectVersion,
        onWatchOptions = onWatchOptions, onWatchedChange = { item, watched -> model.setWatched(item, watched) },
        artwork = { item, modifier -> Poster(item, model, modifier,
            imageUrl = if (item.type == "episode") item.thumbnail ?: item.poster else item.poster) },
        onBack = model::back, onRefreshDetail = model::refresh,
        ratingScope = libraryOrderScope(state.server, state.userName),
        backdropArtwork = { item, modifier ->
            val image = item.backdrop ?: item.thumbnail ?: item.poster
            if (image != null) Poster(item, model, modifier, transparentBackground = true, imageUrl = image)
        },
        discovery = state.detailDiscovery[detailDiscoveryKey(detail.item)], libraries = state.libraries,
        onSelectActor = model::selectDetailActor, onRetryRelated = model::retryRelatedWorks,
        onSearchActorMovies = model::searchDetailActorMovies, onCancelActorMovieSearch = model::cancelDetailActorMovieSearch,
        portrait = { actor, modifier -> Poster(detail.item, model, modifier, imageUrl = actor.portrait,
            placeholder = castIllustration(actor)) },
        fileInformation = if (fileAuthorized) ({
            FileInformationSection(files, filesLoading, filesError, onRetry = { filesRetry++ })
        }) else null)
}

/** Callback-based surface also permits synthetic UI verification without accounts or a server. */
@Composable
internal fun CompactDetailContent(
    detail: MediaDetails,
    versions: List<MediaVersion>,
    selectedPartId: Int?,
    busy: Boolean,
    error: String?,
    spoilerUnlocked: Boolean,
    onPlay: (MediaItem, Boolean) -> Unit,
    onOpenItem: (MediaItem) -> Unit,
    onSelectSeason: (MediaItem) -> Unit,
    onSelectVersion: (Int?) -> Unit,
    onWatchOptions: (MediaItem) -> Unit,
    onWatchedChange: (MediaItem, Boolean) -> Unit,
    artwork: @Composable (MediaItem, Modifier) -> Unit,
    modifier: Modifier = Modifier,
    discovery: DetailDiscoveryState? = null,
    libraries: List<Library> = emptyList(),
    onSelectActor: (CastMember) -> Unit = {},
    onRetryRelated: () -> Unit = {},
    onSearchActorMovies: () -> Unit = {},
    onCancelActorMovieSearch: () -> Unit = {},
    portrait: @Composable (CastMember, Modifier) -> Unit = { _, _ -> },
    fileInformation: (@Composable () -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    onRefreshDetail: (() -> Unit)? = null,
    ratingScope: String? = null,
    childrenLoading: Boolean = busy,
    backdropArtwork: @Composable (MediaItem, Modifier) -> Unit = artwork,
    individualFiles: Boolean = false,
) {
    val item = detail.item
    if (item.isSpoiler && !spoilerUnlocked) return
    val children = detail.children.filter { spoilerUnlocked || !it.isSpoiler }
    val seasons = detail.seasons.filter { spoilerUnlocked || !it.isSpoiler }
    val frame = discovery?.takeIf { detailDiscoveryKey(it.parent) == detailDiscoveryKey(item) }
    val television = LocalContext.current.isTelevision()
    val remote = if (television) rememberDetailRemoteFocus(compactMediaIdentity(item)) else null
    val targets = if (television) discoveryFocusTargets(item, detail.castMembers, frame, libraries, spoilerUnlocked)
        else emptyList()
    MobileDetailContent(item, children, seasons, detail.selectedSeasonId, versions, selectedPartId,
        busy, error, onBack, onRefreshDetail, ratingScope, onPlay, onOpenItem, onSelectSeason, onSelectVersion,
        onWatchOptions, artwork, backdropArtwork, modifier, fileInformation,
        hasDiscovery = detail.castMembers.isNotEmpty() || frame?.let {
            it.relatedItems.isNotEmpty() || it.relatedLoading || it.relatedError != null
        } == true,
        remote = remote, discoveryTargets = targets, onWatchedChange = onWatchedChange,
        childrenLoading = childrenLoading, individualFiles = individualFiles,
    ) {
        DetailDiscoverySections(item, detail.castMembers, frame, libraries, spoilerUnlocked, busy,
            onSelectActor, onOpenItem, onWatchOptions, onRetryRelated, artwork, portrait,
            restoreTarget = remote?.last, requestFocus = remote?.restoreDiscovery == true, focus = remote?.discovery,
            onFocused = { remote?.last = it }, onRestoreDone = { remote?.restoreDiscovery = false },
            onSearchActorMovies = onSearchActorMovies, onCancelActorMovieSearch = onCancelActorMovieSearch)
    }
}
