package io.mirr.shynigsy.player.subtitles

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import java.io.IOException

private const val LOOK_AHEAD_MS = 24_000L
private val fragmentName = Regex("""(index[0-9]{1,10}\.vtt)(?:\?ticket=[A-Za-z0-9_%~.+=-]+)?""")

private data class Fragment(val name: String, val startMs: Long, val endMs: Long)

/** Shyni serves a growing EVENT playlist. Do not copy a URL or credential from its body. */
private fun fragments(manifest: String): List<Fragment> = buildList {
    var elapsed = 0L
    var duration = 0L
    for (line in manifest.lineSequence().map(String::trim)) {
        if (line.startsWith("#EXTINF:")) {
            duration = line.substringAfter(':').substringBefore(',').toDoubleOrNull()
                ?.takeIf { it.isFinite() && it > 0 && it <= 600 }?.let { (it * 1000).toLong() } ?: 0
        }
        if (line.isEmpty() || line.startsWith('#')) continue
        val start = elapsed
        elapsed += duration
        duration = 0L
        val name = fragmentName.matchEntire(line)?.groupValues?.get(1) ?: continue
        add(Fragment(name, start, elapsed))
    }
}

/**
 * Read the encoder's text output without asking the server to read a second
 * copy of the whole movie. Both engines expose time on the source-file clock.
 * An explicit seek creates a new session and cancels this collector.
 */
internal suspend fun SubtitleLoader.streamHlsSubtitles(
    playlist: HttpUrl,
    startMs: Long,
    positionMs: () -> Long,
    onTimeline: (SubtitleTimeline) -> Unit,
): Boolean {
    if (startMs !in 0..Long.MAX_VALUE - 604_800_000L || playlist.pathSegments.last() != "index_vtt.m3u8" ||
        playlist.username.isNotEmpty() || playlist.password.isNotEmpty() || playlist.fragment != null ||
        playlist.querySize != 1 || playlist.queryParameter("ticket").isNullOrBlank()) return false
    val seen = mutableSetOf<String>()
    val cues = linkedSetOf<ManualSubtitleCue>()
    var stalled = 0
    var failures = 0
    var covered = 0L
    fun now() = (positionMs() - startMs).coerceAtLeast(0)
    while (true) {
        currentCoroutineContext().ensureActive()
        val manifest = try {
            previewText(playlist)
        } catch (error: IOException) {
            if (error is SubtitleLoadException && error.status in setOf(401, 403)) throw error
            if (++stalled >= 3) return false
            delay(750)
            continue
        }
        if (!manifest.startsWith("#EXTM3U")) return false
        val before = seen.size
        val parts = withContext(Dispatchers.Default) { fragments(manifest) }
        for (part in parts) {
            if (part.name in seen) continue
            if (seen.size >= 32_768) return false
            while (part.startMs > now() + LOOK_AHEAD_MS) delay(1_000)
            if (part.endMs > 0 && part.endMs < now() - 30_000) {
                seen.add(part.name)
                continue
            }
            val url = playlist.newBuilder().setPathSegment(playlist.pathSegments.lastIndex, part.name).build()
            val vtt = try {
                previewText(url)
            } catch (error: IOException) {
                if (error is SubtitleLoadException && error.status in setOf(401, 403)) throw error
                if (++failures >= 3) return false
                continue
            }
            if (!vtt.startsWith("WEBVTT") || vtt.contains("X-TIMESTAMP-MAP", ignoreCase = true)) continue
            failures = 0
            seen.add(part.name)
            covered = maxOf(covered, part.endMs)
            val keepAfter = startMs + now() - 120_000
            val timeline = withContext(Dispatchers.Default) {
                var changed = cues.removeAll { it.endMs < keepAfter }
                for (cue in parseManualSubtitleCues(vtt)) {
                    if (cue.startMs < 0 || cue.endMs <= cue.startMs || cue.endMs > 604_800_000L) continue
                    if (cues.add(cue.copy(startMs = startMs + cue.startMs, endMs = startMs + cue.endMs))) changed = true
                    if (cues.size >= 1_024) break
                }
                if (changed) SubtitleTimeline(cues.toList()) else null
            }
            currentCoroutineContext().ensureActive()
            if (timeline != null) onTimeline(timeline)
            if (cues.size >= 1_024) return false
        }
        if (manifest.contains("#EXT-X-ENDLIST")) return seen.isNotEmpty() && failures == 0
        // Keep the growing playlist off the wire while playback is paused or
        // the current batch is well ahead. Bound retries on a stale rendition.
        while (covered > now() + 12_000) delay(1_000)
        stalled = if (before == seen.size) stalled + 1 else 0
        if (stalled >= 6) return false
        delay(if (covered <= now() + 3_000) 1_000 else 2_500)
    }
}
