package io.mirr.shynigsy.player

/** A queued HLS seek may replace its own target, but must not compete with another playback handoff. */
internal fun mayAcceptHlsSeek(
    currentPlayer: Boolean,
    closing: Boolean,
    ownSeekRunning: Boolean,
    refreshing: Boolean,
    conversionLoading: Boolean,
    navigationLoading: Boolean,
    spoilerRotating: Boolean,
): Boolean = currentPlayer && !closing && !conversionLoading && !navigationLoading && !spoilerRotating &&
    (!refreshing || ownSeekRunning)
