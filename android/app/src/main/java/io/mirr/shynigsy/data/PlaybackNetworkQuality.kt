package io.mirr.shynigsy.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.URI

internal enum class PlaybackNetwork { CELLULAR, WIFI, OTHER, UNKNOWN }

/** A route snapshot, not a metering policy. A metered Wi-Fi connection is still Wi-Fi. */
internal fun playbackNetwork(
    connected: Boolean,
    internet: Boolean,
    validated: Boolean,
    cellular: Boolean,
    wifi: Boolean,
    ethernet: Boolean = false,
    vpn: Boolean = false,
): PlaybackNetwork = when {
    !connected || !internet || !validated -> PlaybackNetwork.UNKNOWN
    // VPN transports include their underlying route when Android can identify it.
    // Mixed or VPN-only transports do not establish that traffic uses mobile data.
    cellular && (wifi || ethernet) -> PlaybackNetwork.UNKNOWN
    cellular -> PlaybackNetwork.CELLULAR
    wifi -> PlaybackNetwork.WIFI
    ethernet -> PlaybackNetwork.OTHER
    vpn -> PlaybackNetwork.UNKNOWN
    else -> PlaybackNetwork.OTHER
}

internal fun currentPlaybackNetwork(context: Context): PlaybackNetwork = runCatching {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return@runCatching PlaybackNetwork.UNKNOWN
    val network = manager.activeNetwork ?: return@runCatching PlaybackNetwork.UNKNOWN
    val caps = manager.getNetworkCapabilities(network) ?: return@runCatching PlaybackNetwork.UNKNOWN
    playbackNetwork(
        connected = true,
        internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
        wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
        ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
        vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
    )
}.getOrDefault(PlaybackNetwork.UNKNOWN)

/**
 * Apply once when starting a file, after its resume position is resolved. Never call
 * for a network-change notification, stream renewal or engine switch. A manual
 * choice (including original/null) follows next/previous files in the same player.
 */
internal suspend fun applyPlaybackNetworkQuality(
    spec: PlaybackSpec,
    network: PlaybackNetwork,
    previous: PlaybackSpec? = null,
    convert: suspend (PlaybackSpec, Int?, Long) -> PlaybackSpec,
): PlaybackSpec {
    val explicit = previous?.qualitySelectionExplicit ?: spec.qualitySelectionExplicit
    val desiredHeight = when {
        explicit -> if (previous != null) previous.conversionHeight else spec.conversionHeight
        network == PlaybackNetwork.CELLULAR -> 480
        else -> spec.conversionHeight
    }
    val source = spec.copy(qualitySelectionExplicit = explicit)
    if (desiredHeight == source.conversionHeight) return source
    val uri = runCatching { URI(source.url) }.getOrNull()
    val remote = source.url.startsWith("https:", true) || source.url.startsWith("http:", true)
    if (!remote) return source
    if (uri?.host.isNullOrBlank() || source.itemId <= 0 || source.libraryId <= 0 || source.partId <= 0) {
        throw ApiException("데이터 절약 변환에 필요한 원본 파일 정보를 확인하지 못했습니다. 작품 목록에서 다시 재생해 주세요.")
    }

    // Deliberately propagate refusal/timeout: data saving must not fall back to
    // downloading the original. The existing playback error UI allows retry.
    val converted = try {
        convert(source, desiredHeight, source.resumeMs)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        if (!explicit && network == PlaybackNetwork.CELLULAR && desiredHeight == 480) {
            throw mobileConversionFailure(failure)
        }
        throw failure
    }
    if (converted.conversionHeight != desiredHeight) {
        throw ApiException("요청한 데이터 절약 화질을 확인하지 못했습니다. 다시 재생해 주세요.")
    }
    return converted.copy(qualitySelectionExplicit = explicit, navigationQuery = source.navigationQuery)
}

/** Never display a raw network exception or server response. They can contain signed URLs. */
private fun mobileConversionFailure(error: Exception): ApiException {
    val status = (error as? ApiException)?.status ?: 0
    val reason = when {
        status == 401 -> "로그인이 만료됐습니다. 다시 로그인해 주세요."
        status == 403 && error.message?.startsWith("최대 동시 스트림 수") == true ->
            "동시 재생 한도에 도달했습니다. 다른 재생을 종료한 뒤 다시 시도해 주세요."
        status == 403 -> "서버가 재생 또는 변환 권한을 허용하지 않았습니다."
        status == 408 || status == 504 || error is java.net.SocketTimeoutException ||
            error.cause is java.net.SocketTimeoutException -> "변환 준비 시간이 초과됐습니다. 잠시 후 다시 시도해 주세요."
        status == 429 -> "서버 요청이 많습니다. 잠시 후 다시 시도해 주세요."
        status == 503 && error.message?.contains("슬롯이 가득") == true ->
            "서버가 다른 영상을 변환 중입니다. 잠시 후 다시 시도해 주세요."
        status == 400 && error.message?.contains("HDR 톤매핑") == true -> "서버가 이 영상의 HDR 변환을 지원하지 않습니다."
        status in 500..599 -> "서버가 지금 변환을 시작할 수 없습니다. 서버의 변환 상태를 확인해 주세요."
        status != 0 -> "서버가 변환 요청을 처리하지 못했습니다."
        error is IOException || error.cause is IOException -> "서버와 통신하지 못했습니다. 데이터 연결을 확인해 주세요."
        error.message == AUDIO_INDEX_MISSING -> AUDIO_INDEX_MISSING
        error.message == AUDIO_SELECTION_CHANGED -> AUDIO_SELECTION_CHANGED
        error.message == AAC_OUTPUT_UNCONFIRMED -> AAC_OUTPUT_UNCONFIRMED
        error.message == AAC_CONTEXT_UNAVAILABLE -> AAC_CONTEXT_UNAVAILABLE
        error.message?.contains("AAC") == true -> "선택한 음성을 AAC로 변환할 수 있는지 확인하지 못했습니다."
        else -> "서버에서 이 파일의 변환을 확인하지 못했습니다. 다른 버전이 있다면 선택해 주세요."
    }
    val code = if (status in 400..599) " (HTTP $status)" else ""
    return ApiException("모바일 데이터 480p · $reason$code", status).apply { initCause(error) }
}
