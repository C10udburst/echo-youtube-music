package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoScope
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.PlatformKind
import dev.brahmkshatriya.echo.models.ReplayGain
import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toStreamMedia
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException

internal fun parseReplayGain(extras: Map<String, String>): ReplayGain? {
    val db = extras["replayGainDb"]?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
    return ReplayGain(trackGainDb = db)
}

private suspend fun refreshStreamUrl(
    api: InnerTubeClient,
    logger: EchoLogger,
    trackId: String,
    streamableId: String,
    context: String,
    rotateVisitor: Boolean = false,
    skipPremiumAuth: Boolean = false,
): YtmStreamUrl? = try {
    if (rotateVisitor) {
        api.rotateVisitorData()
    }
    api.resolveStreamableUrl(trackId, streamableId, skipPremiumAuth = skipPremiumAuth)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    logger.warn("Re-resolving $context for $trackId failed: ${e.message}")
    null
}

private fun buildAudioStreamMedia(
    url: String,
    userAgent: String,
    mimeType: String?,
    contentLength: Long?,
    replayGain: ReplayGain?,
    hostPlatform: PlatformKind,
    httpClient: HttpClient,
    api: InnerTubeClient,
    logger: EchoLogger,
    trackId: String,
    streamableId: String,
): StreamMedia {
    if (shouldUseChunkedRawStream(url, hostPlatform)) {
        var refreshCount = 0
        return StreamMedia.Raw(
            stream = YtmChunkedAudioStream(
                initialUrl = url,
                initialUserAgent = userAgent,
                initialContentLength = contentLength,
                http = httpClient,
                onRefresh = {
                    refreshCount++
                    // First retry rotates visitorData & re-resolves; if a ciphered Premium URL
                    // still 403s, fall back to PO-token-free VISIONOS so playback never stalls.
                    refreshStreamUrl(
                        api, logger, trackId, streamableId, "expired audio chunk",
                        rotateVisitor = true,
                        skipPremiumAuth = refreshCount >= 2,
                    )
                },
            ),
            mimeType = mimeType ?: "audio/webm",
            replayGain = replayGain,
        )
    }
    return url.toStreamMedia(
        headers = mapOf("User-Agent" to userAgent),
        format = StreamMedia.Http.Format.Auto,
        mimeType = mimeType,
        replayGain = replayGain,
    )
}

