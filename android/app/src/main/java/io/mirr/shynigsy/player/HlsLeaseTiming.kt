package io.mirr.shynigsy.player

/** Reserve the control request's four-second timeout before the server's advertised idle deadline. */
internal class HlsLeaseTiming(idleTtlSeconds: Int) {
    private val ttlMs = idleTtlSeconds.takeIf { it in 1..86_400 }?.toLong()?.times(1_000) ?: 90_000L
    val keepaliveMs = (ttlMs / 3).coerceIn(1_000, 30_000)
    val backgroundRenewAfterMs = (ttlMs - keepaliveMs - 4_000).coerceAtLeast(0)
}
