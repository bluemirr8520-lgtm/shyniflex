package io.mirr.shynigsy.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PlexTitleIndexTest {
    private val movieLibrary = Library(4, "Movies", "movie")
    private fun index(vararg groups: Pair<String, Int>) = JSONObject().put("size", groups.size)
        .put("Directory", JSONArray(groups.map { (title, count) ->
            JSONObject().put("title", title).put("key", title).put("size", count)
        }))
    private fun reply(container: JSONObject) = MockResponse()
        .setBody(JSONObject().put("MediaContainer", container).toString())

    @Test fun serverCountsJumpBeyondLoadedPagesWithoutReadingEarlierMedia() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(reply(index("A" to 9_000, "가" to 32, "까" to 7, "나" to 80)))
            server.enqueue(reply(JSONObject().put("size", 1).put("totalSize", 9_119)
                .put("Metadata", JSONArray().put(JSONObject().put("ratingKey", "3")
                    .put("type", "movie").put("title", "나의 작품")))))
            val client = PlexClient(server.url("/plex/").toString(), "token", "device")
            val entries = client.titleIndex(movieLibrary)
            assertEquals(39, entries.single { it.key == "ㄱ" }.count)
            val target = entries.single { it.key == "ㄴ" }
            assertEquals(9_039, target.offset)
            val page = client.page(movieLibrary, offset = target.offset, sort = LibrarySort.TITLE_ASC)
            assertEquals("나의 작품", page.items.single().title)
            assertEquals(9_040, page.nextOffset)
            val indexRequest = server.takeRequest().requestUrl!!
            assertEquals("/plex/library/sections/4/firstCharacter", indexRequest.encodedPath)
            assertNull(indexRequest.queryParameter("X-Plex-Container-Size"))
            val pageRequest = server.takeRequest().requestUrl!!
            assertEquals("9039", pageRequest.queryParameter("X-Plex-Container-Start"))
            assertEquals("60", pageRequest.queryParameter("X-Plex-Container-Size"))
            assertEquals(2, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun countsAndPagesUseIdenticalTypeTitleWatchAndCollectionConditions() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(reply(index("A" to 100)))
            server.enqueue(reply(JSONObject().put("size", 0).put("totalSize", 100)))
            val client = PlexClient(server.url("/").toString(), "token", "device")
            val library = Library(9, "TV", "tv")
            client.titleIndex(library, LibraryContentType.EPISODES, LibraryWatchFilter.IN_PROGRESS, " a ")
            client.page(library, contentType = LibraryContentType.EPISODES, sort = LibrarySort.TITLE_ASC,
                watchFilter = LibraryWatchFilter.IN_PROGRESS, title = " a ")
            val urls = listOf(server.takeRequest().requestUrl!!, server.takeRequest().requestUrl!!)
            for (key in listOf("type", "sort", "includeCollections", "title", "inProgress"))
                assertEquals(key, urls[0].queryParameter(key), urls[1].queryParameter(key))
            assertEquals("4", urls[0].queryParameter("type"))
            assertEquals("titleSort:asc", urls[0].queryParameter("sort"))
        } finally { server.shutdown() }
    }

    @Test fun modernPluralEndpointFallbackOnlyRunsForNotFound() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val client = PlexClient(server.url("/").toString(), "token", "device")
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(reply(index("B" to 80)))
            assertEquals("B", client.titleIndex(movieLibrary).single().label)
            assertTrue(server.takeRequest().requestUrl!!.encodedPath.endsWith("/firstCharacter"))
            assertTrue(server.takeRequest().requestUrl!!.encodedPath.endsWith("/firstCharacters"))
            server.enqueue(MockResponse().setResponseCode(403))
            val failure = runCatching { client.titleIndex(movieLibrary) }.exceptionOrNull()
            assertEquals(403, (failure as PlexRequestException).status)
            assertEquals(3, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun personOrSearchScopeSurvivesIndexAndJump() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val person = JSONObject().put("id", 19).put("tag", "리오").put("type", "tag")
                .put("librarySectionID", 4).put("key", "/library/sections/4/all?actor=19")
            server.enqueue(reply(JSONObject().put("Hub", JSONArray().put(JSONObject().put("type", "actor")
                .put("Directory", JSONArray().put(person))))))
            server.enqueue(reply(index("A" to 100, "Z" to 2)))
            server.enqueue(reply(JSONObject().put("size", 0).put("totalSize", 102)))
            val client = PlexClient(server.url("/plex").toString(), "token", "device")
            val target = client.titleIndex(movieLibrary, title = "리오", searchPeople = true).last()
            client.page(movieLibrary, target.offset, title = "리오", searchPeople = true)
            server.takeRequest()
            val indexQuery = server.takeRequest().requestUrl!!
            val pageQuery = server.takeRequest().requestUrl!!
            for (key in listOf("push", "title", "or", "actor", "pop"))
                assertEquals(key, indexQuery.queryParameterValues(key), pageQuery.queryParameterValues(key))
            assertEquals(listOf("리오"), indexQuery.queryParameterValues("title"))
            assertEquals("19", indexQuery.queryParameter("actor"))
            assertEquals(3, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun unknownServerBucketNeverFabricatesKoreanOffsets() {
        assertEquals(listOf(LibraryTitleIndexEntry("#", "#", 0, 1_000)),
            plexTitleIndexEntries(index("#" to 1_000)))
    }

    @Test fun boundedUnknownGroupUsesSortTitlesAndPublishesOnlyAfterItsWholeInterval() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(reply(index("A" to 5_000, "#" to 3, "Z" to 40)))
            server.enqueue(reply(JSONObject().put("size", 2).put("offset", 5_000).put("totalSize", 5_043)
                .put("Metadata", JSONArray().put(JSONObject().put("title", "다른 표시 이름").put("titleSort", "가나다"))
                    .put(JSONObject().put("title", "나의 작품")))))
            server.enqueue(reply(JSONObject().put("size", 1).put("offset", 5_002).put("totalSize", 5_043)
                .put("Metadata", JSONArray().put(JSONObject().put("title", "東京")))))
            val client = PlexClient(server.url("/").toString(), "token", "device")
            val snapshot = client.titleIndexSnapshot(movieLibrary)
            assertFalse(snapshot.entries.any { it.key == "ㄱ" })
            val refined = client.refineTitleIndex(snapshot)!!
            assertEquals(5_000, refined.single { it.key == "ㄱ" }.offset)
            assertEquals(5_001, refined.single { it.key == "ㄴ" }.offset)
            assertEquals(5_002, refined.single { it.key == "#" }.offset)
            assertEquals(5_003, refined.single { it.key == "Z" }.offset)
            server.takeRequest()
            val first = server.takeRequest().requestUrl!!
            assertEquals("5000", first.queryParameter("X-Plex-Container-Start"))
            assertEquals("3", first.queryParameter("X-Plex-Container-Size"))
            assertEquals("ratingKey,title,titleSort", first.queryParameter("includeFields"))
            assertTrue(first.queryParameter("excludeElements")!!.contains("Media"))
            assertEquals("5002", server.takeRequest().requestUrl!!.queryParameter("X-Plex-Container-Start"))
            assertEquals(3, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun largeUnknownGroupsKeepServerIndexWithoutDownloadingTheLibrary() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(reply(index("#" to 1_001)))
            val client = PlexClient(server.url("/").toString(), "token", "device")
            val snapshot = client.titleIndexSnapshot(movieLibrary)
            assertNull(client.refineTitleIndex(snapshot))
            assertEquals(1, server.requestCount)
            assertEquals(1_001, snapshot.entries.single().count)
        } finally { server.shutdown() }
    }

    @Test fun changedTotalOrMissingMiddlePageDoesNotPublishPartialKoreanIndex() = runBlocking {
        for (changedTotal in listOf(true, false)) {
            val server = MockWebServer().apply { start() }
            try {
                server.enqueue(reply(index("#" to 201)))
                server.enqueue(reply(JSONObject().put("size", 200).put("offset", 0)
                    .put("totalSize", if (changedTotal) 202 else 201)
                    .put("Metadata", JSONArray((1..200).map { JSONObject().put("title", "가 $it") }))))
                if (!changedTotal) server.enqueue(reply(JSONObject().put("size", 0).put("offset", 200)
                    .put("totalSize", 201).put("Metadata", JSONArray())))
                val client = PlexClient(server.url("/").toString(), "token", "device")
                val snapshot = client.titleIndexSnapshot(movieLibrary)
                assertNull(client.refineTitleIndex(snapshot))
                assertEquals(listOf("#"), snapshot.entries.map { it.key })
                assertEquals(if (changedTotal) 2 else 3, server.requestCount)
            } finally { server.shutdown() }
        }
    }

    @Test fun cappedUnknownGroupReadsStopAtFiveRequests() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(reply(index("#" to 6)))
            repeat(5) { offset -> server.enqueue(reply(JSONObject().put("size", 1).put("offset", offset)
                .put("totalSize", 6).put("Metadata", JSONArray().put(JSONObject().put("title", "가 $offset"))))) }
            val client = PlexClient(server.url("/").toString(), "token", "device")
            assertNull(client.refineTitleIndex(client.titleIndexSnapshot(movieLibrary)))
            assertEquals(6, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun numericAndAccentGroupsMergeWhileOffsetsRetainPmsOrdering() {
        val entries = plexTitleIndexEntries(index("1" to 3, "2" to 4, "A" to 12, "Á" to 2, "Z" to 1))
        assertEquals(LibraryTitleIndexEntry("0–9", "0–9", 0, 7), entries.first())
        assertEquals(LibraryTitleIndexEntry("A", "A", 7, 14), entries[1])
        assertEquals(21, entries.last().offset)
    }

    @Test fun invalidCountsDoNotPublishPartialOrOverflowedOffsets() {
        val fixtures = listOf(index("A" to -1), index("A" to Int.MAX_VALUE, "B" to 1),
            JSONObject().put("Directory", JSONArray().put(JSONObject().put("title", "A"))),
            JSONObject().put("size", 4))
        fixtures.forEach { assertTrue(runCatching { plexTitleIndexEntries(it) }.exceptionOrNull() is IOException) }
        assertTrue(plexTitleIndexEntries(JSONObject().put("size", 0)).isEmpty())
    }
}