internal fun EchoScope.ytmTracks(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson
    val logger = deps.logger
    val httpClient = http
    val hostPlatform = info.platform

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
                resolvedCpn = resolved.cpn,
                trackingRoot = resolved.trackingRoot,
                preferredLanguage = api.hl,
            )
        }
        chapters { track ->
            // YouTube exposes DJ mix / podcast chapters as timestamped lines in the description
            // (videoDetails.shortDescription in the player response), not as structured data.
            val playerRoot = try {
                resolveMediaFormatsCached(api, cache, cacheJson, track.id, TTL_PLAYER_MS).playerRoot
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val description = playerRoot?.obj("videoDetails")?.str("shortDescription")
            if (description.isNullOrBlank()) return@chapters emptyList()
            extractChapters(description, track.durationMs)
        }
        stream { track, streamable ->
            val replayGain = parseReplayGain(streamable.extras)
            val contentLength = streamable.extras["contentLength"]?.toLongOrNull()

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
                                    replayGain = replayGain,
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
                            replayGain = replayGain,
                        )
                    }
                }
                val resolved = api.resolveMediaFormats(track.id)
                val resolvedGain = extractTrackGainDb(resolved.playerRoot)?.let { ReplayGain(trackGainDb = it) }
                    ?: replayGain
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
                    replayGain = if (chosenVideo.isMuxed) resolvedGain else null,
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
                        replayGain = extractTrackGainDb(resolved.playerRoot, chosenAudio.loudnessDb)
                            ?.let { ReplayGain(trackGainDb = it) } ?: resolvedGain,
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
                            replayGain = replayGain,
                        )
                    }
                    // Manifest URLs expire (~6h) like googlevideo URLs; re-resolve, but a
                    // stale manifest still beats nothing.
                    val fresh = refreshStreamUrl(api, logger, track.id, streamable.id, "stale HLS manifest")
                    val targetUrl = fresh?.url ?: cachedHls
                    val targetHeaders = if (fresh != null) {
                        hlsHeaders + ("User-Agent" to fresh.userAgent)
                    } else {
                        hlsHeaders
                    }
                    return@stream targetUrl.toStreamMedia(
                        headers = targetHeaders,
                        format = StreamMedia.Http.Format.Hls,
                        mimeType = hlsMime,
                        replayGain = replayGain,
                    )
                }
            }

            val cachedUrl = streamable.extras["url"]
            val cachedUa = streamable.extras["ua"] ?: YtmClients.VISIONOS.userAgent
            val mime = streamable.extras["mime"] ?: streamable.mimeType
            if (!cachedUrl.isNullOrBlank()) {
                val target: YtmStreamUrl = if (!streamIsStale(streamable.extras)) {
                    YtmStreamUrl(cachedUrl, cachedUa, contentLength)
                } else {
                    // Googlevideo URLs expire (~6h); re-resolve for queues played much later.
                    // If re-resolution fails, the stale URL still beats nothing.
                    refreshStreamUrl(api, logger, track.id, streamable.id, "expired stream URL")
                        ?: YtmStreamUrl(cachedUrl, cachedUa, contentLength)
                }
                return@stream buildAudioStreamMedia(
                    url = target.url,
                    userAgent = target.userAgent,
                    mimeType = mime,
                    contentLength = target.contentLength ?: contentLength,
                    replayGain = replayGain,
                    hostPlatform = hostPlatform,
                    httpClient = httpClient,
                    api = api,
                    logger = logger,
                    trackId = track.id,
                    streamableId = streamable.id,
                )
            }
            val resolved = api.resolveMediaFormats(track.id)
            val targetTrackId = parseAudioTrackIdFromStreamableId(streamable.id)
            val targetItag = streamable.id.removePrefix("itag_").substringBefore('_').toIntOrNull()
            val chosen = resolved.audioFormats.firstOrNull { audioStreamableId(it) == streamable.id }
                ?: targetTrackId?.let { tid -> resolved.audioFormats.firstOrNull { it.audioTrackId == tid } }
                ?: targetItag?.let { itag -> resolved.audioFormats.firstOrNull { it.itag == itag } }
                ?: resolved.audioFormats.firstOrNull()
                ?: throw EchoError.Custom("no_stream", "Stream unavailable for ${track.id}").asException()
            val resolvedGain = extractTrackGainDb(resolved.playerRoot, chosen.loudnessDb)
                ?.let { ReplayGain(trackGainDb = it) } ?: replayGain
            buildAudioStreamMedia(
                url = chosen.url,
                userAgent = chosen.userAgent,
                mimeType = chosen.mimeType,
                contentLength = chosen.contentLength,
                replayGain = resolvedGain,
                hostPlatform = hostPlatform,
                httpClient = httpClient,
                api = api,
                logger = logger,
                trackId = track.id,
                streamableId = streamable.id,
            )
        }
        feed { t ->
            // Real YouTube Music Related shelves (MPTRt_...) as default tab, alongside Up Next
            // watch queue and More by Artist song-filtered search.
            tabs(
                Tab("related", "Related"),
                Tab("up_next", "Up Next"),
                Tab("more_artist", "More by Artist"),
            )
            page { tab, cursor ->
                suspend fun loadUpNextPage(nextCursor: String?): FeedPage<FeedItem> {
                    val root = if (nextCursor != null) {
                        api.next(continuation = nextCursor)
                    } else {
                        fetchWatchNextCached(api, cache, cacheJson, t.id)
                    }
                    val page = parseWatchNextTracks(root)
                    val items = page.items.filter { it.id != t.id }
                    return if (items.isEmpty()) {
                        emptyList<FeedItem>().toFeedPage(nextCursor = page.nextCursor)
                    } else {
                        listOf(
                            FeedItem.TrackList(
                                id = "up_next:${t.id}",
                                title = "Up Next",
                                layout = FeedItem.Layout.Grid,
                                tracks = items,
                            ),
                        ).toFeedPage(nextCursor = page.nextCursor)
                    }
                }

                when (tab?.id) {
                    "more_artist" -> {
                        val artistName = t.artists.firstOrNull()?.name
                        if (artistName.isNullOrBlank()) {
                            return@page emptyList<FeedItem>().toFeedPage()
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
                            emptyList<FeedItem>().toFeedPage(nextCursor = searchPage.nextCursor)
                        } else {
                            listOf(
                                FeedItem.TrackList(
                                    id = "more_artist:${t.id}",
                                    title = "More by $artistName",
                                    layout = FeedItem.Layout.Grid,
                                    tracks = tracks,
                                ),
                            ).toFeedPage(nextCursor = searchPage.nextCursor)
                        }
                    }
                    "up_next" -> loadUpNextPage(cursor)
                    else -> {
                        if (cursor != null) {
                            return@page parseRelatedBrowsePage(api.browse(continuation = cursor))
                        }
                        val nextRoot = fetchWatchNextCached(api, cache, cacheJson, t.id)
                        val relatedId = extractRelatedBrowseId(nextRoot)
                        if (!relatedId.isNullOrBlank()) {
                            val relPage = try {
                                val relRoot = cachedJsonObject(
                                    cache, cacheJson, "track-related:$relatedId",
                                    TTL_BROWSE_MS, api.isAuthenticated,
                                ) {
                                    api.browse(browseId = relatedId)
                                }
                                parseRelatedBrowsePage(relRoot)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                            if (relPage != null && relPage.items.isNotEmpty()) {
                                return@page relPage
                            }
                        }
                        loadUpNextPage(null)
                    }
                }
            }
        }
    }
}


