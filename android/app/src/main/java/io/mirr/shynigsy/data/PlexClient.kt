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

internal fun plexOffsetSeconds(positionMs: Long): String =
    java.math.BigDecimal.valueOf(positionMs, 3).stripTrailingZeros().toPlainString()

data class PlexLibraryPage(val items: List<MediaItem>, val total: Int, val nextOffset: Int,
    val personSearchIncomplete: Boolean = false)
data class PlexItemInfo(val item: MediaItem, val versions: List<MediaVersion>, val cast: List<CastMember>, val files: List<MediaFileInfo>)

internal class PlexRequestException(val status: Int, message: String) : IOException(message), HttpStatusFailure {
    override val httpStatus: Int get() = status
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
                            JSONObject(text).getJSONObject("MediaContainer").apply {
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

    private suspend fun allChildren(id: Int, libraryId: Int): List<MediaItem> {
        val result = linkedMapOf<Int, MediaItem>()
        val limit = 100
        var offset = 0
        while (true) {
            val container = request("/library/metadata/$id/children", paging(offset, limit) + ("includeMedia" to "1"))
            val (rowCount, items) = withContext(Dispatchers.Default) {
                val rows = container.rows("Metadata")
                rows.size to rows.mapNotNull { mediaItem(it, libraryId) }
            }
            val previous = result.size
            items.forEach { result[it.id] = it }
            offset += rowCount
            if (rowCount == 0 || result.size == previous) break
            val total = container.indexOrNull("totalSize")
            if (total != null && offset >= total) break
            if (total == null && rowCount < limit) break
        }
        return result.values.toList()
    }

    suspend fun children(item: MediaItem): List<MediaItem> = allChildren(item.id, item.libraryId).map { child ->
        // A season's children endpoint identifies the parent even when Plex omits the
        // repeated parent fields from each row. Explicit row values remain authoritative.
        if (item.type == "show" && child.type == "season" && child.showId == null) {
            child.copy(showId = item.id, viewItemId = item.id)
        } else if (item.type == "season" && child.type == "episode") {
            val show = child.showId ?: item.showId
            child.copy(showId = show, viewItemId = show ?: child.viewItemId,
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
        val row = container.rows("Metadata").firstOrNull { it.intOrNull("ratingKey") == id }
            ?: throw IOException("Plex 서버에서 작품을 찾을 수 없습니다.")
        if (row.intOrNull("librarySectionID") == null) container.intOrNull("librarySectionID")?.let { row.put("librarySectionID", it) }
        return row
    }

    suspend fun detail(item: MediaItem): MediaItem {
        val row = metadata(item.id)
        return withContext(Dispatchers.Default) {
            mediaItem(row, item.libraryId)?.withListedEpisodeContext(item)
                ?: throw IOException("작품 정보를 읽지 못했습니다.")
        }
    }

    private fun MediaItem.withListedEpisodeContext(listed: MediaItem): MediaItem {
        if (type != "episode" || listed.type != type || id != listed.id || libraryId != listed.libraryId ||
            (showId != null && listed.showId != null && showId != listed.showId) ||
            (folderKey != null && listed.folderKey != null && folderKey != listed.folderKey)) return this
        val show = showId ?: listed.showId
        return copy(showId = show, viewItemId = show ?: viewItemId, folderKey = folderKey ?: listed.folderKey,
            seasonNumber = seasonNumber ?: listed.seasonNumber, episodeNumber = episodeNumber ?: listed.episodeNumber)
    }

    suspend fun itemInfo(item: MediaItem): PlexItemInfo {
        val row = metadata(item.id)
        return withContext(Dispatchers.Default) {
            val resolved = playbackVersions(row.rows("Media"))
            val updated = mediaItem(row, item.libraryId, resolved)?.withListedEpisodeContext(item)
                ?: throw IOException("작품 정보를 읽지 못했습니다.")
            val versions = resolved.values.map { media ->
                val part = media.rows("Part").first()
                val resolution = media.stringOrNull("videoResolution")?.let {
                    when { it.equals("4k", true) -> "2160p"; it.all(Char::isDigit) -> "${it}p"; else -> it }
                } ?: media.intOrNull("height")?.let { "${it}p" }
                MediaVersion(part.getInt("id"), resolution ?: "원본", resolution, media.stringOrNull("videoCodec"),
                    media.stringOrNull("audioCodec"), part.optLong("size").takeIf { it > 0 },
                    media.optLong("bitrate").takeIf { it > 0 }?.times(1000), updated.id)
            }
            PlexItemInfo(updated, versions, plexCast(row, this@PlexClient), plexFiles(row))
        }
    }

    private fun isPlayableVersion(version: JSONObject): Boolean {
        val parts = version.rows("Part")
        return parts.isNotEmpty() && parts.all { part ->
            part.intOrNull("id") != null && resource(part.stringOrNull("key")) != null &&
                (!part.has("exists") || part.flag("exists")) && (!part.has("accessible") || part.flag("accessible"))
        } && parts.map { it.intOrNull("id") }.distinct().size == parts.size
    }

    private data class SplitName(val folder: String, val stem: String, val tag: String, val extension: String, val number: Int)

    /** Server paths are used only for this in-memory comparison, never as URLs or logs. */
    private fun splitName(part: JSONObject): SplitName? {
        val raw = part.stringOrNull("file")?.takeIf { it.length <= 4096 && it.none { c -> c.code < 32 } } ?: return null
        if (raw.contains("://")) return null
        val path = raw.replace('\\', '/')
        if (!path.startsWith('/') && !Regex("^[A-Za-z]:/").containsMatchIn(path)) return null
        if (path.split('/').any { it == "." || it == ".." }) return null
        val slash = path.lastIndexOf('/')
        if (slash < 0 || slash == path.lastIndex) return null
        var folder = if (slash == 0) "/" else path.substring(0, slash)
        if (Regex("^[A-Za-z]:/").containsMatchIn(path)) folder = folder.substring(0, 1).lowercase() + folder.substring(1)
        val name = path.substring(slash + 1)
        val match = Regex("(?i)^(?:(.+?)[ ._\\-]*)?(cd|disc|disk|dvd|part|pt)[ ._\\-]*0*([0-9]{1,4})\\.([a-z0-9]{1,8})$").matchEntire(name) ?: return null
        val stem = match.groupValues[1].trimEnd(' ', '.', '_', '-')
        return SplitName(folder, stem, match.groupValues[2].lowercase(java.util.Locale.ROOT),
            match.groupValues[4].lowercase(java.util.Locale.ROOT), match.groupValues[3].toInt())
    }

    private data class SplitCandidate(val index: Int, val media: JSONObject, val part: JSONObject, val name: SplitName)
    private data class VersionSet(val values: List<JSONObject>, val unsafePartIds: Set<Int>)

    /** Do not infer stacking from a matching title, resolution or list order. */
    private fun playbackVersions(versions: List<JSONObject>): VersionSet {
        val candidates = versions.flatMapIndexed { index, media ->
            val parts = media.rows("Part")
            if (parts.size != 1) return@flatMapIndexed emptyList()
            parts.mapNotNull { part ->
                splitName(part)?.let { name -> SplitCandidate(index, media, part, name) }
            }
        }
        val allIds = versions.flatMap { it.rows("Part") }.mapNotNull { it.intOrNull("id") }
        val duplicates = allIds.groupingBy { it }.eachCount().filterValues { it != 1 }.keys
        val replacements = mutableMapOf<Int, JSONObject>()
        val absorbed = mutableSetOf<Int>()
        val unsafe = mutableSetOf<Int>()
        val groups = candidates.groupBy { listOf(it.name.folder, it.name.stem, it.name.tag) }
        for (items in groups.values) {
            // Already-stacked Parts in a single Media keep their existing behavior.
            if (items.size < 2 || items.map { it.index }.distinct().size == 1) continue
            fun reject() { unsafe += items.mapNotNull { it.part.intOrNull("id") } }
            if (items.size !in 2..8 || items.any { it.media.rows("Part").size != 1 }) { reject(); continue }
            val sorted = items.sortedBy { it.name.number }
            if (sorted.map { it.name.number } != (1..sorted.size).toList()) { reject(); continue }
            if (sorted.map { it.name.extension }.distinct().size != 1) { reject(); continue }
            if (sorted.any { (it.part.intOrNull("id") ?: 0) <= 0 || it.part.intOrNull("id")?.let { id -> id in duplicates } == true ||
                    !isPlayableVersion(it.media) || it.part.optLong("duration") <= 0 }) { reject(); continue }
            val durations = sorted.map { it.part.optLong("duration") }
            if (durations.sumOf { it.toDouble() } >= Long.MAX_VALUE.toDouble() / 1000) { reject(); continue }
            val containers = sorted.map { (it.part.stringOrNull("container") ?: it.media.stringOrNull("container"))
                ?.lowercase(java.util.Locale.ROOT) }
            if (containers.any { it == null } || containers.distinct().size != 1) { reject(); continue }
            val streams = sorted.map { candidate -> candidate.part.rows("Stream").filter {
                it.optInt("streamType") in 1..3 && !(it.optInt("streamType") == 3 && it.stringOrNull("key") != null)
            } }
            if (streams.any { list -> list.count { it.optInt("streamType") == 1 } != 1 || list.any { it.stringOrNull("codec") == null } }) { reject(); continue }
            val declaredAudio = sorted.map { it.media.stringOrNull("audioCodec")?.lowercase(java.util.Locale.ROOT) }
            if (declaredAudio.filterNotNull().distinct().size > 1 ||
                streams.indices.any { i -> declaredAudio[i] != null && streams[i].none { it.optInt("streamType") == 2 } }) {
                reject(); continue
            }
            fun flagValue(stream: JSONObject, key: String): String? = when (val value = stream.opt(key)) {
                is Boolean -> value.toString()
                is Number -> if (value.toInt() == 1) "true" else if (value.toInt() == 0) "false" else "invalid"
                is String -> when (value.lowercase(java.util.Locale.ROOT)) {
                    "1", "true" -> "true"
                    "0", "false" -> "false"
                    else -> "invalid"
                }
                null, JSONObject.NULL -> null
                else -> "invalid"
            }
            fun fingerprint(stream: JSONObject): List<String?> = listOf(
                stream.optInt("streamType").toString(), stream.stringOrNull("codec")?.lowercase(java.util.Locale.ROOT),
                stream.stringOrNull("languageCode")?.lowercase(java.util.Locale.ROOT),
                stream.stringOrNull("language")?.lowercase(java.util.Locale.ROOT), stream.intOrNull("channels")?.toString(),
                stream.stringOrNull("title"), flagValue(stream, "forced"), flagValue(stream, "hearingImpaired"),
            )
            val firstTracks = streams.first().map(::fingerprint)
            if (streams.any { list -> list.any { stream ->
                    flagValue(stream, "forced") == "invalid" || flagValue(stream, "hearingImpaired") == "invalid"
                } || list.map(::fingerprint) != firstTracks }) { reject(); continue }
            val merged = JSONObject(sorted.first().media.toString()).put("Part", JSONArray(sorted.map { it.part }))
            val firstPosition = items.minOf { it.index }
            replacements[firstPosition] = merged
            absorbed += items.map { it.index }.filter { it != firstPosition }
        }
        val playable = versions.mapIndexedNotNull { index, media ->
            if (index in absorbed) null else (replacements[index] ?: media).takeIf(::isPlayableVersion)
        }
        return VersionSet(playable, unsafe)
    }

    /** EDL matches tracks heuristically. Reject known differences, and disclose missing evidence. */
    private fun multipartTracksUnverified(parts: List<JSONObject>): Boolean {
        if (parts.size < 2) return false
        val tracks = parts.map { part -> part.rows("Stream").filter {
            it.optInt("streamType") in 1..3 && !(it.optInt("streamType") == 3 && it.stringOrNull("key") != null)
        } }
        val known = tracks.filter { it.isNotEmpty() }
        val first = known.firstOrNull()
        if (first != null) for (other in known.drop(1)) {
            if (first.size != other.size || first.zip(other).any { (a, b) ->
                val ac = a.stringOrNull("codec"); val bc = b.stringOrNull("codec")
                val al = a.stringOrNull("languageCode"); val bl = b.stringOrNull("languageCode")
                a.optInt("streamType") != b.optInt("streamType") ||
                    (ac != null && bc != null && !ac.equals(bc, true)) ||
                    (al != null && bl != null && !al.equals(bl, true))
            }) throw IOException("분할 영상 파일의 음성 또는 자막 구성이 서로 달라 재생할 수 없습니다.")
        }
        return tracks.any { list -> list.isEmpty() || list.any { it.stringOrNull("codec") == null } }
    }

    internal fun mediaItem(row: JSONObject, libraryId: Int): MediaItem? =
        mediaItem(row, libraryId, null)

    private fun mediaItem(row: JSONObject, libraryId: Int, resolved: VersionSet?): MediaItem? {
        val id = row.intOrNull("ratingKey") ?: return null
        val type = row.optString("type").takeIf { it in videoTypes } ?: return null
        val index = row.indexOrNull("index")
        val duration = row.optLong("duration").coerceAtLeast(0)
        val offset = row.optLong("viewOffset").coerceAtLeast(0)
        val count = row.indexOrNull("leafCount")
        val watched = row.optInt("viewCount") > 0 ||
            (count != null && count > 0 && row.optInt("viewedLeafCount") >= count)
        val showId = when (type) {
            "episode" -> row.intOrNull("grandparentRatingKey")
            "season" -> row.intOrNull("parentRatingKey")
            else -> null
        }
        val media = row.rows("Media")
        val playableVersion = (resolved ?: playbackVersions(media)).values.firstOrNull()
        val partId = playableVersion?.rows("Part")?.first()?.intOrNull("id")
        val displayVersion = playableVersion ?: media.firstOrNull { !it.has("Part") }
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
            folderKey = row.intOrNull("parentRatingKey")?.let { "/library/metadata/$it/children" },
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
            resolutionLabel = displayVersion?.let {
                mediaResolutionLabel(it.stringOrNull("videoResolution")) ?: mediaResolutionLabel(it.stringOrNull("height"))
            },
        )
    }

    suspend fun playback(item: MediaItem, selectedPartId: Int? = null): PlaybackSpec {
        val row = metadata(item.id, playbackPreparation = true)
        return withContext(Dispatchers.Default) {
            val resolved = playbackVersions(row.rows("Media"))
            originalPlayback(row, item, selectVersion(resolved, selectedPartId), resolved)
        }
    }

    /** One fresh authenticated snapshot belongs only to this start, including its data-saving decision. */
    internal suspend fun preparePlayback(item: MediaItem, selectedPartId: Int?, fromStart: Boolean,
        network: () -> PlaybackNetwork, requireCurrent: () -> Unit = {}): PlaybackSpec {
        val row = metadata(item.id, playbackPreparation = true)
        requireCurrent()
        val (original, resolved) = withContext(Dispatchers.Default) {
            val resolved = playbackVersions(row.rows("Media"))
            originalPlayback(row, item, selectVersion(resolved, selectedPartId), resolved) to resolved
        }
        requireCurrent()
        val prepared = original.copy(resumeMs = if (fromStart) 0L else original.resumeMs)
        return applyPlaybackNetworkQuality(prepared, network()) { source, height, position ->
            requireCurrent()
            convertPlaybackFromMetadata(source, height, position, source.selectedAudioStreamIndex, null, row,
                resolved, requireCurrent)
        }
    }

    private fun selectVersion(resolved: VersionSet, selectedPartId: Int?): JSONObject {
        val selected = resolved.values.firstOrNull { version ->
            selectedPartId == null || version.rows("Part").any { it.intOrNull("id") == selectedPartId }
        } ?: throw IOException(when {
            selectedPartId != null -> "선택한 원본 파일을 찾을 수 없습니다."
            else -> "Plex 서버에 직접 재생할 수 있는 원본 파일이 없습니다."
        })
        if (selected.rows("Part").any { part -> part.intOrNull("id")?.let { it in resolved.unsafePartIds } == true })
            throw IOException("분할 영상 파일의 순서 또는 재생 구성을 확인할 수 없습니다.")
        return selected
    }

    private fun originalPlayback(row: JSONObject, item: MediaItem, media: JSONObject, resolved: VersionSet,
        audioIndex: Int? = null): PlaybackSpec {
        val selected = mediaItem(row, item.libraryId, resolved)?.withListedEpisodeContext(item)?.takeIf { it.playable }
            ?: throw IOException("이 작품은 재생할 수 없습니다.")
        val parts = media.rows("Part")
        val part = parts.first()
        val tracksUnverified = multipartTracksUnverified(parts)
        val totalPartDuration = if (parts.size > 1) {
            parts.map { it.optLong("duration") }.takeIf { durations ->
                durations.all { it > 0 } && durations.sumOf { it.toDouble() } < Long.MAX_VALUE.toDouble() / 1000
            }?.sum() ?: throw IOException("분할 영상의 전체 재생 시간을 확인할 수 없습니다.")
        } else 0L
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
            sourceItem = selected.copy(playbackPartId = partId, navigationPartId = partId),
            durationMs = totalPartDuration.takeIf { it > 0 } ?: selected.durationMs.takeIf { it > 0 } ?: part.optLong("duration"),
            resumeMs = selected.resumeMs, subtitles = if (parts.size > 1) emptyList() else external, markers = selected.markers,
            sessionId = UUID.randomUUID().toString(), viewItemId = selected.viewItemId, decision = "direct_play",
            selectedAudioCodec = activeAudio?.stringOrNull("codec") ?: media.stringOrNull("audioCodec"),
            selectedAudioStreamIndex = activeAudio?.indexOrNull("index"),
            selectedAudioStreamOrdinal = activeAudio?.let(audio::indexOf),
            selectedAudioLanguage = activeAudio?.stringOrNull("languageCode"),
            sourceVideoCodec = media.stringOrNull("videoCodec"), sourceContainer = part.stringOrNull("container") ?: media.stringOrNull("container"),
            multipartUrls = if (parts.size > 1) parts.map { requireNotNull(resource(it.getString("key"))).toString() } else emptyList(),
            multipartDurationsMs = if (parts.size > 1) parts.map { it.optLong("duration") } else emptyList(),
            multipartExternalSubtitles = parts.size > 1 && parts.any { p -> p.rows("Stream").any { it.optInt("streamType") == 3 && it.stringOrNull("key") != null } },
            multipartTracksUnverified = tracksUnverified,
            selectedSubtitleId = selectedSubtitle?.takeIf { id -> parts.size == 1 && external.any { it.id == id } },
        )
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
        val source = spec.sourceItem?.takeIf { it.id == spec.itemId && row.intOrNull("ratingKey") == it.id }
            ?: throw ApiException("재생 중인 Plex 항목을 확인할 수 없습니다.")
        val profile = height?.let { plexResolution(it) }
        val versions = row.rows("Media")
        val (media, original) = withContext(Dispatchers.Default) {
            val freshVersions = resolved ?: playbackVersions(versions)
            val media = selectVersion(freshVersions, spec.partId)
            media to originalPlayback(row, source, media, freshVersions, audioIndex)
        }
        val position = positionMs.coerceIn(0, original.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val current = original.copy(resumeMs = position, sessionId = spec.sessionId ?: original.sessionId,
            qualitySelectionExplicit = spec.qualitySelectionExplicit)
        if (profile == null) return current

        // The server's partIndex=-1 only combines Parts of one Media. Separate Media
        // entries can be joined locally but cannot safely use this transcode API.
        if (versions.none { it === media })
            throw ApiException("분리된 버전의 CD 영상은 원본으로만 재생할 수 있습니다.")

        // EDL's virtual track indices are not guaranteed to be Plex stream indices.
        // Never silently switch the user's chosen track when requesting a conversion.
        if (media.rows("Part").size > 1 && !spec.isServerConversion && (audioIndex != null || subtitleIndex != null))
            throw ApiException("분할 영상의 선택한 음성·자막을 변환에 안전하게 적용할 수 없습니다. 원본으로 재생해 주세요.")

        val streams = media.rows("Part").first().rows("Stream")
        val audio = streams.filter { it.optInt("streamType") == 2 }
        val selectedAudio = current.selectedAudioStreamOrdinal?.let(audio::getOrNull)
        val embedded = streams.filter { it.optInt("streamType") == 3 && it.stringOrNull("key") == null }
        // A converted MKV renumbers tracks. On subsequent changes retain the source PMS ID.
        val priorSubtitleId = if (spec.isServerConversion) resource(spec.url)?.queryParameter("subtitleStreamID")?.toIntOrNull() else null
        val selectedSub = if (priorSubtitleId != null) embedded.firstOrNull { it.intOrNull("id") == priorSubtitleId }
            else subtitleIndex?.let { index -> embedded.firstOrNull { it.indexOrNull("index") == index } }
                ?: embedded.firstOrNull { it.flag("selected") && media.rows("Part").size == 1 }
        val transcodeSession = UUID.randomUUID().toString()
        val params = linkedMapOf(
            "path" to "/library/metadata/${spec.itemId}", "mediaIndex" to versions.indexOf(media).toString(), "partIndex" to (if (media.rows("Part").size > 1) "-1" else "0"),
            "protocol" to "http", "directPlay" to "0", "directStream" to "0", "directStreamAudio" to "0",
            "videoResolution" to profile.first, "maxVideoBitrate" to profile.second.toString(), "videoBitrate" to profile.second.toString(),
            "offset" to plexOffsetSeconds(position), "fastSeek" to "1",
            "subtitles" to (if (selectedSub != null) "embedded" else "none"),
            "subtitleStreamID" to (selectedSub?.intOrNull("id") ?: 0).toString(),
            "advancedSubtitles" to "text", "transcodeSessionId" to transcodeSession, "session" to transcodeSession,
            "X-Plex-Session-Identifier" to requireNotNull(current.sessionId),
            "X-Plex-Client-Identifier" to headers.getValue("X-Plex-Client-Identifier"),
            "X-Plex-Client-Profile-Name" to "Generic", "X-Plex-Platform" to "Android",
            "X-Plex-Product" to PLEX_PRODUCT_NAME, "X-Plex-Version" to headers.getValue("X-Plex-Version"),
            "X-Plex-Client-Profile-Extra" to
                "add-transcode-target(type=videoProfile&context=streaming&protocol=http&container=mkv&videoCodec=h264&audioCodec=aac&subtitleCodec=srt,ass,pgs,vobsub&replace=true)",
        )
        selectedAudio?.intOrNull("id")?.let { params["audioStreamID"] = it.toString() }
        requireCurrent()
        val decision = try { request("/video/:/transcode/universal/decision", params, playbackPreparation = true) }
            catch (error: PlexRequestException) { throw ApiException(error.message ?: "Plex 서버가 변환을 거부했습니다.", error.status) }
        val general = decision.optInt("generalDecisionCode")
        val transcode = decision.optInt("transcodeDecisionCode")
        val mde = decision.optInt("mdeDecisionCode")
        if (decision.optInt("terminationCode") > 0 || general >= 2000 || transcode >= 2000 || mde >= 2000 ||
            (general != 1001 && transcode != 1001 && mde != 1001))
            throw ApiException("Plex 서버에서 선택한 해상도로 변환할 수 없습니다.")
        // Progressive MKV is one authenticated request. No credentials are passed to a global MPV header list.
        val stream = requireNotNull(resource("/video/:/transcode/universal/start.mkv")).newBuilder().apply {
            params.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build()
        return current.copy(url = stream.toString(), conversionHeight = height, streamStartPositionMs = position, decision = "transcode")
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
        val seasons = allChildren(show, item.libraryId).filter { it.type == "season" }.sortedBy { it.seasonNumber }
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
        if (candidates.isEmpty()) return PlaybackNeighbors(currentEpisode = item)
        suspend fun seasonEpisodes(index: Int): List<MediaItem> {
            val parent = seasons[index]
            return children(parent.copy(showId = parent.showId ?: show)).filter {
                it.type == "episode" && it.showId == show && it.libraryId == item.libraryId &&
                    it.folderKey == "/library/metadata/${parent.id}/children"
            }.map { if (it.episodeNumber == null) detail(it) else it }
                .filter { it.episodeNumber != null }.sortedBy { it.episodeNumber }
        }
        // A stored folder can also point to another still-existing season. Only
        // accept one candidate with the exact current episode and consistent
        // known numbering; contradictory server responses must fail closed.
        var matched: Pair<Int, List<MediaItem>>? = null
        for (candidate in candidates) {
            val rows = seasonEpisodes(candidate)
            if (rows.any { row ->
                    row.id == item.id &&
                        (item.seasonNumber == null || row.seasonNumber == item.seasonNumber) &&
                        (item.episodeNumber == null || row.episodeNumber == item.episodeNumber) &&
                        (seasons[candidate].seasonNumber == null || row.seasonNumber == seasons[candidate].seasonNumber)
                }) {
                if (matched != null) return PlaybackNeighbors(currentEpisode = item)
                matched = candidate to rows
            }
        }
        val (season, episodes) = matched ?: return PlaybackNeighbors(currentEpisode = item)
        suspend fun adjacentSeason(step: Int): MediaItem? {
            var cursor = season + step
            while (cursor in seasons.indices) {
                val rows = seasonEpisodes(cursor)
                (if (step > 0) rows.firstOrNull() else rows.lastOrNull())?.let { return it }
                cursor += step
            }
            return null
        }
        val index = episodes.indexOfFirst { it.id == item.id }
        if (index < 0) return PlaybackNeighbors(currentEpisode = item)
        val previous = if (includePrevious) episodes.getOrNull(index - 1) ?: adjacentSeason(-1) else null
        val next = (episodes.getOrNull(index + 1) ?: adjacentSeason(1))?.let {
            if (it.navigationPartId == null) detail(it) else it
        }
        return PlaybackNeighbors(previous, next, next, episodes[index])
    }

    suspend fun timeline(spec: PlaybackSpec, positionMs: Long, durationMs: Long, state: String) {
        require(state in timelineStates)
        val query = mutableMapOf("ratingKey" to spec.itemId.toString(), "key" to "/library/metadata/${spec.itemId}",
            "state" to state, "time" to positionMs.coerceAtLeast(0).toString(), "duration" to durationMs.coerceAtLeast(0).toString(),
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
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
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
