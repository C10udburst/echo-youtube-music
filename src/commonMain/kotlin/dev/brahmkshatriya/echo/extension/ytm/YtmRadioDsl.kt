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

internal fun EchoScope<StandardFeedItem>.ytmRadio(deps: YtmDeps) {
    val api = deps.api

    radio {
        from { item, _ ->
            val (playlistId, seedVideoId) = when (item) {
                is dev.brahmkshatriya.echo.models.Track ->
                    "RDAMVM${item.id}" to item.id
                is dev.brahmkshatriya.echo.models.Playlist ->
                    radioMixId("RDAMPL", item.id) to null
                is dev.brahmkshatriya.echo.models.Album -> albumRadioSeed(api, item)
                is dev.brahmkshatriya.echo.models.Artist -> artistRadioSeed(api, item)
                else -> "RDAMVM${item.id}" to null
            }
            radio("radio:$playlistId", "${item.title} Radio") {
                cover = (item as? dev.brahmkshatriya.echo.models.MediaItem)?.cover
                extra("playlistId", playlistId)
                seedVideoId?.let { extra("videoId", it) }
            }
        }
        tracks { station, cursor ->
            val root = if (cursor != null) {
                api.next(continuation = cursor)
            } else {
                api.next(
                    videoId = station.extras["videoId"],
                    playlistId = station.extras["playlistId"] ?: station.id.removePrefix("radio:"),
                )
            }
            parseWatchNextTracks(root)
        }
    }

    // Listening-history reporting: Echo fires `mark` once per play, at the threshold position.
    // Gated on the toggle + sign-in; every failure is swallowed so playback is never affected
    // (same latch semantics as limusic's history_pinged / SimpMusic's sendBackToGoogle).
}

