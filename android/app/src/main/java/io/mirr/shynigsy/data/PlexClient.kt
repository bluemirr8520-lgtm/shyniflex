package io.mirr.shynigsy.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val PLEX_PRODUCT_NAME = "PLEXMINI"
private const val TRANSCODE_DECISION_PATH = "/video/:/transcode/universal/decision"
private const val PLEX_EXTRACTED_TEXT = "plex_extracted_text"
private val PLEX_TEXT_CODECS = setOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt", "mov_text", "tx3g",
    "ttml", "dfxp", "smi", "sami", "text")
internal val SubtitleTrack.isPlexExtractedText: Boolean get() = source == PLEX_EXTRACTED_TEXT

/** PMS stream IDs are scoped to the source part. A converted MKV has its own track numbers. */
internal fun PlaybackSpec.plexMuxedTextId(): Int? {
    if (!isServerConversion || subtitles.none { it.isPlexExtractedText }) return null
    val stream = url.toHttpUrlOrNull() ?: return null
    if (stream.queryParameter("subtitles") != "embedded") return null
    val id = stream.queryParameter("subtitleStreamID")?.toIntOrNull() ?: return null
    return id.takeIf { subtitles.any { it.id == id && it.isPlexExtractedText } }
}

internal fun plexOffsetSeconds(positionMs: Long): String =
    java.math.BigDecimal.valueOf(positionMs, 3).stripTrailingZeros().toPlainString()

data class PlexLibraryPage(val items: List<MediaItem>, val total: Int, val nextOffset: Int,
    val personSearchIncomplete: Boolean = false)
data class PlexItemInfo(val item: MediaItem, val versions: List<MediaVersion>, val cast: List<CastMember>, val files: List<MediaFileInfo>)

internal class PlexRequestException(val status: Int, message: String) : IOException(message), HttpStatusFailure {
    override val httpStatus: Int get() = status
}

private val localMetadataKey = Regex("""/library/metadata/([1-9][0-9]{0,9})(/children)?""")

/** Sparse Plex listings sometimes include a local metadata path instead of a
 * rating key. Extract an ID only, never follow a server-provided URL. */
private fun JSONObject.metadataId(field: String = "ratingKey", path: String = "key"): Int? {
    if (!isNull(field)) return optString(field).toIntOrNull()?.takeIf { it > 0 }
    return localMetadataPathId(path)
}

internal fun JSONObject.localMetadataPathId(path: String): Int? {
    val key = opt(path) as? String ?: return null
    val match = localMetadataKey.matchEntire(key) ?: return null
    if (path == "key" && optString("type") == "episode" && match.groups[2] != null) return null
    return match.groupValues[1].toIntOrNull()
}

/** Plex local library IDs (ratingKey, section ID and part ID) are distinct namespaces. */
class PlexClient(server: String, token: String, deviceId: String) {
    private val base = server.trim().toHttpUrlOrNull()?.takeIf {
        it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
    }?.let { it.newBuilder().encodedPath(it.encodedPath.trimEnd('/') + "/").build() }
        ?: throw IllegalArgumentException("http:// 또는 https://로 시작하는 Plex 서버 주소를 입력해 주세요.")
    val server: String = base.toString().trimEnd('/')
    internal val personSearchCache = PlexPersonSearchCache()
    internal val actorChoiceCache = PlexActorChoiceCache()
    internal val collectionUpdateMutex = Mutex()
    internal val playbackHint = PlexPlaybackHint()
    @Volatile internal var excludedSearchSections: Set<Int> = emptySet()
        private set

    val headers: Map<String, String> = mapOf(
        "X-Plex-Token" to token.trim().also { value ->
            require(value.isNotEmpty() && value.all { it.code in 33..126 }) { "Plex 토큰을 확인해 주세요." }
        },
        "X-Plex-Client-Identifier" to deviceId.also { value ->
            require(value.isNotEmpty() && value.all { it.code in 33..126 }) { "기기 식별자를 확인해 주세요." }
        },
        "X-Plex-Product" to PLEX_PRODUCT_NAME,
        "X-Plex-Platform" to "Android",
        "X-Plex-Version" to io.mirr.shynigsy.BuildConfig.VERSION_NAME,
    )

    private fun trusted(url: HttpUrl): Boolean = url.scheme == base.scheme &&
        url.host == base.host && url.port == base.port && url.username.isEmpty() && url.password.isEmpty() &&
        url.encodedPath.startsWith(base.encodedPath)

    fun headersFor(url: String): Map<String, String> =
        if (url.toHttpUrlOrNull()?.let(::trusted) == true) headers else emptyMap()

    // Keys from PMS normally start with /library (even behind a reverse proxy).
    internal fun resource(key: String?): HttpUrl? {
        if (key.isNullOrBlank() || key.startsWith("//") || '\\' in key) return null
        val url = when {
            key.startsWith(base.encodedPath) -> base.resolve(key)
            key.startsWith("/") -> base.resolve(key.removePrefix("/"))
            else -> key.toHttpUrlOrNull()
        }?.takeIf(::trusted) ?: return null
        return url.newBuilder().apply {
            url.queryParameterNames.filter { it.equals("X-Plex-Token", true) }
                .forEach(::removeAllQueryParameters)
            fragment(null)
        }.build()
    }

