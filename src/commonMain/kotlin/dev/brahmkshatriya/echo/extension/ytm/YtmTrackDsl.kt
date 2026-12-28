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

internal fun EchoScope<StandardFeedItem>.ytmTracks(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson
    val logger = deps.logger

    tracks {
        load { partial ->
            // resolveMediaFormatsCached caches successful resolves briefly; the
            // underlying resolveMediaFormats falls back across clients and throws a mapped,
            // user-facing error (login/age/region/bot-check/ciphered) when every client fails.
            val resolved = resolveMediaFormatsCached(api, cache, cacheJson, partial.id, TTL_PLAYER_MS)
            if (
                resolved.audioFormats.isEmpty() &&
                resolved.videoFormats.isEmpty() &&
                resolved.hlsFormats.isEmpty()
            ) {
                val reason = resolved.playerRoot.obj("playabilityStatus")?.str("reason")
                    ?: "No direct audio or video stream available"
                throw EchoError.Custom("no_stream", reason).asException()
            }
            extractTrackFromPlayer(
                partial,
                resolved.playerRoot,
                resolved.audioFormats,
                resolved.videoFormats,
                hlsFormats = resolved.hlsFormats,
                resolvedAtMs = resolved.resolvedAtMs,
                expiresAtMs = resolved.expiresAtMs,
                resolvedClientName = resolved.clientName,
            )
        }
        chapters { track ->
            // YouTube exposes DJ mix / podcast chapters as timestamped lines in the description
            // (videoDetails.shortDescription in the player response), not as structured data.
            val playerRoot = runCatching { api.player(track.id, YtmClients.VISIONOS).second }.getOrNull()
            val description = playerRoot?.obj("videoDetails")?.str("shortDescription")
            if (description.isNullOrBlank()) return@chapters emptyList()
            extractChapters(description, track.durationMs)
        }
        stream { track, streamable ->
            if (streamable.kind == Streamable.Kind.Video) {
                val videoUrl = streamable.extras["url"]
                val videoUa = streamable.extras["ua"] ?: YtmClients.VISIONOS.userAgent
                val videoMime = streamable.extras["mime"] ?: streamable.mimeType
                val mode = streamable.extras["mode"] ?: "muxed"
                if (!videoUrl.isNullOrBlank()) {
                    val videoHeaders = mapOf(
                        "User-Agent" to videoUa,
                        "Origin" to YtmClients.ORIGIN,
                        "Referer" to YtmClients.REFERER,
                    )
                    if (mode == "merged") {
                        val audioUrl = streamable.extras["audioUrl"]
                        val audioUa = streamable.extras["audioUa"] ?: videoUa
                        val audioMime = streamable.extras["audioMime"]
                        if (!audioUrl.isNullOrBlank()) {
                            return@stream StreamMedia.Merged(
                                audio = audioUrl.toStreamMedia(
                                    headers = mapOf(
                                        "User-Agent" to audioUa,
                                        "Origin" to YtmClients.ORIGIN,
                                        "Referer" to YtmClients.REFERER,
                                    ),
                                    format = StreamMedia.Http.Format.Auto,
                                    mimeType = audioMime,
                                ),
                                video = videoUrl.toStreamMedia(
                                    headers = videoHeaders,
                                    format = StreamMedia.Http.Format.Auto,
                                    mimeType = videoMime,
                                    isVideo = true,
                                ),
                            )
                        }
                    } else {
                        return@stream videoUrl.toStreamMedia(
                            headers = videoHeaders,
                            format = StreamMedia.Http.Format.Auto,
                            mimeType = videoMime,
                            isVideo = true,
                        )
                    }
                }
                val resolved = api.resolveMediaFormats(track.id)
                    ?: throw EchoError.Custom("no_stream", "Video unavailable for ${track.id}").asException()
                val chosenVideo = resolved.videoFormats.firstOrNull { "v_itag_${it.itag}" == streamable.id }
                    ?: resolved.videoFormats.firstOrNull()
                    ?: throw EchoError.Custom("no_stream", "Video unavailable for ${track.id}").asException()
                val vMedia = chosenVideo.url.toStreamMedia(
                    headers = mapOf(
                        "User-Agent" to chosenVideo.userAgent,
                        "Origin" to YtmClients.ORIGIN,
                        "Referer" to YtmClients.REFERER,
                    ),
                    format = StreamMedia.Http.Format.Auto,
                    mimeType = chosenVideo.mimeType,
                    isVideo = true,
                )
                if (chosenVideo.isMuxed) return@stream vMedia
                val chosenAudio = resolved.audioFormats.firstOrNull { it.mimeType.contains("webm", ignoreCase = true) }
                    ?: resolved.audioFormats.firstOrNull()
                    ?: return@stream vMedia
                return@stream StreamMedia.Merged(
                    audio = chosenAudio.url.toStreamMedia(
                        headers = mapOf(
                            "User-Agent" to chosenAudio.userAgent,
                            "Origin" to YtmClients.ORIGIN,
                            "Referer" to YtmClients.REFERER,
                        ),
                        format = StreamMedia.Http.Format.Auto,
                        mimeType = chosenAudio.mimeType,
                    ),
                    video = vMedia,
                )
            }

            // HLS (.m3u8) streamable: hand the manifest to the host with Format.Hls (which it
            // maps to application/x-mpegURL playback) plus the UA/Origin/Referer the manifest needs.
            if (streamable.extras["format"] == "hls") {
                val hlsHeaders = mapOf(
                    "User-Agent" to (streamable.extras["ua"] ?: YtmClients.IPHONE.userAgent),
                    "Origin" to YtmClients.ORIGIN,
                    "Referer" to YtmClients.REFERER,
                )
                val hlsMime = streamable.extras["mime"] ?: HLS_MANIFEST_MIME
                val cachedHls = streamable.extras["url"]
                if (!cachedHls.isNullOrBlank()) {
                    if (!streamIsStale(streamable.extras)) {
                        return@stream cachedHls.toStreamMedia(
                            headers = hlsHeaders,
                            format = StreamMedia.Http.Format.Hls,
                            mimeType = hlsMime,
                        )
                    }
                    // Manifest URLs expire (~6h) like googlevideo URLs; re-resolve, but a
                    // stale manifest still beats nothing.
                    val fresh = runCatching { api.resolveStreamableUrl(track.id, streamable.id) }
                        .onFailure { logger.warn("Re-resolving the stale HLS manifest for ${track.id} failed: ${it.message}") }
                        .getOrNull()
                    if (fresh != null) {
                        return@stream fresh.url.toStreamMedia(
                            headers = hlsHeaders,
                            format = StreamMedia.Http.Format.Hls,
                            mimeType = hlsMime,
                        )
                    }
                    return@stream cachedHls.toStreamMedia(
                        headers = hlsHeaders,
                        format = StreamMedia.Http.Format.Hls,
                        mimeType = hlsMime,
                    )
                }
            }

            val cachedUrl = streamable.extras["url"]
            val cachedUa = streamable.extras["ua"] ?: YtmClients.VISIONOS.userAgent
            val mime = streamable.extras["mime"] ?: streamable.mimeType
            if (!cachedUrl.isNullOrBlank()) {
                if (!streamIsStale(streamable.extras)) {
                    return@stream cachedUrl.toStreamMedia(
                        headers = mapOf("User-Agent" to cachedUa),
                        format = StreamMedia.Http.Format.Auto,
                        mimeType = mime,
                    )
                }
                // Googlevideo URLs expire (~6h); re-resolve for queues played much later.
                // If re-resolution fails, the stale URL still beats nothing.
                val fresh = runCatching { api.resolveStreamableUrl(track.id, streamable.id) }
                    .onFailure { logger.warn("Re-resolving the expired stream URL for ${track.id} failed: ${it.message}") }
                    .getOrNull()
                if (fresh != null) {
                    return@stream fresh.url.toStreamMedia(
                        headers = mapOf("User-Agent" to fresh.userAgent),
                        format = StreamMedia.Http.Format.Auto,
                        mimeType = mime,
                    )
                }
                return@stream cachedUrl.toStreamMedia(
                    headers = mapOf("User-Agent" to cachedUa),
                    format = StreamMedia.Http.Format.Auto,
                    mimeType = mime,
                )
            }
            val resolved = api.resolveMediaFormats(track.id)
            val chosen = resolved.audioFormats.firstOrNull { "itag_${it.itag}" == streamable.id }
                ?: resolved.audioFormats.firstOrNull()
                ?: throw EchoError.Custom("no_stream", "Stream unavailable for ${track.id}").asException()
            chosen.url.toStreamMedia(
                headers = mapOf("User-Agent" to chosen.userAgent),
                format = StreamMedia.Http.Format.Auto,
                mimeType = chosen.mimeType,
            )
        }
        feed { t ->
            // Watch-next stays the default tab; "More by Artist" mirrors limusic's
            // more_songs() (song-filtered search on the artist name, paginated by continuation).
            tabs(
                Tab("related", "Up Next"),
                Tab("more_artist", "More by Artist"),
            )
            page { tab, cursor ->
                if (tab?.id == "more_artist") {
                    val artistName = t.artists.firstOrNull()?.name
                    if (artistName.isNullOrBlank()) {
                        return@page emptyList<StandardFeedItem>().toFeedPage()
                    }
                    val root = if (cursor != null) {
                        api.search(continuation = cursor)
                    } else {
                        cachedJsonObject(
                            cache, cacheJson, "artist-songs:$artistName", TTL_SEARCH_MS, api.isAuthenticated,
                        ) {
                            api.search(query = artistName, params = YtmSearchParams.SONGS)
                        }
                    }
                    val searchPage = parseSearchPage(root)
                    val tracks = collectFeedTracks(searchPage)
                        .filter { it.id != t.id }
                        .distinctBy { it.id }
                    if (tracks.isEmpty()) {
                        emptyList<StandardFeedItem>().toFeedPage(nextCursor = searchPage.nextCursor)
                    } else {
                        listOf(
                            StandardFeedItem.TrackList(
                                id = "more_artist:${t.id}",
                                title = "More by $artistName",
                                tracks = tracks,
                            )
                        ).toFeedPage(nextCursor = searchPage.nextCursor)
                    }
                } else {
                    val root = if (cursor != null) {
                        api.next(continuation = cursor)
                    } else {
                        api.next(videoId = t.id, playlistId = "RDAMVM${t.id}")
                    }
                    val page = parseWatchNextTracks(root)
                    val items = page.items.filter { it.id != t.id }
                    if (items.isEmpty()) {
                        emptyList<StandardFeedItem>().toFeedPage()
                    } else {
                        listOf(
                            StandardFeedItem.TrackList(
                                id = "up_next:${t.id}",
                                title = "Up Next",
                                tracks = items,
                            )
                        ).toFeedPage(nextCursor = page.nextCursor)
                    }
                }
            }
        }
    }
}

