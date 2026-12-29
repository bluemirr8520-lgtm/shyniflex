package io.mirr.shynigsy.data

import java.io.IOException
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

private const val COLLECTION_RESPONSE_LIMIT = 2L * 1024 * 1024
private const val COLLECTION_EPISODE_LIMIT = 10_000
private const val COLLECTION_PAGE_LIMIT = 200
private const val COLLECTION_MAX_PAGES = 128
// PMS can acknowledge a scrobble or tag edit before its metadata reads catch up.
private val collectionReadDelays = longArrayOf(150L, 300L, 600L, 1_000L)
private data class CollectionAttempt(val tag: String?)

/** Optional follow-up to a successful watched save. Never marks any additional item watched. */
suspend fun PlexClient.updateCompletedCollection(
    itemId: Int,
    expectedLibraryId: Int,
    settings: WatchedCollectionSettings,
    playedPartId: Int? = null,
    isCurrent: () -> Boolean = { true },
    guardedWrite: (suspend (suspend () -> Unit) -> Unit)? = null,
    onUnavailable: (String) -> Unit = {},
): String? {
    require(itemId > 0 && expectedLibraryId > 0 && (playedPartId == null || playedPartId > 0))
    val normalized = settings.normalizedOrNull()
        ?: throw IOException("컬렉션명은 줄바꿈 없이 1~100자로 입력해 주세요.")
    return try {
        val attempt = withTimeoutOrNull(60_000) {
            collectionUpdateMutex.withLock {
                CollectionAttempt(PlexCompletedCollectionUpdater(this@updateCompletedCollection, normalized,
                    isCurrent, guardedWrite, onUnavailable).update(itemId, expectedLibraryId, playedPartId))
            }
        } ?: collectionFailure("서버의 컬렉션 확인 시간이 초과되었습니다.")
        attempt.tag
    } catch (denied: PlexRequestException) {
        // A shared/limited account may save watched state without permission to edit metadata.
        if (denied.status != 401 && denied.status != 403) throw denied
        if (isCurrent()) onUnavailable("컬렉션을 변경하려면 Plex 서버의 메타데이터 편집 권한이 필요합니다.")
        null
    }
}

private data class CollectionPart(val id: Int?, val file: String?)
private data class CollectionItem(
    val id: Int,
    val libraryId: Int,
    val type: String,
    val viewCount: Int,
    val leafCount: Int,
    val viewedLeafCount: Int,
    val parentId: Int?,
    val showId: Int?,
    val parts: List<CollectionPart>,
    val tags: List<String>,
) {
    val watched: Boolean get() = if (type == "show" || type == "season")
        leafCount > 0 && viewedLeafCount >= leafCount else viewCount > 0
}
private data class CollectionSection(val id: Int, val title: String, val type: String)

