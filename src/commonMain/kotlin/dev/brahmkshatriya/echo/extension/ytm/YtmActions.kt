package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.MediaItem
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.asException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

// YouTube Music write endpoints (per limusic context/01: SAPISIDHASH-gated, cookie required).

internal fun InnerTubeClient.requireSignedIn(action: String) {
    if (!isAuthenticated) {
        throw EchoError.LoginRequired.asException("Sign in to YouTube Music to $action")
    }
}

/**
 * Like/unlike a song via the `like` endpoint. In YouTube Music a like *is* the library entry —
 * Liked Music and Library ▸ Songs are the same list.
 */
internal suspend fun InnerTubeClient.rateVideo(videoId: String, liked: Boolean) {
    requireSignedIn(if (liked) "like songs" else "unlike songs")
    val body = buildJsonObject {
        put("context", buildContext(YtmClients.WEB_REMIX))
        putJsonObject("target") { put("videoId", videoId) }
    }
    post(if (liked) "like/like" else "like/removelike", body)
}

/** Like/unlike an album or playlist by its audio playlist id (`OLAK5uy_...`, same endpoint as a track). */
internal suspend fun InnerTubeClient.ratePlaylist(playlistId: String, liked: Boolean) {
    requireSignedIn(if (liked) "save to library" else "remove from library")
    val body = buildJsonObject {
        put("context", buildContext(YtmClients.WEB_REMIX))
        putJsonObject("target") { put("playlistId", playlistId.removePrefix("VL")) }
    }
    post(if (liked) "like/like" else "like/removelike", body)
}

/** Subscribe/unsubscribe to a channel (artist) via the `subscription` endpoint. */
internal suspend fun InnerTubeClient.subscribeChannel(channelId: String, subscribed: Boolean) {
    requireSignedIn(if (subscribed) "follow artists" else "unfollow artists")
    val body = buildJsonObject {
        put("context", buildContext(YtmClients.WEB_REMIX))
        put("channelIds", JsonArray(listOf(JsonPrimitive(channelId))))
    }
    post(if (subscribed) "subscription/subscribe" else "subscription/unsubscribe", body)
}

/** Parse compact counts like "1.2M subscribers", "7.5bn plays", or "12,345 fans" into a number. */
internal fun parseCompactCount(text: String?): Long? {
    if (text.isNullOrBlank()) return null
    val match = Regex("""(\d[\d.,]*)\s*(bn|[KMB])?(?:\b|$)""", RegexOption.IGNORE_CASE).find(text)
        ?: return null
    val digits = match.groupValues[1].replace(",", "")
    val base = digits.toDoubleOrNull() ?: return null
    val multiplier = when (match.groupValues[2].uppercase()) {
        "K" -> 1_000.0
        "M" -> 1_000_000.0
        "B", "BN" -> 1_000_000_000.0
        else -> 1.0
    }
    return (base * multiplier).toLong()
}

internal fun MediaItem.withExtraState(extra: Map<String, String>): MediaItem = when (this) {
    is Track -> copy(extras = extras + extra)
    is Album -> copy(extras = extras + extra)
    is Artist -> copy(extras = extras + extra)
    is Playlist -> copy(extras = extras + extra)
    else -> this
}

internal fun FeedItem.withExtraState(extra: Map<String, String>): FeedItem = when (this) {
    is FeedItem.Media -> copy(
        item = item.withExtraState(extra),
        tracks = tracks.map { it.copy(extras = it.extras + extra) },
    )
    is FeedItem.Section -> copy(
        items = items.map { card ->
            if (card is FeedItem.Media) {
                card.copy(
                    item = card.item.withExtraState(extra),
                    tracks = card.tracks.map { it.copy(extras = it.extras + extra) },
                )
            } else {
                card
            }
        },
    )
    else -> this
}
