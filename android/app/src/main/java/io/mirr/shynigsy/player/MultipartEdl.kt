package io.mirr.shynigsy.player

/** Build only after each source URL has passed the server's authorization check.
 * The byte-length escape keeps URI delimiters inside the URL, including Unicode.
 * This value contains credentials and must never be persisted or logged. */
internal fun multipartEdl(authenticatedUrls: List<String>, durationsMs: List<Long>): String {
    require(authenticatedUrls.size >= 2 && authenticatedUrls.size == durationsMs.size)
    return authenticatedUrls.zip(durationsMs).joinToString(separator = ";", prefix = "edl://!no_chapters;") { (url, duration) ->
        require(url.isNotEmpty() && duration > 0)
        val seconds = java.math.BigDecimal.valueOf(duration, 3).stripTrailingZeros().toPlainString()
        "%${url.toByteArray(Charsets.UTF_8).size}%$url,length=$seconds"
    }
}