private class PlexCompletedCollectionUpdater(
    private val client: PlexClient,
    private val settings: WatchedCollectionSettings,
    private val isCurrent: () -> Boolean,
    private val guardedWrite: (suspend (suspend () -> Unit) -> Unit)?,
    private val onUnavailable: (String) -> Unit,
) {
    private suspend fun authorize() {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) throw CancellationException("컬렉션 변경의 계정 또는 재생 정보가 변경되었습니다.")
    }

    private suspend fun read(path: String, query: Map<String, String> = emptyMap()): JSONObject {
        authorize()
        val result = client.request(path, query, maximumResponseBytes = COLLECTION_RESPONSE_LIMIT)
        authorize()
        return result
    }

    private suspend fun metadata(id: Int, libraryId: Int): CollectionItem {
        val container = read("/library/metadata/$id", mapOf(
            "includeMedia" to "1", "includeExternalMedia" to "1", "includeStreams" to "1"
        ))
        val rows = container.collectionRows("Metadata")
        if (rows.size != 1 || container.collectionNumber("size")?.let { it != 1 } == true)
            collectionFailure("영상 정보를 하나로 확인하지 못했습니다.")
        val item = rows.single().collectionItem(container.collectionNumber("librarySectionID"))
        if (item.id != id || item.libraryId != libraryId)
            collectionFailure("영상이나 라이브러리 정보가 변경되었습니다.")
        return item
    }

    suspend fun update(itemId: Int, libraryId: Int, playedPartId: Int?): String? {
        var completed = metadata(itemId, libraryId)
        if (completed.type !in setOf("movie", "video", "clip", "show", "season", "episode")) return null
        for (waitMs in collectionReadDelays) {
            if (completed.watched) break
            delay(waitMs)
            val refreshed = metadata(itemId, libraryId)
            if (refreshed.type != completed.type ||
                (completed.parentId != null && refreshed.parentId != completed.parentId) ||
                (completed.showId != null && refreshed.showId != completed.showId))
                collectionFailure("영상 유형이나 소속 시리즈가 변경되었습니다.")
            completed = refreshed
        }
        if (!completed.watched) {
            onUnavailable("Plex 서버에서 시청 완료를 확인하지 못해 컬렉션을 변경하지 못했습니다.")
            return null
        }
        if (playedPartId != null) {
            if (completed.type !in setOf("movie", "video", "clip", "episode"))
                collectionFailure("재생한 파일의 영상 유형을 확인하지 못했습니다.")
            playedPart(completed, playedPartId)
        }
        val section = section(libraryId)
        return when (completed.type) {
            "movie", "video", "clip" -> {
                if (section.type != "movie") collectionFailure("영화 라이브러리 정보를 확인하지 못했습니다.")
                val type = if (completed.type == "video") "movie" else completed.type
                val tag = if (playedPartId != null) {
                    watchedCollectionTag(section.title, type, playedPart(completed, playedPartId), settings)
                } else manualWatchedCollectionTag(section.title, type, files(completed), settings)
                if (tag == null) collectionFailure("파일 경로가 불명확하거나 파일 버전의 컬렉션 규칙이 다릅니다.")
                replace(completed, section, type, tag)
            }
            else -> {
                if (section.type != "show") collectionFailure("시리즈 라이브러리 정보를 확인하지 못했습니다.")
                updateShow(completed, section)
            }
        }
    }

    private fun playedPart(item: CollectionItem, id: Int): String {
        val part = item.parts.singleOrNull { it.id == id }
            ?: collectionFailure("실제로 재생한 파일을 현재 영상에서 확인하지 못했습니다.")
        return part.file?.takeIf { it.isNotBlank() }
            ?: collectionFailure("실제로 재생한 파일의 경로를 확인하지 못했습니다.")
    }

    private fun files(item: CollectionItem): List<String> {
        if (item.parts.isEmpty() || item.parts.any { it.file.isNullOrBlank() })
            collectionFailure("영상의 모든 파일 경로를 확인하지 못했습니다.")
        return item.parts.map { it.file!! }
    }

    private suspend fun section(libraryId: Int): CollectionSection {
        val rows = read("/library/sections").collectionRows("Directory")
        if (rows.size > 10_000) collectionFailure("라이브러리 목록이 너무 큽니다.")
        val matches = rows.filter { it.collectionNumber("key") == libraryId }
        if (matches.size != 1) collectionFailure("영상의 등록된 라이브러리를 확인하지 못했습니다.")
        val row = matches.single()
        return CollectionSection(libraryId, row.collectionText("title"), row.collectionText("type"))
    }

    private suspend fun updateShow(completed: CollectionItem, section: CollectionSection): String? {
        val showId = when (completed.type) {
            "show" -> completed.id
            "season" -> completed.parentId
            else -> completed.showId
        } ?: collectionFailure("영상의 부모 시리즈를 확인하지 못했습니다.")
        var unresolvedComplete = false
        for (attempt in 0..collectionReadDelays.size) {
            if (attempt > 0) delay(collectionReadDelays[attempt - 1])
            val show = metadata(showId, section.id)
            if (show.type != "show") collectionFailure("부모 항목이 시리즈가 아닙니다.")
            unresolvedComplete = false
            if (!show.watched) continue
            if (show.leafCount > COLLECTION_EPISODE_LIMIT) collectionFailure("시리즈의 에피소드 수가 확인 제한을 초과했습니다.")
            val episodes = episodes(show)
            val includesCompleted = when (completed.type) {
                "episode" -> episodes.any { it.id == completed.id &&
                    (completed.parentId == null || it.parentId == completed.parentId) }
                "season" -> episodes.any { it.parentId == completed.id }
                else -> true
            }
            if (!includesCompleted) collectionFailure("완료한 영상이 부모 시리즈의 에피소드 목록에 없습니다.")
            if (episodes.any { !it.watched }) {
                unresolvedComplete = true
                continue
            }
            val paths = episodes.flatMap(::files)
            val tag = manualWatchedCollectionTag(section.title, "episode", paths, settings)
                ?: collectionFailure("시리즈 전체 파일의 컬렉션 규칙이 다르거나 경로를 확인하지 못했습니다.")
            return replace(show, section, "show", tag)
        }
        if (unresolvedComplete) collectionFailure("시리즈 전체 에피소드의 저장된 시청 완료 상태를 확인하지 못했습니다.")
        return null
    }

    private suspend fun episodes(show: CollectionItem): List<CollectionItem> {
        val result = ArrayList<CollectionItem>()
        val ids = HashSet<Int>()
        // Always request an empty terminal page, even when PMS silently caps the page size.
        repeat(COLLECTION_MAX_PAGES) {
            val offset = result.size
            val container = read("/library/metadata/${show.id}/allLeaves", mapOf("includeMedia" to "1",
                "X-Plex-Container-Start" to offset.toString(), "X-Plex-Container-Size" to COLLECTION_PAGE_LIMIT.toString()))
            val rows = container.collectionRows("Metadata", allowAbsent = true)
            if (rows.size > COLLECTION_PAGE_LIMIT || container.collectionNumber("size")?.let { it != rows.size } == true ||
                container.collectionNumber("offset")?.let { it != offset } == true ||
                container.collectionNumber("totalSize")?.let { it != show.leafCount } == true)
                collectionFailure("시리즈 에피소드 페이지의 범위나 개수가 일치하지 않습니다.")
            if (rows.isEmpty()) {
                if (result.size != show.leafCount) collectionFailure("시리즈의 전체 에피소드 목록을 받지 못했습니다.")
                return result
            }
            if (result.size + rows.size > show.leafCount || result.size + rows.size > COLLECTION_EPISODE_LIMIT)
                collectionFailure("시리즈 에피소드 목록의 개수가 일치하지 않습니다.")
            val library = container.collectionNumber("librarySectionID")
            for (row in rows) {
                val item = row.collectionItem(library)
                if (item.type != "episode" || item.libraryId != show.libraryId || item.showId != show.id ||
                    item.parentId == null || !ids.add(item.id))
                    collectionFailure("시리즈 에피소드의 소속이 다르거나 목록이 반복됩니다.")
                result += item
            }
        }
        collectionFailure("시리즈 에피소드 목록의 확인 제한을 초과했습니다.")
    }

    private suspend fun replace(item: CollectionItem, section: CollectionSection, type: String, tag: String): String? {
        val plexType = when (type) { "movie" -> "1"; "show" -> "2"; "clip" -> "12"
            else -> collectionFailure("이 영상 유형에는 컬렉션을 적용할 수 없습니다.") }
        val changed = item.tags.toSet() != setOf(tag)
        if (changed) {
            val removed = item.tags.filter { it != tag }.distinct()
            val query = linkedMapOf("id" to item.id.toString(), "type" to plexType,
                "collection.locked" to "1", "collection[0].tag.tag" to tag)
            if (removed.isNotEmpty()) query["collection[].tag.tag-"] = removed.joinToString(",", transform = ::encodeCollectionTag)
            val write: suspend () -> Unit = {
                authorize()
                client.request("/library/sections/${section.id}/all", query, expectContainer = false, method = "PUT")
                Unit
            }
            if (guardedWrite == null) write() else guardedWrite.invoke(write)
            authorize()
        }
        // Acknowledged edits are never replayed. Only re-read the exact target after a PUT.
        for (attempt in 0..collectionReadDelays.size) {
            if (attempt > 0) delay(collectionReadDelays[attempt - 1])
            val verified = metadata(item.id, section.id)
            if (verified.type != item.type) collectionFailure("영상 유형이 변경되었습니다.")
            if (verified.tags.toSet() == setOf(tag)) return tag.takeIf { changed }
            if (!changed) break
        }
        collectionFailure("Plex에서 지정한 컬렉션 하나만 적용됐는지 확인하지 못했습니다.")
    }
}

