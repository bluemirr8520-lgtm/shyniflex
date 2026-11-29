package io.mirr.shynigsy.data

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.Dispatcher as MockDispatcher
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Optional browse decoration may fail; the authoritative authorized catalog must not be discarded. */
class BrowseEpisodeIdentityTest {
    private lateinit var server: MockWebServer
    private lateinit var client: ShyniClient
    private val identityMessage = "에피소드의 정체성을 확인할 수 없습니다."
    private val show = MediaItem(5, 9, "합성 시리즈", "show", summary = "카드 소개", poster = "https://example.invalid/poster",
        viewItemId = 50, showTitle = "카드 시리즈 이름", backdrop = "https://example.invalid/art")
    private val season = MediaItem(7, 9, "합성 시즌", "season", seasonNumber = 0, showId = 5, viewItemId = 70)

    @Before fun setup() {
        server = MockWebServer().apply { start() }
        client = ShyniClient(server.url("/").toString(), "synthetic-account", deviceId = "synthetic-device")
    }

    @After fun close() { server.shutdown() }

    private fun respond(body: String, status: Int = 200) = server.enqueue(MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/json").setBody(body))

    private fun identity(status: Int = 404, message: String = identityMessage) = respond(JSONObject().put("detail", message).toString(), status)

    private suspend fun apiFailure(status: Int, block: suspend () -> Unit): ApiException {
        val failure = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected ApiException($status), received $failure", failure is ApiException)
        return (failure as ApiException).also { assertEquals(status, it.status) }
    }

    @Test fun failedOptionalShowHeaderPreservesTheOriginalCardAndAuthorizedSeasonIdentity() = runBlocking {
        identity()
        respond("""[{"id":7,"index_":0,"title":"합성 스페셜","view_item_id":70},
            {"id":8,"season_number":1,"title":"합성 시즌 1","view_item_id":80}]""")
        val details = client.details(show)
        assertEquals("An unavailable header must not invent a different show or View identity", show, details.item)
        assertEquals(listOf(7, 8), details.children.map { it.id })
        assertEquals(listOf(70, 80), details.children.map { it.viewItemId })
        assertEquals(listOf(0, 1), details.children.map { it.seasonNumber })
        assertTrue(details.children.all { it.libraryId == 9 && it.showId == 5 && it.type == "season" })
        assertEquals("/libraries/9/shows/5?fields=full", server.takeRequest().path)
        assertEquals("/libraries/9/shows/5/seasons?platform=mobile", server.takeRequest().path)
        assertEquals(2, server.requestCount)
    }

    @Test fun recognizedIdentityFailureStatusesAndReportedWordingsAllowOnlyTheOptionalHeaderFallback() = runBlocking {
        for (status in listOf(400, 404, 409, 422, 500)) {
            for (message in listOf(identityMessage, "에피소의 정체성을 확인할 수 없습니다", "에피소드 정체성을 확인할 수 없습니다")) {
                identity(status, message)
                respond("[]")
                val details = client.details(show)
                assertEquals(show, details.item)
                assertTrue(details.children.isEmpty())
                assertEquals("/libraries/9/shows/5?fields=full", server.takeRequest().path)
                assertEquals("/libraries/9/shows/5/seasons?platform=mobile", server.takeRequest().path)
            }
        }
        assertEquals(30, server.requestCount)
    }

    @Test fun missingNumericParentShowIdDoesNotGuessFromASeasonTitle() = runBlocking {
        val missing = season.copy(showId = null, title = "제목으로만 식별한 합성 시즌", displaySubtitle = "시리즈 이름만 있는 항목")
        apiFailure(0) { client.details(missing) }
        assertEquals("No metadata, title, GUID or path guessing request may be sent", 0, server.requestCount)
    }

    @Test fun completionShowRejectsMalformedChildIdentitiesButAllowsDistinctVersionIds() = runBlocking {
        respond("""{"id":5,"title":"Show","type":"show"}""")
        respond("""[
            {"id":7,"title":"Id","show_id":5,"library_view_id":9},
            {"metadata_item_id":8,"title":"Metadata only","show_id":5,"library_view_id":9},
            {"id":9,"metadata_item_id":109,"title":"Distinct","show_id":5,"library_view_id":9},
            {"id":10.5,"title":"Fractional id","show_id":5,"library_view_id":9},
            {"id":11,"metadata_item_id":111.5,"title":"Fractional metadata","show_id":5,"library_view_id":9},
            {"id":12,"view_item_id":112.5,"title":"Fractional view","show_id":5,"library_view_id":9},
            {"id":null,"metadata_item_id":13,"title":"Null id","show_id":5,"library_view_id":9},
            {"id":14,"metadata_item_id":null,"view_item_id":null,"title":"Optional null","show_id":5,"library_view_id":9},
            {"id":-1,"metadata_item_id":15,"title":"Invalid id","show_id":5,"library_view_id":9}
        ]""")
        assertEquals(listOf(7, 8, 9, 13, 14), client.details(show, preserveVerifiedShowIdentity = true).children.map { it.id })
    }

    @Test fun completionSeasonRejectsMalformedChildIdentitiesButAllowsDistinctVersionIds() = runBlocking {
        respond("""[
            {"id":21,"title":"Id","show_id":5,"library_view_id":9,"view_item_id":121},
            {"metadata_item_id":22,"title":"Metadata only","show_id":5,"library_view_id":9,"view_item_id":122},
            {"id":23,"metadata_item_id":230,"title":"Distinct","show_id":5,"library_view_id":9,"view_item_id":123},
            {"id":24.5,"title":"Fractional id","show_id":5,"library_view_id":9,"view_item_id":124},
            {"id":25,"metadata_item_id":250.5,"title":"Fractional metadata","show_id":5,"library_view_id":9,"view_item_id":125},
            {"id":26,"title":"Fractional view","show_id":5,"library_view_id":9,"view_item_id":126.5},
            {"id":null,"metadata_item_id":27,"title":"Null id","show_id":5,"library_view_id":9,"view_item_id":null}
        ]""")
        respond("{}")
        assertEquals(listOf(21, 22, 23, 27), client.details(season, preserveVerifiedShowIdentity = true).children.map { it.id })
    }
    @Test fun showDetailsRejectSeasonsWithExplicitConflictingScope() = runBlocking {
        respond("""{"id":5,"title":"Show","type":"show"}""")
        respond("""[
            {"id":7,"title":"Allowed","show_id":5,"library_view_id":9},
            {"id":8,"title":"Other show","show_id":6,"library_view_id":9},
            {"id":9,"title":"Other view","show_id":5,"library_view_id":10},
            {"id":10,"title":"Locked","show_id":5,"library_view_id":9,"spoiler_enabled":true},
            {"id":11,"title":"Malformed","show_id":"invalid"},
            {"id":13,"title":"Remote","remote":true},
            {"id":14,"title":"Federated","federated_id":"remote-id"},
            {"id":12,"title":"Legacy omitted scope"}
        ]""")
        assertEquals(listOf(7, 12), client.details(show, preserveVerifiedShowIdentity = true).children.map { it.id })
    }

    @Test fun seasonDetailsRejectEpisodesWithExplicitConflictingScope() = runBlocking {
        respond("""[
            {"id":21,"title":"Allowed","show_id":5,"library_view_id":9,"view_item_id":121},
            {"id":22,"title":"Other show","show_id":6,"library_view_id":9,"view_item_id":122},
            {"id":23,"title":"Other view","show_id":5,"library_view_id":10,"view_item_id":123},
            {"id":24,"title":"Locked","show_id":5,"library_view_id":9,"spoiler_enabled":true,"view_item_id":124},
            {"id":25,"title":"Malformed","library_view_id":9.5,"view_item_id":125},
            {"id":27,"title":"Remote","remote":true,"view_item_id":127},
            {"id":28,"title":"Federated","federated_id":"remote-id","view_item_id":128},
            {"id":26,"title":"Legacy omitted scope","view_item_id":126}
        ]""")
        respond("{}")
        assertEquals(listOf(21, 26), client.details(season, preserveVerifiedShowIdentity = true).children.map { it.id })
    }

    @Test fun ordinaryBrowsingKeepsItsExistingUnfilteredChildren() = runBlocking {
        respond("""{"id":5,"title":"Show","type":"show"}""")
        respond("""[{"id":7,"title":"Different parent","show_id":6},
            {"id":8,"title":"Remote","remote":true}]""")
        assertEquals(listOf(7, 8), client.details(show).children.map { it.id })
    }

    @Test fun completionSeasonContinuesPastAFullPageOfExcludedRows() = runBlocking {
        val excluded = JSONArray((1..100).map { id -> JSONObject().put("id", id).put("title", "Other")
            .put("show_id", 6).put("library_view_id", 9) })
        respond(excluded.toString())
        respond("""[{"id":201,"title":"Allowed","show_id":5,"library_view_id":9,"view_item_id":201}]""")
        respond("{}")
        val result = client.details(season, preserveVerifiedShowIdentity = true)
        assertEquals(listOf(201), result.children.map { it.id })
        assertTrue(server.takeRequest().path!!.contains("offset=0"))
        assertTrue(server.takeRequest().path!!.contains("offset=100"))
    }

    @Test fun completionSeasonStopsIfServerRepeatsAFullExcludedPage() = runBlocking {
        val excluded = JSONArray((1..100).map { id -> JSONObject().put("id", id).put("title", "Other")
            .put("show_id", 6).put("library_view_id", 9) })
        respond(excluded.toString())
        respond(excluded.toString())
        assertTrue(client.details(season, preserveVerifiedShowIdentity = true).children.isEmpty())
        assertEquals(2, server.requestCount)
    }

    @Test fun completionShowAliasRequiresAuthorizedCatalogueAndBothMembers() = runBlocking {
        val header = """{"id":6,"metadata_item_id":6,"title":"Representative","type":"show",
            "library_view_id":9,"view_item_id":60,"show_ids":[5,6]}"""
        val catalog = """[{"id":6,"title":"Representative","type":"show","library_view_id":9,"view_item_id":60}]"""
        val seasonRows = """[{"id":7,"title":"Season","show_id":6,"library_view_id":9},
            {"id":8,"title":"Other","show_id":99,"library_view_id":9}]"""
        respond(header); respond(catalog); respond(seasonRows)
        // Episode and show Views can differ; proof uses the show's own catalogue View.
        val result = client.details(show.copy(viewItemId = 123), preserveVerifiedShowIdentity = true)
        assertEquals(5, result.item.id)
        assertEquals(60, result.item.viewItemId)
        assertEquals(5, result.children.single().showId)
        assertEquals("/libraries/9/shows/5?fields=full", server.takeRequest().path)
        assertEquals("/libraries/9/shows?sort=title", server.takeRequest().path)
        assertEquals("/libraries/9/shows/5/seasons?platform=mobile", server.takeRequest().path)
        respond("""[{"id":21,"title":"Episode","show_id":6,"library_view_id":9,"view_item_id":121},
            {"id":22,"title":"Other","show_id":99,"library_view_id":9,"view_item_id":122}]""")
        respond("{}")
        val episodes = client.details(result.children.single(), preserveVerifiedShowIdentity = true,
            completionShowScope = result.completionShowScope).children
        assertEquals(listOf(21), episodes.map { it.id })
        assertEquals(5, episodes.single().showId)
    }

    @Test fun completionShowAliasRejectsUnboundOrAmbiguousEvidence() = runBlocking {
        val header = JSONObject("""{"id":6,"metadata_item_id":6,"title":"Representative","type":"show",
            "library_view_id":9,"view_item_id":60,"show_ids":[5,6]}""")
        val catalog = """{"id":6,"title":"Representative","type":"show","library_view_id":9,"view_item_id":60}"""
        val invalidHeaders = listOf(
            JSONObject(header.toString()).put("library_view_id", 10),
            JSONObject(header.toString()).put("show_ids", JSONArray(listOf(5, 7))),
            JSONObject(header.toString()).put("show_ids", JSONArray(listOf(5, 6, 6))),
            JSONObject(header.toString()).put("show_ids", JSONArray(listOf(5, 6.5))),
            JSONObject(header.toString()).put("spoiler_enabled", true),
            JSONObject(header.toString()).put("remote", true)
        )
        for (row in invalidHeaders) {
            respond(row.toString()); respond("[]")
            assertEquals(6, client.details(show, preserveVerifiedShowIdentity = true).item.id)
            server.takeRequest(); server.takeRequest()
        }
        val invalidCatalogs = listOf(
            """[{"id":6,"title":"Representative","type":"show","library_view_id":9,"view_item_id":61}]""",
            "[$catalog,$catalog]",
            """[{"id":6,"title":"Representative","type":"show","library_view_id":9,"view_item_id":60,"spoiler_enabled":true}]""",
            """[{"id":6,"title":"Representative","type":"show","library_view_id":10,"view_item_id":60}]"""
        )
        for (rows in invalidCatalogs) {
            respond(header.toString()); respond(rows); respond("[]")
            assertEquals(6, client.details(show, preserveVerifiedShowIdentity = true).item.id)
            server.takeRequest(); server.takeRequest(); server.takeRequest()
        }
    }

    @Test fun completionShowRejectsExplicitScopeConflictsEvenWhenIdMatches() = runBlocking {
        val headers = listOf(
            """{"id":5,"title":"Show","library_view_id":10}""",
            """{"id":5.5,"title":"Show","library_view_id":9}""",
            """{"id":5,"metadata_item_id":6,"title":"Show"}""",
            """{"id":5,"title":"Show","spoiler_enabled":true}""",
            """{"id":5,"title":"Show","remote":true}"""
        )
        for (header in headers) {
            respond(header)
            apiFailure(0) { client.details(show, preserveVerifiedShowIdentity = true) }
            server.takeRequest()
        }
        assertEquals(headers.size, server.requestCount)
    }

    @Test fun completionAliasCatalogueDenialDoesNotFallBack() = runBlocking {
        val header = """{"id":6,"title":"Representative","type":"show",
            "library_view_id":9,"view_item_id":60,"show_ids":[5,6]}"""
        for (status in listOf(401, 403)) {
            respond(header); respond("{}", status)
            apiFailure(status) { client.details(show, preserveVerifiedShowIdentity = true) }
            server.takeRequest(); server.takeRequest()
        }
        assertEquals(4, server.requestCount)
    }

    @Test fun ordinaryShowDetailsDoNotRunCompletionAliasLookup() = runBlocking {
        respond("""{"id":6,"title":"Representative","type":"show","library_view_id":9,
            "view_item_id":60,"show_ids":[5,6]}""")
        respond("[]")
        assertEquals(6, client.details(show).item.id)
        assertEquals("/libraries/9/shows/5?fields=full", server.takeRequest().path)
        assertEquals("/libraries/9/shows/5/seasons?platform=mobile", server.takeRequest().path)
    }

    @Test fun completionAliasCannotBeForgedOrReusedAfterAccountChange() = runBlocking {
        val forged = CompletionShowScope(Any(), 9, 5, 6, false) { }
        apiFailure(403) { client.details(season, preserveVerifiedShowIdentity = true, completionShowScope = forged) }
        assertEquals(0, server.requestCount)

        respond("""{"id":6,"metadata_item_id":6,"title":"Representative","type":"show",
            "library_view_id":9,"view_item_id":60,"show_ids":[5,6]}""")
        respond("""[{"id":6,"title":"Representative","type":"show","library_view_id":9,"view_item_id":60}]""")
        respond("""[{"id":7,"title":"Season","show_id":6,"library_view_id":9}]""")
        val detail = client.details(show, preserveVerifiedShowIdentity = true)
        assertFalse(detail.toString().contains("synthetic-account"))
        client.token = "other-account"
        apiFailure(401) { client.details(detail.children.single(), preserveVerifiedShowIdentity = true,
            completionShowScope = detail.completionShowScope) }
        assertEquals(3, server.requestCount)
    }

    @Test fun completionAliasCannotOutliveItsPrivateGrant() = runBlocking {
        SpoilerAccessRegistry.clearAll()
        try {
            respond("""{"token":"spc_fixture-grant","expires_in":1800}""")
            client.unlockSpoiler("1234")
            respond("""{"id":6,"title":"Representative","type":"show","library_view_id":9,
                "view_item_id":60,"show_ids":[5,6]}""")
            respond("""[{"id":6,"title":"Representative","type":"show","library_view_id":9,"view_item_id":60}]""")
            respond("""[{"id":7,"title":"Season","show_id":6,"library_view_id":9}]""")
            val detail = client.details(show.copy(isSpoiler = true), preserveVerifiedShowIdentity = true)
            SpoilerAccessRegistry.clearAll()
            apiFailure(403) { client.details(detail.children.single(), preserveVerifiedShowIdentity = true,
                completionShowScope = detail.completionShowScope) }
            assertEquals(4, server.requestCount)
        } finally { SpoilerAccessRegistry.clearAll() }
    }

    @Test fun completionWithoutAliasPinsItsPrivateGrantAcrossShowSeasonAndProgress() = runBlocking {
        SpoilerAccessRegistry.clearAll()
        try {
            respond("""{"token":"spc_fixture-grant-a","expires_in":1800}""")
            client.unlockSpoiler("1234")
            respond("""{"id":5,"title":"Show","type":"show","library_view_id":9}""")
            respond("""[{"id":7,"title":"Season","show_id":5,"library_view_id":9}]""")
            respond("""[{"id":21,"title":"Episode","view_item_id":121,"show_id":5}]""")
            respond("{}")
            val detail = client.details(show.copy(isSpoiler = true), preserveVerifiedShowIdentity = true)
            assertNotNull(detail.completionShowScope)
            val children = client.details(detail.children.single(), preserveVerifiedShowIdentity = true,
                completionShowScope = detail.completionShowScope).children
            assertEquals(listOf(21), children.map { it.id })
            server.takeRequest() // unlock has no spoiler token
            repeat(4) { assertEquals("spc_fixture-grant-a", server.takeRequest().getHeader("X-Shyni-Spoiler")) }

            // A later grant for the same account cannot revive an old show scope.
            SpoilerAccessRegistry.clearAll()
            respond("""{"token":"spc_fixture-grant-b","expires_in":1800}""")
            client.unlockSpoiler("1234")
            apiFailure(403) { client.details(detail.children.single(), preserveVerifiedShowIdentity = true,
                completionShowScope = detail.completionShowScope) }
            assertEquals(6, server.requestCount)
        } finally { SpoilerAccessRegistry.clearAll() }
    }

    @Test fun completionAliasRejectsAccountChangeDuringCatalogueLookup() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                "/libraries/9/shows/5" -> MockResponse().setBody("""{"id":6,"title":"Representative","type":"show",
                    "library_view_id":9,"view_item_id":60,"show_ids":[5,6]}""")
                "/libraries/9/shows" -> {
                    entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
                    MockResponse().setBody("""[{"id":6,"title":"Representative","type":"show",
                        "library_view_id":9,"view_item_id":60}]""")
                }
                else -> MockResponse().setResponseCode(404).setBody("{}")
            }
        }
        val pending = async(Dispatchers.Default) {
            runCatching { client.details(show, preserveVerifiedShowIdentity = true) }.exceptionOrNull()
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            client.token = "other-account"
            release.countDown()
            val failure = pending.await()
            assertTrue(failure is ApiException)
            assertEquals(401, (failure as ApiException).status)
            assertEquals(2, server.requestCount)
        } finally { release.countDown() }
    }

    @Test fun completionSeasonRejectsAccountChangeWhileFetchingChildren() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return MockResponse().setBody("""[{"id":21,"title":"Episode","view_item_id":121}]""")
            }
        }
        val pending = async(Dispatchers.Default) {
            runCatching { client.details(season, preserveVerifiedShowIdentity = true) }.exceptionOrNull()
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            client.token = "different-account"
            release.countDown()
            val failure = pending.await()
            assertTrue(failure is ApiException)
            assertEquals(401, (failure as ApiException).status)
            assertEquals(1, server.requestCount)
        } finally { release.countDown() }
    }

    @Test fun completionSeasonRejectsRevokedPrivateGrant() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                "/spoiler/client/unlock" -> MockResponse().setBody("""{"token":"spc_fixture-grant","expires_in":1800}""")
                else -> {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    MockResponse().setBody("""[{"id":21,"title":"Episode","view_item_id":121}]""")
                }
            }
        }
        SpoilerAccessRegistry.clearAll()
        client.unlockSpoiler("1234")
        val pending = async(Dispatchers.Default) {
            runCatching { client.details(season.copy(isSpoiler = true), preserveVerifiedShowIdentity = true) }.exceptionOrNull()
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            SpoilerAccessRegistry.clearAll()
            release.countDown()
            val failure = pending.await()
            assertTrue(failure is ApiException)
            assertEquals(403, (failure as ApiException).status)
            assertEquals(2, server.requestCount)
        } finally { release.countDown(); SpoilerAccessRegistry.clearAll() }
    }

    @Test fun completionSeasonStopsProgressBatchesWhenAccountChanges() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val first = JSONArray((1..100).map { id -> JSONObject().put("id", id).put("title", "Episode $id")
            .put("view_item_id", 1000 + id) }).toString()
        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                "/libraries/9/shows/5/seasons/7/episodes" -> MockResponse().setBody(
                    if (request.requestUrl!!.queryParameter("offset") == "0") first
                    else """[{"id":101,"title":"Episode 101","view_item_id":1101}]""")
                "/playback/progress" -> {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    MockResponse().setBody("{}")
                }
                else -> MockResponse().setResponseCode(404).setBody("{}")
            }
        }
        val pending = async(Dispatchers.Default) {
            runCatching { client.details(season, preserveVerifiedShowIdentity = true) }.exceptionOrNull()
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            client.token = "other-account"
            release.countDown()
            val failure = pending.await()
            assertTrue(failure is ApiException)
            assertEquals(401, (failure as ApiException).status)
            assertEquals(3, server.requestCount)
        } finally { release.countDown() }
    }

    @Test fun authenticationAndAuthorizationFailuresNeverUseTheHeaderFallback() = runBlocking {
        for (status in listOf(401, 403)) {
            identity(status)
            apiFailure(status) { client.details(show) }
            assertEquals("/libraries/9/shows/5?fields=full", server.takeRequest().path)
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun rateLimitingWithTheSameMessageIsStillARealFailure() = runBlocking {
        identity(429)
        apiFailure(429) { client.details(show) }
        assertEquals(1, server.requestCount)
    }

    @Test fun unrelatedNotFoundAndSimilarButDifferentMessagesStillPropagate() = runBlocking {
        for (message in listOf("요청한 합성 시리즈가 없습니다.", "에피소드 정체성을 찾을 수 없습니다.")) {
            respond(JSONObject().put("detail", message).toString(), 404)
            apiFailure(404) { client.details(show) }
            server.takeRequest()
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun aHeaderTransportTimeoutIsNotMistakenForTheIdentityFailure() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        // If an incorrect fallback is attempted, let it finish so this test fails instead of hanging.
        respond("[]")
        val shortCallClient = ShyniClient(server.url("/").toString(), "synthetic-account",
            httpClient = OkHttpClient.Builder().callTimeout(500, TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build(),
            deviceId = "synthetic-device")
        val failure = apiFailure(0) { withTimeout(5_000) { shortCallClient.details(show) } }
        assertTrue("The transport cause remains available to the caller", failure.cause is IOException)
        assertTrue("A timeout must not request the season catalog", server.requestCount <= 1)
    }

    @Test fun forbiddenSeasonsAfterAnOptionalHeaderIdentityFailureStillPropagate() = runBlocking {
        identity()
        identity(403)
        apiFailure(403) { client.details(show) }
        assertEquals(2, server.requestCount)
        assertEquals("/libraries/9/shows/5?fields=full", server.takeRequest().path)
        assertEquals("/libraries/9/shows/5/seasons?platform=mobile", server.takeRequest().path)
    }

    @Test fun theAuthoritativeSeasonListCannotBeSwallowedEvenWithTheSameIdentityMessage() = runBlocking {
        identity()
        identity()
        apiFailure(404) { client.details(show) }
        assertEquals(2, server.requestCount)
    }

    @Test fun optionalProgressIdentityFailureRetainsAuthorizedEpisodesAndTheirBrowseFields() = runBlocking {
        respond("""[{"id":21,"title":"합성 회차 A","view_item_id":121,"season_number":0,"episode_number":1,
            "position_ms":12000,"completed":false,"duration_ms":60000,"summary":"회차 A 소개"},
            {"id":22,"title":"합성 회차 B","view_item_id":122,"season_number":0,"episode_number":2,
            "position_ms":59000,"completed":true,"duration_ms":60000}]""")
        identity()
        val details = client.details(season)
        assertEquals(season, details.item)
        assertEquals(listOf(21, 22), details.children.map { it.id })
        assertEquals(listOf(121, 122), details.children.map { it.viewItemId })
        assertEquals(12000L, details.children.first().resumeMs)
        assertFalse(details.children.first().watched)
        assertEquals("회차 A 소개", details.children.first().summary)
        assertTrue(details.children.last().watched)
        assertEquals(0L, details.children.last().resumeMs)
        assertTrue(details.children.all { it.showId == 5 && it.libraryId == 9 && it.type == "episode" })
        assertEquals("/libraries/9/shows/5/seasons/7/episodes?limit=100&offset=0", server.takeRequest().path)
        assertEquals("/playback/progress?item_ids=21,22&library_view_id=9", server.takeRequest().path)
    }

    @Test fun successfulMissingProgressStillClearsBrowseResumeAndWatchedState() = runBlocking {
        respond("""[{"id":21,"title":"합성 회차 A","position_ms":12000,"completed":false,"duration_ms":60000},
            {"id":22,"title":"합성 회차 B","position_ms":59000,"completed":true,"duration_ms":60000}]""")
        respond("{}")
        val episodes = client.details(season).children
        assertEquals(2, episodes.size)
        assertTrue(episodes.all { it.resumeMs == 0L && !it.watched && it.durationMs == 60000L })
    }

    @Test fun firstSuccessfulProgressChunkSurvivesASecondChunkIdentityFailure() = runBlocking {
        val firstPage = JSONArray((1..100).map { id -> JSONObject().put("id", id).put("title", "합성 회차 $id")
            .put("view_item_id", 1000 + id).put("duration_ms", 60000).put("position_ms", 3000).put("completed", id == 3) })
        respond(firstPage.toString())
        respond("""[{"id":101,"title":"합성 마지막 회차","view_item_id":1101,"position_ms":3210,
            "completed":false,"duration_ms":70000,"summary":"마지막 회차 소개"}]""")
        respond("""{"items":[{"metadata_item_id":1,"position_ms":16000,"completed":false},
            {"metadata_item_id":2,"position_ms":59000,"completed":true}]}""")
        identity()
        val episodes = client.details(season).children
        assertEquals(101, episodes.size)
        assertEquals(16000L, episodes[0].resumeMs)
        assertTrue(episodes[1].watched)
        assertEquals(0L, episodes[1].resumeMs)
        assertFalse("A successful missing record is authoritative", episodes[2].watched)
        assertEquals(0L, episodes[2].resumeMs)
        assertEquals(101, episodes.last().id)
        assertEquals(1101, episodes.last().viewItemId)
        assertEquals(3210L, episodes.last().resumeMs)
        assertFalse(episodes.last().watched)
        assertEquals(70000L, episodes.last().durationMs)
        assertEquals("마지막 회차 소개", episodes.last().summary)
        assertEquals("0", server.takeRequest().requestUrl!!.queryParameter("offset"))
        assertEquals("100", server.takeRequest().requestUrl!!.queryParameter("offset"))
        assertEquals((1..100).joinToString(","), server.takeRequest().requestUrl!!.queryParameter("item_ids"))
        assertEquals("101", server.takeRequest().requestUrl!!.queryParameter("item_ids"))
    }

    @Test fun authoritativeEpisodeListIdentityFailureStillPropagates() = runBlocking {
        identity()
        apiFailure(404) { client.details(season) }
        assertEquals("/libraries/9/shows/5/seasons/7/episodes?limit=100&offset=0", server.takeRequest().path)
        assertEquals(1, server.requestCount)
    }

    @Test fun unrelatedProgressNotFoundStillPropagates() = runBlocking {
        respond("""[{"id":21,"title":"합성 회차"}]""")
        respond("""{"detail":"일반 진행률 오류"}""", 404)
        apiFailure(404) { client.details(season) }
        assertEquals(2, server.requestCount)
    }
}
