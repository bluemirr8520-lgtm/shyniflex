package io.mirr.shynigsy.data

import io.mirr.shynigsy.player.EpisodeStep
import io.mirr.shynigsy.player.episodeFailure
import io.mirr.shynigsy.player.prepareContinuousEpisode
import io.mirr.shynigsy.player.prepareNextEpisode
import io.mirr.shynigsy.player.continuousPlaybackTarget
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class PlaybackNeighborsTest {
    private lateinit var server: MockWebServer
    private lateinit var client: ShyniClient
    private val responses = mutableMapOf<String, String>()
    private val statuses = mutableMapOf<String, Int>()
    @Before fun setup() {
        SpoilerAccessRegistry.clearAll()
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl!!.encodedPath
                    return responses[path]?.let { MockResponse().setResponseCode(statuses[path] ?: 200).setBody(it) }
                        ?: MockResponse().setResponseCode(404).setBody("{}")
                }
            }
            start()
        }
        client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
    }
    @After fun close() { SpoilerAccessRegistry.clearAll(); server.shutdown() }
    private fun spec(item: MediaItem, query: String = "") = PlaybackSpec("작품", "source", itemId = item.id,
        libraryId = item.libraryId, partId = 90, sourceItem = item, navigationQuery = query, viewItemId = item.viewItemId)
    private fun info(id: Int, part: Int, path: String) = """{"item":{"id":$id,"view_item_id":601},"parts":[{"id":$part,"metadata_item_id":$id,"file_path":"$path"}]}"""
    private fun episode(season: Int? = 1, number: Int? = 1, privateItem: Boolean = false) = MediaItem(
        23, 9, "합성 현재 회차", "episode", showId = 5, seasonNumber = season, episodeNumber = number,
        viewItemId = 601, isSpoiler = privateItem)
    private fun splitEpisodeInfo() = """{"item":{"id":23},"parts":[
        {"id":89,"metadata_item_id":23,"part_index":1,"file_path":"/fixture/series/episode-a.mp4"},
        {"id":90,"metadata_item_id":23,"part_index":2,"file_path":"/fixture/series/episode-b.mp4"},
        {"id":91,"metadata_item_id":23,"part_index":3,"file_path":"/fixture/series/episode-c.mp4"}]}"""

    @Test fun threeSingleFileEpisodesPrepareConsecutivelyAndStopAtTheFinale() = runBlocking {
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2},
            {"id":25,"view_item_id":603,"season_number":1,"episode_number":3}]"""
        for (offset in 0..2) {
            val id = 23 + offset
            val part = 90 + offset
            val view = 601 + offset
            val info = """{"item":{"id":$id,"view_item_id":$view,"library_view_id":9,"show_id":5},
                "parts":[{"id":$part,"metadata_item_id":$id,"height":1080}]}"""
            responses["/libraries/9/media_info/$part"] = info
            responses["/libraries/9/media_info/item/$id"] = info
            responses["/stream-ticket/$part"] = """{"ticket":"test-$part"}"""
        }
        responses["/playback/progress"] = """{"items":[]}"""
        suspend fun advance(previous: PlaybackSpec) = prepareNextEpisode(previous, null, { true },
            lookup = { client.continuousPlaybackNeighbors(previous, decodedHeight = 1080) },
            retry = { throw it }) { target ->
            client.prepareContinuousEpisode(target, previous, { PlaybackNetwork.WIFI }) {}
        }
        var previous = spec(episode())
        for (offset in 1..2) {
            responses["/playback/decision"] = """{"decision":"direct_play","library_view_id":9,
                "view_item_id":${601 + offset},"selected":{"part_id":${90 + offset},"duration_ms":120000}}"""
            previous = requireNotNull(advance(previous))
            assertEquals(23 + offset, previous.itemId)
            assertEquals(90 + offset, previous.partId)
            assertEquals(601 + offset, previous.viewItemId)
            assertEquals(1 + offset, previous.sourceItem?.episodeNumber)
            assertEquals(0L, previous.resumeMs)
        }
        assertNull(advance(previous))
        val paths = List(server.requestCount) { server.takeRequest().requestUrl!!.encodedPath }
        assertEquals(2, paths.count { it == "/playback/decision" })
    }

    @Test fun nextEpisodeTicketRefusalRemainsAPreparationError() = runBlocking {
        val current = spec(episode())
        val next = episode(number = 2).copy(id = 24, navigationPartId = 91, playbackPartId = 91)
        responses["/playback/decision"] = """{"decision":"direct_play","library_view_id":9,
            "view_item_id":601,"selected":{"part_id":91,"duration_ms":120000}}"""
        responses["/stream-ticket/91"] = """{"detail":"sensitive test body"}"""
        statuses["/stream-ticket/91"] = 403
        responses["/playback/progress"] = """{"items":[]}"""
        var reason: String? = null
        val prepared = prepareNextEpisode(current, PlaybackNeighbors(nextEpisode = next), { true },
            lookup = { error("Unexpected lookup") },
            retry = { reason = episodeFailure(EpisodeStep.PREPARE, it).code; false }) {
            client.prepareContinuousEpisode(it, current, { PlaybackNetwork.WIFI }) {}
        }
        assertNull(prepared)
        assertEquals("TICKET_HTTP_403", reason)
        assertEquals(1, List(server.requestCount) { server.takeRequest().requestUrl!!.encodedPath }
            .count { it == "/stream-ticket/91" })
    }

    @Test fun diagnosticsNeverExposeResponseContent() {
        val code = episodeFailure(EpisodeStep.PREPARE,
            ApiException("재생 준비 · 재생 티켓 발급: https://fixture.invalid/?token=PRIVATE", 403))
        assertEquals("TICKET_HTTP_403", code.code)
        assertFalse(code.display.contains("PRIVATE"))
        val error = java.io.IOException("token=PRIVATE", java.net.SocketTimeoutException())
        assertEquals("TIMEOUT", episodeFailure(
            EpisodeStep.LOOKUP, error).code)
        val noFrame = episodeFailure(EpisodeStep.START, null)
        assertEquals("NO_FRAME", noFrame.code)
    }

    @Test fun autoplayAcceptsBoundMetadataIdAliasOnEpisodeHeaders() = runBlocking {
        responses["/libraries/9/media_info/90"] = """{"item":{"metadata_item_id":23,"view_item_id":601},
            "parts":[{"id":90}]}"""
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"metadata_item_id":24,"view_item_id":602},
            "parts":[{"id":91}]}"""
        val current = spec(episode())
        val target = continuousPlaybackTarget(true, current, client.continuousPlaybackNeighbors(current))
        assertEquals(24, target?.id)
        assertEquals(602, target?.viewItemId)
        assertEquals(91, target?.navigationPartId)
    }

    @Test fun autoplayRejectsMissingConflictingAndMalformedEpisodeHeaders() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2}]"""
        for (header in listOf("null", "{}", """{"id":24,"metadata_item_id":25}""",
                """{"metadata_item_id":24.5}""", """{"id":24.5,"metadata_item_id":24}""",
                """{"metadata_item_id":24,"view_item_id":601}""")) {
            client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            responses["/libraries/9/media_info/item/24"] = """{"item":$header,
                "parts":[{"id":91,"metadata_item_id":24}]}"""
            assertNull(header, client.continuousPlaybackNeighbors(spec(episode())).nextEpisode)
        }
    }

    @Test fun authenticatedAlternatePhysicalVersionCanFindTheNextEpisode() = runBlocking {
        // The card identifies representative 23, but the selected source belongs to 47.
        responses["/libraries/9/media_info/90"] = """{"item":{"id":23,"library_view_id":9,"view_item_id":601},
            "parts":[{"id":90,"metadata_item_id":47,"file_path":"/fixture/current.mp4"}]}"""
        responses["/playback/versions"] = """{"options":[{"part_id":90,"metadata_item_id":47}],
            "source_info":{"part_id":90,"metadata_item_id":47}}"""
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24,"view_item_id":602},
            "parts":[{"id":91,"metadata_item_id":24}]}"""
        val current = spec(episode())
        val target = continuousPlaybackTarget(true, current, client.continuousPlaybackNeighbors(current))
        assertEquals(24, target?.id)
        assertEquals(602, target?.viewItemId)
        server.takeRequest() // media-info for the selected physical part
        val versionRequest = server.takeRequest()
        assertEquals("/playback/versions", versionRequest.path)
        val body = org.json.JSONObject(versionRequest.body.readUtf8())
        assertEquals(23, body.getInt("metadata_item_id"))
        assertEquals(9, body.getInt("library_view_id"))
        assertEquals(601, body.getInt("view_item_id"))
    }

    @Test fun privateAlternateVersionUsesTheCapturedGrantForEveryLookup() = runBlocking {
        responses["/spoiler/client/unlock"] = """{"token":"spc_fixture-grant","expires_in":1800}"""
        client.unlockSpoiler("1234")
        responses["/libraries/9/media_info/90"] = """{"item":{"id":23,"library_view_id":9,"view_item_id":601},
            "parts":[{"id":90,"metadata_item_id":47}]}"""
        responses["/playback/versions"] = """{"options":[{"part_id":90,"metadata_item_id":47}]}"""
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24,"view_item_id":602},
            "parts":[{"id":91,"metadata_item_id":24}]}"""
        val target = client.continuousPlaybackNeighbors(spec(episode(privateItem = true))).nextEpisode
        assertEquals(24, target?.id)
        server.takeRequest() // unlock
        repeat(4) { assertEquals("spc_fixture-grant", server.takeRequest().getHeader("X-Shyni-Spoiler")) }
    }

    @Test fun alternateVersionUsesTheUniqueCatalogAnchorWhenCardOmitsNumbers() = runBlocking {
        responses["/libraries/9/media_info/90"] = """{"item":{"id":47,"library_view_id":9,"view_item_id":601,
            "show_id":5,"season_number":1,"episode_number":1},"parts":[{"id":90,"metadata_item_id":47}]}"""
        responses["/playback/versions"] = """{"options":[{"part_id":90,"metadata_item_id":47,
            "season_number":1,"episode_number":1}]}"""
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24,"view_item_id":602},
            "parts":[{"id":91,"metadata_item_id":24}]}"""
        val current = spec(episode(season = null, number = null, privateItem = false))
        assertEquals(24, continuousPlaybackTarget(true, current, client.continuousPlaybackNeighbors(current))?.id)

        // An explicit variant number must still agree with the unique catalog anchor.
        client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
        responses["/playback/versions"] = """{"options":[{"part_id":90,"metadata_item_id":47,
            "season_number":1,"episode_number":2}]}"""
        assertNull(client.continuousPlaybackNeighbors(current).nextEpisode)
    }

    @Test fun verifiedAlternatePhysicalIdCanAnchorItsRepresentativeEpisode() = runBlocking {
        responses["/libraries/9/media_info/90"] = """{"item":{"id":47,"library_view_id":9,"view_item_id":601},
            "parts":[{"id":90,"metadata_item_id":47}]}"""
        responses["/playback/versions"] = """{"options":[{"part_id":90,"metadata_item_id":47}]}"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24,"view_item_id":602},
            "parts":[{"id":91,"metadata_item_id":24}]}"""
        val physical = """{"id":47,"view_item_id":601,"season_number":1,"episode_number":1}"""
        val representative = """{"id":23,"view_item_id":601,"season_number":1,"episode_number":1}"""
        val next = """{"id":24,"view_item_id":602,"season_number":1,"episode_number":2}"""
        val current = spec(episode())
        for (catalog in listOf("[$physical,$next]", "[$representative,$physical,$next]")) {
            client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            responses["/libraries/9/shows/5/episodes"] = catalog
            val neighbors = client.continuousPlaybackNeighbors(current)
            assertEquals(23, neighbors.currentEpisode?.id)
            assertEquals(24, continuousPlaybackTarget(true, current, neighbors)?.id)
        }
        val conflicting = listOf(
            """{"id":47,"view_item_id":999,"season_number":1,"episode_number":1}""",
            """{"id":47,"view_item_id":601,"season_number":1,"episode_number":3}""",
            """{"id":47,"view_item_id":601,"season_number":1,"episode_number":1,"show_id":6}"""
        )
        for (row in conflicting) {
            client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            responses["/libraries/9/shows/5/episodes"] = "[$representative,$row,$next]"
            assertNull(client.continuousPlaybackNeighbors(current).nextEpisode)
        }
        client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
        responses["/libraries/9/shows/5/episodes"] = "[$representative,$physical,$physical,$next]"
        assertNull(client.continuousPlaybackNeighbors(current).nextEpisode)
    }

    @Test fun alternateVersionFailsClosedForUnverifiedOrConflictingMappings() = runBlocking {
        responses["/libraries/9/media_info/90"] = """{"item":{"id":23,"library_view_id":9,"view_item_id":601},
            "parts":[{"id":90,"metadata_item_id":47}]}"""
        val invalid = listOf(
            """{"options":[]}""",
            """{"options":[{"part_id":90}]}""",
            """{"options":[{"part_id":90,"metadata_item_id":47},{"part_id":90,"metadata_item_id":48}]}""",
            """{"library_view_id":10,"view_item_id":601,"options":[{"part_id":90,"metadata_item_id":47}]}""",
            """{"library_view_id":9,"view_item_id":999,"options":[{"part_id":90,"metadata_item_id":47}]}""",
            """{"options":[{"part_id":90,"metadata_item_id":47,"season_number":2}]}""",
            """{"options":[{"part_id":90,"metadata_item_id":47,"spoiler_enabled":true}]}""",
            """{"options":[{"part_id":90,"metadata_item_id":47.5}]}"""
        )
        for (response in invalid) {
            client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            responses["/playback/versions"] = response
            assertNull(client.continuousPlaybackNeighbors(spec(episode())).nextEpisode)
        }
    }

    @Test fun alternateVersionNeverFallsBackAfterAuthorizationDenial() = runBlocking {
        responses["/libraries/9/media_info/90"] = """{"item":{"id":23},"parts":[{"id":90,"metadata_item_id":47}]}"""
        responses["/playback/versions"] = "{}"
        for (status in listOf(401, 403)) {
            client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            statuses["/playback/versions"] = status
            val failure = runCatching { client.continuousPlaybackNeighbors(spec(episode())) }.exceptionOrNull()
            assertTrue(failure is ApiException)
            assertEquals(status, (failure as ApiException).status)
        }
    }

    @Test fun alternateVersionCannotPublishAfterAccountChangesDuringVerification() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                "/libraries/9/media_info/90" -> MockResponse().setBody("""{"item":{"id":23},"parts":[{"id":90,"metadata_item_id":47}]}""")
                "/playback/versions" -> {
                    entered.countDown(); check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    MockResponse().setBody("""{"options":[{"part_id":90,"metadata_item_id":47}]}""")
                }
                else -> MockResponse().setResponseCode(404).setBody("{}")
            }
        }
        val pending = async(Dispatchers.Default) { runCatching { client.continuousPlaybackNeighbors(spec(episode())) }.exceptionOrNull() }
        try {
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            client.token = "other-account"
            release.countDown()
            val failure = pending.await()
            assertTrue(failure is ApiException)
            assertEquals(401, (failure as ApiException).status)
            assertEquals(2, server.requestCount)
        } finally { release.countDown() }
    }

    @Test fun alternateVersionCannotPublishAfterPrivateGrantIsRevoked() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                "/spoiler/client/unlock" -> MockResponse().setBody("""{"token":"spc_fixture-grant","expires_in":1800}""")
                "/libraries/9/media_info/90" -> MockResponse().setBody("""{"item":{"id":23},"parts":[{"id":90,"metadata_item_id":47}]}""")
                "/playback/versions" -> {
                    entered.countDown(); check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    MockResponse().setBody("""{"options":[{"part_id":90,"metadata_item_id":47}]}""")
                }
                else -> MockResponse().setResponseCode(404).setBody("{}")
            }
        }
        client.unlockSpoiler("1234")
        val pending = async(Dispatchers.Default) { runCatching { client.continuousPlaybackNeighbors(spec(episode(privateItem = true))) }.exceptionOrNull() }
        try {
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            SpoilerAccessRegistry.clearAll()
            release.countDown()
            val failure = pending.await()
            assertTrue(failure is ApiException)
            assertEquals(403, (failure as ApiException).status)
            assertEquals(3, server.requestCount)
        } finally { release.countDown(); SpoilerAccessRegistry.clearAll() }
    }

    @Test fun onlyVerifiedSameFolderFilesBecomePinnedNeighbors() = runBlocking {
        responses["/libraries/8/media_info/90"] = info(23, 90, "/media/pack/02.mp4")
        responses["/libraries/8/movies"] = """[{"id":21,"view_item_id":499},{"id":22,"view_item_id":500},{"id":23,"view_item_id":501},{"id":24,"view_item_id":502}]"""
        responses["/libraries/8/media_info/item/21"] = info(21, 87, "/media/pack/01.mp4")
        responses["/libraries/8/media_info/item/22"] = info(22, 88, "/media/different/01.mp4")
        responses["/libraries/8/media_info/item/24"] = info(24, 91, "/media/pack/03.mp4")
        val adjacent = client.playbackNeighbors(spec(MediaItem(23, 8, "현재", "movie", viewItemId = 501)))
        assertEquals(21, adjacent.previous!!.id)
        assertEquals(87, adjacent.previous!!.navigationPartId)
        assertEquals(24, adjacent.next!!.id)
        assertEquals(91, adjacent.next!!.navigationPartId)
        assertNotNull(adjacent.previous!!.folderKey)
        assertEquals(adjacent.previous!!.folderKey, adjacent.next!!.folderKey)
        assertFalse(adjacent.next!!.toJson().contains("/media/pack"))
    }

    @Test fun verifiedEpisodeAdvancesAcrossSeasonsWithoutExposingEitherFilePath() = runBlocking {
        responses["/libraries/9/media_info/90"] = """{"item":{"id":23},"parts":[{"id":90,"metadata_item_id":23}]}"""
        responses["/libraries/9/shows/5/episodes"] = """[{"id":23,"season_number":1,"episode_number":2},{"id":24,"view_item_id":601,"season_number":2,"episode_number":1}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24,"view_item_id":601},"parts":[{"id":91,"metadata_item_id":24}]}"""
        val current = MediaItem(23, 9, "같은 제목", "episode", showId = 5, seasonNumber = 1, episodeNumber = 2, viewItemId = 601)
        val adjacent = client.playbackNeighbors(spec(current))
        assertNull(adjacent.previous)
        assertNull(adjacent.next)
        val target = continuousPlaybackTarget(true, spec(current), adjacent)
        assertEquals(24, target?.id)
        assertEquals(91, target?.navigationPartId)
        assertNull(target?.folderKey)
        assertEquals(3, server.requestCount)
    }

    @Test fun nextEpisodeMayHaveItsOwnExplicitView() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24,"view_item_id":602},
            "parts":[{"id":91,"metadata_item_id":24}]}"""
        val current = spec(episode())
        val neighbors = client.continuousPlaybackNeighbors(current)
        assertEquals(602, continuousPlaybackTarget(true, current, neighbors)?.viewItemId)
        assertTrue(neighbors.verifiedEpisodeViews)
        server.takeRequest(); server.takeRequest()
        assertEquals("602", server.takeRequest().requestUrl!!.queryParameter("view_item_id"))
    }

    @Test fun missingCurrentShowUsesOnlyPlaybackBoundMediaInfo() = runBlocking {
        responses["/libraries/9/media_info/90"] = """{"item":{"id":23,"library_view_id":9,
            "view_item_id":601,"show_id":5},"parts":[{"id":90,"metadata_item_id":23}]}"""
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24,"view_item_id":602},
            "parts":[{"id":91,"metadata_item_id":24}]}"""
        val current = spec(episode().copy(showId = null))
        val neighbors = client.continuousPlaybackNeighbors(current)
        assertEquals(602, continuousPlaybackTarget(true, current, neighbors)?.viewItemId)

        client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
        responses["/libraries/9/media_info/90"] = """{"item":{"id":23,"library_view_id":9,
            "view_item_id":999,"show_id":5},"parts":[{"id":90,"metadata_item_id":23}]}"""
        assertNull(client.continuousPlaybackNeighbors(current).nextEpisode)
    }

    @Test fun malformedEpisodeIdentityOrOrderCannotBeCoercedIntoANextEpisode() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/current.mp4")
        val invalid = listOf(
            """{"id":24.5,"view_item_id":602,"season_number":1,"episode_number":2}""",
            """{"id":24,"view_item_id":602.5,"season_number":1,"episode_number":2}""",
            """{"id":24,"view_item_id":602,"season_number":1,"episode_number":2.5}"""
        )
        for (row in invalid) {
            client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            responses["/libraries/9/shows/5/episodes"] = """[
                {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},$row]"""
            assertNull(client.continuousPlaybackNeighbors(spec(episode())).nextEpisode)
        }
    }

    @Test fun sharedViewFallbackRequiresExplicitMediaInfoBinding() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"season_number":1,"episode_number":2}]"""
        // The seasons endpoint is unavailable, as it is on some older servers.
        responses["/libraries/9/media_info/item/24"] = info(24, 91, "/fixture/next.mp4")
        assertEquals(601, client.continuousPlaybackNeighbors(spec(episode())).nextEpisode?.viewItemId)

        client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24},"parts":[{"id":91,"metadata_item_id":24}]}"""
        assertNull(client.continuousPlaybackNeighbors(spec(episode())).nextEpisode)
    }

    @Test fun missingCandidateViewIsRecoveredFromItsAuthorizedSeason() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24,"view_item_id":602},
            "parts":[{"id":91,"metadata_item_id":24}]}"""
        responses["/libraries/9/shows/5/seasons"] = """[{"id":7,"season_number":1,"show_id":5}]"""
        responses["/libraries/9/shows/5/seasons/7/episodes"] = """[{"id":24,"view_item_id":602,"season_number":1,"episode_number":2}]"""
        val current = spec(episode())
        val neighbors = client.continuousPlaybackNeighbors(current)
        assertEquals(602, continuousPlaybackTarget(true, current, neighbors)?.viewItemId)
        assertEquals(5, server.requestCount)
    }

    @Test fun unboundOrAmbiguousCandidateViewNeverBecomesAPlayableNeighbor() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24},"parts":[{"id":91,"metadata_item_id":24}]}"""
        responses["/libraries/9/shows/5/seasons"] = """[{"id":7,"season_number":1,"show_id":5}]"""
        responses["/libraries/9/shows/5/seasons/7/episodes"] = """[
            {"id":24,"view_item_id":602},{"id":24,"view_item_id":603}]"""
        assertNull(client.continuousPlaybackNeighbors(spec(episode())).nextEpisode)
    }

    @Test fun conflictingSeasonNumbersAndDuplicateCandidateViewsAreRejected() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/current.mp4")
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24,"view_item_id":602},
            "parts":[{"id":91,"metadata_item_id":24}]}"""
        responses["/libraries/9/shows/5/seasons"] = """[{"id":7,"season_number":1,"show_id":5}]"""
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/shows/5/seasons/7/episodes"] = """[
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":3}]"""
        assertNull(client.continuousPlaybackNeighbors(spec(episode())).nextEpisode)

        client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2},
            {"id":24,"view_item_id":603,"season_number":1,"episode_number":2},
            {"id":25,"view_item_id":604,"season_number":1,"episode_number":3}]"""
        assertNull(client.continuousPlaybackNeighbors(spec(episode())).nextEpisode)

        client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2},
            {"id":26,"view_item_id":603,"season_number":1,"episode_number":2},
            {"id":25,"view_item_id":604,"season_number":1,"episode_number":3}]"""
        assertNull(client.continuousPlaybackNeighbors(spec(episode())).nextEpisode)
    }

    @Test fun bothCachedAndEofLookupsPreferTheActiveSourceResolutionOverTheFirstPart() = runBlocking {
        responses["/libraries/9/media_info/90"] = """{"item":{"id":23},"parts":[
            {"id":89,"resolution":"720p"},{"id":90,"width":3840,"height":2160}]}"""
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":601,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24},"parts":[
            {"id":91,"resolution":"1280x720"},{"id":92,"resolution_label":"UHD"}]}"""
        val current = spec(episode().copy(resolutionLabel = "720p"))
        for (neighbors in listOf(client.playbackNeighbors(current, decodedHeight = 1080),
            client.continuousPlaybackNeighbors(current, decodedHeight = 1080))) {
            val next = continuousPlaybackTarget(true, current, neighbors)
            assertEquals(92, next?.navigationPartId)
            assertEquals(92, next?.playbackPartId)
            assertEquals("4K", next?.resolutionLabel)
            assertFalse(neighbors.finalEpisode)
        }
    }

    @Test fun nearestResolutionUsesOnlyKnownPartsAndIgnoresTranscodedFrameSize() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":601,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24},"parts":[{"id":91},{"id":92},{"id":93}]}"""
        responses["/playback/versions"] = """{"options":[
            {"part_id":99,"metadata_item_id":24,"resolution_label":"1080p"},
            {"part_id":91,"metadata_item_id":24,"resolution_label":"480p"},
            {"part_id":92,"metadata_item_id":24,"resolution":"720"},
            {"part_id":93,"metadata_item_id":24,"resolution":"2160p"}]}"""
        val current = spec(episode().copy(resolutionLabel = "4K"))
        assertEquals(92, client.continuousPlaybackNeighbors(current, decodedHeight = 1080).nextEpisode?.navigationPartId)
        assertEquals(92, client.continuousPlaybackNeighbors(current, decodedHeight = 1440).nextEpisode?.navigationPartId)
        assertEquals(93, client.continuousPlaybackNeighbors(current.copy(conversionHeight = 480),
            decodedHeight = 480).nextEpisode?.navigationPartId)
    }

    @Test fun versionPoolMatchesSourceAcrossMergedEpisodesAndMissingViewHints() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"season_number":1,"episode_number":1},
            {"id":24,"season_number":1,"episode_number":2},
            {"id":26,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/26"] = info(26, 92, "/next.mp4")
        val options = """{"options":[{"part_id":91,"metadata_item_id":24,"resolution_label":"4K"},
            {"part_id":92,"metadata_item_id":26,"resolution":"1920×1080"}],
            "source_info":{"part_id":91,"metadata_item_id":24}}"""
        val current = spec(episode())
        responses["/playback/versions"] = options
        assertNull(client.continuousPlaybackNeighbors(current, decodedHeight = 1080).nextEpisode)
        responses["/playback/versions"] = options.replaceFirst("{", """{"view_item_id":601,""")
        val next = continuousPlaybackTarget(true, current, client.continuousPlaybackNeighbors(current, decodedHeight = 1080))
        assertEquals(26, next?.id)
        assertEquals(92, next?.navigationPartId)
        assertEquals(601, next?.viewItemId)
    }

    @Test fun mergedEpisodeResolvesAnAlternatePartAndAdvancesAgainFromItsRepresentative() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":601,"season_number":1,"episode_number":2},
            {"id":25,"view_item_id":601,"season_number":1,"episode_number":3}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24,"view_item_id":601},"parts":[
            {"id":91,"metadata_item_id":24,"resolution":"720p"},
            {"id":92,"metadata_item_id":48,"resolution":"1080p"}]}"""
        val current = spec(episode())
        responses["/playback/versions"] = """{"options":[{"part_id":92,"metadata_item_id":999}]}"""
        assertEquals(91, client.continuousPlaybackNeighbors(current, decodedHeight = 1080).nextEpisode?.navigationPartId)
        responses["/playback/versions"] = """{"options":[{"part_id":92,"metadata_item_id":48}]}"""
        val second = requireNotNull(continuousPlaybackTarget(true, current,
            client.continuousPlaybackNeighbors(current, decodedHeight = 1080)))
        assertEquals(24, second.id)
        assertEquals(92, second.navigationPartId)
        responses["/libraries/9/media_info/92"] = info(48, 92, "/second.mp4")
        responses["/libraries/9/media_info/item/25"] = info(25, 93, "/third.mp4")
        val following = spec(second).copy(partId = 92)
        assertEquals(93, continuousPlaybackTarget(true, following,
            client.continuousPlaybackNeighbors(following))?.navigationPartId)
    }

    @Test fun physicalOwnerOnHeaderStillNeedsTheExactVersionBinding() = runBlocking {
        responses["/libraries/9/media_info/90"] = """{"item":{"id":47,"view_item_id":601},"parts":[{"id":90}]}"""
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":601,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = info(24, 91, "/next.mp4")
        responses["/playback/versions"] = """{"options":[{"part_id":90,"metadata_item_id":48}]}"""
        assertNull(client.continuousPlaybackNeighbors(spec(episode())).nextEpisode)
        responses["/playback/versions"] = """{"options":[{"part_id":90,"metadata_item_id":47}]}"""
        assertEquals(24, client.continuousPlaybackNeighbors(spec(episode())).nextEpisode?.id)
    }

    @Test fun onlyACompleteVerifiedCatalogCanReportTheFinalEpisode() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/current.mp4")
        val last = """{"id":23,"season_number":1,"episode_number":1}"""
        val path = "/libraries/9/shows/5/episodes"
        for (catalog in listOf("[]", "[$last,null]", """{"total":2,"episodes":[$last]}""", """{"has_more":true,"episodes":[$last]}""",
            """[$last,{"id":24,"season_number":1}]""", """[$last,{"id":24,"season_number":1,"episode_number":2}]""")) {
            responses[path] = catalog
            assertFalse(catalog, client.continuousPlaybackNeighbors(spec(episode())).finalEpisode)
        }
        responses[path] = """{"total":1,"episodes":[$last]}"""
        assertTrue(client.continuousPlaybackNeighbors(spec(episode())).finalEpisode)
    }

    @Test fun nextEpisodeVersionsNeedAnAuthenticatedSharedVersionPool() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2},
            {"id":26,"view_item_id":602,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/26"] = """{"item":{"id":26,"view_item_id":602},
            "parts":[{"id":89,"metadata_item_id":26,"part_index":0},{"id":92,"metadata_item_id":26,"part_index":1}]}"""
        responses["/playback/versions"] = """{"library_view_id":9,"view_item_id":602,
            "options":[{"part_id":91,"metadata_item_id":24},{"part_id":92,"metadata_item_id":26}],
            "source_info":{"part_id":92,"metadata_item_id":26}}"""
        val current = spec(episode())
        val next = continuousPlaybackTarget(true, current, client.continuousPlaybackNeighbors(current))
        assertEquals(26, next?.id)
        assertEquals(92, next?.navigationPartId)
        assertEquals(602, next?.viewItemId)
        server.takeRequest(); server.takeRequest()
        val version = server.takeRequest()
        assertEquals("/playback/versions", version.requestUrl!!.encodedPath)
        val body = org.json.JSONObject(version.body.readUtf8())
        assertEquals(24, body.getInt("metadata_item_id"))
        assertEquals(9, body.getInt("library_view_id"))
        assertEquals(602, body.getInt("view_item_id"))
        assertEquals("Bearer account", version.getHeader("Authorization"))
        // The selected version must be the exact verified part, not a different
        // file with the same metadata ID returned earlier by media_info.
        client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
        responses["/libraries/9/media_info/item/26"] = """{"item":{"id":26,"view_item_id":602},
            "parts":[{"id":89,"metadata_item_id":26}]}"""
        assertNull(client.continuousPlaybackNeighbors(current).nextEpisode)
    }

    @Test fun ambiguousNextVersionsStayBlockedWhenEvidenceIsMissingOrConflicting() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2},
            {"id":26,"view_item_id":602,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24,"view_item_id":602},
            "parts":[{"id":91,"metadata_item_id":24}]}"""
        val bad = listOf(
            """{"options":[{"part_id":91,"metadata_item_id":24}]}""",
            """{"view_item_id":999,"options":[{"part_id":91,"metadata_item_id":24},{"part_id":92,"metadata_item_id":26}]}""",
            """{"options":[{"part_id":91,"metadata_item_id":24},{"part_id":91,"metadata_item_id":26}]}""",
            """{"options":[{"part_id":91,"metadata_item_id":24},{"part_id":92,"metadata_item_id":26,"episode_number":3}]}""",
            """{"options":[{"part_id":91,"metadata_item_id":24},{"part_id":92,"metadata_item_id":26,"index_":3}]}""",
            """{"options":[{"part_id":91,"metadata_item_id":24},{"part_id":92,"metadata_item_id":26},{"part_id":93,"metadata_item_id":27}]}""",
            """{"options":[{"part_id":91,"metadata_item_id":24},{"part_id":92,"metadata_item_id":26},null]}"""
        )
        for (response in bad) {
            client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            responses["/playback/versions"] = response
            assertNull(client.continuousPlaybackNeighbors(spec(episode())).nextEpisode)
        }
        client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
        statuses["/playback/versions"] = 403
        responses["/playback/versions"] = "{}"
        val error = runCatching { client.continuousPlaybackNeighbors(spec(episode())) }.exceptionOrNull()
        assertTrue(error is ApiException)
        assertEquals(403, (error as ApiException).status)
    }

    @Test fun nextVersionPoolWithoutSourceUsesAnOptionAndRetainsPrivateGrant() = runBlocking {
        responses["/spoiler/client/unlock"] = """{"token":"spc_fixture-grant","expires_in":1800}"""
        client.unlockSpoiler("1234")
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":602,"season_number":1,"episode_number":2},
            {"id":26,"view_item_id":602,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24,"view_item_id":602},
            "parts":[{"id":89,"metadata_item_id":24},{"id":91,"metadata_item_id":24}]}"""
        responses["/playback/versions"] = """{"options":[{"part_id":91,"metadata_item_id":24},
            {"part_id":92,"metadata_item_id":26}]}"""
        val target = client.continuousPlaybackNeighbors(spec(episode(privateItem = true))).nextEpisode
        assertEquals(24, target?.id)
        assertEquals(91, target?.navigationPartId)
        server.takeRequest() // unlock
        repeat(4) { assertEquals("spc_fixture-grant", server.takeRequest().getHeader("X-Shyni-Spoiler")) }
    }

    @Test fun matchingSeasonNumbersNeverProveASharedPhysicalFolder() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/actual-a/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[{"id":22,"season_number":1,"episode_number":1},{"id":23,"season_number":1,"episode_number":2},{"id":24,"season_number":1,"episode_number":3}]"""
        responses["/libraries/9/media_info/item/22"] = info(22, 89, "/actual-b/previous.mp4")
        responses["/libraries/9/media_info/item/24"] = info(24, 91, "/actual-c/next.mp4")
        val current = MediaItem(23, 9, "현재", "episode", showId = 5, seasonNumber = 1, episodeNumber = 2, viewItemId = 601)
        val adjacent = client.playbackNeighbors(spec(current))
        assertNull(adjacent.previous)
        assertNull(adjacent.next)
        assertEquals(91, adjacent.nextEpisode?.navigationPartId)
    }

    @Test fun eofLookupRefreshesIncompleteCachedFileDataOnRetry() = runBlocking {
        val current = spec(episode())
        responses["/libraries/9/media_info/90"] = info(23, 90, "/season/first.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"season_number":1,"episode_number":1},
            {"id":24,"view_item_id":601,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = """{"item":{"id":24},"parts":[]}"""
        assertNull(client.continuousPlaybackNeighbors(current).nextEpisode)
        responses["/libraries/9/media_info/item/24"] = info(24, 92, "/season/second.mp4")
        val recovered = client.continuousPlaybackNeighbors(current)
        assertEquals(92, continuousPlaybackTarget(true, current, recovered)?.navigationPartId)
    }

    @Test fun eofLookupOnlyRequestsTheCurrentPartSeriesAndNextEligiblePart() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/season1/finale.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":22,"season_number":1,"episode_number":1},{"id":23,"season_number":1,"episode_number":2},
            {"id":24,"view_item_id":601,"season_number":2,"episode_number":1},{"id":25,"season_number":2,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/24"] = info(24, 91, "/season2/premiere.mp4")
        val current = spec(episode(number = 2))
        val adjacent = client.continuousPlaybackNeighbors(current)
        assertNull(adjacent.previous)
        assertNull(adjacent.next)
        assertEquals(91, continuousPlaybackTarget(true, current, adjacent)?.navigationPartId)
        assertEquals(3, server.requestCount)
        assertEquals(listOf("/libraries/9/media_info/90", "/libraries/9/shows/5/episodes",
            "/libraries/9/media_info/item/24"), List(3) { server.takeRequest().requestUrl!!.encodedPath })
    }

    @Test fun nextFileMayCrossSeasonsWithinTheSameFolder() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/all-episodes/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[{"id":23,"season_number":1,"episode_number":2},{"id":24,"view_item_id":601,"season_number":2,"episode_number":1}]"""
        responses["/libraries/9/media_info/item/24"] = info(24, 91, "/all-episodes/next.mp4")
        val current = MediaItem(23, 9, "현재", "episode", showId = 5, seasonNumber = 1, episodeNumber = 2, viewItemId = 601)
        val adjacent = client.playbackNeighbors(spec(current))
        assertNull(adjacent.previous)
        assertEquals(91, adjacent.next!!.navigationPartId)
    }

    @Test fun ambiguousSelectedPartMetadataDisablesBothBeforeCatalogRequests() = runBlocking {
        responses["/libraries/8/media_info/90"] = """{"item":{"id":23},"parts":[{"id":90,"metadata_item_id":999,"file_path":"/same/file.mp4"}]}"""
        assertEquals(PlaybackNeighbors(), client.playbackNeighbors(spec(MediaItem(23, 8, "현재", "movie", viewItemId = 501))))
        assertEquals(1, server.requestCount)
    }

    @Test fun splitPartsWithinOneActualFolderNeedNoWholeLibraryScan() = runBlocking {
        responses["/libraries/8/media_info/90"] = """{"item":{"id":23},"parts":[
            {"id":89,"metadata_item_id":23,"part_index":1,"file_path":"/same/01.mp4"},
            {"id":90,"metadata_item_id":23,"part_index":2,"file_path":"/same/02.mp4"},
            {"id":91,"metadata_item_id":23,"part_index":3,"file_path":"/same/03.mp4"}]}"""
        val adjacent = client.playbackNeighbors(spec(MediaItem(23, 8, "현재", "movie", viewItemId = 501)))
        assertEquals(89, adjacent.previous!!.navigationPartId)
        assertEquals(91, adjacent.next!!.navigationPartId)
        assertNull(adjacent.nextEpisode)
        assertEquals(1, server.requestCount)
    }

    @Test fun creditsNextEpisodeExcludesOtherPartsAndVersionsOfTheCurrentEpisode() = runBlocking {
        responses["/libraries/9/media_info/90"] = splitEpisodeInfo()
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"season_number":1,"episode_number":1},
            {"id":24,"season_number":1,"episode_number":1},
            {"id":25,"view_item_id":601,"season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/25"] = info(25, 95, "/fixture/series/episode-next.mp4")
        val adjacent = client.playbackNeighbors(spec(episode().copy(showTitle = "현재 작품명")))
        assertEquals(89, adjacent.previous!!.navigationPartId)
        assertEquals(91, adjacent.next!!.navigationPartId)
        assertEquals(25, adjacent.nextEpisode!!.id)
        assertEquals(95, adjacent.nextEpisode!!.navigationPartId)
        assertEquals(95, adjacent.nextEpisode!!.playbackPartId)
        assertEquals(5, adjacent.nextEpisode!!.showId)
        assertEquals(601, adjacent.nextEpisode!!.viewItemId)
        assertEquals("현재 작품명", adjacent.nextEpisode!!.showTitle)
        val restored = PlaybackSpec.fromJson(spec(adjacent.nextEpisode!!).toJson())
        assertEquals("현재 작품명", restored.controllerTitle)
        assertEquals(25, restored.itemId)
        assertEquals(95, restored.sourceItem!!.navigationPartId)
        assertEquals(adjacent.next!!.folderKey, adjacent.nextEpisode!!.folderKey)
        assertFalse(adjacent.nextEpisode!!.toJson().contains("/fixture/series"))
        assertEquals(3, server.requestCount)
    }

    @Test fun aVerifiedGenericEpisodeNeighborIsReusedWithoutAnotherMetadataRequest() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/series/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"season_number":1,"episode_number":1},
            {"id":25,"view_item_id":601,"title":"다음 회차 제목","show_title":"명시된 작품명","season_number":1,"episode_number":2}]"""
        responses["/libraries/9/media_info/item/25"] = info(25, 95, "/fixture/series/next.mp4")
        val adjacent = client.playbackNeighbors(spec(episode().copy(showTitle = "현재 작품명")))
        assertEquals(adjacent.next, adjacent.nextEpisode)
        assertEquals(95, adjacent.nextEpisode!!.navigationPartId)
        assertEquals("명시된 작품명", adjacent.nextEpisode!!.showTitle)
        assertEquals("다음 회차 제목", adjacent.nextEpisode!!.title)
        assertEquals("명시된 작품명", spec(adjacent.nextEpisode!!).controllerTitle)
        assertEquals(3, server.requestCount)
    }

    @Test fun nextEpisodeNeedsTheSameShowViewAndExactCandidateOwnership() = runBlocking {
        for (invalid in listOf("owner", "show", "view", "private", "source-position")) {
            client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            responses.clear()
            responses["/libraries/9/media_info/90"] = splitEpisodeInfo()
            val sourceSeason = if (invalid == "source-position") 2 else 1
            val extra = when (invalid) {
                "show" -> ",\"show_id\":99"
                "view" -> ",\"view_item_id\":999"
                "private" -> ",\"spoiler_enabled\":true"
                else -> ""
            }
            responses["/libraries/9/shows/5/episodes"] = """[
                {"id":23,"season_number":$sourceSeason,"episode_number":1},
                {"id":25,"season_number":1,"episode_number":2$extra}]"""
            responses["/libraries/9/media_info/item/25"] = info(if (invalid == "owner") 99 else 25, 95, "/fixture/series/next.mp4")
            val adjacent = client.playbackNeighbors(spec(episode()))
            assertEquals(invalid, 89, adjacent.previous!!.navigationPartId)
            assertEquals(invalid, 91, adjacent.next!!.navigationPartId)
            assertNull(invalid, adjacent.nextEpisode)
        }
    }

    @Test fun unknownEpisodeNumbersCannotPromoteAnAlternatePartButZeroIsValid() = runBlocking {
        responses["/libraries/9/media_info/90"] = splitEpisodeInfo()
        for (current in listOf(episode(null, 1), episode(1, null))) {
            client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            val before = server.requestCount
            val adjacent = client.playbackNeighbors(spec(current))
            assertEquals(91, adjacent.next!!.navigationPartId)
            assertNull(adjacent.nextEpisode)
            // A missing card number now triggers a catalogue lookup. A 404 still
            // cannot turn another part of this same episode into the next episode.
            assertEquals(before + 2, server.requestCount)
        }
        client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"season_number":0,"episode_number":0},
            {"id":25,"season_number":0,"episode_number":1}]"""
        responses["/libraries/9/media_info/item/25"] = info(25, 95, "/fixture/series/next.mp4")
        assertEquals(95, client.playbackNeighbors(spec(episode(0, 0))).nextEpisode!!.navigationPartId)
    }

    @Test fun missingContinueCardNumbersAreRecoveredFromExactSeriesEpisode() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/series/current.mp4")
        responses["/libraries/9/shows/5/episodes"] = """[
            {"id":23,"season_number":1,"episode_number":6},
            {"id":25,"season_number":1,"episode_number":7}]"""
        responses["/libraries/9/media_info/item/25"] = info(25, 95, "/fixture/series/next.mp4")
        for (current in listOf(episode(null, null), episode(1, null), episode(null, 6))) {
            client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            val found = client.playbackNeighbors(spec(current))
            assertEquals(95, found.nextEpisode?.navigationPartId)
            assertEquals(23, found.currentEpisode?.id)
            assertEquals(1, found.currentEpisode?.seasonNumber)
            assertEquals(6, found.currentEpisode?.episodeNumber)
            assertEquals(601, found.currentEpisode?.viewItemId)
        }
    }

    @Test fun missingNumbersNeverUseConflictingOrAmbiguousEpisodeAnchors() = runBlocking {
        responses["/libraries/9/media_info/90"] = info(23, 90, "/fixture/series/current.mp4")
        responses["/libraries/9/media_info/item/25"] = info(25, 95, "/fixture/series/next.mp4")
        val cases = listOf(
            """{"id":23,"season_number":2,"episode_number":6}""" to episode(1, null),
            """{"id":23,"season_number":1,"episode_number":6,"show_id":99}""" to episode(null, null),
            """{"id":23,"season_number":1,"episode_number":6,"view_item_id":999}""" to episode(null, null),
            """{"id":23,"season_number":1,"episode_number":6,"library_view_id":99}""" to episode(null, null),
            """{"id":23,"season_number":1,"episode_number":6}, {"id":23,"season_number":1,"episode_number":6}""" to episode(null, null),
            """{"id":23,"season_number":1,"episode_number":6}, {"id":23,"season_number":1,"episode_number":6,"view_item_id":999}""" to episode(null, null),
        )
        for ((anchor, current) in cases) {
            client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            responses["/libraries/9/shows/5/episodes"] = """[$anchor,{"id":25,"season_number":1,"episode_number":7}]"""
            val found = client.playbackNeighbors(spec(current))
            assertNull(anchor, found.nextEpisode)
            assertNull(anchor, found.currentEpisode)
        }
    }

    @Test fun anUnavailableOptionalEpisodeCatalogueRetainsBothGenericSplitParts() = runBlocking {
        responses["/libraries/9/media_info/90"] = splitEpisodeInfo()
        // The fixture returns 404 for the optional show catalogue.
        val adjacent = client.playbackNeighbors(spec(episode()))
        assertEquals(89, adjacent.previous!!.navigationPartId)
        assertEquals(91, adjacent.next!!.navigationPartId)
        assertNull(adjacent.nextEpisode)
        assertEquals(2, server.requestCount)
    }

    @Test fun anUnverifiedNextEpisodeDoesNotSkipAhead() = runBlocking {
        responses["/libraries/9/media_info/90"] = splitEpisodeInfo()
        responses["/libraries/9/shows/5/episodes"] = (23..43).joinToString(prefix = "[", postfix = "]") {
            """{"id":$it,"view_item_id":601,"season_number":1,"episode_number":${it - 22}}"""
        }
        (24..43).forEach { responses["/libraries/9/media_info/item/$it"] = info(99, it + 100, "/fixture/other/$it.mp4") }
        val adjacent = client.playbackNeighbors(spec(episode()))
        assertEquals(91, adjacent.next!!.navigationPartId)
        assertNull(adjacent.nextEpisode)
        assertEquals(3, server.requestCount)
    }

    @Test fun privateRevocationDuringTheOptionalCatalogueCannotPublishNeighbors() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                "/spoiler/client/unlock" -> MockResponse().setBody("""{"token":"spc_fixture-grant","expires_in":1800}""")
                "/libraries/9/media_info/90" -> MockResponse().setBody(splitEpisodeInfo())
                "/libraries/9/shows/5/episodes" -> {
                    entered.countDown()
                    check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    MockResponse().setBody("""[{"id":23,"season_number":1,"episode_number":1},
                        {"id":25,"season_number":1,"episode_number":2}]""")
                }
                else -> MockResponse().setResponseCode(404).setBody("{}")
            }
        }
        client.unlockSpoiler("1234")
        val pending = async(Dispatchers.Default) { runCatching { client.playbackNeighbors(spec(episode(privateItem = true))) }.exceptionOrNull() }
        try {
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            SpoilerAccessRegistry.clearAll()
            release.countDown()
            val failure = pending.await()
            assertTrue(failure is ApiException)
            assertEquals(403, (failure as ApiException).status)
            assertFalse(client.spoilerUnlocked)
            assertEquals(3, server.requestCount)
        } finally { release.countDown() }
    }

    @Test fun currentPartInfoCacheAndSearchMembershipArePreserved() = runBlocking {
        responses["/libraries/8/media_info/90"] = info(23, 90, "/same/current.mp4")
        responses["/libraries/8/search"] = """[{"id":23,"view_item_id":501}]"""
        val current = spec(MediaItem(23, 8, "현재", "movie", viewItemId = 501), "moon & star")
        client.playbackMarkers(current)
        assertEquals(PlaybackNeighbors(), client.playbackNeighbors(current))
        assertEquals(2, server.requestCount)
        server.takeRequest()
        assertEquals("moon & star", server.takeRequest().requestUrl!!.queryParameter("q"))
    }

    @Test fun candidateMetadataChecksAreBounded() = runBlocking {
        responses["/libraries/8/media_info/90"] = info(100, 90, "/media/current/file.mp4")
        responses["/libraries/8/movies"] = (100..120).joinToString(prefix = "[", postfix = "]") { """{"id":$it,"view_item_id":${it + 1000}}""" }
        (101..120).forEach { responses["/libraries/8/media_info/item/$it"] = info(it, it, "/media/different/$it.mp4") }
        assertEquals(PlaybackNeighbors(), client.playbackNeighbors(spec(MediaItem(100, 8, "현재", "movie", viewItemId = 1100))))
        assertEquals(10, server.requestCount)
    }

    @Test fun olderPlaybackWithoutSourceContextDoesNotGuessACatalog() = runBlocking {
        assertEquals(PlaybackNeighbors(), client.playbackNeighbors(PlaybackSpec("작품", "source", itemId = 23, libraryId = 8, partId = 90)))
        assertEquals(0, server.requestCount)
    }
}
