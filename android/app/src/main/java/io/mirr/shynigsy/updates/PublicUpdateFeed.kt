package io.mirr.shynigsy.updates

import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.math.BigDecimal
import javax.xml.parsers.DocumentBuilderFactory

private const val RELEASES = "https://github.com/$UPDATE_REPOSITORY/releases"
internal const val PUBLIC_RELEASE_FEED = "$RELEASES.atom"
private const val ATOM = "http://www.w3.org/2005/Atom"
private const val SHYNI = "io.mirr.shyniflex.renewed"
private const val PLEX = "io.mirr.shyniflex.plex.renewed"
internal val publicUpdatePackages = setOf(SHYNI, PLEX)
internal val legacyUpdatePackages = setOf("io.mirr.shyniflex", "io.mirr.shyniflex.debug", "io.mirr.shyniflex.plex")

private fun Element.children(name: String): List<Element> {
    val result = mutableListOf<Element>()
    var node = firstChild
    while (node != null) {
        if (node is Element && node.localName == name && node.namespaceURI == ATOM) result.add(node)
        node = node.nextSibling
    }
    return result
}

/** GitHub's public Atom feed is independent of the shared anonymous REST API quota.
 * Use only canonical release tags, never links from a release body or URLs from JSON.
 * Missing metadata throws so that callers can use the legacy release API. */
internal fun publicUpdateCandidate(
    feed: String, packageName: String, installed: Long, readManifest: (String) -> JSONObject,
): UpdateCandidate? {
    require(packageName in publicUpdatePackages)
    // Parse a character stream, reject DTDs and entity declarations before invoking any XML parser.
    require(feed.length <= 512 * 1024 && "<!" !in feed)
    val parser = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
    }.newDocumentBuilder()
    parser.setEntityResolver { _, _ -> error("External references are not allowed") }
    val root = parser.parse(InputSource(StringReader(feed))).documentElement
    require(root.localName == "feed" && root.namespaceURI == ATOM)
    require(root.children("id").single().textContent == "tag:github.com,2008:$RELEASES")
    val plex = packageName == PLEX
    val version = """([0-9]{1,8})\.([0-9]{1,8})\.([0-9]{1,8})"""
    val pattern = Regex(if (plex) "plexmini-renewed-v$version" else "v$version-renewed")
    val latest = root.children("entry").mapNotNull { entry ->
        val link = entry.children("link").singleOrNull { it.getAttribute("rel") == "alternate" }
            ?: return@mapNotNull null
        val prefix = "$RELEASES/tag/"
        val href = link.getAttribute("href")
        if (!href.startsWith(prefix)) return@mapNotNull null
        pattern.matchEntire(href.removePrefix(prefix))
    }.maxWithOrNull(compareBy<MatchResult>({ it.groupValues[1].toInt() },
        { it.groupValues[2].toInt() }, { it.groupValues[3].toInt() })) ?: error("No release for this app")

    val tag = latest.value
    val expectedVersion = latest.groupValues.drop(1).joinToString(".")
    val base = "$RELEASES/download/$tag"
    val manifest = readManifest("$base/" + if (plex) "plexmini-update.json" else UPDATE_MANIFEST)
    val entry = manifest.getJSONObject("packages").getJSONObject(packageName)
    require(entry.getString("channel") == "stable" && entry.getString("versionName") == expectedVersion)
    val apk = if (plex) "PLEXMINI-$expectedVersion.apk" else "shyniflex-new.apk"
    require(entry.getString("asset") == apk)
    val size = BigDecimal(entry.get("size").toString()).longValueExact()
    require(size in 1..MAX_UPDATE_BYTES)
    val asset = JSONObject().put("name", apk).put("size", size).put("browser_download_url", "$base/$apk")
    val release = JSONObject().put("tag_name", tag).put("assets", JSONArray().put(asset))
    return updateCandidate(release, manifest, packageName, installed)
}
