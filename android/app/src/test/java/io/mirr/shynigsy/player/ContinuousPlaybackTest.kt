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
        assertNull(resolveContinuousEpisode(spec, null, { true }) { reads++; PlaybackNeighbors(finalEpisode = true) })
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

    @Test fun emptyEpisodeMetadataIsRetriedButNeverTreatedAsAFinale() = runBlocking {
        var reads = 0
        val recovered = resolveContinuousEpisode(spec, PlaybackNeighbors(finalEpisode = true), { true }) {
            if (++reads == 1) PlaybackNeighbors() else PlaybackNeighbors(nextEpisode = next)
        }
        assertEquals(next, recovered)
        assertEquals(2, reads)
        val missing = runCatching {
            resolveContinuousEpisode(spec, null, { true }) {
                reads++
                PlaybackNeighbors(next = next)
            }
        }
        assertTrue(missing.exceptionOrNull() is EpisodeLookupIncomplete)
        assertEquals(4, reads)
    }

    @Test fun staleOrCancelledEpisodeLookupCannotStartANewVideo() = runBlocking {
        var valid = true
        var reads = 0
        assertNull(resolveContinuousEpisode(spec, null, { valid }) {
            reads++
            valid = false
            PlaybackNeighbors(nextEpisode = next)
        })
        assertEquals(1, reads)
        val recovered = resolveContinuousEpisode(spec, null, { true }) {
            if (++reads == 2) throw java.io.IOException(java.net.SocketTimeoutException())
            PlaybackNeighbors(nextEpisode = next)
        }
        assertEquals(next, recovered)
        assertEquals(3, reads)
    }

    @Test fun plexRetriesUnavailableServiceButNeverDeniedEpisodeLookups() = runBlocking {
        var reads = 0
        assertEquals(next, resolveContinuousEpisode(spec, null, { true }) {
            if (++reads == 1) throw io.mirr.shynigsy.data.PlexRequestException(503, "busy")
            PlaybackNeighbors(nextEpisode = next)
        })
        val denied = runCatching {
            resolveContinuousEpisode(spec, null, { true }) {
                reads++
                throw io.mirr.shynigsy.data.PlexRequestException(403, "denied")
            }
        }
        assertTrue(denied.exceptionOrNull() is io.mirr.shynigsy.data.PlexRequestException)
        assertEquals(3, reads)
    }

    @Test fun retryAfterPreparationFailureReadsFreshMetadataOnlyOnExplicitChoice() = runBlocking {
        val replacement = next.copy(navigationPartId = 104, playbackPartId = 104)
        val requests = mutableListOf<Int?>()
        var reads = 0
        var choices = 0
        val prepared = prepareNextEpisode(spec, PlaybackNeighbors(nextEpisode = next), { true },
            lookup = { reads++; PlaybackNeighbors(nextEpisode = replacement) },
            retry = { choices++; true }) { item ->
            requests += item.playbackPartId
            if (item == next) throw java.io.IOException("expired decision")
            spec.copy(itemId = item.id, sourceItem = item, partId = requireNotNull(item.playbackPartId))
        }
        assertEquals(104, prepared?.partId)
        assertEquals(listOf(91, 104), requests)
        assertEquals(1, choices)
        assertEquals(1, reads)
        assertNull(prepareNextEpisode(spec, null, { true },
            lookup = { PlaybackNeighbors(finalEpisode = true) },
            retry = { error("No prompt at a confirmed finale") }) { error("No extra playback") })
    }

    @Test fun cancelledRetryAndChangedSourceNeverLaunchTheNextEpisode() = runBlocking {
        var currentSource = true
        val cached = PlaybackNeighbors(nextEpisode = next)
        assertNull(prepareNextEpisode(spec, cached, { true }, lookup = { error("cancelled") },
            retry = { false }) { throw java.io.IOException("unavailable") })
        assertNull(prepareNextEpisode(spec, cached, { currentSource }, lookup = { error("cached") },
            retry = { error("stale") }) { currentSource = false; spec })
        val cancelled = runCatching {
            prepareNextEpisode(spec, cached, { true }, lookup = { error("cached") },
                retry = { error("No prompt after cancellation") }) { throw kotlinx.coroutines.CancellationException() }
        }
        assertTrue(cancelled.exceptionOrNull() is kotlinx.coroutines.CancellationException)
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
