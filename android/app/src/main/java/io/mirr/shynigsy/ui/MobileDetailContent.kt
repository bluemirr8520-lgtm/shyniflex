package io.mirr.shynigsy.ui

import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import io.mirr.shynigsy.isTelevision
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.MediaVersion
import io.mirr.shynigsy.data.resolutionFolders
import kotlinx.coroutines.launch

private val DetailControl = Color(0xFF16181C)

@Composable
internal fun MobileDetailContent(
    item: MediaItem, children: List<MediaItem>, seasons: List<MediaItem>, selectedSeasonId: Int?,
    versions: List<MediaVersion>, selectedPartId: Int?, busy: Boolean, error: String?,
    onBack: (() -> Unit)?, onRefresh: (() -> Unit)?, ratingScope: String?,
    onPlay: (MediaItem, Boolean) -> Unit, onOpen: (MediaItem) -> Unit,
    onSelectSeason: (MediaItem) -> Unit, onSelectVersion: (Int?) -> Unit,
    onWatchOptions: (MediaItem) -> Unit, artwork: @Composable (MediaItem, Modifier) -> Unit,
    backdrop: @Composable (MediaItem, Modifier) -> Unit, modifier: Modifier,
    fileInformation: (@Composable () -> Unit)?, hasDiscovery: Boolean,
    remote: DetailRemoteFocus?, discoveryTargets: List<String>, onWatchedChange: (MediaItem, Boolean) -> Unit,
    childrenLoading: Boolean = busy,
    individualFiles: Boolean = false,
    discovery: @Composable () -> Unit,
) {
    val identity = compactMediaIdentity(item)
    val list = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val cast = if (remote == null) rememberDetailCastAction() else null
    var rate by rememberSaveable(identity) { mutableStateOf(false) }
    var more by rememberSaveable(identity) { mutableStateOf(false) }
    var resolutionDialog by rememberSaveable(identity) { mutableStateOf(false) }
    val target = if (item.playable) item else children.firstOrNull { it.playable && !it.watched && it.resumeMs > 0 }
        ?: children.firstOrNull { it.playable && !it.watched } ?: children.firstOrNull { it.playable }
    val episodes = remember(children) { children.filter { it.type == "episode" } }
    val selectedSeason = seasons.firstOrNull { it.id == selectedSeasonId } ?: seasons.firstOrNull()
    val resolutions = remember(versions) { resolutionFolders(versions) }
    val files = remember(versions) { versions.filter { it.partId > 0 }.distinctBy { it.partId } }
    val hasFileChoice = individualFiles && files.size > 1
    val selectedFile = files.firstOrNull { it.partId == selectedPartId } ?: files.firstOrNull()
    val quality = (resolutions.firstOrNull { folder -> folder.versions.any { it.partId == selectedPartId } }
        ?: resolutions.singleOrNull())?.takeUnless { it.key == "unknown" }?.label
        ?: target?.resolutionLabel ?: item.resolutionLabel
    val metadata = mobileDetailMetadata(item, selectedSeason, quality)
    val canRestart = target != null && target.resumeMs > 0 && !target.watched
    val hasResolutionChoice = !individualFiles && resolutions.size > 1
    val hasMore = canRestart || hasResolutionChoice || children.isNotEmpty() ||
        fileInformation != null || hasDiscovery || onRefresh != null
    val background = MaterialTheme.colorScheme.background
    val lightNavigation = background.luminance() > .45f
    val topOffset = with(LocalDensity.current) { (WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 56.dp).roundToPx() }
    val headingIndex = if (error == null) 1 else 2
    if (remote != null) DetailRemoteNavigation(remote, list, ready = !busy && !childrenLoading,
        canPlay = target != null, episodes = episodes, season = selectedSeason, headingIndex = headingIndex,
        discoveryTargets = discoveryTargets, hasFiles = fileInformation != null)
    fun jumpTo(section: DetailSection) {
        if (remote != null) {
            remote.jump = section
            return
        }
        val index = when (section) {
            DetailSection.EPISODES -> headingIndex
            DetailSection.FILES -> list.layoutInfo.totalItemsCount - 2
            DetailSection.DISCOVERY -> list.layoutInfo.totalItemsCount - 1
        }
        coroutineScope.launch { list.scrollToItem(index.coerceAtLeast(0), scrollOffset = -topOffset) }
    }
    val window = LocalActivity.current?.window
    DisposableEffect(window, lightNavigation) {
        val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val previousStatus = bars?.isAppearanceLightStatusBars
        val previousNavigation = bars?.isAppearanceLightNavigationBars
        val previousContrast = if (Build.VERSION.SDK_INT >= 29) window?.isNavigationBarContrastEnforced else null
        bars?.isAppearanceLightStatusBars = false
        bars?.isAppearanceLightNavigationBars = lightNavigation
        if (Build.VERSION.SDK_INT >= 29 && window != null) window.isNavigationBarContrastEnforced = false
        onDispose {
            if (previousStatus != null) bars.isAppearanceLightStatusBars = previousStatus
            if (previousNavigation != null) bars.isAppearanceLightNavigationBars = previousNavigation
            if (Build.VERSION.SDK_INT >= 29 && previousContrast != null) window?.isNavigationBarContrastEnforced = previousContrast
        }
    }
    BoxWithConstraints(modifier.fillMaxSize().background(background)) {
        val gutter = when {
            remote != null -> (maxWidth * .05f).coerceIn(32.dp, 72.dp)
            maxWidth >= 600.dp -> (maxWidth * .04f).coerceIn(24.dp, 48.dp)
            else -> 16.dp
        }
        val heroHeight = minOf(maxWidth * 1.29f, maxHeight * .62f, 580.dp).coerceAtLeast(244.dp)
        val pageInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
        val bottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
        val back = onBack ?: { backDispatcher?.onBackPressed(); Unit }
        LazyColumn(Modifier.fillMaxSize().testTag("compact-detail"), state = list,
            contentPadding = PaddingValues(bottom = bottom + 20.dp)) {
            item(key = "header") {
                Column {
                    MobileDetailHero(item, heroHeight, gutter, metadata, backdrop, remote, back,
                        if (ratingScope != null) ({ rate = true }) else null) {
                        val actionLabel = when {
                            target?.watched == true -> "다시 재생"
                            canRestart -> "이어보기"
                            else -> "재생"
                        }
                        val episodeLabel = if (!item.playable && target != null && target.episodeNumber != null) {
                            val number = target.episodeNumber
                            val season = target.seasonNumber ?: selectedSeason?.seasonNumber
                            if (season != null) "S${season}E$number" else "${number}화"
                        } else null
                        Button(onClick = { target?.let { onPlay(it, it.watched) } }, enabled = !busy && target != null,
                            modifier = Modifier.heightIn(min = 48.dp)
                                .then(if (remote != null) Modifier.focusRequester(remote.play)
                                    .onFocusChanged { if (it.isFocused) remote.last = null } else Modifier)
                                .detailActionFocus().testTag("compact-detail-play")
                                .semantics { if (episodeLabel != null) contentDescription = "$episodeLabel $actionLabel" },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEDEEEF), contentColor = DetailControl,
                                disabledContainerColor = DetailControl, disabledContentColor = Color.White.copy(alpha = .52f)),
                            shape = CircleShape, contentPadding = PaddingValues(start = 14.dp, end = 18.dp, top = 8.dp, bottom = 8.dp)) {
                            Icon(Icons.Rounded.PlayArrow, null, Modifier.size(21.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(episodeLabel ?: actionLabel, fontWeight = FontWeight.Bold, fontSize = 15.sp, lineHeight = 20.sp)
                        }
                        if (!item.playable && children.isNotEmpty()) {
                            DetailAction("회차 보기", Icons.AutoMirrored.Rounded.List, Modifier.testTag("detail-episode-list"), enabled = !busy) {
                                jumpTo(DetailSection.EPISODES)
                            }
                        } else if (canRestart && target != null) {
                            DetailAction("처음부터 보기", Icons.Rounded.Replay, Modifier.testTag("detail-play-from-start"),
                                enabled = !busy) { onPlay(target, true) }
                        }
                        if (canChangeWatchState(item)) DetailAction(
                            if (item.watched) "시청 완료" else "시청 상태", Icons.Rounded.Check,
                            Modifier.testTag("compact-detail-watch"), enabled = !busy, active = item.watched) { onWatchOptions(item) }
                        if (hasMore) Box {
                            DetailAction("더보기", Icons.Rounded.MoreVert, Modifier.testTag("compact-detail-more")) { more = true }
                            DropdownMenu(more, onDismissRequest = { more = false }) {
                                fun closeAnd(action: () -> Unit) { more = false; action() }
                                if (canRestart && target != null) DropdownMenuItem(
                                    text = { Text("처음부터 보기") }, enabled = !busy,
                                    modifier = Modifier.testTag("compact-detail-restart"),
                                    onClick = { closeAnd { onPlay(target, true) } })
                                if (hasResolutionChoice) DropdownMenuItem(text = { Text("해상도 선택") },
                                    modifier = Modifier.testTag("compact-detail-resolution"), enabled = !busy,
                                    onClick = { closeAnd { resolutionDialog = true } })
                                if (children.isNotEmpty()) DropdownMenuItem(text = { Text("회차 보기") }, enabled = !busy,
                                    modifier = Modifier.testTag("compact-detail-episodes-jump"),
                                    onClick = { closeAnd { jumpTo(DetailSection.EPISODES) } })
                                if (fileInformation != null) DropdownMenuItem(text = { Text("파일 정보") }, enabled = !busy,
                                    onClick = { closeAnd { jumpTo(DetailSection.FILES) } })
                                if (hasDiscovery) DropdownMenuItem(text = { DetailDiscoveryLabel() }, enabled = !busy,
                                    modifier = Modifier.testTag("compact-detail-discovery-jump"),
                                    onClick = { closeAnd { jumpTo(DetailSection.DISCOVERY) } })
                                if (onRefresh != null) DropdownMenuItem(text = { Text("새로고침") },
                                    enabled = !busy, onClick = { closeAnd(onRefresh) })
                            }
                        }
                    }
                    Column(Modifier.fillMaxWidth().windowInsetsPadding(pageInsets).padding(horizontal = gutter)) {
                        if (hasFileChoice) OutlinedButton(onClick = { resolutionDialog = true }, enabled = !busy,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).detailActionFocus().testTag("compact-detail-file-choice"),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                            Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                                Text("파일 선택", fontSize = 12.sp)
                                Text(selectedFile?.label.orEmpty(), fontSize = 13.sp, maxLines = 2,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            Icon(Icons.Rounded.ExpandMore, null, Modifier.size(20.dp))
                        }
                        if (item.summary.isNotBlank()) MobileDetailSynopsis(item.summary)
                        Spacer(Modifier.height(16.dp))
                    }
                }
            }
            if (error != null) item(key = "error") {
                Text(error, Modifier.windowInsetsPadding(pageInsets).padding(horizontal = gutter)
                    .testTag("compact-detail-error"), color = MaterialTheme.colorScheme.error)
            }
            if (!item.playable) {
                mobileDetailEpisodes(episodes, seasons, selectedSeason, busy, onSelectSeason, onOpen,
                    onWatchOptions, onPlay, artwork, gutter, remote, onWatchedChange)
                if (episodes.isEmpty()) item(key = "episode-status") {
                    Text(if (childrenLoading) "회차를 불러오는 중입니다" else "표시할 회차가 없습니다",
                        Modifier.windowInsetsPadding(pageInsets).padding(horizontal = gutter)
                            .testTag(if (childrenLoading) "compact-episodes-loading" else "compact-episodes-empty"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                }
            }
            if (fileInformation != null) item(key = "file-information") {
                Box(Modifier.windowInsetsPadding(pageInsets).padding(horizontal = gutter, vertical = 8.dp)
                    .then(if (remote != null) Modifier.focusRequester(remote.files)
                        .onFocusChanged { if (it.hasFocus) remote.last = "files" } else Modifier)) {
                    fileInformation()
                }
            }
            item(key = "discovery") {
                Column(Modifier.windowInsetsPadding(pageInsets).padding(horizontal = gutter, vertical = 8.dp)) {
                    if (remote != null) {
                        // Keep the focused heading when results arrive so Down reaches the
                        // new cards (or Retry) without focus jumping back to the header.
                        var focused by remember { mutableStateOf(false) }
                        if (focused || discoveryTargets.isEmpty() && (hasDiscovery || remote.jump == DetailSection.DISCOVERY)) {
                            Box(Modifier.padding(bottom = 8.dp).focusRequester(remote.discoveryHeading)
                                .onFocusChanged { focused = it.isFocused }.focusable()
                                .testTag("compact-detail-discovery-heading").semantics { heading() }) {
                                DetailDiscoveryLabel(active = focused)
                            }
                        }
                    }
                    discovery()
                }
            }
        }
        if (remote == null) Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding()
            .windowInsetsPadding(pageInsets).padding(horizontal = 10.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.SpaceBetween) {
            FloatingDetailAction("뒤로", Icons.AutoMirrored.Rounded.ArrowBack, Modifier.testTag("compact-detail-back"),
                back)
            if (cast != null) FloatingDetailAction("화면 전송", Icons.Outlined.Cast, Modifier.testTag("compact-detail-cast"), cast)
        }
    }
    if (rate && ratingScope != null) DetailRatingDialog(item, ratingScope) { rate = false }
    if (resolutionDialog) AlertDialog(onDismissRequest = { resolutionDialog = false },
        title = { Text(if (individualFiles) "파일 선택" else "재생 해상도") }, text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                ResolutionFolderSelector(versions, selectedPartId, !busy, individualFiles = individualFiles) {
                    resolutionDialog = false
                    onSelectVersion(it)
                }
            }
        }, confirmButton = { TextButton(modifier = Modifier.detailActionFocus(), onClick = { resolutionDialog = false }) { Text("닫기") } })
}

