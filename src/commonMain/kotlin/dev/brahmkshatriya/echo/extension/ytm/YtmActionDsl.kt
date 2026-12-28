package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.Extension
import dev.brahmkshatriya.echo.dsl.EchoCredentials
import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoScope
import dev.brahmkshatriya.echo.dsl.EchoStorage
import dev.brahmkshatriya.echo.dsl.extension
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.AuthResult
import dev.brahmkshatriya.echo.models.ChoiceOption
import dev.brahmkshatriya.echo.models.DeepLinkTarget
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.FormField
import dev.brahmkshatriya.echo.models.Lyrics
import dev.brahmkshatriya.echo.models.QuickSearchItem
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.WebProfile
import dev.brahmkshatriya.echo.models.album
import dev.brahmkshatriya.echo.models.artist
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.playlist
import dev.brahmkshatriya.echo.models.radio
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toStreamMedia
import dev.brahmkshatriya.echo.models.track
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal fun EchoScope<StandardFeedItem>.ytmActions(deps: YtmDeps) {
    val api = deps.api

    actions {
        like {
            // Like state is only known where the parser tagged it (library "Liked Songs" tab);
            // untagged items report as unliked.
            check { item -> item.extras["liked"] == "true" }
            set { item, liked ->
                when (item) {
                    is dev.brahmkshatriya.echo.models.Track -> api.rateVideo(item.id, liked)
                    else -> throw EchoError.Custom(
                        "unsupported_action", "Only songs can be liked",
                    ).asException()
                }
            }
        }
        save {
            // "saved" is tagged by the library tabs; songs are also "saved" once liked.
            check { item -> item.extras["saved"] == "true" || item.extras["liked"] == "true" }
            set { item, liked ->
                when (item) {
                    // Liked Music IS the library for songs on YouTube Music.
                    is dev.brahmkshatriya.echo.models.Track -> api.rateVideo(item.id, liked)
                    is dev.brahmkshatriya.echo.models.Album -> api.ratePlaylist(
                        item.extras["audioPlaylistId"] ?: item.id, liked,
                    )
                    else -> throw EchoError.Custom(
                        "unsupported_action", "Only songs and albums can be saved",
                    ).asException()
                }
            }
        }
        follow {
            // Follow state and count come from the artist page (subscribe button + subscriber count).
            check { item -> item.extras["subscribed"] == "true" }
            count { item -> item.extras["followerCount"]?.toLongOrNull() }
            set { item, following ->
                when (item) {
                    is dev.brahmkshatriya.echo.models.Artist -> api.subscribeChannel(item.id, following)
                    else -> throw EchoError.Custom(
                        "unsupported_action", "Only artists can be followed",
                    ).asException()
                }
            }
        }
        share { item ->
            when (item) {
                is dev.brahmkshatriya.echo.models.Track -> "https://music.youtube.com/watch?v=${item.id}"
                is dev.brahmkshatriya.echo.models.Playlist ->
                    "https://music.youtube.com/playlist?list=${item.id.removePrefix("VL")}"
                is dev.brahmkshatriya.echo.models.Album -> "https://music.youtube.com/browse/${item.id}"
                is dev.brahmkshatriya.echo.models.Artist -> "https://music.youtube.com/channel/${item.id}"
                else -> "https://music.youtube.com/"
            }
        }
    }
}

internal fun EchoScope<StandardFeedItem>.ytmLinks(deps: YtmDeps) {
    links {
        resolve { url ->
            val videoId = extractQueryParam(url, "v")
            if (!videoId.isNullOrBlank()) {
                return@resolve DeepLinkTarget.Media(track(videoId, videoId))
            }
            val listId = extractQueryParam(url, "list")
            if (!listId.isNullOrBlank()) {
                // PLAN C2: only add the VL prefix to bare playlist ids; RD/VL/PL/
                // MPREb ids already carry their own prefix and must pass through.
                val playlistId = when {
                    listId.startsWith("RD") || listId.startsWith("VL") ||
                        listId.startsWith("PL") || listId.startsWith("MPREb_") -> listId
                    else -> "VL$listId"
                }
                return@resolve DeepLinkTarget.Media(playlist(playlistId, listId))
            }
            when {
                "/channel/" in url -> {
                    val id = url.substringAfter("/channel/").substringBefore("?").substringBefore("/")
                    if (id.isNotBlank()) DeepLinkTarget.Media(artist(id, id)) else null
                }
                "/browse/" in url -> {
                    val id = url.substringAfter("/browse/").substringBefore("?").substringBefore("/")
                    when {
                        id.startsWith("MPREb_") -> DeepLinkTarget.Media(album(id, id))
                        // PLAN C2: pass playlist/radio ids through without re-prefixing.
                        id.startsWith("VL") || id.startsWith("PL") || id.startsWith("RD") ->
                            DeepLinkTarget.Media(playlist(id, id))
                        else -> null
                    }
                }
                else -> null
            }
        }
    }
}