    internal suspend fun request(
        path: String,
        query: Map<String, String> = emptyMap(),
        expectContainer: Boolean = true,
        maximumResponseBytes: Long? = null,
        playbackControl: Boolean = false,
        playbackPreparation: Boolean = false,
        method: String = "GET",
    ): JSONObject {
        require(method == "GET" || method == "PUT")
        require(method != "PUT" || (!playbackControl && !playbackPreparation))
        val url = requireNotNull(resource(path)).newBuilder().apply {
            query.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        val request = Request.Builder().url(url).header("Accept", "application/json").apply {
            this@PlexClient.headers.forEach { (key, value) -> header(key, value) }
            // The server can prefer the platform header over the explicit MKV profile.
            if (path == TRANSCODE_DECISION_PATH) header("X-Plex-Platform", "Generic")
            if (method == "PUT") put("".toRequestBody())
        }.build()
        val transport = when {
            method == "PUT" -> collectionHttp
            playbackControl -> controlHttp
            playbackPreparation || currentCoroutineContext()[PlexInteractiveRequest.Key] != null -> playbackHttp
            else -> http
        }
        val call = transport.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(IOException("Plex 서버에 연결하지 못했습니다. 서버 주소와 네트워크를 확인해 주세요.", e))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val container = response.use {
                            if (!it.isSuccessful) throw PlexRequestException(it.code, when (it.code) {
                                401, 403 -> "Plex 서버가 접근을 거부했습니다. 계정 토큰과 라이브러리 접근 권한을 확인해 주세요."
                                in 300..399 -> "Plex 서버의 최종 접속 주소를 입력해 주세요."
                                else -> "Plex 서버 요청이 실패했습니다 (HTTP ${it.code})."
                            })
                            if (!expectContainer) return@use JSONObject()
                            val body = it.body
                            val text = if (maximumResponseBytes == null) body?.string().orEmpty() else {
                                val source = body?.source() ?: throw IOException("Plex 응답을 읽지 못했습니다.")
                                if (body.contentLength() > maximumResponseBytes || source.request(maximumResponseBytes + 1))
                                    throw IOException("Plex 목록이 응답 제한을 초과했습니다.")
                                source.readUtf8()
                            }
                            val root = JSONObject(text)
                            if (path == TRANSCODE_DECISION_PATH && !root.has("MediaContainer")) return@use root
                            root.getJSONObject("MediaContainer").apply {
                                if (!has("totalSize")) it.header("X-Plex-Container-Total-Size")?.toIntOrNull()?.let { n -> put("totalSize", n) }
                                if (!has("offset")) it.header("X-Plex-Container-Start")?.toIntOrNull()?.let { n -> put("offset", n) }
                            }
                        }
                        if (cont.isActive) cont.resume(container)
                    } catch (_: JSONException) {
                        if (cont.isActive) cont.resumeWithException(IOException("Plex 라이브러리 응답을 읽지 못했습니다. 서버 주소를 확인해 주세요."))
                    } catch (e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }
                }
            })
        }
    }

    suspend fun libraries(): List<Library> {
        val rows = request("/library/sections").rows("Directory")
        val libraries = rows.mapNotNull { row ->
            val type = when (row.optString("type")) { "show" -> "tv"; "movie" -> "movie"; else -> return@mapNotNull null }
            Library(row.plexSearchId("key") ?: return@mapNotNull null, row.getString("title"), type)
        }
        val allowed = libraries.mapTo(HashSet()) { it.id }
        // PMS hidden=2 means excluded from Home/global search, not denied access.
        // Only sections actually returned for this token may receive a scoped fallback.
        excludedSearchSections = rows.filter { it.opt("hidden") in setOf(2, "2") }
            .mapNotNull { it.plexSearchId("key") }.filterTo(HashSet()) { it in allowed }
        return libraries
    }

    suspend fun page(library: Library, offset: Int = 0, limit: Int = 60,
        contentType: LibraryContentType = LibraryContentType.defaultFor(library),
        sort: LibrarySort = LibrarySort.defaultFor(contentType),
        watchFilter: LibraryWatchFilter = LibraryWatchFilter.ALL, title: String = "",
        searchPeople: Boolean = false): PlexLibraryPage {
        require(offset >= 0 && limit > 0)
        val query = paging(offset, limit).toMutableMap().apply {
            putAll(libraryQuery(library, contentType, sort, watchFilter, title))
        }
        val personSearch = if (searchPeople && title.isNotBlank() &&
            contentType in setOf(LibraryContentType.MOVIES, LibraryContentType.SHOWS)) libraryPersonSearchPath(library, title.trim()) else null
        val personPath = personSearch?.path
        if (personPath != null) query.remove("title")
        val container = request(personPath ?: "/library/sections/${library.id}/all", query)
        return withContext(Dispatchers.Default) {
            val rows = container.rows("Metadata")
            val items = rows.mapNotNull { mediaItem(it, library.id) }
            val count = container.optInt("size", rows.size)
            val end = offset + count
            val total = container.optInt("totalSize", if (count == limit && container.has("offset")) end + 1 else end)
            PlexLibraryPage(items, total, end, personSearchIncomplete = personSearch?.incomplete == true)
        }
    }

    /** PMS supplies counts for the entire authorized catalog, without downloading its media rows. */
    suspend fun titleIndex(library: Library,
        contentType: LibraryContentType = LibraryContentType.defaultFor(library),
        watchFilter: LibraryWatchFilter = LibraryWatchFilter.ALL, title: String = "",
        searchPeople: Boolean = false): List<LibraryTitleIndexEntry> =
        titleIndexSnapshot(library, contentType, watchFilter, title, searchPeople).entries

    internal suspend fun titleIndexSnapshot(library: Library,
        contentType: LibraryContentType = LibraryContentType.defaultFor(library),
        watchFilter: LibraryWatchFilter = LibraryWatchFilter.ALL, title: String = "",
        searchPeople: Boolean = false): PlexTitleIndexSnapshot {
        val query = libraryQuery(library, contentType, LibrarySort.TITLE_ASC, watchFilter, title)
        val people = if (searchPeople && title.isNotBlank() &&
            contentType in setOf(LibraryContentType.MOVIES, LibraryContentType.SHOWS))
            libraryPersonSearchPath(library, title.trim()) else null
        if (people?.incomplete == true) throw IOException("검색 범위를 확인하지 못했습니다. 다시 시도해 주세요.")
        val personPath = people?.path
        if (personPath != null) query.remove("title")
        fun path(endpoint: String): String {
            val indexUrl = requireNotNull(resource("/library/sections/${library.id}/$endpoint"))
            // Retain the title/person OR group, including repeated push/or query parameters.
            return if (personPath == null) indexUrl.toString() else requireNotNull(resource(personPath))
                .newBuilder().encodedPath(indexUrl.encodedPath).build().toString()
        }
        val container = try {
            request(path("firstCharacter"), query, maximumResponseBytes = 1_048_576)
        } catch (failure: PlexRequestException) {
            if (failure.status != 404) throw failure
            request(path("firstCharacters"), query, maximumResponseBytes = 1_048_576)
        }
        val entries = plexTitleIndexEntries(container)
        return PlexTitleIndexSnapshot(entries, plexTitleIndexUnknownRanges(container),
            entries.sumOf { it.count ?: 0 }, path("all"), query.toMap())
    }

    /** Some PMS locales group Hangul under '#'. Read only that bounded interval's sort titles. */
    internal suspend fun refineTitleIndex(snapshot: PlexTitleIndexSnapshot): List<LibraryTitleIndexEntry>? {
        val ranges = snapshot.unknownRanges
        if (ranges.isEmpty()) return snapshot.entries
        if (ranges.sumOf { it.count.toLong() } > 1_000L || ranges.sumOf { (it.count + 199) / 200 } > 5)
            return null
        val discovered = LinkedHashMap<String, LibraryTitleIndexEntry>()
        var requests = 0
        for (range in ranges) {
            var offset = range.offset
            val end = range.offset + range.count
            while (offset < end) {
                if (++requests > 5) return null
                val limit = minOf(200, end - offset)
                val query = snapshot.query + paging(offset, limit) + mapOf(
                    "includeFields" to "ratingKey,title,titleSort",
                    "excludeElements" to "Media,Genre,Director,Role,Writer,Country,Collection,Guid,Chapter",
                )
                val container = request(snapshot.queryPath, query, maximumResponseBytes = 1_048_576)
                val rows = container.rows("Metadata")
                if (rows.isEmpty() || rows.size > limit || container.optInt("size", rows.size) != rows.size ||
                    container.optInt("offset", offset) != offset ||
                    container.optInt("totalSize", snapshot.total) != snapshot.total) return null
                rows.forEachIndexed { index, row ->
                    val title = row.optString("titleSort").ifBlank { row.optString("title") }
                    if (title.isBlank()) return null
                    // PMS titleSort is authoritative here: it may intentionally differ from the visible title.
                    val label = titleIndexLabel(title)
                    val previous = discovered[label]
                    discovered[label] = previous?.copy(count = (previous.count ?: 0) + 1)
                        ?: LibraryTitleIndexEntry(label, label, offset + index, 1)
                }
                offset += rows.size
            }
        }
        // Nothing is published until every unknown interval has been read, so partial results
        // can never claim that a missing Hangul letter has no titles in the library.
        snapshot.entries.filter { it.key != "#" }.forEach { known ->
            val extra = discovered[known.key]
            discovered[known.key] = if (extra == null) known else known.copy(
                offset = minOf(known.offset, extra.offset), count = (known.count ?: 0) + (extra.count ?: 0))
        }
        return libraryTitleIndexLabels.mapNotNull(discovered::get)
    }

    private fun libraryQuery(library: Library, contentType: LibraryContentType, sort: LibrarySort,
        watchFilter: LibraryWatchFilter, title: String): MutableMap<String, String> {
        require(contentType in LibraryContentType.availableFor(library))
        val type = when (contentType) {
            LibraryContentType.MOVIES -> "1"
            LibraryContentType.SHOWS -> "2"
            LibraryContentType.SEASONS -> "3"
            LibraryContentType.EPISODES -> "4"
        }
        val order = when (sort.forContentType(contentType)) {
            LibrarySort.TITLE_ASC -> "titleSort:asc"
            LibrarySort.TITLE_DESC -> "titleSort:desc"
            LibrarySort.RECENT -> "addedAt:desc"
            LibrarySort.YEAR_ASC -> "year:asc"
            LibrarySort.YEAR_DESC -> "year:desc"
            LibrarySort.RELEASED_ASC -> "originallyAvailableAt:asc"
            LibrarySort.RELEASED_DESC -> "originallyAvailableAt:desc"
            LibrarySort.RATING -> "rating:desc"
            LibrarySort.LATEST_EPISODE -> if (contentType == LibraryContentType.SHOWS) "episode.addedAt:desc" else "addedAt:desc"
        }
        return mutableMapOf<String, String>().apply {
            put("type", type)
            put("sort", order)
            put("includeCollections", "0")
            if (title.isNotBlank()) put("title", title.trim())
            when (watchFilter) {
                LibraryWatchFilter.UNWATCHED -> put("unwatched", "1")
                LibraryWatchFilter.WATCHED -> put("unwatched", "0")
                LibraryWatchFilter.IN_PROGRESS -> put("inProgress", "1")
                LibraryWatchFilter.ALL -> Unit
            }
        }
    }

    private suspend fun allChildren(id: Int, libraryId: Int, preferredHeight: Int? = null,
        allLeaves: Boolean = false, onIncomplete: () -> Unit = {}): List<MediaItem> {
        val result = linkedMapOf<Int, MediaItem>()
        val limit = 100
        var offset = 0
        while (true) {
            val route = if (allLeaves) "allLeaves" else "children"
            val container = request("/library/metadata/$id/$route", paging(offset, limit) + ("includeMedia" to "1"))
            val (rowCount, items) = withContext(Dispatchers.Default) {
                val rows = container.rows("Metadata")
                rows.size to rows.mapNotNull { mediaItem(it, libraryId, null, preferredHeight) }
            }
            val previous = result.size
            items.forEach { result[it.id] = it }
            offset += rowCount
            val total = container.indexOrNull("totalSize")
            if (result.size - previous != rowCount || (rowCount == 0 && total != null && offset < total)) onIncomplete()
            if (rowCount == 0 || result.size == previous) break
            if (total != null && offset >= total) break
            if (total == null && rowCount < limit) break
        }
        return result.values.toList()
    }

    suspend fun children(item: MediaItem): List<MediaItem> = children(item, null)

    private suspend fun children(item: MediaItem, preferredHeight: Int?, onIncomplete: () -> Unit = {}): List<MediaItem> {
        val rows = allChildren(item.id, item.libraryId, preferredHeight, onIncomplete = onIncomplete)
        return rows.map { child -> child.withParent(item) }
    }

    private fun MediaItem.withParent(item: MediaItem): MediaItem {
        val child = this
        // A season's children endpoint identifies the parent even when Plex omits the
        // repeated parent fields from each row. Explicit row values remain authoritative.
        return if (item.type == "show" && child.type == "season" && child.libraryId == item.libraryId &&
            (child.showId == null || child.showId == item.id)) {
            child.copy(showId = item.id, viewItemId = item.id, showTitle = child.showTitle ?: item.title)
        } else if (item.type == "season" && child.type == "episode") {
            val show = child.showId ?: item.showId
            child.copy(showId = show, viewItemId = show ?: child.viewItemId,
                showTitle = child.showTitle ?: item.showTitle?.takeIf {
                    child.libraryId == item.libraryId && show == item.showId &&
                        (child.folderKey == null || child.folderKey == "/library/metadata/${item.id}/children")
                },
                seasonNumber = child.seasonNumber ?: item.seasonNumber,
                folderKey = child.folderKey ?: "/library/metadata/${item.id}/children")
        } else child
    }

    suspend fun continueWatching(): List<MediaItem> {
        val container = try {
            request("/hubs/continueWatching", mapOf("count" to "40"))
        } catch (e: PlexRequestException) {
            if (e.status != 404) throw e
            request("/library/onDeck", paging(0, 40))
        }
        val hubs = container.rows("Hub")
        val hub = hubs.firstOrNull {
            it.optString("hubIdentifier") == "home.continue" || it.optString("context") == "hub.home.continue" ||
                it.optString("key").substringBefore('?').trimEnd('/').endsWith("/continueWatching")
        } ?: hubs.singleOrNull()
        return withContext(Dispatchers.Default) {
            (hub ?: container).rows("Metadata").mapNotNull { mediaItem(it, 0) }
                .filter { it.playable }.distinctBy { it.id }
        }
    }

    suspend fun search(query: String, libraries: List<Library>? = null): List<MediaItem> =
        searchWithStatus(query, libraries).items

    suspend fun searchWithStatus(query: String, libraries: List<Library>? = null,
        onCatalogReady: suspend (List<MediaItem>) -> Unit = {}): LibrarySearchResult {
        val term = query.trim().takeIf { it.isNotEmpty() } ?: return LibrarySearchResult(emptyList())
        val container = try {
            request("/hubs/search", mapOf("query" to term, "limit" to "40"))
        } catch (e: PlexRequestException) {
            if (e.status == 404) JSONObject() else throw e
        }
        return searchResults(container, term, libraries, onCatalogReady)
    }

    private suspend fun metadata(id: Int, playbackPreparation: Boolean = false): JSONObject {
        val container = request("/library/metadata/$id", mapOf("includeMedia" to "1", "includeStreams" to "1",
            "includeExternalMedia" to "1", "includeMarkers" to "1"), playbackPreparation = playbackPreparation)
        val row = container.rows("Metadata").firstOrNull { it.metadataId() == id }
            ?: throw IOException("Plex 서버에서 작품을 찾을 수 없습니다.")
        if (row.intOrNull("librarySectionID") == null) container.intOrNull("librarySectionID")?.let { row.put("librarySectionID", it) }
        return row
    }

    suspend fun detail(item: MediaItem): MediaItem = detail(item, null)

    private suspend fun detail(item: MediaItem, preferredHeight: Int?): MediaItem {
        val row = metadata(item.id)
        return withContext(Dispatchers.Default) {
            mediaItem(row, item.libraryId, null, preferredHeight)?.withListedEpisodeContext(item)
                ?: throw IOException("작품 정보를 읽지 못했습니다.")
        }
    }

    private fun MediaItem.withListedEpisodeContext(listed: MediaItem): MediaItem {
        if (type != "episode" || listed.type != type || id != listed.id || libraryId != listed.libraryId ||
            (showId != null && listed.showId != null && showId != listed.showId) ||
            (folderKey != null && listed.folderKey != null && folderKey != listed.folderKey)) return this
        val show = showId ?: listed.showId
        return copy(showId = show, viewItemId = show ?: viewItemId, folderKey = folderKey ?: listed.folderKey,
            showTitle = showTitle ?: listed.showTitle,
            seasonNumber = seasonNumber ?: listed.seasonNumber, episodeNumber = episodeNumber ?: listed.episodeNumber)
    }

    suspend fun itemInfo(item: MediaItem): PlexItemInfo = itemInfo(item, metadata(item.id))

    internal suspend fun selectedItemInfo(item: MediaItem): PlexItemInfo = playbackHint.capture(item) {
        val row = metadata(item.id, playbackPreparation = true)
        itemInfo(item, row) to row
    }

    private suspend fun itemInfo(item: MediaItem, row: JSONObject): PlexItemInfo {
        return withContext(Dispatchers.Default) {
            val resolved = playbackVersions(row.rows("Media"))
            val updated = mediaItem(row, item.libraryId, resolved)?.withListedEpisodeContext(item)
                ?: throw IOException("작품 정보를 읽지 못했습니다.")
            val versions = resolved.values.mapIndexed { index, file ->
                val media = file.media
                val part = file.part
                val resolution = media.stringOrNull("videoResolution")?.let {
                    when { it.equals("4k", true) -> "2160p"; it.all(Char::isDigit) -> "${it}p"; else -> it }
                } ?: media.intOrNull("height")?.let { "${it}p" }
                MediaVersion(part.getInt("id"), safeFileName(part.opt("file")) ?: "파일 ${index + 1}", resolution, media.stringOrNull("videoCodec"),
                    media.stringOrNull("audioCodec"), part.optLong("size").takeIf { it > 0 },
                    media.optLong("bitrate").takeIf { it > 0 }?.times(1000), updated.id)
            }
            PlexItemInfo(updated, versions, plexCast(row, this@PlexClient), plexFiles(row))
        }
    }

    private fun isPlayablePart(part: JSONObject): Boolean =
        (part.intOrNull("id") ?: 0) > 0 && resource(part.stringOrNull("key")) != null &&
            (!part.has("exists") || part.flag("exists")) && (!part.has("accessible") || part.flag("accessible"))

    private data class PlaybackPart(
        val media: JSONObject, val part: JSONObject, val mediaIndex: Int, val partIndex: Int,
        val partCount: Int, val timelineOffsetMs: Long?, val timelineDurationMs: Long,
    )
    private data class VersionSet(val values: List<PlaybackPart>)

    private fun PlaybackPart.resolutionHeight(): Int? =
        playbackResolutionHeight(media.stringOrNull("videoResolution"))
            ?: playbackResolutionHeight(media.stringOrNull("height"))
            ?: part.rows("Stream").firstOrNull { it.optInt("streamType") == 1 }
                ?.let { playbackResolutionHeight(it.stringOrNull("height")) }

    private fun PlaybackSpec.sourceHeight(width: Int = 0, height: Int = 0): Int? =
        playbackResolutionHeight(sourceItem?.resolutionLabel) ?: height.takeIf { !isServerConversion && it > 0 }
            ?.let { if (width > 0) minOf(width, it) else it }

    /** Prefer exact, then nearest. A tie favours the smaller file class, then PMS order. */
    private fun <T> List<T>.closest(height: Int?, resolution: (T) -> Int?): T? {
        if (height == null) return firstOrNull()
        return mapNotNull { value -> resolution(value)?.let { value to it } }
            .minWithOrNull(compareBy<Pair<T, Int>> { kotlin.math.abs(it.second - height) }.thenBy { it.second })
            ?.first ?: firstOrNull()
    }

    // A later Part belongs to the same physical cut. Never choose it as an alternate edition.
    private fun VersionSet.episodeStart(height: Int?): PlaybackPart? =
        values.filter { it.partIndex == 0 }.closest(height) { it.resolutionHeight() }

    /** Each physical file is independent. Names never imply joining, ordering or track compatibility. */
    private fun playbackVersions(versions: List<JSONObject>): VersionSet {
        val duplicates = versions.flatMap { it.rows("Part") }.mapNotNull { it.intOrNull("id") }
            .groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        val files = versions.flatMapIndexed { mediaIndex, media ->
            val parts = media.rows("Part")
            var offset: Long? = 0L
            val offsets = parts.map { part ->
                val start = offset
                val duration = part.optLong("duration")
                offset = start?.takeIf { duration > 0 && it <= Long.MAX_VALUE - duration }?.plus(duration)
                start
            }
            val total = offset ?: 0L
            parts.mapIndexedNotNull { partIndex, part ->
                if (!isPlayablePart(part) || part.intOrNull("id") in duplicates) null
                else PlaybackPart(media, part, mediaIndex, partIndex, parts.size,
                    offsets[partIndex], total)
            }
        }
        return VersionSet(files)
    }

    /** Resume chooses a Part only within the first available Media, never between alternate versions. */
    private fun defaultPart(resolved: VersionSet, globalResumeMs: Long): PlaybackPart? {
        val first = resolved.values.firstOrNull() ?: return null
        if (first.partCount == 1 || globalResumeMs <= 0) return first
        return resolved.values.firstOrNull { file ->
            val start = file.timelineOffsetMs
            val duration = file.part.optLong("duration")
            file.mediaIndex == first.mediaIndex && start != null && duration > 0 &&
                globalResumeMs >= start && globalResumeMs - start < duration
        } ?: first
    }

    internal fun mediaItem(row: JSONObject, libraryId: Int): MediaItem? =
        mediaItem(row, libraryId, null)

    private fun mediaItem(row: JSONObject, libraryId: Int, resolved: VersionSet?, preferredHeight: Int? = null): MediaItem? {
        val id = row.metadataId() ?: return null
        val type = row.optString("type").takeIf { it in videoTypes } ?: return null
        val index = row.indexOrNull("index")
        val duration = row.optLong("duration").coerceAtLeast(0)
        val offset = row.optLong("viewOffset").coerceAtLeast(0)
        val count = row.indexOrNull("leafCount")
        val watched = row.optInt("viewCount") > 0 ||
            (count != null && count > 0 && row.optInt("viewedLeafCount") >= count)
        val parentId = row.metadataId("parentRatingKey", "parentKey")
        val showId = when (type) {
            "episode" -> row.metadataId("grandparentRatingKey", "grandparentKey")
            "season" -> parentId
            else -> null
        }
        val media = row.rows("Media")
        val files = resolved ?: playbackVersions(media)
        val playablePart = if (preferredHeight != null && type == "episode") files.episodeStart(preferredHeight)
            else defaultPart(files, offset)
        val partId = playablePart?.part?.intOrNull("id")
        val displayVersion = playablePart?.media ?: media.firstOrNull { !it.has("Part") }
        val markers = row.rows("Marker").mapNotNull {
            val start = it.optLong("startTimeOffset", -1)
            val end = it.optLong("endTimeOffset", -1)
            val kind = it.optString("type")
            if (start >= 0 && end > start && kind in markerTypes) PlaybackMarker(kind, start, end) else null
        }
        return MediaItem(
            id = id, libraryId = row.intOrNull("librarySectionID") ?: libraryId,
            title = row.stringOrNull("title") ?: return null, type = type, summary = row.optString("summary"),
            poster = resource(if (type == "episode") row.stringOrNull("grandparentThumb")
                ?: row.stringOrNull("parentThumb") ?: row.stringOrNull("thumb") else row.stringOrNull("thumb"))?.toString(),
            thumbnail = resource(row.stringOrNull("thumb"))?.toString(),
            backdrop = resource(row.stringOrNull("art") ?: row.stringOrNull("grandparentArt"))?.toString(),
            durationMs = duration, resumeMs = offset, watched = watched,
            seasonNumber = if (type == "season") index else row.indexOrNull("parentIndex"),
            episodeNumber = index.takeIf { type == "episode" },
            showId = showId,
            showTitle = if (type == "season") row.stringOrNull("parentTitle") else row.stringOrNull("grandparentTitle"),
            viewItemId = showId ?: id, year = row.intOrNull("year"), episodeCount = count, markers = markers,
            folderKey = parentId?.let { "/library/metadata/$it/children" },
            playbackPartId = partId, navigationPartId = partId,
            watchState = when {
                offset > 0 -> MediaWatchState.IN_PROGRESS
                watched -> MediaWatchState.WATCHED
                row.optInt("viewedLeafCount") > 0 -> MediaWatchState.IN_PROGRESS
                else -> MediaWatchState.UNWATCHED
            },
            genres = row.rows("Genre").mapNotNull { it.stringOrNull("tag") },
            productionCountries = row.rows("Country").mapNotNull { it.stringOrNull("tag") },
            originalLanguage = row.stringOrNull("originalLanguage"),
            addedAtMs = row.optLong("addedAt").takeIf { it > 0 }?.times(1000),
            releaseDate = mediaReleaseDate(row),
            resolutionLabel = playablePart?.resolutionHeight()?.let(::resolutionLabel) ?: displayVersion?.let {
                mediaResolutionLabel(it.stringOrNull("videoResolution")) ?: mediaResolutionLabel(it.stringOrNull("height"))
            },
        )
    }

    suspend fun playback(item: MediaItem, selectedPartId: Int? = null, fromStart: Boolean = false): PlaybackSpec {
        val row = metadata(item.id, playbackPreparation = true)
        return withContext(Dispatchers.Default) {
            val resolved = playbackVersions(row.rows("Media"))
            val original = originalPlayback(row, item, selectVersion(resolved, selectedPartId,
                if (fromStart) 0L else row.optLong("viewOffset")), resolved)
            if (fromStart) original.copy(resumeMs = 0) else original
        }
    }

    /** One fresh authenticated snapshot belongs only to this start, including its data-saving decision. */
    internal suspend fun preparePlayback(item: MediaItem, selectedPartId: Int?, fromStart: Boolean,
        network: () -> PlaybackNetwork, previous: PlaybackSpec? = null, videoWidth: Int = 0, videoHeight: Int = 0,
        requireCurrent: () -> Unit = {}): PlaybackSpec {
        val row = playbackHint.take(item, selectedPartId, requireCurrent)
            ?: metadata(item.id, playbackPreparation = true)
        requireCurrent()
        val (original, resolved) = withContext(Dispatchers.Default) {
            val resolved = playbackVersions(row.rows("Media"))
            val file = if (previous != null && fromStart && selectedPartId == null && item.type == "episode") {
                resolved.episodeStart(previous.sourceHeight(videoWidth, videoHeight))
                    ?: throw IOException("다음 회차의 첫 번째 파일을 찾을 수 없습니다.")
            } else selectVersion(resolved, selectedPartId, if (fromStart) 0L else row.optLong("viewOffset"))
            val original = originalPlayback(row, item, file, resolved)
            if (previous != null && item.type == "episode") {
                val fresh = original.sourceItem
                if (fresh == null || fresh.type != item.type || fresh.libraryId != item.libraryId ||
                    (item.showId != null && item.showId != fresh.showId) ||
                    (item.seasonNumber != null && item.seasonNumber != fresh.seasonNumber) ||
                    (item.episodeNumber != null && item.episodeNumber != fresh.episodeNumber))
                    throw IOException("다음 회차 정보가 변경되었습니다.")
            }
            original to resolved
        }
        requireCurrent()
        val prepared = original.copy(resumeMs = if (fromStart) 0L else original.resumeMs)
        return applyPlaybackNetworkQuality(prepared, network(), previous) { source, height, position ->
            requireCurrent()
            convertPlaybackFromMetadata(source, height, position, source.selectedAudioStreamIndex, null, row,
                resolved, requireCurrent)
        }
    }

    private fun selectVersion(resolved: VersionSet, selectedPartId: Int?, globalResumeMs: Long = 0L): PlaybackPart =
        (if (selectedPartId == null) defaultPart(resolved, globalResumeMs)
        else resolved.values.firstOrNull { it.part.intOrNull("id") == selectedPartId }) ?: throw IOException(when {
            selectedPartId != null -> "선택한 원본 파일을 찾을 수 없습니다."
            else -> "Plex 서버에 직접 재생할 수 있는 원본 파일이 없습니다."
        })

    private fun originalPlayback(row: JSONObject, item: MediaItem, file: PlaybackPart, resolved: VersionSet,
        audioIndex: Int? = null): PlaybackSpec {
        val selected = mediaItem(row, item.libraryId, resolved)?.withListedEpisodeContext(item)?.takeIf { it.playable }
            ?: throw IOException("이 작품은 재생할 수 없습니다.")
        val media = file.media
        val part = file.part
        val duration = part.optLong("duration").takeIf { it > 0 }
            ?: if (file.partCount == 1) media.optLong("duration").takeIf { it > 0 } ?: selected.durationMs else 0L
        val offset = file.timelineOffsetMs
        val localResume = if (offset != null && selected.resumeMs >= offset &&
            (duration <= 0 || selected.resumeMs - offset < duration)) selected.resumeMs - offset else 0L
        val localMarkers = if (offset == null || (file.partCount > 1 && duration <= 0)) emptyList() else selected.markers.mapNotNull { marker ->
            if (marker.endMs <= offset) return@mapNotNull null
            val start = (marker.startMs - offset).coerceAtLeast(0)
            val end = (marker.endMs - offset).let { if (duration > 0) it.coerceAtMost(duration) else it }
            if (end > start) marker.copy(startMs = start, endMs = end) else null
        }
        val partId = part.getInt("id")
        val streams = part.rows("Stream")
        val audio = streams.filter { it.optInt("streamType") == 2 }
        val activeAudio = audioIndex?.let { index -> audio.firstOrNull { it.indexOrNull("index") == index } }
            ?: audio.firstOrNull { it.flag("selected") } ?: audio.firstOrNull()
        val external = streams.filter { it.optInt("streamType") == 3 }.mapNotNull { stream ->
            val url = resource(stream.stringOrNull("key")) ?: return@mapNotNull null
            val codec = stream.optString("codec").lowercase()
            val mime = when (codec) {
                "srt", "subrip" -> "application/x-subrip"
                "ass", "ssa" -> "text/x-ssa"
                "vtt", "webvtt" -> "text/vtt"
                "smi", "sami" -> "application/x-sami"
                "ttml", "dfxp" -> "application/ttml+xml"
                else -> return@mapNotNull null
            }
            val id = stream.intOrNull("id") ?: return@mapNotNull null
            SubtitleTrack(id, stream.stringOrNull("displayTitle") ?: stream.stringOrNull("language") ?: "자막 $id",
                url.toString(), mime, source = "external", language = stream.stringOrNull("languageCode"),
                format = codec, forced = stream.flag("forced"), sdh = stream.flag("hearingImpaired"), title = stream.stringOrNull("title"))
        }
        val selectedSubtitle = streams.firstOrNull { it.optInt("streamType") == 3 && it.flag("selected") }?.intOrNull("id")
        return PlaybackSpec(
            title = selected.title, itemId = selected.id, libraryId = selected.libraryId, partId = partId,
            url = requireNotNull(resource(part.getString("key"))).toString(),
            sourceItem = selected.copy(playbackPartId = partId, navigationPartId = partId,
                resolutionLabel = file.resolutionHeight()?.let(::resolutionLabel)
                    ?: item.resolutionLabel?.takeIf { item.playbackPartId == partId }),
            durationMs = duration, resumeMs = localResume, subtitles = external, markers = localMarkers,
            sessionId = UUID.randomUUID().toString(), viewItemId = selected.viewItemId, decision = "direct_play",
            selectedAudioCodec = activeAudio?.stringOrNull("codec") ?: media.stringOrNull("audioCodec"),
            selectedAudioStreamIndex = activeAudio?.indexOrNull("index"),
            selectedAudioStreamOrdinal = activeAudio?.let(audio::indexOf),
            selectedAudioLanguage = activeAudio?.stringOrNull("languageCode"),
            sourceVideoCodec = media.stringOrNull("videoCodec"), sourceContainer = part.stringOrNull("container") ?: media.stringOrNull("container"),
            selectedSubtitleId = selectedSubtitle?.takeIf { id -> external.any { it.id == id } },
            plexTimelineOffsetMs = offset,
            plexTimelineDurationMs = if (file.partCount > 1) file.timelineDurationMs else duration,
            plexPartIndex = file.partIndex, plexPartCount = file.partCount,
        )
    }

    /** A converted MKV only carries one native subtitle. Expose the source part's text
     * streams to the adjustable app timeline too, without reading any of them here.
     * The loader sends credentials only to this PMS and refuses redirects. */
    private fun extractedSubtitle(itemId: Int, file: PlaybackPart, stream: JSONObject): SubtitleTrack? {
        val id = stream.intOrNull("id") ?: return null
        val codec = stream.optString("codec").lowercase()
        if (codec !in PLEX_TEXT_CODECS) return null
        // Full part-relative timeline, independent of the video seek position and encoder session.
        val url = requireNotNull(resource("/video/:/transcode/universal/subtitles")).newBuilder().apply {
            addQueryParameter("path", "/library/metadata/$itemId")
            addQueryParameter("mediaIndex", file.mediaIndex.toString())
            addQueryParameter("partIndex", file.partIndex.toString())
            addQueryParameter("subtitleStreamID", id.toString())
            // Request a separate text rendition only when the MKV cannot carry it.
            // This endpoint returns the subtitle body, never the video itself.
            addQueryParameter("protocol", "dash")
            addQueryParameter("directPlay", "0")
            addQueryParameter("directStream", "1")
            addQueryParameter("fastSeek", "1")
            addQueryParameter("hasMDE", "1")
            addQueryParameter("subtitles", "sidecar")
            addQueryParameter("advancedSubtitles", "text")
            addQueryParameter("offset", "0")
            val session = UUID.randomUUID().toString()
            addQueryParameter("session", session)
            addQueryParameter("transcodeSessionId", session)
            addQueryParameter("X-Plex-Client-Profile-Name", "Generic")
            addQueryParameter("X-Plex-Platform", "Generic")
            addQueryParameter("X-Plex-Product", PLEX_PRODUCT_NAME)
            addQueryParameter("X-Plex-Version", headers.getValue("X-Plex-Version"))
            addQueryParameter("X-Plex-Client-Identifier", headers.getValue("X-Plex-Client-Identifier"))
            addQueryParameter("X-Plex-Language", "ko")
            addQueryParameter("X-Plex-Client-Profile-Extra",
                "add-transcode-target(type=videoProfile&context=streaming&protocol=dash&container=mp4&videoCodec=h264&audioCodec=aac)+" +
                    "add-transcode-target(type=subtitleProfile&protocol=http&context=all&subtitleCodec=srt&container=srt)")
        }.build()
        return SubtitleTrack(id, stream.stringOrNull("displayTitle") ?: stream.stringOrNull("language") ?: "자막 $id",
            url.toString(), "application/x-subrip", source = PLEX_EXTRACTED_TEXT,
            language = stream.stringOrNull("languageCode"), streamIndex = stream.indexOrNull("index"),
            format = "srt", forced = stream.flag("forced"), sdh = stream.flag("hearingImpaired"),
            title = stream.stringOrNull("title"))
    }

    internal suspend fun convertPlayback(spec: PlaybackSpec, height: Int?, positionMs: Long,
        audioIndex: Int?, subtitleIndex: Int?): PlaybackSpec {
        val source = spec.sourceItem?.takeIf { it.id == spec.itemId }
            ?: throw ApiException("재생 중인 Plex 항목을 확인할 수 없습니다.")
        val row = metadata(source.id, playbackPreparation = true)
        return convertPlaybackFromMetadata(spec, height, positionMs, audioIndex, subtitleIndex, row)
    }

    private suspend fun convertPlaybackFromMetadata(spec: PlaybackSpec, height: Int?, positionMs: Long,
        audioIndex: Int?, subtitleIndex: Int?, row: JSONObject, resolved: VersionSet? = null,
        requireCurrent: () -> Unit = {}): PlaybackSpec {
        val source = spec.sourceItem?.takeIf { it.id == spec.itemId && row.metadataId() == it.id }
            ?: throw ApiException("재생 중인 Plex 항목을 확인할 수 없습니다.")
        val profile = height?.let { plexResolution(it) }
        val versions = row.rows("Media")
        val (file, original) = withContext(Dispatchers.Default) {
            val freshVersions = resolved ?: playbackVersions(versions)
            val file = selectVersion(freshVersions, spec.partId)
            file to originalPlayback(row, source, file, freshVersions, audioIndex)
        }
        val position = positionMs.coerceIn(0, original.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val current = original.copy(resumeMs = position, sessionId = spec.sessionId ?: original.sessionId,
            qualitySelectionExplicit = spec.qualitySelectionExplicit)
        if (profile == null) return current

        val streams = file.part.rows("Stream")
        val audio = streams.filter { it.optInt("streamType") == 2 }
        val selectedAudio = current.selectedAudioStreamOrdinal?.let(audio::getOrNull)
        val embedded = streams.filter { it.optInt("streamType") == 3 && it.stringOrNull("key") == null }
        // A converted MKV renumbers tracks. On subsequent changes retain the source PMS ID.
        val priorSubtitleId = if (spec.isServerConversion) resource(spec.url)?.queryParameter("subtitleStreamID")?.toIntOrNull() else null
        val text = embedded.filter { it.optString("codec").lowercase() in PLEX_TEXT_CODECS && it.intOrNull("id") != null }
        val selectedSub = when {
            // A user choice comes from the source list, never a renumbered MKV track.
            spec.isServerConversion && subtitleIndex != null -> {
                val chosen = spec.subtitles.singleOrNull { it.isPlexExtractedText && it.streamIndex == subtitleIndex }
                text.singleOrNull { chosen != null && it.intOrNull("id") == chosen.id && it.indexOrNull("index") == subtitleIndex }
                    ?: throw ApiException("선택한 자막이 이 파일에 없습니다. 자막 목록을 다시 확인해 주세요.")
            }
            priorSubtitleId != null -> embedded.firstOrNull { it.intOrNull("id") == priorSubtitleId }
            subtitleIndex != null -> embedded.firstOrNull { it.indexOrNull("index") == subtitleIndex }
            else -> embedded.firstOrNull { it.flag("selected") } ?: if (current.selectedSubtitleId != null) null else
                text.firstOrNull { it.optString("languageCode").lowercase() in setOf("ko", "kor") }
                    ?: text.firstOrNull { it.flag("default") } ?: text.firstOrNull()
        }
        val transcodeSession = UUID.randomUUID().toString()
        // The profile is itself a list of URL-encoded settings, then encoded once
        // more as a single query parameter. Never permit a higher bitrate fallback.
        val extra = listOf(
            "add-limitation(scope=videoCodec&scopeName=*&type=upperBound&name=video.bitrate&value=${profile.second}&replace=true)",
            "add-transcode-target(type=videoProfile&context=streaming&protocol=http&container=mkv&videoCodec=h264&audioCodec=aac&subtitleCodec=srt%2Cass%2Cpgs%2Cvobsub)",
        ).joinToString("+")
        val params = linkedMapOf(
            "path" to "/library/metadata/${spec.itemId}", "mediaIndex" to file.mediaIndex.toString(), "partIndex" to file.partIndex.toString(),
            "hasMDE" to "1", "autoAdjustQuality" to "0", "videoQuality" to "100",
            "protocol" to "http", "directPlay" to "0", "directStream" to "0", "directStreamAudio" to "0",
            "videoResolution" to profile.first, "maxVideoBitrate" to profile.second.toString(), "videoBitrate" to profile.second.toString(),
            "offset" to plexOffsetSeconds(position), "fastSeek" to "1",
            "subtitles" to (if (selectedSub != null) "embedded" else "none"),
            "subtitleStreamID" to (selectedSub?.intOrNull("id") ?: 0).toString(),
            "transcodeSessionId" to transcodeSession, "session" to transcodeSession,
            "X-Plex-Session-Identifier" to requireNotNull(current.sessionId),
            "X-Plex-Client-Identifier" to headers.getValue("X-Plex-Client-Identifier"),
            "X-Plex-Client-Profile-Name" to "Generic", "X-Plex-Platform" to "Generic",
            "X-Plex-Product" to PLEX_PRODUCT_NAME, "X-Plex-Version" to headers.getValue("X-Plex-Version"),
            "X-Plex-Client-Profile-Extra" to extra,
        )
        if (selectedSub?.optString("codec")?.lowercase() !in setOf("pgs", "vobsub", "dvd_subtitle", "hdmv_pgs_subtitle"))
            params["advancedSubtitles"] = "text"
        selectedAudio?.intOrNull("id")?.let { params["audioStreamID"] = it.toString() }
        requireCurrent()
        suspend fun approvedDecision(): JSONObject {
            val decision = try { request(TRANSCODE_DECISION_PATH, params, playbackPreparation = true) }
                catch (error: PlexRequestException) { throw ApiException(error.message ?: "Plex 서버가 변환을 거부했습니다.", error.status) }
            requireCurrent()
            // PMS can omit individual codes. An explicit direct-only decision must
            // never be overridden by a generic success, even for the same media ID.
            fun code(key: String): Int? = if (!decision.has(key)) null
                else decision.opt(key)?.toString()?.toIntOrNull()?.takeIf { it >= 0 }
                    ?: throw ApiException("Plex 변환 응답을 확인할 수 없습니다.")
            val general = code("generalDecisionCode")
            val transcode = code("transcodeDecisionCode")
            val mde = code("mdeDecisionCode")
            if ((code("terminationCode") ?: 0) > 0 || listOfNotNull(general, transcode, mde).any { it >= 2000 } ||
                (transcode ?: general ?: mde) != 1001)
                throw ApiException("Plex 서버에서 선택한 해상도로 변환할 수 없습니다.")
            return decision
        }
        val decision = approvedDecision()
        val extracted = embedded.mapNotNull { extractedSubtitle(current.itemId, file, it) }
            .filterNot { track -> current.subtitles.any { it.id == track.id } }.distinctBy { it.id }
        val embeddedId = selectedSub?.intOrNull("id")
        // Never layer an editable cue over a server-burned copy. A new stream
        // without embedded text requires a fresh decision with the very same cap.
        if (extracted.any { it.id == embeddedId } && decision.burnsSubtitle()) {
            params["subtitles"] = "none"
            params["subtitleStreamID"] = "0"
            params["skipSubtitles"] = "1"
            params["session"] = UUID.randomUUID().toString()
            params["transcodeSessionId"] = params.getValue("session")
            requireCurrent()
            if (approvedDecision().burnsSubtitle())
                throw ApiException("Plex 서버에서 자막을 분리할 수 없습니다.")
        }
        // Progressive MKV is one authenticated request. No credentials are passed to a global MPV header list.
        val stream = requireNotNull(resource("/video/:/transcode/universal/start.mkv")).newBuilder().apply {
            params.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build()
        return current.copy(url = stream.toString(), conversionHeight = height, streamStartPositionMs = position,
            decision = "transcode", subtitles = current.subtitles + extracted,
            selectedSubtitleId = embeddedId ?: current.selectedSubtitleId)
    }

    private fun JSONObject.burnsSubtitle(): Boolean = rows("Metadata").any { item ->
        item.rows("Media").any { media ->
            media.rows("Part").any { part ->
                part.optString("subtitleDecision").equals("burn", true) ||
                    part.rows("Stream").any { it.optInt("streamType") == 3 && it.optString("decision").equals("burn", true) }
            }
        }
    }

    /** The old HTTP stream is already closed. Release its encoder without delaying the new player. */
    internal fun stopTranscode(session: String) {
        val url = requireNotNull(resource("/video/:/transcode/universal/stop")).newBuilder()
            .addQueryParameter("session", session).addQueryParameter("transcodeSessionId", session).build()
        val request = Request.Builder().url(url).apply {
            this@PlexClient.headers.forEach { (name, value) -> header(name, value) }
        }.build()
        http.newCall(request).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) = response.close()
            override fun onFailure(call: Call, e: IOException) = Unit
        })
    }

    private fun plexResolution(height: Int): Pair<String, Int> = when (height) {
        1080 -> "1920x1080" to 8000
        720 -> "1280x720" to 4000
        480 -> "854x480" to 1500
        else -> throw ApiException("지원하지 않는 Plex 해상도입니다.")
    }

    suspend fun neighbors(spec: PlaybackSpec, includePrevious: Boolean = true): PlaybackNeighbors {
        val item = spec.sourceItem?.takeIf { it.type == "episode" } ?: return PlaybackNeighbors()
        val show = item.showId ?: return PlaybackNeighbors(currentEpisode = item)
        val preferredHeight = spec.sourceHeight()
        var complete = true
        val showRows = allChildren(show, item.libraryId, preferredHeight) { complete = false }
        val seasons = showRows.filter { it.type == "season" && it.libraryId == item.libraryId &&
            (it.showId == null || it.showId == show) }.sortedBy { it.seasonNumber }
        val byFolder = item.folderKey?.let { key ->
            seasons.indexOfFirst { key == "/library/metadata/${it.id}/children" }.takeIf { it >= 0 }
        }
        // Plex can retain an obsolete parent key after a library move. A season
        // number is only a search hint: below we still require the exact current
        // episode in this show's same-library children before exposing a neighbor.
        val byNumber = item.seasonNumber?.let { number ->
            seasons.indices.filter { seasons[it].seasonNumber == number }.singleOrNull()
        }
        val candidates = listOfNotNull(byFolder, byNumber).distinct()
        fun sameEpisode(row: MediaItem): Boolean = row.id == item.id &&
            (item.seasonNumber == null || row.seasonNumber == item.seasonNumber) &&
            (item.episodeNumber == null || row.episodeNumber == item.episodeNumber)
        // Dropping an unnumbered row before sorting could skip the next episode.
        // Bound additional reads, preserving season listings that already need
        // an individual detail request for every missing episode index.
        var extraDetailReads = 0
        suspend fun numbered(row: MediaItem, seasonChild: Boolean = false): MediaItem {
            if (row.showId == show && row.seasonNumber != null && row.episodeNumber != null) return row
            if ((!seasonChild || row.episodeNumber != null) && ++extraDetailReads > 8)
                throw IOException("회차 상세 정보 조회 한도를 초과했습니다.")
            val actual = detail(row, preferredHeight)
            if (actual.type != "episode" || actual.id != row.id || actual.libraryId != item.libraryId ||
                actual.showId != show || actual.seasonNumber == null || actual.episodeNumber == null ||
                (row.folderKey != null && actual.folderKey != row.folderKey) ||
                (row.seasonNumber != null && actual.seasonNumber != row.seasonNumber) ||
                (row.episodeNumber != null && actual.episodeNumber != row.episodeNumber))
                throw IOException("회차 정보를 확인하지 못했습니다.")
            return actual
        }
        // Some libraries hide seasons or omit the season key and number. Only
        // use an episode list anchored by this exact episode within the same show.
        if (candidates.isEmpty()) {
            val rows = if (showRows.any { it.type == "episode" }) showRows
                else allChildren(show, item.libraryId, preferredHeight, allLeaves = true) { complete = false }
            val episodes = rows.filter { it.type == "episode" && it.libraryId == item.libraryId &&
                (it.showId == null || it.showId == show) }.map { numbered(it) }
                .sortedWith(compareBy<MediaItem> { it.seasonNumber }.thenBy { it.episodeNumber })
            if (episodes.none(::sameEpisode)) return PlaybackNeighbors(currentEpisode = item)
            return episodeNeighbors(item, episodes, preferredHeight, includePrevious,
                complete = { complete && episodes.size == rows.size }) { emptyList() }
        }
        if (showRows.size != seasons.size || seasons.any { it.seasonNumber == null }) complete = false
        suspend fun seasonEpisodes(index: Int): List<MediaItem> {
            val parent = seasons[index]
            val season = parent.copy(showId = parent.showId ?: show,
                showTitle = parent.showTitle ?: item.showTitle?.takeIf {
                    parent.libraryId == item.libraryId && (parent.showId == null || parent.showId == show)
                })
            val children = children(season, preferredHeight) { complete = false }
            fun belongs(it: MediaItem) =
                it.type == "episode" && it.showId == show && it.libraryId == item.libraryId &&
                    (season.seasonNumber == null || it.seasonNumber == season.seasonNumber) &&
                    it.folderKey == "/library/metadata/${parent.id}/children"
            val episodes = children.filter(::belongs)
                .map { numbered(it, seasonChild = true) }.sortedBy { it.episodeNumber }
            if (children.size != episodes.size) complete = false
            return episodes
        }
        // A stored folder can also point to another still-existing season. Only
        // accept one candidate with the exact current episode and consistent
        // known numbering; contradictory server responses must fail closed.
        var matched: Pair<Int, List<MediaItem>>? = null
        for (candidate in candidates) {
            val rows = seasonEpisodes(candidate)
            if (rows.any(::sameEpisode)) {
                if (matched != null) return PlaybackNeighbors(currentEpisode = item)
                matched = candidate to rows
            }
        }
        val (season, episodes) = matched ?: return PlaybackNeighbors(currentEpisode = item)
        return episodeNeighbors(item, episodes, preferredHeight, includePrevious, complete = { complete }) { step ->
            var cursor = season + step
            while (cursor in seasons.indices) {
                val rows = seasonEpisodes(cursor)
                if (rows.isNotEmpty()) return@episodeNeighbors rows
                cursor += step
            }
            emptyList()
        }
    }

    private suspend fun episodeNeighbors(item: MediaItem, episodes: List<MediaItem>, preferredHeight: Int?,
        includePrevious: Boolean, complete: () -> Boolean, adjacent: suspend (Int) -> List<MediaItem>): PlaybackNeighbors {
        val index = episodes.indexOfFirst { it.id == item.id }
        if (index < 0) return PlaybackNeighbors(currentEpisode = item)
        val previous = if (includePrevious) episodes.getOrNull(index - 1) ?: adjacent(-1).lastOrNull() else null
        // A second edition can be listed as another row with the same episode
        // number. Keep it available for manual navigation, skip it for autoplay.
        val current = episodes[index]
        fun MediaItem.sameNumber(other: MediaItem) = seasonNumber == other.seasonNumber &&
            episodeNumber == other.episodeNumber
        val future = episodes.drop(index + 1).dropWhile { it.sameNumber(current) }.ifEmpty { adjacent(1) }
        val editions = future.takeWhile { it.sameNumber(future.first()) }
        // A compact season listing may omit the video streams. Resolve missing
        // heights only within the immediate next episode, never a later one.
        val candidates = if (preferredHeight != null && editions.size > 1 &&
            editions.none { playbackResolutionHeight(it.resolutionLabel) == preferredHeight }) {
            editions.map { row ->
                if (playbackResolutionHeight(row.resolutionLabel) != null) row else {
                    val resolved = detail(row, preferredHeight)
                    if (resolved.id != row.id || resolved.showId != row.showId || resolved.libraryId != row.libraryId ||
                        !resolved.sameNumber(row)) throw IOException("회차 정보를 확인하지 못했습니다.")
                    resolved
                }
            }
        } else editions
        val following = candidates.closest(preferredHeight) { playbackResolutionHeight(it.resolutionLabel) }
        suspend fun playable(row: MediaItem) = if (row.navigationPartId == null) detail(row, preferredHeight) else row
        val nextEpisode = following?.let { playable(it) }
        val manual = episodes.getOrNull(index + 1)
        val next = if (includePrevious && manual != null && manual != following) playable(manual) else nextEpisode
        return PlaybackNeighbors(previous, next, nextEpisode, current, finalEpisode = complete() &&
            following == null && current.seasonNumber != null && current.episodeNumber != null)
    }

    suspend fun timeline(spec: PlaybackSpec, positionMs: Long, durationMs: Long, state: String) {
        require(state in timelineStates)
        val (position, duration) = if (spec.plexPartCount > 1) {
            val offset = spec.plexTimelineOffsetMs
            val total = spec.plexTimelineDurationMs
            val localDuration = spec.durationMs
            if (offset == null || offset < 0 || total <= 0 || offset > total || localDuration <= 0 ||
                localDuration > total - offset || spec.plexPartIndex !in 0 until spec.plexPartCount)
                throw ApiException("선택한 파일의 Plex 전체 재생 위치를 확인할 수 없어 진행 상황을 저장하지 못했습니다.")
            (offset + positionMs.coerceIn(0, localDuration)) to total
        } else positionMs.coerceAtLeast(0) to durationMs.coerceAtLeast(0)
        val query = mutableMapOf("ratingKey" to spec.itemId.toString(), "key" to "/library/metadata/${spec.itemId}",
            "state" to state, "time" to position.toString(), "duration" to duration.toString(),
            "identifier" to "com.plexapp.plugins.library")
        spec.sessionId?.let { query["X-Plex-Session-Identifier"] = it }
        request("/:/timeline", query, expectContainer = false, playbackControl = true)
    }

    suspend fun setWatched(itemId: Int, watched: Boolean) {
        request(if (watched) "/:/scrobble" else "/:/unscrobble",
            mapOf("identifier" to "com.plexapp.plugins.library", "key" to itemId.toString()),
            expectContainer = false, playbackControl = true)
    }

    private companion object {
        val http = MediaHttpTransport.newBuilder()
            .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = 2 })
            .callTimeout(30, TimeUnit.SECONDS).build()
        // Keep five slots per origin: two browsing, two preparation, one progress.
        // Shared connections do not make a slow library/search queue block starting a video.
        val playbackHttp = http.newBuilder().dispatcher(okhttp3.Dispatcher(http.dispatcher.executorService).apply {
            maxRequestsPerHost = 2
        }).build()
        val controlHttp = http.newBuilder().dispatcher(okhttp3.Dispatcher(http.dispatcher.executorService).apply {
            maxRequestsPerHost = 1
        }).build()
        // Collection metadata uses the catalog queue and must not replay an uncertain write.
        val collectionHttp = http.newBuilder().retryOnConnectionFailure(false).build()
        val videoTypes = setOf("movie", "show", "season", "episode")
        val timelineStates = setOf("playing", "paused", "buffering", "stopped")
        val markerTypes = setOf("intro", "credits", "recap", "preview")
        fun paging(offset: Int, limit: Int) =
            mapOf("X-Plex-Container-Start" to offset.toString(), "X-Plex-Container-Size" to limit.toString())
        fun JSONObject.rows(key: String): List<JSONObject> {
            val array = optJSONArray(key) ?: return emptyList()
            return (0 until array.length()).mapNotNull(array::optJSONObject)
        }
        fun JSONObject.flag(key: String) = optBoolean(key) || optInt(key) == 1
    }
}
