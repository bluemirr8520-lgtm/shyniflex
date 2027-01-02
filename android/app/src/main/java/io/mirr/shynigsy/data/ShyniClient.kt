package io.mirr.shynigsy.data

import io.mirr.shynigsy.retryHomeStartup
import io.mirr.shynigsy.isTransientHomeFailure

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Keep an unexpected successful response separate from an authoritative empty history. */
class ContinueWatchingResponseException : IOException("이어보기 응답 형식이 올바르지 않습니다. 잠시 후 새로고침해 주세요.")

/** Individual View denials were already published; they must not erase other authorized shelves. */
class RecentLibrariesIncompleteException : Exception("일부 라이브러리의 최근 작품을 불러오지 못했습니다.")

/** View IDs whose prior same-account rows may remain while a Home shelf reloads. */
data class RecentArtworkUpdate(
    val items: List<MediaItem>,
    val retainViewIds: Set<Int>,
    val statuses: Map<Int, RecentLibraryStatus> = emptyMap(),
    val deniedViewIds: Set<Int> = emptySet(),
    val transientViewIds: Set<Int> = emptySet(),
)

/** The selected title index starts a window into the complete authorized catalog. */
data class IndexedLibraryPage(val offset: Int, val page: MediaPage)

/** Shyni beta4 public Library View API. Section IDs never substitute for View IDs. */
class ShyniClient(
    val server: String,
    token: String? = null,
    httpClient: OkHttpClient = MediaHttpTransport.newBuilder().build(),
    val deviceId: String = UUID.randomUUID().toString(),
) : TvPairingApi {
    private val completionScopeOwner = Any()
    private val origin = server.trim().trimEnd('/').toHttpUrl().also {
        require(it.username.isEmpty() && it.password.isEmpty()) { "서버 주소에 계정 정보를 넣을 수 없습니다." }
        require(it.encodedPath == "/" && it.query == null && it.fragment == null) {
            "서버 주소에는 호스트와 포트만 입력하세요."
        }
    }
    // Disallow redirects entirely for authenticated API requests. A server-controlled
    // Location must never move login bodies or the account token to another origin.
    private val client = httpClient.newBuilder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS).build()
    private val requestLanes = ShyniRequestLanes(client)
    // Share the two catalog slots and connection pool. Bound inactivity, not
    // total download time, so a large library that is still flowing can finish.
    private val startupCatalog by lazy {
        requestLanes.client("/libraries", false, "GET", ShyniRequestLane.CATALOG, false)
            .newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
    }
    private val hlsCreateGate = ShyniHlsCreateGate.shared
    // Bounded creation workers survive UI cancellation only to close the exact
    // returned session; they cannot deliver a canceled result to the player.
    private val hlsCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class CachedItems(val at: Long, val items: List<MediaItem>, val total: Int)
    private val browseCache = ConcurrentHashMap<String, CachedItems>()
    private val actorWorksMemo = ActorWorksMemo()
    private val browseCacheGeneration = java.util.concurrent.atomic.AtomicLong()
    @Synchronized private fun clearBrowseCache() {
        browseCacheGeneration.incrementAndGet()
        browseCache.clear()
        actorWorksMemo.clear()
    }
    @Synchronized private fun cacheBrowsePage(key: String, generation: Long, page: CachedItems): CachedItems {
        if (generation != browseCacheGeneration.get()) throw CancellationException("목록 요청이 종료되었습니다.")
        browseCache[key] = page
        return page
    }
    private data class CachedMediaInfo(val at: Long, val data: JSONObject)
    private val mediaInfoCache = ConcurrentHashMap<String, CachedMediaInfo>()
    private data class CachedMediaOrigin(val at: Long, val countries: List<String>, val language: String?)
    private val mediaOriginCache = ConcurrentHashMap<String, CachedMediaOrigin>()
    private val seriesCountSlots = Semaphore(2)
    private val seriesCountGeneration = java.util.concurrent.atomic.AtomicLong()
    private val seriesCounts = ConcurrentHashMap<String, Pair<Long, Int>>()
    fun invalidateSeriesCounts() { seriesCountGeneration.incrementAndGet(); seriesCounts.clear() }
    @Volatile var token: String? = token
        set(value) { if (field != value) clearSpoilerGrant(); field = value }

    @Volatile private var spoilerIdentityCache: Pair<String?, String>? = null

    private fun spoilerKey(): String {
        val currentToken = token
        spoilerIdentityCache?.takeIf { it.first == currentToken }?.let { return it.second }
        val identity = java.security.MessageDigest.getInstance("SHA-256")
            .digest((origin.toString() + "\u0000" + currentToken.orEmpty() + "\u0000" + deviceId).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        spoilerIdentityCache = currentToken to identity
        return identity
    }

    private fun spoilerGrant(): SpoilerAccessRegistry.Grant? =
        if (token.isNullOrBlank()) null else SpoilerAccessRegistry.get(spoilerKey())

    val spoilerUnlocked: Boolean get() = spoilerGrant() != null
    val spoilerExpiresAtMs: Long get() = spoilerGrant()?.expiresAtMs ?: 0
    val spoilerRemainingMs: Long get() = if (token.isNullOrBlank()) 0 else SpoilerAccessRegistry.remainingMs(spoilerKey())
    val spoilerLifetimeMs: Long get() = spoilerGrant()?.lifetimeMs ?: 0
    val spoilerPlaybackReauthenticationFailed: Boolean get() =
        !token.isNullOrBlank() && SpoilerAccessRegistry.failedReauthentication(spoilerKey())

    fun clearSpoilerGrant() { SpoilerAccessRegistry.remove(spoilerKey()); clearBrowseCache(); mediaInfoCache.clear(); mediaOriginCache.clear(); invalidateSeriesCounts() }

    fun absoluteUrl(path: String): String = resolve(path).toString()

    /** Useful for authenticated posters. Never attach account credentials to external images. */
    fun headersFor(url: String): Map<String, String> = runCatching {
        val target = resolve(url)
        if (sameOrigin(target) && !token.isNullOrBlank()) sessionHeaders(token!!) +
            (spoilerGrant()?.let { mapOf("X-Shyni-Spoiler" to it.token, "X-Device-Id" to deviceId) } ?: emptyMap())
        else emptyMap()
    }.getOrDefault(emptyMap())

    /** Private media receives the live capability only at the player boundary, never in an Intent. */
    fun playbackHeaders(spec: PlaybackSpec): Map<String, String> {
        if (spec.cloudSource != null) { requireCloudAuthorization(spec); return spec.headers }
        if (spec.sourceItem?.isSpoiler != true) return spec.headers
        if (spoilerGrant() == null) throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
        val target = runCatching { resolve(spec.url) }.getOrNull()
        if (target == null || !sameOrigin(target)) throw ApiException("스포일러 영상은 현재 서버를 통해 재생해야 합니다.")
        return spec.headers + headersFor(spec.url)
    }

    suspend fun spoilerStatus(): SpoilerStatus = parseSpoilerStatus(
        // PIN availability must not queue behind slow catalogs when the server setting changes.
        request("/spoiler/client/status", spoiler = spoilerUnlocked, lane = ShyniRequestLane.CONTROL,
            singleAttempt = true, responseLimit = 32_768).objectValue())

    suspend fun unlockSpoiler(pin: String): SpoilerStatus = unlockSpoiler(pin, 20_000L)

    /** The manual PIN deadline includes dispatcher queueing; renewal has its own player budget. */
    internal suspend fun unlockSpoiler(pin: String, timeoutMs: Long): SpoilerStatus {
        require(timeoutMs > 0)
        val value = pin.trim()
        if (value.isEmpty() || value.length > 16 || value.any { it == '\r' || it == '\n' }) {
            throw ApiException("스포일러 PIN을 입력해 주세요.")
        }
        val identity = spoilerKey()
        val unlock = SpoilerAccessRegistry.beginUnlock(identity)
        val started = SpoilerAccessRegistry.started()
        val pinChars = value.toCharArray()
        try {
            val json = try {
                withTimeout(timeoutMs) {
                    request("/spoiler/client/unlock", JSONObject().put("pin", value),
                        responseLimit = 32_768, singleAttempt = true).objectValue()
                }
            } catch (_: TimeoutCancellationException) {
                // A cancelled screen, account change or outer timeout must remain cancellation.
                currentCoroutineContext().ensureActive()
                throw ApiException("서버 응답이 지연됩니다. 잠시 후 PIN 잠금 해제를 다시 시도해 주세요.", 408)
            }
            currentCoroutineContext().ensureActive()
            val (grant, seconds) = spoilerGrantResponse(json)
            if (identity != spoilerKey() || !SpoilerAccessRegistry.completeUnlock(identity, unlock,
                    grant, seconds, pinChars, started)) {
                throw ApiException("스포일러 표시 요청이 종료되었습니다. PIN을 다시 입력해 주세요.", 403)
            }
            clearBrowseCache()
            return parseSpoilerStatus(json).copy(available = true, unlocked = true)
        } finally {
            pinChars.fill('\u0000')
        }
    }

    private fun spoilerGrantResponse(json: JSONObject): Pair<String, Long> {
        val grant = json.stringOrNull("token")?.takeIf {
            it.startsWith("spc_") && it.length <= 256 && !it.contains('\n') && !it.contains('\r')
        } ?: throw ApiException("서버의 스포일러 표시 권한을 받지 못했습니다.")
        val seconds = runCatching {
            val value = json.opt("expires_in")
            if (value !is Number) return@runCatching null
            java.math.BigDecimal(value.toString()).longValueExact().takeIf { it > 0 }
        }.getOrNull() ?: throw ApiException("스포일러 표시 권한의 만료 정보를 받지 못했습니다.")
        return grant to seconds
    }

    /** Reauthenticate once, then obtain fresh contexts/tickets for this exact private source. */
    suspend fun reauthenticateSpoilerPlayback(
        current: PlaybackSpec,
        positionMs: Long,
        audioStreamIndex: Int? = current.selectedAudioStreamIndex,
    ): PlaybackSpec {
        val source = current.sourceItem
        val stream = runCatching { current.url.toHttpUrl() }.getOrNull()
        if (source == null || !source.isSpoiler || !source.playable || source.id != current.itemId ||
            source.libraryId != current.libraryId || source.viewItemId != current.viewItemId ||
            current.partId <= 0 || current.libraryId <= 0 || current.viewItemId?.let { it > 0 } != true ||
            positionMs < 0 || (audioStreamIndex != null && audioStreamIndex < 0) ||
            stream == null || !sameOrigin(stream)) {
            throw ApiException("현재 스포일러 재생 정보를 확인할 수 없습니다.")
        }
        val identity = spoilerKey()
        val accountToken = token
        val attempt = SpoilerAccessRegistry.beginReauthentication(identity)
            ?: throw ApiException("스포일러 PIN을 다시 입력해 주세요.", 403)
        var ownedGrant = attempt.grant
        var pendingHls: PlaybackSpec? = null
        fun requireCurrent() {
            if (identity != spoilerKey() || accountToken != token ||
                !SpoilerAccessRegistry.isCurrent(identity, ownedGrant)) {
                throw ApiException("스포일러 표시 요청이 종료되었습니다. PIN을 다시 입력해 주세요.", 403)
            }
        }
        fun requireSameSource(value: PlaybackSpec) {
            val item = value.sourceItem
            if (value.partId != current.partId || value.itemId != current.itemId ||
                value.libraryId != current.libraryId || value.viewItemId != current.viewItemId ||
                item == null || !item.isSpoiler || item.id != source.id || item.type != source.type ||
                item.libraryId != source.libraryId || item.viewItemId != source.viewItemId) {
                throw ApiException("스포일러 재생 파일이나 라이브러리 항목이 변경되었습니다.", 403)
            }
        }
        try {
            currentCoroutineContext().ensureActive()
            requireCurrent()
            val started = SpoilerAccessRegistry.started()
            // No automatic transport retry: an uncertain PIN result requires explicit user action.
            val body = JSONObject().put("pin", String(attempt.pin))
            val json = try { request("/spoiler/client/unlock", body, singleAttempt = true).objectValue() }
                finally { body.remove("pin") }
            currentCoroutineContext().ensureActive()
            requireCurrent()
            val (grant, seconds) = spoilerGrantResponse(json)
            ownedGrant = SpoilerAccessRegistry.completeReauthentication(identity, attempt, grant, seconds, started)
                ?: throw ApiException("스포일러 표시 요청이 종료되었습니다. PIN을 다시 입력해 주세요.", 403)
            clearBrowseCache()
            val (fresh, originalTicket) = reauthenticatedPlaybackSource(current, source, audioStreamIndex, ::requireCurrent)
            currentCoroutineContext().ensureActive()
            requireCurrent(); requireSameSource(fresh)
            // Negotiate only the final delivery: no discarded initial ticket,
            // subtitle list or historical progress lookup delays this handoff.
            val result = renewPlayback(fresh, positionMs, audioStreamIndex, originalTicket, preserveSessionId = true).also { pendingHls = it }
            currentCoroutineContext().ensureActive()
            requireCurrent(); requireSameSource(result)
            if (!SpoilerAccessRegistry.cacheReauthenticatedPin(identity, ownedGrant, attempt)) {
                throw ApiException("스포일러 표시 요청이 종료되었습니다. PIN을 다시 입력해 주세요.", 403)
            }
            return result
        } catch (error: Exception) {
            pendingHls?.let(::discardHlsPlayback)
            if (identity == spoilerKey() && accountToken == token &&
                SpoilerAccessRegistry.failReauthentication(identity, ownedGrant)) {
                clearBrowseCache(); mediaInfoCache.clear(); invalidateSeriesCounts()
            }
            throw error
        } finally {
            SpoilerAccessRegistry.finishReauthentication(identity, attempt)
        }
    }

    /** Authorization only; the caller obtains exactly one final set of transport resources. */
    private suspend fun reauthenticatedPlaybackSource(
        current: PlaybackSpec, item: MediaItem, audioStreamIndex: Int?, requireAuthorization: () -> Unit,
    ): Pair<PlaybackSpec, JSONObject?> {
        val url = current.url.toHttpUrl()
        val progressive = url.encodedPath == "/transcode/${current.partId}"
        val mode = if (current.isHlsConversion) current.hlsMode
            else if (url.encodedPath == "/transcode/music/${current.partId}") "music"
            else if (progressive || current.conversionHeight != null)
                (url.queryParameter("mode") ?: if (current.conversionHeight != null) "video" else "audio") else null
        if (mode == "video" && isEac3Codec(current.selectedAudioCodec) &&
            !current.usesHlsDataSaver(current.conversionHeight, audioStreamIndex)) {
            val height = current.conversionHeight
                ?: url.queryParameter("max_height")?.toIntOrNull()?.takeIf { it > 0 } ?: 1080
            // This exact-source signed AAC decision also authorizes the fresh
            // context, so a separate generic decision would only be discarded.
            return aacVideoConversionContext(current.copy(aacConversionContext = false), height,
                audioStreamIndex, requireAuthorization) to null
        }
        val sessionId = UUID.randomUUID().toString()
        currentCoroutineContext().ensureActive(); requireAuthorization()
        val decision = try {
            request("/playback/decision", decisionBody(item, current.partId).put("client_session_id", sessionId),
                spoiler = item.isSpoiler).objectValue()
        } catch (error: ApiException) {
            // The already-authorized exact episode file retains the same narrow
            // legacy recovery as ordinary playback; permission errors never fall through.
            if (item.type != "episode" || !error.isEpisodeIdentityFailure()) throw error
            null
        }
        currentCoroutineContext().ensureActive(); requireAuthorization()
        val original = if (decision == null) {
            request("/stream-ticket/${current.partId}?library_view_id=${current.libraryId}&view_item_id=${current.viewItemId}",
                JSONObject(), spoiler = item.isSpoiler).objectValue().also {
                currentCoroutineContext().ensureActive(); requireAuthorization()
                if (it.exactPositiveInt("library_view_id") != current.libraryId ||
                    it.exactPositiveInt("view_item_id") != current.viewItemId ||
                    (it.has("part_id") && it.exactPositiveInt("part_id") != current.partId) ||
                    it.stringOrNull("ticket") == null) {
                    throw ApiException("파일 재생 권한의 라이브러리 항목 정보가 일치하지 않습니다.", 403)
                }
            }
        } else null
        val selected = decision?.optJSONObject("selected")
        if (decision != null && (selected?.exactPositiveInt("part_id") != current.partId ||
                decision.exactPositiveInt("library_view_id") != current.libraryId ||
                decision.exactPositiveInt("view_item_id") != current.viewItemId)) {
            throw ApiException("재생 파일이나 라이브러리 항목이 변경되었습니다.", 403)
        }
        val context = decision?.stringOrNull("playback_context_token")
        if (decision != null && (context == null || context == current.progressToken)) {
            throw ApiException("새 재생 권한을 확인하지 못했습니다.", 403)
        }
        val duration = current.durationMs.takeIf { it > 0 }
            ?: selected?.optLong("duration_ms")?.takeIf { it > 0 }
            ?: selected?.optDouble("duration_sec", 0.0)?.times(1000)?.toLong()?.takeIf { it > 0 }
            ?: item.durationMs
        return current.copy(sessionId = sessionId, progressToken = context, durationMs = duration,
            headers = emptyMap(), selectedAudioCodec = current.selectedAudioCodec ?: selected?.stringOrNull("audio_codec"),
            hlsDataSaverAudioIndex = decision?.hlsDataSaverAudioIndex(),
            selectedAudioLanguage = current.selectedAudioLanguage ?: decision?.stringOrNull("selected_audio_language"),
            // Old AAC proof is bound to the revoked grant. playbackTransport must negotiate anew.
            aacConversionContext = false,
            sourceItem = item.copy(durationMs = duration)) to original
    }

    suspend fun lockSpoiler() {
        val grant = spoilerGrant()?.token
        clearSpoilerGrant()
        if (grant != null) request("/spoiler/client/lock", JSONObject(), spoiler = true, spoilerToken = grant)
    }

    private fun parseSpoilerStatus(json: JSONObject): SpoilerStatus = SpoilerStatus(
        // A successful native endpoint proves availability. Missing PIN metadata is
        // unknown; the server still authorizes every actual unlock attempt.
        available = json.booleanOrNull("available") ?: true, pinEnabled = json.booleanOrNull("pin_enabled"),
        unlocked = spoilerUnlocked && (json.booleanOrNull("unlocked") ?: true),
        expiresInSeconds = json.optLong("expires_in").coerceAtLeast(0),
    )

    suspend fun spoilerLibraries(): List<Library> = withContext(Dispatchers.Default) {
        parseLibraries(request("/spoiler/client/libraries", spoiler = true), true)
    }

    suspend fun spoilerContinueWatching(): List<MediaItem> = withContext(Dispatchers.Default) {
        parseContinueWatching(request("/spoiler/client/continue-watching?limit=30", spoiler = true, expectContinueResponse = true), true)
    }

    private data class PhysicalPart(val partId: Int, val metadataId: Int, val folderKey: String?,
        val fileName: String, val partIndex: Int?, val height: Int?)

    private fun JSONObject.sourceHeight(): Int? =
        mediaResolutionHeight(stringOrNull("resolution_label"))
            ?: mediaResolutionHeight(stringOrNull("resolution"))
            ?: exactPositiveInt("height")?.takeIf { it <= 16_384 }?.let { height ->
                minOf(height, exactPositiveInt("width") ?: height)
            }
            ?: exactPositiveInt("video_height")?.takeIf { it <= 16_384 }

    private fun physicalParts(info: JSONObject): List<PhysicalPart> {
        val itemId = info.optJSONObject("item")?.intOrNull("id")
        return rows(info, "parts").mapNotNull { part ->
            val partId = part.intOrNull("id") ?: part.intOrNull("part_id") ?: return@mapNotNull null
            val ownId = part.intOrNull("metadata_item_id")
            if (ownId != null && itemId != null && ownId != itemId) return@mapNotNull null
            val metadataId = ownId ?: itemId ?: return@mapNotNull null
            val path = part.stringOrNull("file_path")
            val normalized = path?.replace('\\', '/')?.takeIf {
                !it.contains("://") && !it.contains('\u0000') &&
                    (it.startsWith('/') || Regex("^[A-Za-z]:/").containsMatchIn(it)) &&
                    it.split('/').none { segment -> segment == ".." }
            }?.replace(Regex("/{2,}"), "/")
            val split = normalized?.lastIndexOf('/') ?: -1
            val parent = normalized?.takeIf { split >= 0 && split < it.lastIndex }?.substring(0, split)
                ?.ifEmpty { "/" }?.let { if (Regex("^[A-Za-z]:").containsMatchIn(it)) it.lowercase(java.util.Locale.ROOT) else it }
            val folder = parent?.let { value -> java.security.MessageDigest.getInstance("SHA-256")
                .digest((origin.toString() + "\u0000folder\u0000" + value).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) } }
            PhysicalPart(partId, metadataId, folder, if (split >= 0) normalized!!.substring(split + 1) else "",
                part.indexOrNull("part_index"), part.sourceHeight())
        }
    }

    private suspend fun mediaInfo(key: String, path: String, privateCatalog: Boolean,
        lane: ShyniRequestLane? = null, fresh: Boolean = false, validate: () -> Unit = {},
        expectedToken: String? = null, spoilerToken: String? = null): JSONObject {
        validate()
        if (privateCatalog && !spoilerUnlocked) throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
        val scoped = "$key:$privateCatalog:${if (privateCatalog) SpoilerAccessRegistry.changes.value else 0}"
        if (!fresh) mediaInfoCache[scoped]?.takeIf { System.currentTimeMillis() - it.at < 120_000 }?.let { return it.data }
        val data = request(path, responseLimit = 2L * 1024 * 1024, spoiler = privateCatalog, lane = lane,
            expectedToken = expectedToken, spoilerToken = spoilerToken).objectValue()
        currentCoroutineContext().ensureActive(); validate()
        if (privateCatalog && !spoilerUnlocked) throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
        if (mediaInfoCache.size >= 64) mediaInfoCache.clear()
        mediaInfoCache[scoped] = CachedMediaInfo(System.currentTimeMillis(), data)
        return data
    }

    private suspend fun partMediaInfo(spec: PlaybackSpec, lane: ShyniRequestLane? = null, fresh: Boolean = false,
        validate: () -> Unit = {}, expectedToken: String? = null, spoilerToken: String? = null): JSONObject {
        val context = contextQuery(spec.progressToken, spec.libraryId,
            spec.viewItemId ?: spec.sourceItem?.takeIf { it.libraryId == spec.libraryId }?.viewItemId)
        return mediaInfo("${spec.libraryId}:part:${spec.partId}",
            "/libraries/${spec.libraryId}/media_info/${spec.partId}?$context", spec.sourceItem?.isSpoiler == true,
            lane, fresh, validate, expectedToken, spoilerToken)
    }

    /** Optional background-only metadata. Never call from playback's ticket/startup path. */
    suspend fun resolvePlaybackOrigin(spec: PlaybackSpec, onDiagnostic: (String) -> Unit = {}): MediaItem? {
        // Only fixed enums, booleans and HTTP status values may cross this diagnostic boundary.
        // A diagnostic sink must not affect optional metadata behavior or expose source identity.
        fun report(message: String) { try { onDiagnostic(message) } catch (_: Exception) { } }
        val source = spec.sourceItem ?: run { report("result=missing_source"); return null }
        val viewItemId = spec.viewItemId?.takeIf { it > 0 } ?: run {
            report("result=missing_view context_present=${!spec.progressToken.isNullOrBlank()} source_view_present=${source.viewItemId?.let { it > 0 } == true}")
            return null
        }
        if (token.isNullOrBlank() || !source.playable || source.id != spec.itemId || spec.itemId <= 0 ||
            spec.partId <= 0 || spec.libraryId <= 0 || source.libraryId != spec.libraryId ||
            source.viewItemId != viewItemId) {
            report("result=invalid_context authenticated=${!token.isNullOrBlank()} playable=${source.playable} item_bound=${source.id == spec.itemId && spec.itemId > 0} library_bound=${source.libraryId == spec.libraryId && spec.libraryId > 0} view_bound=${source.viewItemId == viewItemId} part_valid=${spec.partId > 0}")
            return null
        }
        val account = token
        val accountScope = spoilerKey()
        val authorization = playbackTransportAuthorization(spec)
        return withContext(Dispatchers.Default) {
            currentCoroutineContext().ensureActive(); authorization()
            if (source.hasKnownMediaOrigin()) {
                report("result=known_origin")
                return@withContext source
            }
            fun matchesContext(row: JSONObject): Boolean = !row.optBoolean("remote") &&
                row.stringOrNull("federated_id") == null &&
                (row.isNull("library_view_id") || row.exactPositiveInt("library_view_id") == spec.libraryId) &&
                (row.isNull("view_item_id") || row.exactPositiveInt("view_item_id") == viewItemId) &&
                (source.isSpoiler || row.booleanOrNull("spoiler_enabled") != true)
            // Codec/marker inspection may already have proved the exact part's parent.
            // Reuse it without adding a second media-info request or scanning the catalog.
            val infoKey = "${spec.libraryId}:part:${spec.partId}:${source.isSpoiler}:${if (source.isSpoiler) SpoilerAccessRegistry.changes.value else 0}"
            val info = mediaInfoCache[infoKey]?.takeIf { System.currentTimeMillis() - it.at < 120_000 }?.data
            val inspected = info?.let { currentInfo ->
                currentInfo.optJSONObject("item")?.takeIf { row ->
                    row.exactPositiveInt("id") == source.id && matchesContext(currentInfo) && matchesContext(row) &&
                        physicalParts(currentInfo).singleOrNull { it.partId == spec.partId }?.metadataId == source.id
                }
            }
            if (inspected != null) {
                val enriched = source.copy(productionCountries = mediaProductionCountries(inspected),
                    originalLanguage = mediaOriginalLanguage(inspected))
                if (enriched.hasKnownMediaOrigin()) {
                    report("result=cached_part_origin")
                    return@withContext enriched
                }
            }
            val targetType = if (source.type == "movie") "movie" else "show"
            val targetId = if (targetType == "movie") source.id else source.showId?.takeIf { it > 0 }
                ?: inspected?.exactPositiveInt("show_id") ?: run {
                    report("result=missing_parent part_cache_present=${info != null} part_bound=${inspected != null}")
                    return@withContext null
                }
            val cacheKey = "$accountScope:${spec.libraryId}:$viewItemId:$targetType:$targetId:${source.isSpoiler}"
            mediaOriginCache[cacheKey]?.takeIf { System.currentTimeMillis() - it.at < 120_000 }?.let {
                report("result=cached_detail_origin")
                return@withContext source.copy(productionCountries = it.countries, originalLanguage = it.language)
            }
            val path = "/libraries/${spec.libraryId}/${if (targetType == "movie") "movies" else "shows"}/$targetId"
            report("stage=detail_request type=$targetType")
            var compatibilityRetry = false
            val response = try {
                withTimeout(8_000L) {
                    suspend fun read(suffix: String) = request(path + suffix, responseLimit = 2L * 1024 * 1024,
                        spoiler = source.isSpoiler, lane = ShyniRequestLane.CATALOG, singleAttempt = true,
                        expectedToken = account, failFastAuthorization = true).objectValue()
                    try { read("?fields=full") } catch (error: ApiException) {
                        if (error.isEpisodeIdentityFailure() || error.status !in setOf(400, 422)) throw error
                        currentCoroutineContext().ensureActive(); authorization()
                        compatibilityRetry = true
                        read("")
                    }
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive(); authorization()
                report("result=timeout compatibility_retry=$compatibilityRetry")
                return@withContext null
            } catch (cancel: CancellationException) {
                report("result=cancelled")
                throw cancel
            } catch (error: ApiException) {
                report("result=request_failed status=${error.status} compatibility_retry=$compatibilityRetry")
                throw error
            }
            currentCoroutineContext().ensureActive(); authorization()
            val returnedId = response.exactPositiveInt("id") ?: run {
                report("result=response_id_missing compatibility_retry=$compatibilityRetry")
                return@withContext null
            }
            // A merged View returns the representative show, plus all physical show IDs.
            // In that case require both explicit View bindings and both group members.
            val representedShow = if (targetType == "show" && returnedId != targetId &&
                response.exactPositiveInt("library_view_id") == spec.libraryId &&
                response.exactPositiveInt("view_item_id") == viewItemId) {
                val members = response.optJSONArray("show_ids")?.takeIf { it.length() in 1..256 }
                val ids = members?.let { rows -> (0 until rows.length()).mapNotNull { index ->
                    JSONObject().put("id", rows.opt(index)).exactPositiveInt("id")
                } }.orEmpty()
                targetId in ids && returnedId in ids
            } else false
            val contextMatches = matchesContext(response)
            val identityMatches = returnedId == targetId || representedShow
            val metadataMatches = response.isNull("metadata_item_id") || response.exactPositiveInt("metadata_item_id") == returnedId
            val typeMatches = if (contextMatches && identityMatches && metadataMatches)
                parseMedia(response, spec.libraryId, targetType).type == targetType else null
            if (!contextMatches || !identityMatches || !metadataMatches || typeMatches != true) {
                report("result=binding_rejected context_match=$contextMatches identity_match=$identityMatches metadata_match=$metadataMatches type_checked=${typeMatches != null} type_match=${typeMatches == true} representative=$representedShow")
                return@withContext null
            }
            val result = source.copy(productionCountries = mediaProductionCountries(response),
                originalLanguage = mediaOriginalLanguage(response))
            if (!result.hasKnownMediaOrigin()) {
                report("result=origin_absent compatibility_retry=$compatibilityRetry")
                return@withContext null
            }
            if (mediaOriginCache.size >= 64) mediaOriginCache.clear()
            mediaOriginCache[cacheKey] = CachedMediaOrigin(System.currentTimeMillis(), result.productionCountries, result.originalLanguage)
            report("result=resolved country_present=${result.productionCountries.isNotEmpty()} language_present=${!result.originalLanguage.isNullOrBlank()} compatibility_retry=$compatibilityRetry")
            result
        }
    }

    /** File navigation stays in one physical folder. Series navigation follows verified episode order. */
    suspend fun playbackNeighbors(spec: PlaybackSpec, decodedHeight: Int? = null): PlaybackNeighbors =
        playbackNeighbors(spec, episodeOnly = false, decodedHeight = decodedHeight)

    /** Resolve only the movie-detail endpoint's explicit ordered-part contract. */
    internal suspend fun movieParts(spec: PlaybackSpec): VerifiedMovieParts? {
        val source = spec.sourceItem?.takeIf { it.type == "movie" && it.id == spec.itemId &&
            it.libraryId == spec.libraryId && it.viewItemId == spec.viewItemId } ?: return null
        val viewItem = spec.viewItemId?.takeIf { it > 0 } ?: return null
        val authorize = playbackTransportAuthorization(spec)
        val account = token
        val privateGrant = if (source.isSpoiler) spoilerGrant() else null
        authorize()
        val response = request("/libraries/${spec.libraryId}/movies/${spec.itemId}",
            spoiler = source.isSpoiler, spoilerToken = privateGrant?.token, expectedToken = account,
            responseLimit = 2L * 1024 * 1024, singleAttempt = true, failFastAuthorization = true)
        currentCoroutineContext().ensureActive()
        authorize()
        return (response as? JSONObject)?.let {
            verifiedMovieParts(it, spec.libraryId, viewItem, spec.itemId, spec.partId)
        }
    }

    /** Retry an authenticated movie progress observation without using device time. */
    internal suspend fun movieProgress(spec: PlaybackSpec): VerifiedMovieProgress? {
        val source = spec.sourceItem?.takeIf { it.type == "movie" && it.id == spec.itemId &&
            it.libraryId == spec.libraryId && it.viewItemId == spec.viewItemId } ?: return null
        val authorize = playbackTransportAuthorization(spec)
        val account = token
        val privateGrant = if (source.isSpoiler) spoilerGrant() else null
        authorize()
        val response = request("/playback/progress?item_ids=${spec.itemId}&library_view_id=${spec.libraryId}",
            spoiler = source.isSpoiler, spoilerToken = privateGrant?.token, expectedToken = account,
            responseLimit = 2L * 1024 * 1024, singleAttempt = true, failFastAuthorization = true)
        currentCoroutineContext().ensureActive(); authorize()
        val revision = multipartProgressRevision(response, spec.itemId, spec.libraryId, spec.viewItemId) ?: return null
        val row = progressFor(response, spec.itemId)
        return VerifiedMovieProgress(revision, row?.intOrNull("part_id")?.takeIf { it > 0 }, row?.watchedState())
    }

    /** Rehydrate an encrypted local Home record only after current server authorization and revision checks. */
    internal suspend fun localResumeHomeItem(entry: MultipartResumeEntry): MediaItem? {
        val account = token?.takeIf { it.isNotBlank() } ?: throw ApiException("로그인이 필요합니다.", 401)
        val privateIdentity = if (entry.isSpoiler) spoilerKey() else null
        val privateGrant = if (entry.isSpoiler) spoilerGrant() else null
        fun authorize() {
            if (account != token) throw ApiException("로그인 정보가 변경되었습니다.", 401)
            if (entry.isSpoiler && (privateIdentity == null || privateIdentity != spoilerKey() || privateGrant == null ||
                    !SpoilerAccessRegistry.isCurrent(privateIdentity, privateGrant))) {
                throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
            }
        }
        authorize()
        val progress = request("/playback/progress?item_ids=${entry.itemId}&library_view_id=${entry.libraryId}",
            spoiler = entry.isSpoiler, spoilerToken = privateGrant?.token, expectedToken = account,
            responseLimit = 2L * 1024 * 1024, singleAttempt = true, failFastAuthorization = true)
        currentCoroutineContext().ensureActive(); authorize()
        if (multipartProgressRevision(progress, entry.itemId, entry.libraryId, entry.viewItemId) != entry.resume.serverRevision ||
            progressFor(progress, entry.itemId)?.watchedState() == true) return null
        val detail = request("/libraries/${entry.libraryId}/movies/${entry.itemId}",
            spoiler = entry.isSpoiler, spoilerToken = privateGrant?.token, expectedToken = account,
            responseLimit = 2L * 1024 * 1024, singleAttempt = true, failFastAuthorization = true) as? JSONObject ?: return null
        currentCoroutineContext().ensureActive(); authorize()
        val parts = verifiedMovieParts(detail, entry.libraryId, entry.viewItemId, entry.itemId, entry.resume.partId) ?: return null
        if (detail.stringOrNull("title") == null && detail.stringOrNull("name") == null) return null
        val movie = parseMedia(detail, entry.libraryId, "movie")
        if (movie.id != entry.itemId || movie.type != "movie" || movie.viewItemId != entry.viewItemId) return null
        val duration = entry.resume.durationMs.takeIf { it > 0 } ?: movie.durationMs
        if (duration > 0 && entry.resume.positionMs >= duration) return null
        val finalProgress = request("/playback/progress?item_ids=${entry.itemId}&library_view_id=${entry.libraryId}",
            spoiler = entry.isSpoiler, spoilerToken = privateGrant?.token, expectedToken = account,
            responseLimit = 2L * 1024 * 1024, singleAttempt = true, failFastAuthorization = true)
        currentCoroutineContext().ensureActive(); authorize()
        if (multipartProgressRevision(finalProgress, entry.itemId, entry.libraryId, entry.viewItemId) != entry.resume.serverRevision ||
            progressFor(finalProgress, entry.itemId)?.watchedState() == true) return null
        return movie.copy(libraryId = entry.libraryId, viewItemId = entry.viewItemId, isSpoiler = entry.isSpoiler,
            resumeMs = entry.resume.positionMs, durationMs = duration, watched = false,
            playbackPartId = entry.resume.partId, watchState = MediaWatchState.IN_PROGRESS, localResumeOnly = true,
            displaySubtitle = "이 기기에서 이어보기")
    }

    /** The EOF handoff has a deadline and does not need to resolve toolbar file navigation. */
    suspend fun continuousPlaybackNeighbors(spec: PlaybackSpec, decodedHeight: Int? = null): PlaybackNeighbors =
        playbackNeighbors(spec, episodeOnly = true, decodedHeight = decodedHeight)

    private suspend fun playbackNeighbors(spec: PlaybackSpec, episodeOnly: Boolean, decodedHeight: Int?): PlaybackNeighbors {
        val authorization = playbackTransportAuthorization(spec)
        val account = token
        return withContext(Dispatchers.Default) {
        currentCoroutineContext().ensureActive(); authorization()
        val current = spec.sourceItem?.takeIf { it.playable && it.libraryId == spec.libraryId }
            ?: return@withContext PlaybackNeighbors()
        fun validOrder(row: JSONObject, key: String, parsed: Int?): Boolean {
            if (row.isNull(key)) return true
            return runCatching {
                val value = row.opt(key)
                if (value !is Number && value !is String) return@runCatching false
                val exact = java.math.BigDecimal(value.toString()).intValueExact()
                exact >= 0 && exact == parsed
            }.getOrDefault(false)
        }
        if (episodeOnly && current.type != "episode") return@withContext PlaybackNeighbors()
        val libraryId = spec.libraryId
        val privateCatalog = current.isSpoiler
        val capturedPrivateGrant = if (privateCatalog) spoilerGrant() else null
        authorization()
        // Some server versions name the episode header's ID metadata_item_id.
        // Validate both aliases before using either one, without mutating the
        // shared media-info cache or relaxing identity checks for other clients.
        fun canonicalEpisodeInfo(info: JSONObject): JSONObject? {
            val item = info.optJSONObject("item") ?: return null
            val id = item.exactPositiveInt("id") ?: item.exactPositiveInt("metadata_item_id") ?: return null
            if ((!item.isNull("id") && item.exactPositiveInt("id") != id) ||
                (!item.isNull("metadata_item_id") && item.exactPositiveInt("metadata_item_id") != id)) return null
            if (!item.isNull("id")) return info
            return JSONObject(info.toString()).apply { getJSONObject("item").put("id", id) }
        }
        // A foreground EOF lookup follows an absent or stale prefetch. Never replay
        // a cached partial response across automatic or user-requested retries.
        val currentResponse = partMediaInfo(spec, fresh = episodeOnly, validate = authorization,
            expectedToken = account, spoilerToken = capturedPrivateGrant?.token)
        val currentInfo = if (current.type == "episode") {
            canonicalEpisodeInfo(currentResponse) ?: return@withContext PlaybackNeighbors()
        } else currentResponse
        val originalBoundShowId = currentInfo.optJSONObject("item")?.let { row ->
            val id = row.exactPositiveInt("id") ?: row.exactPositiveInt("metadata_item_id")
            row.exactPositiveInt("show_id")?.takeIf {
                id == current.id && (row.isNull("id") || row.exactPositiveInt("id") == current.id) &&
                    (row.isNull("metadata_item_id") || row.exactPositiveInt("metadata_item_id") == current.id) &&
                    row.exactPositiveInt("library_view_id") == libraryId &&
                    row.exactPositiveInt("view_item_id") == current.viewItemId &&
                    (privateCatalog || !row.optBoolean("spoiler_enabled"))
            }
        }
        val parts = physicalParts(currentInfo)
        val exactActive = parts.singleOrNull { it.partId == spec.partId }
        var variantSeasonHint = current.seasonNumber
        var variantEpisodeHint = current.episodeNumber
        var variantShowHint = current.showId
        // A View can merge different physical metadata items for one episode.
        // Only trust a differing physical ID after the server's authenticated
        // versions response binds this exact selected part to the current View.
        suspend fun verifiedVariantPart(): PhysicalPart? {
            if (current.type != "episode" || current.id != spec.itemId || current.id <= 0 ||
                current.libraryId != spec.libraryId || current.viewItemId?.let { it > 0 } != true ||
                current.viewItemId != spec.viewItemId || spec.partId <= 0 ||
                (current.seasonNumber != null && current.seasonNumber < 0) ||
                (current.episodeNumber != null && current.episodeNumber < 0)) return null
            val selected = rows(currentInfo, "parts").filter { row ->
                row.exactPositiveInt("id") == spec.partId || row.exactPositiveInt("part_id") == spec.partId
            }.singleOrNull() ?: return null
            if ((!selected.isNull("id") && selected.exactPositiveInt("id") != spec.partId) ||
                (!selected.isNull("part_id") && selected.exactPositiveInt("part_id") != spec.partId)) return null
            val infoItem = currentInfo.optJSONObject("item") ?: return null
            val infoId = infoItem.exactPositiveInt("id") ?: infoItem.exactPositiveInt("metadata_item_id") ?: return null
            // Some servers name the owner only on the part-info header. Still
            // require the authenticated version pool to prove this exact mapping.
            val physicalId = (if (selected.isNull("metadata_item_id")) infoId else selected.exactPositiveInt("metadata_item_id"))
                ?.takeIf { it != current.id } ?: return null
            if (infoId != current.id && infoId != physicalId) return null
            fun validInfoScope(row: JSONObject, episodeItem: Boolean = false): Boolean {
                if ((!row.isNull("library_view_id") && row.exactPositiveInt("library_view_id") != libraryId) ||
                    (!row.isNull("view_item_id") && row.exactPositiveInt("view_item_id") != current.viewItemId) ||
                    (!row.isNull("spoiler_enabled") && row.booleanOrNull("spoiler_enabled") != privateCatalog)) return false
                if (!row.isNull("show_id")) {
                    val show = row.exactPositiveInt("show_id") ?: return false
                    if (variantShowHint != null && variantShowHint != show) return false
                    variantShowHint = show
                }
                val orderKeys = if (episodeItem) listOf("season_number", "episode_number", "index_")
                    else listOf("season_number", "episode_number")
                for (key in orderKeys) {
                    if (row.isNull(key)) continue
                    val number = runCatching {
                        val raw = row.opt(key)
                        if (raw !is Number && raw !is String) return@runCatching null
                        java.math.BigDecimal(raw.toString()).intValueExact().takeIf { it >= 0 }
                    }.getOrNull() ?: return false
                    if (key == "season_number") {
                        if (variantSeasonHint != null && variantSeasonHint != number) return false
                        variantSeasonHint = number
                    } else {
                        if (variantEpisodeHint != null && variantEpisodeHint != number) return false
                        variantEpisodeHint = number
                    }
                }
                return true
            }
            if ((!infoItem.isNull("id") && infoItem.exactPositiveInt("id") !in setOf(current.id, physicalId)) ||
                (!infoItem.isNull("metadata_item_id") && infoItem.exactPositiveInt("metadata_item_id") !in setOf(current.id, physicalId)) ||
                !validInfoScope(infoItem, episodeItem = true) || !validInfoScope(selected)) return null
            authorization()
            val response = try {
                request("/playback/versions", decisionBody(current), spoiler = privateCatalog,
                    responseLimit = 2L * 1024 * 1024, singleAttempt = true, expectedToken = account,
                    spoilerToken = capturedPrivateGrant?.token, failFastAuthorization = true).objectValue()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: ApiException) {
                if (error.status == 401 || error.status == 403) throw error
                return null
            }
            currentCoroutineContext().ensureActive(); authorization()
            if ((!response.isNull("library_view_id") && response.exactPositiveInt("library_view_id") != libraryId) ||
                (!response.isNull("view_item_id") && response.exactPositiveInt("view_item_id") != current.viewItemId) ||
                (!response.isNull("options") && response.optJSONArray("options") == null) ||
                (!response.isNull("source_info") && response.optJSONObject("source_info") == null)) return null
            val versionRows = rows(response, "options") + listOfNotNull(response.optJSONObject("source_info"))
            val selectedVersions = versionRows.filter { it.exactPositiveInt("part_id") == spec.partId }
            if (selectedVersions.isEmpty() || selectedVersions.any { row ->
                    row.exactPositiveInt("metadata_item_id") != physicalId ||
                        !validInfoScope(row)
                }) return null
            // Parse only the verified row; do not globally relax physicalParts for
            // subtitles, watch state, or unrelated file navigation.
            val rebound = JSONObject(currentInfo.toString())
            val reboundItem = rebound.optJSONObject("item") ?: return null
            reboundItem.put("id", physicalId)
            authorization()
            val part = physicalParts(rebound).singleOrNull { it.partId == spec.partId && it.metadataId == physicalId }
                ?: return null
            return part.copy(height = part.height ?: selectedVersions.firstNotNullOfOrNull { it.sourceHeight() })
        }
        val variant = if (exactActive?.metadataId != current.id) verifiedVariantPart() else null
        val active = variant ?: exactActive ?: return@withContext PlaybackNeighbors()
        val boundShowId = originalBoundShowId ?: variant?.let { physical ->
            currentInfo.optJSONObject("item")?.let { row ->
                val id = row.exactPositiveInt("id") ?: row.exactPositiveInt("metadata_item_id")
                row.exactPositiveInt("show_id")?.takeIf {
                    id in setOf(current.id, physical.metadataId) &&
                        (row.isNull("id") || row.exactPositiveInt("id") in setOf(current.id, physical.metadataId)) &&
                        (row.isNull("metadata_item_id") || row.exactPositiveInt("metadata_item_id") in setOf(current.id, physical.metadataId)) &&
                        row.exactPositiveInt("library_view_id") == libraryId &&
                        row.exactPositiveInt("view_item_id") == current.viewItemId &&
                        (privateCatalog || !row.optBoolean("spoiler_enabled"))
                }
            }
        }
        val folder = active.folderKey
        val canFindNextEpisode = current.type == "episode" && current.id == spec.itemId &&
            (active.metadataId == current.id || variant != null) && current.viewItemId != null && current.viewItemId == spec.viewItemId
        if ((episodeOnly || folder == null) && !canFindNextEpisode) return@withContext PlaybackNeighbors()
        fun navigationItem(item: MediaItem, file: PhysicalPart): MediaItem = item.copy(id = file.metadataId,
            folderKey = file.folderKey, navigationPartId = file.partId, playbackPartId = file.partId, markers = emptyList())
        val sameItemParts = parts.filter { !episodeOnly && folder != null && it.folderKey == folder }
            .sortedWith(compareBy<PhysicalPart> { it.partIndex ?: Int.MAX_VALUE }.thenBy { it.fileName }.thenBy { it.partId })
        val partIndex = sameItemParts.indexOfFirst { it.partId == spec.partId }
        val previousPart = sameItemParts.getOrNull(partIndex - 1)?.let { navigationItem(current, it) }
        val nextPart = sameItemParts.getOrNull(partIndex + 1)?.let { navigationItem(current, it) }
        if (previousPart != null && nextPart != null && !canFindNextEpisode)
            return@withContext PlaybackNeighbors(previousPart, nextPart)
        var episodeEntries = emptyList<MediaItem>()
        var episodeShowBindingClear = false
        var invalidCurrentEpisode = false
        var invalidEpisodeCatalog = false
        var completeEpisodeCatalog = false
        var finalEpisode = false
        val entries = when (current.type) {
            "movie" -> {
                val query = spec.navigationQuery.trim()
                val path = if (query.isEmpty()) "/libraries/$libraryId/movies?sort=title" else
                    "/libraries/$libraryId/search?q=${encode(query)}&limit=200&metadata_type=1"
                rows(request(path, responseLimit = 16L * 1024 * 1024, spoiler = privateCatalog,
                    expectedToken = account, spoilerToken = capturedPrivateGrant?.token), "items", "results")
                    .asSequence().filter { !it.optBoolean("remote") && it.stringOrNull("federated_id") == null }
                    .take(10_000).map { row ->
                        parseMedia(row, libraryId, "movie").let { parsed ->
                            parsed.copy(isSpoiler = privateCatalog,
                                viewItemId = parsed.viewItemId ?: current.viewItemId.takeIf { parsed.id == current.id })
                        }
                    }.filter { it.type == "movie" && it.viewItemId != null }
                    .distinctBy { it.viewItemId }.toList()
            }
            "episode" -> {
                try {
                    if (current.showId != null && boundShowId != null && current.showId != boundShowId)
                        return@withContext PlaybackNeighbors(previousPart, nextPart)
                    val showId = (current.showId?.takeIf { it > 0 } ?: boundShowId)?.also { episodeShowBindingClear = true }
                        ?: current.viewItemId?.let { viewItemId ->
                            val matches = rows(request("/libraries/$libraryId/shows?sort=title",
                                responseLimit = 16L * 1024 * 1024, spoiler = privateCatalog,
                                expectedToken = account, spoilerToken = capturedPrivateGrant?.token))
                                .take(10_000).filter { !it.optBoolean("remote") && it.stringOrNull("federated_id") == null &&
                                    it.exactPositiveInt("view_item_id") == viewItemId &&
                                    (it.isNull("library_view_id") || it.exactPositiveInt("library_view_id") == libraryId) &&
                                    (privateCatalog || !it.optBoolean("spoiler_enabled")) }
                            val ids = matches.mapNotNull { row ->
                                val id = row.exactPositiveInt("id") ?: row.exactPositiveInt("metadata_item_id")
                                id?.takeIf { (row.isNull("id") || row.exactPositiveInt("id") == it) &&
                                    (row.isNull("metadata_item_id") || row.exactPositiveInt("metadata_item_id") == it) }
                            }.distinct()
                            episodeShowBindingClear = ids.size == 1
                            ids.singleOrNull()
                        } ?: return@withContext PlaybackNeighbors(previousPart, nextPart)
                    val catalog = request("/libraries/$libraryId/shows/$showId/episodes",
                        responseLimit = 16L * 1024 * 1024, spoiler = privateCatalog,
                        expectedToken = account, spoilerToken = capturedPrivateGrant?.token)
                    val rawRows = rowArray(catalog, "items", "episodes")
                    val catalogRows = rows(rawRows)
                    val parsed = catalogRows
                        .asSequence().filter { !it.optBoolean("remote") && it.stringOrNull("federated_id") == null }
                        .take(10_000).map { row ->
                            parseMedia(row, libraryId, "episode").let { episode ->
                                if ((!row.isNull("id") && row.exactPositiveInt("id") != episode.id) ||
                                    (!row.isNull("metadata_item_id") && row.exactPositiveInt("metadata_item_id") != episode.id) ||
                                    (!row.isNull("view_item_id") && row.exactPositiveInt("view_item_id") != episode.viewItemId) ||
                                    (!row.isNull("show_id") && row.exactPositiveInt("show_id") != episode.showId) ||
                                    !validOrder(row, "season_number", episode.seasonNumber) ||
                                    !validOrder(row, "episode_number", episode.episodeNumber) ||
                                    (row.isNull("episode_number") && !validOrder(row, "index_", episode.episodeNumber))) invalidEpisodeCatalog = true
                                val sameShow = episodeShowBindingClear && episode.type == "episode" &&
                                    (row.isNull("library_view_id") || row.exactPositiveInt("library_view_id") == libraryId) &&
                                    (episode.showId == null || episode.showId == showId) &&
                                    (episode.id != current.id || episode.viewItemId == null || episode.viewItemId == current.viewItemId) &&
                                    (episode.isSpoiler || privateCatalog) == current.isSpoiler
                                if ((episode.id == current.id || (variant != null && episode.id == variant.metadataId)) && !sameShow)
                                    invalidCurrentEpisode = true
                                row to episode.copy(showTitle = episode.showTitle ?: current.showTitle.takeIf { sameShow })
                                    .let { if (sameShow) it.inheritMediaOrigin(current) else it }
                            }
                        }.toList()
                    // Keep positive privacy and explicit show/View evidence for the
                    // stricter credits shortcut; generic file navigation stays unchanged.
                    episodeEntries = parsed.filter { (row, item) ->
                        (row.isNull("library_view_id") || row.exactPositiveInt("library_view_id") == libraryId) &&
                            (item.showId == null || item.showId == showId)
                    }.map { (_, item) -> item.copy(showId = showId, isSpoiler = item.isSpoiler || privateCatalog,
                            viewItemId = item.viewItemId ?: current.viewItemId.takeIf { item.id == current.id }) }
                        .filter { it.type == "episode" && it.id > 0 && (it.viewItemId == null || it.viewItemId > 0) &&
                            (it.id != current.id || it.viewItemId == current.viewItemId) &&
                            it.isSpoiler == privateCatalog }
                    val envelope = catalog as? JSONObject
                    completeEpisodeCatalog = rawRows.length() == episodeEntries.size && catalogRows.size < 10_000 &&
                        envelope?.optBoolean("has_more") != true &&
                        (envelope?.optInt("offset", 0) ?: 0) == 0 &&
                        listOf("total", "total_count").all { key -> envelope == null || envelope.isNull(key) ||
                            envelope.exactPositiveInt(key) == catalogRows.size } &&
                        episodeEntries.all { it.seasonNumber != null && it.episodeNumber != null }
                    parsed.map { (_, item) -> item.copy(showId = showId, isSpoiler = privateCatalog,
                        viewItemId = item.viewItemId ?: current.viewItemId.takeIf { item.id == current.id }) }
                        .filter { it.type == "episode" && it.viewItemId != null }
                        .sortedWith(compareBy<MediaItem> { it.seasonNumber ?: Int.MAX_VALUE }
                            .thenBy { it.episodeNumber ?: Int.MAX_VALUE }.thenBy { it.id })
                        .distinctBy { if (it.seasonNumber != null && it.episodeNumber != null)
                            "${it.seasonNumber}:${it.episodeNumber}" else "id:${it.id}" }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: ApiException) {
                    if (error.status == 401 || error.status == 403) throw error
                    return@withContext PlaybackNeighbors(previousPart, nextPart)
                } catch (_: Exception) {
                    return@withContext PlaybackNeighbors(previousPart, nextPart)
                }
            }
            else -> return@withContext PlaybackNeighbors()
        }
        val exact = entries.indexOfFirst { it.id == current.id }
        val index = if (exact >= 0) exact else entries.indexOfFirst {
            if (current.type == "movie") current.viewItemId != null && it.viewItemId == current.viewItemId
            else current.seasonNumber != null && current.episodeNumber != null &&
                it.seasonNumber == current.seasonNumber && it.episodeNumber == current.episodeNumber
        }
        suspend fun verified(candidates: List<MediaItem>): MediaItem? {
            if (folder == null) return null
            for (candidate in candidates.take(8)) {
                val response = try {
                    mediaInfo("$libraryId:item:${candidate.id}:view:${candidate.viewItemId}",
                        "/libraries/$libraryId/media_info/item/${candidate.id}?library_view_id=$libraryId&view_item_id=${candidate.viewItemId}", privateCatalog,
                        validate = authorization, expectedToken = account, spoilerToken = capturedPrivateGrant?.token)
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { continue }
                val info = if (current.type == "episode") canonicalEpisodeInfo(response) ?: continue else response
                if (current.type == "episode") {
                    val item = info.optJSONObject("item") ?: continue
                    if (item.exactPositiveInt("id") != candidate.id ||
                        (!item.isNull("view_item_id") && item.exactPositiveInt("view_item_id") != candidate.viewItemId) ||
                        (!item.isNull("library_view_id") && item.exactPositiveInt("library_view_id") != libraryId)) continue
                }
                val matching = physicalParts(info).filter { it.folderKey == folder && it.partId != spec.partId &&
                    (current.type != "episode" || it.metadataId == candidate.id) }
                    .sortedWith(compareBy<PhysicalPart> { it.partIndex ?: Int.MAX_VALUE }.thenBy { it.fileName }.thenBy { it.partId })
                matching.firstOrNull()?.let { return navigationItem(candidate, it) }
            }
            return null
        }
        suspend fun verifiedNextEpisode(): Pair<MediaItem, MediaItem>? {
            if (!canFindNextEpisode || !episodeShowBindingClear || invalidCurrentEpisode || invalidEpisodeCatalog) return null
            // The current View's exact episode may fill in numbers omitted by a
            // continue-watching card; never replace a conflicting number or guess.
            val anchors = episodeEntries.filter {
                it.id == current.id || (variant != null && it.id == variant.metadataId)
            }
            if (anchors.isEmpty() || anchors.groupingBy { it.id }.eachCount().any { it.value != 1 }) return null
            // The authenticated versions response above proves only this selected
            // physical ID belongs to the representative. A physical-only anchor
            // must also match the exact View, show, library, privacy and ordering;
            // if both records appear, all of those fields must agree.
            if (anchors.any {
                    it.libraryId != current.libraryId || it.viewItemId != current.viewItemId ||
                        it.isSpoiler != current.isSpoiler || it.showId != anchors.first().showId ||
                        it.seasonNumber != anchors.first().seasonNumber || it.episodeNumber != anchors.first().episodeNumber
                }) return null
            val anchor = (anchors.firstOrNull { it.id == current.id } ?: anchors.singleOrNull())
                ?.copy(id = current.id) ?: return null
            val season = anchor.seasonNumber?.takeIf { it >= 0 } ?: return null
            val episode = anchor.episodeNumber?.takeIf { it >= 0 } ?: return null
            if ((current.seasonNumber != null && current.seasonNumber != season) ||
                (current.episodeNumber != null && current.episodeNumber != episode)) return null
            if (variant != null && ((variantSeasonHint != null && variantSeasonHint != season) ||
                    (variantEpisodeHint != null && variantEpisodeHint != episode) ||
                    (variantShowHint != null && variantShowHint != anchor.showId))) return null
            val ordered = episodeEntries.filter {
                it.id != current.id && it.id != active.metadataId &&
                    it.seasonNumber?.let { value -> value >= 0 } == true &&
                    it.episodeNumber?.let { value -> value >= 0 } == true &&
                    (it.seasonNumber!! > season || (it.seasonNumber == season && it.episodeNumber!! > episode))
            }.sortedWith(compareBy<MediaItem> { it.seasonNumber!! }.thenBy { it.episodeNumber!! }.thenBy { it.id })
            if (ordered.isEmpty()) {
                finalEpisode = completeEpisodeCatalog
                return null
            }
            val first = ordered.first()
            val samePosition = ordered.filter { it.seasonNumber == first.seasonNumber && it.episodeNumber == first.episodeNumber }
            // Duplicate rows are not independent evidence of a version.
            if (samePosition.any { candidate -> episodeEntries.count { it.id == candidate.id } != 1 }) return null
            // Match the physical source rather than a temporary transcode. Unknown
            // sizes retain existing server preference and split-file order.
            val desiredHeight = active.height ?: decodedHeight?.takeIf { !spec.isServerConversion && it in 1..16_384 }
                ?: mediaResolutionHeight(current.resolutionLabel)
            fun <T> List<T>.closest(height: (T) -> Int?): T? {
                if (desiredHeight == null) return firstOrNull()
                return mapNotNull { value -> height(value)?.let { value to it } }
                    .minWithOrNull(compareBy<Pair<T, Int>> { kotlin.math.abs(it.second - desiredHeight) }
                        .thenBy { it.second })?.first ?: firstOrNull()
            }
            fun sameScope(row: JSONObject, view: Int, checkIndex: Boolean = true): Boolean =
                (row.isNull("library_view_id") || row.exactPositiveInt("library_view_id") == libraryId) &&
                    (row.isNull("view_item_id") || row.exactPositiveInt("view_item_id") == view) &&
                    (row.isNull("show_id") || row.exactPositiveInt("show_id") == first.showId) &&
                    (row.isNull("spoiler_enabled") || row.booleanOrNull("spoiler_enabled") == privateCatalog) &&
                    validOrder(row, "season_number", first.seasonNumber) &&
                    validOrder(row, "episode_number", first.episodeNumber) &&
                    (!checkIndex || validOrder(row, "index_", first.episodeNumber))
            suspend fun versionRows(candidate: MediaItem, requireView: Boolean = false): List<JSONObject>? {
                val view = candidate.viewItemId ?: return null
                authorization()
                val versions = try {
                    request("/playback/versions", decisionBody(candidate), spoiler = privateCatalog,
                        responseLimit = 2L * 1024 * 1024, singleAttempt = true, expectedToken = account,
                        spoilerToken = capturedPrivateGrant?.token, failFastAuthorization = true).objectValue()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: ApiException) {
                    if (error.status == 401 || error.status == 403) throw error
                    return null
                }
                currentCoroutineContext().ensureActive(); authorization()
                if (!sameScope(versions, view) || (!versions.isNull("options") && versions.optJSONArray("options") == null) ||
                    (!versions.isNull("source_info") && versions.optJSONObject("source_info") == null)) return null
                val source = versions.optJSONObject("source_info")
                val options = rows(versions, "options")
                if ((versions.optJSONArray("options")?.length() ?: 0) != options.size) return null
                if (requireView && versions.exactPositiveInt("view_item_id") != view) return null
                // Prefer the server default on a tie. Keep options too because
                // source_info may omit the default part's resolution.
                val rows = listOfNotNull(source) + options
                if (rows.isEmpty() || rows.any { it.exactPositiveInt("part_id") == null || !sameScope(it, view) } ||
                    rows.groupBy { it.exactPositiveInt("part_id") }.values.any { group ->
                        group.map { it.exactPositiveInt("metadata_item_id") }.distinct().size != 1
                    }) return null
                return rows
            }
            var verifiedVersionPartId: Int? = null
            var versionHeight: Int? = null
            val next = if (samePosition.size == 1) first else {
                // Equal season/episode numbers never establish a shared identity.
                // If the catalogue lacks View IDs, require an explicit binding
                // in the authenticated pool before using a common series View.
                val views = samePosition.mapNotNull { it.viewItemId }.distinct()
                if (views.size > 1) return null
                val view = views.singleOrNull() ?: current.viewItemId ?: return null
                val ids = samePosition.map { it.id }.toSet()
                if (ids.size != samePosition.size || samePosition.any { it.libraryId != libraryId ||
                        it.showId != first.showId || it.isSpoiler != privateCatalog }) return null
                val pool = versionRows(first.copy(viewItemId = view), samePosition.any { it.viewItemId == null })
                    ?: return null
                if (pool.any { it.exactPositiveInt("metadata_item_id") !in ids } ||
                    pool.mapNotNull { it.exactPositiveInt("metadata_item_id") }.toSet() != ids) return null
                val byId = samePosition.associateBy { it.id }
                fun height(row: JSONObject) = row.sourceHeight()
                    ?: mediaResolutionHeight(byId[row.exactPositiveInt("metadata_item_id")]?.resolutionLabel)
                val chosen = pool.closest(::height) ?: return null
                verifiedVersionPartId = chosen.exactPositiveInt("part_id") ?: return null
                versionHeight = height(chosen)
                byId[chosen.exactPositiveInt("metadata_item_id")]?.copy(viewItemId = view) ?: return null
            }
            val candidates = listOf(next)
            suspend fun infoFor(candidate: MediaItem, view: Int): JSONObject? = canonicalEpisodeInfo(mediaInfo(
                "$libraryId:item:${candidate.id}:view:$view",
                "/libraries/$libraryId/media_info/item/${candidate.id}?library_view_id=$libraryId&view_item_id=$view",
                privateCatalog, fresh = episodeOnly, validate = authorization, expectedToken = account,
                spoilerToken = capturedPrivateGrant?.token))

            // Some show catalogues omit individual View IDs. Look up the
            // candidate in its one known season, without guessing its View.
            suspend fun episodeViewFromSeason(candidate: MediaItem): Int? {
                val showId = candidate.showId ?: return null
                val seasonNumber = candidate.seasonNumber ?: return null
                authorization()
                val seasons = rows(request("/libraries/$libraryId/shows/$showId/seasons?platform=mobile",
                    spoiler = privateCatalog, expectedToken = account,
                    spoilerToken = capturedPrivateGrant?.token), "items", "results").map { row ->
                    row to parseMedia(row, libraryId, "season")
                }.filter { (row, season) -> season.id > 0 && season.seasonNumber == seasonNumber &&
                    (row.isNull("library_view_id") || row.exactPositiveInt("library_view_id") == libraryId) &&
                    (season.showId == null || season.showId == showId) &&
                    (season.isSpoiler || privateCatalog) == privateCatalog }
                val season = seasons.singleOrNull()?.second ?: return null
                val matches = mutableListOf<MediaItem>()
                var offset = 0
                while (offset < 300) {
                    authorization()
                    val batch = rows(request("/libraries/$libraryId/shows/$showId/seasons/${season.id}/episodes?limit=100&offset=$offset",
                        spoiler = privateCatalog, expectedToken = account,
                        spoilerToken = capturedPrivateGrant?.token), "items", "episodes")
                    val sameId = batch.map { row -> row to parseMedia(row, libraryId, "episode") }
                        .filter { (_, item) -> item.id == candidate.id && item.type == "episode" }
                    if (sameId.any { (row, item) ->
                            (!row.isNull("id") && row.exactPositiveInt("id") != item.id) ||
                            (!row.isNull("metadata_item_id") && row.exactPositiveInt("metadata_item_id") != item.id) ||
                            (!row.isNull("view_item_id") && row.exactPositiveInt("view_item_id") != item.viewItemId) ||
                            (!row.isNull("show_id") && row.exactPositiveInt("show_id") != showId) ||
                            (!row.isNull("library_view_id") && row.exactPositiveInt("library_view_id") != libraryId) ||
                            (item.isSpoiler || privateCatalog) != privateCatalog ||
                            !validOrder(row, "season_number", item.seasonNumber) ||
                            !validOrder(row, "episode_number", item.episodeNumber) ||
                            (item.seasonNumber != null && item.seasonNumber != candidate.seasonNumber) ||
                            (item.episodeNumber != null && item.episodeNumber != candidate.episodeNumber) }) {
                        throw IllegalStateException("Conflicting episode order")
                    }
                    matches += sameId.filter { (row, item) ->
                            (row.isNull("id") || row.exactPositiveInt("id") == item.id) &&
                            (row.isNull("metadata_item_id") || row.exactPositiveInt("metadata_item_id") == item.id) &&
                            (row.isNull("view_item_id") || row.exactPositiveInt("view_item_id") == item.viewItemId) &&
                            (row.isNull("show_id") || row.exactPositiveInt("show_id") == item.showId) &&
                            (row.isNull("library_view_id") || row.exactPositiveInt("library_view_id") == libraryId) &&
                            (item.showId == null || item.showId == showId) &&
                            (item.seasonNumber == null || item.seasonNumber == candidate.seasonNumber) &&
                            (item.episodeNumber == null || item.episodeNumber == candidate.episodeNumber) &&
                            (item.isSpoiler || privateCatalog) == privateCatalog }
                        .map { it.second }
                    if (batch.size < 100) {
                        if (matches.size > 1) throw IllegalStateException("Ambiguous episode View")
                        return matches.singleOrNull()?.viewItemId?.takeIf { it > 0 }
                    }
                    offset += batch.size
                }
                return null
            }
            for (candidate in candidates.take(8)) {
                val resolved = try {
                    val explicit = candidate.viewItemId?.takeIf { it > 0 }
                    if (explicit != null) candidate to infoFor(candidate, explicit)
                    else {
                        // Consult the authenticated season first: a per-episode
                        // server may reject the current episode's View with 403.
                        val ownView = try { episodeViewFromSeason(candidate) }
                        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (error: ApiException) {
                            if (error.status == 401 || error.status == 403) throw error
                            null
                        }
                        if (ownView != null) {
                            candidate.copy(viewItemId = ownView) to infoFor(candidate, ownView)
                        } else {
                            val commonView = current.viewItemId ?: continue
                            val commonInfo = infoFor(candidate, commonView) ?: continue
                            val commonItem = commonInfo.optJSONObject("item") ?: continue
                            if (commonItem.exactPositiveInt("id") != candidate.id ||
                                commonItem.exactPositiveInt("view_item_id") != commonView ||
                                (!commonItem.isNull("library_view_id") && commonItem.exactPositiveInt("library_view_id") != libraryId)) continue
                            candidate.copy(viewItemId = commonView) to commonInfo
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: ApiException) {
                    if (error.status == 401 || error.status == 403) throw error
                    continue
                } catch (_: Exception) { continue }
                val (boundCandidate, response) = resolved
                val info = response ?: continue
                val item = info.optJSONObject("item") ?: continue
                if (item.exactPositiveInt("id") != boundCandidate.id ||
                    (!item.isNull("view_item_id") && item.exactPositiveInt("view_item_id") != boundCandidate.viewItemId) ||
                    (!item.isNull("library_view_id") && item.exactPositiveInt("library_view_id") != libraryId)) continue
                val matching = physicalParts(info).filter { it.metadataId == boundCandidate.id && it.partId != spec.partId &&
                    (verifiedVersionPartId == null || it.partId == verifiedVersionPartId) }
                    .sortedWith(compareBy<PhysicalPart> { it.partIndex ?: Int.MAX_VALUE }.thenBy { it.fileName }.thenBy { it.partId })
                // A merged catalogue may list just the representative. Bind any
                // other physical owner independently in both parts and versions,
                // keeping the representative as the anchor on the following EOF.
                val view = boundCandidate.viewItemId ?: continue
                val alternatives = if (verifiedVersionPartId != null || (matching.isNotEmpty() &&
                    (desiredHeight == null || matching.any { it.height == desiredHeight }))) emptyList()
                else rows(info, "parts").filter { row ->
                    val owner = row.exactPositiveInt("metadata_item_id") ?: return@filter false
                    owner != active.metadataId && episodeEntries.none { it.id == owner } &&
                        sameScope(row, view, checkIndex = false)
                }
                val needSizes = desiredHeight != null && matching.size > 1 &&
                    matching.none { it.height == desiredHeight } && matching.any { it.height == null }
                val pool = if (needSizes || alternatives.isNotEmpty()) versionRows(boundCandidate).orEmpty() else emptyList()
                val hints = pool.filter { it.isNull("metadata_item_id") || it.exactPositiveInt("metadata_item_id") == boundCandidate.id }
                    .mapNotNull { row -> row.sourceHeight()?.let { row.exactPositiveInt("part_id") to it } }.toMap()
                val alternateParts = alternatives.mapNotNull { row ->
                    val id = row.exactPositiveInt("id") ?: row.exactPositiveInt("part_id") ?: return@mapNotNull null
                    val owner = row.exactPositiveInt("metadata_item_id") ?: return@mapNotNull null
                    if (id == spec.partId || matching.any { it.partId == id } ||
                        (!row.isNull("id") && row.exactPositiveInt("id") != id) ||
                        (!row.isNull("part_id") && row.exactPositiveInt("part_id") != id)) return@mapNotNull null
                    val verified = pool.filter { it.exactPositiveInt("part_id") == id &&
                        it.exactPositiveInt("metadata_item_id") == owner }
                    if (verified.isEmpty()) return@mapNotNull null
                    val file = physicalParts(JSONObject().put("parts", JSONArray().put(row))).singleOrNull()
                        ?: return@mapNotNull null
                    file.copy(height = file.height ?: verified.firstNotNullOfOrNull { it.sourceHeight() })
                }
                fun height(part: PhysicalPart) = part.height ?: hints[part.partId] ?: versionHeight
                (matching + alternateParts).closest(::height)?.let { file ->
                    val label = height(file)?.let { mediaResolutionLabel(it.toString()) } ?: boundCandidate.resolutionLabel
                    return anchor to navigationItem(boundCandidate, file).copy(id = boundCandidate.id, resolutionLabel = label)
                }
            }
            return null
        }
        if (episodeOnly) {
            val verifiedEpisode = verifiedNextEpisode()
            return@withContext PlaybackNeighbors(nextEpisode = verifiedEpisode?.second, currentEpisode = verifiedEpisode?.first,
                verifiedEpisodeViews = verifiedEpisode != null, finalEpisode = finalEpisode)
        }
        if (index < 0) return@withContext PlaybackNeighbors(previousPart, nextPart)
        coroutineScope {
            val previous = async { previousPart ?: verified(entries.take(index).asReversed()) }
            val next = async { nextPart ?: verified(entries.drop(index + 1)) }
            // Reuse completed media-info reads from generic navigation instead of
            // racing a second HTTP request for the same candidate.
            val previousItem = previous.await()
            val nextItem = next.await()
            val verifiedEpisode = verifiedNextEpisode()
            PlaybackNeighbors(previousItem, nextItem, verifiedEpisode?.second, verifiedEpisode?.first,
                verifiedEpisodeViews = verifiedEpisode != null, finalEpisode = finalEpisode)
        }
        }.also { currentCoroutineContext().ensureActive(); authorization() }
    }

    /** Optional, read-only marker refresh for the actual selected physical file. */
    suspend fun playbackMarkers(spec: PlaybackSpec, durationMs: Long = spec.durationMs): List<PlaybackMarker> {
        val authorization = playbackTransportAuthorization(spec)
        return withContext(Dispatchers.Default) {
            currentCoroutineContext().ensureActive(); authorization()
            // A prior media-info lookup may have cached an empty marker list. A new
            // playback fetches the current markers; its result remains cached for
            // the related neighbor and completion lookups.
            val info = partMediaInfo(spec, fresh = true, validate = authorization)
            currentCoroutineContext().ensureActive(); authorization()
            // An omitted optional field is unknown; an explicit [] clears the old markers.
            val markers = if (info.isNull("markers")) JSONArray(spec.markers.map { it.asJson() }) else info.opt("markers")
            PlaybackMarker.parse(markers, durationMs)
        }
    }

    /** Optional codec evidence for the authorized selected part; missing data is unknown. */
    internal suspend fun playbackCodecInfo(spec: PlaybackSpec): PlaybackCodecInfo? {
        val authorization = playbackTransportAuthorization(spec)
        val source = spec.sourceItem ?: return null
        if (spec.partId <= 0 || spec.itemId <= 0 || spec.libraryId <= 0 ||
            token.isNullOrBlank() || spec.viewItemId?.let { it > 0 } != true || spec.isServerConversion ||
            !source.playable || source.id != spec.itemId || source.libraryId != spec.libraryId ||
            source.viewItemId != spec.viewItemId) return null
        val uri = runCatching { resolve(spec.url) }.getOrNull() ?: return null
        if (spec.cloudSource != null) requireCloudAuthorization(spec)
        else if (!sameOrigin(uri) || uri.encodedPath != "/stream/${spec.partId}" || uri.queryParameter("ticket").isNullOrBlank()) return null
        return withContext(Dispatchers.Default) {
            currentCoroutineContext().ensureActive(); authorization()
            val info = partMediaInfo(spec, fresh = true, validate = authorization)
            currentCoroutineContext().ensureActive(); authorization()
            parsePlaybackCodecInfo(info, spec).also { currentCoroutineContext().ensureActive(); authorization() }
        }
    }

    override suspend fun createTvPairingSession(): TvPairingSession = parseTvPairingSession(
        request("/auth/tv-login/pairing/sessions", JSONObject(), authenticated = false,
            responseLimit = 32_768, singleAttempt = true).objectValue(),
    )

    override suspend fun claimTvPairing(session: TvPairingSession, deviceName: String): TvPairingClaim {
        require(deviceName.isNotBlank() && deviceName.length <= 200 && deviceName.none { it.code < 32 || it.code == 127 }) {
            "기기 이름이 올바르지 않습니다."
        }
        return parseTvPairingClaim(request("/auth/tv-login/pairing/claim", session.claimBody(deviceName),
            authenticated = false, responseLimit = 32_768, singleAttempt = true).objectValue())
    }

    /** The phone's explicit approval mints a one-use ticket, then hands it to the owned TV nonce. */
    suspend fun approveTvPairing(nonce: String) {
        require(tvPairingCredential.matches(nonce)) { "TV 로그인 코드가 올바르지 않습니다." }
        val account = token?.takeIf { it.isNotBlank() } ?: throw ApiException("로그인이 필요합니다.", 401)
        fun stillOwned() {
            if (token != account) throw CancellationException("로그인 정보가 변경되었습니다.")
        }
        val response = request("/auth/tv-login/tickets", JSONObject(), responseLimit = 32_768,
            singleAttempt = true).objectValue()
        currentCoroutineContext().ensureActive(); stillOwned()
        val ticket = (response.opt("ticket") as? String)?.takeIf(tvPairingCredential::matches)
            ?: throw ApiException("서버의 TV 로그인 승인 정보가 올바르지 않습니다.")
        val seconds = (response.opt("expires_in") as? Number)?.let { value ->
            runCatching { java.math.BigDecimal(value.toString()).longValueExact() }.getOrNull()
        }?.takeIf { it in 1..MAX_TV_PAIRING_SECONDS.toLong() }
            ?: throw ApiException("서버의 TV 로그인 승인 시간이 올바르지 않습니다.")
        // The ticket is deliberately local to this operation, never UI state or saved preferences.
        val approved = kotlinx.coroutines.withTimeoutOrNull(seconds * 1_000L) {
            request("/auth/tv-login/pairing/pair/$nonce", JSONObject().put("ticket", ticket),
                responseLimit = 32_768, singleAttempt = true).objectValue()
        } ?: throw ApiException("TV 로그인 승인 시간이 초과되었습니다. 새 QR 코드로 다시 시도하세요.", 408)
        currentCoroutineContext().ensureActive(); stillOwned()
        if (approved.opt("status") != "approved") throw ApiException("TV 로그인 승인을 확인하지 못했습니다.")
    }

    suspend fun login(username: String, password: String, deviceName: String = "shyniflex Android"): LoginOutcome {
        require(deviceName.isNotBlank() && deviceName.length <= 200 && deviceName.none { it.code < 32 || it.code == 127 }) {
            "기기 이름이 올바르지 않습니다."
        }
        return loginResult(
        request("/auth/login", JSONObject().apply {
            put("username", username.trim()); put("password", password)
            put("app_name", "shyniflex"); put("device_name", deviceName)
        }, authenticated = false).objectValue(),
        )
    }

    suspend fun completeTotp(challenge: String, code: String): LoginOutcome = loginResult(
        request("/auth/login/totp", JSONObject().apply {
            put("challenge_token", challenge); put("code", code.trim()); put("trust_device", false)
        }, authenticated = false).objectValue(),
    )

    private fun loginResult(json: JSONObject): LoginOutcome {
        if (json.optBoolean("require_totp")) {
            val challenge = json.stringOrNull("challenge_token")
                ?: throw ApiException("서버의 2단계 인증 정보가 올바르지 않습니다.")
            return LoginOutcome.NeedsTotp(challenge)
        }
        val value = json.stringOrNull("token") ?: throw ApiException("로그인 토큰을 받지 못했습니다.")
        token = value
        val user = json.optJSONObject("user") ?: json
        return LoginOutcome.Success(value, user.stringOrNull("username") ?: user.stringOrNull("name") ?: "사용자")
    }

    suspend fun me(): String {
        val response = request("/auth/me").objectValue()
        val user = response.optJSONObject("user") ?: response
        return user.stringOrNull("username") ?: user.stringOrNull("name") ?: "사용자"
    }

    suspend fun logout() {
        try { request("/auth/logout", JSONObject()) } finally { token = null }
    }

    suspend fun continueWatching(recoverStartup: Boolean = false): List<MediaItem> = withContext(Dispatchers.Default) {
        val account = token
        val response = retryHomeStartup(recoverStartup) {
            request("/continue-watching?limit=30", expectContinueResponse = true,
                expectedToken = account, failFastAuthorization = recoverStartup)
        }
        parseContinueWatching(response, false)
    }

    private fun continueRows(value: Any): List<JSONObject> {
        val array = when (value) {
            is JSONArray -> value
            is JSONObject -> {
                var selected: JSONArray? = null
                for (key in listOf("items", "results")) {
                    if (!value.has(key)) continue
                    val candidate = value.opt(key) as? JSONArray ?: throw ContinueWatchingResponseException()
                    if (selected == null) selected = candidate
                }
                selected ?: throw ContinueWatchingResponseException()
            }
            else -> throw ContinueWatchingResponseException()
        }
        return List(array.length()) { index -> array.opt(index) as? JSONObject ?: throw ContinueWatchingResponseException() }
    }

    private fun parseContinueWatching(value: Any, privateCatalog: Boolean): List<MediaItem> = continueRows(value).mapNotNull { row ->
        val libraryId = row.intOrNull("library_view_id") ?: return@mapNotNull null
        if (row.stringOrNull("federated_id") != null || row.optBoolean("remote")) return@mapNotNull null
        val type = row.stringOrNull("item_type") ?: row.stringOrNull("type") ?: "movie"
        if (type !in setOf("movie", "episode")) return@mapNotNull null
        // Home rows can carry their own progress-row id; playback always addresses
        // metadata_item_id. Match the server's poster/show-title/subtitle contract.
        val id = row.intOrNull("metadata_item_id") ?: row.intOrNull("id") ?: return@mapNotNull null
        val item = parseMedia(JSONObject(row.toString()).put("id", id), libraryId, type)
        val poster = row.stringOrNull("poster_url")?.let { runCatching { absoluteUrl(it) }.getOrNull() }
        // Native continue can include ordinary Views too. Keep positive privacy
        // evidence so the caller can filter against its explicit View catalogs.
        item.copy(poster = poster ?: item.poster, isSpoiler = item.isSpoiler || privateCatalog)
    }

    suspend fun libraries(recoverStartup: Boolean = false): List<Library> = withContext(Dispatchers.Default) {
        val account = token
        val response = retryHomeStartup(recoverStartup) {
            request("/libraries", expectedToken = account, failFastAuthorization = recoverStartup)
        }
        parseLibraries(response, false)
    }

    private fun parseLibraries(value: Any, privateCatalog: Boolean): List<Library> = rows(value, "libraries", "views").mapNotNull { row ->
        val id = row.intOrNull("id") ?: row.intOrNull("library_view_id") ?: return@mapNotNull null
        // /libraries returns public Views even for administrators. Only movie/TV
        // browsing belongs in this first video player; book/music retain their own UIs.
        val type = when (row.optString("type", row.optString("content_type"))) {
            "movies" -> "movie"; "shows", "show" -> "tv"
            else -> row.optString("type", row.optString("content_type"))
        }
        if (type !in setOf("movie", "tv") || row.optBoolean("remote")) return@mapNotNull null
        Library(id, row.stringOrNull("name") ?: row.stringOrNull("title") ?: "라이브러리 $id", type,
            privateCatalog || row.booleanOrNull("spoiler_enabled") == true)
    }

    /** Publish shelves in picker order without waiting for every View. */
    suspend fun recentlyAdded(libraries: List<Library>,
        onArtworkReady: (suspend (RecentArtworkUpdate) -> Unit)? = null,
        recoverStartup: Boolean = false,
        onPartial: suspend (List<MediaItem>) -> Unit = {},
    ): List<MediaItem> {
        // Capture before the dispatcher hop, including a private grant's generation.
        val accountToken = token
        val privateIdentity = if (libraries.any { it.isSpoiler && it.id > 0 && it.type in setOf("movie", "tv") }) spoilerKey() else null
        val privateGrant = if (privateIdentity != null) spoilerGrant() else null
        suspend fun requireCurrent() {
            currentCoroutineContext().ensureActive()
            if (accountToken != token) throw ApiException("로그인 정보가 변경되었습니다. 목록을 다시 여세요.", 401)
            if (privateIdentity != null && (privateIdentity != spoilerKey() || privateGrant == null ||
                    !SpoilerAccessRegistry.isCurrent(privateIdentity, privateGrant))) {
                throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
            }
        }
        return withContext(Dispatchers.Default) {
            requireCurrent()
            val selected = libraries.filter { it.id > 0 && it.type in setOf("movie", "tv") }.distinctBy { it.id }
            // Match the catalog transport budget: a third slow catalog must not
            // queue ahead of the first View's progress and occupy its last slot.
            val stages = Semaphore(minOf(2, client.dispatcher.maxRequests, client.dispatcher.maxRequestsPerHost))
            val publication = Mutex()
            val completed = arrayOfNulls<List<MediaItem>>(selected.size)
            val visible = arrayOfNulls<List<MediaItem>>(selected.size)
            val failures = arrayOfNulls<Exception>(selected.size)
            val catalogReceived = BooleanArray(selected.size)
            fun snapshot(): RecentArtworkUpdate {
                val denied = selected.indices.filter { index ->
                    (failures[index] as? ApiException)?.status == 403
                }.map { selected[it].id }.toSet()
                val retainViews = selected.indices.filter { index ->
                    if (catalogReceived[index]) false
                    else failures[index]?.let { error ->
                        (error is ApiException && ((error.status == 0 && error.cause is IOException) ||
                            error.status in setOf(408, 425, 429) || error.status in 500..599)) || error is IOException
                    } ?: true
                }.map { selected[it].id }.toSet()
                val statuses = selected.indices.associate { index ->
                    selected[index].id to when {
                        catalogReceived[index] -> if (visible[index].isNullOrEmpty()) RecentLibraryStatus.EMPTY else RecentLibraryStatus.READY
                        failures[index] != null -> RecentLibraryStatus.ERROR
                        else -> RecentLibraryStatus.LOADING
                    }
                }
                val transient = selected.indices.filter { index ->
                    !catalogReceived[index] && failures[index]?.isTransientHomeFailure() == true
                }.map { selected[it].id }.toSet()
                return RecentArtworkUpdate(visible.filterNotNull().flatten(), retainViews, statuses, denied, transient)
            }
            // Expose every authorized shelf immediately, including ones queued
            // behind the two catalog slots. This performs no additional request.
            if (onArtworkReady != null) {
                requireCurrent()
                onArtworkReady(snapshot())
                requireCurrent()
            }
            val recent = coroutineScope {
                selected.mapIndexed { index, library -> async { try { stages.withPermit {
                    requireCurrent()
                    val tv = library.type == "tv"
                    val path = if (tv) "/libraries/${library.id}/shows?sort=latest_episode&sort_dir=desc"
                        else "/libraries/${library.id}/movies?sort=added&sort_dir=desc"
                    // Both routes return a full, already sorted array. Cap locally;
                    // neither an offset nor a server-side limit is part of their contract.
                    val startup = recoverStartup && !library.isSpoiler
                    val value = retryHomeStartup(startup, shelf = true) {
                        requireCurrent()
                        request(path, responseLimit = 16L * 1024 * 1024, spoiler = library.isSpoiler,
                            expectedToken = accountToken, failFastAuthorization = startup, startupRead = startup)
                    }
                    requireCurrent()
                    val rows = rowSequence(value, "items", "results")
                        .filter { !it.optBoolean("remote") && it.stringOrNull("federated_id") == null }
                        .take(RECENT_ITEMS_PER_LIBRARY)
                        .map { row ->
                            val timestampKeys = if (tv) listOf("latest_ep", "latest_episode_added_at", "added_at") else listOf("added_at")
                            val addedAt = timestampKeys.firstNotNullOfOrNull { key ->
                                row.stringOrNull(key)?.let { value ->
                                    runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()
                                }
                            }
                            parseMedia(row, library.id, if (tv) "show" else "movie").copy(isSpoiler = library.isSpoiler) to addedAt
                        }.toList().sortedByDescending { it.second ?: Long.MIN_VALUE }
                        .distinctBy { (item, _) -> item.id to item.type }.map { it.first }
                    if (onArtworkReady != null) publication.withLock {
                        requireCurrent()
                        // A catalog has no authoritative watch-history join. Publish
                        // artwork with unknown history; playback rechecks progress.
                        visible[index] = rows.map { item ->
                            if (item.playable) item.copy(watchState = null, watched = false, resumeMs = 0) else item
                        }
                        catalogReceived[index] = true
                        onArtworkReady(snapshot())
                        requireCurrent()
                    }
                    // This is still one progress request per playable View, not a
                    // second final pass. Holding the stage permit keeps it ahead
                    // of a backlog of later catalogs on the shared catalog lane.
                    val enriched = withProgress(rows, expectedToken = accountToken, startupRead = startup)
                    requireCurrent()
                    publication.withLock {
                        requireCurrent()
                        completed[index] = enriched
                        if (onArtworkReady != null) {
                            visible[index] = enriched
                            onArtworkReady(snapshot())
                            requireCurrent()
                        }
                        onPartial(completed.filterNotNull().flatten())
                        requireCurrent()
                    }
                    enriched
                } } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    // An expired account cancels every shelf. In streaming Home,
                    // a denied View only removes that View; requireCurrent below
                    // still propagates an expired/replaced private grant globally.
                    if (onArtworkReady == null || (error is ApiException && error.status == 401)) throw error
                    publication.withLock {
                        requireCurrent()
                        failures[index] = error
                        if (error is ApiException && error.status == 403) {
                            visible[index] = null
                            completed[index] = null
                            catalogReceived[index] = false
                        }
                        onArtworkReady(snapshot())
                        requireCurrent()
                    }
                    emptyList()
                } } }.awaitAll().flatten()
            }
            requireCurrent()
            if (failures.any { (it as? ApiException)?.status == 403 }) throw RecentLibrariesIncompleteException()
            failures.firstOrNull { it != null }?.let { throw it }
            recent
        }
    }

    /** Fan out only to known authorized Views; no global endpoint or fake search offset. */
    suspend fun searchLibraries(libraries: List<Library>, query: String): LibrarySearchResult = withContext(Dispatchers.Default) {
        val normalizedQuery = query.trim()
        if (normalizedQuery.isEmpty()) return@withContext LibrarySearchResult(emptyList())
        val accountToken = token
        val grantRevision = SpoilerAccessRegistry.changes.value
        fun privateAccessUnchanged() = spoilerUnlocked && SpoilerAccessRegistry.changes.value == grantRevision
        fun checkAccount() {
            if (token != accountToken) throw CancellationException("검색 요청이 종료되었습니다.")
        }
        data class Identity(val libraryId: Int, val type: String, val id: Int, val viewItemId: Int?)
        fun preferPrivate(items: List<MediaItem>): List<MediaItem> {
            val selected = linkedMapOf<Identity, MediaItem>()
            for (item in items) {
                val identity = Identity(item.libraryId, item.type, item.id, item.viewItemId)
                val previous = selected[identity]
                if (previous == null || (item.isSpoiler && !previous.isSpoiler)) selected[identity] = item
            }
            return selected.values.toList()
        }
        // A private View cannot become a public shadow simply because its grant expired.
        val privateIds = libraries.filter { it.id > 0 && it.isSpoiler }.mapTo(HashSet()) { it.id }
        val scopes = libraries.filter { it.id > 0 && it.type in setOf("movie", "tv") &&
            (it.isSpoiler || it.id !in privateIds) && (!it.isSpoiler || privateAccessUnchanged()) }
            .distinctBy { it.id }
        val slots = Semaphore(3)
        val outcomes = coroutineScope {
            scopes.map { library -> async {
                slots.withPermit {
                    try {
                        checkAccount()
                        currentCoroutineContext().ensureActive()
                        if (library.isSpoiler && !privateAccessUnchanged()) throw ApiException("스포일러 표시가 잠겼습니다.", 403)
                        val catalog = browseCatalog(library, LibraryContentType.defaultFor(library), LibrarySort.TITLE_ASC, normalizedQuery)
                        checkAccount()
                        currentCoroutineContext().ensureActive()
                        val visible = preferPrivate(catalog).take(200).filter { !it.isSpoiler || privateAccessUnchanged() }
                        val results = withProgress(visible)
                        checkAccount()
                        if (library.isSpoiler && !privateAccessUnchanged()) LibrarySearchResult(emptyList())
                        else LibrarySearchResult(results)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        checkAccount()
                        if (error is ApiException && error.status == 401) throw error
                        LibrarySearchResult(emptyList(), failedLibraryCount = 1)
                    }
                }
            } }.awaitAll()
        }
        checkAccount()
        currentCoroutineContext().ensureActive()
        LibrarySearchResult(preferPrivate(outcomes.flatMap { it.items }).filter { !it.isSpoiler || privateAccessUnchanged() },
            outcomes.sumOf { it.failedLibraryCount })
    }

    /**
     * Prefer the server's single, ranked cross-View search.  Every returned row
     * is still checked against the caller's authorized Views before it reaches
     * the screen.  Old servers that lack this endpoint keep the scoped path.
     */
    suspend fun searchLibrariesUnified(
        libraries: List<Library>, query: String,
        onCatalogReady: suspend (List<MediaItem>) -> Unit = {},
    ): LibrarySearchResult = withContext(Dispatchers.Default) {
        val normalizedQuery = query.trim()
        if (normalizedQuery.isEmpty()) return@withContext LibrarySearchResult(emptyList())
        val account = token
        val grantRevision = SpoilerAccessRegistry.changes.value
        fun privateAccessUnchanged() = spoilerUnlocked && SpoilerAccessRegistry.changes.value == grantRevision
        fun requireCurrent() {
            if (token != account) throw CancellationException("검색 요청이 종료되었습니다.")
        }
        val privateIds = libraries.filter { it.id > 0 && it.isSpoiler }.mapTo(HashSet()) { it.id }
        val scopes = libraries.filter { it.id > 0 && it.type in setOf("movie", "tv") &&
            (it.isSpoiler || it.id !in privateIds) && (!it.isSpoiler || privateAccessUnchanged()) }
            .distinctBy { it.id }.associateBy { it.id }
        if (scopes.isEmpty()) return@withContext LibrarySearchResult(emptyList())
        val response = try {
            request("/search?q=${encode(normalizedQuery)}&limit=200&types=movie%2Ctv",
                responseLimit = 16L * 1024 * 1024, spoiler = scopes.values.any { it.isSpoiler })
        } catch (error: ApiException) {
            if (error.status !in setOf(404, 405, 501)) throw error
            requireCurrent()
            currentCoroutineContext().ensureActive()
            return@withContext searchLibraries(libraries, normalizedQuery)
        }
        requireCurrent()
        currentCoroutineContext().ensureActive()
        val array = when (response) {
            is JSONArray -> response
            is JSONObject -> response.optJSONArray("items") ?: response.optJSONArray("results")
                ?: throw ApiException("검색 응답 형식이 올바르지 않습니다.")
            else -> throw ApiException("검색 응답 형식이 올바르지 않습니다.")
        }
        data class Identity(val libraryId: Int, val type: String, val id: Int, val viewItemId: Int?)
        val selected = linkedMapOf<Identity, Pair<JSONObject, MediaItem>>()
        for (index in 0 until minOf(array.length(), 200)) {
            val row = array.optJSONObject(index) ?: throw ApiException("검색 응답 형식이 올바르지 않습니다.")
            if (row.optBoolean("remote") || row.stringOrNull("federated_id") != null) continue
            val libraryId = row.exactPositiveInt("library_view_id") ?: continue
            if (!row.isNull("library_id") && row.exactPositiveInt("library_id") != libraryId) continue
            val library = scopes[libraryId] ?: continue
            val type = when (row.exactPositiveInt("metadata_type")) { 1 -> "movie"; 2 -> "show"; else -> continue }
            if ((type == "movie" && library.type != "movie") || (type == "show" && library.type != "tv")) continue
            if (row.exactPositiveInt("id") == null || row.stringOrNull("title").isNullOrBlank()) continue
            val item = parseMedia(row, libraryId, type).let { it.copy(isSpoiler = it.isSpoiler || library.isSpoiler) }
            val key = Identity(libraryId, type, item.id, item.viewItemId)
            val previous = selected[key]
            if (previous == null || (item.isSpoiler && !previous.second.isSpoiler)) selected[key] = row to item
        }
        requireCurrent()
        currentCoroutineContext().ensureActive()
        val visiblePairs = selected.values.filter { !it.second.isSpoiler || privateAccessUnchanged() }
        val itemByRow = java.util.IdentityHashMap<JSONObject, MediaItem>()
        visiblePairs.forEach { (row, item) -> itemByRow[row] = item }
        val visible = rankSearchRows(visiblePairs.map { it.first }, normalizedQuery).mapNotNull { itemByRow[it] }
        requireCurrent()
        currentCoroutineContext().ensureActive()
        onCatalogReady(visible.filter { !it.isSpoiler || privateAccessUnchanged() }.map {
            if (it.playable) it.copy(watched = false, resumeMs = 0, watchState = null) else it
        })
        requireCurrent()
        currentCoroutineContext().ensureActive()
        val enriched = withProgress(visible.filter { !it.isSpoiler || privateAccessUnchanged() })
        requireCurrent()
        currentCoroutineContext().ensureActive()
        LibrarySearchResult(enriched.filter { !it.isSpoiler || privateAccessUnchanged() })
    }

    /** Reuse the full catalog already loaded by browsing; never scan media files for an index. */
    suspend fun libraryTitleIndex(library: Library,
        contentType: LibraryContentType = LibraryContentType.defaultFor(library),
        refresh: Boolean = false): List<LibraryTitleIndexEntry> =
        withTitleIndexCatalog(library, contentType, refresh) { catalog, validate ->
            val entries = libraryTitleIndexEntries(catalog)
            validate()
            entries
        }

    /** Resolve the key again against this snapshot rather than trusting a stale dialog offset. */
    suspend fun indexedItems(library: Library, key: String,
        contentType: LibraryContentType = LibraryContentType.defaultFor(library),
        onCatalogReady: (suspend (IndexedLibraryPage) -> Unit)? = null): IndexedLibraryPage =
        withTitleIndexCatalog(library, contentType) { catalog, validate ->
            val offset = libraryTitleIndexEntries(catalog).firstOrNull { it.key == key }?.offset
                ?: throw ApiException("선택한 글자로 시작하는 작품이 없습니다. 인덱스를 다시 열어 주세요.")
            val visible = catalog.subList(offset, minOf(offset + PAGE_SIZE, catalog.size)).toList()
            val page = MediaPage(visible, catalog.size)
            if (onCatalogReady != null) {
                onCatalogReady(IndexedLibraryPage(offset, page.copy(items = visible.map {
                    if (it.playable) it.copy(watched = false, resumeMs = 0, watchState = null) else it
                })))
                validate()
            }
            val enriched = withProgress(visible)
            validate()
            IndexedLibraryPage(offset, page.copy(items = enriched))
        }

    private suspend fun <T> withTitleIndexCatalog(library: Library, contentType: LibraryContentType, refresh: Boolean = false,
        action: suspend (List<MediaItem>, suspend () -> Unit) -> T): T =
        withLibraryCatalog(library, contentType, LibrarySort.TITLE_ASC, "", refresh, action)

    /** Refresh the already visible range atomically, without briefly shrinking it to one page. */
    suspend fun refreshedItemsWindow(library: Library, offset: Int, loadedCount: Int,
        query: String = "", sort: LibrarySort = LibrarySort.TITLE_ASC,
        contentType: LibraryContentType = LibraryContentType.defaultFor(library)): IndexedLibraryPage =
        withLibraryCatalog(library, contentType, sort, query, refresh = true) { catalog, validate ->
            val start = offset.coerceIn(0, catalog.size)
            val count = loadedCount.takeIf { it > 0 } ?: PAGE_SIZE
            val visible = catalog.subList(start, start + minOf(count, catalog.size - start)).toList()
            val enriched = withProgress(visible)
            validate()
            IndexedLibraryPage(start, MediaPage(enriched, catalog.size))
        }

    private suspend fun <T> withLibraryCatalog(library: Library, contentType: LibraryContentType,
        sort: LibrarySort, query: String, refresh: Boolean,
        action: suspend (List<MediaItem>, suspend () -> Unit) -> T): T = withContext(Dispatchers.Default) {
        if (contentType !in LibraryContentType.availableFor(library)) throw ApiException("이 라이브러리에서 지원하지 않는 표시 종류입니다.")
        val generation = browseCacheGeneration.get()
        val account = token
        val identity = spoilerKey()
        val grant = spoilerGrant()
        var privateContent = library.isSpoiler
        suspend fun validate() {
            currentCoroutineContext().ensureActive()
            if (account != token || generation != browseCacheGeneration.get()) throw CancellationException("목록 요청이 종료되었습니다.")
            if (privateContent && (grant == null || !spoilerUnlocked ||
                    !SpoilerAccessRegistry.isCurrent(identity, grant))) {
                throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
            }
        }
        validate()
        val normalizedQuery = query.trim()
        val selectedSort = sort.forContentType(contentType)
        val key = "${library.id}:${library.type}:${library.isSpoiler}:$normalizedQuery:$selectedSort:$contentType:${LibraryWatchFilter.ALL}"
        val page = browseCache[key]?.takeUnless { refresh } ?: run {
            val catalog = browseCatalog(library, contentType, selectedSort, normalizedQuery)
            privateContent = privateContent || catalog.any { it.isSpoiler }
            validate()
            cacheBrowsePage(key, generation, CachedItems(System.currentTimeMillis(), catalog, catalog.size))
        }
        privateContent = privateContent || page.items.any { it.isSpoiler }
        validate()
        action(page.items, ::validate)
    }

    /** Movies/shows are full arrays in beta4; paginate them locally, never fake API offsets. */
    suspend fun items(library: Library, offset: Int = 0, query: String = "", sort: LibrarySort? = null,
        genre: String? = null, year: Int? = null,
        contentType: LibraryContentType = LibraryContentType.defaultFor(library),
        watchFilter: LibraryWatchFilter = LibraryWatchFilter.ALL, decade: Int? = null,
        onCatalogReady: (suspend (MediaPage) -> Unit)? = null): MediaPage = withContext(Dispatchers.Default) {
        val generation = browseCacheGeneration.get()
        val account = token
        val normalizedQuery = query.trim()
        if (library.isSpoiler && !spoilerUnlocked) throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
        val privateKey = spoilerKey()
        val privateGrant = spoilerGrant()
        suspend fun requireCurrent(privateContent: Boolean = library.isSpoiler) {
            currentCoroutineContext().ensureActive()
            if (generation != browseCacheGeneration.get() || account != token) throw CancellationException("목록 요청이 종료되었습니다.")
            if (privateContent) {
                if (!spoilerUnlocked) throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
                if (privateGrant == null || !SpoilerAccessRegistry.isCurrent(privateKey, privateGrant)) {
                    throw CancellationException("목록 요청이 종료되었습니다.")
                }
            }
        }
        requireCurrent()
        if (contentType !in LibraryContentType.availableFor(library)) throw ApiException("이 라이브러리에서 지원하지 않는 표시 종류입니다.")
        val selectedSort = (sort ?: LibrarySort.defaultFor(contentType)).forContentType(contentType)
        val key = "${library.id}:${library.type}:${library.isSpoiler}:$normalizedQuery:$selectedSort:$contentType:$watchFilter"
        // Keep page offsets in the same catalog snapshot until an explicit first-page refresh.
        val cached = browseCache[key]?.takeIf { offset > 0 }
        val page = cached ?: run {
            val parsed = browseCatalog(library, contentType, selectedSort, normalizedQuery)
            val watched = if (watchFilter == LibraryWatchFilter.ALL) parsed else {
                if (contentType in setOf(LibraryContentType.MOVIES, LibraryContentType.EPISODES)) withProgress(parsed)
                else {
                    // Library-wide episodes are an existing authorized View route.
                    // One full set avoids a request for every show or season.
                    val episodes = withProgress(browseCatalog(library, LibraryContentType.EPISODES, LibrarySort.TITLE_ASC, "", inheritFacets = false))
                    val byView = episodes.filter { it.viewItemId != null }.groupBy { it.viewItemId }
                    val byShow = episodes.filter { it.showId != null }.groupBy { it.showId }
                    parsed.map { item ->
                        val related = if (item.viewItemId != null) byView[item.viewItemId].orEmpty()
                            else byShow[if (contentType == LibraryContentType.SEASONS) item.showId else item.id].orEmpty()
                        aggregateWatchState(item, if (contentType == LibraryContentType.SEASONS) related.filter {
                            item.seasonNumber != null && it.seasonNumber == item.seasonNumber
                        } else related)
                    }
                }
            }
            if (library.isSpoiler && !spoilerUnlocked) throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
            currentCoroutineContext().ensureActive()
            cacheBrowsePage(key, generation, CachedItems(System.currentTimeMillis(), watched, watched.size))
        }
        val filtered = filteredCatalog(page.items, genre, year, watchFilter, decade)
        val start = offset.coerceIn(0, filtered.items.size)
        val visible = filtered.items.subList(start, minOf(start + PAGE_SIZE, filtered.items.size)).toList()
        val privateContent = library.isSpoiler || visible.any { it.isSpoiler }
        requireCurrent(privateContent)
        if (watchFilter == LibraryWatchFilter.ALL && onCatalogReady != null) {
            // Artwork can start before the optional history read. Unknown history
            // must not temporarily become an unwatched/completed assertion.
            val artworkPage = filtered.copy(items = visible.map { item ->
                if (item.playable) item.copy(watchState = null, watched = false, resumeMs = 0) else item
            })
            onCatalogReady(artworkPage)
            requireCurrent(privateContent)
        }
        val enriched = if (watchFilter == LibraryWatchFilter.ALL) withProgress(visible) else visible
        requireCurrent(privateContent)
        filtered.copy(items = enriched)
    }

    private suspend fun browseCatalog(library: Library, contentType: LibraryContentType, sort: LibrarySort,
        query: String, inheritFacets: Boolean = true): List<MediaItem> {
        val nested = contentType in setOf(LibraryContentType.SEASONS, LibraryContentType.EPISODES)
        val path = if (query.isNotEmpty() && !nested)
            "/libraries/${library.id}/search?q=${encode(query)}&limit=200&metadata_type=${if (contentType == LibraryContentType.SHOWS) "2" else "1"}"
        else "/libraries/${library.id}/${contentType.route}?${sort.query(library, contentType)}"
        val value = request(path, spoiler = library.isSpoiler, responseLimit = 16L * 1024 * 1024)
        val catalogRows = if (query.isNotEmpty() && !nested) {
            val array = when (value) {
                is JSONArray -> value
                is JSONObject -> value.optJSONArray("items") ?: value.optJSONArray("results")
                    ?: throw ApiException("검색 응답 형식이 올바르지 않습니다.")
                else -> throw ApiException("검색 응답 형식이 올바르지 않습니다.")
            }
            (0 until array.length()).map { array.optJSONObject(it) ?: throw ApiException("검색 응답 형식이 올바르지 않습니다.") }
        } else rows(value, "items", "results")
        val parsed = if (query.isNotEmpty() && !nested) {
            data class SearchIdentity(val type: String, val id: Int, val viewItemId: Int?)
            val selected = linkedMapOf<SearchIdentity, Pair<JSONObject, MediaItem>>()
            for (row in catalogRows) {
                if (row.optBoolean("remote") || row.stringOrNull("federated_id") != null ||
                    row.exactPositiveInt("id") == null || row.stringOrNull("title").isNullOrBlank()) continue
                if (!row.isNull("library_view_id") && row.exactPositiveInt("library_view_id") != library.id) continue
                if (!row.isNull("library_id") && row.exactPositiveInt("library_id") != library.id) continue
                val item = parseMedia(row, library.id, contentType.itemType)
                    .let { it.copy(isSpoiler = it.isSpoiler || library.isSpoiler) }
                if (item.type != contentType.itemType) continue
                val key = SearchIdentity(item.type, item.id, item.viewItemId)
                val previous = selected[key]
                if (previous == null || (item.isSpoiler && !previous.second.isSpoiler)) selected[key] = row to item
            }
            val visible = selected.values.filter { !it.second.isSpoiler || spoilerUnlocked }
            val itemByRow = java.util.IdentityHashMap<JSONObject, MediaItem>()
            visible.forEach { (row, item) -> itemByRow[row] = item }
            rankSearchRows(visible.map { it.first }, query).mapNotNull { itemByRow[it] }
        } else catalogRows
            .filter { !it.optBoolean("remote") && it.stringOrNull("federated_id") == null }
            .map { row -> parseMedia(row, library.id, contentType.itemType).let { it.copy(isSpoiler = it.isSpoiler || library.isSpoiler) } }
        val enriched = if (nested && inheritFacets && parsed.isNotEmpty()) {
            val shows = browseCatalog(library, LibraryContentType.SHOWS, LibrarySort.TITLE_ASC, "")
            val byView = shows.filter { it.viewItemId != null }.associateBy { it.viewItemId }
            val byId = shows.associateBy { it.id }
            parsed.map { item ->
                val show = if (item.viewItemId != null) byView[item.viewItemId] else byId[item.showId]
                item.copy(year = item.year ?: show?.year, genres = item.genres.ifEmpty { show?.genres.orEmpty() })
            }
        } else parsed
        val matching = if (query.isNotEmpty() && nested) enriched.filter {
            it.title.contains(query, ignoreCase = true) || it.showTitle?.contains(query, ignoreCase = true) == true
        } else enriched
        // Search exposes only the server's available <=200 results; no guessed total.
        return sortedCatalog(matching, sort, contentType, query.isNotEmpty())
    }

    /** Resolve a missing show ID only when this account's View identifies exactly one show. */
    suspend fun episodeSeries(episode: MediaItem): MediaItem? {
        if (episode.type != "episode" || episode.id <= 0 || episode.libraryId <= 0 ||
            episode.viewItemId?.let { it > 0 } != true) return null
        val accountToken = token
        val identity = if (episode.isSpoiler) spoilerKey() else null
        val grant = if (episode.isSpoiler) spoilerGrant() else null
        suspend fun requireCurrent() {
            currentCoroutineContext().ensureActive()
            if (token != accountToken) throw ApiException("로그인 정보가 변경되었습니다.", 401)
            if (episode.isSpoiler && (identity == null || identity != spoilerKey() || grant == null ||
                    !SpoilerAccessRegistry.isCurrent(identity, grant))) throw ApiException("스포일러 표시가 잠겼습니다.", 403)
        }
        return withContext(Dispatchers.Default) {
            requireCurrent()
            val value = request("/libraries/${episode.libraryId}/shows?sort=title",
                responseLimit = 16L * 1024 * 1024, spoiler = episode.isSpoiler,
                expectedToken = accountToken, spoilerToken = grant?.token)
            requireCurrent()
            val catalogue = rows(value, "items", "results").take(10_000)
            val candidates = catalogue.asSequence()
                .filter { row ->
                    val id = row.exactPositiveInt("id") ?: row.exactPositiveInt("metadata_item_id")
                    !row.optBoolean("remote") && row.stringOrNull("federated_id") == null && id != null &&
                        (row.isNull("id") || row.exactPositiveInt("id") == id) &&
                        (row.isNull("metadata_item_id") || row.exactPositiveInt("metadata_item_id") == id) &&
                        (row.isNull("library_view_id") || row.exactPositiveInt("library_view_id") == episode.libraryId) &&
                        row.exactPositiveInt("view_item_id") == episode.viewItemId &&
                        (episode.isSpoiler || !row.optBoolean("spoiler_enabled"))
                }
                .map { parseMedia(it, episode.libraryId, "show") }
                .filter { it.type in setOf("show", "tv") && it.id > 0 && it.viewItemId == episode.viewItemId }
                .distinctBy { it.id }.map { it.copy(isSpoiler = episode.isSpoiler) }.toList()
            requireCurrent()
            if (candidates.isNotEmpty()) return@withContext candidates.singleOrNull()
            // Show and episode View IDs may be distinct. The playback-bound
            // episode media-info must explicitly identify the same episode,
            // library and View before its show_id can be used for recovery.
            val info = try {
                request("/libraries/${episode.libraryId}/media_info/item/${episode.id}?library_view_id=${episode.libraryId}&view_item_id=${episode.viewItemId}",
                    responseLimit = 2L * 1024 * 1024, spoiler = episode.isSpoiler,
                    expectedToken = accountToken, spoilerToken = grant?.token).objectValue()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: ApiException) { if (error.status == 401 || error.status == 403) throw error else return@withContext null }
            requireCurrent()
            val row = info.optJSONObject("item") ?: return@withContext null
            val rowId = row.exactPositiveInt("id") ?: row.exactPositiveInt("metadata_item_id") ?: return@withContext null
            if (rowId != episode.id || (!row.isNull("id") && row.exactPositiveInt("id") != episode.id) ||
                (!row.isNull("metadata_item_id") && row.exactPositiveInt("metadata_item_id") != episode.id) ||
                row.exactPositiveInt("library_view_id") != episode.libraryId ||
                row.exactPositiveInt("view_item_id") != episode.viewItemId ||
                (!episode.isSpoiler && row.optBoolean("spoiler_enabled"))) return@withContext null
            val showId = row.exactPositiveInt("show_id") ?: return@withContext null
            val shows = catalogue.asSequence().filter { !it.optBoolean("remote") && it.stringOrNull("federated_id") == null &&
                (it.exactPositiveInt("id") ?: it.exactPositiveInt("metadata_item_id")) == showId &&
                (it.isNull("id") || it.exactPositiveInt("id") == showId) &&
                (it.isNull("metadata_item_id") || it.exactPositiveInt("metadata_item_id") == showId) &&
                (episode.isSpoiler || !it.optBoolean("spoiler_enabled")) &&
                (it.isNull("library_view_id") || it.exactPositiveInt("library_view_id") == episode.libraryId) }
                .map { parseMedia(it, episode.libraryId, "show") }
                .filter { it.type in setOf("show", "tv") && it.id == showId }
                .map { it.copy(isSpoiler = episode.isSpoiler) }.toList()
            requireCurrent()
            shows.singleOrNull()
        }
    }

    /** The web detail requests full metadata so its local cast identities are present.
     * Older servers may reject the optional fields parameter; retry only those
     * validation errors with the previous request while retaining the same View
     * and spoiler authorization. Never retry authentication/permission errors. */
    private suspend fun detailWithCredits(path: String, spoiler: Boolean, responseLimit: Long? = null,
        expectedToken: String? = null, spoilerToken: String? = null): JSONObject = try {
        request("$path?fields=full", responseLimit = responseLimit, spoiler = spoiler,
            expectedToken = expectedToken, spoilerToken = spoilerToken).objectValue()
    } catch (error: ApiException) {
        if (error.isEpisodeIdentityFailure() || (error.status != 400 && error.status != 422)) throw error
        request(path, responseLimit = responseLimit, spoiler = spoiler,
            expectedToken = expectedToken, spoilerToken = spoilerToken).objectValue()
    }

    /** Do not overwrite explicit child scope conflicts with the requested parent. */
    private fun detailChildInScope(row: JSONObject, libraryId: Int, showId: Int, privateCatalog: Boolean,
        verifiedRepresentative: Int? = null): Boolean {
        // A group may legitimately expose distinct id and metadata_item_id values.
        // Check each supplied value without treating the pair as alias proof.
        val id = row.exactPositiveInt("id")
        val metadataId = row.exactPositiveInt("metadata_item_id")
        if (id == null && metadataId == null) return false
        if ((!row.isNull("id") && id == null) ||
            (!row.isNull("metadata_item_id") && metadataId == null) ||
            (!row.isNull("view_item_id") && row.exactPositiveInt("view_item_id") == null)) return false
        return !row.optBoolean("remote") && row.stringOrNull("federated_id") == null &&
            (row.isNull("library_view_id") || row.exactPositiveInt("library_view_id") == libraryId) &&
            (row.isNull("show_id") || row.exactPositiveInt("show_id") == showId ||
                (verifiedRepresentative != null && row.exactPositiveInt("show_id") == verifiedRepresentative)) &&
            (row.isNull("spoiler_enabled") || row.booleanOrNull("spoiler_enabled")?.let { !it || privateCatalog } == true)
    }

    suspend fun details(item: MediaItem, preserveVerifiedShowIdentity: Boolean = false,
        completionShowScope: CompletionShowScope? = null): MediaDetails = withContext(Dispatchers.Default) { when (item.type) {
        "movie" -> {
            val response = detailWithCredits("/libraries/${item.libraryId}/movies/${item.id}", spoiler = item.isSpoiler)
            MediaDetails(withProgress(parseMedia(response, item.libraryId, "movie", item)),
                castMembers = parseCastMembers(response))
        }
        "episode" -> {
            var cast = emptyList<CastMember>()
            val enriched = enrichEpisode(item) { cast = parseCastMembers(it) }
            MediaDetails(withProgress(enriched), castMembers = cast)
        }
        "show", "tv" -> {
            // Some servers also resolve a resume episode inside the show header.
            // An unidentifiable episode must not prevent opening the separately
            // authorized season list. Keep the original card's numeric identity.
            var cast = emptyList<CastMember>()
            val completionAccount = token
            val completionPrivateIdentity = if (preserveVerifiedShowIdentity && item.isSpoiler) spoilerKey() else null
            val completionGrant = if (completionPrivateIdentity != null) spoilerGrant() else null
            fun requireCompletionScope() {
                if (!preserveVerifiedShowIdentity) return
                if (completionAccount.isNullOrBlank() || token != completionAccount)
                    throw ApiException("로그인 정보가 변경되었습니다. 다시 여세요.", 401)
                if (item.isSpoiler && (completionPrivateIdentity == null || completionPrivateIdentity != spoilerKey() || completionGrant == null ||
                        !SpoilerAccessRegistry.isCurrent(completionPrivateIdentity, completionGrant)))
                    throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
            }
            suspend fun verifiedShowAlias(response: JSONObject, returned: MediaItem): Boolean {
                if (!preserveVerifiedShowIdentity || item.id <= 0 || returned.id <= 0 || returned.id == item.id ||
                    returned.type !in setOf("show", "tv") || returned.libraryId != item.libraryId ||
                    response.exactPositiveInt("library_view_id") != item.libraryId ||
                    response.optBoolean("remote") || response.stringOrNull("federated_id") != null ||
                    (!response.isNull("spoiler_enabled") && response.booleanOrNull("spoiler_enabled")?.let { it && !item.isSpoiler } != false)) return false
                val view = response.exactPositiveInt("view_item_id") ?: return false
                val returnedId = response.exactPositiveInt("id") ?: response.exactPositiveInt("metadata_item_id") ?: return false
                if (returnedId != returned.id || (!response.isNull("id") && response.exactPositiveInt("id") != returnedId) ||
                    (!response.isNull("metadata_item_id") && response.exactPositiveInt("metadata_item_id") != returnedId)) return false
                val members = response.optJSONArray("show_ids")?.takeIf { it.length() in 2..256 } ?: return false
                val ids = (0 until members.length()).map { index ->
                    JSONObject().put("id", members.opt(index)).exactPositiveInt("id") ?: return false
                }
                if (ids.toSet().size != ids.size || item.id !in ids || returned.id !in ids) return false
                requireCompletionScope()
                val catalogue = try {
                    rows(request("/libraries/${item.libraryId}/shows?sort=title", responseLimit = 16L * 1024 * 1024,
                        spoiler = item.isSpoiler, expectedToken = completionAccount, singleAttempt = true,
                        spoilerToken = completionGrant?.token, failFastAuthorization = true), "items", "shows", "results")
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: ApiException) {
                    if (error.status == 401 || error.status == 403) throw error
                    return false
                }
                currentCoroutineContext().ensureActive(); requireCompletionScope()
                val matching = catalogue.filter { row ->
                    row.exactPositiveInt("id") == returned.id || row.exactPositiveInt("metadata_item_id") == returned.id
                }.singleOrNull() ?: return false
                return !matching.optBoolean("remote") && matching.stringOrNull("federated_id") == null &&
                    (matching.isNull("id") || matching.exactPositiveInt("id") == returned.id) &&
                    (matching.isNull("metadata_item_id") || matching.exactPositiveInt("metadata_item_id") == returned.id) &&
                    matching.exactPositiveInt("library_view_id") == item.libraryId &&
                    matching.exactPositiveInt("view_item_id") == view &&
                    (matching.isNull("spoiler_enabled") || matching.booleanOrNull("spoiler_enabled")?.let { !it || item.isSpoiler } == true) &&
                    parseMedia(matching, item.libraryId, "show").type in setOf("show", "tv")
            }
            var verifiedCompletionScope: CompletionShowScope? = null
            val fresh = try {
                requireCompletionScope()
                val response = detailWithCredits("/libraries/${item.libraryId}/shows/${item.id}", spoiler = item.isSpoiler,
                    expectedToken = completionAccount.takeIf { preserveVerifiedShowIdentity },
                    spoilerToken = completionGrant?.token)
                currentCoroutineContext().ensureActive(); requireCompletionScope()
                cast = parseCastMembers(response)
                val parsed = parseMedia(response, item.libraryId, "show", item)
                if (preserveVerifiedShowIdentity && parsed.id == item.id &&
                    ((!response.isNull("id") && response.exactPositiveInt("id") != item.id) ||
                        (!response.isNull("metadata_item_id") && response.exactPositiveInt("metadata_item_id") != item.id) ||
                        (!response.isNull("library_view_id") && response.exactPositiveInt("library_view_id") != item.libraryId) ||
                        response.optBoolean("remote") || response.stringOrNull("federated_id") != null ||
                        (!response.isNull("spoiler_enabled") && response.booleanOrNull("spoiler_enabled")?.let { !it || item.isSpoiler } != true) ||
                        parsed.type !in setOf("show", "tv")))
                    throw ApiException("시리즈 정보가 라이브러리 범위와 일치하지 않습니다.")
                if (verifiedShowAlias(response, parsed)) {
                    verifiedCompletionScope = CompletionShowScope(completionScopeOwner, item.libraryId, item.id,
                        parsed.id, item.isSpoiler, ::requireCompletionScope)
                    parsed.copy(id = item.id)
                } else parsed
            } catch (error: ApiException) {
                if (!error.isEpisodeIdentityFailure()) throw error
                item
            }
            requireCompletionScope()
            // Even when no alias is involved, retain the exact account/grant
            // snapshot across the later season request. The same-ID scope does
            // not authorize any additional show identity.
            if (preserveVerifiedShowIdentity && verifiedCompletionScope == null &&
                item.libraryId > 0 && item.id > 0 && fresh.id == item.id) {
                verifiedCompletionScope = CompletionShowScope(completionScopeOwner, item.libraryId, item.id,
                    item.id, item.isSpoiler, ::requireCompletionScope)
            }
            val seasonResponse = request("/libraries/${item.libraryId}/shows/${item.id}/seasons?platform=mobile", spoiler = item.isSpoiler,
                expectedToken = completionAccount.takeIf { preserveVerifiedShowIdentity }, spoilerToken = completionGrant?.token)
            currentCoroutineContext().ensureActive(); requireCompletionScope()
            val representative = verifiedCompletionScope?.representativeFor(completionScopeOwner, item.libraryId, item.id, item.isSpoiler)
            val children = rows(seasonResponse)
                .filter { !preserveVerifiedShowIdentity || detailChildInScope(it, item.libraryId, item.id, item.isSpoiler, representative) }
                .map { parseMedia(it, item.libraryId, "season").let { season ->
                    season.copy(showId = item.id, showTitle = season.showTitle ?: fresh.title, isSpoiler = item.isSpoiler)
                        .inheritMediaOrigin(fresh)
                } }
            MediaDetails(fresh, children, castMembers = cast).also { it.completionShowScope = verifiedCompletionScope }
        }
        "season" -> {
            val showId = item.showId ?: throw ApiException("시리즈 정보를 찾을 수 없습니다.")
            val completionAccount = token
            val completionPrivateIdentity = if (preserveVerifiedShowIdentity && item.isSpoiler) spoilerKey() else null
            val completionGrant = if (completionPrivateIdentity != null) spoilerGrant() else null
            var verifiedRepresentative: Int? = null
            fun requireSeasonScope() {
                if (!preserveVerifiedShowIdentity) return
                if (completionAccount.isNullOrBlank() || token != completionAccount)
                    throw ApiException("로그인 정보가 변경되었습니다. 다시 여세요.", 401)
                if (item.isSpoiler && (completionPrivateIdentity == null || completionPrivateIdentity != spoilerKey() || completionGrant == null ||
                        !SpoilerAccessRegistry.isCurrent(completionPrivateIdentity, completionGrant)))
                    throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
                if (completionShowScope != null)
                    verifiedRepresentative = completionShowScope.representativeFor(completionScopeOwner, item.libraryId, showId, item.isSpoiler)
                        ?: throw ApiException("시리즈 정보가 라이브러리 범위와 일치하지 않습니다.", 403)
            }
            val episodes = linkedMapOf<Pair<Int, Int?>, MediaItem>()
            val seenCompletionPages = mutableSetOf<String>()
            var offset = 0
            var more: Boolean
            do {
                requireSeasonScope()
                val rawBatch = rows(request("/libraries/${item.libraryId}/shows/$showId/seasons/${item.id}/episodes?limit=100&offset=$offset", spoiler = item.isSpoiler,
                    expectedToken = completionAccount.takeIf { preserveVerifiedShowIdentity }, spoilerToken = completionGrant?.token))
                currentCoroutineContext().ensureActive(); requireSeasonScope()
                if (preserveVerifiedShowIdentity && rawBatch.isNotEmpty()) {
                    val page = JSONArray(rawBatch).toString().toByteArray(Charsets.UTF_8)
                    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(page)
                        .joinToString("") { "%02x".format(it) }
                    if (!seenCompletionPages.add(digest)) break
                }
                val batch = rawBatch.filter { !preserveVerifiedShowIdentity || detailChildInScope(it, item.libraryId, showId, item.isSpoiler, verifiedRepresentative) }
                    .map { parseMedia(it, item.libraryId, "episode").let { episode ->
                        episode.copy(showId = showId, showTitle = episode.showTitle ?: item.showTitle,
                            seasonNumber = episode.seasonNumber ?: item.seasonNumber, isSpoiler = item.isSpoiler)
                            .inheritMediaOrigin(item)
                    } }
                val before = episodes.size
                for (episode in batch) episodes[episode.id to episode.viewItemId] = episode
                if (!preserveVerifiedShowIdentity && episodes.size == before) break
                offset += rawBatch.size
                more = rawBatch.size == 100 && (!preserveVerifiedShowIdentity || offset < 10_000)
            } while (more)
            requireSeasonScope()
            val children = withProgress(episodes.values.toList(),
                expectedToken = completionAccount.takeIf { preserveVerifiedShowIdentity },
                spoilerToken = completionGrant?.token, validate = ::requireSeasonScope)
            currentCoroutineContext().ensureActive(); requireSeasonScope()
            MediaDetails(item, children)
        }
        else -> MediaDetails(item)
    } }

    /** Read credits already present in a detail response; never fetch a second detail. */
    internal fun parseCastMembers(detail: JSONObject, limit: Int = 50): List<CastMember> {
        fun portrait(value: String?): String? = value?.let { raw -> runCatching {
            resolve(raw).takeIf { it.username.isEmpty() && it.password.isEmpty() }?.toString()
        }.getOrNull() }
        fun member(row: JSONObject, neutral: Boolean): CastMember? {
            val name = row.stringOrNull(if (neutral) "title" else "name")?.trim()?.take(200)
                ?.takeIf { it.isNotEmpty() } ?: return null
            val action = if (neutral) row.optJSONObject("action") else null
            val tmdb = (if (neutral && action?.optString("type") == "open_person")
                action?.stringOrNull("value")?.toIntOrNull()?.takeIf { it > 0 } else null)
                ?: row.exactPositiveInt("tmdb_id")
            val ppkey = (if (neutral && action?.optString("type") == "actor_ppkey") action?.stringOrNull("value")
                else row.stringOrNull("ppkey"))
                ?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 && it.none { character -> character.isISOControl() } }
            return CastMember(name, row.stringOrNull(if (neutral) "subtitle" else "role").orEmpty().take(300),
                portrait(row.stringOrNull(if (neutral) "image_url" else "thumb")), tmdb, ppkey,
                gender = row.castGender(tmdbPerson = tmdb != null))
        }
        val neutralRows = mutableListOf<JSONObject>()
        var hasNeutralCast = false
        val sections = detail.optJSONArray("metadata_sections")
        if (sections != null) for (index in 0 until (if (limit == Int.MAX_VALUE) sections.length() else minOf(sections.length(), 32))) {
            val section = sections.optJSONObject(index) ?: continue
            if (section.optString("presentation") != "person_row") continue
            val groups = section.optJSONArray("groups")
            val cast = groups?.let { array -> (0 until (if (limit == Int.MAX_VALUE) array.length() else minOf(array.length(), 16))).asSequence()
                .mapNotNull { array.optJSONObject(it) }.firstOrNull { it.optString("id") == "cast" } }
            // An explicitly empty cast group must not be replaced with crew cards.
            if (cast != null) {
                hasNeutralCast = true
                neutralRows.addAll(rowSequence(cast, "items").take(if (limit == Int.MAX_VALUE) Int.MAX_VALUE else 100))
            } else if (groups == null) {
                hasNeutralCast = true
                neutralRows.addAll(rowSequence(section, "items").take(if (limit == Int.MAX_VALUE) Int.MAX_VALUE else 100))
            }
        }
        val extra = detail.optJSONObject("extra") ?: detail.stringOrNull("extra")?.let {
            runCatching { JSONObject(it) }.getOrNull()
        }
        val extraActors = extra?.let { rowSequence(it, "actors")
            .take(if (limit == Int.MAX_VALUE) Int.MAX_VALUE else 100)
            .mapNotNull { row -> member(row, false) }.toList() }.orEmpty()
        val parsed = if (hasNeutralCast) {
            val neutral = neutralRows.take(if (limit == Int.MAX_VALUE) Int.MAX_VALUE else 100)
                .mapNotNull { member(it, true) }
            // Server-neutral cards expose an open_person TMDB identity, while
            // fields=full may preserve the same actor's ppkey only in extra.
            // Join on explicit IDs, never names; a conflicting mapping stays
            // unlinked rather than attributing another person's local works.
            val links = (neutral + extraActors).filter { it.tmdbId != null && !it.ppkey.isNullOrBlank() }
            val ppkeysByTmdb = links.groupBy { it.tmdbId!! }.mapValues { (_, people) -> people.mapNotNull { it.ppkey }.toSet() }
            val tmdbsByPpkey = links.groupBy { it.ppkey!! }.mapValues { (_, people) -> people.mapNotNull { it.tmdbId }.toSet() }
            neutral.map { person ->
                val tmdb = person.tmdbId
                val candidate = tmdb?.let { ppkeysByTmdb[it]?.singleOrNull() }
                if (person.ppkey == null && candidate != null && tmdbsByPpkey[candidate] == setOf(tmdb))
                    person.copy(ppkey = candidate) else person
            }
        } else extraActors
        val members = linkedMapOf<String, CastMember>()
        for (person in parsed.withCastGenders(if (hasNeutralCast) extraActors else emptyList())) {
            val previous = members[person.key]
            members[person.key] = if (previous == null) person else previous.copy(
                role = (previous.role.split(" / ") + person.role.split(" / ")).filter { it.isNotBlank() }
                    .distinct().joinToString(" / ").take(300), portrait = previous.portrait ?: person.portrait)
        }
        return members.values.take(limit.coerceAtLeast(0))
    }

    /** Provider filmography is not a library: expose only explicit, authorized local View matches. */
    suspend fun actorWorks(actor: CastMember, parent: MediaItem, libraries: List<Library>,
        allowLocalFallback: Boolean = false,
        scanMovieDetails: Boolean = false,
        includeExtraMovieScan: Boolean = false,
        onProgress: (List<MediaItem>, Int, Int) -> Unit = { _, _, _ -> }): ActorWorks {
        val account = token
        val identity = spoilerKey()
        val grant = spoilerGrant()
        val scopes = libraries.filter { it.id > 0 && it.type in setOf("movie", "tv") }
            .groupBy { it.id }.values.mapNotNull { rows ->
                // Conflicting types cannot identify one authorized View reliably.
                if (rows.map { it.type }.distinct().size != 1) null
                else rows.firstOrNull { it.isSpoiler } ?: rows.first()
            }
        suspend fun validate() {
            currentCoroutineContext().ensureActive()
            if (account.isNullOrBlank() || token != account) throw ApiException("로그인 정보가 변경되었습니다. 다시 여세요.", 401)
            if (identity != spoilerKey() || (grant != null && !SpoilerAccessRegistry.isCurrent(identity, grant)) ||
                (grant == null && spoilerGrant() != null)) throw ApiException("스포일러 표시 상태가 변경되었습니다. 다시 여세요.", 403)
            val parentScopes = scopes.filter { it.id == parent.libraryId }
            val type = when (parent.type) { "movie" -> "movie"; "show", "tv", "season", "episode" -> "tv"; else -> null }
            if (parent.id <= 0 || type == null || parentScopes.none { it.type == type } ||
                ((parent.isSpoiler || parentScopes.any { it.isSpoiler }) && grant == null))
                throw ApiException("이 라이브러리에 접근할 수 없습니다.", 403)
        }
        // The complete authorized catalogue and capability generation form part
        // of the key. Never reuse works after logout, locking or a scope change.
        val key = listOf(identity, grant?.generation, grant?.token, actor.tmdbId, actor.ppkey,
            actor.name, parent.libraryId, parent.type, parent.isSpoiler, allowLocalFallback,
            scanMovieDetails, includeExtraMovieScan,
            if (scanMovieDetails && !includeExtraMovieScan) "${parent.id}:${parent.showId}" else null,
            scopes.map { "${it.id}:${it.type}:${it.isSpoiler}" }.distinct().sorted().joinToString(",")).joinToString("\u0000")
        return actorWorksMemo.getOrLoad(key, ::validate) {
            actorWorksInSession(actor, parent, scopes, allowLocalFallback, scanMovieDetails,
                includeExtraMovieScan, onProgress, account, identity, grant, null, true)
        }
    }

    private suspend fun actorWorksInSession(actor: CastMember, parent: MediaItem, libraries: List<Library>,
        allowLocalFallback: Boolean, scanMovieDetails: Boolean, includeExtraMovieScan: Boolean,
        onProgress: (List<MediaItem>, Int, Int) -> Unit, accountToken: String?, grantKey: String,
        capturedGrant: SpoilerAccessRegistry.Grant?, searchViewIds: Set<Int>?, parallelLocal: Boolean,
        onRequestEnqueued: (() -> Unit)? = null): ActorWorks {
        if (accountToken.isNullOrBlank()) throw ApiException("로그인이 필요합니다.", 401)
        val scopes = linkedMapOf<Int, Library>()
        for (library in libraries.filter { it.id > 0 && it.type in setOf("movie", "tv") }) {
            val previous = scopes[library.id]
            if (previous == null || (library.isSpoiler && !previous.isSpoiler)) scopes[library.id] = library
        }
        val parentLibrary = scopes[parent.libraryId]
            ?: throw ApiException("이 라이브러리에 접근할 수 없습니다.", 403)
        val expectedParentType = when (parent.type) {
            "movie" -> "movie"; "show", "tv", "season", "episode" -> "tv"; else -> null
        }
        if (parent.id <= 0 || expectedParentType != parentLibrary.type) throw ApiException("작품 정보를 확인할 수 없습니다.")
        suspend fun requireCurrent() {
            currentCoroutineContext().ensureActive()
            if (token != accountToken) throw ApiException("로그인 정보가 변경되었습니다. 다시 여세요.", 401)
            if ((capturedGrant != null && (grantKey != spoilerKey() || !SpoilerAccessRegistry.isCurrent(grantKey, capturedGrant))) ||
                ((parent.isSpoiler || parentLibrary.isSpoiler) && capturedGrant == null)) {
                throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
            }
        }
        return withContext(Dispatchers.Default) {
            requireCurrent()
            val tmdbId = actor.tmdbId?.takeIf { it > 0 }
            val ppkey = actor.ppkey?.trim()?.takeIf {
                it.isNotEmpty() && it.length <= 200 && it.none { character -> character.isISOControl() }
            }
            if (tmdbId == null && ppkey == null) {
                throw ApiException("이 출연진의 보유 작품 조회는 지원되지 않습니다.")
            }
            // A server-side ppkey filter exists for TV Views only. Movie detail
            // scanning is deliberately opted into by the user in the UI.
            val movieSearchAvailable = ppkey != null && (tmdbId == null || allowLocalFallback) && !scanMovieDetails &&
                scopes.values.any { it.type == "movie" && (!it.isSpoiler || capturedGrant != null) }
            if (parallelLocal && allowLocalFallback && !scanMovieDetails && ppkey != null) {
                // Each TV View is an independent, server-filtered result. Publish
                // it immediately, while the optional provider lookup runs beside
                // it. All children use this request's original account and grant.
                val views = scopes.values.filter { it.type == "tv" && (searchViewIds == null || it.id in searchViewIds) && (!it.isSpoiler || capturedGrant != null) }
                    .sortedBy { if (it.id == parent.libraryId) 0 else 1 }
                val merged = mutableListOf<MediaItem>()
                val mutex = Mutex()
                var completedViews = 0
                var incomplete = false
                suspend fun publish(result: ActorWorks?, viewFinished: Boolean, failed: Boolean = false) {
                    mutex.withLock {
                        requireCurrent()
                        if (viewFinished) completedViews++
                        if (failed || result?.incomplete == true) incomplete = true
                        for (item in result?.items.orEmpty()) {
                            val index = merged.indexOfFirst { previous ->
                                previous.libraryId == item.libraryId && previous.type == item.type &&
                                    if (previous.viewItemId != null && item.viewItemId != null)
                                        previous.viewItemId == item.viewItemId
                                    else previous.id == item.id
                            }
                            if (index < 0) merged.add(item) else {
                                val previous = merged[index]
                                // A filtered View card supplies the current representative.
                                val richer = if (viewFinished || (previous.viewItemId == null && item.viewItemId != null)) item else previous
                                merged[index] = richer.copy(isSpoiler = previous.isSpoiler || item.isSpoiler)
                            }
                        }
                        requireCurrent()
                        onProgress(merged.filter { !it.isSpoiler || capturedGrant != null }.toList(), completedViews, views.size)
                    }
                }
                coroutineScope {
                    val slots = Semaphore(2)
                    // The shared catalog lane has two HTTP slots. Queue the
                    // preferred View before allowing other View/provider work
                    // to contend for them, without waiting for its response.
                    val preferredQueued = CompletableDeferred<Unit>()
                    val viewJobs = views.mapIndexed { index, view ->
                        if (index == 1) { preferredQueued.await(); requireCurrent() }
                        async(start = CoroutineStart.UNDISPATCHED) {
                        slots.withPermit {
                            try {
                                // This budget also includes time waiting in OkHttp's
                                // shared catalog queue. It must exceed the normal
                                // 15-second connection timeout, or a healthy request
                                // can be cancelled before its connection completes.
                                val result = withTimeout(30_000L) {
                                    actorWorksInSession(actor.copy(tmdbId = null), parent, libraries, false, false, false,
                                        { _, _, _ -> }, accountToken, grantKey, capturedGrant, setOf(view.id), false,
                                        if (index == 0) ({ preferredQueued.complete(Unit); Unit }) else null)
                                }
                                publish(result, true)
                            } catch (_: TimeoutCancellationException) {
                                requireCurrent(); publish(null, true, failed = true)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                requireCurrent()
                                if (error is ApiException && (error.status == 401 ||
                                        (error.status == 403 && view.id == parent.libraryId))) throw error
                                publish(null, true, failed = true)
                            } finally {
                                if (index == 0) preferredQueued.complete(Unit)
                            }
                        }
                    } }
                    if (views.isNotEmpty()) { preferredQueued.await(); requireCurrent() }
                    val providerJob = if (tmdbId != null) async {
                        try {
                            // Provider work shares the same catalog queue as the
                            // View requests, so allow time to enter that queue.
                            val result = withTimeout(30_000L) {
                                actorWorksInSession(actor.copy(ppkey = null), parent, libraries, false, false, false,
                                    { _, _, _ -> }, accountToken, grantKey, capturedGrant, null, false)
                            }
                            publish(result, false)
                        } catch (_: TimeoutCancellationException) {
                            requireCurrent(); publish(null, false, failed = true)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            requireCurrent()
                            if (error is ApiException && error.status in setOf(401, 403)) throw error
                            // Older servers may not support provider lookups; TV
                            // results still come from the local identity filter.
                            if (error !is ApiException || error.status !in setOf(400, 404, 405, 422, 501))
                                publish(null, false, failed = true)
                        }
                    } else null
                    viewJobs.awaitAll()
                    providerJob?.await()
                }
                requireCurrent()
                val result = merged.filter { !it.isSpoiler || capturedGrant != null }
                return@withContext ActorWorks(result, tvLibrariesOnly = result.isNotEmpty() &&
                    result.all { it.type == "show" || it.type == "tv" }, incomplete = incomplete,
                    movieSearchAvailable = movieSearchAvailable)
            }
            var incomplete = false
            val tmdbCredits = if (tmdbId != null) {
                val response = try {
                    request("/people/tmdb/$tmdbId?navigation_context=view", responseLimit = 4L * 1024 * 1024,
                        spoiler = capturedGrant != null, spoilerToken = capturedGrant?.token, expectedToken = accountToken)
                } catch (error: ApiException) {
                    // Older servers may not implement this endpoint. An explicit
                    // local identity can still be checked against authorized Views.
                    // Do not turn authentication, permission or server failures
                    // into a potentially expensive full-library scan.
                    if (ppkey == null || !allowLocalFallback || error.status !in setOf(400, 404, 405, 422, 501)) throw error
                    requireCurrent()
                    null
                }
                requireCurrent()
                (response as? JSONObject)?.let { person ->
                    val local = person.optJSONArray("local_credits")
                    val cast = person.optJSONObject("tmdb")?.optJSONArray("cast")
                    if (local == null && cast == null) return@let null
                    val combined = JSONArray()
                    if (local != null) for (index in 0 until local.length())
                        local.optJSONObject(index)?.let(combined::put)
                    // The server's person modal also exposes owned works as
                    // tmdb.cast[].local_match. Never use the TMDB work ID, an
                    // inferred library_id, or crew credits as playable identity.
                    if (cast != null) for (index in 0 until cast.length()) {
                        val credit = cast.optJSONObject(index) ?: continue
                        val match = credit.optJSONObject("local_match") ?: continue
                        if (listOf(credit, match).any { row ->
                                row.optBoolean("remote") || row.stringOrNull("federated_id") != null ||
                                    row.optBoolean("locked") || row.optBoolean("is_locked") ||
                                    row.stringOrNull("context_kind")?.let { it != "view" } == true ||
                                    row.stringOrNull("source") == "remote"
                            }) continue
                        val viewId = match.exactPositiveInt("library_view_id") ?: continue
                        val metadataId = when {
                            !match.isNull("representative_metadata_item_id") -> match.exactPositiveInt("representative_metadata_item_id")
                            !match.isNull("local_id") -> match.exactPositiveInt("local_id")
                            else -> match.exactPositiveInt("metadata_item_id")
                        } ?: continue
                        val type = when (match.stringOrNull("media_type")) {
                            "movie" -> 1; "show", "tv" -> 2; else -> continue
                        }
                        val title = match.stringOrNull("title")?.takeIf { it.isNotBlank() }
                            ?: credit.stringOrNull("title")?.takeIf { it.isNotBlank() } ?: continue
                        val normalized = JSONObject(match.toString()).put("library_view_id", viewId)
                            .put("metadata_item_id", metadataId).put("metadata_type", type).put("title", title)
                        if (credit.booleanOrNull("spoiler_enabled") == true) normalized.put("spoiler_enabled", true)
                        combined.put(normalized)
                    }
                    // A bare external filmography is not an authoritative
                    // empty local catalogue. Preserve the unsupported-response
                    // error unless the server supplied local credits or links.
                    combined.takeIf { local != null || it.length() > 0 }
                }
                    ?: if (ppkey != null && allowLocalFallback) null else throw ApiException("출연작 응답 형식이 올바르지 않습니다.")
            } else null
            // A server can expose both identities yet have no local TMDB credits.
            var useTmdb = tmdbCredits != null && (tmdbCredits.length() > 0 || ppkey == null || !allowLocalFallback)
            suspend fun localCreditRows(tvOnly: Boolean = false): List<Pair<Library?, JSONObject>> {
                // Movie Views do not expose an actor_ppkey filter. Enumerate those
                // Views and verify each movie against its detail cast below.
                val views = scopes.values.filter { (searchViewIds == null || it.id in searchViewIds) &&
                    (!(tvOnly || !scanMovieDetails) || it.type == "tv") &&
                    (!it.isSpoiler || capturedGrant != null) }
                if (views.isEmpty()) {
                    if (!scanMovieDetails && movieSearchAvailable) return emptyList()
                    throw ApiException("이 출연진의 보유 작품 조회는 지원되지 않습니다.")
                }
                val slots = Semaphore(2)
                data class ViewBatch(val rows: List<Pair<Library, JSONObject>>, val incomplete: Boolean)
                val batches = coroutineScope {
                    views.map { view -> async {
                        slots.withPermit {
                            try {
                                requireCurrent()
                                val path = if (view.type == "tv")
                                    "/libraries/${view.id}/shows?sort=title&actor_ppkey=${encode(ppkey!!)}"
                                    else "/libraries/${view.id}/movies?sort=title"
                                val response = request(path,
                                    responseLimit = 32L * 1024 * 1024, spoiler = capturedGrant != null,
                                    spoilerToken = capturedGrant?.token, expectedToken = accountToken,
                                    onEnqueued = onRequestEnqueued)
                                requireCurrent()
                                if (response !is JSONArray && (response !is JSONObject ||
                                        (response.optJSONArray("items") == null && response.optJSONArray("results") == null))) {
                                    throw ApiException("출연작 응답 형식이 올바르지 않습니다.")
                                }
                                val found = rows(response)
                                val partial = (response as? JSONObject)?.let { json ->
                                    json.optBoolean("has_more") || listOf("total", "total_count").any {
                                        (json.exactPositiveInt(it) ?: 0) > found.size
                                    }
                                } ?: false
                                ViewBatch(found.map { row -> view to row }, partial)
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                requireCurrent()
                                if (error is ApiException && (error.status == 401 ||
                                        (searchViewIds != null && error.status == 403 && view.id == parent.libraryId))) throw error
                                null
                            }
                        }
                    } }.awaitAll()
                }
                incomplete = batches.any { it == null || it.incomplete }
                return batches.filterNotNull().flatMap { it.rows }
            }
            val creditRows: List<Pair<Library?, JSONObject>> = if (useTmdb) {
                (0 until tmdbCredits!!.length()).mapNotNull { tmdbCredits.optJSONObject(it)?.let { row -> null to row } }
            } else localCreditRows()
            data class Identity(val libraryId: Int, val type: String, val id: Int, val viewItemId: Int?)
            val matched = linkedMapOf<Identity, MediaItem>()
            fun collectAuthorizedRows(rows: List<Pair<Library?, JSONObject>>) {
              for ((queriedView, row) in rows) {
                if (row.optBoolean("remote") || row.stringOrNull("federated_id") != null) continue
                if (row.stringOrNull("context_kind")?.let { it != "view" } == true) continue
                val libraryId = queriedView?.id ?: row.exactPositiveInt("library_view_id") ?: continue
                if (!row.isNull("library_view_id") && row.exactPositiveInt("library_view_id") != libraryId) continue
                val library = scopes[libraryId] ?: continue
                val type = if (queriedView != null) {
                    val rowType = row.stringOrNull("item_type") ?: row.stringOrNull("type") ?: row.opt("metadata_type")?.toString()
                    if (queriedView.type == "movie") when (rowType) {
                        null, "null", "1", "movie" -> "movie"; else -> continue
                    } else when (rowType) {
                        null, "null", "2", "show", "tv" -> "show"; else -> continue
                    }
                } else when (row.exactPositiveInt("metadata_type")) { 1 -> "movie"; 2 -> "show"; else -> continue }
                if ((type == "movie" && library.type != "movie") || (type == "show" && library.type != "tv")) continue
                val metadataId = if (queriedView != null) row.exactPositiveInt("id") ?: row.exactPositiveInt("metadata_item_id")
                    else if (!row.isNull("representative_metadata_item_id")) row.exactPositiveInt("representative_metadata_item_id")
                    else row.exactPositiveInt("metadata_item_id")
                if (metadataId == null || row.stringOrNull("title").isNullOrBlank()) {
                    if (queriedView != null) incomplete = true
                    continue
                }
                if (!row.isNull("view_item_id") && row.exactPositiveInt("view_item_id") == null) {
                    if (queriedView != null) incomplete = true
                    continue
                }
                val normalized = JSONObject(row.toString()).put("id", metadataId).put("type", type).put("item_type", type)
                if (useTmdb) row.stringOrNull("poster")?.let { normalized.put("poster_url", it) }
                val item = parseMedia(normalized, libraryId, type).let { it.copy(isSpoiler = it.isSpoiler || library.isSpoiler) }
                val identity = Identity(libraryId, type, metadataId, item.viewItemId)
                // Provider rows may identify one work through both collections.
                // Keep the original constant-time path for large local movie scans.
                val existing = if (useTmdb) matched.entries.firstOrNull { (_, previous) ->
                    previous.libraryId == item.libraryId && previous.type == item.type &&
                        if (previous.viewItemId != null && item.viewItemId != null) previous.viewItemId == item.viewItemId
                        else previous.id == item.id
                } else null
                if (existing == null) {
                    val previous = matched[identity]
                    if (previous == null || (item.isSpoiler && !previous.isSpoiler)) matched[identity] = item
                } else {
                    val previous = existing.value
                    val richer = if (previous.viewItemId == null && item.viewItemId != null) item else previous
                    matched[existing.key] = richer.copy(isSpoiler = previous.isSpoiler || item.isSpoiler)
                }
              }
            }
            collectAuthorizedRows(creditRows)
            requireCurrent()
            var visible = matched.values.filter { !it.isSpoiler || capturedGrant != null }
            val currentShowId = when (parent.type) {
                "show", "tv" -> parent.id
                "season", "episode" -> parent.showId?.takeIf { it > 0 }
                else -> null
            }
            val providerOnlyCurrentShow = currentShowId != null && visible.isNotEmpty() &&
                visible.all { it.type == "show" && it.id == currentShowId }
            var retainedProviderWorks = emptyList<MediaItem>()
            // A non-empty provider response may contain only remote, inaccessible,
            // malformed or locked rows, or just the current TV show. Only the
            // user's explicit actor selection may perform the local search,
            // using the credentials and spoiler grant captured for this request.
            if (useTmdb && (visible.isEmpty() || providerOnlyCurrentShow || includeExtraMovieScan) &&
                ppkey != null && allowLocalFallback) {
                requireCurrent()
                retainedProviderWorks = visible
                useTmdb = false
                matched.clear()
                collectAuthorizedRows(localCreditRows(tvOnly = providerOnlyCurrentShow && !includeExtraMovieScan))
                requireCurrent()
                visible = matched.values.filter { !it.isSpoiler || capturedGrant != null }
            }
            if (!useTmdb) {
                // Each TV View search used the server's actor_ppkey filter, which
                // considers all merged show members before returning its card.
                // A representative detail can omit the matching member, so do not
                // re-filter those authoritative show results. Movie Views have no
                // such filter and still need identity verification below.
                val slots = Semaphore(2)
                data class CastCheck(val matches: Boolean, val uncertain: Boolean = false, val failed: Boolean = false)
                val candidates = visible.sortedBy { if (it.type == "show") 0 else 1 }
                val confirmed = mutableListOf<MediaItem>()
                var completed = 0
                var consecutiveFailures = 0
                requireCurrent()
                onProgress(emptyList(), 0, candidates.size)
                // Bound both in-flight network calls and queued coroutines on very large libraries.
                for (chunk in candidates.chunked(4)) {
                    val checked = coroutineScope { chunk.map { item -> async {
                        slots.withPermit {
                            if (item.type == "show")
                                CastCheck(true) else try {
                                requireCurrent()
                                val kind = if (item.type == "movie") "movies" else "shows"
                                val detailPath = "/libraries/${item.libraryId}/$kind/${item.id}"
                                suspend fun fetchDetail(path: String) = request(path,
                                    responseLimit = 4L * 1024 * 1024, spoiler = capturedGrant != null,
                                    spoilerToken = capturedGrant?.token, expectedToken = accountToken).objectValue()
                                val detail = if (item.type == "movie") try {
                                    fetchDetail("$detailPath?fields=full")
                                } catch (error: ApiException) {
                                    if (error.status !in setOf(400, 403, 422)) throw error
                                    requireCurrent()
                                    fetchDetail(detailPath)
                                } else fetchDetail(detailPath)
                                requireCurrent()
                                val cast = parseCastMembers(detail, limit = Int.MAX_VALUE) +
                                    detail.opt("extra")?.takeUnless { it == JSONObject.NULL }?.let {
                                        parseCastMembers(JSONObject().put("extra", it), limit = Int.MAX_VALUE)
                                    }.orEmpty()
                                val matches = cast.any { it.ppkey?.trim() == ppkey && it.name.trim() == actor.name.trim() }
                                val uncertain = if (matches) false else if (item.type == "show") true else
                                    cast.isEmpty() || cast.size >= 100 ||
                                        cast.any { it.ppkey.isNullOrBlank() || it.name.trim() == actor.name.trim() }
                                CastCheck(matches, uncertain)
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                requireCurrent()
                                if (error is ApiException && error.status == 401) throw error
                                CastCheck(false, true, true)
                            }
                        }
                    } }.awaitAll() }
                    chunk.zip(checked).forEach { (item, check) ->
                        if (check.matches) confirmed.add(item)
                        if (check.uncertain) incomplete = true
                        consecutiveFailures = if (check.failed) consecutiveFailures + 1 else 0
                    }
                    completed += chunk.size
                    requireCurrent()
                    onProgress(confirmed.toList(), completed, candidates.size)
                    // Avoid spending minutes on every remaining item if the server is down.
                    if (consecutiveFailures >= 4) { incomplete = true; break }
                }
                visible = confirmed
            }
            if (retainedProviderWorks.isNotEmpty()) {
                // Both routes may identify the same View work, sometimes with a
                // view_item_id on only one response. Prefer that richer identity.
                val merged = mutableListOf<MediaItem>()
                for (item in retainedProviderWorks + visible) {
                    val index = merged.indexOfFirst { previous ->
                        previous.libraryId == item.libraryId && previous.type == item.type && previous.id == item.id &&
                            (previous.viewItemId == item.viewItemId || previous.viewItemId == null || item.viewItemId == null)
                    }
                    if (index < 0) merged.add(item) else {
                        val previous = merged[index]
                        val richer = if (previous.viewItemId == null && item.viewItemId != null) item else previous
                        merged[index] = richer.copy(isSpoiler = previous.isSpoiler || item.isSpoiler)
                    }
                }
                visible = merged
            }
            requireCurrent()
            ActorWorks(visible, tvLibrariesOnly = !scanMovieDetails && !useTmdb && visible.isNotEmpty() &&
                visible.all { it.type == "show" || it.type == "tv" }, incomplete = incomplete,
                movieSearchAvailable = movieSearchAvailable)
        }
    }

    /** Related means shared cast here, not an unsupported recommendation endpoint. */
    suspend fun relatedWorks(parent: MediaItem, castMembers: List<CastMember>, libraries: List<Library>,
        onIncomplete: () -> Unit = {},
        onProgress: (List<MediaItem>) -> Unit = {}): List<MediaItem> {
        val accountToken = token
        val grantKey = spoilerKey()
        val capturedGrant = spoilerGrant()
        val currentShow = when (parent.type) {
            "show", "tv" -> parent.id
            "season", "episode" -> parent.showId?.takeIf { it > 0 } ?: return emptyList()
            "movie" -> null
            else -> return emptyList()
        }
        fun localKey(actor: CastMember): String? = actor.ppkey?.trim()?.takeIf {
            it.isNotEmpty() && it.length <= 200 && it.none { character -> character.isISOControl() }
        }
        // TV Views support a server-side actor filter. Never auto-scan movies,
        // which would otherwise require reading each movie's detail separately.
        // Preserve the stricter privacy flag even if a malformed catalogue
        // contains duplicate IDs with conflicting media types.
        val privateViewIds = libraries.filter { it.isSpoiler }.map { it.id }.toSet()
        val tvViews = if (currentShow != null) libraries.filter { it.type == "tv" }.map {
            if (it.id in privateViewIds) it.copy(isSpoiler = true) else it
        } else emptyList()
        val candidates = castMembers.filter { (it.tmdbId ?: 0) > 0 || (currentShow != null && localKey(it) != null) }
            .distinctBy { it.key }.take(3)
        val checkedLocalKeys = mutableSetOf<String>()
        var lastError: Exception? = null
        for (actor in candidates) {
            var providerFailure: Exception? = null
            fun otherWorks(works: List<MediaItem>): List<MediaItem> = works.filterNot {
                (parent.type == "movie" && it.type == "movie" && it.id == parent.id) ||
                    (currentShow != null && it.type == "show" && it.id == currentShow)
            }.take(20)
            if ((actor.tmdbId ?: 0) > 0) {
                try {
                    val works = otherWorks(withTimeout(4_000L) {
                        actorWorksInSession(actor, parent, libraries, false, false, false, { _, _, _ -> },
                            accountToken, grantKey, capturedGrant, null, false).items
                    })
                    if (works.isNotEmpty()) return works
                } catch (_: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    providerFailure = ApiException("관련 작품 조회 시간이 초과됐습니다.")
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (error is ApiException && error.status in setOf(401, 403)) throw error
                    providerFailure = error
                }
            }
            val ppkey = localKey(actor)
            if (currentShow == null || ppkey == null) {
                if (providerFailure != null) lastError = providerFailure
                continue
            }
            if (!checkedLocalKeys.add(ppkey)) continue
            try {
                // The current View starts first, but all authorized TV Views
                // run concurrently and publish independently; no movie scan.
                val result = actorWorksInSession(
                    actor.copy(tmdbId = null), parent, tvViews, true, false, false, { items, _, _ ->
                        val partial = otherWorks(items)
                        if (partial.isNotEmpty()) onProgress(partial)
                    },
                    accountToken, grantKey, capturedGrant, null, true)
                val works = otherWorks(result.items)
                if (works.isNotEmpty()) {
                    if (result.incomplete) onIncomplete()
                    return works
                }
                if (result.incomplete) lastError = ApiException("관련 작품을 모두 확인하지 못했습니다.")
                else if (providerFailure != null &&
                    (providerFailure !is ApiException || providerFailure.status !in setOf(400, 404, 405, 422, 501)))
                    lastError = providerFailure
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error is ApiException && error.status in setOf(401, 403)) throw error
                lastError = error
            }
        }
        if (lastError != null) throw lastError
        return emptyList()
    }

    /** Count authorized episode identities, never physical file versions or partial history. */
    suspend fun unwatchedEpisodeCount(item: MediaItem): Int? = withContext(Dispatchers.Default) {
        if (item.type !in setOf("show", "tv", "season")) return@withContext null
        if (item.isSpoiler && !spoilerUnlocked) return@withContext null
        val generation = seriesCountGeneration.get()
        val key = "${item.libraryId}:${item.id}:${item.type}:${item.viewItemId}:${item.isSpoiler}"
        seriesCountSlots.withPermit {
            if (generation != seriesCountGeneration.get()) return@withPermit null
            seriesCounts[key]?.takeIf { System.currentTimeMillis() - it.first < 60_000 }?.let { return@withPermit it.second }
            try {
                fun episodeRows(value: Any): List<JSONObject> {
                    if (value !is JSONArray && (value !is JSONObject ||
                            (value.optJSONArray("items") == null && value.optJSONArray("results") == null))) {
                        throw ApiException("회차 목록의 응답을 확인하지 못했습니다.")
                    }
                    return rows(value)
                }
                val showId = if (item.type == "season") item.showId ?: return@withPermit null else item.id
                val seasonIds = if (item.type == "season") listOf(item.id) else episodeRows(request(
                    "/libraries/${item.libraryId}/shows/$showId/seasons?platform=mobile", spoiler = item.isSpoiler))
                    .map { it.exactPositiveInt("id") ?: throw ApiException("시즌 정보를 확인하지 못했습니다.") }.distinct()
                val ids = linkedSetOf<Int>()
                for (seasonId in seasonIds) {
                    var offset = 0
                    val seasonIdsSeen = mutableSetOf<Int>()
                    do {
                        val batch = episodeRows(request("/libraries/${item.libraryId}/shows/$showId/seasons/$seasonId/episodes?limit=100&offset=$offset",
                            spoiler = item.isSpoiler))
                        val batchIds = batch.map { it.exactPositiveInt("id") ?: throw ApiException("회차 정보를 확인하지 못했습니다.") }
                        if (batch.isNotEmpty() && batchIds.none { it !in seasonIdsSeen }) throw ApiException("회차 목록이 반복되었습니다.")
                        seasonIdsSeen.addAll(batchIds)
                        ids.addAll(batchIds); offset += batch.size
                    } while (batch.size == 100)
                }
                var remaining = 0
                for (batch in ids.toList().chunked(100)) {
                    val progress = request("/playback/progress?item_ids=${batch.joinToString(",")}&library_view_id=${item.libraryId}",
                        spoiler = item.isSpoiler)
                    if (progress !is JSONObject && progress !is JSONArray) throw ApiException("시청 기록을 확인하지 못했습니다.")
                    // A failed history request is unknown; do not turn it into an unwatched count.
                    remaining += batch.count { progressFor(progress, it)?.watchedState() != true }
                }
                if (generation != seriesCountGeneration.get() || (item.isSpoiler && !spoilerUnlocked)) return@withPermit null
                seriesCounts[key] = System.currentTimeMillis() to remaining
                remaining
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }

    private suspend fun enrichEpisode(item: MediaItem, onShowMetadata: (JSONObject) -> Unit = {}): MediaItem {
        // beta4 has no GET /episodes/{id}. Read only the selected show's
        // documented metadata/season routes, and keep playback identity intact.
        val showId = item.showId ?: return item
        return try {
            val response = detailWithCredits("/libraries/${item.libraryId}/shows/$showId", responseLimit = 4L * 1024 * 1024, spoiler = item.isSpoiler)
            val show = parseMedia(response, item.libraryId, "show")
            onShowMetadata(response)
            var result = item.copy(
                backdrop = item.backdrop ?: show.backdrop,
                showTitle = item.showTitle ?: show.title,
            ).inheritMediaOrigin(show)
            val seasonNumber = item.seasonNumber
            if (seasonNumber != null) {
                val seasons = rows(request("/libraries/${item.libraryId}/shows/$showId/seasons?platform=mobile", responseLimit = 2L * 1024 * 1024, spoiler = item.isSpoiler))
                val seasonId = seasons.firstOrNull { row ->
                    (row.numberOrNull("season_number") ?: row.numberOrNull("index_")) == seasonNumber
                }?.intOrNull("id")
                if (seasonId != null) {
                    var offset = 0
                    for (page in 0 until 5) {
                        val batch = rows(request("/libraries/${item.libraryId}/shows/$showId/seasons/$seasonId/episodes?limit=100&offset=$offset",
                            responseLimit = 4L * 1024 * 1024, spoiler = item.isSpoiler))
                        val match = batch.firstOrNull { it.intOrNull("id") == item.id }
                            ?: item.episodeNumber?.let { number -> batch.firstOrNull {
                                it.numberOrNull("episode_number") == number &&
                                    (it.numberOrNull("season_number") ?: seasonNumber) == seasonNumber
                            } }
                        if (match != null) {
                            val parsed = parseMedia(match, item.libraryId, "episode", result)
                            result = parsed.copy(id = item.id, libraryId = item.libraryId, type = item.type,
                                viewItemId = item.viewItemId ?: parsed.viewItemId, showId = showId,
                                poster = item.poster ?: parsed.poster,
                                playbackPartId = if (parsed.id == item.id &&
                                    parsed.viewItemId == (item.viewItemId ?: parsed.viewItemId)) parsed.playbackPartId else item.playbackPartId)
                            break
                        }
                        if (batch.size < 100) break
                        offset += batch.size
                    }
                }
            }
            result.copy(summary = result.summary.ifBlank { show.summary })
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            item
        }
    }

    /** Refresh history without redownloading a View's entire catalog or resolving playback files. */
    suspend fun refreshVisibleProgress(items: List<MediaItem>): List<MediaItem> {
        val account = token?.takeIf { it.isNotBlank() } ?: throw ApiException("로그인이 필요합니다.", 401)
        val targets = items.filter { it.playable && !it.localResumeOnly && it.id > 0 && it.libraryId > 0 }
            .distinctBy { listOf(it.libraryId, it.id, it.type, it.viewItemId, it.isSpoiler) }.take(100)
        val identity = spoilerKey()
        val grant = if (targets.any { it.isSpoiler }) spoilerGrant()
            ?: throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403) else null
        fun validate() {
            if (token != account) throw CancellationException("시청 기록 조회 계정이 변경되었습니다.")
            if (grant != null && (spoilerKey() != identity || !SpoilerAccessRegistry.isCurrent(identity, grant)))
                throw CancellationException("시청 기록 조회 권한이 변경되었습니다.")
        }
        return withContext(Dispatchers.Default) {
            currentCoroutineContext().ensureActive(); validate()
            val updated = withProgress(targets, expectedToken = account, spoilerToken = grant?.token, validate = ::validate)
            currentCoroutineContext().ensureActive(); validate()
            updated
        }
    }

    private suspend fun withProgress(item: MediaItem): MediaItem {
        return withProgress(listOf(item)).single()
    }

    /** Browse rows have no watch-history join; refresh only the visible playable items. */
    private suspend fun withProgress(items: List<MediaItem>, expectedToken: String? = null,
        spoilerToken: String? = null, startupRead: Boolean = false, validate: () -> Unit = {}): List<MediaItem> {
        val updates = mutableMapOf<Triple<Int, Boolean, Int>, JSONObject>()
        val unavailable = mutableSetOf<Triple<Int, Boolean, Int>>()
        items.filter { it.playable }.groupBy { it.libraryId to it.isSpoiler }.forEach { (context, group) ->
            val (viewId, privateCatalog) = context
            group.map { it.id }.distinct().chunked(100).forEach batch@{ ids ->
                currentCoroutineContext().ensureActive(); validate()
                val value = try {
                    request("/playback/progress?item_ids=${ids.joinToString(",")}&library_view_id=$viewId", spoiler = privateCatalog,
                        expectedToken = expectedToken, spoilerToken = spoilerToken, startupRead = startupRead,
                        failFastAuthorization = startupRead)
                } catch (error: ApiException) {
                    currentCoroutineContext().ensureActive(); validate()
                    if (!error.isEpisodeIdentityFailure()) throw error
                    // A failed optional batch is unknown, not an authoritative
                    // empty watch history. Other successful batches still apply.
                    ids.forEach { unavailable += Triple(viewId, privateCatalog, it) }
                    return@batch
                }
                currentCoroutineContext().ensureActive(); validate()
                if (value !is JSONObject && value !is JSONArray) throw ApiException("시청 기록 응답 형식이 올바르지 않습니다.")
                ids.forEach { id -> progressFor(value, id)?.let { updates[Triple(viewId, privateCatalog, id)] = it } }
            }
        }
        return items.map { item ->
            val key = Triple(item.libraryId, item.isSpoiler, item.id)
            if (!item.playable || key in unavailable) item else {
                val progress = updates[key]
                val watched = progress?.watchedState() ?: false
                item.copy(
                    watched = watched,
                    resumeMs = if (watched) 0 else progress?.optLong("position_ms")?.coerceAtLeast(0) ?: 0,
                    durationMs = item.durationMs.takeIf { it > 0 } ?: progress?.optLong("duration_ms")?.coerceAtLeast(0) ?: 0,
                    watchState = when {
                        watched -> MediaWatchState.WATCHED
                        (progress?.optLong("position_ms") ?: 0) > 0 -> MediaWatchState.IN_PROGRESS
                        else -> MediaWatchState.UNWATCHED
                    },
                )
            }
        }
    }

    /** Only a reported episode identity failure in optional browse enrichment. */
    private fun ApiException.isEpisodeIdentityFailure(): Boolean {
        if (status !in setOf(400, 404, 409, 422, 500)) return false
        return message?.trim()?.removeSuffix(".")?.trim() in setOf(
            "에피소드 정체성을 확인할 수 없습니다",
            "에피소드의 정체성을 확인할 수 없습니다",
            "에피소의 정체성을 확인할 수 없습니다",
        )
    }

    /** Display metadata only; do not create a session or probe every episode of a series. */
    suspend fun detailFileInfo(item: MediaItem, selectedPartId: Int? = null): List<MediaFileInfo> {
        if (!item.playable || item.id <= 0 || item.libraryId <= 0 || item.viewItemId?.let { it > 0 } != true ||
            (selectedPartId != null && selectedPartId <= 0)) throw ApiException("파일 정보를 확인할 영화 또는 회차를 선택하세요.")
        val account = token?.takeIf { it.isNotBlank() } ?: throw ApiException("로그인이 필요합니다.", 401)
        val identity = spoilerKey()
        val grant = if (item.isSpoiler) spoilerGrant()
            ?: throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403) else null
        fun validate() {
            if (token != account) throw ApiException("로그인 정보가 변경되었습니다. 다시 여세요.", 401)
            if (item.isSpoiler && (spoilerKey() != identity || grant == null || !SpoilerAccessRegistry.isCurrent(identity, grant)))
                throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
        }
        return withContext(Dispatchers.Default) {
            currentCoroutineContext().ensureActive(); validate()
            val resource = selectedPartId?.toString() ?: "item/${item.id}"
            val context = "library_view_id=${item.libraryId}&view_item_id=${item.viewItemId}"
            // Supplemental detail work stays in the catalog lane and never obtains a playback ticket.
            val info = mediaInfo("detail:${item.libraryId}:${item.viewItemId}:${item.id}:$resource",
                "/libraries/${item.libraryId}/media_info/$resource?$context", item.isSpoiler, validate = ::validate)
            currentCoroutineContext().ensureActive(); validate()
            val files = try {
                parseMediaFileInfo(info, item, selectedPartId)
            } catch (error: ApiException) {
                // A malformed response must be retryable, not retained as a two-minute error.
                mediaInfoCache.entries.removeAll { it.value.data === info }
                throw error
            }
            currentCoroutineContext().ensureActive(); validate()
            files
        }
    }

    /** Available source files supplied by Shyni; this never changes account transcode policy. */
    suspend fun versions(item: MediaItem, expectedToken: String? = null): List<MediaVersion> = withContext(Dispatchers.Default) {
        val response = try {
            request("/playback/versions", decisionBody(item), spoiler = item.isSpoiler, expectedToken = expectedToken)
        } catch (error: ApiException) {
            val knownFile = knownEpisodeFile(item)
            if (!error.isEpisodeIdentityFailure() || knownFile == null) throw error
            // This is existing browse metadata, not a grant to stream the file.
            // Playback still obtains a ticket through the same View's policy checks.
            return@withContext listOf(knownFile)
        }
        val options = rows(response, "options").mapNotNull(::parseVersion).distinctBy { it.partId }
        if (options.isNotEmpty()) return@withContext options
        listOfNotNull((response as? JSONObject)?.optJSONObject("source_info")?.let(::parseVersion))
    }

    private fun knownEpisodeFile(item: MediaItem): MediaVersion? {
        if (item.type != "episode" || item.id <= 0 || item.libraryId <= 0 ||
            item.viewItemId?.let { it > 0 } != true) return null
        val partId = (item.navigationPartId ?: item.playbackPartId)?.takeIf { it > 0 } ?: return null
        return MediaVersion(partId, "원본 파일 $partId", metadataItemId = item.id)
    }

    private fun parseVersion(row: JSONObject): MediaVersion? {
        val partId = row.intOrNull("part_id") ?: return null
        val resolution = row.stringOrNull("resolution_label") ?: row.stringOrNull("resolution")
        val videoCodec = row.stringOrNull("video_codec")
        val audioCodec = row.stringOrNull("audio_codec")
        val fileSize = row.optLong("file_size").takeIf { it > 0 }
        val bitrate = row.optLong("bitrate_bps").takeIf { it > 0 }
        val labels = listOfNotNull(
            resolution,
            videoCodec?.let { when (it.lowercase(java.util.Locale.ROOT)) { "h264", "avc" -> "H.264"; "h265", "hevc" -> "HEVC"; else -> it.uppercase(java.util.Locale.ROOT) } },
            audioCodec?.uppercase(java.util.Locale.ROOT),
            bitrate?.let { String.format(java.util.Locale.US, "%.1f Mbps", it / 1_000_000.0) },
            fileSize?.let { when {
                it >= 1_073_741_824L -> String.format(java.util.Locale.US, "%.2f GB", it / 1_073_741_824.0)
                it >= 1_048_576L -> String.format(java.util.Locale.US, "%.0f MB", it / 1_048_576.0)
                it >= 1024L -> String.format(java.util.Locale.US, "%.0f KB", it / 1024.0)
                else -> "$it B"
            } },
            if (row.optBoolean("dubbed")) "더빙" else null,
        )
        return MediaVersion(partId, labels.joinToString(" · ").ifBlank { "원본 파일 $partId" },
            resolution, videoCodec, audioCodec, fileSize, bitrate, row.intOrNull("metadata_item_id"))
    }

    /** Explicit user state is separate from the player's server-judged completion reports. */
    suspend fun setWatched(item: MediaItem, watched: Boolean): Unit = withContext(Dispatchers.Default) {
        val versionResponse = try {
            request("/playback/versions", decisionBody(item), spoiler = item.isSpoiler).objectValue()
        } catch (error: ApiException) {
            val knownFile = knownEpisodeFile(item)
            if (!error.isEpisodeIdentityFailure() || knownFile == null) throw error
            // The server checks ownership of this exact part in the supplied View.
            setPartWatched(item, item.id, knownFile.partId, watched)
            return@withContext
        }
        // A View may expose several physical versions. The watch-state endpoint checks
        // exact part ownership, while its history is canonical across source versions.
        val candidates = rows(versionResponse, "options") + listOfNotNull(versionResponse.optJSONObject("source_info"))
        data class WatchedPart(val metadataId: Int, val partId: Int, val row: JSONObject)
        fun integer(row: JSONObject, key: String): Int? = runCatching {
            val raw = row.opt(key)
            if (raw !is Number && raw !is String) return@runCatching null
            java.math.BigDecimal(raw.toString()).intValueExact()
        }.getOrNull()
        fun valid(row: JSONObject): WatchedPart? {
            val metadataId = integer(row, "metadata_item_id") ?: return null
            val partId = integer(row, "part_id") ?: return null
            if (metadataId <= 0 || partId <= 0) return null
            return WatchedPart(metadataId, partId, row)
        }
        val physical = candidates.mapNotNull(::valid)
        val contradictoryParts = physical.groupBy { it.partId }.filterValues {
            it.map { option -> option.metadataId }.distinct().size > 1
        }.keys
        val unambiguous = physical.filter { it.partId !in contradictoryParts }
        fun eligibleFallback(option: WatchedPart): Boolean = when (item.type) {
            // playback/versions resolves the authorized movie's source-version pool.
            "movie" -> true
            "episode" -> item.seasonNumber != null && item.episodeNumber != null &&
                item.seasonNumber >= 0 && item.episodeNumber >= 0 &&
                integer(option.row, "season_number") == item.seasonNumber &&
                integer(option.row, "episode_number") == item.episodeNumber &&
                unambiguous.filter { it.metadataId == option.metadataId && it.partId == option.partId }.none {
                    val season = integer(it.row, "season_number")
                    val episode = integer(it.row, "episode_number")
                    (season != null && season != item.seasonNumber) || (episode != null && episode != item.episodeNumber)
                }
            else -> false
        }
        val exact = unambiguous.firstOrNull { it.metadataId == item.id }
        val source = versionResponse.optJSONObject("source_info")?.let(::valid)?.takeIf {
            it.partId !in contradictoryParts && eligibleFallback(it)
        }
        val fallback = unambiguous.filter(::eligibleFallback).distinctBy { it.metadataId to it.partId }.singleOrNull()
        val target = exact ?: source ?: fallback
            ?: throw ApiException("시청 상태를 변경할 파일을 찾을 수 없습니다. 목록을 새로고침해 주세요.")
        setPartWatched(item, target.metadataId, target.partId, watched)
    }

    private suspend fun setPartWatched(item: MediaItem, metadataId: Int, partId: Int, watched: Boolean) {
        val result = request("/continue-watching/$metadataId/watch-state", JSONObject().apply {
            put("part_id", partId); put("watched", watched)
            put("library_view_id", item.libraryId); put("view_item_id", item.viewItemId)
        }, method = "PUT", spoiler = item.isSpoiler).objectValue()
        if (!result.optBoolean("ok") || result.isNull("watched") || result.optBoolean("watched") != watched) {
            throw ApiException("시청 상태 변경을 확인하지 못했습니다. 새로고침해 주세요.")
        }
        clearBrowseCache()
    }

    /** Explicit completion uses the actual part's metadata ID, not a merged View's representative. */
    suspend fun markPlaybackWatched(spec: PlaybackSpec): Unit = withContext(Dispatchers.Default) {
        val file = physicalParts(partMediaInfo(spec, ShyniRequestLane.CONTROL)).singleOrNull { it.partId == spec.partId }
            ?: throw ApiException("현재 재생 파일의 콘텐츠를 확인할 수 없어 시청 완료를 저장하지 못했습니다.")
        val viewItemId = spec.viewItemId ?: spec.sourceItem?.takeIf { it.libraryId == spec.libraryId }?.viewItemId
            ?: throw ApiException("시청 완료를 저장할 View 항목 정보가 없습니다.")
        val result = request("/continue-watching/${file.metadataId}/watch-state", JSONObject().apply {
            put("part_id", spec.partId); put("watched", true)
            put("library_view_id", spec.libraryId); put("view_item_id", viewItemId)
        }, method = "PUT", spoiler = spec.sourceItem?.isSpoiler == true).objectValue()
        if (!result.optBoolean("ok") || result.booleanOrNull("watched") != true) {
            throw ApiException("시청 완료 저장을 확인하지 못했습니다.")
        }
        clearBrowseCache()
    }

    /** There is no public bulk endpoint: preflight all targets before bounded, per-episode writes. */
    suspend fun setCollectionWatched(item: MediaItem, watched: Boolean): List<MediaItem> = withContext(Dispatchers.Default) {
        if (item.type !in setOf("show", "tv", "season")) throw ApiException("시리즈 또는 시즌을 선택하세요.")
        val showId = if (item.type == "season") item.showId ?: throw ApiException("시리즈 정보를 찾을 수 없습니다.") else item.id
        val seasonNumber = if (item.type == "season") item.seasonNumber ?: rows(request(
            "/libraries/${item.libraryId}/shows/$showId/seasons?platform=mobile", responseLimit = 2L * 1024 * 1024,
            spoiler = item.isSpoiler)).firstOrNull { it.intOrNull("id") == item.id }?.let {
                it.numberOrNull("season_number") ?: it.numberOrNull("index_")
            } ?: throw ApiException("시즌 번호를 확인할 수 없습니다.") else null
        val catalog = rows(request("/libraries/${item.libraryId}/shows/$showId/episodes",
            responseLimit = 16L * 1024 * 1024, spoiler = item.isSpoiler), "items", "episodes")
            .map { parseMedia(it, item.libraryId, "episode").let { episode ->
                episode.copy(showId = showId, isSpoiler = item.isSpoiler,
                    viewItemId = episode.viewItemId ?: item.viewItemId)
            } }.filter { seasonNumber == null || it.seasonNumber == seasonNumber }
            .distinctBy { it.id to it.viewItemId }
        if (catalog.isEmpty()) throw ApiException("시청 상태를 변경할 회차가 없습니다.")
        if (catalog.size > 500) throw ApiException("한 번에 500회차까지만 시청 상태를 변경할 수 있습니다. 시즌별로 선택해 주세요.")
        if (catalog.any { !it.playable || it.id <= 0 || it.viewItemId == null }) {
            throw ApiException("일부 회차의 재생 문맥을 확인할 수 없어 시청 상태를 변경하지 않았습니다.")
        }
        val limit = Semaphore(3)
        val outcomes = coroutineScope { catalog.map { episode -> async {
            limit.withPermit {
                try { setWatched(episode, watched); null }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (failure: Exception) { failure }
            }
        } }.awaitAll() }
        val failures = outcomes.filterNotNull()
        if (failures.isNotEmpty()) {
            val succeeded = catalog.size - failures.size
            throw ApiException("${catalog.size}회차 중 ${succeeded}회차를 변경했습니다. 나머지는 저장하지 못했습니다. ${failures.first().message.orEmpty()}",
                (failures.first() as? ApiException)?.status ?: 0)
        }
        catalog.map { it.copy(watched = watched, resumeMs = 0) }
    }

    suspend fun playback(item: MediaItem, partId: Int? = null, deferSubtitles: Boolean = false,
        deferHlsTransport: Boolean = false, initialCellular480: Boolean = false): PlaybackSpec {
        // Capture authorization before the first dispatcher hop or network suspension.
        val accountToken = token
        val privateIdentity = if (item.isSpoiler) spoilerKey() else null
        val privateGrant = if (item.isSpoiler) spoilerGrant() else null
        suspend fun requireCurrentAuthorization() {
            currentCoroutineContext().ensureActive()
            if (accountToken != token) throw ApiException("로그인 정보가 변경되었습니다. 다시 재생해 주세요.", 401)
            if (item.isSpoiler && (privateIdentity == null || privateIdentity != spoilerKey() || privateGrant == null ||
                    !SpoilerAccessRegistry.isCurrent(privateIdentity, privateGrant))) {
                throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
            }
        }
        suspend fun <T> stage(label: String, block: suspend () -> T): T = try {
            requireCurrentAuthorization()
            block().also { requireCurrentAuthorization() }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (error: Exception) {
            throw ApiException("재생 준비 · $label: ${error.message ?: "요청을 처리하지 못했습니다."}",
                (error as? ApiException)?.status ?: 0).apply { initCause(error) }
        }
        val sessionId = UUID.randomUUID().toString()
        val originalPart = partId ?: item.navigationPartId
        val recoveryPart = (originalPart ?: item.playbackPartId)?.takeIf { it > 0 }
        val canRecoverExactFile = item.type == "episode" && item.id > 0 && item.libraryId > 0 &&
            item.viewItemId?.let { it > 0 } == true && recoveryPart != null
        val pinnedNeighbor = canRecoverExactFile && partId == null && item.showId?.let { it > 0 } == true &&
            item.episodeNumber != null && item.seasonNumber != null && item.navigationPartId == recoveryPart &&
            item.playbackPartId == recoveryPart

        // A catalogue part and the sole playable part can have different IDs. Only a
        // missing navigation pin can use a fresh, independently confirmed mapping.
        suspend fun refreshNeighborPart(): Int? {
            requireCurrentAuthorization()
            val versions = request("/playback/versions", decisionBody(item), spoiler = item.isSpoiler,
                responseLimit = 2L * 1024 * 1024, singleAttempt = true, expectedToken = accountToken,
                spoilerToken = privateGrant?.token, failFastAuthorization = true).objectValue()
            requireCurrentAuthorization()
            val options = versions.optJSONArray("options")
            val source = versions.optJSONObject("source_info")
            if ((!versions.isNull("options") && options == null) ||
                (!versions.isNull("source_info") && source == null)) return null
            val only = when (options?.length() ?: 0) {
                0 -> source
                1 -> options?.optJSONObject(0)
                else -> null
            } ?: return null
            val part = only.exactPositiveInt("part_id") ?: return null
            if (part == originalPart || only.exactPositiveInt("metadata_item_id") != item.id) return null
            return part.takeIf { listOfNotNull(versions, only, source).all { row ->
                row.matchesEpisodeSelection(item, part)
            } }
        }
        val preparedDecision: Triple<JSONObject, JSONObject, Int>? = stage("재생 방식 확인") {
            val requestBody = decisionBody(item, originalPart).put("client_session_id", sessionId)
            // Native decoders handle playback. Do not send an incomplete browser profile:
            // the server's video/container semantics for an audio-only profile are unknown.
            var replacement: Int? = null
            val response = try {
                request("/playback/decision", requestBody, spoiler = item.isSpoiler).objectValue()
            } catch (error: ApiException) {
                when {
                    canRecoverExactFile && error.isEpisodeIdentityFailure() -> null
                    pinnedNeighbor && error.status == 404 -> {
                        replacement = refreshNeighborPart() ?: throw error
                        request("/playback/decision", decisionBody(item).put("client_session_id", sessionId),
                            spoiler = item.isSpoiler, expectedToken = accountToken, spoilerToken = privateGrant?.token,
                            singleAttempt = true, failFastAuthorization = true).objectValue()
                    }
                    else -> throw error
                }
            } ?: return@stage null
            val source = response.optJSONObject("selected")
                ?: throw ApiException(response.stringOrNull("reason_text") ?: "재생할 수 있는 파일이 없습니다.")
            if (replacement != null && (response.exactPositiveInt("library_view_id") != item.libraryId ||
                response.exactPositiveInt("view_item_id") != item.viewItemId ||
                source.exactPositiveInt("part_id") != replacement ||
                !response.matchesEpisodeSelection(item, replacement) || !source.matchesEpisodeSelection(item, replacement)))
                throw ApiException("선택한 회차와 파일을 다시 확인해 주세요.", 403)
            val sourcePart = source.intOrNull("part_id") ?: throw ApiException("재생 파일 정보를 받지 못했습니다.")
            if (partId == null && item.navigationPartId != null && sourcePart != (replacement ?: item.navigationPartId)) {
                throw ApiException("선택한 재생 파일이 변경되었습니다. 목록을 다시 불러오세요.")
            }
            Triple(response, source, sourcePart)
        }
        val requestedPart = if (pinnedNeighbor) preparedDecision?.third ?: originalPart else originalPart
        val recovered: Triple<String, Int, Int>? = if (preparedDecision == null) stage("파일 재생 권한 복구") {
            // The tokenless ticket endpoint independently checks exact part membership,
            // the current View/private grant, stream policy and concurrent-stream limits.
            val response = request("/stream-ticket/$recoveryPart?library_view_id=${item.libraryId}&view_item_id=${item.viewItemId}",
                JSONObject(), spoiler = item.isSpoiler).objectValue()
            val boundView = response.exactPositiveInt("library_view_id")
            val boundItem = response.exactPositiveInt("view_item_id")
            if (boundView == null || boundView != item.libraryId || boundItem == null ||
                (response.has("part_id") && response.exactPositiveInt("part_id") != recoveryPart)) {
                throw ApiException("파일 재생 권한의 라이브러리 항목 정보가 일치하지 않습니다.", 403)
            }
            val authorizedTicket = response.stringOrNull("ticket") ?: throw ApiException("재생 티켓을 받지 못했습니다.")
            Triple(authorizedTicket, boundView, boundItem)
        } else null
        val decision = preparedDecision?.first
        val selected = preparedDecision?.second
        val selectedPart = preparedDecision?.third ?: recoveryPart!!
        var context = decision?.stringOrNull("playback_context_token")
        val viewId = recovered?.second ?: decision?.intOrNull("library_view_id") ?: item.libraryId
        val viewItemId = recovered?.third ?: decision?.intOrNull("view_item_id") ?: item.viewItemId
        // On a fresh cellular launch this exact part will need a 480p video ticket.
        // Issue it alongside progress instead of first minting an unused original
        // ticket. Subtitles obtain their own original grant after the first frame.
        val cellularAudio = if (initialCellular480 && deferHlsTransport && deferSubtitles &&
            item.type == "episode" && item.playable && !item.isSpoiler && !context.isNullOrBlank() &&
            decision?.stringOrNull("decision") == "direct_play" && decision.isNull("transcode") &&
            (decision.isNull("playback_source") || decision.optJSONObject("playback_source")?.stringOrNull("status") == "proxy") &&
            selectedPart > 0 && item.id > 0 &&
            decision.exactPositiveInt("library_view_id") == item.libraryId && item.viewItemId != null &&
            decision.exactPositiveInt("view_item_id") == item.viewItemId &&
            (requestedPart == null || selectedPart == requestedPart)) decision.hlsDataSaverAudioIndex() else null
        val transcode = cellularAudio?.let { index ->
            JSONObject().put("mode", "video").put("max_height", 480).put("audio_stream_index", index)
        } ?: decision?.optJSONObject("transcode")
        val proposedMode = transcode?.stringOrNull("mode")
        // MPV supports the original legacy formats. Browser-oriented remuxing can discard
        // VC-1 video and leave an audio-only stream. Obtain the same original-file ticket
        // used by the explicit Original action; all server authorization still applies.
        val nativeOriginal = cellularAudio == null && preferNativeOriginal(proposedMode, selected?.stringOrNull("container"),
            selected?.stringOrNull("video_codec"), selected?.stringOrNull("audio_codec"))
        val mode = proposedMode.takeUnless { nativeOriginal }
        val initialCloud = if (mode == null && decision?.stringOrNull("decision") == "direct_play" && !item.isSpoiler)
            decision.optJSONObject("playback_source")?.takeIf { it.optString("status") in setOf("ready", "preparing") }?.let { body ->
                stage("클라우드 재생 정보 확인") {
                    val advertised = decision.optJSONObject("cloud_direct")
                    try {
                        parseCloudPlaybackBundle(body, origin, selectedPart,
                            cloudAuthorizationScope(item.id, viewId, viewItemId, selectedPart, sessionId), accountToken ?: "",
                            providerHint = advertised?.stringOrNull("provider"),
                            expectedAsset = advertised?.optJSONObject("asset")?.let { cloudAsset(it, selectedPart) })
                    } catch (error: ApiException) {
                        if (error.status != 502) throw error
                        // No cloud bytes have been accepted. A missing/invalid optional asset
                        // disables cloud delivery, while the normal scoped ticket still authorizes proxy playback.
                        null
                    }
                }
            } else null
        initialCloud?.contextToken?.let { context = it }
        val contextParameters = stage("재생 방식 확인") { contextQuery(context, viewId, viewItemId) }
        val ticketPath = if (mode != null) "/playback/transcode-ticket/$selectedPart?$contextParameters&mode=${encode(mode)}"
            else "/stream-ticket/$selectedPart?$contextParameters"
        // The decision authorizes these account/View-scoped reads independently of ticket issuance.
        // Recovery has already validated its exact-file ticket before reaching this scope.
        val (ticket, subs, progressObservation) = withContext(Dispatchers.Default) { coroutineScope {
            // Enqueue the mandatory media ticket first on this same dispatcher. Two slow metadata
            // reads must not occupy both playback slots while their required ticket stays queued.
            val mediaTicket = async(start = CoroutineStart.UNDISPATCHED) {
                initialCloud?.streamTicket ?: recovered?.first ?: stage("재생 티켓 발급") {
                    val grant = request(ticketPath, JSONObject(), spoiler = item.isSpoiler, expectedToken = accountToken).objectValue()
                    if (cellularAudio != null && (grant.stringOrNull("mode") != "video" ||
                            grant.exactPositiveInt("library_view_id") != viewId ||
                            grant.exactPositiveInt("view_item_id") != viewItemId ||
                            (grant.has("part_id") && grant.exactPositiveInt("part_id") != selectedPart))) {
                        throw ApiException("480p 변환의 파일과 재생 권한을 확인하지 못했습니다.", 403)
                    }
                    grant.stringOrNull("ticket") ?: throw ApiException("재생 티켓을 받지 못했습니다.")
                }
            }
            val originalSubtitleTicket = if (deferSubtitles) null else if (mode == null) mediaTicket else async(start = CoroutineStart.UNDISPATCHED) {
                stage("자막 티켓 발급") {
                    request("/stream-ticket/$selectedPart?$contextParameters", JSONObject(), spoiler = item.isSpoiler).objectValue()
                        .stringOrNull("ticket") ?: throw ApiException("자막 재생 티켓을 받지 못했습니다.")
                }
            }
            val subtitleRows = if (deferSubtitles) null else async(start = CoroutineStart.UNDISPATCHED) {
                stage("자막 정보 조회") {
                    rows(request("/subtitles/$selectedPart?$contextParameters", spoiler = item.isSpoiler), "subtitles")
                }
            }
            val playbackProgress = async(start = CoroutineStart.UNDISPATCHED) {
                stage("이어보기 위치 조회") {
                    try {
                        // Resume data improves the card's existing position, but must not
                        // hold an already authorized stream behind the API's 45s read timeout.
                        // Include dispatcher queueing and cancel the real HTTP call at expiry.
                        withTimeout(PLAYBACK_PROGRESS_BUDGET_MS) {
                            val response = request("/playback/progress?item_ids=${item.id}&library_view_id=$viewId", spoiler = item.isSpoiler,
                                lane = ShyniRequestLane.PLAYBACK, singleAttempt = true,
                                expectedToken = accountToken, failFastAuthorization = true)
                            progressFor(response, item.id) to multipartProgressRevision(response, item.id, viewId, viewItemId)
                        }
                    } catch (_: TimeoutCancellationException) {
                        // An outer cancellation, changed account or revoked private grant
                        // must not become a successful fallback to the card's saved state.
                        requireCurrentAuthorization()
                        null to null
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: ApiException) {
                        // A selected decision (or recovered ticket) already authorizes this source.
                        // Only unavailable optional history may fall back; access denials,
                        // malformed responses and unrelated identity failures remain errors.
                        requireCurrentAuthorization()
                        val transient = error.status in setOf(408, 429, 500, 502, 503, 504) ||
                            (error.status == 0 && error.cause is IOException && error.cause !is javax.net.ssl.SSLException)
                        if (!error.isEpisodeIdentityFailure() && !transient) throw error
                        null to null
                    } catch (error: IOException) {
                        requireCurrentAuthorization()
                        if (error is javax.net.ssl.SSLException) throw error
                        null to null
                    }
                }
            }
            val authorizedTicket = mediaTicket.await()
            val subtitles = if (deferSubtitles) emptyList() else {
                val subtitleTicket = originalSubtitleTicket!!.await()
                val listedSubtitles = subtitleRows!!.await()
                stage("자막 정보 조회") {
                    listedSubtitles.mapNotNull { subtitleTrack(it, subtitleTicket, contextParameters) }
                        .map { progressiveSubtitle(it, mode != null) }
                }
            }
            Triple(authorizedTicket, subtitles, playbackProgress.await())
        } }
        val progress = progressObservation.first
        val streamUrl = if (mode != null) {
            val parameters = mutableListOf("ticket=${encode(ticket)}", "mode=${encode(mode)}",
                "client_session_id=${encode(sessionId)}")
            transcode?.intOrNull("max_height")?.let { parameters += "max_height=$it" }
            if (transcode != null && !transcode.isNull("audio_stream_index")) parameters += "audio_stream_index=${transcode.optInt("audio_stream_index")}"
            absoluteUrl("/transcode/$selectedPart?${parameters.joinToString("&")}")
        } else initialCloud?.source?.mediaUrl ?: absoluteUrl("/stream/$selectedPart?ticket=${encode(ticket)}")
        stage("재생 권한 확인") { requireCurrentAuthorization() }
        val duration = selected?.optLong("duration_ms")?.takeIf { it > 0 }
            ?: selected?.optDouble("duration_sec", 0.0)?.times(1000)?.toLong()?.takeIf { it > 0 }
            ?: progress?.optLong("duration_ms")?.takeIf { it > 0 } ?: item.durationMs
        // Progress is for a physical part, not just a shared movie/episode identity.
        // Never apply CD2's saved time to CD1 (or vice versa).
        val historyPart = progress?.intOrNull("part_id") ?: item.playbackPartId
        val invalidHistoryPart = progress?.let { !it.isNull("part_id") && it.intOrNull("part_id")?.takeIf { id -> id > 0 } == null } == true
        val resume = if (invalidHistoryPart || (historyPart != null && historyPart != selectedPart)) 0L
            else progress?.optLong("position_ms")?.coerceAtLeast(0) ?: item.resumeMs
        val effectiveResume = if ((progress?.watchedState() ?: item.watched) || (duration > 0 && resume >= duration)) 0L else resume
        val hls = if (!deferHlsTransport && mode in SHYNI_HLS_VIDEO_MODES) startHlsPlayback(selectedPart, mode!!,
            transcode?.intOrNull("max_height"), effectiveResume, transcode?.indexOrNull("audio_stream_index"),
            sessionId, ticket, requireAuthorization = ::requireCurrentAuthorization) else null
        val prepared = PlaybackSpec(item.title, hls?.url ?: streamUrl,
            initialCloud?.source?.takeIf { it.status == "ready" }?.mediaHeaders.orEmpty(), item.id, viewId, selectedPart,
            effectiveResume,
            duration, subs, sessionId, context, viewItemId,
            if (cellularAudio != null) "video_transcode" else if (nativeOriginal || recovered != null) "direct_play"
                else decision?.stringOrNull("decision"),
            decision?.optJSONObject("client_playback_hints")?.optBoolean("prefer_software_decode") == true,
            selectedAudioStreamIndex = decision?.indexOrNull("selected_audio_stream_index"),
            selectedAudioStreamOrdinal = if (mode != null) 0 else decision?.indexOrNull("selected_audio_stream_ordinal"),
            selectedAudioLanguage = decision?.stringOrNull("selected_audio_language"),
            selectedAudioCodec = selected?.stringOrNull("audio_codec"),
            selectedSubtitleId = decision?.optJSONObject("subtitle")?.intOrNull("id"),
            embeddedTextHint = decision?.optJSONObject("subtitle")?.takeIf {
                it.stringOrNull("source") == "embedded" && it.exactNonNegativeInt("stream_index") != null &&
                    it.stringOrNull("format")?.lowercase() in setOf("srt", "subrip", "webvtt", "vtt")
            }?.exactPositiveInt("id"),
            requestedPartId = requestedPart,
            conversionHeight = if (mode == "video") transcode?.intOrNull("max_height") else null,
            streamStartPositionMs = hls?.startMs ?: 0,
            sourceItem = item.copy(libraryId = viewId, viewItemId = viewItemId, durationMs = duration,
                resolutionLabel = selected?.sourceHeight()?.let { mediaResolutionLabel(it.toString()) } ?: item.resolutionLabel,
                resumeMs = effectiveResume, watched = progress?.watchedState() ?: item.watched, markers = emptyList(),
                navigationPartId = requestedPart, playbackPartId = when {
                    recovered != null || requestedPart != originalPart -> selectedPart
                    viewId == item.libraryId && viewItemId == item.viewItemId -> item.playbackPartId
                    else -> null
                }),
            markers = PlaybackMarker.parse(JSONArray(item.markers.map { it.asJson() }), duration),
            subtitlesPending = deferSubtitles,
            sourceContainer = selected?.stringOrNull("container"),
            sourceVideoCodec = selected?.stringOrNull("video_codec"),
            hlsDataSaverAudioIndex = decision?.hlsDataSaverAudioIndex(),
            cloudSource = initialCloud?.source, serverStreamTicket = ticket.takeIf { mode == null },
            cloudOriginalAvailable = initialCloud != null,
            cloudOriginalAsset = initialCloud?.source?.asset,
            multipartServerRevision = progressObservation.second,
            multipartServerPartId = if (progressObservation.second != null) progress?.intOrNull("part_id")?.takeIf { it > 0 } else null,
            hlsSessionId = hls?.id, hlsMode = mode.takeIf { hls != null }, hlsSegmentFormat = hls?.segmentFormat,
            hlsIdleTtlSeconds = hls?.idleTtlSeconds ?: 90)
        return if (deferHlsTransport && mode in SHYNI_HLS_VIDEO_MODES) prepared.copy(
            pendingHlsTransport = PendingHlsTransport(this, prepared, mode!!, transcode?.intOrNull("max_height"),
                transcode?.indexOrNull("audio_stream_index"), ticket, ::requireCurrentAuthorization)) else prepared
    }

    /** Start only the final transport after part, restart/resume and network quality have settled. */
    suspend fun preparePlaybackTransport(current: PlaybackSpec): PlaybackSpec {
        val pending = current.pendingHlsTransport ?: return current
        return withHlsResultHandoff {
            if (pending.owner !== this || !pending.matches(current)) {
                throw ApiException("재생 준비의 파일 또는 로그인 정보가 변경되었습니다.", 403)
            }
            pending.authorize()
            val position = current.resumeMs.coerceAtLeast(0).let {
                if (current.durationMs > 0) it.coerceAtMost(current.durationMs) else it
            }
            val requireDataSaverHls = pending.mode == "video" && pending.source.usesHlsDataSaver(pending.height, pending.audioIndex)
            val hls = startHlsPlayback(current.partId, pending.mode, pending.height, position, pending.audioIndex,
                current.sessionId ?: throw ApiException("재생 세션 정보가 없습니다."), pending.ticket,
                subtitleId = pending.source.embeddedTextHint?.takeIf { pending.mode == "video" &&
                    pending.height == 480 && it == pending.source.selectedSubtitleId },
                requireAuthorization = pending.authorize)
            if (requireDataSaverHls && hls == null) throw ApiException("서버에서 480p HLS 변환을 시작하지 못했습니다.")
            current.copy(url = hls?.url ?: current.url.toHttpUrl().newBuilder()
                .setQueryParameter("start_ms", position.toString()).build().toString(),
                resumeMs = position, streamStartPositionMs = position,
                sourceItem = current.sourceItem?.copy(resumeMs = position), pendingHlsTransport = null,
                hlsSessionId = hls?.id, hlsMode = pending.mode.takeIf { hls != null },
                hlsSubtitleId = hls?.subtitleId,
                hlsSegmentFormat = hls?.segmentFormat, hlsIdleTtlSeconds = hls?.idleTtlSeconds ?: 90)
        }
    }

    /** Load subtitles for the exact source already authorized by playback(). */
    suspend fun playbackSubtitles(current: PlaybackSpec): List<SubtitleTrack> =
        inspectPlaybackSubtitles(current, requirePending = true).tracks

    internal fun subtitlePreviewPlaylist(current: PlaybackSpec, track: SubtitleTrack): HttpUrl? {
        if (track.id != current.hlsSubtitleId || current.subtitles.singleOrNull { it.id == track.id } != track ||
            !track.isConvertedEmbeddedText()) return null
        return shyniHlsControlUrl(current, origin, close = false)?.newBuilder()
            ?.encodedPath("/transcode/hls/${current.hlsSessionId}/index_vtt.m3u8")?.build()
    }

    private fun SubtitleTrack.isConvertedEmbeddedText() = source == "external" &&
        format in setOf("srt", "subrip", "webvtt", "vtt") && fallbackUrl == null &&
        runCatching { url.toHttpUrl().let { sameOrigin(it) && it.encodedPath == "/subtitles/track/$id.vtt" } }.getOrDefault(false)

    private fun cloudAuthorizationScope(item: Int, library: Int, viewItem: Int?, part: Int, session: String?): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest("${spoilerKey()}:$item:$library:$viewItem:$part:$session".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun requireCloudAuthorization(spec: PlaybackSpec) {
        val cloud = spec.cloudSource ?: throw ApiException("클라우드 재생 정보가 없습니다.", 409)
        val item = spec.sourceItem
        if (token.isNullOrBlank() || cloud.authorizationScope != cloudAuthorizationScope(spec.itemId, spec.libraryId,
                spec.viewItemId, spec.partId, spec.sessionId)) throw ApiException("로그인 또는 재생 정보가 변경되었습니다.", 401)
        if (item == null || item.isSpoiler || item.id != spec.itemId || item.libraryId != spec.libraryId ||
            item.viewItemId != spec.viewItemId || spec.isServerConversion || spec.sessionId.isNullOrBlank() ||
            spec.serverStreamTicket.isNullOrBlank() || spec.partId <= 0 || spec.libraryId <= 0 || spec.viewItemId == null ||
            cloud.asset.id != "part-${spec.partId}" || spec.url != cloud.mediaUrl ||
            spec.headers != cloud.mediaHeaders.takeIf { cloud.status == "ready" }.orEmpty()) {
            throw ApiException("클라우드 재생의 파일 또는 권한 정보가 일치하지 않습니다.", 403)
        }
        if (cloud.status == "ready") {
            cloudMediaUrl(spec.url, origin)
            cloudHeaders(JSONObject(spec.headers), token)
        }
        else {
            val url = resolve(spec.url)
            if (!sameOrigin(url) || url.encodedPath != "/stream/${spec.partId}" ||
                url.queryParameter("ticket") != spec.serverStreamTicket) throw ApiException("원본 재생 주소가 일치하지 않습니다.", 403)
        }
    }

    private fun applyCloudBundle(current: PlaybackSpec, bundle: CloudPlaybackBundle): PlaybackSpec {
        requireCloudAuthorization(current)
        val context = bundle.contextToken ?: current.progressToken
        fun subtitleUrl(value: String): String {
            val url = runCatching { resolve(value) }.getOrNull() ?: return value
            if (!sameOrigin(url) || !url.encodedPath.startsWith("/subtitles/") || url.queryParameter("ticket") == null) return value
            return url.newBuilder().setQueryParameter("ticket", bundle.streamTicket).apply {
                if (url.queryParameter("playback_context_token") != null && context != null)
                    setQueryParameter("playback_context_token", context)
            }.build().toString()
        }
        return current.copy(url = bundle.source.mediaUrl,
            headers = bundle.source.mediaHeaders.takeIf { bundle.source.status == "ready" }.orEmpty(),
            cloudSource = bundle.source, serverStreamTicket = bundle.streamTicket, progressToken = context,
            subtitles = current.subtitles.map { it.copy(url = subtitleUrl(it.url), fallbackUrl = it.fallbackUrl?.let(::subtitleUrl)) })
            .also(::requireCloudAuthorization)
    }

    /** Apply credentials to the latest UI state, never restore metadata captured before an async refresh. */
    fun mergeCurrentCloudPlayback(current: PlaybackSpec, ready: PlaybackSpec): PlaybackSpec {
        requireCloudAuthorization(current)
        requireCloudAuthorization(ready)
        val source = current.cloudSource!!
        val updated = ready.cloudSource!!
        if (!ready.isCloudDirect || current.itemId != ready.itemId || current.libraryId != ready.libraryId ||
            current.viewItemId != ready.viewItemId || current.partId != ready.partId || current.sessionId != ready.sessionId ||
            source.authorizationScope != updated.authorizationScope || source.asset != updated.asset || source.provider != updated.provider) {
            throw ApiException("클라우드 갱신의 재생 파일 또는 권한 정보가 변경되었습니다.", 403)
        }
        return applyCloudBundle(current, CloudPlaybackBundle(updated, ready.serverStreamTicket!!, ready.progressToken))
    }

    /** A single authenticated subscription. Cancellation closes the socket; failures never poll or reauthorize. */
    suspend fun awaitCloudPlayback(current: PlaybackSpec): PlaybackSpec? {
        requireCloudAuthorization(current)
        val initial = current.cloudSource!!
        if (initial.status == "ready") return current
        val account = token!!
        val bearer = if (account.startsWith("cookie:")) account.removePrefix("cookie:").split(';')
            .map { it.trim().split('=', limit = 2) }.singleOrNull { it.size == 2 && it[0] in setOf("shyni_session", "session") }?.get(1)
            ?: throw ApiException("현재 로그인 방식의 클라우드 준비 알림을 확인할 수 없습니다.", 401) else account
        return withTimeout(610_000) {
            suspendCancellableCoroutine { continuation ->
                val socket = java.util.concurrent.atomic.AtomicReference<WebSocket?>()
                val terminal = java.util.concurrent.atomic.AtomicBoolean()
                fun finish(value: PlaybackSpec?, failure: Throwable? = null) {
                    if (!terminal.compareAndSet(false, true)) return
                    socket.get()?.close(1000, null)
                    if (!continuation.isActive) return
                    if (failure == null) continuation.resume(value) else continuation.resumeWithException(failure)
                }
                continuation.invokeOnCancellation { terminal.set(true); socket.get()?.cancel() }
                val listener = object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        try {
                            requireCloudAuthorization(current)
                            if (terminal.get() || !continuation.isActive) { webSocket.cancel(); return }
                            val message = JSONObject().put("token", bearer).put("device_id", deviceId)
                                .put("part_id", current.partId).put("library_view_id", current.libraryId)
                                .put("view_item_id", current.viewItemId).put("credential_generation", initial.credentialGeneration)
                            if (!webSocket.send(message.toString())) finish(null, ApiException("클라우드 준비 연결에 실패했습니다."))
                        } catch (failure: Exception) { finish(null, if (failure is ApiException) failure else
                            ApiException("클라우드 준비 응답이 올바르지 않습니다.", 502)) }
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (terminal.get() || !continuation.isActive) return
                        try {
                            requireCloudAuthorization(current)
                            if (text.length > 131_072) throw ApiException("클라우드 준비 응답이 너무 큽니다.", 502)
                            val envelope = JSONObject(text)
                            if (envelope.optString("type") == "keepalive") return
                            if (envelope.optString("type") != "source") throw ApiException("클라우드 준비 응답이 올바르지 않습니다.", 502)
                            val body = envelope.optJSONObject("source") ?: throw ApiException("클라우드 준비 응답이 없습니다.", 502)
                            if (body.optString("status") == "unavailable") { finish(null); return }
                            if (envelope.intOrNull("part_id") != current.partId || body.optString("status") != "ready")
                                throw ApiException("클라우드 재생 파일이 변경되었습니다.", 502)
                            val bundle = parseCloudPlaybackBundle(body, origin, current.partId, initial.authorizationScope, account,
                                previous = initial, expectedAsset = initial.asset)
                            envelope.stringOrNull("new_url")?.let { if (it != bundle.source.mediaUrl)
                                throw ApiException("클라우드 재생 주소가 일치하지 않습니다.", 502) }
                            finish(applyCloudBundle(current, bundle))
                        } catch (failure: Exception) { finish(null, if (failure is ApiException) failure else
                            ApiException("클라우드 준비 응답이 올바르지 않습니다.", 502)) }
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                        finish(null, ApiException("클라우드 준비 연결이 종료되었습니다.", response?.code ?: 0))
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, null)
                        if (!terminal.get()) finish(null, ApiException("클라우드 준비 연결이 종료되었습니다.", when (code) {
                            4401 -> 401; 4403 -> 403; else -> 0
                        }))
                    }
                }
                try {
                    val opened = client.newWebSocket(Request.Builder().url(origin.newBuilder()
                        .encodedPath("/ws/playback/cloud-source").build()).build(), listener)
                    socket.set(opened)
                    if (terminal.get() || !continuation.isActive) opened.cancel()
                } catch (_: Exception) { finish(null, ApiException("클라우드 준비 연결을 열지 못했습니다.")) }
            }
        }
    }

    /** Refresh a prepared copy once. 401/403/409 are returned unchanged, never retried as a fresh grant. */
    suspend fun refreshCloudPlayback(current: PlaybackSpec, reason: String = "scheduled",
        upstreamStatus: Int? = null, upstreamError: String? = null): PlaybackSpec {
        requireCloudAuthorization(current)
        val cloud = current.cloudSource!!
        if (cloud.status != "ready") throw ApiException("클라우드 원본이 아직 준비되지 않았습니다.", 409)
        if (reason !in setOf("scheduled", "resume", "context_expiring", "auth_error")) throw ApiException("잘못된 클라우드 갱신 요청입니다.", 400)
        if (reason == "auth_error" && (cloud.provider != "gdrive" || upstreamStatus !in setOf(401, 403) ||
                (upstreamStatus == 403 && upstreamError !in CLOUD_AUTH_ERRORS))) throw ApiException("인증 오류로 확인되지 않은 요청입니다.", 400)
        val account = token!!
        val body = JSONObject().put("library_view_id", current.libraryId).put("view_item_id", current.viewItemId)
            .put("reason", reason).put("credential_generation", cloud.credentialGeneration)
        if (System.currentTimeMillis() < cloud.contextExpiresAtMs) body.put("playback_context_token", current.progressToken)
        if (reason == "auth_error") body.put("upstream_status", upstreamStatus).put("upstream_error", upstreamError)
        val raw = request("/playback/cloud-direct/${current.partId}/refresh", body, singleAttempt = true,
            expectedToken = account, failFastAuthorization = true, responseLimit = 131_072).objectValue()
        currentCoroutineContext().ensureActive(); requireCloudAuthorization(current)
        return applyCloudBundle(current, parseCloudPlaybackBundle(raw, origin, current.partId, cloud.authorizationScope,
            account, previous = cloud, expectedAsset = cloud.asset))
    }

    suspend fun markCloudPlaybackActive(current: PlaybackSpec) {
        requireCloudAuthorization(current)
        if (!current.isCloudDirect) return
        val account = token!!
        request("/playback/cloud-direct/${current.partId}/active?${contextQuery(current.progressToken, current.libraryId, current.viewItemId)}",
            JSONObject(), singleAttempt = true, expectedToken = account, failFastAuthorization = true, responseLimit = 8_192)
        currentCoroutineContext().ensureActive(); requireCloudAuthorization(current)
    }

    private suspend fun renewPreparingCloud(current: PlaybackSpec, positionMs: Long, audioStreamIndex: Int?): PlaybackSpec {
        requireCloudAuthorization(current)
        val account = token!!
        val raw = request("/stream-ticket/${current.partId}?${contextQuery(current.progressToken, current.libraryId, current.viewItemId)}",
            JSONObject(), singleAttempt = true, expectedToken = account, failFastAuthorization = true).objectValue()
        currentCoroutineContext().ensureActive(); requireCloudAuthorization(current)
        if (raw.exactPositiveInt("library_view_id") != current.libraryId || raw.exactPositiveInt("view_item_id") != current.viewItemId ||
            (raw.has("part_id") && raw.exactPositiveInt("part_id") != current.partId)) throw ApiException("재생 권한이 변경되었습니다.", 403)
        val ticket = cloudText(raw, "ticket") ?: throw ApiException("재생 티켓을 받지 못했습니다.", 502)
        val source = current.cloudSource!!.copy(mediaUrl = absoluteUrl("/stream/${current.partId}?ticket=${encode(ticket)}"))
        return applyCloudBundle(current, CloudPlaybackBundle(source, ticket, current.progressToken))
            .copy(resumeMs = positionMs.coerceAtLeast(0), selectedAudioStreamIndex = audioStreamIndex)
    }

    /** Re-enter original delivery only when a fresh exact-part decision advertises it. */
    private suspend fun originalCloudFromConversion(current: PlaybackSpec, positionMs: Long, audioStreamIndex: Int?): PlaybackSpec? {
        val item = current.sourceItem ?: return null
        if (item.isSpoiler || !current.isServerConversion || !current.cloudOriginalAvailable) return null
        val authorize = playbackTransportAuthorization(current)
        val account = token ?: throw ApiException("로그인이 필요합니다.", 401)
        val decision = request("/playback/decision", decisionBody(item, current.partId).put("client_session_id", current.sessionId),
            expectedToken = account, failFastAuthorization = true).objectValue()
        currentCoroutineContext().ensureActive(); authorize()
        val body = decision.optJSONObject("playback_source") ?: return null
        if (decision.stringOrNull("decision") != "direct_play" || body.optString("status") !in setOf("ready", "preparing")) return null
        if (decision.optJSONObject("selected")?.exactPositiveInt("part_id") != current.partId ||
            decision.exactPositiveInt("library_view_id") != current.libraryId || decision.exactPositiveInt("view_item_id") != current.viewItemId)
            throw ApiException("원본 재생 파일 또는 라이브러리가 변경되었습니다.", 403)
        val advertised = decision.optJSONObject("cloud_direct")
        val bundle = parseCloudPlaybackBundle(body, origin, current.partId,
            cloudAuthorizationScope(current.itemId, current.libraryId, current.viewItemId, current.partId, current.sessionId), account,
            providerHint = advertised?.stringOrNull("provider"),
            expectedAsset = current.cloudOriginalAsset ?: advertised?.optJSONObject("asset")?.let { cloudAsset(it, current.partId) })
        return current.copy(url = bundle.source.mediaUrl, headers = bundle.source.mediaHeaders.takeIf { bundle.source.status == "ready" }.orEmpty(),
            cloudSource = bundle.source, serverStreamTicket = bundle.streamTicket,
            progressToken = bundle.contextToken ?: decision.stringOrNull("playback_context_token"),
            resumeMs = positionMs.coerceAtLeast(0), decision = "direct_play", conversionHeight = null,
            streamStartPositionMs = 0, hlsSessionId = null, hlsMode = null, hlsSegmentFormat = null,
            pendingHlsTransport = null, aacConversionContext = false, selectedAudioStreamIndex = audioStreamIndex,
            selectedAudioStreamOrdinal = null, subtitles = emptyList(), subtitlesPending = true)
            .also(::requireCloudAuthorization)
    }

    /**
     * Inspect the raw server list as well as its playable rows. A filtered list
     * cannot prove that no unsupported or malformed subtitle was discarded.
     */
    internal suspend fun playbackSubtitlesForEngine(current: PlaybackSpec): PlaybackSubtitleInspection =
        inspectPlaybackSubtitles(current, requirePending = false)

    private suspend fun inspectPlaybackSubtitles(current: PlaybackSpec, requirePending: Boolean): PlaybackSubtitleInspection {
        val authorize = playbackTransportAuthorization(current) // capture before the dispatcher hop
        return withContext(Dispatchers.Default) {
            currentCoroutineContext().ensureActive(); authorize()
            val item = current.sourceItem ?: throw ApiException("자막의 재생 정보를 확인할 수 없습니다.")
            if ((requirePending && !current.subtitlesPending) || current.itemId <= 0 || current.partId <= 0 || current.libraryId <= 0 ||
                (current.viewItemId == null && current.progressToken.isNullOrBlank()) || current.sessionId.isNullOrBlank() ||
                item.id != current.itemId || item.libraryId != current.libraryId || item.viewItemId != current.viewItemId) {
                throw ApiException("자막의 재생 정보가 일치하지 않습니다.")
            }
            val url = runCatching { resolve(current.url) }.getOrNull()
                ?: throw ApiException("자막의 재생 주소가 올바르지 않습니다.")
            val converted = current.isServerConversion
            val expectedPath = if (converted) "/transcode/${current.partId}" else "/stream/${current.partId}"
            val validMediaPath = if (current.cloudSource != null) { requireCloudAuthorization(current); true }
                else if (current.isHlsConversion) shyniHlsControlUrl(current, origin, close = false) != null
                else sameOrigin(url) && url.encodedPath == expectedPath && !url.queryParameter("ticket").isNullOrBlank()
            if (!validMediaPath) {
                throw ApiException("자막의 재생 주소가 일치하지 않습니다.")
            }
            val context = contextQuery(current.progressToken, current.libraryId, current.viewItemId)
            val ticket = if (!converted) current.serverStreamTicket ?: url.queryParameter("ticket")!! else {
                val response = request("/stream-ticket/${current.partId}?$context", JSONObject(), spoiler = item.isSpoiler).objectValue()
                currentCoroutineContext().ensureActive(); authorize()
                if ((response.has("library_view_id") && response.exactPositiveInt("library_view_id") != current.libraryId) ||
                    (response.has("view_item_id") && response.exactPositiveInt("view_item_id") != current.viewItemId) ||
                    (response.has("part_id") && response.exactPositiveInt("part_id") != current.partId)) {
                    throw ApiException("자막의 재생 권한 정보가 일치하지 않습니다.", 403)
                }
                response.stringOrNull("ticket") ?: throw ApiException("자막 재생 티켓을 받지 못했습니다.")
            }
            currentCoroutineContext().ensureActive(); authorize()
            val raw = request("/subtitles/${current.partId}?$context", spoiler = item.isSpoiler)
            val subtitles = rows(raw, "subtitles")
                .mapNotNull { subtitleTrack(it, ticket, context) }
                .map { progressiveSubtitle(it, converted) }
            currentCoroutineContext().ensureActive(); authorize()
            PlaybackSubtitleInspection(subtitles, !converted && areRawSubtitlesSafeForExo(raw, subtitles),
                if (converted) emptySet() else verifiedRawEmbeddedSubtitleIds(raw, subtitles))
        }
    }

    /** Only the first quality choice belongs to the player slot reserved by playback(). */
    internal suspend fun convertInitialPlayback(current: PlaybackSpec, maxHeight: Int?, positionMs: Long) =
        convertPlayback(current, maxHeight, positionMs, initialPreparation = true)

    /** Explicit data-saving conversion of the current file, without selecting another source. */
    suspend fun convertPlayback(
        current: PlaybackSpec,
        maxHeight: Int?,
        positionMs: Long,
        audioStreamIndex: Int? = current.selectedAudioStreamIndex,
        initialPreparation: Boolean = false,
    ): PlaybackSpec {
        val authorization = playbackTransportAuthorization(current)
        if (maxHeight == null && current.isCloudDirect) {
            return refreshCloudPlayback(current, "resume").copy(resumeMs = positionMs.coerceAtLeast(0),
                selectedAudioStreamIndex = audioStreamIndex)
        }
        if (maxHeight == null && current.cloudSource?.status == "preparing")
            return renewPreparingCloud(current, positionMs, audioStreamIndex)
        if (maxHeight == null && current.isServerConversion)
            originalCloudFromConversion(current, positionMs, audioStreamIndex)?.let { return it }
        return withHlsResultHandoff {
            current.pendingHlsTransport?.let { pending ->
                if (pending.owner !== this || !pending.matches(current)) {
                    throw ApiException("재생 준비의 파일 또는 로그인 정보가 변경되었습니다.", 403)
                }
                pending.authorize()
            }
            if (maxHeight != null && maxHeight !in setOf(480, 720, 1080)) {
                throw ApiException("변환 화질은 480p, 720p, 1080p 중에서 선택하세요.")
            }
            playbackTransport(current, if (maxHeight == null) null else "video", maxHeight, positionMs,
                audioStreamIndex, requireAuthorization = authorization, preserveSessionId = initialPreparation)
        }
    }

    /** A stopped/restored player obtains current authority before reopening its exact source. */
    suspend fun resumePlayback(
        current: PlaybackSpec,
        positionMs: Long,
        audioStreamIndex: Int? = current.selectedAudioStreamIndex,
    ): PlaybackSpec {
        val item = current.sourceItem
        val url = runCatching { current.url.toHttpUrl() }.getOrNull()
        if (item == null || !item.playable || item.id != current.itemId || item.libraryId != current.libraryId ||
            item.viewItemId != current.viewItemId || current.itemId <= 0 || current.partId <= 0 ||
            current.libraryId <= 0 || current.viewItemId?.let { it > 0 } != true || positionMs < 0 ||
            (audioStreamIndex != null && audioStreamIndex < 0) || current.pendingHlsTransport != null ||
            (current.cloudSource == null && (url == null || !sameOrigin(url) ||
                (if (current.isHlsConversion) shyniHlsControlUrl(current, origin, close = false) == null else
                    url.encodedPath !in setOf("/stream/${current.partId}", "/transcode/${current.partId}",
                        "/transcode/music/${current.partId}"))))) {
            throw ApiException("현재 재생 파일과 라이브러리 정보를 확인할 수 없습니다.", 403)
        }
        val authorize = playbackTransportAuthorization(current)
        currentCoroutineContext().ensureActive(); authorize()
        return withHlsResultHandoff {
            val resumed = when {
                current.isCloudDirect -> refreshCloudPlayback(current, "resume")
                    .copy(resumeMs = positionMs, selectedAudioStreamIndex = audioStreamIndex,
                        sourceItem = item.copy(resumeMs = positionMs))
                current.cloudSource != null -> resumePreparingCloud(current, positionMs, audioStreamIndex, authorize)
                else -> {
                    // Do not retry an expired context or infer permission from its old ticket.
                    // The existing exact-part decision checks the current account/View/PIN policy.
                    val (fresh, original) = reauthenticatedPlaybackSource(current, item, audioStreamIndex, authorize)
                    currentCoroutineContext().ensureActive(); authorize()
                    renewPlayback(fresh, positionMs, audioStreamIndex, original, preserveSessionId = true)
                }
            }
            try {
                currentCoroutineContext().ensureActive(); authorize()
                if (resumed.partId != current.partId || resumed.itemId != current.itemId ||
                    resumed.libraryId != current.libraryId || resumed.viewItemId != current.viewItemId ||
                    resumed.sourceItem?.isSpoiler != item.isSpoiler) {
                    throw ApiException("재생 파일이나 라이브러리 항목이 변경되었습니다.", 403)
                }
                resumed
            } catch (error: Exception) {
                discardHlsPlayback(resumed)
                throw error
            }
        }
    }

    private suspend fun resumePreparingCloud(current: PlaybackSpec, positionMs: Long, audioStreamIndex: Int?,
        authorize: () -> Unit): PlaybackSpec {
        val previous = current.cloudSource ?: throw ApiException("클라우드 재생 정보가 없습니다.", 409)
        val item = current.sourceItem ?: throw ApiException("재생 파일 정보가 없습니다.", 403)
        val account = token ?: throw ApiException("로그인이 필요합니다.", 401)
        val decision = request("/playback/decision", decisionBody(item, current.partId)
            .put("client_session_id", current.sessionId), expectedToken = account, failFastAuthorization = true).objectValue()
        currentCoroutineContext().ensureActive(); authorize()
        if (decision.optJSONObject("selected")?.exactPositiveInt("part_id") != current.partId ||
            decision.exactPositiveInt("library_view_id") != current.libraryId ||
            decision.exactPositiveInt("view_item_id") != current.viewItemId || decision.stringOrNull("decision") != "direct_play") {
            throw ApiException("클라우드 재생 파일이나 라이브러리 항목이 변경되었습니다.", 403)
        }
        val body = decision.optJSONObject("playback_source")
            ?: throw ApiException("클라우드 재생 정보를 다시 받지 못했습니다.", 502)
        val bundle = parseCloudPlaybackBundle(body, origin, current.partId, previous.authorizationScope, account,
            previous = previous, expectedAsset = previous.asset)
        val context = bundle.contextToken ?: decision.stringOrNull("playback_context_token")
        if (context == null || context == current.progressToken) throw ApiException("새 재생 권한을 확인하지 못했습니다.", 403)
        return applyCloudBundle(current, bundle.copy(contextToken = context)).copy(resumeMs = positionMs,
            selectedAudioStreamIndex = audioStreamIndex, sourceItem = item.copy(resumeMs = positionMs))
    }

    /** Refresh the active delivery method; a retry must not silently restore the original. */
    suspend fun renewPlayback(
        current: PlaybackSpec,
        positionMs: Long,
        audioStreamIndex: Int? = current.selectedAudioStreamIndex,
    ): PlaybackSpec = renewPlayback(current, positionMs, audioStreamIndex, null)

    private suspend fun renewPlayback(
        current: PlaybackSpec,
        positionMs: Long,
        audioStreamIndex: Int?,
        originalStreamTicket: JSONObject?,
        preserveSessionId: Boolean = false,
    ): PlaybackSpec {
        val authorization = playbackTransportAuthorization(current)
        if (current.isCloudDirect) return refreshCloudPlayback(current, "resume")
            .copy(resumeMs = positionMs.coerceAtLeast(0), selectedAudioStreamIndex = audioStreamIndex)
        if (current.cloudSource?.status == "preparing") return renewPreparingCloud(current, positionMs, audioStreamIndex)
        return withHlsResultHandoff {
            val url = runCatching { current.url.toHttpUrl() }.getOrNull()
            val progressive = url?.encodedPath == "/transcode/${current.partId}"
            val music = url?.encodedPath == "/transcode/music/${current.partId}"
            if (!current.isHlsConversion && !progressive && !music && current.conversionHeight == null) {
                return@withHlsResultHandoff playbackTransport(current, null, null, positionMs, audioStreamIndex,
                    requireAuthorization = authorization, originalStreamTicket = originalStreamTicket,
                    preserveSessionId = preserveSessionId)
            }
            val mode = if (current.isHlsConversion) current.hlsMode else if (music) "music" else url?.queryParameter("mode")
                ?: if (current.conversionHeight != null) "video" else "audio"
            if (mode !in setOf("remux", "audio", "video", "music")) {
                throw ApiException("현재 변환 방식의 재생 정보를 갱신할 수 없습니다.")
            }
            val height = if (mode == "video") current.conversionHeight
                ?: url?.queryParameter("max_height")?.toIntOrNull()?.takeIf { it > 0 } ?: 1080 else null
            val musicBitrate = if (mode == "music") url?.queryParameter("bitrate_kbps")?.toIntOrNull()?.takeIf { it > 0 } ?: 320 else null
            playbackTransport(current, mode, height, positionMs, audioStreamIndex, musicBitrate, authorization,
                originalStreamTicket, preserveSessionId)
        }
    }

    /** Capture before the dispatcher hop; a late response cannot cross an account/grant change. */
    private fun playbackTransportAuthorization(current: PlaybackSpec): () -> Unit {
        if (current.cloudSource != null) requireCloudAuthorization(current)
        val account = token
        val identity = if (current.sourceItem?.isSpoiler == true) spoilerKey() else null
        val grant = if (identity != null) spoilerGrant() else null
        return {
            if (account != token) throw ApiException("로그인 정보가 변경되었습니다. 다시 재생해 주세요.", 401)
            if (current.cloudSource != null) requireCloudAuthorization(current)
            if (identity != null && (identity != spoilerKey() || grant == null || !SpoilerAccessRegistry.isCurrent(identity, grant))) {
                throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
            }
        }
    }

    // Shyni's video encoder switches to stereo AAC at >=300 kb/s for 480p
    // output, regardless of source dimensions. Bind the observation to the
    // exact selected track. The video grant and HLS start are still mandatory.
    private fun JSONObject.hlsDataSaverAudioIndex(): Int? {
        val part = optJSONObject("selected") ?: return null
        if (!isEac3Codec(part.stringOrNull("audio_codec"))) return null
        val index = exactNonNegativeInt("selected_audio_stream_index") ?: return null
        val transcode = optJSONObject("transcode")
        if (transcode != null && !transcode.isNull("audio_stream_index") &&
            transcode.exactNonNegativeInt("audio_stream_index") != index) return null
        val audio = optJSONObject("playback_info")?.optJSONObject("audio")
        if (audio != null && !audio.isNull("source_codec") && !isEac3Codec(audio.stringOrNull("source_codec"))) return null
        if (!part.isNull("audio_bitrate_bps")) {
            return index.takeIf { (part.exactPositiveInt("audio_bitrate_bps") ?: 0) >= 300_000 }
        }
        // Older responses can expose only the rounded source rate. 300 kb/s
        // may be 299,500 b/s, so only accept values strictly above the cutoff.
        if (audio == null || !isEac3Codec(audio.stringOrNull("source_codec"))) return null
        return index.takeIf { (audio.exactPositiveInt("source_bitrate_kbps") ?: 0) > 300 }
    }

    private fun PlaybackSpec.usesHlsDataSaver(height: Int?, index: Int?): Boolean =
        height == 480 && index != null && index == hlsDataSaverAudioIndex &&
            index == selectedAudioStreamIndex && isEac3Codec(selectedAudioCodec) &&
            !progressToken.isNullOrBlank() && viewItemId != null && sourceItem?.let {
                it.playable && it.id == itemId && it.libraryId == libraryId && it.viewItemId == viewItemId
            } == true

    private suspend fun aacVideoConversionContext(
        current: PlaybackSpec, height: Int, audioStreamIndex: Int?, requireAuthorization: () -> Unit,
        reservedSessionId: String? = null,
    ): PlaybackSpec {
        if (current.aacConversionContext && !current.progressToken.isNullOrBlank() &&
            (current.conversionHeight == 480) == (height == 480) &&
            audioStreamIndex == current.selectedAudioStreamIndex) return current
        val viewItem = current.viewItemId?.takeIf { it > 0 }
            ?: throw ApiException("AAC 변환에 필요한 라이브러리 항목 정보가 없습니다. 영상을 다시 열어 주세요.")
        current.sourceItem?.let {
            if (!it.playable || it.id != current.itemId || it.libraryId != current.libraryId || it.viewItemId != viewItem) {
                throw ApiException("AAC 변환의 재생 파일 정보가 일치하지 않습니다.", 403)
            }
        }
        currentCoroutineContext().ensureActive(); requireAuthorization()
        // A second decision for the same start must not claim a second concurrent stream.
        val sessionId = reservedSessionId ?: UUID.randomUUID().toString()
        val response = request("/playback/decision", JSONObject().apply {
            put("part_id", current.partId); put("library_view_id", current.libraryId); put("view_item_id", viewItem)
            put("platform", "mobile"); put("client_app", "android"); put("device_id", deviceId)
            put("client_session_id", sessionId)
            put("max_video_height", height)
            put("client_profile", aacConversionProfile(height).apply {
                if (height == 480) conversionLanguage(current.selectedAudioLanguage)?.let { put("audio_lang", it) }
            })
        }, spoiler = current.sourceItem?.isSpoiler == true).objectValue()
        currentCoroutineContext().ensureActive(); requireAuthorization()
        val selected = response.optJSONObject("selected")
        if (selected?.exactPositiveInt("part_id") != current.partId ||
            response.exactPositiveInt("library_view_id") != current.libraryId ||
            response.exactPositiveInt("view_item_id") != viewItem) {
            throw ApiException("AAC 변환의 파일이나 라이브러리 항목이 변경되었습니다.", 403)
        }
        val index = response.exactNonNegativeInt("selected_audio_stream_index")
        val language = response.stringOrNull("selected_audio_language")
        val transcode = response.optJSONObject("transcode")
        // A file can have codec/channel metadata without per-track rows. In
        // that case Shyni maps its default audio (0:a:0) when no index is sent.
        // Never guess a numeric index, discard a known choice or accept a
        // malformed value. The exact video/AAC proof and fresh token below
        // are required for the default just as for an indexed track.
        if (index == null) {
            val defaultRequested = height == 480 && current.sourceItem != null &&
                audioStreamIndex == null && current.selectedAudioStreamIndex == null &&
                (current.selectedAudioStreamOrdinal ?: 0) == 0 &&
                conversionLanguage(current.selectedAudioLanguage) == null
            val defaultConfirmed = response.isNull("selected_audio_stream_index") &&
                transcode?.isNull("audio_stream_index") == true && conversionLanguage(language) == null &&
                (response.isNull("selected_audio_stream_ordinal") ||
                    response.exactNonNegativeInt("selected_audio_stream_ordinal") == 0)
            if (!defaultRequested || !defaultConfirmed) throw ApiException(AUDIO_INDEX_MISSING)
        }
        if ((audioStreamIndex != null && index != audioStreamIndex) ||
            (transcode != null && !transcode.isNull("audio_stream_index") &&
                transcode.exactNonNegativeInt("audio_stream_index") != index) ||
            (conversionLanguage(current.selectedAudioLanguage) != null &&
                conversionLanguage(current.selectedAudioLanguage) != conversionLanguage(language))) {
            throw ApiException(AUDIO_SELECTION_CHANGED)
        }
        val info = response.optJSONObject("playback_info")
        val audio = info?.optJSONObject("audio")
        // Old servers can report audio_transcode/AAC without retaining the copy restriction
        // in video tickets. Only the explicit video/AAC response proves this contract.
        if (response.stringOrNull("decision") != "video_transcode" ||
            transcode?.stringOrNull("mode") != "video" ||
            info?.stringOrNull("playback_method") != "video_transcode" || info?.opt("is_transcoding") != true ||
            !isEac3Codec(selected.stringOrNull("audio_codec")) || !isEac3Codec(audio?.stringOrNull("source_codec")) ||
            !audio?.stringOrNull("output_codec").equals("aac", ignoreCase = true)) {
            throw ApiException(AAC_OUTPUT_UNCONFIRMED)
        }
        val context = response.stringOrNull("playback_context_token")?.takeIf { it != current.progressToken }
            ?: throw ApiException(AAC_CONTEXT_UNAVAILABLE)
        return current.copy(progressToken = context, sessionId = sessionId, selectedAudioStreamIndex = index,
            selectedAudioLanguage = language ?: current.selectedAudioLanguage, aacConversionContext = true)
    }

    private suspend fun playbackTransport(
        current: PlaybackSpec,
        mode: String?,
        maxHeight: Int?,
        positionMs: Long,
        audioStreamIndex: Int?,
        musicBitrateKbps: Int? = null,
        requireAuthorization: () -> Unit,
        originalStreamTicket: JSONObject? = null,
        preserveSessionId: Boolean = false,
    ): PlaybackSpec {
        if (current.itemId <= 0 || current.partId <= 0 || current.libraryId <= 0 || (audioStreamIndex != null && audioStreamIndex < 0)) {
            throw ApiException("재생 파일 정보가 올바르지 않습니다.")
        }
        currentCoroutineContext().ensureActive(); requireAuthorization()
        val requireDataSaverHls = mode == "video" && current.usesHlsDataSaver(maxHeight, audioStreamIndex)
        val source = if (!requireDataSaverHls && mode == "video" && isEac3Codec(current.selectedAudioCodec)) {
            aacVideoConversionContext(current, maxHeight ?: 1080, audioStreamIndex, requireAuthorization,
                reservedSessionId = current.sessionId.takeIf { preserveSessionId })
        } else current
        // A fresh AAC/PIN decision owns its session. Other transport replacements
        // deliberately rotate it; the stream and presence reports must use that SAME ID.
        val sessionId = (if (preserveSessionId || source !== current) source.sessionId else null)
            ?: UUID.randomUUID().toString()
        val selectedAudio = if (source.aacConversionContext && mode == "video") source.selectedAudioStreamIndex else audioStreamIndex
        val position = positionMs.coerceAtLeast(0).let {
            if (current.durationMs > 0) it.coerceAtMost(current.durationMs) else it
        }
        val context = contextQuery(source.progressToken, source.libraryId, source.viewItemId)
        val mediaGrant = if (mode != null) {
            request("/playback/transcode-ticket/${current.partId}?$context&mode=${encode(mode)}", JSONObject(), spoiler = current.sourceItem?.isSpoiler == true).objectValue()
        } else null
        val transcodeTicket = mediaGrant?.let { it.stringOrNull("ticket") ?: throw ApiException("변환 재생 티켓을 받지 못했습니다.") }
        val canDeferSubtitles = mode == "video" && mediaGrant != null && source.viewItemId != null &&
            mediaGrant.exactPositiveInt("library_view_id") == source.libraryId &&
            mediaGrant.exactPositiveInt("view_item_id") == source.viewItemId &&
            (!mediaGrant.has("part_id") || mediaGrant.exactPositiveInt("part_id") == source.partId) &&
            source.sourceItem?.let { it.id == source.itemId && it.libraryId == source.libraryId && it.viewItemId == source.viewItemId } == true
        if (requireDataSaverHls && (!canDeferSubtitles || mediaGrant?.stringOrNull("mode") != "video")) {
            throw ApiException("480p 변환의 파일과 재생 권한을 확인하지 못했습니다.", 403)
        }
        // Initial cellular quality selection must preserve playback()'s deferred
        // subtitle path. A verified media grant already authorizes this exact source.
        // Manual selections with loaded tracks still refresh their original ticket.
        val keepSubtitlesDeferred = canDeferSubtitles && source.subtitlesPending && originalStreamTicket == null
        // A verified video ticket can start while a temporarily unavailable subtitle service recovers.
        suspend fun <T> subtitleRequest(read: suspend () -> T): T? = try {
            read()
        } catch (error: ApiException) {
            if (!canDeferSubtitles || (error.status !in setOf(408, 429) && error.status !in 500..599 &&
                    !(error.status == 0 && error.cause is IOException))) throw error
            currentCoroutineContext().ensureActive(); requireAuthorization()
            null
        }
        currentCoroutineContext().ensureActive(); requireAuthorization()
        // A transcode-only ticket cannot authorize original subtitle endpoints.
        val original = if (keepSubtitlesDeferred) null
            else if (originalStreamTicket != null && source === current) originalStreamTicket else subtitleRequest {
            request("/stream-ticket/${current.partId}?$context", JSONObject(), spoiler = current.sourceItem?.isSpoiler == true,
                singleAttempt = canDeferSubtitles).objectValue()
        }
        currentCoroutineContext().ensureActive(); requireAuthorization()
        val originalTicket = original?.let { it.stringOrNull("ticket") ?: throw ApiException("재생 티켓을 받지 못했습니다.") }
        val viewId = original?.intOrNull("library_view_id") ?: current.libraryId
        val viewItemId = original?.intOrNull("view_item_id") ?: current.viewItemId
        if ((source.aacConversionContext || requireDataSaverHls) && mode == "video" &&
            (viewId != source.libraryId || viewItemId != source.viewItemId)) {
            throw ApiException("AAC 변환의 라이브러리 항목이 변경되었습니다.", 403)
        }
        val refreshedContext = contextQuery(source.progressToken, viewId, viewItemId)
        val subtitles = originalTicket?.let { ticket -> subtitleRequest {
            rows(request("/subtitles/${current.partId}?$refreshedContext", spoiler = current.sourceItem?.isSpoiler == true,
                singleAttempt = canDeferSubtitles), "subtitles")
                .mapNotNull { subtitleTrack(it, ticket, refreshedContext) }
                .map { progressiveSubtitle(it, mode != null) }
        } }
        currentCoroutineContext().ensureActive(); requireAuthorization()
        val streamUrl = if (transcodeTicket != null) {
            val parameters = mutableListOf("ticket=${encode(transcodeTicket)}", "mode=${encode(mode!!)}", "start_ms=$position",
                "client_session_id=${encode(sessionId)}")
            maxHeight?.let { parameters += "max_height=$it" }
            musicBitrateKbps?.let { parameters += "bitrate_kbps=$it" }
            selectedAudio?.let { parameters += "audio_stream_index=$it" }
            val path = if (mode == "music") "/transcode/music/${current.partId}" else "/transcode/${current.partId}"
            absoluteUrl("$path?${parameters.joinToString("&")}")
        } else absoluteUrl("/stream/${current.partId}?ticket=${encode(requireNotNull(originalTicket))}")
        // Don't delay video for subtitle discovery. Use the server's choice or
        // the fresh authorized list when the user changed quality manually.
        val previewId = if (mode == "video" && maxHeight == 480) {
            val list = subtitles ?: source.subtitles
            val selected = source.selectedSubtitleId
            if (list.isEmpty()) source.embeddedTextHint?.takeIf { it == selected }
            else list.firstOrNull { if (selected != null) it.id == selected else it.language in setOf("ko", "kor") }
                ?.takeIf { it.id > 0 && it.isConvertedEmbeddedText() }?.id
        } else null
        val hls = if (transcodeTicket != null && mode in SHYNI_HLS_VIDEO_MODES)
            startHlsPlayback(current.partId, mode!!, maxHeight, position, selectedAudio, sessionId, transcodeTicket,
                subtitleId = previewId) {
                currentCoroutineContext().ensureActive(); requireAuthorization()
            } else null
        if (requireDataSaverHls && hls == null) throw ApiException("서버에서 480p HLS 변환을 시작하지 못했습니다.")
        return source.copy(
            url = hls?.url ?: streamUrl, headers = emptyMap(), libraryId = viewId, viewItemId = viewItemId,
            cloudSource = null, serverStreamTicket = originalTicket,
            resumeMs = position, subtitles = subtitles.orEmpty(), subtitlesPending = subtitles == null,
            sessionId = sessionId,
            decision = when (mode) { "video" -> "video_transcode"; "audio", "music" -> "audio_transcode"; "remux" -> "direct_stream"; else -> "direct_play" },
            selectedAudioStreamIndex = selectedAudio,
            selectedAudioStreamOrdinal = if (mode == null) null else 0,
            sourceItem = current.sourceItem?.copy(libraryId = viewId, viewItemId = viewItemId, resumeMs = position),
            conversionHeight = if (mode == "video") maxHeight else null,
            hlsSubtitleId = hls?.subtitleId,
            qualitySelectionExplicit = current.qualitySelectionExplicit,
            streamStartPositionMs = if (mode == null) 0 else position,
            aacConversionContext = mode == "video" && source.aacConversionContext,
            hlsSessionId = hls?.id, hlsMode = mode.takeIf { hls != null }, hlsSegmentFormat = hls?.segmentFormat,
            hlsIdleTtlSeconds = hls?.idleTtlSeconds ?: 90,
            pendingHlsTransport = null,
        )
    }

    /** HLS playlist URLs are immutable. Seeking creates a replacement with the same reporting UUID. */
    suspend fun seekHlsPlayback(current: PlaybackSpec, sourcePositionMs: Long,
        audioStreamIndex: Int? = current.selectedAudioStreamIndex): PlaybackSpec {
        if (!current.isHlsConversion) throw ApiException("HLS 재생 세션을 확인할 수 없습니다.")
        return renewPlayback(current, sourcePositionMs, audioStreamIndex, null, preserveSessionId = true)
    }

    /** Closing an old response never closes a newer session that shares the player UUID. */
    suspend fun closeHlsPlayback(spec: PlaybackSpec) {
        val url = shyniHlsControlUrl(spec, origin, close = true) ?: return
        withContext(NonCancellable) { runCatching { hlsControlRequest(url, "DELETE", missingOkay = true) } }
    }

    /** Abandoned preparation must not delay closing a screen or changing accounts. */
    fun discardHlsPlayback(spec: PlaybackSpec) {
        if (shyniHlsControlUrl(spec, origin, close = true) != null) hlsCleanupScope.launch { closeHlsPlayback(spec) }
    }

    private suspend fun withHlsResultHandoff(block: suspend () -> PlaybackSpec): PlaybackSpec {
        var prepared: PlaybackSpec? = null
        return try {
            withContext(Dispatchers.Default) { block().also { prepared = it } }
        } catch (error: Exception) {
            prepared?.let(::discardHlsPlayback)
            throw error
        }
    }

    /** Paused/fully buffered foreground players still need the server's short HLS lease. */
    suspend fun touchHlsPlayback(spec: PlaybackSpec) {
        val url = shyniHlsControlUrl(spec, origin, close = false)
            ?: throw ApiException("HLS 재생 주소를 확인할 수 없습니다.", 403)
        hlsControlRequest(url, "GET", missingOkay = false)
    }

    private suspend fun startHlsPlayback(partId: Int, mode: String, height: Int?, positionMs: Long,
        audioIndex: Int?, sessionId: String, ticket: String, subtitleId: Int? = null,
        requireAuthorization: suspend () -> Unit): ShyniHlsSession? {
        val caller = currentCoroutineContext()
        val creationScope = ShyniHlsCreateGate.scope(origin, token, sessionId)
        val creation = hlsCleanupScope.async { hlsCreateGate.run(creationScope) {
            caller.ensureActive(); requireAuthorization()
            val query = mutableListOf("ticket=${encode(ticket)}", "mode=${encode(mode)}", "start_ms=$positionMs",
                "client_session_id=${encode(sessionId)}", "segment_format=mpegts")
            height?.let { query += "max_height=$it" }
            audioIndex?.let { query += "audio_stream_index=$it" }
            var response: JSONObject? = null
            try {
                // Do not release the per-player replacement gate while a canceled POST is
                // still starting remotely: that older POST could otherwise destroy its successor.
                suspend fun create(id: Int?) = withContext(NonCancellable) { withTimeout(45_000L) {
                    val params = query.joinToString("&") + if (id == null) "" else "&subtitle_id=$id&subtitle_default=false"
                    request("/transcode/$partId/hls?$params", JSONObject(), authenticated = false,
                        responseLimit = 32L * 1024, singleAttempt = true, lane = ShyniRequestLane.PLAYBACK).objectValue()
                } }
                var requested = subtitleId
                val raw = try {
                    create(requested)
                } catch (error: ApiException) {
                    // Retry only an explicitly rejected subtitle or a torn-down
                    // encoder, keeping the same ticket, source, height and session.
                    if (requested == null || !((error.status == 400 && error.message?.contains("자막") == true) ||
                            (error.status == 500 && error.message == "ffmpeg가 HLS playlist를 준비하지 못했습니다"))) throw error
                    caller.ensureActive(); requireAuthorization()
                    requested = null
                    create(null)
                }
                response = raw
                val result = parseShyniHlsSession(raw, origin, ticket, positionMs, requested)
                caller.ensureActive(); requireAuthorization()
                result
            } catch (error: Exception) {
                val id = response?.opt("session_id") as? String
                if (validShyniHlsSessionId(id)) withContext(NonCancellable) {
                    runCatching { hlsControlRequest(origin.newBuilder().encodedPath("/transcode/hls/$id")
                        .addQueryParameter("ticket", ticket).build(), "DELETE", missingOkay = true) }
                }
                caller.ensureActive(); requireAuthorization()
                when {
                    error is ApiException && error.status == 404 -> null // Older servers without HLS.
                    // Shyni destroys this failed HLS session before returning this particular
                    // error. Reuse the authorized 480p progressive URL, never the original.
                    error is ApiException && error.status == 500 && mode == "video" && height == 480 &&
                        error.message == "ffmpeg가 HLS playlist를 준비하지 못했습니다" -> null
                    error is TimeoutCancellationException -> throw ApiException("서버의 HLS 변환 준비 시간이 초과됐습니다. 다시 시도해 주세요.", 408)
                    else -> throw error
                }
            }
        } }
        return try { creation.await() } catch (cancel: CancellationException) {
            // await cancels immediately. The worker keeps the same-UUID gate until
            // the old POST is settled, then cleans a late successful response.
            hlsCleanupScope.launch {
                runCatching { creation.await() }.getOrNull()?.let { result ->
                    runCatching { hlsControlRequest(origin.newBuilder().encodedPath("/transcode/hls/${result.id}")
                        .addQueryParameter("ticket", ticket).build(), "DELETE", missingOkay = true) }
                }
            }
            throw cancel
        }
    }

    private suspend fun hlsControlRequest(url: HttpUrl, method: String, missingOkay: Boolean) {
        if (!sameOrigin(url)) throw ApiException("다른 서버의 HLS 세션에 접근할 수 없습니다.", 403)
        val builder = Request.Builder().url(url).method(method, null)
        val call = requestLanes.client(url.encodedPath, method == "DELETE", method, ShyniRequestLane.PLAYBACK, true)
            .newCall(builder.build())
        call.timeout().timeout(4, TimeUnit.SECONDS)
        suspendCancellableCoroutine<Unit> { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(ApiException("HLS 재생 상태를 확인하지 못했습니다.")
                        .apply { initCause(e) })
                }
                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (!continuation.isActive) return
                        if (it.isSuccessful || (missingOkay && it.code == 404)) continuation.resume(Unit)
                        else continuation.resumeWithException(ApiException("HLS 재생 상태를 확인하지 못했습니다. (${it.code})", it.code))
                    }
                }
            })
        }
    }

    private fun JSONObject.exactNonNegativeInt(key: String): Int? = runCatching {
        val raw = opt(key)
        if (raw !is Number && raw !is String) return@runCatching null
        java.math.BigDecimal(raw.toString()).intValueExact().takeIf { it >= 0 }
    }.getOrNull()

    private fun progressiveSubtitle(subtitle: SubtitleTrack, progressive: Boolean): SubtitleTrack =
        // Progressive output omits native subtitle streams; extract text on the original clock.
        if (progressive && subtitle.source in setOf("embedded", "internal")) {
            subtitle.copy(source = "external", streamIndex = null)
        } else subtitle

    private fun subtitleTrack(subtitle: JSONObject, ticket: String, contextQuery: String): SubtitleTrack? {
        val format = subtitle.stringOrNull("format")?.lowercase(java.util.Locale.ROOT)
        // An explicit server rejection always wins. Older text rows may omit playable.
        if (subtitle.has("playable") && !subtitle.isNull("playable") && !subtitle.optBoolean("playable")) return null
        if (format in setOf("pgs", "hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "vobsub")) return null
        val id = subtitle.intOrNull("id") ?: return null
        val query = "ticket=${encode(ticket)}&$contextQuery"
        val convertedUrl = absoluteUrl("/subtitles/track/$id.vtt?$query")
        val originalMime = when (format) {
            "srt", "subrip" -> "application/x-subrip"
            "ass", "ssa" -> "text/x-ssa"
            "vtt", "webvtt" -> "text/vtt"
            "smi", "sami" -> "application/x-sami"
            "ttml", "dfxp" -> "application/ttml+xml"
            else -> null
        }
        val source = subtitle.stringOrNull("source")?.lowercase(java.util.Locale.ROOT)
        val original = source == "external" && originalMime != null
        return SubtitleTrack(
            id, subtitle.stringOrNull("label") ?: subtitle.stringOrNull("lang_code") ?: "자막 $id",
            if (original) absoluteUrl("/subtitles/raw/$id?$query") else convertedUrl,
            if (original) originalMime!! else "text/vtt",
            fallbackUrl = if (original) convertedUrl else null,
            fallbackMimeType = if (original) "text/vtt" else null,
            source = source,
            language = subtitle.stringOrNull("lang_code"),
            streamIndex = subtitle.indexOrNull("stream_index"),
            format = format,
            forced = subtitle.booleanOrNull("forced"),
            sdh = subtitle.booleanOrNull("sdh"),
            title = subtitle.stringOrNull("title"),
        )
    }

    suspend fun saveProgress(spec: PlaybackSpec, positionMs: Long, durationMs: Long, state: String, watchedMs: Long? = null,
        completionEligible: Boolean? = null): String? {
        require(state in setOf("playing", "paused", "stopped", "completed", "completed_candidate", "buffering")) { "올바르지 않은 재생 상태입니다." }
        val body = progressBody(spec, positionMs, durationMs, state, watchedMs, completionEligible)
        val response = request("/playback/progress", body, spoiler = spec.sourceItem?.isSpoiler == true)
        // A result cached before playback must not restore its old watch badge.
        actorWorksMemo.clear()
        // Newer servers return the persisted row. Older servers may return only
        // {"ok":true}; that is not evidence of the resulting revision.
        val row = response as? JSONObject ?: return null
        if (row.exactPositiveInt("part_id") != spec.partId ||
            (!row.isNull("library_view_id") && row.exactPositiveInt("library_view_id") != spec.libraryId) ||
            (!row.isNull("view_item_id") && row.exactPositiveInt("view_item_id") != spec.viewItemId)) return null
        return multipartProgressRevision(JSONObject().put("items", JSONArray().put(row)), spec.itemId, spec.libraryId, spec.viewItemId)
    }

    /** Optional same-origin dashboard metadata channel; HTTP progress is unaffected. */
    fun createPlaybackPresence(spec: PlaybackSpec, deviceName: String, platform: String,
        onForceStop: (String?) -> Unit = {}): PlaybackPresence? {
        if (origin.scheme != "https" || spec.partId <= 0 || spec.libraryId <= 0 || spec.itemId <= 0 ||
            spec.sessionId.isNullOrBlank() ||
            (spec.progressToken.isNullOrBlank() && spec.viewItemId?.let { it > 0 } != true) ||
            deviceId.isBlank() || deviceId.length > 200 || deviceId.any { it.code !in 33..126 } ||
            deviceName.isBlank() || deviceName.length > 200 || deviceName.any { it.code < 32 || it.code == 127 } ||
            platform !in setOf("mobile", "tv")) return null
        // The current Shyni WS supports Bearer only, not cookie-only authentication.
        val account = token?.takeIf { it.isNotBlank() && !it.startsWith("cookie:") &&
            it.all { character -> character.code in 33..126 } } ?: return null
        val privateItem = spec.sourceItem?.isSpoiler == true
        val identity = if (privateItem) spoilerKey() else null
        val grant = if (privateItem) spoilerGrant() ?: return null else null
        if (grant != null && (grant.token.isBlank() || grant.token.any { it.code !in 33..126 })) return null
        val url = resolve("/ws/playback")
        if (!sameOrigin(url)) return null
        val builder = Request.Builder().url(url).header("Authorization", "Bearer $account")
            .header("X-Device-Id", deviceId)
        if (grant != null) builder.header("X-Shyni-Spoiler", grant.token)
        return PlaybackPresence(client, builder.build(), spec, deviceId, deviceName, platform, {
            token == account && (!privateItem || (identity != null && grant != null &&
                SpoilerAccessRegistry.isCurrent(identity, grant)))
        }, onForceStop = onForceStop)
    }

    internal fun progressBody(spec: PlaybackSpec, positionMs: Long, durationMs: Long, state: String, watchedMs: Long?,
        completionEligible: Boolean? = null): JSONObject =
        JSONObject().apply {
            put("part_id", spec.partId); put("metadata_item_id", spec.itemId)
            put("library_view_id", spec.libraryId); put("view_item_id", spec.viewItemId)
            put("playback_context_token", spec.progressToken); put("client_session_id", spec.sessionId)
            put("position_ms", positionMs.coerceAtLeast(0)); put("duration_ms", durationMs.takeIf { it > 0 })
            put("state", if (state == "completed") "completed_candidate" else state)
            completionEligible?.let { put("completion_eligible", it) }
            put("device_id", deviceId); put("decision", spec.decision)
            put("delivery_mode", if (spec.isCloudDirect) "cloud_direct" else "server_proxy"); watchedMs?.let { put("watched_ms", it.coerceAtLeast(0)) }
        }

    private fun JSONObject.matchesEpisodeSelection(item: MediaItem, part: Int): Boolean =
        (isNull("part_id") || exactPositiveInt("part_id") == part) &&
            (isNull("metadata_item_id") || exactPositiveInt("metadata_item_id") == item.id) &&
            (isNull("library_view_id") || exactPositiveInt("library_view_id") == item.libraryId) &&
            (isNull("view_item_id") || exactPositiveInt("view_item_id") == item.viewItemId) &&
            (isNull("show_id") || exactPositiveInt("show_id") == item.showId) &&
            (isNull("spoiler_enabled") || booleanOrNull("spoiler_enabled") == item.isSpoiler) &&
            (isNull("season_number") || opt("season_number").toString().toIntOrNull() == item.seasonNumber) &&
            (isNull("episode_number") || opt("episode_number").toString().toIntOrNull() == item.episodeNumber)

    private fun decisionBody(item: MediaItem, partId: Int? = null): JSONObject = JSONObject().apply {
        if (!item.playable) throw ApiException("영화 또는 회차를 선택하세요.")
        val viewItemId = item.viewItemId ?: throw ApiException("재생에 필요한 라이브러리 항목 정보가 없습니다. 목록을 다시 불러오세요.")
        if (partId != null) put("part_id", partId) else put("metadata_item_id", item.id)
        put("library_view_id", item.libraryId); put("view_item_id", viewItemId)
        put("platform", "mobile"); put("client_app", "android"); put("device_id", deviceId)
        // MPV/FFmpeg handles native formats; a browser-only profile would incorrectly
        // force the server to transcode codecs the Android player can decode directly.
    }

    private fun contextQuery(context: String?, viewId: Int, viewItemId: Int?): String =
        if (context != null) "playback_context_token=${encode(context)}"
        else "library_view_id=$viewId&view_item_id=${viewItemId ?: throw ApiException("재생 권한 정보를 받지 못했습니다.")}"

    private fun JSONObject.exactPositiveInt(key: String): Int? = runCatching {
        val raw = opt(key)
        if (raw !is Number && raw !is String) return@runCatching null
        java.math.BigDecimal(raw.toString()).intValueExact().takeIf { it > 0 }
    }.getOrNull()

    internal fun parseMedia(row: JSONObject, libraryId: Int, fallbackType: String, previous: MediaItem? = null): MediaItem {
        val type = when (val raw = row.stringOrNull("item_type") ?: row.stringOrNull("type") ?: row.opt("metadata_type")?.toString()) {
            "1", "movie" -> "movie"; "2", "tv", "show" -> "show"; "3", "season" -> "season"
            "4", "episode" -> "episode"; else -> if (raw == "null") fallbackType else raw ?: fallbackType
        }
        val id = row.intOrNull("id") ?: row.intOrNull("metadata_item_id") ?: previous?.id
            ?: throw ApiException("서버의 미디어 항목 정보가 올바르지 않습니다.")
        val season = row.numberOrNull("season_number") ?: if (type == "season")
            row.numberOrNull("logical_season_no") ?: row.numberOrNull("base_season_no") ?: row.numberOrNull("index_") else null
        val episode = row.numberOrNull("episode_number") ?: if (type == "episode") row.numberOrNull("index_") else null
        val duration = row.optLong("duration_ms").takeIf { it > 0 }
            ?: (row.optDouble("duration_sec", 0.0) * 1000).toLong().takeIf { it > 0 } ?: previous?.durationMs ?: 0
        val title = row.stringOrNull("title") ?: row.stringOrNull("name")
            ?: if (type == "season") "시즌 ${season ?: ""}".trim() else previous?.title ?: "제목 없음"
        val poster = row.stringOrNull("thumb_url") ?: row.stringOrNull("poster_url") ?: row.stringOrNull("show_thumb_url")
        val thumbnail = sequenceOf("thumb_url", "still_url", "thumbnail_url").mapNotNull { field ->
            row.stringOrNull(field)?.let { runCatching { absoluteUrl(it) }.getOrNull() }
        }.firstOrNull()
        val backdrop = row.stringOrNull("art_url") ?: row.stringOrNull("backdrop_url") ?: row.stringOrNull("show_art_url")
        val watched = row.watchedState() ?: previous?.watched ?: false
        val position = if (!row.isNull("position_ms")) row.optLong("position_ms").coerceAtLeast(0) else previous?.resumeMs ?: 0
        val viewItemId = row.intOrNull("view_item_id") ?: previous?.viewItemId
        val exactPrevious = previous?.takeIf {
            it.id == id && it.libraryId == libraryId && it.type == type && it.viewItemId == viewItemId
        }
        val hintContextMatches = id > 0 && libraryId > 0 && viewItemId?.let { it > 0 } == true &&
            (row.isNull("id") || row.exactPositiveInt("id") == id) &&
            (row.isNull("library_view_id") || row.exactPositiveInt("library_view_id") == libraryId) &&
            (row.isNull("view_item_id") || row.exactPositiveInt("view_item_id") == viewItemId) &&
            (row.isNull("metadata_item_id") || row.exactPositiveInt("metadata_item_id") == id)
        val playbackPart = if (!hintContextMatches || type !in setOf("movie", "episode")) null
            else if (row.has("part_id")) row.exactPositiveInt("part_id") else exactPrevious?.playbackPartId
        return MediaItem(id, libraryId, title, type, row.stringOrNull("summary") ?: previous?.summary ?: "",
            poster?.let { runCatching { absoluteUrl(it) }.getOrNull() } ?: previous?.poster,
            duration, season ?: previous?.seasonNumber, episode ?: previous?.episodeNumber,
            viewItemId, row.intOrNull("show_id") ?: previous?.showId,
            if (watched) 0 else position, watched,
            row.stringOrNull("show_title") ?: previous?.showTitle,
            row.stringOrNull("subtitle") ?: previous?.displaySubtitle,
            backdrop?.let { runCatching { absoluteUrl(it) }.getOrNull() } ?: previous?.backdrop,
            previous?.isSpoiler == true || row.booleanOrNull("spoiler_enabled") == true,
            if (row.has("markers") && !row.isNull("markers")) PlaybackMarker.parse(row.opt("markers"), duration)
                else previous?.markers ?: emptyList(), previous?.folderKey, previous?.navigationPartId,
            thumbnail ?: previous?.thumbnail, playbackPart,
            mediaYear(row) ?: previous?.year, mediaGenres(row).ifEmpty { previous?.genres.orEmpty() },
            when {
                watched -> MediaWatchState.WATCHED
                !row.isNull("position_ms") && position > 0 -> MediaWatchState.IN_PROGRESS
                !row.isNull("position_ms") || row.watchedState() == false -> MediaWatchState.UNWATCHED
                else -> previous?.watchState
            }, row.numberOrNull("episode_count")?.takeIf { it >= 0 } ?: previous?.episodeCount,
            mediaAddedAt(row) ?: previous?.addedAtMs,
            mediaProductionCountries(row).ifEmpty { previous?.productionCountries.orEmpty() },
            mediaOriginalLanguage(row) ?: previous?.originalLanguage,
            releaseDate = mediaReleaseDate(row) ?: exactPrevious?.releaseDate,
            resolutionLabel = mediaResolutionLabel(row.stringOrNull("resolution_label") ?: row.stringOrNull("resolution"))
                ?: exactPrevious?.resolutionLabel)
    }

    private fun JSONObject.watchedState(): Boolean? = when {
        !isNull("completed") -> optBoolean("completed")
        !isNull("watched") -> optBoolean("watched")
        optString("state") == "completed" -> true
        else -> null
    }

    internal fun progressFor(value: Any, itemId: Int): JSONObject? {
        val obj = value as? JSONObject
        obj?.optJSONObject(itemId.toString())?.let { return it }
        obj?.optJSONObject("progress")?.let { nested ->
            nested.optJSONObject(itemId.toString())?.let { return it }
        }
        if (obj?.optInt("metadata_item_id") == itemId) return obj
        return rows(value, "items", "progress").firstOrNull {
            it.optInt("metadata_item_id", it.optInt("item_id", it.optInt("id"))) == itemId
        }
    }

    private fun resolve(path: String): HttpUrl = origin.resolve(path)
        ?: throw ApiException("서버 주소가 올바르지 않습니다.")
    private fun sameOrigin(url: HttpUrl): Boolean = url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port
    private fun encode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

    private suspend fun request(path: String, body: JSONObject? = null, authenticated: Boolean = true, method: String = "POST", responseLimit: Long? = null,
        spoiler: Boolean = false, spoilerToken: String? = null, expectContinueResponse: Boolean = false,
        singleAttempt: Boolean = false, lane: ShyniRequestLane? = null, expectedToken: String? = null,
        onEnqueued: (() -> Unit)? = null, failFastAuthorization: Boolean = false,
        startupRead: Boolean = false): Any = withContext(Dispatchers.Default) {
        val url = resolve(path)
        if (!sameOrigin(url)) throw ApiException("다른 서버로 인증 정보를 전달할 수 없습니다.")
        val builder = Request.Builder().url(url).header("Accept", "application/json")
            .header("X-Device-Id", deviceId)
        if (authenticated) {
            val currentToken = token?.takeIf { it.isNotBlank() } ?: throw ApiException("로그인이 필요합니다.", 401)
            if (expectedToken != null && currentToken != expectedToken) throw ApiException("로그인 정보가 변경되었습니다. 다시 여세요.", 401)
            sessionHeaders(currentToken).forEach { (name, value) -> builder.header(name, value) }
        }
        if (spoiler) {
            val grant = spoilerToken ?: spoilerGrant()?.token
                ?: throw ApiException("스포일러 표시가 잠겼습니다. PIN으로 다시 열어 주세요.", 403)
            builder.header("X-Shyni-Spoiler", grant)
        }
        body?.let { builder.method(method, it.toString().toRequestBody("application/json; charset=utf-8".toMediaType())) }
        val transport = if (startupRead && body == null) startupCatalog
            else requestLanes.client(url.encodedPath, body != null, method, lane, singleAttempt)
        val call = transport.newCall(builder.build())
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(ApiException("서버 연결에 실패했습니다. 주소와 네트워크를 확인하세요.").apply { initCause(e) })
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use {
                            // A short optional-read deadline must not hide an already received
                            // authorization denial while its explanatory body is still arriving.
                            if (failFastAuthorization && it.code in setOf(401, 403))
                                throw ApiException(errorMessage(null, it.code), it.code)
                            val responseBody = it.body
                            val text = if (responseLimit == null) responseBody?.string().orEmpty() else {
                                if (responseBody != null && responseBody.contentLength() > responseLimit) throw ApiException("서버 응답이 너무 큽니다.")
                                val buffer = okio.Buffer()
                                val source = responseBody?.source()
                                if (source != null) while (source.read(buffer, 65_536) >= 0) {
                                    if (buffer.size > responseLimit) throw ApiException("서버 응답이 너무 큽니다.")
                                    if (!continuation.isActive) return
                                }
                                buffer.readUtf8().removePrefix("\uFEFF")
                            }
                            val json = runCatching { JSONTokener(text).nextValue() }.getOrNull()
                            if (!it.isSuccessful) throw ApiException(errorMessage(json, it.code), it.code)
                            if (expectContinueResponse && json == null) throw ContinueWatchingResponseException()
                            // Current Shyni web servers may issue an HttpOnly session
                            // instead of a JSON bearer. Keep that session scoped to
                            // this origin, encrypted by SessionStore like a bearer.
                            val cookieLogin = path in setOf("/auth/login", "/auth/login/totp") ||
                                (path == "/auth/tv-login/pairing/claim" && json is JSONObject && json.opt("status") == "approved")
                            if (!authenticated && cookieLogin && json is JSONObject &&
                                !json.optBoolean("require_totp") && json.stringOrNull("token") == null) {
                                val cookie = Cookie.parseAll(url, it.headers).filter { value -> value.matches(origin) }
                                    .joinToString("; ") { value -> "${value.name}=${value.value}" }
                                if (cookie.isNotBlank()) json.put("token", "cookie:$cookie")
                            }
                            json ?: if (it.code == 204 || text.isBlank()) JSONObject()
                                else throw ApiException("서버 응답을 읽을 수 없습니다.")
                        }
                        if (continuation.isActive) continuation.resume(result)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            })
            onEnqueued?.invoke()
        }
    }

    private fun errorMessage(json: Any?, status: Int): String {
        if (status in 300..399) return "서버가 다른 주소로 이동했습니다. 설정에서 최종 서버 주소를 입력하세요."
        val detail = (json as? JSONObject)?.opt("detail")
        return when (detail) {
            is String -> detail
            is JSONObject -> detail.stringOrNull("message") ?: detail.stringOrNull("reason_text") ?: "요청을 처리할 수 없습니다. ($status)"
            else -> when (status) { 401 -> "로그인이 만료되었거나 계정 정보가 올바르지 않습니다."; 403 -> "이 항목에 접근할 권한이 없습니다."; else -> "요청을 처리할 수 없습니다. ($status)" }
        }
    }

    private fun sessionHeaders(value: String): Map<String, String> {
        require(!value.contains('\r') && !value.contains('\n')) { "잘못된 로그인 세션입니다." }
        return if (value.startsWith("cookie:")) mapOf("Cookie" to value.removePrefix("cookie:"))
            else mapOf("Authorization" to "Bearer $value")
    }

    private fun Any.objectValue(): JSONObject = this as? JSONObject ?: throw ApiException("서버 응답 형식이 올바르지 않습니다.")
    private fun JSONObject.numberOrNull(key: String): Int? = if (isNull(key)) null else optInt(key).takeIf { it >= 0 }
    private fun rows(value: Any, vararg keys: String): List<JSONObject> = rowSequence(value, *keys).toList()

    private fun rowArray(value: Any, vararg keys: String): JSONArray =
        when (value) {
            is JSONArray -> value
            is JSONObject -> (keys.asSequence() + sequenceOf("items", "results"))
                .mapNotNull { value.optJSONArray(it) }.firstOrNull() ?: JSONArray()
            else -> JSONArray()
        }

    private fun rowSequence(value: Any, vararg keys: String): Sequence<JSONObject> {
        val array = rowArray(value, *keys)
        return (0 until array.length()).asSequence().mapNotNull { array.optJSONObject(it) }
    }

    companion object {
        const val PAGE_SIZE = 60
        const val RECENT_ITEMS_PER_LIBRARY = 20
        private const val PLAYBACK_PROGRESS_BUDGET_MS = 2_000L
    }
}
