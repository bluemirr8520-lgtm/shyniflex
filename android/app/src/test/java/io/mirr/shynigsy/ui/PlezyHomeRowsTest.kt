package io.mirr.shynigsy.ui

import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaItem
import org.junit.Assert.*
import org.junit.Test

class PlezyHomeRowsTest {
    @Test fun mobileCinemaResetMatchesTheInitialPaletteAndPreservesTvDefaults() {
        assertEquals(0xFF0D0F11.toInt(), CinemaStyle.CINEMA.defaultBackground(television = false))
        for (style in CinemaStyle.entries) {
            assertEquals(style.defaultBackgroundArgb, style.defaultBackground(television = true))
            if (style != CinemaStyle.CINEMA)
                assertEquals(style.defaultBackgroundArgb, style.defaultBackground(television = false))
        }
    }

    private val drama = Library(3, "드라마", "show")
    private val film = Library(5, "영화", "movie")
    private val hiddenLibrary = Library(6, "비공개", "movie", isSpoiler = true)
    private val episode = MediaItem(4, 3, "프롤로그", "episode", showTitle = "시리즈", seasonNumber = 0, episodeNumber = 1)
    private val movie = MediaItem(4, 5, "영화", "movie", backdrop = "movie", year = 2025)
    private val secret = MediaItem(6, 6, "잠금", "movie", poster = "cover", isSpoiler = true)

    @Test fun relockingRemovesPrivateArtworkAndRowsImmediately() {
        val all = listOf(drama, hiddenLibrary, film)
        val mixed = listOf(secret, secret.copy(id = 7, isSpoiler = false), movie, episode, movie)
        val locked = plezyRows(all, mixed, mixed, false)
        assertEquals(listOf(drama, film), locked.libraries)
        assertEquals(listOf(movie, episode), locked.featured)
        assertFalse(locked.recent.containsKey(hiddenLibrary.id))
        assertEquals(secret, plezyRows(all, mixed, mixed, true).featured.first())
        assertTrue(plezyRows(all, listOf(secret), listOf(secret), false).featured.isEmpty())
    }

    @Test fun emptyHistoryShowsVisibleRecentArtworkInLibraryOrder() {
        val recent = listOf(movie, episode.copy(backdrop = "episode"), secret)
        val rows = plezyRows(listOf(drama, film), emptyList(), recent, false)
        assertTrue(rows.continuing.isEmpty())
        assertEquals(listOf("episode", "movie"), rows.featured.map { it.type })
        assertEquals(listOf(movie), rows.recent[5])
        assertEquals(6, plezyRows(listOf(film), emptyList(), (1..16).map { movie.copy(id = it) }, false).featured.size)
    }

    @Test fun seriesUsesTitleAndKeepsSpecials() {
        assertEquals("시리즈", plezyTitle(episode))
        assertEquals("S0 E1", plezyEpisode(episode))
        assertEquals("프롤로그", plezyTitle(episode.copy(showTitle = " ")))
        assertEquals("영화  ·  2025", plezyMetadata(movie))
    }

    @Test fun dotsTrackBothEndsWithoutLimitingTheActualShelf() {
        assertEquals(0..1, plezyPageWindow(1, 2))
        assertEquals(0..4, plezyPageWindow(0, 20))
        assertEquals(6..10, plezyPageWindow(8, 20))
        assertEquals(15..19, plezyPageWindow(19, 20))
        assertTrue(plezyPageWindow(0, 0).isEmpty())
    }
}
