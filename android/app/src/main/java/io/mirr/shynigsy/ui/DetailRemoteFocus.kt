package io.mirr.shynigsy.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.composed
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.mirr.shynigsy.isTelevision
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import io.mirr.shynigsy.data.MediaItem

/** One vertical list owns the header, episodes, file information and discovery.
 * Store only the logical target across navigation, never a detached focus node. */
internal class DetailRemoteFocus(saved: MutableState<String?>) {
    var last by saved
    var initial = true
    var jump by mutableStateOf<DetailSection?>(null)
    val play = FocusRequester()
    val back = FocusRequester()
    val season = FocusRequester()
    val episode = FocusRequester()
    val files = FocusRequester()
    val discovery = FocusRequester()
    val discoveryHeading = FocusRequester()
    var episodeKey by mutableStateOf<String?>(null)
    var restoreDiscovery by mutableStateOf(false)

    fun episodeModifier(episodeId: String) = Modifier
        .then(if (episodeId == episodeKey) Modifier.focusRequester(episode) else Modifier)
        .onFocusChanged { if (it.hasFocus) last = episodeId }

    fun seasonModifier(selected: Boolean) = Modifier
        .then(if (selected) Modifier.focusRequester(season) else Modifier)
        .onFocusChanged { if (it.hasFocus) last = "season" }
}

internal enum class DetailSection { EPISODES, FILES, DISCOVERY }

@Composable
internal fun rememberDetailRemoteFocus(identity: String): DetailRemoteFocus {
    val saved = rememberSaveable(identity) { mutableStateOf<String?>(null) }
    return remember(identity) { DetailRemoteFocus(saved) }
}

/** Only entry, Back restoration and explicit menu actions request focus.
 * Updating unrelated metadata must not pull focus out of an episode or the sidebar. */
@Composable
internal fun DetailRemoteNavigation(
    remote: DetailRemoteFocus,
    list: LazyListState,
    ready: Boolean,
    canPlay: Boolean,
    episodes: List<MediaItem>,
    season: MediaItem?,
    headingIndex: Int,
    discoveryTargets: List<String>,
    hasFiles: Boolean,
) {
    val input = LocalInputModeManager.current
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val jump = remote.jump
    LaunchedEffect(ready, windowFocused, jump, season?.id, discoveryTargets.isEmpty()) {
        if (!ready || !windowFocused || (!remote.initial && jump == null)) return@LaunchedEffect
        input.requestInputMode(InputMode.Keyboard)
        val previous = remote.last
        val episodeIndex = episodes.indexOfFirst { compactMediaIdentity(it) == previous }
        val section = jump ?: when {
            previous in discoveryTargets -> DetailSection.DISCOVERY
            episodeIndex >= 0 || previous == "season" && season != null -> DetailSection.EPISODES
            previous == "files" && hasFiles -> DetailSection.FILES
            canPlay -> null
            season != null || episodes.isNotEmpty() -> DetailSection.EPISODES
            discoveryTargets.isNotEmpty() -> DetailSection.DISCOVERY
            else -> null
        }
        val count = list.layoutInfo.totalItemsCount
        val target = when (section) {
            DetailSection.EPISODES -> {
                val restoreSeason = jump == null && previous == "season" && season != null
                if (episodes.isEmpty() || restoreSeason) {
                    list.scrollToItem(headingIndex)
                    if (season != null) remote.season else null
                } else {
                    val index = if (jump == null) episodeIndex.coerceAtLeast(0) else 0
                    remote.episodeKey = compactMediaIdentity(episodes[index])
                    // Include the season selector above the first episode.
                    list.scrollToItem(if (index == 0) headingIndex else headingIndex + 1 + index)
                    remote.episode
                }
            }
            DetailSection.FILES -> {
                if (hasFiles) {
                    list.scrollToItem((count - 2).coerceAtLeast(0))
                    remote.files
                } else null
            }
            DetailSection.DISCOVERY -> {
                list.scrollToItem((count - 1).coerceAtLeast(0))
                remote.restoreDiscovery = discoveryTargets.isNotEmpty()
                // The nested row scrolls to a card itself. Loading or unavailable cards
                // still need a visible landing point after the header leaves composition.
                if (discoveryTargets.isEmpty()) remote.discoveryHeading else null
            }
            null -> {
                list.scrollToItem(0)
                if (canPlay) remote.play else remote.back
            }
        }
        if (target != null) {
            withFrameNanos { }
            // A new page or a season update can detach the destination mid-scroll.
            try {
                target.requestFocus()
            } catch (_: IllegalStateException) {
                // Leave normal D-pad traversal available instead of targeting a stale row.
            }
        }
        remote.initial = false
        remote.jump = null
    }
}

internal fun Modifier.detailActionFocus(): Modifier = composed {
    if (!LocalContext.current.isTelevision()) return@composed this
    var focused by remember { mutableStateOf(false) }
    onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier)
}
