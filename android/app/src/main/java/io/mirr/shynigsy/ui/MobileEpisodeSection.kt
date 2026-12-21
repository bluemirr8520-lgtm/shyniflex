package io.mirr.shynigsy.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.mirr.shynigsy.data.MediaItem
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal fun LazyListScope.mobileDetailEpisodes(
    episodes: List<MediaItem>,
    seasons: List<MediaItem>,
    selectedSeason: MediaItem?,
    busy: Boolean,
    onSelectSeason: (MediaItem) -> Unit,
    onOpen: (MediaItem) -> Unit,
    onWatchOptions: (MediaItem) -> Unit,
    onPlay: (MediaItem, Boolean) -> Unit,
    artwork: @Composable (MediaItem, Modifier) -> Unit,
    gutter: Dp, remote: DetailRemoteFocus?, onWatchedChange: (MediaItem, Boolean) -> Unit,
) {
    item(key = "mobile-episode-count", contentType = "episode-count") {
        Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(top = 16.dp, bottom = 8.dp)) {
            Row(Modifier.padding(horizontal = gutter), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("에피소드", Modifier.semantics { heading() }, color = MaterialTheme.colorScheme.onBackground,
                    fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 27.sp)
                if (episodes.isNotEmpty()) Text("${episodes.size}개", Modifier.testTag("mobile-episode-count"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, lineHeight = 20.sp)
            }
            if (seasons.isNotEmpty()) MobileSeasonChips(seasons, selectedSeason, busy, onSelectSeason, gutter, remote)
        }
    }
    items(episodes, key = ::compactMediaIdentity, contentType = { "episode" }) { episode ->
        if (remote != null) {
            Box(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 4.dp)) {
                CompactEpisodeRow(episode, busy, onOpen, onWatchOptions, artwork,
                    modifier = remote.episodeModifier(compactMediaIdentity(episode)),
                    onWatchedChange = onWatchedChange, television = true)
            }
        } else MobileEpisodeRow(episode, busy, onOpen, onWatchOptions, onPlay, artwork, gutter)
    }
}

@Composable
private fun MobileSeasonChips(
    seasons: List<MediaItem>, current: MediaItem?, busy: Boolean, onSelect: (MediaItem) -> Unit,
    gutter: Dp, remote: DetailRemoteFocus?,
) {
    val selectedIndex = seasons.indexOfFirst { it.id == current?.id }.coerceAtLeast(0)
    val state = rememberLazyListState(initialFirstVisibleItemIndex = selectedIndex)
    LaunchedEffect(current?.id) {
        if (state.layoutInfo.visibleItemsInfo.none { it.index == selectedIndex }) state.scrollToItem(selectedIndex)
    }
    val colors = MaterialTheme.colorScheme
    LazyRow(Modifier.fillMaxWidth().padding(top = 10.dp).selectableGroup().testTag("compact-seasons"), state = state,
        contentPadding = PaddingValues(horizontal = gutter), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(seasons, key = ::compactMediaIdentity) { season ->
            val selected = season.id == current?.id
            val label = when (season.seasonNumber) {
                0 -> "스페셜"
                null -> season.title
                else -> "시즌 ${season.seasonNumber}"
            }
            Box(Modifier.heightIn(min = 48.dp)
                .then(remote?.seasonModifier(selected) ?: Modifier).detailActionFocus().clip(CircleShape)
                .selectable(selected = selected, enabled = !busy, role = Role.Tab, onClick = {
                    // A blocking season request disables these chips and clears TV focus.
                    // Queue one jump for the new list, including the empty-season fallback.
                    if (!selected) remote?.jump = DetailSection.EPISODES
                    onSelect(season)
                })
                .testTag("compact-season-${compactMediaIdentity(season)}"), contentAlignment = Alignment.Center) {
                Text(label, Modifier.background(if (selected) colors.onBackground else colors.onBackground.copy(alpha = .075f),
                    CircleShape).padding(horizontal = 16.dp, vertical = 8.dp),
                    color = if (selected) colors.background else colors.onBackground, maxLines = 1,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp)
            }
        }
    }
}

