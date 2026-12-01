package io.mirr.shynigsy.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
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
            throw ApiException("모바일 데이터용 480p 변환을 준비하지 못했습니다. 서버의 변환 설정을 확인하거나 Wi-Fi에서 다시 재생해 주세요.",
                (failure as? ApiException)?.status ?: 0)
        }
        throw failure
    }
    if (converted.conversionHeight != desiredHeight) {
        throw ApiException("요청한 데이터 절약 화질을 확인하지 못했습니다. 다시 재생해 주세요.")
    }
    return converted.copy(qualitySelectionExplicit = explicit, navigationQuery = source.navigationQuery)
}
