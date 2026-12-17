package io.mirr.shynigsy.ui

import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import io.mirr.shynigsy.AppState
import io.mirr.shynigsy.R
import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.RecentLibraryStatus
import kotlinx.coroutines.launch

@Composable
internal fun PlezyBrowseHeader(title: String, onBack: () -> Unit,
                              onLibraries: (() -> Unit)?, refresh: () -> Unit) {
    Row(Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 54.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "뒤로") }
        Box(Modifier.weight(1f)) {
        Row(Modifier.heightIn(min = 48.dp)
            .then(if (onLibraries != null) Modifier.clickable(onClick = onLibraries) else Modifier),
            verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f, fill = false), fontWeight = FontWeight.Bold,
                fontSize = 21.sp, lineHeight = 26.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (onLibraries != null) Icon(Icons.Rounded.ExpandMore, "라이브러리 전환")
        }
        }
        if (onLibraries != null) IconButton(onClick = refresh) { Icon(Icons.Rounded.Refresh, "새로고침") }
    }
}

@Composable
internal fun PlezyHome(
    state: AppState,
    onResume: (MediaItem) -> Unit,
    onOpen: (MediaItem) -> Unit,
    onSelect: (MediaItem) -> Unit,
    onLibrary: (Library) -> Unit,
    onWatch: (MediaItem) -> Unit,
    refresh: () -> Unit,
    retryContinue: () -> Unit,
    retryRecent: (Int) -> Unit,
    onAppearance: () -> Unit,
    onMore: () -> Unit,
    artwork: @Composable (MediaItem, String?, Modifier, Boolean) -> Unit,
    remainingCount: @Composable (MediaItem) -> Int? = { null },
) {
    val rows = remember(state.libraries, state.continueItems, state.recentItems, state.spoilerUnlocked) {
        plezyRows(state.libraries, state.continueItems, state.recentItems, state.spoilerUnlocked)
    }
    val continuing = rows.continuing.isNotEmpty()
    val keys = remember(rows.featured) { rows.featured.map(::tvMediaKey) }
    val busy = state.busy && !state.homeLoading
    val shelf = rememberLazyListState()
    // A late continue response can replace six recent posters with a much larger
    // list. Do not let the old lazy provider observe the new page count.
    var anchor by remember(continuing) { mutableStateOf<String?>(null) }
    val pager = key(continuing, keys) {
        val firstPage = remember { anchor?.let(keys::indexOf)?.coerceAtLeast(0) ?: 0 }
        rememberPagerState(initialPage = firstPage) { keys.size }
    }
    val scope = key(pager) { rememberCoroutineScope() }
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.collect { anchor = keys.getOrNull(it) }
    }
    var paused by rememberSaveable { mutableStateOf(false) }
    var touching by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    var interaction by remember { mutableIntStateOf(0) }
    val current = pager.currentPage.coerceIn(0, keys.lastIndex.coerceAtLeast(0))
    val selected = keys.getOrNull(current).orEmpty()
    val motion = remember { MobileContinueBackdropState() }
    ObserveMobileContinueShelf(shelf, keys, enabled = continuing && !busy,
        onBrowse = { interaction++ }, onSettled = { key ->
            rows.continuing.firstOrNull { tvMediaKey(it) == key }?.let(onSelect)
        }, backdrop = motion)
    // Reuse the shelf's measured drag offset, so both artwork and text travel together.
    LaunchedEffect(pager, motion) {
        if (!continuing) return@LaunchedEffect
        snapshotFlow { motion.fromKey to motion.fraction.value }.collect { (key, fraction) ->
            val from = keys.indexOf(key)
            if (from >= 0) {
                val shift = if (from == keys.lastIndex) 0f else fraction.coerceIn(0f, 1f)
                if (shift <= .5f) pager.scrollToPage(from, shift)
                else pager.scrollToPage(from + 1, shift - 1f)
            }
        }
    }
    fun moveTo(index: Int) {
        if (index !in keys.indices) return
        scope.launch { pager.animateScrollToPage(index, animationSpec = tween(420)) }
    }
    rememberContinueBackdropRotation(keys, selected, enabled = visible && !paused && !busy &&
        !touching && !shelf.isScrollInProgress && !pager.isScrollInProgress && motion.fromKey == null,
        interactionRevision = interaction, onAdvance = { moveTo(keys.indexOf(it)) })
    val padding = 13.dp
    BoxWithConstraints(Modifier.fillMaxSize().testTag("plezy-mobile-home")) {
        val wide = maxWidth >= 600.dp
        val scale = (LocalDensity.current.fontScale - 1f).coerceIn(0f, 1.2f)
        val height = if (wide) (maxHeight * .71f).coerceIn(334.dp, 496.dp)
            else (maxHeight * .665f).coerceIn(350.dp, 580.dp)
        val heroHeight = height + 152.dp * scale
        val thumbnail = (maxWidth * .485f).coerceIn(156.dp, 236.dp)
        val poster = (maxWidth * .315f).coerceIn(96.dp, 148.dp)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 22.dp)) {
            item(key = "spotlight") {
                Box(Modifier.fillMaxWidth().height(if (keys.isEmpty()) 174.dp else heroHeight)
                    .onGloballyPositioned { visible = isContinueBackdropVisible(it) }
                    .testTag("plezy-hero")
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            touching = true
                            try {
                                do { val event = awaitPointerEvent(PointerEventPass.Initial) }
                                while (event.changes.any { it.pressed })
                            } finally { touching = false; interaction++ }
                        }
                    }) {
                    if (keys.isNotEmpty()) {
                        // The pager is scoped to the ordered IDs, so positions are stable
                        // for its lifetime. Never index a captured list in a lazy key lambda.
                        key(pager) {
                            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize(),
                                userScrollEnabled = !busy && motion.fromKey == null) { i ->
                                val source = rows.featured.getOrNull(i) ?: return@HorizontalPager
                                val detail = state.continueDetails?.takeIf {
                                    continuing && tvMediaKey(it) == tvMediaKey(source) &&
                                        (state.spoilerUnlocked || !it.isSpoiler)
                                } ?: source
                                PlezyFeature(detail, source, continuing, keys.size > 1, !busy, artwork,
                                    onOpen = { onOpen(source) }, onPlay = {
                                        if (continuing) onResume(source) else onOpen(source)
                                    })
                            }
                        }
                        if (keys.size > 1) {
                            Row(Modifier.align(Alignment.BottomCenter).height(48.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { paused = !paused }, modifier = Modifier.testTag("plezy-rotate")) {
                                    Icon(if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                        if (paused) "자동 넘김 시작" else "자동 넘김 일시정지",
                                        modifier = Modifier.size(19.dp), tint = MaterialTheme.colorScheme.onBackground)
                                }
                                Row(Modifier.clearAndSetSemantics { contentDescription = "전체 ${keys.size}개 중 ${current + 1}번째" },
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    for (i in plezyPageWindow(current, keys.size)) {
                                        Box(Modifier.size(if (i == current) 22.dp else 7.dp, 7.dp)
                                            .background(MaterialTheme.colorScheme.onBackground.copy(
                                                alpha = if (i == current) 1f else .36f), CircleShape))
                                    }
                                }
                                Spacer(Modifier.width(24.dp))
                            }
                        }
                    } else {
                        AsyncImage(R.drawable.cinema_paradiso_backdrop, null, Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop)
                        PlezyFade()
                    }
                    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 16.dp, end = 8.dp)
                        .heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("둘러보기", Modifier.weight(1f), fontSize = 21.sp, lineHeight = 27.sp,
                            fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        IconButton(onClick = refresh, enabled = !busy) {
                            Icon(Icons.Rounded.Refresh, "새로고침", tint = Color.White)
                        }
                        IconButton(onClick = onAppearance) {
                            Icon(Icons.Rounded.Palette, "화면 스타일", tint = Color.White)
                        }
                        IconButton(onClick = onMore) {
                            Box(Modifier.size(32.dp).background(Color(0xFFB47654), CircleShape),
                                contentAlignment = Alignment.Center) {
                                if (state.userName.isBlank()) Icon(Icons.Rounded.Person, "계정 및 더보기",
                                    tint = Color.White, modifier = Modifier.size(20.dp))
                                else Text(state.userName.trim().take(1).uppercase(), fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold, color = Color.White,
                                    modifier = Modifier.clearAndSetSemantics { contentDescription = "계정 및 더보기" })
                            }
                        }
                    }
                }
            }
            if (continuing) item(key = "continue") {
                Column {
                    PlezyShelfTitle("계속 시청", Icons.Rounded.PlayCircle)
                    LazyRow(state = shelf, modifier = Modifier.fillMaxWidth().testTag("home-continue-row"),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(horizontal = padding)) {
                        items(rows.continuing, key = ::tvMediaKey) { item ->
                            PlezyTile(item, thumbnail, true, !busy, artwork, remainingCount,
                                open = { onResume(item) }, watch = { onWatch(item) })
                        }
                    }
                }
            } else if (state.continueError != null || keys.isEmpty()) item(key = "continue-status") {
                Row(Modifier.fillMaxWidth().padding(horizontal = padding, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(when {
                        state.continueLoading || state.homeLoading -> "작품을 불러오는 중입니다"
                        state.continueError != null -> "이어보기를 불러오지 못했습니다"
                        else -> "이어볼 영상이 없습니다"
                    }, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (state.continueError != null) TextButton(onClick = retryContinue) { Text("다시 시도") }
                }
            }
            items(rows.libraries, key = { "recent-${it.id}" }) { library ->
                val media = rows.recent[library.id].orEmpty()
                val status = state.recentLibraryStatus[library.id] ?:
                    if (state.recentLoading) RecentLibraryStatus.LOADING else RecentLibraryStatus.EMPTY
                if (media.isEmpty()) HomeRecentLibraryStatus(library.title, status, { retryRecent(library.id) },
                    Modifier.testTag("home-recent-status-${library.id}"))
                else Column {
                    PlezyShelfTitle("최근 추가된 ${library.title}", Icons.Rounded.WatchLater) { onLibrary(library) }
                    LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(horizontal = padding)) {
                        items(media, key = ::tvMediaKey) { item ->
                            PlezyTile(item, poster, false, !busy, artwork, remainingCount,
                                open = { onOpen(item) }, watch = { onWatch(item) })
                        }
                    }
                    if (status == RecentLibraryStatus.ERROR) HomeRecentLibraryRetry { retryRecent(library.id) }
                }
            }
            state.error?.let { error -> item { Text(error, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) } }
        }
    }
}

