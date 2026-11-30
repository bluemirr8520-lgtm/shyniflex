package io.mirr.shynigsy.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VerifiedMoviePartsClientTest {
    private fun spec(item: MediaItem) = PlaybackSpec("movie", "source", itemId = item.id,
        libraryId = item.libraryId, viewItemId = item.viewItemId, partId = 90, sourceItem = item)

    @Test fun authenticatedMovieDetailBindsTheSelectedPartAndView() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"id":23,"library_view_id":9,"view_item_id":601,
                "parts":[{"part_id":90,"part_index":1},{"part_id":91,"part_index":2}]}"""))
            server.start()
            val client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            val movie = MediaItem(23, 9, "movie", "movie", viewItemId = 601)
            assertEquals(91, client.movieParts(spec(movie))?.nextAfter(90))
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("/libraries/9/movies/23", request.requestUrl?.encodedPath)
            assertFalse(request.getHeader("Authorization").isNullOrBlank())
        }
    }

    @Test fun episodeOrMismatchedContextDoesNotInspectAnotherMovie() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            val episode = MediaItem(23, 9, "episode", "episode", viewItemId = 601)
            assertNull(client.movieParts(spec(episode)))
            val movie = MediaItem(23, 9, "movie", "movie", viewItemId = 601)
            assertNull(client.movieParts(spec(movie).copy(viewItemId = 602)))
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun persistedServerResponseReplacesTheProgressRevision() = runBlocking {
        MockWebServer().use { server ->
            val row = JSONObject("""{"metadata_item_id":23,"part_id":90,"library_view_id":9,"view_item_id":601,
                "position_ms":5000,"completed":false,"last_played_at":"2026-11-30T00:00:00Z"}""")
            server.enqueue(MockResponse().setBody(row.toString()))
            server.start()
            val client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            val movie = MediaItem(23, 9, "movie", "movie", viewItemId = 601)
            val revision = client.saveProgress(spec(movie), 5000, 6000, "paused")
            assertEquals(multipartProgressRevision(JSONObject().put("items", JSONArray().put(row)), 23, 9, 601), revision)
        }
    }

    @Test fun progressMayBeRetriedAfterATransientError() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setBody("{}"))
            server.enqueue(MockResponse().setBody("""{"items":[]}"""))
            server.start()
            val client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            val movie = MediaItem(23, 9, "movie", "movie", viewItemId = 601)
            assertTrue(runCatching { client.movieProgress(spec(movie)) }.isFailure)
            assertEquals(multipartProgressRevision(JSONObject("""{"items":[]}"""), 23),
                client.movieProgress(spec(movie))?.revision)
        }
    }

    @Test fun localHomeCardRequiresCurrentServerRevisionAndPartMembership() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"items":[]}"""))
            server.enqueue(MockResponse().setBody("""{"id":23,"title":"movie","library_view_id":9,"view_item_id":601,
                "parts":[{"part_id":90,"part_index":1},{"part_id":91,"part_index":2}]}"""))
            server.enqueue(MockResponse().setBody("""{"items":[]}"""))
            server.start()
            val client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            val revision = requireNotNull(multipartProgressRevision(JSONObject("""{"items":[]}"""), 23))
            val entry = MultipartResumeEntry(9, 601, 23, false,
                MultipartResume(90, 3000, 6000, 1000, revision, "session"))
            val result = requireNotNull(client.localResumeHomeItem(entry))
            assertEquals(90, result.playbackPartId)
            assertEquals(3000L, result.resumeMs)
            assertEquals(MediaWatchState.IN_PROGRESS, result.watchState)
            assertTrue(result.localResumeOnly)
            assertEquals("이 기기에서 이어보기", result.displaySubtitle)
            assertEquals("/playback/progress", server.takeRequest().requestUrl?.encodedPath)
            assertEquals("/libraries/9/movies/23", server.takeRequest().requestUrl?.encodedPath)
            assertEquals("/playback/progress", server.takeRequest().requestUrl?.encodedPath)
        }
    }

    @Test fun localHomeCardNeverOverwritesNewerServerProgress() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"items":[{"metadata_item_id":23,"part_id":91,
                "position_ms":4000,"completed":false,"last_played_at":"2026-11-30T00:00:00Z"}]}"""))
            server.start()
            val client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            val stale = requireNotNull(multipartProgressRevision(JSONObject("""{"items":[]}"""), 23))
            val entry = MultipartResumeEntry(9, 601, 23, false,
                MultipartResume(90, 3000, 6000, 1000, stale, "session"))
            assertNull(client.localResumeHomeItem(entry))
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun locallyBackedUpSingleFileCanReappearAfterDetailRecovery() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"items":[]}"""))
            server.enqueue(MockResponse().setBody("""{"id":23,"title":"movie","library_view_id":9,"view_item_id":601,
                "parts":[{"part_id":90,"part_index":1}]}"""))
            server.enqueue(MockResponse().setBody("""{"items":[]}"""))
            server.start()
            val client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            val revision = requireNotNull(multipartProgressRevision(JSONObject("""{"items":[]}"""), 23))
            val entry = MultipartResumeEntry(9, 601, 23, false,
                MultipartResume(90, 3000, 6000, 1000, revision, "session"))
            val result = requireNotNull(client.localResumeHomeItem(entry))
            assertEquals(3000L, result.resumeMs)
            assertEquals(90, result.playbackPartId)
            assertTrue(result.localResumeOnly)
        }
    }

    @Test fun localHomeCardIsDiscardedIfServerChangesDuringDetailLookup() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"items":[]}"""))
            server.enqueue(MockResponse().setBody("""{"id":23,"title":"movie","library_view_id":9,"view_item_id":601,
                "parts":[{"part_id":90,"part_index":1},{"part_id":91,"part_index":2}]}"""))
            server.enqueue(MockResponse().setBody("""{"items":[{"metadata_item_id":23,"part_id":91,
                "position_ms":4000,"completed":false,"last_played_at":"2026-11-30T00:00:00Z"}]}"""))
            server.start()
            val client = ShyniClient(server.url("/").toString(), "account", deviceId = "device")
            val original = requireNotNull(multipartProgressRevision(JSONObject("""{"items":[]}"""), 23))
            val entry = MultipartResumeEntry(9, 601, 23, false,
                MultipartResume(90, 3000, 6000, 1000, original, "session"))
            assertNull(client.localResumeHomeItem(entry))
            assertEquals(3, server.requestCount)
        }
    }
}
