package io.mirr.shynigsy.ui

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.mirr.shynigsy.data.LibraryContentType
import io.mirr.shynigsy.data.LibrarySort
import io.mirr.shynigsy.data.MediaItem

/** Keep card bounds fixed while the remote moves between rows. */
@Composable
internal fun PlezyTvCatalogCard(
    item: MediaItem,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
    remaining: Int? = null,
    selected: Boolean = false,
    onSelect: () -> Unit = {},
    onClick: () -> Unit,
    onWatchOptions: () -> Unit,
    artwork: @Composable () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val highlighted = focused || selected
    val shape = RoundedCornerShape(8.dp)
    val colors = MaterialTheme.colorScheme
    val progress = if (item.watched) null else continuePlaybackProgress(item.durationMs, item.resumeMs)
    val canChange = canChangeWatchState(item)
    Column(modifier.testTag("tv-media-${item.libraryId}-${item.id}")
        .semantics { this.selected = highlighted }
        .onFocusChanged {
            focused = it.isFocused
            if (focused) onSelect()
        }
        .onPreviewKeyEvent { event ->
            if (!canChange || event.nativeKeyEvent.keyCode != KeyEvent.KEYCODE_MENU) false
            else {
                if (event.nativeKeyEvent.action == KeyEvent.ACTION_UP) onWatchOptions()
                true
            }
        }
        .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
            onClick = onClick, onLongClickLabel = "시청 상태 변경",
            onLongClick = if (canChange) onWatchOptions else null)) {
        val frame = when {
            focused -> Modifier.border(3.dp, colors.onSurface, shape)
            selected -> Modifier.border(2.dp, colors.primary, shape)
            else -> Modifier
        }
        Box(Modifier.fillMaxWidth().aspectRatio(if (wide) 16f / 9f else 2f / 3f)
            .then(frame).clip(shape).background(colors.surfaceVariant)) {
            artwork()
            val badge = Modifier.align(Alignment.TopEnd).padding(6.dp)
            if (item.watched && (remaining ?: 0) == 0) WatchedBadge(badge, compact = true)
            else UnwatchedCountBadge(remaining, badge)
            if (progress != null) LinearProgressIndicator(
                progress = { progress.fraction }, color = Color.White, trackColor = Color.Black.copy(alpha = .55f),
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .padding(horizontal = 7.dp, vertical = 6.dp).height(3.dp))
        }
        Text(plezyTitle(item), Modifier.padding(top = 5.dp), fontSize = 14.sp, lineHeight = 18.sp,
            color = if (highlighted) colors.primary else colors.onSurface,
            fontWeight = if (highlighted) FontWeight.Bold else FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        val caption = when {
            item.localResumeOnly -> continueEpisodeCaption(item)
            item.type == "episode" -> if (wide) continueEpisodeCaption(item) else episodeLabel(item)
            else -> item.year?.toString() ?: item.displaySubtitle?.takeIf { it.isNotBlank() }
                ?: item.genres.firstOrNull().orEmpty()
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(caption, Modifier.weight(1f), color = colors.onSurfaceVariant,
                fontSize = 12.sp, lineHeight = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (wide && progress != null && progress.remainingMinutes > 0) {
                Text("${progress.remainingMinutes}분 남음", fontSize = 12.sp, lineHeight = 15.sp,
                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** The shortcuts use the same server sort fields as the mobile library. */
@Composable
internal fun PlezyTvSortTabs(
    type: LibraryContentType, sort: LibrarySort, busy: Boolean, total: Int, offset: Int,
    onSort: (LibrarySort) -> Unit,
) {
    val choices = remember(type) {
        buildList {
            add("둘러보기" to LibrarySort.TITLE_ASC)
            add("최근 추가" to LibrarySort.RECENT)
            when (type) {
                LibraryContentType.MOVIES -> add("평점순" to LibrarySort.RATING)
                LibraryContentType.SHOWS, LibraryContentType.EPISODES -> add("최근 에피소드" to LibrarySort.LATEST_EPISODE)
                LibraryContentType.SEASONS -> Unit
            }
        }
    }
    FlowRow(Modifier.fillMaxWidth().testTag("tv-library-tabs"), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        choices.forEach { (label, order) ->
            PlezyTvAction(label, Modifier.testTag("tv-library-tab-${order.name}"),
                enabled = !busy, selected = sort == order) {
                if (sort != order) onSort(order)
            }
        }
        Text(if (offset > 0) "총 ${total}개 · ${offset + 1}번째부터" else "${total}개",
            modifier = Modifier.align(Alignment.CenterVertically).padding(start = 4.dp),
            fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