private fun mobileDetailMetadata(item: MediaItem, season: MediaItem?, quality: String?): List<String> {
    val seasonNumber = season?.seasonNumber ?: item.seasonNumber
    return listOfNotNull(
        seasonNumber?.let { if (it == 0) "스페셜" else "시즌 $it" } ?: season?.title,
        item.episodeNumber?.let { "${it}화" },
        item.year?.takeUnless { item.type == "episode" }?.toString(),
        (item.durationMs / 60_000).takeIf { it > 0 }?.let { "${it}분" },
        quality,
        item.genres.firstOrNull()
    ).filter { it.isNotBlank() }.distinct().take(4)
}

@Composable
private fun MobileDetailHero(
    item: MediaItem, height: Dp, gutter: Dp, metadata: List<String>,
    backdrop: @Composable (MediaItem, Modifier) -> Unit, remote: DetailRemoteFocus?, back: () -> Unit,
    onRate: (() -> Unit)?, actions: @Composable RowScope.() -> Unit,
) {
    val background = MaterialTheme.colorScheme.background
    val title = if (item.type == "season") item.showTitle?.takeIf { it.isNotBlank() } ?: item.title else item.title
    Box(Modifier.fillMaxWidth().heightIn(min = height).background(DetailControl), contentAlignment = Alignment.BottomStart) {
        Box(Modifier.matchParentSize().testTag("compact-detail-art")) { backdrop(item, Modifier.fillMaxSize()) }
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            0f to Color.Black.copy(alpha = .46f), .22f to Color.Transparent, .45f to Color.Black.copy(alpha = .14f),
            .71f to Color.Black.copy(alpha = .70f), .87f to Color.Black.copy(alpha = .86f), 1f to background)))
        if (remote != null) {
            FloatingDetailAction("뒤로", Icons.AutoMirrored.Rounded.ArrowBack,
                Modifier.align(Alignment.TopStart).padding(start = gutter, top = 20.dp)
                    .focusRequester(remote.back).testTag("compact-detail-back"), back)
        }
        Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(top = height * .35f, bottom = 20.dp)) {
            Text(title, Modifier.padding(horizontal = gutter).testTag("compact-detail-title"),
                color = Color.White, fontWeight = FontWeight.Bold, letterSpacing = (-.9).sp,
                fontSize = if (title.length > 18) 29.sp else 36.sp,
                lineHeight = if (title.length > 18) 36.sp else 43.sp)
            if (metadata.isNotEmpty() || onRate != null) {
                Row(Modifier.fillMaxWidth().padding(top = 6.dp).horizontalScroll(rememberScrollState())
                    .padding(horizontal = gutter), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    metadata.forEachIndexed { index, label ->
                        Text(label, (if (index == 0) Modifier.testTag("compact-detail-metadata") else Modifier)
                            .background(DetailControl.copy(alpha = .86f), CircleShape).padding(horizontal = 11.dp, vertical = 6.dp),
                            color = Color.White, fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
                    }
                    if (onRate != null) Box(Modifier.heightIn(min = 48.dp).detailActionFocus().clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onRate).testTag("compact-detail-rating"),
                        contentAlignment = Alignment.Center) {
                        Row(Modifier.background(DetailControl.copy(alpha = .86f), CircleShape)
                            .padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Outlined.StarBorder, null, Modifier.size(16.dp), tint = Color.White)
                            Text("내 평점", color = Color.White, fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp).horizontalScroll(rememberScrollState()).padding(horizontal = gutter),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
                content = actions)
        }
    }
}

