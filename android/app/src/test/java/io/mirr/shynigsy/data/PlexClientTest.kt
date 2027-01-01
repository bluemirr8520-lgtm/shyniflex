package io.mirr.shynigsy.data

import io.mirr.shynigsy.player.verifiedCreditsNextEpisode
import io.mirr.shynigsy.player.EpisodeStep
import io.mirr.shynigsy.player.episodeFailure
import io.mirr.shynigsy.player.prepareNextEpisode
import io.mirr.shynigsy.player.resolveContinuousEpisode
import io.mirr.shynigsy.player.continuousPlaybackTarget
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException

class PlexClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: PlexClient
    private val token = "fixture-token"

    @Before fun start() {
        server = MockWebServer().apply { start() }
        client = PlexClient(server.url("/plex").toString(), token, "fixture-device")
    }

    @After fun stop() = server.shutdown()

    private fun container(key: String, vararg rows: JSONObject, total: Int? = null) {
        val data = JSONObject().put(key, JSONArray(rows.toList())).put("size", rows.size)
        total?.let { data.put("totalSize", it) }
        server.enqueue(MockResponse().setBody(JSONObject().put("MediaContainer", data).toString()))
    }

    private fun episode(id: Int, season: Int, index: Int): JSONObject {
        val parent = 500 + season
        val part = JSONObject().put("id", 1000 + id).put("key", "/library/parts/${1000 + id}/video.mkv")
        val media = JSONObject().put("container", "mkv").put("Part", JSONArray().put(part)).put("videoCodec", "hevc")
        return JSONObject().put("ratingKey", id.toString()).put("type", "episode").put("title", "Episode $index")
            .put("librarySectionID", 9).put("index", index).put("parentIndex", season)
            .put("parentRatingKey", parent).put("grandparentRatingKey", 500).put("grandparentTitle", "Show")
            .put("duration", 600000).put("viewOffset", 62000).put("Media", JSONArray().put(media))
    }

    @Test fun sectionsAuthorizeWithHeadersAndPaginationUsesServerTotal() = runBlocking {
        container("Directory",
            JSONObject("""{"type":"show","title":"Series","key":"9"}"""),
            JSONObject("""{"type":"artist","title":"Music","key":"5"}"""))
        val library = client.libraries().single()
        assertEquals(Library(9, "Series", "tv"), library)
        server.takeRequest().let {
            assertEquals("/plex/library/sections", it.path)
            assertEquals(token, it.getHeader("X-Plex-Token"))
            assertEquals("fixture-device", it.getHeader("X-Plex-Client-Identifier"))
            assertEquals("PLEXMINI", it.getHeader("X-Plex-Product"))
        }
        container("Metadata", JSONObject("""{"ratingKey":"42","type":"show","title":"Series","thumb":"/library/metadata/42/thumb"}"""),
            JSONObject("""{"ratingKey":"43","type":"collection","title":"Collection"}"""), total = 347)
        val page = client.page(library, 60)
        assertEquals(347, page.total)
        assertEquals(62, page.nextOffset)
        assertEquals(server.url("/plex/library/metadata/42/thumb").toString(), page.items.single().poster)
        server.takeRequest().requestUrl!!.let {
            assertEquals("60", it.queryParameter("X-Plex-Container-Start"))
            assertEquals("60", it.queryParameter("X-Plex-Container-Size"))
            assertEquals("2", it.queryParameter("type"))
        }
    }

    @Test fun seasonListKeepsEpisodeAirDateStillAndPlayableVersionResolution() = runBlocking {
        val row = episode(80, 1, 1).put("thumb", "/library/metadata/80/thumb")
            .put("grandparentThumb", "/library/metadata/500/thumb").put("originallyAvailableAt", "2026-11-19")
        row.getJSONArray("Media").getJSONObject(0).put("videoResolution", "4k")
        container("Metadata", row)
        val item = client.children(MediaItem(501, 9, "Season 1", "season")).single()
        assertEquals(1, item.episodeNumber)
        assertEquals("2026-11-19", item.releaseDate)
        assertEquals("4K", item.resolutionLabel)
        assertEquals(server.url("/plex/library/metadata/80/thumb").toString(), item.thumbnail)
        assertEquals(server.url("/plex/library/metadata/500/thumb").toString(), item.poster)
    }

    @Test fun seasonCountIncludesSubsequentChildrenWhenServerOmitsPagingMetadata() = runBlocking {
        val first = (1..100).map { episode(1000 + it, 1, it) }.toTypedArray()
        container("Metadata", *first)
        container("Metadata", first.last(), episode(1101, 1, 101))
        val children = client.children(MediaItem(501, 9, "Season 1", "season"))
        assertEquals((1..101).toList(), children.map { it.episodeNumber })
        server.takeRequest()
        assertEquals("100", server.takeRequest().requestUrl?.queryParameter("X-Plex-Container-Start"))
    }

    @Test fun continueWatchingReadsTheMatchingHubAndSupportsOlderServers() = runBlocking {
        container("Hub",
            JSONObject().put("hubIdentifier", "home.ondeck").put("Metadata", JSONArray().put(episode(70, 1, 7))),
            JSONObject().put("hubIdentifier", "home.continue").put("Metadata", JSONArray().put(episode(80, 1, 8))))
        assertEquals(80, client.continueWatching().single().id)
        assertEquals("/plex/hubs/continueWatching", server.takeRequest().requestUrl!!.encodedPath)
        server.enqueue(MockResponse().setResponseCode(404))
        container("Metadata", episode(55, 1, 5))
        assertEquals(55, client.continueWatching().single().id)
        server.takeRequest()
        assertEquals("/plex/library/onDeck", server.takeRequest().requestUrl!!.encodedPath)
    }

    @Test fun libraryOptionsApplyToTheServerBeforePagination() = runBlocking {
        val library = Library(9, "Series", "tv")
        val term = "서울 & 부산"
        container("Metadata", episode(70, 1, 7), total = 100)
        val result = client.page(library, 60, 12, LibraryContentType.EPISODES, LibrarySort.TITLE_DESC,
            LibraryWatchFilter.IN_PROGRESS, term)
        assertEquals(61, result.nextOffset)
        assertEquals(100, result.total)
        val url = server.takeRequest().requestUrl!!
        assertEquals("/plex/library/sections/9/all", url.encodedPath)
        assertEquals("60", url.queryParameter("X-Plex-Container-Start"))
        assertEquals("12", url.queryParameter("X-Plex-Container-Size"))
        assertEquals("4", url.queryParameter("type"))
        assertEquals("titleSort:desc", url.queryParameter("sort"))
        assertEquals("1", url.queryParameter("inProgress"))
        assertEquals(term, url.queryParameter("title"))

        container("Metadata")
        client.page(library, limit = 12, sort = LibrarySort.LATEST_EPISODE)
        assertEquals("episode.addedAt:desc", server.takeRequest().requestUrl!!.queryParameter("sort"))
    }

    @Test fun selectedOriginalVersionSurvivesPlaybackPreparation() = runBlocking {
        val row = episode(50, 1, 2)
        val media = row.getJSONArray("Media")
        media.getJSONObject(0).put("videoResolution", "720")
        media.put(JSONObject().put("videoResolution", "4k").put("container", "mp4")
            .put("Part", JSONArray().put(JSONObject().put("id", 99).put("key", "/library/parts/99/film.mp4"))))
        row.put("Country", JSONArray().put(JSONObject().put("tag", "South Korea")))
        container("Metadata", row)
        val info = client.itemInfo(MediaItem(50, 9, "Example", "episode"))
        assertEquals(listOf("720p", "2160p"), info.versions.map { it.resolution })
        assertEquals(listOf("South Korea"), info.item.productionCountries)
        container("Metadata", row)
        val spec = client.playback(info.item, selectedPartId = 99)
        assertEquals(99, spec.partId)
        assertEquals(99, spec.sourceItem?.playbackPartId)
        assertEquals(server.url("/plex/library/parts/99/film.mp4").toString(), spec.url)
        container("Metadata", row)
        assertTrue(runCatching { client.playback(info.item, selectedPartId = 501) }.exceptionOrNull() is IOException)
    }

    @Test fun autoNextRecoversExactEpisodeAndParentsFromLocalMetadataKeys() = runBlocking {
        fun sparse(id: Int, index: Int) = episode(id, 2, index).apply {
            remove("ratingKey"); remove("grandparentRatingKey"); remove("parentRatingKey"); remove("parentIndex")
            put("key", "/library/metadata/$id")
            put("parentKey", "/library/metadata/502/children")
            put("grandparentKey", "/library/metadata/500")
        }
        val first = sparse(84, 1)
        val second = sparse(85, 2)
        container("Metadata", first)
        val spec = client.playback(requireNotNull(client.mediaItem(first, 9)))
        assertEquals(500, spec.viewItemId)
        container("Metadata", JSONObject("""{"key":"/library/metadata/502/children","type":"season","title":"S2","index":2}"""))
        container("Metadata", first, second)
        val target = requireNotNull(continuousPlaybackTarget(true, spec, client.neighbors(spec, includePrevious = false)))
        assertEquals(85, target.id)
        assertEquals(1085, target.navigationPartId)
        container("Metadata", second)
        val next = client.playback(target, fromStart = true)
        assertEquals(500, next.viewItemId)
        assertEquals(0L, next.resumeMs)
        assertEquals(2, next.sourceItem?.episodeNumber)
        assertEquals(listOf("/plex/library/metadata/84", "/plex/library/metadata/500/children",
            "/plex/library/metadata/502/children", "/plex/library/metadata/85"),
            List(4) { server.takeRequest().requestUrl!!.encodedPath })
    }

    @Test fun metadataFallbackRejectsForeignAndMalformedPathsAndRespectsExplicitIds() {
        val row = episode(84, 2, 1).apply { remove("ratingKey") }
        for (key in listOf("https://foreign.test/library/metadata/84", "//host/library/metadata/84",
            "/library/metadata/084", "/library/metadata/84?x=1", "/library/metadata/84/children",
            "/library/metadata/%38%34", "/library/metadata/2147483648", "/library/metadata/0")) {
            assertNull(client.mediaItem(row.put("key", key), 9))
        }
        row.put("key", "/library/metadata/84").put("ratingKey", 0)
        assertNull(client.mediaItem(row, 9))
        row.put("ratingKey", 85).put("grandparentKey", "/library/metadata/999")
        assertEquals(85, client.mediaItem(row, 9)?.id)
        assertEquals(500, client.mediaItem(row, 9)?.showId)
        row.remove("grandparentRatingKey")
        row.put("grandparentKey", "https://foreign.test/library/metadata/500")
        assertNull(client.mediaItem(row, 9)?.showId)
        assertEquals(0, server.requestCount)
    }

    @Test fun autoNextSkipsAnotherEditionOfTheSameEpisodeButManualNextKeepsIt() = runBlocking {
        val first = episode(84, 2, 1)
        container("Metadata", first)
        val spec = client.playback(requireNotNull(client.mediaItem(first, 9)))
        container("Metadata", JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}"""))
        container("Metadata", first, episode(85, 2, 1), episode(86, 2, 2))
        val neighbors = client.neighbors(spec)
        assertEquals(85, neighbors.next?.id)
        assertEquals(86, continuousPlaybackTarget(true, spec, neighbors)?.id)
    }

    @Test fun continuousPlaybackFindsNextEpisodeWhenBothHaveTwoVersions() = runBlocking {
        fun withSecondVersion(row: JSONObject, partId: Int): JSONObject = row.apply {
            getJSONArray("Media").put(JSONObject().put("container", "mkv").put("videoResolution", "4k")
                .put("Part", JSONArray().put(JSONObject().put("id", partId)
                    .put("key", "/library/parts/$partId/alternate.mkv"))))
        }
        val first = withSecondVersion(episode(84, 2, 1), 2084)
        val second = withSecondVersion(episode(85, 2, 2), 2085)
        val listed = requireNotNull(client.mediaItem(first, 9))
        container("Metadata", first)
        val original = client.playback(listed, selectedPartId = 2084)
        assertEquals(2084, original.partId)
        assertEquals(2084, original.sourceItem?.playbackPartId)
        assertEquals("4K", original.sourceItem?.resolutionLabel)

        container("Metadata", JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}"""))
        container("Metadata", first, second)
        val target = requireNotNull(continuousPlaybackTarget(true, original, client.neighbors(original, includePrevious = false)))
        assertEquals(85, target.id)
        assertEquals(2085, target.navigationPartId)

        container("Metadata", second)
        val nextPlayback = client.preparePlayback(target, null, true, { PlaybackNetwork.WIFI }, original)
        assertEquals(85, nextPlayback.itemId)
        assertEquals(2085, nextPlayback.partId)
        assertEquals(0L, nextPlayback.resumeMs)
        assertEquals("4K", nextPlayback.sourceItem?.resolutionLabel)
        assertEquals(4, server.requestCount)
    }

    private fun edition(row: JSONObject, partId: Int, resolution: String, accessible: Boolean = true) {
        row.getJSONArray("Media").put(JSONObject().put("videoResolution", resolution)
            .put("Part", JSONArray().put(JSONObject().put("id", partId)
                .put("key", "/library/parts/$partId/edition.mkv").put("accessible", accessible))))
    }

    @Test fun nearestEditionUsesPlayerDimensionsWhenMetadataIsMissingAndNeverSelectsALaterPart() = runBlocking {
        val first = episode(84, 2, 1)
        container("Metadata", first)
        val previous = client.playback(requireNotNull(client.mediaItem(first, 9)))
        assertNull(previous.sourceItem?.resolutionLabel)
        val second = episode(85, 2, 2)
        edition(second, 2001, "4k")
        edition(second, 2002, "1440")
        edition(second, 2003, "720")
        edition(second, 2004, "1080", accessible = false)
        // The inaccessible first file disqualifies the second Part even if its resolution is exact.
        second.getJSONArray("Media").getJSONObject(4).getJSONArray("Part")
            .put(JSONObject().put("id", 2005).put("key", "/library/parts/2005/disc2.mkv"))
        val item = requireNotNull(client.mediaItem(second, 9))
        val api = PlexPlayerServer(server.url("/plex").toString(), token, "fixture-device")
        container("Metadata", second)
        val nearest = api.prepareContinuousEpisode(item, previous, 1920, 1080) { PlaybackNetwork.WIFI }
        assertEquals(2003, nearest.partId) // 720p and 1440p are equally far from 1080p.
        assertEquals("720p", nearest.sourceItem?.resolutionLabel)
        container("Metadata", second)
        assertEquals(2002, api.prepareContinuousEpisode(item, previous, 2560, 1400) { PlaybackNetwork.WIFI }.partId)
        container("Metadata", second)
        assertEquals(1085, api.prepareContinuousEpisode(item, previous) { PlaybackNetwork.WIFI }.partId)
        container("Metadata", second)
        val explicit = client.preparePlayback(item, 2001, true, { PlaybackNetwork.WIFI }, nearest)
        assertEquals(2001, explicit.partId)
        assertEquals("4K", explicit.sourceItem?.resolutionLabel)
    }

    @Test fun alternateRowsNeverSkipAnEpisodeForABetterResolution() = runBlocking {
        fun at(id: Int, index: Int, height: Int) = episode(id, 2, index).apply {
            getJSONArray("Media").getJSONObject(0).put("height", height)
        }
        val first = at(84, 1, 1080)
        container("Metadata", first)
        val previous = client.playback(requireNotNull(client.mediaItem(first, 9)))
        val season = JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}""")
        container("Metadata", season)
        container("Metadata", first, at(85, 2, 2160), at(86, 2, 720), at(87, 3, 1080))
        val neighbors = client.neighbors(previous)
        assertEquals(85, neighbors.next?.id)
        assertEquals(86, continuousPlaybackTarget(true, previous, neighbors)?.id)
        assertFalse(neighbors.finalEpisode)
        container("Metadata", season)
        container("Metadata", first, at(85, 2, 2160), at(86, 2, 1080).apply { remove("Media") })
        container("Metadata", at(86, 2, 1080))
        val compact = client.neighbors(previous, includePrevious = false)
        assertEquals(86, continuousPlaybackTarget(true, previous, compact)?.id)
        container("Metadata", season)
        container("Metadata", first, at(88, 1, 720))
        assertTrue(client.neighbors(previous, includePrevious = false).finalEpisode)
        container("Metadata", season)
        container("Metadata", at(88, 1, 720))
        assertFalse(client.neighbors(previous, includePrevious = false).finalEpisode)
    }

    @Test fun hiddenSeasonsAndMissingSeasonHintsStillRequireExactShowAndEpisode() = runBlocking {
        val first = episode(84, 2, 1).apply { remove("parentIndex"); remove("parentRatingKey") }
        container("Metadata", first)
        val previous = client.playback(requireNotNull(client.mediaItem(first, 9)))
        val current = episode(84, 2, 1)
        val next = episode(85, 2, 2)
        container("Metadata", next, current)
        assertEquals(85, continuousPlaybackTarget(true, previous, client.neighbors(previous, false))?.id)
        val season = JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}""")
        container("Metadata", season)
        container("Metadata", current, next)
        assertEquals(85, continuousPlaybackTarget(true, previous, client.neighbors(previous, false))?.id)
        repeat(3) { server.takeRequest() }
        assertEquals("/plex/library/metadata/500/allLeaves", server.takeRequest().requestUrl!!.encodedPath)
        container("Metadata", season)
        container("Metadata", current.put("grandparentRatingKey", 777), next)
        val rejected = client.neighbors(previous, false)
        assertNull(continuousPlaybackTarget(true, previous, rejected))
        assertFalse(rejected.finalEpisode)
    }

    // Serve the same metadata to both the episode list and the playback decision.
    private fun episodeRoutes(vararg entries: Pair<String, List<JSONObject>>) {
        val routes = entries.toMap()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath.removePrefix("/plex/library/metadata/")
                val rows = routes[path] ?: return MockResponse().setResponseCode(404)
                val data = JSONObject().put("Metadata", JSONArray(rows)).put("size", rows.size)
                return MockResponse().setBody(JSONObject().put("MediaContainer", data).toString())
            }
        }
    }

    @Test fun threeSingleFileEpisodesPrepareConsecutivelyAndStopAtTheFinale() = runBlocking {
        val first = episode(84, 2, 1)
        val second = episode(85, 2, 2)
        val third = episode(86, 2, 3)
        episodeRoutes(
            "84" to listOf(first), "85" to listOf(second), "86" to listOf(third),
            "500/children" to listOf(first, second, third),
        )
        val api = PlexPlayerServer(server.url("/plex").toString(), token, "fixture-device")
        suspend fun advance(previous: PlaybackSpec) = prepareNextEpisode(previous, null, { true },
            lookup = { api.continuousPlaybackNeighbors(previous) },
            retry = { throw it }) { target ->
            api.prepareContinuousEpisode(target, previous, 1920, 1080) { PlaybackNetwork.WIFI }
        }
        var previous = api.playback(requireNotNull(client.mediaItem(first, 9)))
        for (offset in 1..2) {
            previous = requireNotNull(advance(previous))
            assertEquals(84 + offset, previous.itemId)
            assertEquals(1084 + offset, previous.partId)
            assertEquals(1 + offset, previous.sourceItem?.episodeNumber)
            assertEquals(0L, previous.resumeMs)
        }
        assertNull(advance(previous))
    }

    @Test fun nextEpisodeMetadataRefusalRemainsAPreparationError() = runBlocking {
        val first = episode(84, 2, 1)
        val next = episode(85, 2, 2)
        val api = PlexPlayerServer(server.url("/plex").toString(), token, "fixture-device")
        container("Metadata", first)
        val current = api.playback(requireNotNull(client.mediaItem(first, 9)))
        container("Metadata", first, next)
        server.enqueue(MockResponse().setResponseCode(403).setBody("sensitive test body"))
        var reason: String? = null
        val prepared = prepareNextEpisode(current, null, { true },
            lookup = { api.continuousPlaybackNeighbors(current) },
            retry = { reason = episodeFailure(EpisodeStep.PREPARE, it).code; false }) {
            api.prepareContinuousEpisode(it, current, 1920, 1080) { PlaybackNetwork.WIFI }
        }
        assertNull(prepared)
        assertEquals("HTTP_403", reason)
        assertEquals(3, server.requestCount)
    }

    @Test fun diagnosticsNeverExposeResponseContent() {
        val code = episodeFailure(EpisodeStep.PREPARE,
            ApiException("재생 준비 · 재생 티켓 발급: https://fixture.invalid/?token=PRIVATE", 403))
        assertEquals("HTTP_403", code.code)
        assertFalse(code.display.contains("PRIVATE"))
        val error = java.io.IOException("token=PRIVATE", java.net.SocketTimeoutException())
        assertEquals("TIMEOUT", episodeFailure(
            EpisodeStep.LOOKUP, error).code)
        val noFrame = episodeFailure(EpisodeStep.START, null)
        assertEquals("NO_FRAME", noFrame.code)
    }

    private suspend fun nextFromSparseListing(missing: String?, useLeaves: Boolean, detail: JSONObject) {
        val current = episode(84, 2, 1)
        val listed = episode(85, 2, 2).apply { if (missing != null) remove(missing) }
        val rows = listOf(current, listed)
        episodeRoutes(
            "84" to listOf(current), "85" to listOf(detail),
            "500/children" to if (useLeaves) emptyList() else rows,
            "500/allLeaves" to rows,
        )
        val previous = client.playback(requireNotNull(client.mediaItem(current, 9)))
        val next = requireNotNull(resolveContinuousEpisode(previous, null, { true }) {
            client.neighbors(previous, includePrevious = false)
        })
        assertEquals(85, next.id)
        assertEquals(9, next.libraryId)
        assertEquals(500, next.showId)
        assertEquals("/library/metadata/502/children", next.folderKey)
        assertEquals(2, next.seasonNumber)
        assertEquals(2, next.episodeNumber)
        assertEquals(1085, next.navigationPartId)
        if (missing == null) {
            assertEquals(2, server.requestCount)
        } else {
            val paths = List(server.requestCount) { server.takeRequest().requestUrl!!.encodedPath }
            assertTrue("Missing number requires authoritative detail", "/plex/library/metadata/85" in paths)
        }
    }

    @Test fun continuousPlaybackAcceptsCompleteDirectEpisodeRows() = runBlocking {
        nextFromSparseListing(null, false, episode(85, 2, 2))
    }

    @Test fun continuousPlaybackRecoversMissingSeasonFromDirectEpisodeDetail() = runBlocking {
        nextFromSparseListing("parentIndex", false, episode(85, 2, 2))
    }

    @Test fun continuousPlaybackRecoversMissingNumberFromAllLeavesEpisodeDetail() = runBlocking {
        nextFromSparseListing("index", true, episode(85, 2, 2))
    }

    @Test fun continuousPlaybackRecoversMissingShowOnlyFromTheSameEpisodeDetail() = runBlocking {
        nextFromSparseListing("grandparentRatingKey", false, episode(85, 2, 2))
    }

    @Test fun continuousPlaybackResolvesMissingSeasonNumberInSeasonChildrenBeforeSkippingAhead() = runBlocking {
        val current = episode(84, 2, 1)
        val season = JSONObject("""{"ratingKey":502,"type":"season","title":"S2"}""")
        val compact = episode(85, 2, 2).apply {
            remove("parentIndex"); remove("grandparentRatingKey"); remove("Media")
        }
        episodeRoutes(
            "84" to listOf(current), "85" to listOf(episode(85, 2, 2)),
            "500/children" to listOf(season),
            "502/children" to listOf(current, compact, episode(86, 2, 3)),
        )
        val previous = client.playback(requireNotNull(client.mediaItem(current, 9)))
        val next = requireNotNull(resolveContinuousEpisode(previous, null, { true }) {
            client.neighbors(previous, includePrevious = false)
        })
        assertEquals(85, next.id)
        assertEquals(1085, next.navigationPartId)
        assertEquals(4, server.requestCount)
        val playback = client.preparePlayback(next, null, true, { PlaybackNetwork.WIFI }, previous)
        assertEquals(1085, playback.partId)
        assertEquals(0L, playback.resumeMs)
    }

    @Test fun continuousPlaybackRejectsConflictingSparseEpisodeDetails() = runBlocking {
        val current = episode(84, 2, 1)
        val listed = episode(85, 2, 2).apply { remove("index") }
        for ((field, value) in listOf("ratingKey" to 86, "parentRatingKey" to 503,
            "grandparentRatingKey" to 501, "librarySectionID" to 10, "parentIndex" to 3)) {
            episodeRoutes(
                "84" to listOf(current), "85" to listOf(episode(85, 2, 2).put(field, value)),
                "500/children" to listOf(current, listed),
            )
            val previous = client.playback(requireNotNull(client.mediaItem(current, 9)))
            val result = try {
                client.neighbors(previous, includePrevious = false)
            } catch (_: IOException) {
                // A missing or contradictory identity may also fail the lookup explicitly.
                continue
            }
            assertNull("Conflicting $field", continuousPlaybackTarget(true, previous, result))
            assertFalse("An unresolved episode is not a finale", result.finalEpisode)
        }
    }

    @Test fun unresolvedSingleEpisodeCannotSkipToTheFollowingNumberOrMaskServerFailure() = runBlocking {
        val current = episode(84, 2, 1)
        val compact = episode(85, 2, 2).apply { remove("index") }
        container("Metadata", current)
        val previous = client.playback(requireNotNull(client.mediaItem(current, 9)))
        container("Metadata", current, compact, episode(86, 2, 3))
        container("Metadata", compact)
        assertTrue(runCatching { client.neighbors(previous, false) }.exceptionOrNull() is IOException)
        container("Metadata", current, compact, episode(86, 2, 3))
        server.enqueue(MockResponse().setResponseCode(403))
        val failure = runCatching { client.neighbors(previous, false) }.exceptionOrNull()
        assertEquals(403, (failure as? PlexRequestException)?.status)
    }

    @Test fun continuousPlaybackAdvancesFrom91To93When92IsAbsentFromSeason() = runBlocking {
        val current = episode(84, 2, 91)
        val next = episode(85, 2, 93)
        val season = JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}""")
        episodeRoutes(
            "84" to listOf(current), "85" to listOf(next),
            "500/children" to listOf(season),
            "502/children" to listOf(episode(86, 2, 94), current, next),
        )
        val previous = client.playback(requireNotNull(client.mediaItem(current, 9)))
        val target = requireNotNull(resolveContinuousEpisode(previous, null, { true }) {
            client.neighbors(previous, includePrevious = false)
        })
        assertEquals(93, target.episodeNumber)
        assertEquals(3, server.requestCount)
        val prepared = client.preparePlayback(target, null, true, { PlaybackNetwork.WIFI }, previous)
        assertEquals(1085, prepared.partId)
        assertEquals(93, prepared.sourceItem?.episodeNumber)
        assertEquals(0L, prepared.resumeMs)
    }

    @Test fun seasonChildrenWithEveryEpisodeIndexMissingStillResolveBeyondEightRows() = runBlocking {
        val season = JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}""")
        val episodes = (1..10).map { episode(80 + it, 2, it) }
        val compact = episodes.map { JSONObject(it.toString()).apply { remove("index") } }
        container("Metadata", episodes[8])
        val previous = client.playback(requireNotNull(client.mediaItem(episodes[8], 9)))
        container("Metadata", season)
        container("Metadata", *compact.toTypedArray())
        episodes.forEach { container("Metadata", it) }
        val next = continuousPlaybackTarget(true, previous, client.neighbors(previous, includePrevious = false))
        assertEquals(10, next?.episodeNumber)
        assertEquals(1090, next?.navigationPartId)
        assertEquals(13, server.requestCount)
    }

    @Test fun searchEncodesTheTermAndKeepsLocalVideoResultsInServerOrder() = runBlocking {
        assertTrue(client.search("  ").isEmpty())
        assertEquals(0, server.requestCount)
        val show = JSONObject("""{"ratingKey":"11","type":"show","title":"Show","key":"/library/metadata/11/children"}""")
        val movie = JSONObject("""{"ratingKey":"12","type":"movie","title":"Movie","key":"/library/metadata/12"}""")
        val remote = JSONObject("""{"ratingKey":"13","type":"movie","title":"Remote","key":"https://other.invalid/library/metadata/13"}""")
        val artist = JSONObject("""{"ratingKey":"14","type":"artist","title":"Artist"}""")
        container("Hub", JSONObject().put("Directory", JSONArray().put(show).put(artist)),
            JSONObject().put("Metadata", JSONArray().put(movie).put(remote)),
            JSONObject().put("Video", JSONArray().put(episode(55, 1, 2)).put(movie)))
        val term = "서울 & LA + 100%"
        assertEquals(listOf(11, 12, 55), client.search(" $term ").map { it.id })
        val url = server.takeRequest().requestUrl!!
        assertEquals("/plex/hubs/search", url.encodedPath)
        assertEquals(term, url.queryParameter("query"))
        assertNull(url.queryParameter("X-Plex-Token"))
    }

    @Test fun authenticatedMediaHasNoSavedTokenAndTimelineUsesEpisodeIdentity() = runBlocking {
        val row = episode(50, 1, 2).put("Marker", JSONArray("""[{"type":"credits","startTimeOffset":500000,"endTimeOffset":550000}]"""))
        val streams = JSONArray("""[
            {"id":20,"streamType":2,"selected":true,"index":1,"codec":"aac","languageCode":"kor"},
            {"id":30,"streamType":3,"selected":true,"codec":"srt","key":"/library/streams/30?X-Plex-Token=secret","languageCode":"kor"},
            {"id":31,"streamType":3,"codec":"srt","key":"https://elsewhere.invalid/subtitle"}
        ]""")
        row.getJSONArray("Media").getJSONObject(0).getJSONArray("Part").getJSONObject(0).put("Stream", streams)
        container("Metadata", row)
        val spec = client.playback(MediaItem(50, 9, "Episode", "episode"))
        assertEquals(500, spec.viewItemId)
        assertEquals(1050, spec.partId)
        assertEquals(62000L, spec.resumeMs)
        assertEquals(600000L, spec.durationMs)
        assertEquals(1, spec.markers.size)
        assertEquals("mkv", spec.sourceContainer)
        assertEquals("hevc", spec.sourceVideoCodec)
        assertEquals("aac", spec.selectedAudioCodec)
        assertEquals(30, spec.selectedSubtitleId)
        assertEquals(server.url("/plex/library/streams/30").toString(), spec.subtitles.single().url)
        assertEquals(token, client.headersFor(spec.url)["X-Plex-Token"])
        assertTrue(client.headersFor(server.url("/outside").toString()).isEmpty())
        assertTrue(client.headersFor("https://elsewhere.invalid/path").isEmpty())
        assertFalse(spec.toJson().contains(token))
        assertFalse(spec.toJson().contains("secret"))
        assertFalse(spec.toJson().contains("X-Plex-Token"))
        server.takeRequest()
        server.enqueue(MockResponse())
        client.timeline(spec, 80000, 600000, "stopped")
        server.takeRequest().requestUrl!!.let {
            assertEquals("/plex/:/timeline", it.encodedPath)
            assertEquals("50", it.queryParameter("ratingKey"))
            assertEquals("/library/metadata/50", it.queryParameter("key"))
            assertEquals("80000", it.queryParameter("time"))
            assertEquals("stopped", it.queryParameter("state"))
            assertEquals(spec.sessionId, it.queryParameter("X-Plex-Session-Identifier"))
        }
        server.enqueue(MockResponse())
        client.setWatched(spec.itemId, true)
        assertEquals("/plex/:/scrobble", server.takeRequest().requestUrl!!.encodedPath)
    }

    @Test fun creditsAndContinuousPlaybackAdvanceAcrossSeasons() = runBlocking {
        val last = episode(80, 1, 10)
        container("Metadata", last)
        val spec = client.playback(MediaItem(80, 9, "Finale", "episode"))
        container("Metadata", JSONObject("""{"ratingKey":501,"type":"season","title":"Season 1","index":1}"""),
            JSONObject("""{"ratingKey":502,"type":"season","title":"Season 2","index":2}"""))
        container("Metadata", episode(79, 1, 9), last)
        container("Metadata", episode(85, 2, 1))
        val neighbors = client.neighbors(spec)
        assertEquals(79, neighbors.previous?.id)
        assertEquals(85, verifiedCreditsNextEpisode(spec, neighbors)?.id)
    }

    @Test fun sparseChildrenAndPlaybackRetainTheSeriesNameFromTheShow() = runBlocking {
        val show = MediaItem(500, 9, "작품 제목", "show")
        container("Metadata", JSONObject("""{"ratingKey":502,"type":"season","title":"시즌 2","index":2}"""))
        val season = client.children(show).single()
        val row = episode(85, 2, 2).apply {
            remove("grandparentTitle"); remove("grandparentRatingKey"); remove("parentIndex")
        }
        container("Metadata", row)
        val listed = client.children(season).single()
        container("Metadata", row)
        val playing = client.playback(listed)
        assertEquals("작품 제목", playing.controllerTitle)
        assertEquals(2, playing.sourceItem?.seasonNumber)
        assertEquals(2, playing.sourceItem?.episodeNumber)
    }

    @Test fun autoNextUsesKnownSeasonAndKeepsIdentityWhenPlexOmitsRepeatedParentFields() = runBlocking {
        val first = episode(84, 2, 1).apply { remove("parentIndex") }
        container("Metadata", first)
        val original = client.playback(MediaItem(84, 9, "First", "episode"))
        val seasonOne = JSONObject("""{"ratingKey":501,"type":"season","title":"S1","index":1}""")
        val seasonTwo = JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}""")
        container("Metadata", seasonOne, seasonTwo)
        val next = episode(85, 2, 2).apply {
            remove("parentRatingKey"); remove("grandparentRatingKey"); remove("parentIndex"); remove("grandparentTitle")
        }
        container("Metadata", first, next)
        val neighbors = client.neighbors(original, includePrevious = false)
        val target = requireNotNull(continuousPlaybackTarget(true, original, neighbors))
        assertEquals(85, target.id)
        assertNull(neighbors.previous)
        assertEquals(3, server.requestCount)
        assertEquals("/plex/library/metadata/84", server.takeRequest().requestUrl!!.encodedPath)
        assertEquals("/plex/library/metadata/500/children", server.takeRequest().requestUrl!!.encodedPath)
        assertEquals("/plex/library/metadata/502/children", server.takeRequest().requestUrl!!.encodedPath)
        container("Metadata", next)
        val nextPlayback = client.playback(target)
        assertEquals(500, nextPlayback.viewItemId)
        assertEquals("Show", nextPlayback.controllerTitle)
        assertEquals(2, nextPlayback.sourceItem?.seasonNumber)
        assertEquals(server.url("/plex/library/parts/1085/video.mkv").toString(), nextPlayback.url)
    }

    @Test fun episodeDetailsPreserveListedParentWhenMetadataOmitsItForContinuousPlayback() = runBlocking {
        val listed = requireNotNull(client.mediaItem(episode(84, 2, 1), 9))
        val sparse = episode(84, 2, 1).apply {
            remove("grandparentRatingKey"); remove("parentRatingKey"); remove("parentIndex")
        }
        container("Metadata", sparse)
        val displayed = client.itemInfo(listed).item
        assertEquals(500, displayed.showId)
        assertEquals(500, displayed.viewItemId)
        assertEquals(2, displayed.seasonNumber)
        assertEquals("/library/metadata/502/children", displayed.folderKey)

        container("Metadata", sparse)
        val original = client.playback(displayed)
        container("Metadata", JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}"""))
        val next = episode(85, 2, 2).apply {
            remove("grandparentRatingKey"); remove("parentRatingKey"); remove("parentIndex")
        }
        container("Metadata", sparse, next)
        assertEquals(85, continuousPlaybackTarget(true, original, client.neighbors(original, includePrevious = false))?.id)
    }

    @Test fun episodeDetailsRejectConflictingListedParentContext() = runBlocking {
        val listed = requireNotNull(client.mediaItem(episode(84, 2, 1), 9)).copy(showId = 999, viewItemId = 999)
        container("Metadata", episode(84, 2, 1))
        val updated = client.itemInfo(listed).item
        assertEquals(500, updated.showId)
        assertEquals(500, updated.viewItemId)
    }

    @Test fun autoNextFindsEpisodeInVerifiedSeasonWhenStoredParentKeyIsStale() = runBlocking {
        val stale = episode(84, 2, 1).put("parentRatingKey", 999)
        container("Metadata", stale)
        val spec = client.playback(MediaItem(84, 9, "First", "episode"))
        container("Metadata", JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}"""))
        container("Metadata", episode(84, 2, 1), episode(85, 2, 2))
        assertEquals(85, continuousPlaybackTarget(true, spec, client.neighbors(spec, includePrevious = false))?.id)
    }

    @Test fun staleParentFallbackNeverAcceptsASeasonWithoutTheExactCurrentEpisode() = runBlocking {
        val stale = episode(84, 2, 1).put("parentRatingKey", 999)
        container("Metadata", stale)
        val spec = client.playback(MediaItem(84, 9, "First", "episode"))
        container("Metadata", JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}"""))
        container("Metadata", episode(84, 2, 1).put("grandparentRatingKey", 999), episode(85, 2, 2))
        assertNull(continuousPlaybackTarget(true, spec, client.neighbors(spec, includePrevious = false)))
    }

    @Test fun autoNextChecksSeasonHintIfStaleParentStillNamesAnotherSeason() = runBlocking {
        val stale = episode(84, 2, 1).put("parentRatingKey", 501)
        container("Metadata", stale)
        val spec = client.playback(MediaItem(84, 9, "First", "episode"))
        container("Metadata", JSONObject("""{"ratingKey":501,"type":"season","title":"S1","index":1}"""),
            JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}"""))
        container("Metadata", episode(79, 1, 9))
        container("Metadata", episode(84, 2, 1), episode(85, 2, 2))
        assertEquals(85, continuousPlaybackTarget(true, spec, client.neighbors(spec, includePrevious = false))?.id)
    }

    @Test fun autoNextRejectsAmbiguousEpisodePresentInTwoCandidateSeasons() = runBlocking {
        val stale = episode(84, 2, 1).put("parentRatingKey", 501)
        container("Metadata", stale)
        val spec = client.playback(MediaItem(84, 9, "First", "episode"))
        container("Metadata", JSONObject("""{"ratingKey":501,"type":"season","title":"Unknown"}"""),
            JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}"""))
        container("Metadata", episode(84, 2, 1).put("parentRatingKey", 501), episode(86, 2, 2).put("parentRatingKey", 501))
        container("Metadata", episode(84, 2, 1), episode(85, 2, 2))
        assertNull(continuousPlaybackTarget(true, spec, client.neighbors(spec, includePrevious = false)))
        assertEquals(4, server.requestCount)
    }

    @Test fun autoNextRejectsEpisodeWithConflictingNumberDespiteMatchingId() = runBlocking {
        container("Metadata", episode(84, 2, 1))
        val spec = client.playback(MediaItem(84, 9, "First", "episode"))
        container("Metadata", JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}"""))
        container("Metadata", episode(84, 2, 2), episode(85, 2, 3))
        assertNull(continuousPlaybackTarget(true, spec, client.neighbors(spec, includePrevious = false)))
    }

    @Test fun autoNextCrossesAnEmptySeasonWithoutServingAnotherShowsEpisode() = runBlocking {
        val first = episode(80, 1, 9)
        container("Metadata", first)
        val spec = client.playback(MediaItem(80, 9, "Finale", "episode"))
        container("Metadata", *(1..3).map {
            JSONObject().put("ratingKey", 500 + it).put("type", "season").put("title", "S$it").put("index", it)
        }.toTypedArray())
        container("Metadata", first)
        container("Metadata", episode(98, 2, 1).put("grandparentRatingKey", 999))
        container("Metadata", episode(90, 3, 1))
        assertEquals(90, continuousPlaybackTarget(true, spec, client.neighbors(spec, includePrevious = false))?.id)
    }

    private fun separateCd(id: Int, index: Int, duration: Long = 300_000): JSONObject {
        val streams = JSONArray().put(JSONObject().put("streamType", 1).put("codec", "h264"))
            .put(JSONObject().put("streamType", 2).put("codec", "aac").put("channels", 2).put("languageCode", "eng"))
        val part = JSONObject().put("id", id).put("key", "/library/parts/$id/video.mkv")
            .put("file", "/movies/Example/Example - cd$index.mkv").put("duration", duration).put("Stream", streams)
        return JSONObject().put("container", "mkv").put("videoCodec", "h264").put("audioCodec", "aac")
            .put("Part", JSONArray().put(part))
    }

    private fun stackedRow(resume: Long = 425_000): JSONObject {
        val first = separateCd(4000, 1, 400_000)
        first.getJSONArray("Part").put(separateCd(4001, 2).getJSONArray("Part").getJSONObject(0))
        return episode(80, 1, 10).put("duration", 710_000).put("viewOffset", resume)
            .put("Media", JSONArray().put(first))
    }

    @Test fun redirectsRemainRejectedAndMissingSiblingMetadataDoesNotBlockAFile() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/elsewhere")))
        assertTrue(runCatching { client.libraries() }.exceptionOrNull() is IOException)
        assertEquals(1, server.requestCount)
        val row = stackedRow(62_000)
        row.getJSONArray("Media").getJSONObject(0).getJSONArray("Part").getJSONObject(1)
            .remove("duration")
        container("Metadata", row)
        val spec = client.playback(MediaItem(80, 9, "Finale", "episode"), 4000)
        assertEquals(400_000L, spec.durationMs)
        assertEquals(62_000L, spec.resumeMs)
        assertTrue(spec.multipartUrls.isEmpty())
        assertEquals(0L, spec.plexTimelineDurationMs)
        assertTrue(runCatching { client.timeline(spec, 70_000, 400_000, "paused") }.exceptionOrNull() is ApiException)
        assertEquals(2, server.requestCount)
    }

    @Test fun sameMediaPartsExposeEveryFileAndResumeOnTheCorrectLocalClock() = runBlocking {
        val row = stackedRow().put("Marker", JSONArray("""[
            {"type":"intro","startTimeOffset":10000,"endTimeOffset":30000},
            {"type":"recap","startTimeOffset":390000,"endTimeOffset":410000},
            {"type":"credits","startTimeOffset":680000,"endTimeOffset":720000}
        ]"""))
        val item = MediaItem(80, 9, "Finale", "episode")
        container("Metadata", row)
        val info = client.itemInfo(item)
        assertEquals(listOf(4000, 4001), info.versions.map { it.partId })
        assertEquals(listOf("Example - cd1.mkv", "Example - cd2.mkv"), info.versions.map { it.label })
        assertEquals(4001, info.item.playbackPartId)
        assertEquals(4001, info.item.navigationPartId)
        container("Metadata", row)
        val spec = client.playback(item)
        assertEquals(4001, spec.partId)
        assertEquals(server.url("/plex/library/parts/4001/video.mkv").toString(), spec.url)
        assertEquals(300_000L, spec.durationMs)
        assertEquals(25_000L, spec.resumeMs)
        assertEquals(400_000L, spec.plexTimelineOffsetMs)
        assertEquals(700_000L, spec.plexTimelineDurationMs)
        assertEquals(1, spec.plexPartIndex)
        assertEquals(2, spec.plexPartCount)
        assertEquals(710_000L, spec.sourceItem!!.durationMs)
        assertEquals(425_000L, spec.sourceItem!!.resumeMs)
        assertEquals(listOf(PlaybackMarker("recap", 0, 10_000), PlaybackMarker("credits", 280_000, 300_000)), spec.markers)
        assertEquals(3, spec.sourceItem!!.markers.size)
        assertTrue(spec.multipartUrls.isEmpty())
        assertTrue(spec.multipartDurationsMs.isEmpty())
        assertFalse(spec.multipartExternalSubtitles)
        assertFalse(spec.multipartTracksUnverified)
        assertEquals(spec.plexTimelineOffsetMs, PlaybackSpec.fromJson(spec.toJson()).plexTimelineOffsetMs)
        assertFalse(spec.toJson().contains("/movies/"))
        container("Metadata", row)
        val explicitFirst = client.playback(item, 4000)
        assertEquals(0L, explicitFirst.resumeMs)
        assertEquals(listOf(PlaybackMarker("intro", 10_000, 30_000), PlaybackMarker("recap", 390_000, 400_000)),
            explicitFirst.markers)
        container("Metadata", stackedRow(400_000))
        assertEquals(4001, client.playback(item).partId)
    }

    @Test fun fromStartUsesFirstFileUnlessAFileWasExplicitlySelected() = runBlocking {
        val item = MediaItem(80, 9, "Finale", "episode")
        data class Case(val partId: Int?, val fromStart: Boolean, val expectedId: Int, val expectedResume: Long)
        for ((partId, fromStart, expectedId, expectedResume) in listOf(
            Case(null, true, 4000, 0L), Case(4001, true, 4001, 0L),
            Case(null, false, 4001, 25_000L), Case(4000, false, 4000, 0L))) {
            container("Metadata", stackedRow())
            val spec = client.preparePlayback(item, partId, fromStart, { PlaybackNetwork.WIFI })
            assertEquals(expectedId, spec.partId)
            assertEquals(expectedResume, spec.resumeMs)
        }
        assertEquals(4, server.requestCount)
    }

    @Test fun selectedPartOwnsTracksAndTranscodeIndicesAndLocalOffset() = runBlocking {
        val row = stackedRow()
        val media = row.getJSONArray("Media").getJSONObject(0)
        val parts = media.getJSONArray("Part")
        parts.getJSONObject(0).put("Stream", JSONArray("""[
            {"id":10,"index":1,"streamType":2,"codec":"aac","languageCode":"eng"},
            {"id":11,"index":2,"streamType":3,"codec":"srt","selected":true}
        ]"""))
        parts.getJSONObject(1).put("Stream", JSONArray("""[
            {"id":20,"index":3,"streamType":2,"codec":"ac3","languageCode":"kor","selected":true},
            {"id":21,"index":4,"streamType":3,"codec":"srt","selected":true},
            {"id":22,"index":5,"streamType":3,"codec":"srt","key":"/library/streams/22"}
        ]"""))
        row.put("Media", JSONArray().put(separateCd(9000, 9)).put(media))
        val item = MediaItem(80, 9, "Finale", "episode")
        container("Metadata", row)
        val spec = client.playback(item, 4001)
        assertEquals("ac3", spec.selectedAudioCodec)
        assertEquals("kor", spec.selectedAudioLanguage)
        assertEquals(3, spec.selectedAudioStreamIndex)
        assertEquals(listOf(22), spec.subtitles.map { it.id })
        val player = PlexPlayerServer(server.url("/plex").toString(), token, "fixture-device")
        assertEquals(token, player.playbackUrl(spec).toHttpUrl().queryParameter("X-Plex-Token"))
        assertTrue(player.playbackHeaders(spec).isEmpty())
        assertTrue(runCatching { player.playbackUrl(spec.copy(url = "https://attacker.example/part")) }.isFailure)
        assertFalse(spec.toJson().contains(token))
        server.takeRequest()
        container("Metadata", row)
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"generalDecisionCode":1001}}"""))
        val converted = client.convertPlayback(spec, 720, 50_123, 3, 4)
        server.takeRequest()
        val decision = server.takeRequest().requestUrl!!
        assertEquals("1", decision.queryParameter("mediaIndex"))
        assertEquals("1", decision.queryParameter("partIndex"))
        assertEquals("50.123", decision.queryParameter("offset"))
        assertEquals("20", decision.queryParameter("audioStreamID"))
        assertEquals("21", decision.queryParameter("subtitleStreamID"))
        assertTrue(converted.isServerConversion)
        assertEquals(spec.sessionId, converted.sessionId)
        assertEquals(4001, converted.partId)
        assertEquals(50_123L, converted.streamStartPositionMs)
        assertEquals(spec.plexTimelineOffsetMs, converted.plexTimelineOffsetMs)
        assertEquals(spec.plexTimelineDurationMs, converted.plexTimelineDurationMs)
        container("Metadata", row)
        val restored = client.convertPlayback(converted, null, 80_000, 3, null)
        assertFalse(restored.isServerConversion)
        assertEquals(spec.url, restored.url)
        assertEquals(80_000L, restored.resumeMs)
        assertEquals(4001, restored.partId)
        assertEquals(spec.subtitles, restored.subtitles)
        assertTrue(restored.multipartUrls.isEmpty())
    }

    @Test fun everyFilenamePatternRemainsIndependentInServerOrder() = runBlocking {
        val names = listOf(
            "/movies/Example/Example - cd2.mkv", "/movies/Example/Example - cd1.mkv",
            "/movies/Example/CD1.mkv", "/movies/Example/CD2.mkv",
            "/movies/Example/ExampleCD1.mkv", "/movies/Example/ExampleCD2.mkv",
            "/CD1.mkv", "/CD2.mkv", "C:\\Movies\\Example\\disc1.mkv", "C:\\Movies\\Example\\disc2.mkv",
        )
        val media = names.mapIndexed { index, name -> separateCd(4000 + index, index + 1).also {
            it.getJSONArray("Part").getJSONObject(0).put("file", name)
        } }
        val row = episode(80, 1, 10).put("Media", JSONArray(media))
        val item = MediaItem(80, 9, "Finale", "episode")
        container("Metadata", row)
        val info = client.itemInfo(item)
        assertEquals((4000 until 4010).toList(), info.versions.map { it.partId })
        assertEquals(names.map { it.replace('\\', '/').substringAfterLast('/') }, info.versions.map { it.label })
        for (id in 4000 until 4010) {
            container("Metadata", row)
            val spec = client.playback(item, id)
            assertEquals(id, spec.partId)
            assertEquals(300_000L, spec.durationMs)
            assertEquals(0L, spec.plexTimelineOffsetMs)
            assertEquals(300_000L, spec.plexTimelineDurationMs)
            assertEquals(1, spec.plexPartCount)
            assertEquals(0, spec.plexPartIndex)
            assertTrue(spec.multipartUrls.isEmpty())
        }
    }

    @Test fun independentMediaCanConvertAndDoNotInheritAnotherFilesDuration() = runBlocking {
        val row = episode(80, 1, 10).put("viewOffset", 425_000).put("Media", JSONArray()
            .put(separateCd(4001, 2, 300_000)).put(separateCd(4000, 1, 400_000)))
        val item = MediaItem(80, 9, "Finale", "episode")
        container("Metadata", row)
        assertEquals(4001, client.itemInfo(item).item.playbackPartId)
        server.takeRequest()
        container("Metadata", row)
        val spec = client.playback(item, 4000)
        assertEquals(400_000L, spec.durationMs)
        assertEquals(0L, spec.resumeMs)
        assertEquals(425_000L, spec.sourceItem!!.resumeMs)
        assertEquals(1, spec.plexPartCount)
        server.takeRequest()
        container("Metadata", row)
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"generalDecisionCode":1001}}"""))
        val converted = client.convertPlayback(spec, 480, 123_000, null, null)
        server.takeRequest()
        val query = server.takeRequest().requestUrl!!
        assertEquals("1", query.queryParameter("mediaIndex"))
        assertEquals("0", query.queryParameter("partIndex"))
        assertEquals("123", query.queryParameter("offset"))
        assertEquals(4000, converted.partId)
        assertEquals(400_000L, converted.durationMs)
        server.enqueue(MockResponse())
        client.timeline(converted, 130_000, 400_000, "paused")
        val timeline = server.takeRequest().requestUrl!!
        assertEquals("130000", timeline.queryParameter("time"))
        assertEquals("400000", timeline.queryParameter("duration"))
    }

    @Test fun unavailableOrIncompatibleSiblingDoesNotHidePlayableFilesOrChangeOffsets() = runBlocking {
        val row = stackedRow()
        val parts = row.getJSONArray("Media").getJSONObject(0).getJSONArray("Part")
        parts.getJSONObject(0).put("accessible", false)
        parts.getJSONObject(1).remove("Stream")
        val item = MediaItem(80, 9, "Finale", "episode")
        container("Metadata", row)
        assertEquals(listOf(4001), client.itemInfo(item).versions.map { it.partId })
        container("Metadata", row)
        val spec = client.playback(item)
        assertEquals(4001, spec.partId)
        assertEquals(25_000L, spec.resumeMs)
        assertEquals(400_000L, spec.plexTimelineOffsetMs)
        assertEquals(700_000L, spec.plexTimelineDurationMs)
        assertEquals(2, spec.plexPartCount)
        assertTrue(spec.subtitles.isEmpty())
        container("Metadata", row)
        assertTrue(runCatching { client.playback(item, 4000) }.isFailure)
        parts.getJSONObject(0).put("accessible", true).put("key", "https://attacker.example/first")
        container("Metadata", row)
        assertEquals(4001, client.playback(item, 4001).partId)
        parts.getJSONObject(0).put("key", "/library/parts/4000/first.mkv")
        parts.getJSONObject(1).put("Stream", JSONArray("""[
            {"streamType":2,"codec":"ac3","languageCode":"jpn"},
            {"streamType":3,"codec":"srt","forced":"unexpected"}
        ]"""))
        container("Metadata", row)
        assertEquals("ac3", client.playback(item, 4001).selectedAudioCodec)
    }

    @Test fun duplicateIdsRejectOnlyAmbiguousFilesAndUnsafeNamesGetGenericLabels() = runBlocking {
        val first = separateCd(4000, 1)
        val duplicate = separateCd(4000, 2)
        val safe = separateCd(5000, 3).also { it.getJSONArray("Part").getJSONObject(0).remove("file") }
        val row = episode(80, 1, 10).put("Media", JSONArray().put(first).put(duplicate).put(safe))
        val item = MediaItem(80, 9, "Finale", "episode")
        container("Metadata", row)
        val info = client.itemInfo(item)
        assertEquals(listOf(5000), info.versions.map { it.partId })
        assertEquals("파일 1", info.versions.single().label)
        container("Metadata", row)
        assertEquals(5000, client.playback(item).partId)
        container("Metadata", row)
        assertTrue(runCatching { client.playback(item, 4000) }.isFailure)
    }

    @Test fun timelineAddsOnlySameMediaPartOffsetAndClampsToFileBounds() = runBlocking {
        container("Metadata", stackedRow())
        val spec = client.playback(MediaItem(80, 9, "Finale", "episode"), 4001)
        server.takeRequest()
        for ((local, expected) in listOf(-1L to 400_000L, 25_000L to 425_000L, 999_000L to 700_000L)) {
            server.enqueue(MockResponse())
            client.timeline(spec, local, 299_990, "paused")
            val query = server.takeRequest().requestUrl!!
            assertEquals(expected.toString(), query.queryParameter("time"))
            assertEquals("700000", query.queryParameter("duration"))
            assertEquals("80", query.queryParameter("ratingKey"))
            assertEquals(spec.sessionId, query.queryParameter("X-Plex-Session-Identifier"))
        }
    }

    @Test fun unknownOrOverflowingPartTimelineStillAllowsExplicitPlaybackButNeverReportsFalseProgress() = runBlocking {
        val item = MediaItem(80, 9, "Finale", "episode")
        for (firstDuration in listOf(0L, Long.MAX_VALUE)) {
            val row = stackedRow()
            row.getJSONArray("Media").getJSONObject(0).getJSONArray("Part").getJSONObject(0)
                .put("duration", firstDuration)
            container("Metadata", row)
            val spec = client.playback(item, 4001)
            assertEquals(4001, spec.partId)
            assertEquals(300_000L, spec.durationMs)
            assertEquals(0L, spec.resumeMs)
            assertTrue(spec.markers.isEmpty())
            assertEquals(0L, spec.plexTimelineDurationMs)
            if (firstDuration == 0L) assertNull(spec.plexTimelineOffsetMs)
            assertTrue(runCatching { client.timeline(spec, 1000, 300_000, "playing") }.exceptionOrNull() is ApiException)
        }
        assertEquals(2, server.requestCount)
    }
}
