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

/**
 * Manifest MIME the Echo host maps to HLS playback: `StreamMedia.Http.Format.Hls` resolves to
 * exactly this string in the host's `StreamMedia.toPlayableSource` (compose branch), and the
 * extension API docs list it as the HLS `mimeType` hint.
 */
internal const val HLS_MANIFEST_MIME = "application/x-mpegURL"


/**
 * Headers for a plain googlevideo stream request. googlevideo rate-limits sustained
 * responses to ~256 kbps unless the request carries a `Range` header (verified live
 * 2026-12-28: no-Range GETs cap at 31,673 B/s from the first byte, `Range: bytes=0-`
 * GETs run at multiple MB/s); the Echo host's media3 data source opens at position 0
 * without one. Pinning it here lifts the cap; the host sets its own Range when it seeks,
 * which overrides this default, so seeking is unaffected.
 */
internal fun plainStreamHeaders(userAgent: String): Map<String, String> = mapOf(
    "User-Agent" to userAgent,
    "Range" to "bytes=0-",
)

/**
 * Formats YouTube served SABR-only: no plain `url` and no `signatureCipher`/`cipher` —
 * just metadata plus `initRange`/`indexRange`, with the payload behind
 * `streamingData.serverAbrStreamingUrl`. The IOS client answers with exactly this shape
 * (verified live 2026-12-28); the extension cannot open SABR streams, so they are counted
 * to tell "SABR-only" apart from "no formats at all" in the resolve failure message.
 */
internal fun countSabrOnlyFormats(playerRoot: JsonObject): Int {
    val streaming = playerRoot.obj("streamingData") ?: return 0
    var count = 0
    for (key in listOf("adaptiveFormats", "formats")) {
        streaming.arr(key)?.forEach { el ->
            val f = el.asObj() ?: return@forEach
            val hasUrl = !f.str("url").isNullOrBlank()
            val isCiphered = !f.str("signatureCipher").isNullOrBlank() ||
                !f.str("cipher").isNullOrBlank()
            if (!hasUrl && !isCiphered) count++
        }
    }
    return count
}


/** Formats YouTube served ciphered (signatureCipher/cipher, no plain url) — reported explicitly. */
internal fun countCipheredFormats(playerRoot: JsonObject): Int {
    val streaming = playerRoot.obj("streamingData") ?: return 0
    var count = 0
    for (key in listOf("adaptiveFormats", "formats")) {
        streaming.arr(key)?.forEach { el ->
            val f = el.asObj() ?: return@forEach
            val hasUrl = !f.str("url").isNullOrBlank()
            val isCiphered = !f.str("signatureCipher").isNullOrBlank() ||
                !f.str("cipher").isNullOrBlank()
            if (!hasUrl && isCiphered) count++
        }
    }
    return count
}

/**
 * Stream URL lifetime in ms, from `streamingData.expiresInSeconds`. YouTube sends it as
 * a string on some clients ("21540"), a number on others.
 */


/**
 * Stream URL lifetime in ms, from `streamingData.expiresInSeconds`. YouTube sends it as
 * a string on some clients ("21540"), a number on others.
 */
internal fun parseStreamExpiryMs(playerRoot: JsonObject): Long? {
    val seconds = playerRoot.obj("streamingData")?.str("expiresInSeconds")?.toLongOrNull()
        ?: return null
    return if (seconds > 0) seconds * 1000L else null
}


