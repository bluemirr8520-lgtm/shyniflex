package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackNeighbors
import io.mirr.shynigsy.data.PlaybackSpec
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking

class ContinuousPlaybackTest {
    private val current = MediaItem(23, 9, "6화", "episode", seasonNumber = 1,
        episodeNumber = 6, viewItemId = 601, showId = 5)
    private val next = current.copy(id = 24, title = "7화", episodeNumber = 7,
        folderKey = "/series", navigationPartId = 91, playbackPartId = 91)
    private val spec = PlaybackSpec("시리즈", "https://example.test/video", itemId = 23,
        libraryId = 9, partId = 90, viewItemId = 601, sourceItem = current, markers = emptyList())

    @Test fun toggleUsesVerifiedNextWithoutNeedingCreditsMarkers() {
        val neighbors = PlaybackNeighbors(nextEpisode = next)
        assertNull(continuousPlaybackTarget(false, spec, neighbors))
        assertEquals(next, continuousPlaybackTarget(true, spec, neighbors))
        assertNull(continuousPlaybackTarget(true, spec, null))
    }

    @Test fun nextMustRetainVerifiedViewAndPartEvidenceEvenWhenTheServerHidesFilePaths() {
        val hiddenPath = next.copy(folderKey = null)
        assertEquals(hiddenPath, continuousPlaybackTarget(true, spec, PlaybackNeighbors(nextEpisode = hiddenPath)))
        for (bad in listOf(next.copy(navigationPartId = null), next.copy(viewItemId = 602),
            next.copy(showId = 6), next.copy(navigationPartId = 90), next.copy(isSpoiler = true))) {
            assertNull(continuousPlaybackTarget(true, spec, PlaybackNeighbors(nextEpisode = bad)))
        }
        assertNull(continuousPlaybackTarget(true, spec.copy(sourceItem = current.copy(type = "movie")),
            PlaybackNeighbors(nextEpisode = next)))
    }

    @Test fun consecutiveEofsResolveEachEpisodeAndRecoverOneInterruptedRead() = runBlocking {
        var reads = 0
        val first = resolveContinuousEpisode(spec, null, { true }) {
            if (++reads == 1) throw java.net.SocketTimeoutException()
            PlaybackNeighbors(nextEpisode = next)
        }
        assertEquals(next, first)
        assertEquals(2, reads)
        val second = spec.copy(itemId = next.id, partId = 91, sourceItem = next)
        val third = next.copy(id = 25, episodeNumber = 8, navigationPartId = 92, playbackPartId = 92)
        assertEquals(third, resolveContinuousEpisode(second, PlaybackNeighbors(nextEpisode = next), { true }) {
            PlaybackNeighbors(nextEpisode = third)
        })
    }

    @Test fun finalEpisodeAndCancelledOrDeniedLookupsDoNotOpenAnotherItem() = runBlocking {
        var reads = 0
        assertNull(resolveContinuousEpisode(spec, null, { true }) { reads++; PlaybackNeighbors() })
        assertNull(resolveContinuousEpisode(spec, PlaybackNeighbors(nextEpisode = next), { false }) {
            error("Stale episode lookup")
        })
        val denied = runCatching {
            resolveContinuousEpisode(spec, null, { true }) {
                reads++
                throw io.mirr.shynigsy.data.ApiException("denied", 403)
            }
        }
        assertEquals(403, (denied.exceptionOrNull() as io.mirr.shynigsy.data.ApiException).status)
        assertEquals(2, reads)
    }

    @Test fun duplicateNaturalEndEventsCannotStartConcurrentHandoffs() {
        val gate = ContinuousPlaybackGate()
        assertTrue(gate.begin()); assertTrue(gate.isActive()); assertFalse(gate.begin())
        gate.reset(); assertFalse(gate.isActive()); assertTrue(gate.begin())
    }

    @Test fun firstFileEofNeverSkipsRemainingPartsToTheNextEpisode() {
        val neighbors = PlaybackNeighbors(nextEpisode = next)
        val first = spec.copy(durationMs = 60_000, plexTimelineOffsetMs = 0,
            plexTimelineDurationMs = 100_000, plexPartIndex = 0, plexPartCount = 2)
        val last = first.copy(durationMs = 40_000, plexTimelineOffsetMs = 60_000, plexPartIndex = 1)
        assertNull(continuousPlaybackTarget(true, first, neighbors))
        assertNull(continuousPlaybackTarget(true, last.copy(plexTimelineOffsetMs = null), neighbors))
        assertEquals(next, continuousPlaybackTarget(true, last, neighbors))
    }

    @Test fun frameSeenDuringProbeFinishesOnlyAfterEngineSettles() {
        assertFalse(canFinishPlaybackHandoff(true, true, true))
        assertTrue(canFinishPlaybackHandoff(true, true, false))
        assertFalse(canFinishPlaybackHandoff(true, false, false))
        assertFalse(canFinishPlaybackHandoff(false, true, false))
    }
}
