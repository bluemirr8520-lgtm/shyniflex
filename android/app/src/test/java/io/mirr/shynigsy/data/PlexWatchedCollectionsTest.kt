package io.mirr.shynigsy.data

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlexWatchedCollectionsTest {
    private val settings = WatchedCollectionSettings()
    private fun part(id: Int, file: String?) = JSONObject().put("id", id).apply { file?.let { put("file", it) } }
    private fun item(id: Int = 20, type: String = "movie", viewed: Int = 1, parts: List<JSONObject> =
        listOf(part(90, "/Movies/fixture.mkv")), tags: List<String> = listOf("Previous")): JSONObject =
        JSONObject().put("ratingKey", id.toString()).put("type", type).put("librarySectionID", 7)
            .put("viewCount", viewed).put("Media", JSONArray().put(JSONObject().put("Part", JSONArray(parts))))
            .put("Collection", JSONArray(tags.map { JSONObject().put("tag", it) }))
    private fun show(viewed: Int = 2, total: Int = 2) = item(10, "show", parts = emptyList())
        .put("leafCount", total).put("viewedLeafCount", viewed)
    private fun episode(id: Int = 20, viewed: Int = 1, parent: Int = 11, show: Int = 10,
        file: String = "/Series/fixture-$id.mkv") = item(id, "episode", viewed, listOf(part(id + 100, file)))
        .put("parentRatingKey", parent).put("grandparentRatingKey", show)
    private fun envelope(rows: List<JSONObject>, key: String = "Metadata", offset: Int? = null, total: Int? = null) =
        JSONObject().put("MediaContainer", JSONObject().put(key, JSONArray(rows)).put("size", rows.size).apply {
            offset?.let { put("offset", it) }; total?.let { put("totalSize", it) }
        })
    private fun json(value: JSONObject) = MockResponse().setBody(value.toString()).setHeader("Content-Type", "application/json")

    private inner class Fixture(initial: JSONObject = item(), sectionType: String = "movie") : AutoCloseable {
        val server = MockWebServer()
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val metadata = mutableMapOf(initial.getInt("ratingKey") to initial)
        var section = JSONObject().put("key", "7").put("title", "Fixture Library").put("type", sectionType)
        var episodes = listOf(episode(), episode(21))
        var pageSize = 1
        var applyWrite = true
        var onRequest: (RecordedRequest) -> MockResponse? = { null }
        var page: (Int) -> JSONObject = { offset ->
            envelope(episodes.drop(offset).take(pageSize), offset = offset, total = episodes.size)
        }
        val client: PlexClient
        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request
                    onRequest(request)?.let { return it }
                    val url = request.requestUrl!!
                    val path = url.encodedPath
                    return when {
                        path == "/library/sections" -> json(envelope(listOf(section), "Directory"))
                        path == "/library/sections/7/all" && request.method == "PUT" -> {
                            if (applyWrite) metadata[url.queryParameter("id")!!.toInt()]?.put("Collection",
                                JSONArray().put(JSONObject().put("tag", url.queryParameter("collection[0].tag.tag"))))
                            MockResponse().setResponseCode(204)
                        }
                        path == "/library/metadata/10/allLeaves" -> json(page(url.queryParameter("X-Plex-Container-Start")!!.toInt()))
                        path.matches(Regex("/library/metadata/[0-9]+")) -> {
                            val id = path.substringAfterLast('/').toInt()
                            metadata[id]?.let { json(envelope(listOf(it))) } ?: MockResponse().setResponseCode(404)
                        }
                        path in setOf("/:/timeline", "/:/scrobble", "/:/unscrobble") -> MockResponse().setResponseCode(204)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            client = PlexClient(server.url("/").toString(), "fixture-token", "fixture-device")
        }
        fun writes() = requests.filter { it.method != "GET" }
        suspend fun update(id: Int = 20, played: Int? = null, names: WatchedCollectionSettings = settings,
            current: () -> Boolean = { true }, guard: suspend (suspend () -> Unit) -> Unit = { it() }) =
            client.updateCompletedCollection(id, 7, names, played, current, guard)
        override fun close() { server.shutdown() }
    }

    private suspend fun expectFailure(action: suspend () -> Any?): Throwable {
        val failure = runCatching { action() }.exceptionOrNull()
        assertNotNull("Expected a failed closed collection update", failure)
        return failure!!
    }

    @Test fun movieReplacementUsesOnePutRemovesOtherTagsAndVerifiesTheSameItem() = runBlocking {
        Fixture(item(tags = listOf("Old", "KILL", "Old"))).use { fixture ->
            assertEquals("KILL", fixture.update())
            val write = fixture.writes().single()
            assertEquals("PUT", write.method); assertEquals("/library/sections/7/all", write.requestUrl!!.encodedPath)
            val query = write.requestUrl!!
            assertEquals("20", query.queryParameter("id")); assertEquals("1", query.queryParameter("type"))
            assertEquals("1", query.queryParameter("collection.locked")); assertEquals("KILL", query.queryParameter("collection[0].tag.tag"))
            assertEquals("Old", query.queryParameter("collection[].tag.tag-")); assertEquals(0L, write.bodySize)
            assertEquals("fixture-token", write.getHeader("X-Plex-Token"))
            assertTrue(fixture.requests.all { it.getHeader("X-Plex-Token") == "fixture-token" })
            assertEquals("/library/metadata/20", fixture.requests.last().requestUrl!!.encodedPath)
            assertTrue(fixture.requests.none { it.requestUrl!!.encodedPath.startsWith("/:/") || it.method == "DELETE" })
        }
    }

    @Test fun removalEscapesEachNameBeforeEncodingTheQueryAndSupportsUserNames() = runBlocking {
        Fixture(item(tags = listOf("A,B", "C D", "별/태그", "New name"))).use { fixture ->
            assertEquals("New name", fixture.update(names = WatchedCollectionSettings("New name", "Alternate")))
            val url = fixture.writes().single().requestUrl!!
            assertEquals("A%2CB,C%20D,%EB%B3%84/%ED%83%9C%EA%B7%B8", url.queryParameter("collection[].tag.tag-"))
            assertTrue(url.encodedQuery!!.contains("A%252CB"))
            assertEquals("New name", url.queryParameter("collection[0].tag.tag"))
        }
    }

    @Test fun emptyCollectionsDoNotSendClearOrRemovalAndCorrectTagsStillRequireReadback() = runBlocking {
        Fixture(item(tags = emptyList())).use { fixture ->
            assertEquals("KILL", fixture.update())
            val query = fixture.writes().single().requestUrl!!
            assertNull(query.queryParameter("collection[].tag.tag-")); assertNull(query.queryParameter("collection"))
        }
        Fixture(item(tags = listOf("KILL"))).use { fixture ->
            assertNull(fixture.update()); assertTrue(fixture.writes().isEmpty())
            assertEquals(2, fixture.requests.count { it.requestUrl!!.encodedPath == "/library/metadata/20" })
        }
    }

    @Test fun successfulHttpWithoutExactReadbackNeverClaimsReplacement() = runBlocking {
        for (failure in listOf("old-tags", "wrong-id", "wrong-library", "wrong-type")) Fixture().use { fixture ->
            fixture.applyWrite = false
            fixture.onRequest = { request ->
                if (request.method == "GET" && request.requestUrl!!.encodedPath == "/library/metadata/20" && fixture.writes().isNotEmpty()) {
                    val wrong = item(tags = listOf("KILL"))
                    when (failure) {
                        "old-tags" -> wrong.put("Collection", JSONArray().put(JSONObject().put("tag", "Previous")))
                        "wrong-id" -> wrong.put("ratingKey", "99")
                        "wrong-library" -> wrong.put("librarySectionID", 8)
                        else -> wrong.put("type", "show")
                    }
                    json(envelope(listOf(wrong)))
                } else null
            }
            assertTrue(expectFailure { fixture.update() } is IOException)
            assertEquals(1, fixture.writes().size)
        }
    }

    @Test fun alreadyCorrectSnapshotCannotHideChangedServerTags() = runBlocking {
        Fixture(item(tags = listOf("KILL"))).use { fixture ->
            fixture.onRequest = { request ->
                if (request.requestUrl!!.encodedPath == "/library/metadata/20" &&
                    fixture.requests.count { it.requestUrl!!.encodedPath == "/library/metadata/20" } == 2)
                    json(envelope(listOf(item(tags = listOf("Other"))))) else null
            }
            expectFailure { fixture.update() }; assertTrue(fixture.writes().isEmpty())
        }
    }

    @Test fun automaticMovieUsesOnlyTheVerifiedPlayedPartWhileManualVersionsMustAgree() = runBlocking {
        val variants = listOf(part(90, "/Movies/normal.mkv"), part(91, "/mnt/GDRIVE/VIDEO/AV/자막B/NO_META/special.mkv"))
        Fixture(item(parts = variants)).use { fixture ->
            assertEquals("123", fixture.update(played = 91))
            assertEquals("123", fixture.writes().single().requestUrl!!.queryParameter("collection[0].tag.tag"))
        }
        Fixture(item(parts = variants)).use { fixture ->
            expectFailure { fixture.update() }; assertTrue(fixture.writes().isEmpty())
            expectFailure { fixture.update(played = 999) }; assertTrue(fixture.writes().isEmpty())
        }
        Fixture(item(parts = listOf(part(90, null)))).use { fixture ->
            expectFailure { fixture.update(played = 90) }; assertTrue(fixture.writes().isEmpty())
        }
    }

    @Test fun onlyPersistedWatchedItemsCanChangeCollectionsAndLagRetriesReadsOnly() = runBlocking {
        Fixture(item(viewed = 0)).use { fixture ->
            assertNull(fixture.update()); assertTrue(fixture.writes().isEmpty())
        }
        Fixture(item(viewed = 0)).use { fixture ->
            fixture.onRequest = { request ->
                if (request.requestUrl!!.encodedPath == "/library/metadata/20" && fixture.requests.size == 2)
                    fixture.metadata[20]!!.put("viewCount", 1)
                null
            }
            assertEquals("KILL", fixture.update()); assertEquals(1, fixture.writes().size)
            assertTrue(fixture.requests.none { it.requestUrl!!.encodedPath.contains("scrobble") })
        }
    }

    @Test fun unsupportedItemsAndWrongInitialIdentityNeverWrite() = runBlocking {
        Fixture(item(type = "track")).use { fixture -> assertNull(fixture.update()); assertTrue(fixture.writes().isEmpty()) }
        for (wrong in listOf(item().put("ratingKey", "21"), item().put("librarySectionID", "8"),
            item().put("ratingKey", "20.5"), item().put("viewCount", -1))) Fixture().use { fixture ->
            fixture.metadata[20] = wrong
            expectFailure { fixture.update() }; assertTrue(fixture.writes().isEmpty())
        }
        Fixture().use { fixture ->
            expectFailure { fixture.client.updateCompletedCollection(-1, 7, settings) }
            expectFailure { fixture.client.updateCompletedCollection(20, 0, settings) }
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test fun parentShowOnlyIsChangedAfterEveryShortPageAndAnEmptyTerminalPage() = runBlocking {
        Fixture(episode(), "show").use { fixture ->
            fixture.metadata[10] = show()
            assertEquals("KILL", fixture.update(played = 120))
            val write = fixture.writes().single().requestUrl!!
            assertEquals("10", write.queryParameter("id")); assertEquals("2", write.queryParameter("type"))
            val pages = fixture.requests.filter { it.requestUrl!!.encodedPath.endsWith("/allLeaves") }
            assertEquals(listOf("0", "1", "2"), pages.map { it.requestUrl!!.queryParameter("X-Plex-Container-Start") })
            assertTrue(pages.all { it.requestUrl!!.queryParameter("X-Plex-Container-Size") == "200" })
            assertTrue(fixture.requests.none { it.requestUrl!!.encodedPath.contains("scrobble") })
        }
    }

    @Test fun partialSeriesNeverWritesAnyShowEpisodeOrSeasonTag() = runBlocking {
        Fixture(episode(), "show").use { fixture ->
            fixture.metadata[10] = show(viewed = 1)
            assertNull(fixture.update()); assertTrue(fixture.writes().isEmpty())
            assertTrue(fixture.requests.none { it.requestUrl!!.encodedPath.endsWith("/allLeaves") })
        }
    }

    @Test fun manualShowAndSeasonTargetOnlyTheVerifiedWholeShow() = runBlocking {
        Fixture(show(), "show").use { fixture ->
            assertEquals("KILL", fixture.update(id = 10))
            assertEquals("10", fixture.writes().single().requestUrl!!.queryParameter("id"))
        }
        val season = item(11, "season", parts = emptyList()).put("parentRatingKey", 10).put("leafCount", 2).put("viewedLeafCount", 2)
        Fixture(season, "show").use { fixture ->
            fixture.metadata[10] = show()
            assertEquals("KILL", fixture.update(id = 11))
            assertEquals("10", fixture.writes().single().requestUrl!!.queryParameter("id"))
        }
    }

    @Test fun completeSeriesRejectsForeignRepeatedTruncatedAndMalformedEpisodePages() = runBlocking {
        for (problem in listOf("foreign-show", "foreign-library", "duplicate", "missing", "offset", "total", "size", "malformed"))
            Fixture(episode(), "show").use { fixture ->
                fixture.metadata[10] = show()
                when (problem) {
                    "foreign-show" -> fixture.episodes = listOf(episode(), episode(21, show = 99))
                    "foreign-library" -> fixture.episodes = listOf(episode(), episode(21).put("librarySectionID", 8))
                    "duplicate" -> fixture.episodes = listOf(episode(), episode())
                    "missing" -> fixture.episodes = listOf(episode())
                    else -> fixture.page = { offset -> envelope(listOf(episode()), offset = offset, total = 2).apply {
                        val container = getJSONObject("MediaContainer")
                        when (problem) {
                            "offset" -> container.put("offset", offset + 1)
                            "total" -> container.put("totalSize", 3)
                            "size" -> container.put("size", 2)
                            else -> container.put("Metadata", JSONArray().put("not-an-episode"))
                        }
                    } }
                }
                expectFailure { fixture.update() }; assertTrue("No write for $problem", fixture.writes().isEmpty())
            }
    }

    @Test fun missingCompletionMembershipMixedPathsAndUnwatchedLeavesNeverChangeTheShow() = runBlocking {
        for (problem in listOf("membership", "mixed-path", "unwatched", "missing-file")) Fixture(episode(), "show").use { fixture ->
            fixture.metadata[10] = show()
            fixture.episodes = when (problem) {
                "membership" -> listOf(episode(21), episode(22))
                "mixed-path" -> listOf(episode(), episode(21, file = "/GDRIVE/VIDEO/AV/자막B/기타/fixture.mkv"))
                "unwatched" -> listOf(episode(), episode(21, viewed = 0))
                else -> listOf(episode(), episode(21).put("Media", JSONArray()))
            }
            expectFailure { fixture.update() }; assertTrue(fixture.writes().isEmpty())
        }
    }

    @Test fun deniedReadsWritesOrReadbackOnlySkipTheOptionalCollectionFlowWithoutRetries() = runBlocking {
        for (status in listOf(401, 403)) for (stage in listOf("read", "write", "verify")) Fixture().use { fixture ->
            fixture.onRequest = { request ->
                val deny = when (stage) {
                    "read" -> request.requestUrl!!.encodedPath == "/library/metadata/20"
                    "write" -> request.method == "PUT"
                    else -> request.requestUrl!!.encodedPath == "/library/metadata/20" && fixture.writes().isNotEmpty()
                }
                if (deny) MockResponse().setResponseCode(status) else null
            }
            assertNull(fixture.update())
            assertEquals(if (stage == "read") 0 else 1, fixture.writes().size)
            assertTrue(fixture.requests.none { it.requestUrl!!.encodedPath.contains("scrobble") })
        }
        Fixture().use { fixture ->
            fixture.onRequest = { if (it.method == "PUT") MockResponse().setResponseCode(500) else null }
            assertTrue(expectFailure { fixture.update() } is PlexRequestException)
            assertEquals(1, fixture.writes().size)
        }
    }

    @Test fun accountChangesDuringReadsOrAtGuardPreventWritesAndLateWriteCannotClaimSuccess() = runBlocking {
        Fixture().use { fixture ->
            var current = true
            fixture.onRequest = { current = false; null }
            assertTrue(expectFailure { fixture.update(current = { current }) } is CancellationException)
            assertTrue(fixture.writes().isEmpty())
        }
        Fixture().use { fixture ->
            var current = true
            assertTrue(expectFailure { fixture.update(current = { current }, guard = { write -> current = false; write() }) }
                is CancellationException)
            assertTrue(fixture.writes().isEmpty())
        }
        Fixture().use { fixture ->
            var current = true
            fixture.onRequest = { if (it.method == "PUT") current = false; null }
            assertTrue(expectFailure { fixture.update(current = { current }) } is CancellationException)
            assertEquals(1, fixture.writes().size)
            assertEquals("PUT", fixture.requests.last().method)
        }
    }

    @Test fun cancellationStopsInFlightMetadataBeforeAnyMutation() = runBlocking {
        Fixture().use { fixture ->
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            fixture.onRequest = { entered.countDown(); release.await(5, TimeUnit.SECONDS); null }
            val job = async { fixture.update() }
            try {
                withTimeout(2000) { while (entered.count > 0) delay(5) }
                job.cancelAndJoin()
                assertTrue(fixture.writes().isEmpty())
            } finally { release.countDown(); job.cancelAndJoin() }
        }
    }

    @Test fun collectionWriteDoesNotOccupyThePlaybackControlQueue() = runBlocking {
        Fixture().use { fixture ->
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            fixture.onRequest = { request ->
                if (request.method == "PUT") { entered.countDown(); release.await(8, TimeUnit.SECONDS) }
                null
            }
            val update = async { fixture.update() }
            try {
                withTimeout(2000) { while (entered.count > 0) delay(5) }
                withTimeout(2000) {
                    fixture.client.timeline(PlaybackSpec("fixture", fixture.server.url("/media").toString(),
                        itemId = 20, libraryId = 7, partId = 90), 1000, 10000, "playing")
                }
                assertEquals(1L, release.count)
            } finally { release.countDown(); update.await() }
        }
    }

    @Test fun redirectsNeverForwardTokensOrCollectionWritesToAnotherOrigin() = runBlocking {
        MockWebServer().use { other ->
            other.start()
            Fixture().use { fixture ->
                fixture.onRequest = { MockResponse().setResponseCode(302).setHeader("Location", other.url("/capture")) }
                assertTrue(expectFailure { fixture.update() } is PlexRequestException)
                assertEquals(0, other.requestCount); assertTrue(fixture.writes().isEmpty())
            }
        }
    }
}
