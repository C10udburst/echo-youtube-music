package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoScope
import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.MediaItem
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.radio

internal fun EchoScope.ytmRadio(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    radio {
        from { item, _ ->
            val seed = when (item) {
                is Track -> YtmRadioSeed(
                    playlistId = item.extras["radioPlaylistId"]?.takeIf { it.isNotBlank() }
                        ?: "RDAMVM${item.id}",
                    videoId = item.id,
                    params = item.extras["radioParams"]?.takeIf { it.isNotBlank() } ?: "wAEB",
                )
                is Playlist -> YtmRadioSeed(
                    playlistId = radioMixId("RDAMPL", item.id),
                    videoId = null,
                    params = item.extras["radioParams"]?.takeIf { it.isNotBlank() },
                )
                is Album -> {
                    val albumSeed = albumRadioSeed(api, item, cache, cacheJson)
                    YtmRadioSeed(playlistId = albumSeed.first, videoId = albumSeed.second, params = "wAEB")
                }
                is Artist -> artistRadioSeed(api, item, cache, cacheJson)
                else -> YtmRadioSeed(playlistId = "RDAMVM${item.id}", videoId = null, params = "wAEB")
            }
            radio("radio:${seed.playlistId}", "${item.title} Radio") {
                cover = (item as? MediaItem)?.cover
                extra("playlistId", seed.playlistId)
                seed.videoId?.let { extra("videoId", it) }
                seed.params?.let { extra("params", it) }
            }
        }
        tracks { station, cursor ->
            val root = if (cursor != null) {
                api.next(continuation = cursor)
            } else {
                api.next(
                    videoId = station.extras["videoId"],
                    playlistId = station.extras["playlistId"] ?: station.id.removePrefix("radio:"),
                    params = station.extras["params"],
                )
            }
            parseWatchNextTracks(root)
        }
    }
}

