package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.Lyrics
import kotlinx.serialization.json.JsonObject


internal fun extractLyricsBrowseId(nextRoot: JsonObject): String? {
    val tabs = nextRoot.obj("contents")
        ?.obj("singleColumnMusicWatchNextResultsRenderer")
        ?.obj("tabbedRenderer")?.obj("watchNextTabbedResultsRenderer")
        ?.arr("tabs") ?: return null
    for (tabEl in tabs) {
        val renderer = tabEl.asObj()?.obj("tabRenderer") ?: continue
        val browseId = renderer.obj("endpoint")?.obj("browseEndpoint")?.str("browseId") ?: continue
        val pageType = renderer.obj("endpoint")?.obj("browseEndpoint")
            ?.obj("browseEndpointContextSupportedConfigs")
            ?.obj("browseEndpointContextMusicConfig")?.str("pageType")
        if (pageType == "MUSIC_PAGE_TYPE_TRACK_LYRICS" || browseId.startsWith("MPLYt_")) {
            return browseId
        }
    }
    return null
}

/**
 * Extracts the `Related` tab's browseId (`MPTRt_...`) from a `/youtubei/v1/next` response so
 * `tracks { feed }` can load YouTube Music's real Related shelves (You might also like,
 * Recommended playlists, Other performances, Similar artists, About the artist).
 */
internal fun extractRelatedBrowseId(nextRoot: JsonObject): String? {
    val tabs = nextRoot.obj("contents")
        ?.obj("singleColumnMusicWatchNextResultsRenderer")
        ?.obj("tabbedRenderer")?.obj("watchNextTabbedResultsRenderer")
        ?.arr("tabs") ?: return null
    for (tabEl in tabs) {
        val renderer = tabEl.asObj()?.obj("tabRenderer") ?: continue
        val browseId = renderer.obj("endpoint")?.obj("browseEndpoint")?.str("browseId") ?: continue
        val pageType = renderer.obj("endpoint")?.obj("browseEndpoint")
            ?.obj("browseEndpointContextSupportedConfigs")
            ?.obj("browseEndpointContextMusicConfig")?.str("pageType")
        if (pageType == "MUSIC_PAGE_TYPE_TRACK_RELATED" || browseId.startsWith("MPTRt_")) {
            return browseId
        }
    }
    return null
}


internal fun extractLyricsText(browseRoot: JsonObject): String? {
    val sections = browseRoot.obj("contents")
        ?.obj("sectionListRenderer")?.arr("contents") ?: return null
    for (secEl in sections) {
        val shelf = secEl.asObj()?.obj("musicDescriptionShelfRenderer") ?: continue
        val text = extractText(shelf.obj("description"))
        if (!text.isNullOrBlank()) return text
    }
    return null
}


internal fun extractSyncedLyrics(browseRoot: JsonObject): Lyrics.Line? {
    // Tolerate both the timedLyricsModel wrapper and a bare lyricsData
    // so a profile response-shape change doesn't kill synced lyrics entirely.
    val data = findObjectByKey(browseRoot, "timedLyricsModel")
        ?.obj("lyricsData")?.arr("timedLyricsData")
        ?: browseRoot.obj("lyricsData")?.arr("timedLyricsData")
        ?: findObjectByKey(browseRoot, "lyricsData")?.arr("timedLyricsData")
        ?: return null
    val lines = data.mapNotNull { el ->
        val obj = el.asObj() ?: return@mapNotNull null
        val text = obj.str("lyricLine") ?: return@mapNotNull null
        val cue = obj.obj("cueRange") ?: return@mapNotNull null
        val startMs = cue.lng("startTimeMilliseconds") ?: return@mapNotNull null
        val endMs = cue.lng("endTimeMilliseconds") ?: return@mapNotNull null
        Lyrics.LineLyric(
            startMs = startMs,
            endMs = endMs.coerceAtLeast(startMs),
            text = text,
        )
    }
    return if (lines.isNotEmpty()) Lyrics.Line(lines) else null
}