internal fun extractAudioFormats(playerRoot: JsonObject, userAgent: String): List<YtmAudioFormat> {
    val streaming = playerRoot.obj("streamingData") ?: return emptyList()
    val rawFormats = buildList {
        streaming.arr("adaptiveFormats")?.forEach { it.asObj()?.let(::add) }
        streaming.arr("formats")?.forEach { it.asObj()?.let(::add) }
    }
    val all = rawFormats.mapNotNull { f ->
        val url = f.str("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val mime = f.str("mimeType") ?: return@mapNotNull null
        if (!mime.startsWith("audio/")) return@mapNotNull null
        val itag = f.int("itag") ?: 0
        val bitrate = f.int("averageBitrate") ?: f.int("bitrate") ?: 0
        val sampleRate = f.int("audioSampleRate")
        val contentLength = f.lng("contentLength")
        YtmAudioFormat(
            itag = itag,
            url = url,
            mimeType = mime.substringBefore(";").trim(),
            bitrate = bitrate,
            sampleRate = sampleRate,
            contentLength = contentLength,
            userAgent = userAgent,
            rawMimeType = mime,
        )
    }
    // Prefer Opus (audio/webm) but never drop AAC wholesale — if the
    // webm streams turn out broken, AAC formats remain as fallbacks.
    return all.sortedWith(
        compareByDescending<YtmAudioFormat> { it.mimeType.contains("webm", ignoreCase = true) }
            .thenByDescending { it.bitrate }
    )
}

/**
 * HLS (.m3u8) manifests from a player response, from whichever client exposes
 * `streamingData.hlsManifestUrl` (VISIONOS does, alongside plain URLs — verified live
 * 2026-12-28; the IOS client no longer does, it is SABR-only). The manifest is a
 * multi-variant master; [extractHlsAudioRendition] narrows it to audio-only.
 */
internal fun extractHlsFormats(playerRoot: JsonObject, userAgent: String): List<YtmHlsFormat> {
    val manifest = playerRoot.obj("streamingData")
        ?.str("hlsManifestUrl")
        ?.takeIf { it.isNotBlank() }
        ?: return emptyList()
    return listOf(
        YtmHlsFormat(
            url = manifest,
            mimeType = HLS_MANIFEST_MIME,
            userAgent = userAgent,
        ),
    )
}

// #EXT-X-MEDIA attribute extractor: values are quoted (URI="…", GROUP-ID="234") or bare
// (TYPE=AUDIO, DEFAULT=YES), so capture either form.
internal val hlsMediaAttrRegex = Regex("""([A-Z0-9-]+)=(?:"([^"]*)"|([^",\s]+))""")

/**
 * The best audio-only rendition from an HLS master manifest's `#EXT-X-MEDIA:TYPE=AUDIO`
 * entries. Prefers AAC-LC (group/itag 234) over HE-AAC (233) — the former needs no SBR —
 * then any audio group. Returns null when the master carries no audio rendition, so the
 * caller keeps the muxed master instead.
 */


/**
 * The best audio-only rendition from an HLS master manifest's `#EXT-X-MEDIA:TYPE=AUDIO`
 * entries. Prefers AAC-LC (group/itag 234) over HE-AAC (233) — the former needs no SBR —
 * then any audio group. Returns null when the master carries no audio rendition, so the
 * caller keeps the muxed master instead.
 */
internal fun extractHlsAudioRendition(masterText: String, userAgent: String): YtmHlsFormat? {
    val renditions = mutableListOf<Pair<Int, String>>()
    for (rawLine in masterText.lineSequence()) {
        val line = rawLine.trim()
        if (!line.startsWith("#EXT-X-MEDIA:")) continue
        val attrs = hlsMediaAttrRegex.findAll(line).associate { match ->
            val key = match.groupValues[1]
            val value = match.groupValues[2].ifEmpty { match.groupValues[3] }
            key to value
        }
        if (attrs["TYPE"] != "AUDIO") continue
        val uri = attrs["URI"]?.takeIf { it.isNotBlank() } ?: continue
        renditions += (attrs["GROUP-ID"]?.toIntOrNull() ?: 0) to uri
    }
    if (renditions.isEmpty()) return null
    val best = renditions.firstOrNull { it.first == 234 }
        ?: renditions.firstOrNull { it.first == 233 }
        ?: renditions.maxByOrNull { it.first }
        ?: return null
    return YtmHlsFormat(
        url = best.second,
        mimeType = HLS_MANIFEST_MIME,
        userAgent = userAgent,
        itag = best.first.takeIf { it > 0 },
        isAudioOnly = true,
    )
}

/** Stable streamable id for an HLS format, so  re-resolve can find it again. */


/** Stable streamable id for an HLS format, so  re-resolve can find it again. */
internal fun hlsStreamableId(fmt: YtmHlsFormat): String = when {
    fmt.isAudioOnly && fmt.itag != null -> "hls_audio_${fmt.itag}"
    fmt.isAudioOnly -> "hls_audio"
    else -> "hls_master"
}

/** Extract the codecs parameter (e.g. `opus`, `mp4a.40.2`) from a raw mimeType. */


/** Extract the codecs parameter (e.g. `opus`, `mp4a.40.2`) from a raw mimeType. */
internal fun codecFromMime(mime: String?): String? {
    if (mime.isNullOrBlank()) return null
    val match = Regex("""codecs="?([^";,\s]+)""").find(mime) ?: return null
    return match.groupValues[1].lowercase()
}

/** Human-readable codec name for user-facing streamable labels. */


/** Human-readable codec name for user-facing streamable labels. */
internal fun codecLabel(mime: String?): String? = when (val codecs = codecFromMime(mime)) {
    null -> null
    "opus" -> "OPUS"
    "vorbis" -> "VORBIS"
    "flac" -> "FLAC"
    "ec-3" -> "EC3"
    "ac-3" -> "AC3"
    else -> if (codecs.startsWith("mp4a")) "AAC" else codecs.uppercase()
}


internal fun extractVideoFormats(playerRoot: JsonObject, userAgent: String): List<YtmVideoFormat> {
    val streaming = playerRoot.obj("streamingData") ?: return emptyList()
    val parsed = mutableListOf<YtmVideoFormat>()

    fun parseList(arr: JsonArray?, isMuxed: Boolean) {
        if (arr == null) return
        for (el in arr) {
            val f = el.asObj() ?: continue
            val url = f.str("url")?.takeIf { it.isNotBlank() } ?: continue
            val mimeRaw = f.str("mimeType") ?: continue
            if (!mimeRaw.startsWith("video/")) continue
            // Skip AV1 (av01) which often renders black without a dedicated decoder on Windows Media Foundation
            if (mimeRaw.contains("av01", ignoreCase = true)) continue
            val itag = f.int("itag") ?: 0
            val bitrate = f.int("averageBitrate") ?: f.int("bitrate") ?: 0
            val width = f.int("width") ?: 0
            val height = f.int("height") ?: 0
            val qualityLabel = f.str("qualityLabel")
            parsed += YtmVideoFormat(
                itag = itag,
                url = url,
                mimeType = mimeRaw.substringBefore(";").trim(),
                bitrate = bitrate,
                width = width,
                height = height,
                qualityLabel = qualityLabel,
                isMuxed = isMuxed,
                userAgent = userAgent,
                rawMimeType = mimeRaw,
            )
        }
    }

    // Adaptive video-only formats (paired with Opus audio via StreamMedia.Merged)
    parseList(streaming.arr("adaptiveFormats"), isMuxed = false)
    // Progressive muxed formats as fallback
    parseList(streaming.arr("formats"), isMuxed = true)

    // Deduplicate by (height, mimeType), preferring H.264/MP4 (native Windows Media Foundation decoder)
    return parsed
        .sortedWith(
            compareByDescending<YtmVideoFormat> { it.height }
                .thenByDescending { it.mimeType == "video/mp4" }
                .thenByDescending { !it.isMuxed }
                .thenByDescending { it.bitrate }
        )
        .distinctBy { (it.height to it.mimeType) }
        .take(8)
}

/**
 * Listening-history ping data from a player response (limusic `playback_ping` /
 * SimpMusic `initPlayback`): `playbackTracking.videostatsPlaybackUrl.baseUrl` plus the
 * response's `cpn`. Both are required for the ping; either missing means no reporting.
 */


/**
 * Listening-history ping data from a player response (limusic `playback_ping` /
 * SimpMusic `initPlayback`): `playbackTracking.videostatsPlaybackUrl.baseUrl` plus the
 * response's `cpn`. Both are required for the ping; either missing means no reporting.
 */
internal fun extractPlaybackTracking(playerRoot: JsonObject): Pair<String?, String?> {
    val tracking = playerRoot.obj("playbackTracking")
    val url = tracking?.obj("videostatsPlaybackUrl")?.str("baseUrl")
        ?.takeIf { it.isNotBlank() }
    return url to playerRoot.str("cpn")?.takeIf { it.isNotBlank() }
}


internal fun extractTrackFromPlayer(
    fallback: Track,
    playerRoot: JsonObject,
    audioFormats: List<YtmAudioFormat>,
    videoFormats: List<YtmVideoFormat>,
    hlsFormats: List<YtmHlsFormat> = emptyList(),
    resolvedAtMs: Long? = null,
    expiresAtMs: Long? = null,
    resolvedClientName: String? = null,
): Track {
    val vd = playerRoot.obj("videoDetails")
    val title = vd?.str("title")?.takeIf { it.isNotBlank() } ?: fallback.title
    val author = vd?.str("author")?.takeIf { it.isNotBlank() }
    val durationMs = vd?.lng("lengthSeconds")?.let { it * 1000L } ?: fallback.durationMs
    val thumb = extractBestThumbnail(vd?.obj("thumbnail")) ?: fallback.cover
    val artists = fallback.artists.ifEmpty {
        if (author != null) listOf(artist(vd.str("channelId") ?: "author:$author", author)) else emptyList()
    }
    val audioStreamables = audioFormats.map { fmt ->
        val kbps = (fmt.bitrate / 1000).coerceAtLeast(1)
        // Label from the actual codecs parameter, not just the container.
        val codec = codecLabel(fmt.rawMimeType)
            ?: if (fmt.mimeType.contains("webm")) "OPUS" else "AAC"
        Streamable(
            id = "itag_${fmt.itag}",
            kind = Streamable.Kind.Audio,
            quality = kbps,
            label = "$codec ${kbps}k",
            mimeType = fmt.mimeType,
            bitrate = fmt.bitrate,
            sampleRate = fmt.sampleRate,
            extras = buildMap {
                put("url", fmt.url)
                put("ua", fmt.userAgent)
                put("mime", fmt.mimeType)
                // Let stream {} detect expired googlevideo URLs and re-resolve.
                resolvedAtMs?.let { put("fetchedAtMs", it.toString()) }
                expiresAtMs?.let { put("expiresAtMs", it.toString()) }
            },
        )
    }
    val bestAudio = audioFormats.firstOrNull { it.mimeType.contains("webm", ignoreCase = true) }
        ?: audioFormats.firstOrNull()
    val videoStreamables = videoFormats.mapNotNull { fmt ->
        val resLabel = fmt.qualityLabel ?: if (fmt.height > 0) "${fmt.height}p" else "Video"
        val container = if (fmt.mimeType.contains("mp4")) "MP4" else "WEBM"
        val videoCodec = codecLabel(fmt.rawMimeType)
        val isMerged = !fmt.isMuxed
        if (isMerged && bestAudio == null) return@mapNotNull null
        val extras = buildMap {
            put("url", fmt.url)
            put("ua", fmt.userAgent)
            put("mime", fmt.mimeType)
            resolvedAtMs?.let { put("fetchedAtMs", it.toString()) }
            expiresAtMs?.let { put("expiresAtMs", it.toString()) }
            if (isMerged && bestAudio != null) {
                put("mode", "merged")
                put("audioUrl", bestAudio.url)
                put("audioUa", bestAudio.userAgent)
                put("audioMime", bestAudio.mimeType)
            } else {
                put("mode", "muxed")
            }
        }
        Streamable(
            id = "v_itag_${fmt.itag}",
            kind = Streamable.Kind.Video,
            quality = fmt.height.coerceAtLeast(1),
            label = if (videoCodec != null) "$resLabel ($videoCodec · $container)" else "$resLabel ($container)",
            mimeType = fmt.mimeType,
            bitrate = fmt.bitrate,
            extras = extras,
        )
    }
    // HLS complements the plain audio selections — appended after them so the  webm/AAC
    // ordering is untouched — and is the only selection when a SABR-only client resolved.
    val hlsStreamables = hlsFormats.map { fmt ->
        Streamable(
            id = hlsStreamableId(fmt),
            kind = Streamable.Kind.Audio,
            quality = 0,
            label = if (fmt.isAudioOnly) "HLS Audio" else "HLS",
            mimeType = fmt.mimeType,
            bitrate = fmt.bitrate.takeIf { it > 0 },
            extras = buildMap {
                put("url", fmt.url)
                put("ua", fmt.userAgent)
                put("mime", fmt.mimeType)
                put("format", "hls")
                put("hlsAudioOnly", fmt.isAudioOnly.toString())
                // Same expiry/re-resolve metadata the plain streamables carry.
                resolvedAtMs?.let { put("fetchedAtMs", it.toString()) }
                expiresAtMs?.let { put("expiresAtMs", it.toString()) }
            },
        )
    }
    val isOfficialVideo = fallback.type == Track.Type.VideoSong ||
        fallback.type == Track.Type.Video ||
        fallback.type == Track.Type.HorizontalVideo
    // Echo 0.2.0 does not have a finished video player yet, so expose audio-only Opus streams
    // and keep Track.Type.Song so the player renders album artwork instead of a black surface.
    // Listening history: carry the player response's videostats ping data in the track
    // extras so tracker { mark } can report the play later (see YtmHistory.kt).
    val (pingUrl, pingCpn) = extractPlaybackTracking(playerRoot)
    val pingUa = (audioStreamables.firstOrNull() ?: videoStreamables.firstOrNull())?.let { st ->
        st.extras["ua"]
    }
    val historyExtras = buildMap {
        if (!pingUrl.isNullOrBlank()) put(YtmHistoryExtras.PLAYBACK_URL, pingUrl)
        if (!pingCpn.isNullOrBlank()) put(YtmHistoryExtras.CPN, pingCpn)
        if (!resolvedClientName.isNullOrBlank()) put(YtmHistoryExtras.CLIENT, resolvedClientName)
        if (!pingUa.isNullOrBlank()) put(YtmHistoryExtras.USER_AGENT, pingUa)
    }
    return fallback.copy(
        title = title,
        type = if (isOfficialVideo) Track.Type.Song else fallback.type,
        artists = artists,
        durationMs = durationMs,
        cover = thumb,
        streamables = audioStreamables + hlsStreamables,
        actions = if (fallback.actions.isEmpty()) defaultTrackActions else fallback.actions,
        extras = fallback.extras + historyExtras,
    )
}
