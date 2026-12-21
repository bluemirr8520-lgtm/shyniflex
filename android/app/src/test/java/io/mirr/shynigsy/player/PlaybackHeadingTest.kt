package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackSpec
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackHeadingTest {
    private val episode = MediaItem(85, 9, "회차 부제", "episode", showTitle = "작품 제목",
        seasonNumber = 2, episodeNumber = 6, showId = 500, viewItemId = 500)
    private fun spec(item: MediaItem) = PlaybackSpec(title = item.title, url = "https://server/video",
        itemId = item.id, libraryId = item.libraryId, viewItemId = item.viewItemId, partId = 1, sourceItem = item)

    @Test fun headingSurvivesResumeConversionAndEpisodeNavigation() {
        val resume = spec(episode).copy(resumeMs = 42_000L, conversionHeight = 480)
        val restored = PlaybackSpec.fromJson(resume.toJson())
        assertEquals(PlaybackHeading("작품 제목", "시즌 2 6화"), restored.playbackHeading())
        assertEquals("작품 제목", restored.controllerTitle)
        assertEquals("회차 부제", restored.title)
        assertEquals("시즌 2 5화", spec(episode.copy(id = 84, episodeNumber = 5)).playbackHeading().episode)
        assertEquals("시즌 3 1화", spec(episode.copy(id = 86, seasonNumber = 3, episodeNumber = 1)).playbackHeading().episode)
    }

    @Test fun moviesAndMissingNumbersKeepTheirExistingTitle() {
        assertEquals(PlaybackHeading("영화"), spec(episode.copy(type = "movie", title = "영화")).playbackHeading())
        assertEquals(PlaybackHeading("작품 제목"), spec(episode.copy(episodeNumber = null)).playbackHeading())
        assertEquals(PlaybackHeading("회차 부제"), spec(episode).copy(sourceItem = null).playbackHeading())
    }

    @Test fun preserveSpecialsAndHandleAlreadyNumberedTitles() {
        fun caption(item: MediaItem) = spec(item).playbackHeading().episode
        assertEquals("6화", caption(episode.copy(seasonNumber = null)))
        assertEquals("스페셜 0화", caption(episode.copy(seasonNumber = 0, episodeNumber = 0)))
        assertEquals("6화", caption(episode.copy(showTitle = "작품 시즌 2")))
        assertEquals("시즌 2 6화", caption(episode.copy(showTitle = "작품 시즌 12")))
        assertEquals("", caption(episode.copy(showTitle = "작품 S02E06")))
        assertEquals("", caption(episode.copy(showTitle = null, title = "작품 시즌 2 제6회")))
    }

    @Test fun sparseContinueWatchingUsesOnlyExplicitAndConsistentNumbering() {
        val sparse = episode.copy(seasonNumber = null, episodeNumber = null)
        assertEquals("시즌 2 6화", spec(sparse.copy(displaySubtitle = "S02 E06 · 위기")).playbackHeading().episode)
        assertEquals("시즌 2 6화", spec(sparse.copy(title = "시즌 2 · 제6회")).playbackHeading().episode)
        assertEquals("", spec(sparse.copy(displaySubtitle = "2026. 1. 6.")).playbackHeading().episode)
        assertEquals("6화", spec(sparse.copy(episodeNumber = 6, displaySubtitle = "S2 E5")).playbackHeading().episode)
    }

    @Test fun delayedMetadataCannotLabelAnotherEpisode() {
        val sparse = spec(episode.copy(seasonNumber = null, episodeNumber = null, showTitle = null))
        assertEquals(PlaybackHeading("작품 제목", "시즌 2 6화"), sparse.playbackHeading(episode))
        for (stale in listOf(episode.copy(id = 84), episode.copy(libraryId = 10),
            episode.copy(showId = 501), episode.copy(viewItemId = 502), episode.copy(isSpoiler = true))) {
            assertEquals(PlaybackHeading("회차 부제"), sparse.playbackHeading(stale))
        }
    }
}
