package io.mirr.shynigsy.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import io.mirr.shynigsy.data.MediaItem

/** These foregrounds belong to the dark artwork scrim, independently of the user's page color. */
internal val cinemaHeroForeground: Color
    @Composable get() = when (LocalCinemaStyle.current) {
        CinemaStyle.CINEMA -> Color.White
        CinemaStyle.OTT -> Color.White
        CinemaStyle.LOUNGE -> MaterialTheme.colorScheme.onBackground
    }

internal val cinemaHeroAccent: Color
    @Composable get() = when (LocalCinemaStyle.current) {
        CinemaStyle.CINEMA -> Color.White
        CinemaStyle.OTT -> Color(0xFF79DFC5)
        CinemaStyle.LOUNGE -> MaterialTheme.colorScheme.primary
    }

/** Descriptive enrichment cannot replace the exact row item or its current resume position. */
@Composable
internal fun CinemaHomeHeroContent(
    hero: MediaItem,
    source: MediaItem,
    compact: Boolean,
    busy: Boolean,
    onResume: (MediaItem) -> Unit,
    onResumeFocus: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onDetails: ((MediaItem) -> Unit)? = null,
    continuing: Boolean = true,
) {
    val style = LocalCinemaStyle.current
    val foreground = cinemaHeroForeground
    val muted = if (style == CinemaStyle.LOUNGE) foreground else foreground.copy(alpha = .88f)
    val progress = if (continuing)
        continuePlaybackProgress(hero.durationMs.takeIf { it > 0 } ?: source.durationMs, source.resumeMs) else null
    val meta = listOf(plezyEpisode(source), plezyMetadata(hero)).filter(String::isNotBlank).joinToString("  ·  ")
    val title = source.showTitle?.takeIf { it.isNotBlank() } ?: plezyTitle(hero)
    var resumeFocused by remember { mutableStateOf(false) }
    var detailsFocused by remember { mutableStateOf(false) }
    BoxWithConstraints(modifier.testTag("cinema-home-hero")) {
        val fontScale = LocalDensity.current.fontScale
        val condensed = maxHeight / fontScale < (if (compact) 290.dp else 330.dp)
        val veryShort = maxHeight / fontScale < 207.dp
        val summaryLines = when {
            maxHeight / fontScale < 235.dp -> 1
            condensed || compact || style != CinemaStyle.CINEMA -> 2
            else -> 3
        }
        val widthFraction = if (compact) 1f else if (style == CinemaStyle.LOUNGE) .62f else .70f
        val sidePadding = if (compact) 24.dp else if (style == CinemaStyle.LOUNGE) 40.dp else 36.dp
        val stackActions = (maxWidth * widthFraction - sidePadding - 22.dp) / fontScale < 280.dp
        val loungeMobile = style == CinemaStyle.LOUNGE && compact
        val bottomPadding = if (condensed) 12.dp else 24.dp
        val titleSize = when (style) {
            CinemaStyle.CINEMA -> if (condensed) { if (compact) 28.sp else 36.sp } else { if (compact) 32.sp else 44.sp }
            CinemaStyle.OTT -> if (condensed) { if (compact) 30.sp else 38.sp } else { if (compact) 34.sp else 46.sp }
            CinemaStyle.LOUNGE -> if (condensed) { if (compact) 27.sp else 34.sp } else { if (compact) 31.sp else 42.sp }
        }
        Column(
            Modifier.fillMaxWidth(widthFraction).fillMaxHeight()
                .padding(start = sidePadding, end = 22.dp,
                    top = if (condensed) 12.dp else 28.dp, bottom = bottomPadding),
            verticalArrangement = Arrangement.Bottom,
        ) {
          Column(Modifier.fillMaxWidth().then(if (loungeMobile)
              Modifier.loungeHeroTextSurface(MaterialTheme.colorScheme.background, sidePadding, 22.dp, bottomPadding)
              else Modifier), verticalArrangement = Arrangement.spacedBy(
                  if (condensed) 6.dp else if (style == CinemaStyle.LOUNGE && !compact) 14.dp else 10.dp)) {
            Text(title, color = foreground,
                fontFamily = if (style == CinemaStyle.OTT) FontFamily.SansSerif else FontFamily.Serif,
                fontSize = titleSize, lineHeight = titleSize * 1.2f,
                fontWeight = when (style) { CinemaStyle.OTT -> FontWeight.Bold; CinemaStyle.LOUNGE -> FontWeight.Medium; else -> FontWeight.ExtraBold },
                maxLines = if (condensed) 1 else 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("cinema-hero-title"))
            if (meta.isNotEmpty()) Text(meta, color = muted,
                style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("cinema-hero-meta"))
            if (!veryShort && !loungeMobile && hero.summary.isNotBlank()) Text(hero.summary,
                color = muted, style = MaterialTheme.typography.bodyMedium,
                maxLines = summaryLines,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("cinema-hero-summary"))

            val resumeAction: @Composable () -> Unit = {
                if (continuing) CinemaHeroAction(label = "이어보기", accent = true, enabled = !busy,
                    onClick = { onResume(source) }, onFocus = {
                        resumeFocused = it
                        onResumeFocus(resumeFocused || detailsFocused)
                    }, modifier = Modifier.testTag("cinema-hero-resume").semantics {
                        contentDescription = "${source.showTitle ?: source.title}, 이어보기"
                    })
            }
            val detailsAction: @Composable () -> Unit = {
                onDetails?.let { open ->
                    CinemaHeroAction(label = "상세 정보", accent = !continuing, play = false, enabled = !busy,
                        onClick = { open(source) }, onFocus = {
                            detailsFocused = it
                            onResumeFocus(resumeFocused || detailsFocused)
                        }, modifier = Modifier.testTag("cinema-hero-details"))
                }
            }
            if (stackActions && onDetails != null) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    resumeAction()
                    detailsAction()
                }
            } else Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                resumeAction()
                detailsAction()
            }
            if (progress != null && !veryShort && !stackActions) Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LinearProgressIndicator(progress = { progress.fraction }, color = cinemaHeroAccent,
                    trackColor = foreground.copy(alpha = .24f),
                    modifier = Modifier.width(if (style == CinemaStyle.OTT) 80.dp else 64.dp).height(2.dp).testTag("cinema-hero-progress"))
                Text("${progress.remainingMinutes}분 남음", color = muted,
                    style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("cinema-hero-remaining"))
            }
          }
        }
    }
}

