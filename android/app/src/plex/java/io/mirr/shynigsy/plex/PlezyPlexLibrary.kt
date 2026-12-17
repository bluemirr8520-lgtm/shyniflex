package io.mirr.shynigsy.plex

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.ui.*

@Composable
internal fun PlezyPlexLibrary(shelf: PlexPage.Shelf, model: PlexBrowseModel,
    play: (MediaItem, Boolean) -> Unit, onWatch: (MediaItem) -> Unit) {
    val continuing = model.libraryContinue(shelf.library.id)
    val dataset = listOf(shelf.library.id, shelf.sort, shelf.contentType, shelf.watchFilter, shelf.query,
        shelf.startOffset, shelf.indexJumpRevision)
    val indexScope = listOf(model.artworkSession, shelf.library.id, shelf.contentType, shelf.watchFilter, shelf.query)
    LaunchedEffect(indexScope) { model.prepareLibraryIndex() }
    key(indexScope) {
        PlezyBrowseGrid(
            library = shelf.library, media = shelf.items, total = shelf.total, loaded = shelf.nextOffset,
            offset = shelf.startOffset, dataset = dataset, busy = model.busy, error = model.error,
            sort = shelf.sort, contentType = shelf.contentType, query = shelf.query,
            onType = { model.setLibraryOptions(contentType = it) }, onSort = { model.setLibraryOptions(sort = it) },
            onSearch = { model.setLibraryOptions(query = it) }, onLoadMore = model::loadMore, index = model.libraryIndex,
            onJump = model::jumpLibraryIndex, onRetryIndex = model::retryLibraryIndex, watchFilter = shelf.watchFilter,
            onWatchFilter = { model.setLibraryOptions(watchFilter = it) },
            onRetry = { if (shelf.hasMore) model.loadMore() else model.reload() },
            notices = {
                if (shelf.personSearchIncomplete) {
                    Text("인물 검색을 완료하지 못했습니다. 확인된 결과를 표시합니다.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    TextButton(onClick = model::reload, enabled = !model.busy) { Text("다시 시도") }
                }
            },
            continueRow = {
                if (continuing.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth().padding(bottom = 14.dp).testTag("plex-library-continue"),
                        verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text("이어보기", fontSize = 19.sp, lineHeight = 24.sp)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            items(continuing, key = ::tvMediaKey) { item ->
                                Column(Modifier.width(178.dp).testTag("plex-library-continue-${item.libraryId}-${item.id}")) {
                                    CinemaMediaCard(item, wide = true, cinematic = true, onClick = { play(item, false) },
                                        onWatchOptions = { onWatch(item) }) { PlexMediaArtwork(item, model, Modifier.fillMaxSize()) }
                                    if (item.resumeMs > 0) Text("${timeLabel(item.resumeMs)}까지 시청",
                                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        ) { item ->
            PlezyPosterTile(item, { model.openItem(item) }, { onWatch(item) }) { modifier ->
                PlexMediaArtwork(item, model, modifier)
            }
        }
    }
}
