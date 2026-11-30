package io.mirr.shynigsy.data

import io.mirr.shynigsy.player.verifiedCreditsNextEpisode
import io.mirr.shynigsy.player.continuousPlaybackTarget
import io.mirr.shynigsy.player.PlaybackCompletionGate
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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

        container("Metadata", JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}"""))
        container("Metadata", first, second)
        val target = requireNotNull(continuousPlaybackTarget(true, original, client.neighbors(original, includePrevious = false)))
        assertEquals(85, target.id)
        assertEquals(1085, target.navigationPartId)

        container("Metadata", second)
        val nextPlayback = client.playback(target, selectedPartId = target.navigationPartId)
        assertEquals(85, nextPlayback.itemId)
        assertEquals(1085, nextPlayback.partId)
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

    @Test fun autoNextUsesKnownSeasonAndKeepsIdentityWhenPlexOmitsRepeatedParentFields() = runBlocking {
        val first = episode(84, 2, 1).apply { remove("parentIndex") }
        container("Metadata", first)
        val original = client.playback(MediaItem(84, 9, "First", "episode"))
        val seasonOne = JSONObject("""{"ratingKey":501,"type":"season","title":"S1","index":1}""")
        val seasonTwo = JSONObject("""{"ratingKey":502,"type":"season","title":"S2","index":2}""")
        container("Metadata", seasonOne, seasonTwo)
        val next = episode(85, 2, 2).apply {
            remove("parentRatingKey"); remove("grandparentRatingKey"); remove("parentIndex")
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

    @Test fun rejectsRedirectsAndInvalidMultipartWithoutPlayingOnlyFirstFile() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/elsewhere")))
        assertTrue(runCatching { client.libraries() }.exceptionOrNull() is IOException)
        assertEquals(1, server.requestCount)
        val row = episode(80, 1, 10)
        val parts = row.getJSONArray("Media").getJSONObject(0).getJSONArray("Part")
        parts.put(JSONObject("""{"id":4000,"key":"/library/parts/4000/second.mkv"}"""))
        container("Metadata", row)
        assertTrue(runCatching { client.playback(MediaItem(80, 9, "Finale", "episode")) }
            .exceptionOrNull()?.message.orEmpty().contains("전체 재생 시간"))
    }

    @Test fun multipartUsesOrderedValidatedSourcesAndWholeTimeline() = runBlocking {
        val row = episode(80, 1, 10)
        val parts = row.getJSONArray("Media").getJSONObject(0).getJSONArray("Part")
        parts.getJSONObject(0).put("duration", 400_000)
        parts.put(JSONObject().put("id", 4000).put("key", "/library/parts/4000/second.mkv").put("duration", 300_000))
        container("Metadata", row)
        val spec = client.playback(MediaItem(80, 9, "Finale", "episode"))
        assertEquals(1080, spec.partId)
        assertEquals(700_000L, spec.durationMs)
        assertEquals(62_000L, spec.resumeMs)
        assertEquals(listOf(server.url("/plex/library/parts/1080/video.mkv").toString(),
            server.url("/plex/library/parts/4000/second.mkv").toString()), spec.multipartUrls)
        assertEquals(spec.multipartUrls, PlaybackSpec.fromJson(spec.toJson()).multipartUrls)
        assertEquals(spec.multipartDurationsMs, PlaybackSpec.fromJson(spec.toJson()).multipartDurationsMs)
        assertTrue(spec.multipartTracksUnverified)
        assertFalse(spec.toJson().contains(token))
        parts.getJSONObject(1).put("key", "https://attacker.example/second.mkv")
        container("Metadata", row)
        assertTrue(runCatching { client.playback(MediaItem(80, 9, "Finale", "episode")) }.isFailure)
    }

    @Test fun multipartPreservesSelectedVersionAndConvertsTheWholeWork() = runBlocking {
        val row = episode(80, 1, 10)
        val parts = JSONArray().put(JSONObject().put("id", 4000).put("key", "/library/parts/4000/a.mkv").put("duration", 400_000))
            .put(JSONObject().put("id", 4001).put("key", "/library/parts/4001/b.mkv").put("duration", 300_000))
        row.getJSONArray("Media").put(JSONObject().put("Part", parts))
        container("Metadata", row)
        val spec = client.playback(MediaItem(80, 9, "Finale", "episode"), selectedPartId = 4000)
        assertEquals(4000, spec.partId)
        assertEquals(700_000L, spec.durationMs)
        val player = PlexPlayerServer(server.url("/plex").toString(), token, "fixture-device")
        for (url in spec.multipartUrls) {
            val authorized = player.playbackUrl(spec.copy(url = url))
            assertEquals(token, authorized.toHttpUrl().queryParameter("X-Plex-Token"))
            assertTrue(player.playbackHeaders(spec).isEmpty())
        }
        assertTrue(runCatching { player.playbackUrl(spec.copy(url = "https://attacker.example/part")) }.isFailure)
        assertFalse(spec.toJson().contains(token))
        container("Metadata", row)
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"generalDecisionCode":1001}}"""))
        val converted = client.convertPlayback(spec, 720, 450_000, null, null)
        server.takeRequest(); server.takeRequest()
        val decision = server.takeRequest().requestUrl!!
        assertEquals("1", decision.queryParameter("mediaIndex"))
        assertEquals("-1", decision.queryParameter("partIndex"))
        assertEquals("450", decision.queryParameter("offset"))
        assertTrue(converted.isServerConversion)
        assertEquals(spec.sessionId, converted.sessionId)
        assertEquals(spec.partId, converted.partId)
        assertEquals(spec.durationMs, converted.durationMs)
        container("Metadata", row)
        val restored = client.convertPlayback(converted, null, 480_000, null, null)
        assertFalse(restored.isServerConversion)
        assertEquals(spec.multipartUrls, restored.multipartUrls)
        assertEquals(480_000L, restored.resumeMs)
        container("Metadata", row)
        assertTrue(runCatching { client.convertPlayback(spec, 720, 1000, 2, null) }.isFailure)
    }

    @Test fun multipartRejectsKnownIncompatibleTracks() = runBlocking {
        val row = episode(80, 1, 10)
        val parts = row.getJSONArray("Media").getJSONObject(0).getJSONArray("Part")
        parts.getJSONObject(0).put("duration", 400_000).put("Stream", JSONArray()
            .put(JSONObject().put("streamType", 2).put("codec", "aac").put("languageCode", "eng")))
        parts.put(JSONObject().put("id", 4000).put("key", "/library/parts/4000/second.mkv").put("duration", 300_000)
            .put("Stream", JSONArray().put(JSONObject().put("streamType", 2).put("codec", "ac3").put("languageCode", "eng"))))
        container("Metadata", row)
        assertTrue(runCatching { client.playback(MediaItem(80, 9, "Finale", "episode")) }
            .exceptionOrNull()?.message.orEmpty().contains("구성이 서로 달라"))
    }

    private fun separateCd(id: Int, index: Int, folder: String = "/movies/Example", stem: String = "Example",
        codec: String = "aac", duration: Long = 300_000): JSONObject {
        val streams = JSONArray().put(JSONObject().put("streamType", 1).put("codec", "h264"))
            .put(JSONObject().put("streamType", 2).put("codec", codec).put("channels", 2).put("languageCode", "eng"))
        val part = JSONObject().put("id", id).put("key", "/library/parts/$id/video.mkv")
            .put("file", "$folder/$stem - cd$index.mkv").put("duration", duration).put("Stream", streams)
        return JSONObject().put("container", "mkv").put("videoCodec", "h264").put("audioCodec", codec)
            .put("Part", JSONArray().put(part))
    }

    @Test fun separateMediaCdsBecomeOneVersionAndUseWholePlaybackTimeline() = runBlocking {
        val row = episode(80, 1, 10)
        val second = separateCd(4001, 2, duration = 300_000)
        val first = separateCd(4000, 1, duration = 400_000)
        val alternate = JSONObject().put("container", "mkv").put("Part", JSONArray().put(
            JSONObject().put("id", 5000).put("key", "/library/parts/5000/alt.mkv").put("file", "/movies/Example/alternate.mkv")))
        row.put("Media", JSONArray().put(second).put(first).put(alternate))
        val item = MediaItem(80, 9, "Finale", "episode")
        container("Metadata", row)
        val info = client.itemInfo(item)
        assertEquals(listOf(4000, 5000), info.versions.map { it.partId })
        assertEquals(setOf(4000, 4001, 5000), info.files.map { it.partId }.toSet())
        container("Metadata", row)
        val spec = client.playback(item)
        assertEquals(4000, spec.partId)
        assertEquals(700_000L, spec.durationMs)
        assertEquals(62_000L, spec.resumeMs)
        assertEquals(listOf(400_000L, 300_000L), spec.multipartDurationsMs)
        assertEquals(listOf(server.url("/plex/library/parts/4000/video.mkv").toString(),
            server.url("/plex/library/parts/4001/video.mkv").toString()), spec.multipartUrls)
        assertFalse(spec.toJson().contains("/movies/"))
        val completion = PlaybackCompletionGate(0)
        completion.observe(400_000, spec.durationMs, playing = true)
        assertFalse("CD1 ending is not full work completion", completion.eligible)
        completion.observe(670_000, spec.durationMs, playing = true)
        assertTrue(completion.eligible)
        container("Metadata", row)
        val fromSecondSelection = client.playback(item, selectedPartId = 4001)
        assertEquals(4000, fromSecondSelection.partId)
        assertEquals(spec.multipartUrls, fromSecondSelection.multipartUrls)
        container("Metadata", row)
        assertEquals(5000, client.playback(item, selectedPartId = 5000).partId)
        container("Metadata", row)
        assertTrue(runCatching { client.convertPlayback(spec, 720, 425_000, null, null) }
            .exceptionOrNull()?.message.orEmpty().contains("원본으로만"))
        container("Metadata", row)
        val restored = client.convertPlayback(spec, null, 425_000, null, null)
        assertEquals(425_000L, restored.resumeMs)
        assertEquals(spec.multipartUrls, restored.multipartUrls)
    }

    @Test fun separateMediaWithBareCdNamesAreJoined() = runBlocking {
        val first = separateCd(4000, 1).also {
            it.getJSONArray("Part").getJSONObject(0).put("file", "/movies/Example/CD1.mkv")
        }
        val second = separateCd(4001, 2).also {
            it.getJSONArray("Part").getJSONObject(0).put("file", "/movies/Example/CD2.mkv")
        }
        container("Metadata", episode(80, 1, 10).put("Media", JSONArray().put(first).put(second)))
        val spec = client.playback(MediaItem(80, 9, "Finale", "episode"))
        assertEquals(listOf(300_000L, 300_000L), spec.multipartDurationsMs)
        assertEquals(600_000L, spec.durationMs)
    }

    @Test fun separateMediaWithCdImmediatelyAfterTitleAreJoined() = runBlocking {
        val first = separateCd(4000, 1).also {
            it.getJSONArray("Part").getJSONObject(0).put("file", "/movies/Example/ExampleCD1.mkv")
        }
        val second = separateCd(4001, 2).also {
            it.getJSONArray("Part").getJSONObject(0).put("file", "/movies/Example/ExampleCD2.mkv")
        }
        container("Metadata", episode(80, 1, 10).put("Media", JSONArray().put(first).put(second)))
        val spec = client.playback(MediaItem(80, 9, "Finale", "episode"))
        assertEquals(600_000L, spec.durationMs)
        assertEquals(2, spec.multipartUrls.size)
    }

    @Test fun separateMediaWithBareCdNamesAtRootAreJoined() = runBlocking {
        val first = separateCd(4000, 1).also {
            it.getJSONArray("Part").getJSONObject(0).put("file", "/CD1.mkv")
        }
        val second = separateCd(4001, 2).also {
            it.getJSONArray("Part").getJSONObject(0).put("file", "/CD2.mkv")
        }
        container("Metadata", episode(80, 1, 10).put("Media", JSONArray().put(first).put(second)))
        assertEquals(600_000L, client.playback(MediaItem(80, 9, "Finale", "episode")).durationMs)
    }

    @Test fun separateMediaRejectConflictingLanguageFlagsAndMissingAudioStreams() = runBlocking {
        fun mediaWithLanguage(id: Int, cd: Int, language: String): JSONObject = separateCd(id, cd).also {
            it.getJSONArray("Part").getJSONObject(0).getJSONArray("Stream").getJSONObject(1)
                .remove("languageCode")
            it.getJSONArray("Part").getJSONObject(0).getJSONArray("Stream").getJSONObject(1)
                .put("language", language)
        }
        fun mediaWithFlag(id: Int, cd: Int, flag: String): JSONObject = separateCd(id, cd).also {
            it.getJSONArray("Part").getJSONObject(0).getJSONArray("Stream").put(
                JSONObject().put("streamType", 3).put("codec", "srt").put("forced", flag))
        }
        fun mediaWithoutAudioStream(id: Int, cd: Int): JSONObject = separateCd(id, cd).also {
            it.getJSONArray("Part").getJSONObject(0).put("Stream", JSONArray()
                .put(JSONObject().put("streamType", 1).put("codec", "h264")))
        }
        val cases = listOf(
            listOf(mediaWithLanguage(4000, 1, "Korean"), mediaWithLanguage(4001, 2, "English")),
            listOf(mediaWithFlag(4000, 1, "0"), mediaWithFlag(4001, 2, "1")),
            listOf(mediaWithFlag(4000, 1, "unexpected"), mediaWithFlag(4001, 2, "unexpected")),
            listOf(mediaWithoutAudioStream(4000, 1), mediaWithoutAudioStream(4001, 2)),
        )
        for (media in cases) {
            container("Metadata", episode(80, 1, 10).put("Media", JSONArray(media)))
            assertTrue(runCatching { client.playback(MediaItem(80, 9, "Finale", "episode")) }.isFailure)
        }
    }

    @Test fun alreadyStackedPartsAreNotRejectedBySeparateVersionWithSameName() = runBlocking {
        val first = separateCd(4000, 1)
        val second = separateCd(4001, 2)
        first.getJSONArray("Part").put(second.getJSONArray("Part").getJSONObject(0))
        val alternate = separateCd(5000, 1)
        container("Metadata", episode(80, 1, 10).put("Media", JSONArray().put(first).put(alternate)))
        val spec = client.playback(MediaItem(80, 9, "Finale", "episode"))
        assertEquals(4000, spec.partId)
        assertEquals(600_000L, spec.durationMs)
        assertEquals(2, spec.multipartUrls.size)
    }

    @Test fun separateMediaCdsRejectAmbiguousAndUnplayablePartsInsteadOfCompletingEarly() = runBlocking {
        val item = MediaItem(80, 9, "Finale", "episode")
        fun row(vararg media: JSONObject) = episode(80, 1, 10).put("Media", JSONArray(media.toList()))
        val bad = listOf(
            row(separateCd(4000, 1), separateCd(4001, 3)),
            row(separateCd(4000, 1), separateCd(4001, 2, codec = "ac3")),
            row(separateCd(4000, 1), separateCd(4001, 2, duration = 0)),
            row(separateCd(4000, 1), separateCd(4001, 2), separateCd(4002, 2)),
            row(separateCd(4000, 1), separateCd(4001, 2).also {
                it.getJSONArray("Part").getJSONObject(0).put("key", "https://attacker.example/cd2")
            }),
            row(separateCd(4000, 1), separateCd(4001, 2).also {
                it.getJSONArray("Part").getJSONObject(0).remove("Stream")
            }),
            row(separateCd(4000, 1), separateCd(4001, 2).also {
                it.getJSONArray("Part").getJSONObject(0).put("file", "/movies/Example/Example - cd2.mp4")
            }),
            row(*(1..9).map { separateCd(4000 + it, it) }.toTypedArray()),
        )
        for (entry in bad) {
            container("Metadata", entry)
            assertTrue(runCatching { client.playback(item) }.isFailure)
        }
    }

    @Test fun separateMediaRequiresSameFolderStemAndNeverCrossesMetadata() = runBlocking {
        val item = MediaItem(80, 9, "Finale", "episode")
        val differentFolder = episode(80, 1, 10).put("Media", JSONArray()
            .put(separateCd(4000, 1)).put(separateCd(4001, 2, folder = "/other/Example")))
        container("Metadata", differentFolder)
        assertTrue(client.playback(item).multipartUrls.isEmpty())
        val differentStem = episode(80, 1, 10).put("Media", JSONArray()
            .put(separateCd(4000, 1)).put(separateCd(4001, 2, stem = "Another")))
        container("Metadata", differentStem)
        assertTrue(client.playback(item).multipartUrls.isEmpty())
        val first = episode(80, 1, 10).put("Media", JSONArray().put(separateCd(4000, 1)))
        container("Metadata", first)
        assertTrue(client.playback(item).multipartUrls.isEmpty())
    }

    @Test fun separateMediaCarriesServerResumeAndReportsTheWholeTimeline() = runBlocking {
        val row = episode(80, 1, 10).put("viewOffset", 425_000)
            .put("Media", JSONArray().put(separateCd(4000, 1, duration = 400_000))
                .put(separateCd(4001, 2, duration = 300_000)))
        container("Metadata", row)
        val spec = client.playback(MediaItem(80, 9, "Finale", "episode"))
        assertEquals(425_000L, spec.resumeMs)
        server.takeRequest()
        server.enqueue(MockResponse().setResponseCode(200))
        client.timeline(spec, 425_000, spec.durationMs, "paused")
        val query = server.takeRequest().requestUrl!!
        assertEquals("425000", query.queryParameter("time"))
        assertEquals("700000", query.queryParameter("duration"))
        assertEquals("80", query.queryParameter("ratingKey"))
    }
}