private fun encodeCollectionTag(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())
    .replace("+", "%20").replace("%7E", "~").replace("*", "%2A").replace("%2F", "/")

private fun collectionFailure(message: String): Nothing = throw IOException("컬렉션 변경: $message")

private fun JSONObject.collectionNumber(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    val raw = opt(key)
    val number = when (raw) {
        is String -> raw.takeIf { it.matches(Regex("[0-9]+")) }?.toLongOrNull()
        is Number -> runCatching { java.math.BigDecimal(raw.toString()).longValueExact() }.getOrNull()
        else -> null
    }
    return number?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
        ?: collectionFailure("서버의 숫자 식별자나 시청 개수가 올바르지 않습니다.")
}

private fun JSONObject.collectionText(key: String): String = (opt(key) as? String)?.takeIf {
    it.isNotBlank() && it.length <= 16_384 && it.none(Char::isISOControl)
} ?: collectionFailure("서버의 필수 항목 정보를 확인하지 못했습니다.")

private fun JSONObject.collectionRows(key: String, allowAbsent: Boolean = false): List<JSONObject> {
    if (allowAbsent && (!has(key) || isNull(key))) return emptyList()
    val rows = opt(key) as? JSONArray ?: collectionFailure("서버의 목록 형식이 올바르지 않습니다.")
    return (0 until rows.length()).map { rows.opt(it) as? JSONObject
        ?: collectionFailure("서버 목록에 잘못된 항목이 포함됐습니다.") }
}