@Composable
private fun MobileEpisodeRow(
    item: MediaItem,
    busy: Boolean,
    onOpen: (MediaItem) -> Unit,
    onWatchOptions: (MediaItem) -> Unit,
    onPlay: (MediaItem, Boolean) -> Unit,
    artwork: @Composable (MediaItem, Modifier) -> Unit,
    gutter: Dp,
) {
    val identity = compactMediaIdentity(item)
    val config = LocalConfiguration.current
    val thumbWidth = (config.screenWidthDp * .385f).dp.coerceIn(90.dp, 192.dp)
    val locale = config.locales[0]
    val date = remember(item.releaseDate, locale) {
        item.releaseDate?.let { day ->
            runCatching { LocalDate.parse(day).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)) }.getOrNull()
        }
    }
    val progress = item.resumeMs.takeIf { !item.watched && it > 0 }
    val watchDescription = when {
        item.watched -> "보았음"
        progress != null -> "${timeLabel(progress)}까지 시청"
        else -> null
    }
    val foreground = MaterialTheme.colorScheme.onBackground
    val secondary = foreground.copy(alpha = .64f)
    Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
        .padding(horizontal = gutter)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .combinedClickable(enabled = !busy, onClick = { onOpen(item) },
                onLongClickLabel = "시청 상태 변경", onLongClick = { onWatchOptions(item) })
            .semantics { if (watchDescription != null) stateDescription = watchDescription }
            .testTag("compact-episode-$identity")
            .padding(horizontal = 6.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            Box(Modifier.width(thumbWidth).aspectRatio(16f / 9f).clip(RoundedCornerShape(7.dp))
                .background(foreground.copy(alpha = .09f)).testTag("compact-episode-art-$identity")) {
                artwork(item, Modifier.fillMaxSize())
                if (item.playable) Box(Modifier.align(Alignment.Center).size(48.dp).clip(CircleShape)
                    .combinedClickable(enabled = !busy, role = Role.Button, onClick = { onPlay(item, item.watched) },
                        onLongClickLabel = "시청 상태 변경", onLongClick = { onWatchOptions(item) })
                    .testTag("mobile-episode-play-$identity"), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.PlayArrow, "${item.title} 재생",
                        Modifier.size(36.dp).background(Color.Black.copy(alpha = .58f), CircleShape).padding(7.dp),
                        tint = Color.White)
                }
                if (item.watched) WatchedBadge(Modifier.align(Alignment.BottomStart).padding(3.dp)
                    .testTag("compact-episode-watched-$identity"), compact = true)
                if (progress != null && item.durationMs > 0) LinearProgressIndicator(
                    progress = { (progress.toDouble() / item.durationMs).coerceIn(0.0, 1.0).toFloat() },
                    color = Color.White, trackColor = Color.Black.copy(alpha = .44f),
                    modifier = Modifier.fillMaxWidth().height(3.dp).align(Alignment.BottomCenter))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    item.episodeNumber?.let { number ->
                        Text("E$number", Modifier.background(foreground.copy(alpha = .085f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp, vertical = 3.dp).testTag("mobile-episode-number-$identity"),
                            color = foreground, fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium)
                    }
                    Text(item.title, color = foreground, fontSize = 14.sp, lineHeight = 19.sp,
                        fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (item.summary.isNotBlank()) Text(item.summary, color = secondary, fontSize = 13.sp, lineHeight = 17.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (date != null) Text(date, Modifier.testTag("mobile-episode-date-$identity"),
                    color = secondary, fontSize = 11.sp, lineHeight = 15.sp, maxLines = 1)
                if (progress != null && item.durationMs <= 0) Text(watchDescription.orEmpty(), color = secondary,
                    fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1)
            }
        }
    }
}
