package io.mirr.shynigsy.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.time.OffsetDateTime

/** The server's proof that both delivery origins contain the same immutable bytes. */
data class CloudPlaybackAsset(val id: String, val revision: String, val contentLength: Long, val container: String?) {
    internal fun asJson() = JSONObject().put("asset_id", id).put("revision", revision)
        .put("content_length", contentLength).put("container", container)
        .put("accept_ranges", true).put("byte_identity_verified", true)
}

/** Credentials belong only to this authenticated playback. Never log this object. */
data class CloudPlaybackSource(
    val status: String,
    val provider: String,
    val asset: CloudPlaybackAsset,
    val credentialGeneration: String?,
    val refreshAtMs: Long,
    val contextExpiresAtMs: Long,
    val mediaUrl: String,
    val mediaHeaders: Map<String, String>,
    internal val authorizationScope: String,
) {
    override fun toString() = "CloudPlaybackSource(status=$status, provider=$provider)"
    internal fun asJson() = JSONObject().put("status", status).put("provider", provider).put("asset", asset.asJson())
        .put("generation", credentialGeneration).put("refreshAtMs", refreshAtMs).put("contextExpiresAtMs", contextExpiresAtMs)
        .put("mediaUrl", mediaUrl).put("mediaHeaders", JSONObject(mediaHeaders)).put("authorizationScope", authorizationScope)

    companion object {
        internal fun fromJson(json: JSONObject, partId: Int): CloudPlaybackSource {
            val status = json.getString("status").also { cloudCheck(it in setOf("ready", "preparing")) }
            val headers = cloudHeaders(json.getJSONObject("mediaHeaders"), null)
            return CloudPlaybackSource(status, json.getString("provider").also { cloudCheck(it in CLOUD_PROVIDERS) },
                cloudAsset(json.getJSONObject("asset"), partId), cloudText(json, "generation", 160),
                json.getLong("refreshAtMs"), json.getLong("contextExpiresAtMs"), json.getString("mediaUrl"), headers,
                json.getString("authorizationScope"))
        }
    }
}

internal data class CloudPlaybackBundle(val source: CloudPlaybackSource, val streamTicket: String, val contextToken: String?) {
    override fun toString() = "CloudPlaybackBundle(status=${source.status})"
}

private val CLOUD_PROVIDERS = setOf("gdrive", "open115")
internal val CLOUD_AUTH_ERRORS = setOf("authError", "invalidCredentials", "ACCESS_TOKEN_EXPIRED", "UNAUTHENTICATED")

/** Provider error codes only, never substring-match a message such as a quota/permission denial. */
fun cloudAuthenticationError(responseBody: ByteArray): String? {
    if (responseBody.size > 8_192) return null
    val error = runCatching { JSONObject(responseBody.toString(Charsets.UTF_8)).optJSONObject("error") }.getOrNull() ?: return null
    error.optString("status").takeIf { it in CLOUD_AUTH_ERRORS }?.let { return it }
    val errors = error.optJSONArray("errors") ?: return null
    for (index in 0 until minOf(errors.length(), 16)) {
        errors.optJSONObject(index)?.optString("reason")?.takeIf { it in CLOUD_AUTH_ERRORS }?.let { return it }
    }
    return null
}
private fun cloudCheck(valid: Boolean) {
    if (!valid) throw ApiException("서버의 클라우드 재생 정보가 일치하지 않습니다.", 502)
}

internal fun cloudText(json: JSONObject, name: String, limit: Int = 16_384): String? {
    if (!json.has(name) || json.isNull(name)) return null
    val value = json.opt(name)
    cloudCheck(value is String && value.isNotBlank() && value.length <= limit && value.none { it.code < 32 || it.code == 127 })
    return value as String
}

private fun cloudPositiveLong(json: JSONObject, name: String): Long {
    val raw = json.opt(name)
    cloudCheck(raw is Number || raw is String)
    val value = runCatching { java.math.BigDecimal(raw.toString()).longValueExact() }.getOrNull()
    cloudCheck(value != null && value > 0)
    return value!!
}

internal fun cloudAsset(json: JSONObject, partId: Int): CloudPlaybackAsset {
    val id = cloudText(json, "asset_id", 100)
    cloudCheck(id == "part-$partId" && json.opt("accept_ranges") == true && json.opt("byte_identity_verified") == true)
    return CloudPlaybackAsset(id!!, cloudText(json, "revision", 512) ?: throw ApiException("클라우드 파일의 변경 이력을 확인하지 못했습니다.", 502),
        cloudPositiveLong(json, "content_length"), cloudText(json, "container", 64))
}

internal fun cloudHeaders(json: JSONObject, accountToken: String?): Map<String, String> {
    cloudCheck(json.length() <= 12)
    val result = LinkedHashMap<String, String>()
    val names = mutableSetOf<String>()
    for (key in json.keys()) {
        val canonical = key.lowercase()
        cloudCheck(canonical in setOf("authorization", "user-agent", "referer", "origin", "accept", "accept-language") && names.add(canonical))
        val value = cloudText(json, key) ?: throw ApiException("클라우드 재생 헤더가 올바르지 않습니다.", 502)
        if (canonical == "authorization") {
            val accountSecrets = if (accountToken?.startsWith("cookie:") == true)
                accountToken.removePrefix("cookie:").split(';').mapNotNull { it.trim().substringAfter('=', "").takeIf(String::isNotBlank) }
            else listOfNotNull(accountToken)
            cloudCheck(value.startsWith("Bearer ") && value.length > 7 && accountSecrets.none { value == "Bearer $it" })
        }
        result[key] = value
    }
    return result
}