@Composable
private fun BoxScope.PlezyFade() {
    val base = MaterialTheme.colorScheme.background
    Box(Modifier.matchParentSize().background(Brush.verticalGradient(
        0f to Color.Black.copy(.55f), .2f to Color.Black.copy(.12f),
        .36f to Color.Black.copy(.05f), .58f to Color.Black.copy(.52f),
        .80f to Color(0xEC090A0C), .91f to Color(0xFD090A0C), 1f to base)))
}

@Composable
private fun PlezyFeature(
    item: MediaItem, source: MediaItem, continuing: Boolean, rotating: Boolean, enabled: Boolean,
    artwork: @Composable (MediaItem, String?, Modifier, Boolean) -> Unit,
    onOpen: () -> Unit, onPlay: () -> Unit,
) {
    val title = plezyTitle(item)
    val meta = plezyMetadata(item)
    val progress = continuePlaybackProgress(item.durationMs.takeIf { it > 0 } ?: source.durationMs, source.resumeMs)
    val episode = plezyEpisode(source)
    val description = item.summary.trim().ifEmpty {
        if (source.type == "episode" && source.title != title) source.title else ""
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xFF191D24))) {
        val art = item.backdrop ?: source.backdrop ?: item.thumbnail ?: source.thumbnail ?: item.poster ?: source.poster
        if (art.isNullOrBlank()) {
            AsyncImage(R.drawable.cinema_paradiso_backdrop, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else key(tvMediaKey(source), art) {
            artwork(source, art, Modifier.fillMaxSize(), true)
        }
        PlezyFade()
        Box(Modifier.matchParentSize().clickable(enabled = enabled, onClickLabel = "작품 상세",
            onClick = onOpen).testTag("cinema-hero-details"))
        val small = maxHeight < 398.dp
        val font = when {
            title.length > 19 || small -> 28.sp
            title.length > 11 -> 32.sp
            title.length > 7 -> 37.sp
            else -> 43.sp
        }
        Column(Modifier.align(Alignment.BottomCenter).padding(horizontal = 18.dp)
            .padding(bottom = if (rotating) 47.dp else 24.dp).widthIn(max = 590.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (small) 6.dp else 10.dp)) {
            Text(title, Modifier.testTag("cinema-hero-title"), style = MaterialTheme.typography.displayMedium.copy(
                fontSize = font, lineHeight = font * 1.17f, fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-1.1).sp, shadow = Shadow(Color.Black.copy(.60f), blurRadius = 16f)),
                maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, color = Color.White)
            if (meta.isNotEmpty()) Text(meta, Modifier.testTag("cinema-hero-meta"), maxLines = 1,
                fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold,
                overflow = TextOverflow.Ellipsis, color = Color.White)
            Button(onClick = onPlay, enabled = enabled, shape = CircleShape,
                modifier = Modifier.heightIn(min = 46.dp).testTag("cinema-hero-resume")
                    .semantics { contentDescription = if (continuing) "$title 이어보기" else "$title 상세 정보" },
                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black)) {
                Icon(if (continuing) Icons.Rounded.PlayArrow else Icons.Rounded.Info,
                    null, Modifier.size(20.dp))
                if (continuing && progress != null) {
                    Box(Modifier.padding(start = 5.dp).width(38.dp).height(6.dp)
                        .clip(CircleShape).background(Color(0xFFBDBDBD))) {
                        Box(Modifier.fillMaxWidth(progress.fraction).fillMaxHeight().background(Color.Black, CircleShape))
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(when {
                    !continuing -> "상세 정보"
                    progress != null && progress.remainingMinutes > 0 -> "${progress.remainingMinutes}분 남음"
                    else -> "이어보기"
                }, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (episode.isNotEmpty() || description.isNotEmpty()) {
                Text(buildAnnotatedString {
                    if (episode.isNotBlank()) withStyle(SpanStyle(color = Color.White, fontWeight = FontWeight.Bold)) {
                        append(episode)
                        if (description.isNotEmpty()) append("  ")
                    }
                    append(description)
                }, Modifier.testTag("cinema-hero-summary"), color = Color(0xFFCBCBCF),
                    textAlign = TextAlign.Center, fontSize = 13.sp, lineHeight = 19.sp,
                    maxLines = if (small) 1 else 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun PlezyShelfTitle(title: String, icon: ImageVector, action: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (action == null) Modifier else Modifier.clickable(onClick = action))
        .heightIn(min = if (action == null) 40.dp else 48.dp).padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Icon(icon, null, Modifier.size(21.dp))
        Text(title, Modifier.weight(1f, fill = false), fontWeight = FontWeight.Medium, fontSize = 19.sp,
            lineHeight = 24.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (action != null) Icon(Icons.Rounded.ChevronRight, "라이브러리 열기", Modifier.size(20.dp))
    }
}

@Composable
private fun PlezyTile(
    item: MediaItem, width: Dp, wide: Boolean, enabled: Boolean,
    artwork: @Composable (MediaItem, String?, Modifier, Boolean) -> Unit,
    remainingCount: @Composable (MediaItem) -> Int?,
    open: () -> Unit, watch: () -> Unit,
) {
    val image = if (!wide) item.poster ?: item.thumbnail ?: item.backdrop
        else if (item.type == "episode") item.thumbnail ?: item.backdrop ?: item.poster
        else item.backdrop ?: item.thumbnail ?: item.poster
    val progress = continuePlaybackProgress(item.durationMs, item.resumeMs)
    val remaining = if (item.type in listOf("show", "tv", "season")) remainingCount(item) else null
    val caption = if (wide || item.type == "episode") continueEpisodeCaption(item) else item.year?.toString()
    Column(Modifier.width(width).testTag("tv-media-${item.libraryId}-${item.id}")
        .combinedClickable(enabled = enabled, onClick = open, onLongClickLabel = "시청 상태 변경",
            onLongClick = if (canChangeWatchState(item)) watch else null)) {
        Box(Modifier.fillMaxWidth().aspectRatio(if (wide) 16f / 9f else 2f / 3f)
            .clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
            artwork(item, image, Modifier.fillMaxSize(), false)
            if (item.watched && (remaining ?: 0) == 0) WatchedBadge(Modifier.align(Alignment.TopEnd).padding(4.dp), compact = true)
            UnwatchedCountBadge(remaining, Modifier.align(Alignment.TopEnd).padding(4.dp))
            if (progress != null && !item.watched) {
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(Color(0x88000000))) {
                    Box(Modifier.fillMaxWidth(progress.fraction).fillMaxHeight().background(Color.White))
                }
            }
        }
        Text(plezyTitle(item), Modifier.padding(top = 4.dp), fontSize = 13.sp, lineHeight = 17.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
        if (!caption.isNullOrBlank()) Text(caption, fontSize = 11.sp,
            lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
