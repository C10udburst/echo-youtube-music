package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoScope
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.MediaCardStyle
import dev.brahmkshatriya.echo.models.PlatformKind
import dev.brahmkshatriya.echo.models.ReplayGain
import dev.brahmkshatriya.echo.models.SectionLayout
import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toSection
import dev.brahmkshatriya.echo.models.toStreamMedia
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException

internal fun parseReplayGain(extras: Map<String, String>): ReplayGain? {
    val db = extras["replayGainDb"]?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
    return ReplayGain(trackGainDb = db)
}

private fun ytmStreamHeaders(userAgent: String): Map<String, String> = mapOf(
    "User-Agent" to userAgent,
    "Origin" to YtmClients.ORIGIN,
    "Referer" to YtmClients.REFERER,
)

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
                logger = logger,
                onRefresh = {
                    refreshCount++
                    // Rotating visitorData & re-resolving serves two failure modes:
                    //  1. expired/refused URLs (403/410), and
                    //  2. the ~1 MiB PO-token cap that cuts ~20% of anonymous visitorData
                    //     sessions mid-stream — a fresh visitor moves out of that bucket.
                    // If a ciphered Premium URL still fails after two refreshes, fall back to
                    // PO-token-free clients so playback never stalls.
                    refreshStreamUrl(
                        api, logger, trackId, streamableId, "audio chunk",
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
    val hostPlatform = info.platform

    tracks {
        load { partial ->
            // resolveMediaFormatsCached caches successful resolves briefly; the
            // underlying resolveMediaFormats falls back across clients and throws a mapped,
            // user-facing error (login/age/region/bot-check/ciphered) when every client fails.
            val resolved = resolveMediaFormatsCached(api, cache, cacheJson, partial.id, TTL_PLAYER_MS)
            if (!resolved.hasPlayableStreams) {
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
            resolveTrackStreamMedia(deps, http, hostPlatform, track, streamable)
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
                loadTrackFeedPage(deps, t, tab, cursor)
            }
        }
    }
}

private suspend fun resolveVideoStreamMedia(
    api: InnerTubeClient,
    track: Track,
    streamable: Streamable,
    replayGain: ReplayGain?,
): StreamMedia {
    val videoUrl = streamable.extras["url"]
    val videoUa = streamable.extras["ua"] ?: YtmClients.VISIONOS.userAgent
    val videoMime = streamable.extras["mime"] ?: streamable.mimeType
    val mode = streamable.extras["mode"] ?: "muxed"
    if (!videoUrl.isNullOrBlank()) {
        val videoHeaders = ytmStreamHeaders(videoUa)
        if (mode != "merged") {
            return videoUrl.toStreamMedia(
                headers = videoHeaders,
                format = StreamMedia.Http.Format.Auto,
                mimeType = videoMime,
                isVideo = true,
                replayGain = replayGain,
            )
        }
        val audioUrl = streamable.extras["audioUrl"]
        val audioUa = streamable.extras["audioUa"] ?: videoUa
        val audioMime = streamable.extras["audioMime"]
        if (!audioUrl.isNullOrBlank()) {
            return StreamMedia.Merged(
                audio = audioUrl.toStreamMedia(
                    headers = ytmStreamHeaders(audioUa),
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
    }
    val resolved = api.resolveMediaFormats(track.id)
    val resolvedGain = extractTrackGainDb(resolved.playerRoot)?.let { ReplayGain(trackGainDb = it) }
        ?: replayGain
    val chosenVideo = resolved.videoFormats.firstOrNull { "v_itag_${it.itag}" == streamable.id }
        ?: resolved.videoFormats.firstOrNull()
        ?: throw EchoError.Custom("no_stream", "Video unavailable for ${track.id}").asException()
    val vMedia = chosenVideo.url.toStreamMedia(
        headers = ytmStreamHeaders(chosenVideo.userAgent),
        format = StreamMedia.Http.Format.Auto,
        mimeType = chosenVideo.mimeType,
        isVideo = true,
        replayGain = if (chosenVideo.isMuxed) resolvedGain else null,
    )
    if (chosenVideo.isMuxed) return vMedia
    val chosenAudio = resolved.audioFormats.firstOrNull { it.mimeType.contains("webm", ignoreCase = true) }
        ?: resolved.audioFormats.firstOrNull()
        ?: return vMedia
    return StreamMedia.Merged(
        audio = chosenAudio.url.toStreamMedia(
            headers = ytmStreamHeaders(chosenAudio.userAgent),
            format = StreamMedia.Http.Format.Auto,
            mimeType = chosenAudio.mimeType,
            replayGain = extractTrackGainDb(resolved.playerRoot, chosenAudio.loudnessDb)
                ?.let { ReplayGain(trackGainDb = it) } ?: resolvedGain,
        ),
        video = vMedia,
    )
}

private suspend fun resolveTrackStreamMedia(
    deps: YtmDeps,
    httpClient: HttpClient,
    hostPlatform: PlatformKind,
    track: Track,
    streamable: Streamable,
): StreamMedia {
    val api = deps.api
    val logger = deps.logger
    val replayGain = parseReplayGain(streamable.extras)
    val contentLength = streamable.extras["contentLength"]?.toLongOrNull()

    if (streamable.kind == Streamable.Kind.Video) {
        return resolveVideoStreamMedia(api, track, streamable, replayGain)
    }

    // HLS (.m3u8) streamable: hand the manifest to the host with Format.Hls (which it
    // maps to application/x-mpegURL playback) plus the UA/Origin/Referer the manifest needs.
    if (streamable.extras["format"] == "hls") {
        val hlsHeaders = ytmStreamHeaders(streamable.extras["ua"] ?: YtmClients.IPHONE.userAgent)
        val hlsMime = streamable.extras["mime"] ?: HLS_MANIFEST_MIME
        val cachedHls = streamable.extras["url"]
        if (!cachedHls.isNullOrBlank()) {
            if (!streamIsStale(streamable.extras)) {
                return cachedHls.toStreamMedia(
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
            return targetUrl.toStreamMedia(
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
        return buildAudioStreamMedia(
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
    val chosen = findAudioFormatByStreamableId(resolved.audioFormats, streamable.id)
        ?: throw EchoError.Custom("no_stream", "Stream unavailable for ${track.id}").asException()
    val resolvedGain = extractTrackGainDb(resolved.playerRoot, chosen.loudnessDb)
        ?.let { ReplayGain(trackGainDb = it) } ?: replayGain
    return buildAudioStreamMedia(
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

private suspend fun loadTrackUpNextPage(
    deps: YtmDeps,
    track: Track,
    nextCursor: String?,
): FeedPage<FeedItem> {
    val root = if (nextCursor != null) {
        deps.api.next(continuation = nextCursor)
    } else {
        fetchWatchNextCached(deps.api, deps.cache, deps.cacheJson, track.id)
    }
    val page = parseWatchNextTracks(root)
    val items = page.items.filter { it.id != track.id }
    return if (items.isEmpty()) {
        emptyList<FeedItem>().toFeedPage(nextCursor = page.nextCursor)
    } else {
        listOf(
            items.toSection(
                id = "up_next:${track.id}",
                title = "Up Next",
                style = MediaCardStyle.Row,
                layout = SectionLayout.Vertical,
            ),
        ).toFeedPage(nextCursor = page.nextCursor)
    }
}

private suspend fun loadTrackFeedPage(
    deps: YtmDeps,
    track: Track,
    tab: Tab?,
    cursor: String?,
): FeedPage<FeedItem> {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson
    return when (tab?.id) {
        "more_artist" -> {
            val artistName = track.artists.firstOrNull()?.name
            if (artistName.isNullOrBlank()) {
                return emptyList<FeedItem>().toFeedPage()
            }
            val root = if (cursor != null) {
                api.search(continuation = cursor)
            } else {
                cachedRawJsonObject(
                    cache, cacheJson, "artist-songs:$artistName", TTL_SEARCH_MS, api.isAuthenticated,
                ) {
                    api.searchRaw(query = artistName, params = YtmSearchParams.SONGS)
                }
            }
            val searchPage = parseSearchPage(root)
            val tracks = collectFeedTracks(searchPage)
                .filter { it.id != track.id }
                .distinctBy { it.id }
            if (tracks.isEmpty()) {
                emptyList<FeedItem>().toFeedPage(nextCursor = searchPage.nextCursor)
            } else {
                listOf(
                    tracks.toSection(
                        id = "more_artist:${track.id}",
                        title = "More by $artistName",
                        style = MediaCardStyle.Row,
                        layout = SectionLayout.Vertical,
                    ),
                ).toFeedPage(nextCursor = searchPage.nextCursor)
            }
        }
        "up_next" -> loadTrackUpNextPage(deps, track, cursor)
        else -> {
            if (cursor != null) {
                return parseRelatedBrowsePage(api.browse(continuation = cursor))
            }
            val nextRoot = fetchWatchNextCached(api, cache, cacheJson, track.id)
            val relatedId = extractRelatedBrowseId(nextRoot)
            if (!relatedId.isNullOrBlank()) {
                val relPage = try {
                    val relRoot = cachedRawJsonObject(
                        cache, cacheJson, "track-related:$relatedId",
                        TTL_BROWSE_MS, api.isAuthenticated,
                    ) {
                        api.browseRaw(browseId = relatedId)
                    }
                    parseRelatedBrowsePage(relRoot)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (relPage != null && relPage.items.isNotEmpty()) {
                    return relPage
                }
            }
            loadTrackUpNextPage(deps, track, null)
        }
    }
}


