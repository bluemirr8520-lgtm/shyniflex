package io.mirr.shynigsy.player

import io.mirr.shynigsy.data.MediaItem
import io.mirr.shynigsy.data.PlaybackNetwork
import io.mirr.shynigsy.data.PlaybackSpec
import io.mirr.shynigsy.data.ShyniClient
import io.mirr.shynigsy.data.applyPlaybackNetworkQuality

/** Only called after EOF and the next episode's identity and account checks. */
internal suspend fun ShyniClient.prepareContinuousEpisode(
    target: MediaItem,
    previous: PlaybackSpec,
    network: () -> PlaybackNetwork,
    rememberTransport: (PlaybackSpec) -> Unit,
): PlaybackSpec {
    // Let the server decision skip the unused original ticket for eligible cellular episodes.
    // Explicit choices (including original) still follow the normal quality path.
    val cellular = !previous.qualitySelectionExplicit && network() == PlaybackNetwork.CELLULAR
    val next = playback(target, deferSubtitles = true, deferHlsTransport = true, initialCellular480 = cellular)
        .copy(resumeMs = 0, navigationQuery = previous.navigationQuery)
    val quality = applyPlaybackNetworkQuality(next, network(), previous) { source, height, position ->
        convertInitialPlayback(source, height, position).also(rememberTransport)
    }
    return preparePlaybackTransport(quality).also(rememberTransport)
}
