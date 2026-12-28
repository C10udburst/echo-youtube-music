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


internal fun extractText(obj: JsonObject?): String? {
    if (obj == null) return null
    obj.str("simpleText")?.takeIf { it.isNotBlank() }?.let { return it }
    val runs = obj.arr("runs") ?: return null
    val joined = buildString {
        for (el in runs) {
            el.asObj()?.str("text")?.let(::append)
        }
    }
    return joined.takeIf { it.isNotBlank() }
}


internal fun extractRuns(obj: JsonObject?): List<JsonObject> =
    obj?.arr("runs")?.mapNotNull { it.asObj() }.orEmpty()


internal fun extractBestThumbnail(container: JsonObject?): ImageSource.Url? {
    if (container == null) return null
    val thumbs = container.arr("thumbnails")
        ?: container.obj("musicThumbnailRenderer")?.obj("thumbnail")?.arr("thumbnails")
        ?: container.obj("thumbnail")?.obj("musicThumbnailRenderer")?.obj("thumbnail")?.arr("thumbnails")
        ?: container.obj("thumbnail")?.arr("thumbnails")
        ?: return null
    val best = thumbs.mapNotNull { it.asObj() }
        .maxByOrNull { (it.int("width") ?: 0) * (it.int("height") ?: 0) }
        ?: return null
    val rawUrl = best.str("url") ?: return null
    val url = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl
    return url.toImageSource()
}

// PLAN C8: only accept real m:ss / h:mm:ss shapes so stray numbers (years,
// track counts) are never parsed as durations.


// PLAN C8: only accept real m:ss / h:mm:ss shapes so stray numbers (years,
// track counts) are never parsed as durations.
internal val durationShape = Regex("""^\d{1,3}(:\d{1,2}){1,2}$""")


internal fun isDurationText(text: String?): Boolean =
    text != null && durationShape.matches(text.trim())


internal fun parseDurationMs(text: String?): Long? {
    val trimmed = text?.trim().orEmpty()
    if (!isDurationText(trimmed)) return null
    val parts = trimmed.split(":").map { it.toLong() }
    var seconds = 0L
    for (p in parts) seconds = seconds * 60L + p
    return seconds * 1000L
}

// Timestamped tracklist lines from DJ mix / podcast descriptions, e.g.
// "00:04:23 | 2. Love Of Yesterday - Paul Lock" or "1:02:05 - Title".
