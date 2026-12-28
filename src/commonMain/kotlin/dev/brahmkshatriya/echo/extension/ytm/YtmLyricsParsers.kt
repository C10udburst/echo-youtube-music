package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.Chapter
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.FeedRef
import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.ItemAction
import dev.brahmkshatriya.echo.models.Lyrics
import dev.brahmkshatriya.echo.models.MediaItem
import dev.brahmkshatriya.echo.models.PartialDate
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.QuickSearchItem
import dev.brahmkshatriya.echo.models.SkipBehavior
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.album
import dev.brahmkshatriya.echo.models.artist
import dev.brahmkshatriya.echo.models.playlist
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toImageSource
import dev.brahmkshatriya.echo.models.track
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull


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
    // PLAN C5: tolerate both the timedLyricsModel wrapper and a bare lyricsData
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