internal fun cloudMediaUrl(value: String, server: HttpUrl): HttpUrl {
    val url = value.toHttpUrlOrNull()
    cloudCheck(url != null && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null)
    // HTTP is allowed only for a local synthetic/local relay origin; provider credentials use TLS.
    val loopback = setOf("127.0.0.1", "localhost", "::1")
    cloudCheck(url!!.isHttps || (url.host in loopback && server.host in loopback))
    cloudCheck(url.host != server.host || url.port != server.port || url.scheme != server.scheme)
    return url
}

internal fun parseCloudPlaybackBundle(
    body: JSONObject, server: HttpUrl, partId: Int, authorizationScope: String, accountToken: String,
    providerHint: String? = null, previous: CloudPlaybackSource? = null,
    expectedAsset: CloudPlaybackAsset? = null, nowMs: Long = System.currentTimeMillis(),
): CloudPlaybackBundle {
    val status = cloudText(body, "status", 32)
    cloudCheck(status in setOf("ready", "preparing"))
    if (body.has("part_id")) cloudCheck(cloudPositiveLong(body, "part_id") == partId.toLong())
    else cloudCheck(status == "preparing")
    val asset = cloudAsset(body.optJSONObject("asset") ?: throw ApiException("클라우드 파일 정보를 받지 못했습니다.", 502), partId)
    cloudCheck(expectedAsset == null || expectedAsset == asset)
    cloudCheck(previous == null || previous.asset == asset)
    val provider = cloudText(body, "provider", 32) ?: providerHint ?: previous?.provider
    cloudCheck(provider in CLOUD_PROVIDERS && (previous == null || previous.provider == provider))
    val ticket = cloudText(body, "stream_ticket") ?: throw ApiException("클라우드 자막 재생 권한을 받지 못했습니다.", 502)
    val context = cloudText(body, "playback_context_token")
    if (status == "preparing") {
        cloudCheck(cloudText(body, "updates_url") == "/ws/playback/cloud-source")
        val url = server.resolve(cloudText(body, "url") ?: "")
        cloudCheck(url != null && url.scheme == server.scheme && url.host == server.host && url.port == server.port &&
            url.encodedPath == "/stream/$partId" && url.queryParameter("ticket") == ticket && url.username.isEmpty() && url.password.isEmpty())
        cloudCheck((body.optJSONObject("headers") ?: JSONObject()).length() == 0)
        val credentials = body.optJSONObject("cloud_credentials")
        val generation = credentials?.let { cloudText(it, "credential_generation", 160) }
        val headers = credentials?.optJSONObject("headers")?.let { cloudHeaders(it, accountToken) }.orEmpty()
        cloudCheck(headers.isEmpty() || generation != null)
        return CloudPlaybackBundle(CloudPlaybackSource("preparing", provider!!, asset, generation,
            0, 0, url.toString(), headers, authorizationScope), ticket, context)
    }
    val generation = cloudText(body, "credential_generation", 160)
    cloudCheck(generation != null)
    val headers = if (body.has("headers")) cloudHeaders(body.optJSONObject("headers")
        ?: throw ApiException("클라우드 재생 헤더가 올바르지 않습니다.", 502), accountToken)
    else {
        cloudCheck(previous != null && previous.credentialGeneration == generation)
        previous!!.mediaHeaders
    }
    cloudCheck(provider != "gdrive" || headers.keys.any { it.equals("authorization", true) })
    val url = cloudMediaUrl(cloudText(body, "url") ?: cloudText(body, "media_url")
        ?: throw ApiException("클라우드 재생 주소를 받지 못했습니다.", 502), server)
    body.optString("media_url").takeIf { it.isNotEmpty() }?.let { cloudCheck(it == url.toString()) }
    cloudCheck(cloudText(body, "refresh_endpoint") == "/playback/cloud-direct/$partId/refresh")
    val refreshSeconds = cloudPositiveLong(body, "refresh_after_sec")
    cloudCheck(refreshSeconds <= 86_400)
    val serverTime = cloudText(body, "server_time")?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }
    val expires = cloudText(body, "context_expires_at")?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }
    cloudCheck(context != null && serverTime != null && expires != null && expires > serverTime && expires - serverTime <= 7 * 86_400_000L)
    val contextLifetime = expires!! - serverTime!!
    val refreshDelay = minOf(refreshSeconds * 1000, (contextLifetime - 30_000).coerceAtLeast(1_000))
    return CloudPlaybackBundle(CloudPlaybackSource("ready", provider!!, asset, generation, nowMs + refreshDelay,
        nowMs + contextLifetime, url.toString(), headers, authorizationScope), ticket, context)
}
