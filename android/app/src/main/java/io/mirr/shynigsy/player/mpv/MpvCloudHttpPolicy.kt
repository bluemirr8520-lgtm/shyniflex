package io.mirr.shynigsy.player.mpv

/** A negotiated cloud URL is a single byte source, not permission to send its headers elsewhere. */
internal fun mpvCloudHttpOptions(cloudDirect: Boolean): Map<String, String> =
    if (cloudDirect) mapOf("stream-lavf-o" to "max_redirects=0", "access-references" to "no") else emptyMap()