/** Its height follows real text wrapping; the image above remains vivid on every phone size. */
internal fun Modifier.loungeHeroTextSurface(background: Color, start: Dp, end: Dp, bottom: Dp): Modifier = drawWithCache {
    val left = -start.toPx()
    val width = size.width + start.toPx() + end.toPx()
    val fade = 48.dp.toPx()
    val brush = Brush.verticalGradient(listOf(Color.Transparent, background), startY = -fade, endY = 0f)
    onDrawBehind {
        drawRect(brush, topLeft = Offset(left, -fade), size = Size(width, fade))
        drawRect(background, topLeft = Offset(left, 0f), size = Size(width, size.height + bottom.toPx()))
    }
}

/** One pill marks the primary action; remote focus adds a single clear outline. */
@Composable
private fun CinemaHeroAction(
    label: String,
    accent: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onFocus: (Boolean) -> Unit,
    play: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val colors = MaterialTheme.colorScheme
    val focus = focused || pressed
    val light = cinemaHeroForeground
    val dark = if (LocalCinemaStyle.current == CinemaStyle.LOUNGE) colors.background else Color(0xFF101114)
    val fill = if (accent) light else dark.copy(alpha = .62f)
    Button(onClick = onClick, enabled = enabled, interactionSource = interaction,
        shape = RoundedCornerShape(50), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
        border = BorderStroke(if (focus) 3.dp else 1.dp,
            if (focus) (if (accent) dark else light) else light.copy(alpha = .32f)),
        colors = ButtonDefaults.buttonColors(containerColor = fill, contentColor = if (accent) dark else light,
            disabledContainerColor = fill.copy(alpha = .35f), disabledContentColor = light.copy(alpha = .55f)),
        modifier = modifier.heightIn(min = 48.dp).onFocusChanged { onFocus(it.isFocused) }) {
        androidx.compose.material3.Icon(if (play) Icons.Rounded.PlayArrow else Icons.Rounded.Info,
            null, Modifier.size(21.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelLarge,
            fontWeight = if (accent) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