/** Sparse responses can supply only local metadata paths. Never follow the returned path. */
private fun JSONObject.collectionMetadataId(field: String, path: String): Int? {
    val explicit = collectionNumber(field)
    val local = localMetadataPathId(path)
    if (explicit == 0 || (local != null && explicit != null && local != explicit))
        collectionFailure("영상 식별자와 메타데이터 경로가 일치하지 않습니다.")
    return explicit ?: local
}

private fun JSONObject.collectionItem(containerLibrary: Int?): CollectionItem {
    val id = collectionMetadataId("ratingKey", "key")
        ?: collectionFailure("영상 식별자를 확인하지 못했습니다.")
    val rowLibrary = collectionNumber("librarySectionID")
    if (rowLibrary != null && containerLibrary != null && rowLibrary != containerLibrary)
        collectionFailure("영상과 응답의 라이브러리 정보가 다릅니다.")
    val library = (rowLibrary ?: containerLibrary)?.takeIf { it > 0 }
        ?: collectionFailure("영상의 라이브러리 식별자를 확인하지 못했습니다.")
    val parts = collectionRows("Media", allowAbsent = true).flatMap { media ->
        val rows = media.collectionRows("Part", allowAbsent = true)
        if (rows.isEmpty()) listOf(CollectionPart(null, null)) else rows.map { part ->
            val partId = part.collectionNumber("id")?.also { if (it <= 0) collectionFailure("파일 식별자가 올바르지 않습니다.") }
            CollectionPart(partId, part.opt("file") as? String)
        }
    }
    val tags = collectionRows("Collection", allowAbsent = true).map { it.collectionText("tag") }.distinct()
    return CollectionItem(id, library, collectionText("type"), collectionNumber("viewCount") ?: 0,
        collectionNumber("leafCount") ?: 0, collectionNumber("viewedLeafCount") ?: 0,
        collectionMetadataId("parentRatingKey", "parentKey"),
        collectionMetadataId("grandparentRatingKey", "grandparentKey"), parts, tags)
}
