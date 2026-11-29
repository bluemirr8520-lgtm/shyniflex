package io.mirr.shynigsy.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class EpisodeSeriesLookupTest {
    private val episode = MediaItem(42, 8, "episode", "episode", viewItemId = 51)

    @Test fun missingShowUsesOnlyAUniqueMatchingView() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val client = ShyniClient(server.url("/").toString(), "account")
            server.enqueue(MockResponse().setBody("""[{"id":19,"view_item_id":51,"type":"show","title":"right"},{"id":20,"view_item_id":52,"type":"show","title":"other"}]"""))
            val found = client.episodeSeries(episode)
            assertEquals(19, found?.id)
            assertEquals(51, found?.viewItemId)
            assertEquals("/libraries/8/shows", server.takeRequest().requestUrl!!.encodedPath)
            server.enqueue(MockResponse().setBody("""[{"id":19,"view_item_id":51,"type":"show"},{"id":20,"view_item_id":51,"type":"show"}]"""))
            assertNull(client.episodeSeries(episode))
        } finally { server.shutdown() }
    }

    @Test fun excludesPrivateAndUnidentifiableRowsFromPublicLookup() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val client = ShyniClient(server.url("/").toString(), "account")
            server.enqueue(MockResponse().setBody("""[{"id":19,"view_item_id":51,"type":"show","spoiler_enabled":true},{"id":20,"type":"show"}]"""))
            server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
            assertNull(client.episodeSeries(episode))
            assertNull(client.episodeSeries(episode.copy(viewItemId = null)))
        } finally { server.shutdown() }
    }

    @Test fun missingShowCanUseTheVerifiedEpisodeEvenWhenShowViewDiffers() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val client = ShyniClient(server.url("/").toString(), "account")
            server.enqueue(MockResponse().setBody("""[{"id":19,"view_item_id":99,"type":"show","title":"right"}]"""))
            server.enqueue(MockResponse().setBody("""{"item":{"id":42,"library_view_id":8,"view_item_id":51,"show_id":19}}"""))
            val found = client.episodeSeries(episode)
            assertEquals(19, found?.id)
            assertEquals(99, found?.viewItemId)
            server.takeRequest()
            assertEquals("51", server.takeRequest().requestUrl!!.queryParameter("view_item_id"))
        } finally { server.shutdown() }
    }

    @Test fun episodeShowRecoveryRejectsMissingOrConflictingIdentityAndPrivateResults() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val variants = listOf(
                """{"id":41,"library_view_id":8,"view_item_id":51,"show_id":19}""",
                """{"id":42,"library_view_id":9,"view_item_id":51,"show_id":19}""",
                """{"id":42,"library_view_id":8,"view_item_id":52,"show_id":19}""",
                """{"id":42,"library_view_id":8,"view_item_id":51}""",
                """{"id":42,"library_view_id":8,"view_item_id":51,"show_id":19,"spoiler_enabled":true}"""
            )
            for (row in variants) {
                val client = ShyniClient(server.url("/").toString(), "account")
                server.enqueue(MockResponse().setBody("""[{"id":19,"view_item_id":99,"type":"show"}]"""))
                server.enqueue(MockResponse().setBody("""{"item":$row}"""))
                assertNull(client.episodeSeries(episode))
            }
        } finally { server.shutdown() }
    }

    @Test fun legacyViewMatchingRejectsOtherLibraryAndConflictingShowIds() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val variants = listOf(
                """{"id":19,"library_view_id":9,"view_item_id":51,"type":"show"}""",
                """{"id":19,"metadata_item_id":20,"library_view_id":8,"view_item_id":51,"type":"show"}""",
                """{"id":19.5,"library_view_id":8,"view_item_id":51,"type":"show"}"""
            )
            for (row in variants) {
                val client = ShyniClient(server.url("/").toString(), "account")
                server.enqueue(MockResponse().setBody("""[$row]"""))
                server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
                assertNull(client.episodeSeries(episode))
            }
        } finally { server.shutdown() }
    }
}
