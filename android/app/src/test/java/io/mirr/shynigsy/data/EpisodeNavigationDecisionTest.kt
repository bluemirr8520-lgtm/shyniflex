package io.mirr.shynigsy.data

import io.mirr.shynigsy.player.prepareContinuousEpisode
import io.mirr.shynigsy.player.prepareNextEpisode
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The file ID in the catalogue has disappeared but the same episode is playable. */
class EpisodeNavigationDecisionTest {
    private val server = MockWebServer()
    private lateinit var client: ShyniClient
    private val current = PlaybackSpec("fixture", "source", itemId = 23, libraryId = 9, partId = 90,
        viewItemId = 601, sourceItem = MediaItem(23, 9, "fixture", "episode", seasonNumber = 1,
            episodeNumber = 1, showId = 5, viewItemId = 601))
    private val decisions = CopyOnWriteArrayList<JSONObject>()
    private val tickets = CopyOnWriteArrayList<String>()
    private val versions = CopyOnWriteArrayList<JSONObject>()
    private val single = """{"library_view_id":9,"view_item_id":602,
        "options":[{"metadata_item_id":24,"part_id":192}]}"""
    private val success = """{"decision":"direct_play","library_view_id":9,"view_item_id":602,
        "selected":{"metadata_item_id":24,"part_id":192}}"""
    @Volatile private var replacement = single
    @Volatile private var response = success
    @Volatile private var partStatus = 404
    @Volatile private var versionStatus = 200

    @Before fun setup() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                fun reply(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setBody(body)
                if (request.getHeader("Authorization") != "Bearer account") return reply("{}", 401)
                return when (val path = request.requestUrl!!.encodedPath) {
                    "/libraries/9/media_info/90" -> reply("""{"item":{"id":23,"view_item_id":601},
                        "parts":[{"id":90,"metadata_item_id":23,"file_path":"/fixture/current.mkv"}]}""")
                    "/libraries/9/shows/5/episodes" -> reply("""[
                        {"id":23,"view_item_id":601,"season_number":1,"episode_number":1},
                        {"id":24,"view_item_id":602,"season_number":1,"episode_number":2}]""")
                    "/libraries/9/media_info/item/24" -> reply("""{"item":{"id":24,"view_item_id":602},
                        "parts":[{"id":91,"metadata_item_id":24,"file_path":"/fixture/next.mkv"}]}""")
                    "/playback/versions" -> {
                        versions += JSONObject(request.body.readUtf8())
                        reply(replacement, versionStatus)
                    }
                    "/playback/decision" -> {
                        val body = JSONObject(request.body.readUtf8())
                        decisions += body
                        if (body.has("part_id")) reply("""{"detail":"missing or denied"}""", partStatus)
                        else reply(response)
                    }
                    "/playback/progress" -> reply("{}")
                    else -> if (path.startsWith("/stream-ticket/")) {
                        tickets += path
                        reply("""{"ticket":"fixture"}""")
                    } else reply("{}", 404)
                }
            }
        }
        server.start()
        client = ShyniClient(server.url("/").toString(), "account", deviceId = "fixture")
    }

    @After fun close() = server.shutdown()

    private suspend fun advance(): PlaybackSpec = requireNotNull(
        prepareNextEpisode(current, null, { true }, { client.continuousPlaybackNeighbors(current) },
            retry = { throw it }) { target -> client.prepareContinuousEpisode(target, current, { PlaybackNetwork.WIFI }) {} }
    )

    @Test fun manualAndAutomaticNavigationRecoverOneVerifiedReplacementAfterNotFound() = runBlocking {
        val target = requireNotNull(client.playbackNeighbors(current).next)
        val manual = client.playback(target, deferSubtitles = true, deferHlsTransport = true)
        for (spec in listOf(manual, advance())) {
            assertEquals(24, spec.itemId)
            assertEquals(192, spec.partId)
            assertEquals(192, spec.requestedPartId)
            assertEquals(192, spec.sourceItem?.navigationPartId)
            assertEquals(192, spec.sourceItem?.playbackPartId)
            assertEquals(602, spec.viewItemId)
        }
        assertEquals(4, decisions.size)
        assertEquals(2, versions.size)
        for ((first, fresh) in decisions.chunked(2)) {
            assertEquals(91, first.getInt("part_id"))
            assertEquals(24, fresh.getInt("metadata_item_id"))
            assertFalse(fresh.has("part_id"))
            assertEquals(first.getString("client_session_id"), fresh.getString("client_session_id"))
        }
        for (request in versions + decisions) {
            assertEquals(9, request.getInt("library_view_id"))
            assertEquals(602, request.getInt("view_item_id"))
        }
        assertEquals(listOf("/stream-ticket/192", "/stream-ticket/192"), tickets)
    }

    @Test fun denialsAndExplicitSelectionsNeverChooseAnotherPart() = runBlocking {
        val target = requireNotNull(client.playbackNeighbors(current).next)
        for (code in listOf(401, 403, 409, 429, 404)) {
            partStatus = code
            decisions.clear()
            val failure = runCatching {
                if (code == 404) client.playback(target, partId = 91) else advance()
            }.exceptionOrNull() as ApiException
            assertEquals(code, failure.status)
            assertEquals(1, decisions.size)
            assertTrue(versions.isEmpty())
            assertTrue(tickets.isEmpty())
        }
    }

    @Test fun replacementNeedsUniqueOwnerAndScopeAtBothStages() = runBlocking {
        for (bad in listOf(single.replace(":192", ":91"), single.replace(":192", ":192.5"),
            single.replace(":24", ":25"), single.replace(":602", ":601"), single.replace(":9,", ":8,"),
            single.replace("]}", """,{"part_id":193,"metadata_item_id":24}]}"""))) {
            replacement = bad
            decisions.clear()
            assertTrue(runCatching { advance() }.exceptionOrNull() is ApiException)
            assertEquals(1, decisions.size)
            assertTrue(tickets.isEmpty())
        }
        replacement = single
        for (bad in listOf(success.replace(":192", ":902"), success.replace(":24", ":25"),
            success.replace(":602", ":601"), success.replace(":9,", ":8,"))) {
            response = bad
            decisions.clear()
            val failure = runCatching { advance() }.exceptionOrNull() as ApiException
            assertEquals(403, failure.status)
            assertEquals(2, decisions.size)
            assertTrue(tickets.isEmpty())
        }
    }

    @Test fun versionRefusalStopsBeforeSecondDecision() = runBlocking {
        versionStatus = 403
        val failure = runCatching { advance() }.exceptionOrNull() as ApiException
        assertEquals(403, failure.status)
        assertEquals(1, versions.size)
        assertEquals(1, decisions.size)
        assertTrue(tickets.isEmpty())
    }
}
