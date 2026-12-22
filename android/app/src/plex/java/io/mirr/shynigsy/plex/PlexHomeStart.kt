package io.mirr.shynigsy.plex

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import coil3.imageLoader
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.size.Precision
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.RecentLibraryStatus
import io.mirr.shynigsy.ui.plezyRows
import io.mirr.shynigsy.ui.plezyTileArtwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Presentation only. Keep every authorized library in the picker and in the model
// so that refresh, playback, and navigation don't depend on image availability.
internal fun PlexPage.Home.visibleLibraries(order: List<Library>): List<Library> {
    val populated = recent.mapTo(HashSet()) { it.libraryId }
    val settled = showEmptyWelcome()
    return order.filter { library ->
        library.id in populated || when (recentLibraryStatus[library.id]) {
            RecentLibraryStatus.EMPTY -> settled
            RecentLibraryStatus.ERROR -> true
            else -> false
        }
    }
}

internal data class PlexFirstArt(val url: String, val hero: Boolean)

internal fun PlexPage.Home.firstArtwork(largeScreen: Boolean): List<PlexFirstArt> {
    val rows = plezyRows(libraries, ongoing, recent, unlocked = false)
    val wide = rows.continuing.isNotEmpty()
    val firstRow = if (wide) rows.continuing else rows.libraries.firstNotNullOfOrNull {
        rows.recent[it.id]?.takeIf { items -> items.isNotEmpty() }
    }.orEmpty()
    val maxCards = if (largeScreen) 6 else if (wide) 3 else 4
    return buildList {
        rows.featured.firstOrNull()?.let { it.backdrop ?: it.thumbnail ?: it.poster }
            ?.let { add(PlexFirstArt(it, true)) }
        for (item in firstRow.take(maxCards)) {
            plezyTileArtwork(item, wide)?.let { add(PlexFirstArt(it, false)) }
        }
    }.distinctBy { it.url }
}

// Only revisioned PMS pictures can be reused after process death. The server
// and account scope is a digest, never the raw token. No stream or query URLs.
private val versionedPicture = Regex("/library/metadata/[0-9]+/(thumb|art)/[0-9]+$")
internal fun plexPictureDiskKey(scope: String?, url: String): String? {
    if (scope.isNullOrBlank()) return null
    val parsed = url.toHttpUrlOrNull() ?: return null
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.query != null ||
        parsed.fragment != null || !versionedPicture.containsMatchIn(parsed.encodedPath)) return null
    return "plex-home:$scope:$url"
}

internal fun plexArtworkRequest(context: Context, model: PlexBrowseModel, url: String?, home: Boolean): ImageRequest.Builder? {
    if (url.isNullOrBlank()) return null
    val headers = model.headersFor(url)
    if (headers.isEmpty()) return null
    val key = "${model.artworkSession}:$url"
    val diskKey = if (home) plexPictureDiskKey(model.libraryOrderScope, url) else null
    return ImageRequest.Builder(context).data(url).memoryCacheKey(key)
        .httpHeaders(NetworkHeaders.Builder().apply { headers.forEach { (name, value) -> set(name, value) } }.build())
        .apply {
            if (diskKey != null) diskCacheKey(diskKey) else diskCachePolicy(CachePolicy.DISABLED)
            if (home) placeholderMemoryCacheKey(key)
        }
}

@Composable
internal fun plexPageForDisplay(source: PlexPage, order: List<Library>, model: PlexBrowseModel,
                                largeScreen: Boolean): PlexPage {
    // Kept across detail, player and library navigation, reset by the account key.
    var shown by remember(model.artworkSession) { mutableStateOf(false) }
    if (source == PlexPage.Login) return PlexPage.Home(emptyList(), continueLoading = true)
    if (source !is PlexPage.Home) return source
    val home = remember(source, order) { source.copy(libraries = source.visibleLibraries(order)) }
    if (shown) return home
    val targets = remember(home, largeScreen) { home.firstArtwork(largeScreen) }
    if (targets.isEmpty()) {
        if (home.showEmptyWelcome() || home.ongoing.isNotEmpty() || home.recent.isNotEmpty()) {
            LaunchedEffect(Unit) { shown = true }
        }
        return home
    }

    // One deadline for the first viewport, even if a late continue-watching
    // response replaces the initial recent row. Never await every library.
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        delay(750)
        shown = true
    }
    LaunchedEffect(targets) {
        coroutineScope {
            for (target in targets) launch {
                val builder = plexArtworkRequest(context, model, target.url, home = true) ?: return@launch
                val request = builder.size(if (target.hero) 1440 else 640, if (target.hero) 900 else 480)
                    .precision(Precision.INEXACT).build()
                try {
                    context.imageLoader.execute(request)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // A bad cover must not block the shelf or other images.
                }
            }
        }
        shown = true
    }
    return PlexPage.Home(emptyList(), continueLoading = true, continueError = home.continueError)
}
