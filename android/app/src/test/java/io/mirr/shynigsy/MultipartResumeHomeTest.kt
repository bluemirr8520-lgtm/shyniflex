package io.mirr.shynigsy

import io.mirr.shynigsy.data.Library
import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.MediaWatchState
import io.mirr.shynigsy.ui.continueEpisodeCaption
import org.junit.Assert.*
import org.junit.Test

class MultipartResumeHomeTest {
    private val publicMovie = MediaItem(1, 10, "Local movie", "movie", viewItemId = 20,
        resumeMs = 4_000, durationMs = 10_000, playbackPartId = 101, localResumeOnly = true)
    private val privateMovie = MediaItem(2, 11, "Private movie", "movie", viewItemId = 21,
        isSpoiler = true, resumeMs = 2_000, durationMs = 10_000, playbackPartId = 102, localResumeOnly = true)
    private val libraries = listOf(Library(10, "Movies", "movie"), Library(11, "Private", "movie", true))
    private val local = MultipartResumeHomeSnapshot("account-a", 7, listOf(publicMovie, privateMovie))

    @Test fun serverCardWinsForTheSameMovieView() {
        val server = publicMovie.copy(id = 99, title = "Server movie", localResumeOnly = false)
        val merged = mergeMultipartResumeHome(listOf(server), local, "account-a", libraries, true, 7)
        assertEquals(listOf(privateMovie, server), merged)
    }

    @Test fun verifiedExactMovieOverlaysOnlyLocalProgressAndLabel() {
        val server = publicMovie.copy(title = "Server title", poster = "server-poster", backdrop = "server-art",
            resumeMs = 1_000, durationMs = 20_000, playbackPartId = 100,
            displaySubtitle = "Server subtitle", localResumeOnly = false)
        val merged = mergeMultipartResumeHome(listOf(server), local, "account-a", libraries, false, 7)
        val card = merged.single()
        assertEquals("Server title", card.title)
        assertEquals("server-poster", card.poster)
        assertEquals("server-art", card.backdrop)
        assertEquals(4_000L, card.resumeMs)
        assertEquals(10_000L, card.durationMs)
        assertEquals(101, card.playbackPartId)
        assertTrue(card.localResumeOnly)
        assertEquals("이 기기에서 이어보기", continueEpisodeCaption(card))
        val base = AppState(loggedIn = true, libraries = libraries.filterNot { it.isSpoiler }, continueItems = listOf(server))
        assertEquals(listOf(server), homeSnapshotForPersistence(base, emptySet(), 100).continueItems)
    }

    @Test fun serverCardWithoutAValidViewSuppressesExactItemButNeverOverlaysIt() {
        val server = publicMovie.copy(viewItemId = null, title = "Server title", poster = "server-poster",
            resumeMs = 1_000, durationMs = 20_000, playbackPartId = 100, localResumeOnly = false)
        assertEquals(listOf(server), mergeMultipartResumeHome(listOf(server), local, "account-a", libraries, false, 7))
        val invalidView = server.copy(viewItemId = 0)
        assertEquals(listOf(invalidView), mergeMultipartResumeHome(listOf(invalidView), local, "account-a", libraries, false, 7))
        val differentItem = server.copy(id = 99)
        assertEquals(listOf(publicMovie, differentItem),
            mergeMultipartResumeHome(listOf(differentItem), local, "account-a", libraries, false, 7))
    }

    @Test fun completedExplicitAndAmbiguousServerCardsAreNotOverlaid() {
        val server = publicMovie.copy(localResumeOnly = false, resumeMs = 1_000, playbackPartId = 100)
        val completed = server.copy(watched = true, watchState = MediaWatchState.WATCHED)
        val watchedState = server.copy(watchState = MediaWatchState.WATCHED)
        val explicit = server.copy(navigationPartId = 100)
        assertEquals(listOf(completed), mergeMultipartResumeHome(listOf(completed), local, "account-a", libraries, false, 7))
        assertEquals(listOf(watchedState), mergeMultipartResumeHome(listOf(watchedState), local, "account-a", libraries, false, 7))
        assertEquals(listOf(explicit), mergeMultipartResumeHome(listOf(explicit), local, "account-a", libraries, false, 7))
        val duplicate = local.copy(cards = listOf(publicMovie, publicMovie.copy(resumeMs = 5_000)))
        assertEquals(listOf(server), mergeMultipartResumeHome(listOf(server), duplicate, "account-a", libraries, false, 7))
    }

    @Test fun accountAndPrivateGrantFenceLocalCards() {
        assertTrue(mergeMultipartResumeHome(emptyList(), local, "account-b", libraries, true, 7).isEmpty())
        assertEquals(listOf(publicMovie), mergeMultipartResumeHome(emptyList(), local, "account-a", libraries, false, 7))
        assertEquals(listOf(publicMovie), mergeMultipartResumeHome(emptyList(), local, "account-a", libraries, true, 8))
        assertEquals(listOf(publicMovie, privateMovie), mergeMultipartResumeHome(emptyList(), local, "account-a", libraries, true, 7))
    }

    @Test fun inaccessibleAmbiguousAndUnverifiedViewsCannotAppear() {
        assertEquals(listOf(privateMovie), mergeMultipartResumeHome(emptyList(), local, "account-a", libraries, true, 7, setOf(10)))
        assertEquals(listOf(privateMovie), mergeMultipartResumeHome(emptyList(), local, "account-a", libraries.drop(1), true, 7))
        val ambiguous = libraries + Library(10, "Conflicting private View", "movie", true)
        assertEquals(listOf(privateMovie), mergeMultipartResumeHome(emptyList(), local, "account-a", ambiguous, true, 7))
        val unverified = local.copy(cards = listOf(publicMovie.copy(localResumeOnly = false), publicMovie.copy(watched = true)))
        assertTrue(mergeMultipartResumeHome(emptyList(), unverified, "account-a", libraries, true, 7).isEmpty())
        val badPart = local.copy(cards = listOf(publicMovie.copy(playbackPartId = null)))
        assertTrue(mergeMultipartResumeHome(emptyList(), badPart, "account-a", libraries, true, 7).isEmpty())
    }

    @Test fun localCardsAreLabeledAndRemainOutsideTheServerSnapshot() {
        val server = MediaItem(9, 10, "Server movie", "movie", viewItemId = 29)
        val base = AppState(loggedIn = true, libraries = libraries.filterNot { it.isSpoiler }, continueItems = listOf(server))
        val visible = mergeMultipartResumeHome(base.continueItems, local, "account-a", base.libraries, false, 7)
        assertEquals(listOf(publicMovie, server), visible)
        assertEquals("이 기기에서 이어보기", continueEpisodeCaption(publicMovie))
        val persisted = homeSnapshotForPersistence(base, emptySet(), 100)
        assertEquals(listOf(server), persisted.continueItems)
    }
}
