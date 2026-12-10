package io.mirr.shynigsy.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The former mobile sidebar actions now open from a scrollable panel at the bottom. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MobileMoreMenu(
    spoilerUnlocked: Boolean,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onAppearance: () -> Unit,
    onLibraryOrder: (() -> Unit)? = null,
    onUpdate: (() -> Unit)?,
    onTvQrScan: (() -> Unit)? = {},
    onLogout: () -> Unit,
    onSpoilerAccess: (() -> Unit)?,
    onServerConnection: (() -> Unit)? = null,
    onLanguageStudy: () -> Unit = {},
    onWatchedCollections: (() -> Unit)? = null,
) {
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    ModalBottomSheet(onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier.testTag("mobile-more-sheet")) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = screenHeight * .72f)
            .testTag("mobile-more-actions"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            item(key = "heading") {
                Text("더보기", Modifier.padding(horizontal = 10.dp, vertical = 8.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                AppVersionLabel(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 8.dp))
            }
            if (onServerConnection != null) item(key = "server-connection") {
                MobileMoreAction("서버 연결", cinemaIcon(CinemaGlyph.Settings), "mobile-more-server") {
                    onDismiss(); onServerConnection()
                }
            }
            item(key = "refresh") {
                MobileMoreAction("새로고침", cinemaIcon(CinemaGlyph.Refresh), "mobile-more-refresh") {
                    onDismiss(); onRefresh()
                }
            }
            item(key = "appearance") {
                MobileMoreAction("화면 스타일", cinemaIcon(CinemaGlyph.Palette), "mobile-more-appearance") {
                    onDismiss(); onAppearance()
                }
            }
            item(key = "language-study") {
                MobileMoreAction("어학 학습", Icons.Rounded.MenuBook, "mobile-more-study") {
                    onDismiss(); onLanguageStudy()
                }
            }
            if (onWatchedCollections != null) item(key = "watched-collections") {
                MobileMoreAction("시청 완료 컬렉션", cinemaIcon(CinemaGlyph.Library), "mobile-more-watched-collections") {
                    onDismiss(); onWatchedCollections()
                }
            }
            if (onLibraryOrder != null) item(key = "library-order") {
                MobileMoreAction("라이브러리 순서", cinemaIcon(CinemaGlyph.Library), "mobile-more-library-order") {
                    onDismiss(); onLibraryOrder()
                }
            }
            if (onSpoilerAccess != null) item(key = "spoiler") {
                MobileMoreAction(if (spoilerUnlocked) "스포일러 잠그기" else "잠긴 라이브러리",
                    cinemaIcon(if (spoilerUnlocked) CinemaGlyph.Lock else CinemaGlyph.Unlock), "mobile-more-spoiler") {
                    onDismiss(); onSpoilerAccess()
                }
            }
            if (onUpdate != null) item(key = "update") {
                MobileMoreAction("업데이트", cinemaIcon(CinemaGlyph.Update), "mobile-more-update") {
                    onDismiss(); onUpdate()
                }
            }
            if (onTvQrScan != null) item(key = "tv-login") {
                MobileMoreAction("TV 로그인", cinemaIcon(CinemaGlyph.QrCode), "mobile-more-tv-login") {
                    onDismiss(); onTvQrScan()
                }
            }
            item(key = "account") {
                MobileMoreAction("계정 / 로그아웃", cinemaIcon(CinemaGlyph.Account), "mobile-more-account") {
                    onDismiss(); onLogout()
                }
            }
        }
    }
}

@Composable
private fun MobileMoreAction(label: String, icon: ImageVector, tag: String, onClick: () -> Unit) {
    CompactMenuAction(onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
