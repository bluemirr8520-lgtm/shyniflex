package io.mirr.shynigsy.updates

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PublicUpdateFeedTest {
    private val repo = "https://github.com/$UPDATE_REPOSITORY/releases"
    private val shyni = "io.mirr.shyniflex.renewed"
    private val plex = "io.mirr.shyniflex.plex.renewed"
    private val feed = """
        <feed xmlns="http://www.w3.org/2005/Atom">
          <id>tag:github.com,2008:$repo</id>
          <entry><link rel="alternate" href="$repo/tag/plexmini-renewed-v1.0.50"/></entry>
          <entry><link rel="alternate" href="$repo/tag/v1.0.99-renewed"/></entry>
          <entry><link rel="alternate" href="$repo/tag/v1.0.148-renewed"/></entry>
          <entry><link rel="alternate" href="$repo/tag/v1.0.150-renewed-beta"/></entry>
          <entry><content><link rel="alternate" href="$repo/tag/v9.9.9-renewed"/></content></entry>
          <entry><link rel="alternate" href="https://example.org/tag/v2.2.2-renewed"/></entry>
        </feed>
    """.trimIndent()

    private fun manifest(pkg: String, change: JSONObject.() -> Unit = {}): JSONObject {
        val entry = JSONObject().put("versionCode", if (pkg == shyni) 149 else 51)
            .put("versionName", if (pkg == shyni) "1.0.148" else "1.0.50")
            .put("asset", if (pkg == shyni) "shyniflex-new.apk" else "PLEXMINI-1.0.50.apk")
            .put("channel", "stable").put("size", 123456).put("sha256", "1a".repeat(32)).apply(change)
        return JSONObject().put("schema", 1).put("packages", JSONObject().put(pkg, entry))
    }

    @Test fun mixedFeedSelectsHighestVersionWithOneManifestRequest() {
        val requests = mutableListOf<String>()
        val update = requireNotNull(publicUpdateCandidate(feed, shyni, 148) { requests += it; manifest(shyni) })
        assertEquals(listOf("$repo/download/v1.0.148-renewed/shyniflex-update.json"), requests)
        assertEquals("$repo/download/v1.0.148-renewed/shyniflex-new.apk", update.asset.url)
        assertEquals(123456L, update.asset.size)
        assertEquals(149L, update.versionCode)
    }

    @Test fun plexDownloadsOnlyFromItsOwnRelease() {
        val update = requireNotNull(publicUpdateCandidate(feed, plex, 50) {
            assertEquals("$repo/download/plexmini-renewed-v1.0.50/plexmini-update.json", it)
            manifest(plex)
        })
        assertEquals("$repo/download/plexmini-renewed-v1.0.50/PLEXMINI-1.0.50.apk", update.asset.url)
        assertEquals(51L, update.versionCode)
    }

    @Test fun sameOrOlderNeverTriggersInstall() {
        for (installed in 149L..150L) assertNull(publicUpdateCandidate(feed, shyni, installed) { manifest(shyni) })
    }

    @Test fun malformedOrAmbiguousManifestCannotSupplyUpdate() {
        val invalid = listOf(manifest(plex), manifest(shyni) { remove("channel") }, manifest(shyni) { put("channel", "beta") },
            manifest(shyni) { put("versionName", "9.9.9") }, manifest(shyni) { put("size", MAX_UPDATE_BYTES + 1) },
            manifest(shyni) { put("size", 0.5) }, manifest(shyni) { put("sha256", "") },
            manifest(shyni) { put("asset", "../other.apk") })
        invalid.forEach { data -> assertTrue(runCatching { publicUpdateCandidate(feed, shyni, 1) { data } }.isFailure) }
    }

    @Test fun invalidFeedsAndUnsupportedPackagesDoNotFetchAnything() {
        var calls = 0
        val bad = listOf("<!DOCTYPE feed>$feed", feed.replace(repo, "https://example.org"),
            feed.replace("v1.0.148-renewed", "v2.0.0-renewed/../x").replace("v1.0.99-renewed", "beta"))
        for (xml in bad) assertTrue(runCatching {
            publicUpdateCandidate(xml, shyni, 1) { calls++; manifest(shyni) }
        }.isFailure)
        assertTrue(runCatching { publicUpdateCandidate(feed, "$plex.plezy", 1) { calls++; manifest(plex) } }.isFailure)
        assertEquals(0, calls)
    }
}