@Composable
private fun MobileDetailSynopsis(summary: String) {
    var expanded by rememberSaveable(summary) { mutableStateOf(false) }
    var clipped by remember(summary) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 24.dp)) {
        Text("줄거리", color = MaterialTheme.colorScheme.onBackground, fontSize = 20.sp, lineHeight = 27.sp,
            fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
        val tv = LocalContext.current.isTelevision()
        Text(summary, Modifier.padding(top = 12.dp, start = 4.dp, end = 4.dp)
            .tvOnlyFocus().focusable(enabled = tv).testTag("compact-detail-summary"),
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = .90f), fontSize = 15.sp,
            lineHeight = 23.sp, maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!expanded) clipped = it.hasVisualOverflow })
        if (clipped || expanded) TextButton(onClick = { expanded = !expanded },
            modifier = Modifier.detailActionFocus().testTag("compact-summary-toggle"), contentPadding = PaddingValues(0.dp)) {
            Text(if (expanded) "접기" else "줄거리 더 보기")
        }
    }
}

@Composable
private fun DetailAction(label: String, image: ImageVector, modifier: Modifier = Modifier,
    enabled: Boolean = true, active: Boolean = false, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = modifier.size(48.dp).detailActionFocus(), enabled = enabled) {
        Box(Modifier.size(45.dp).background(if (active) Color.White else DetailControl, CircleShape),
            contentAlignment = Alignment.Center) {
            Icon(image, label, Modifier.size(21.dp),
                tint = (if (active) DetailControl else Color.White).copy(alpha = if (enabled) 1f else .45f))
        }
    }
}

@Composable
private fun FloatingDetailAction(label: String, image: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = modifier.size(48.dp).detailActionFocus()) {
        Box(Modifier.size(38.dp).background(Color.Black.copy(alpha = .45f), CircleShape),
            contentAlignment = Alignment.Center) { Icon(image, label, Modifier.size(21.dp), tint = Color.White) }
    }
}
