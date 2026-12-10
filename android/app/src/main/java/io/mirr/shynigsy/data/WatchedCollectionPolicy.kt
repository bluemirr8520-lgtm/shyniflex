package io.mirr.shynigsy.data

private val watchedVideoTypes = setOf("movie", "episode", "clip", "video")
private val watchedSpecialBase = listOf("GDRIVE", "VIDEO", "AV", "자막B")
private val watchedPlexEndpoints = listOf(
    listOf("library", "parts"),
    listOf("library", "metadata"),
    listOf("library", "streams"),
    listOf("video", ":", "transcode"),
)

/**
 * The caller first resolves the item's actual registered section. Episode paths may classify
 * their parent show; this function grants no permission to write an episode collection.
 */
internal fun managesWatchedCollections(libraryTitle: String?, mediaType: String): Boolean =
    !libraryTitle.isNullOrBlank() && mediaType in watchedVideoTypes

/** Classify only Part.file from server metadata, never a stream URL or a Part.key. */
internal fun watchedCollectionTag(
    libraryTitle: String?,
    mediaType: String,
    filePath: String?,
    settings: WatchedCollectionSettings = WatchedCollectionSettings(),
): String? {
    if (!managesWatchedCollections(libraryTitle, mediaType)) return null
    val names = settings.normalizedOrNull() ?: return null
    val folder = physicalWatchedFolder(filePath) ?: return null
    val special = folder.components.windowed(watchedSpecialBase.size).withIndex().any { (offset, candidate) ->
        candidate.zip(watchedSpecialBase).all { (actual, expected) ->
            actual.equals(expected, ignoreCase = folder.ignoreCase)
        } && folder.components.drop(offset + watchedSpecialBase.size).let { below ->
            below.firstOrNull() == "기타" || below.any { it.equals("NO_META", ignoreCase = folder.ignoreCase) }
        }
    }
    return if (special) names.specialName else names.defaultName
}

/** Without a played Part, every physical file/version must independently produce the same tag. */
internal fun manualWatchedCollectionTag(
    libraryTitle: String?,
    mediaType: String,
    filePaths: List<String>,
    settings: WatchedCollectionSettings = WatchedCollectionSettings(),
): String? {
    if (filePaths.isEmpty()) return null
    var selected: String? = null
    for (path in filePaths) {
        val tag = watchedCollectionTag(libraryTitle, mediaType, path, settings) ?: return null
        if (selected != null && selected != tag) return null
        selected = tag
    }
    return selected
}

private data class WatchedPhysicalFolder(val components: List<String>, val ignoreCase: Boolean)

/**
 * Parsing stays separate from playback navigation: replacing existing collection tags must fail
 * closed for ambiguous paths rather than resolve traversal, device paths, or URL-like evidence.
 */
private fun physicalWatchedFolder(path: String?): WatchedPhysicalFolder? {
    if (path.isNullOrBlank() || path != path.trim() || path.any { it.isISOControl() } ||
        path.codePoints().anyMatch { it in 0xD800..0xDFFF } ||
        path.contains("://") || path.contains('?') || path.contains('#')) return null
    // Even when backslashes are literal POSIX characters, do not guess a destructive rule
    // from something that also admits an apparent Windows parent traversal.
    if (path.replace('\\', '/').split('/').any { it == ".." }) return null

    val drive = Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(path)
    val unc = path.startsWith("\\\\") || path.startsWith("//")
    val windows = drive || unc
    val normalized = if (windows) path.replace('\\', '/') else path
    if (normalized.endsWith('/') || normalized.startsWith("///")) return null
    val body = when {
        drive -> normalized.substring(3)
        unc -> normalized.substring(2)
        normalized.startsWith('/') -> normalized.substring(1)
        else -> return null
    }
    val parts = body.split('/')
    if (parts.any { it.isEmpty() } || parts.lastOrNull() in listOf(null, ".", "..")) return null
    if (unc && (parts.size < 3 || parts.take(2).any { it == "." || it == ".." })) return null
    if (windows && parts.any(::ambiguousWindowsComponent)) return null

    // "." can be unambiguously removed; the filename itself must remain separate.
    val directories = parts.dropLast(1).filter { it != "." }
    val physical = if (unc) directories.drop(2) else directories
    if (!windows && watchedPlexEndpoints.any { endpoint ->
            physical.size >= endpoint.size && physical.take(endpoint.size) == endpoint
        }) return null
    return WatchedPhysicalFolder(physical, windows)
}

private fun ambiguousWindowsComponent(component: String): Boolean {
    if (component == ".") return false
    if (component.lastOrNull() == '.' || component.lastOrNull()?.isWhitespace() == true ||
        component.any { it in "<>:\"|?*" }) return true
    val stem = component.substringBefore('.')
    return stem.equals("CON", true) || stem.equals("PRN", true) || stem.equals("AUX", true) ||
        stem.equals("NUL", true) || Regex("(?i)(COM|LPT)[1-9]").matches(stem)
}

