package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.artist
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.math.round

/**
 * Manifest MIME the Echo host maps to HLS playback: `StreamMedia.Http.Format.Hls` resolves to
 * exactly this string in the host's `StreamMedia.toPlayableSource` (compose branch), and the
 * extension API docs list it as the HLS `mimeType` hint.
 */
internal const val HLS_MANIFEST_MIME = "application/x-mpegURL"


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


internal val HIGH_QUALITY_AUDIO_ITAGS: Set<Int> = setOf(141, 774, 256, 258, 327, 328)

internal fun isHighQualityAudio(fmt: YtmAudioFormat): Boolean =
    fmt.audioQuality == "AUDIO_QUALITY_HIGH" ||
        fmt.itag in HIGH_QUALITY_AUDIO_ITAGS ||
        fmt.bitrate >= 200_000

internal fun hasHighQualityAudio(formats: List<YtmAudioFormat>): Boolean =
    formats.any(::isHighQualityAudio)

/**
 * Checks whether a `/youtubei/v1/player` response advertises at least one high-quality / Premium
 * audio format that has a plain `url` or `signatureCipher`/`cipher` (not SABR-only).
 */
internal fun hasHighQualityRawAudio(playerRoot: JsonObject): Boolean {
    val streaming = playerRoot.obj("streamingData") ?: return false
    for (key in listOf("adaptiveFormats", "formats")) {
        val arr = streaming.arr(key) ?: continue
        for (el in arr) {
            val f = el.asObj() ?: continue
            val mime = f.str("mimeType") ?: continue
            if (!mime.startsWith("audio/")) continue
            if (extractCipherInput(f) == null) continue
            val itag = f.int("itag") ?: 0
            val bitrate = f.int("averageBitrate") ?: f.int("bitrate") ?: 0
            val quality = f.str("audioQuality")
            if (quality == "AUDIO_QUALITY_HIGH" || itag in HIGH_QUALITY_AUDIO_ITAGS || bitrate >= 200_000) {
                return true
            }
        }
    }
    return false
}

/** Collects all raw audio format objects from `streamingData.adaptiveFormats` + `formats`. */
internal fun collectRawAudioFormatObjects(playerRoot: JsonObject): List<JsonObject> {
    val streaming = playerRoot.obj("streamingData") ?: return emptyList()
    return buildList {
        for (key in listOf("adaptiveFormats", "formats")) {
            streaming.arr(key)?.forEach { el ->
                val f = el.asObj() ?: return@forEach
                if (f.str("mimeType")?.startsWith("audio/") == true) add(f)
            }
        }
    }
}

private fun resolveFormatUrl(formatObj: JsonObject, cipher: YtmPlayerCipher?): String? {
    formatObj.str("url")?.takeIf { it.isNotBlank() }?.let { return it }
    if (cipher == null) return null
    val rawCipher = formatObj.str("signatureCipher")?.takeIf { it.isNotBlank() }
        ?: formatObj.str("cipher")?.takeIf { it.isNotBlank() }
        ?: return null
    return decipherSignatureCipher(rawCipher, cipher.steps)
}

internal fun audioStreamableId(fmt: YtmAudioFormat): String {
    val trackId = fmt.audioTrackId?.takeIf { it.isNotBlank() }
    val base = if (trackId != null) "itag_${fmt.itag}_$trackId" else "itag_${fmt.itag}"
    return if (fmt.isDrc) "${base}_drc" else base
}

internal fun parseAudioTrackIdFromStreamableId(streamableId: String): String? {
    val body = streamableId.removePrefix("itag_").removeSuffix("_drc")
    val sep = body.indexOf('_')
    return if (sep > 0 && sep + 1 < body.length) body.substring(sep + 1) else null
}

private fun parseTrackLangCode(audioTrackId: String?): String? =
    audioTrackId?.substringBefore('.')?.trim()?.lowercase()?.takeIf { it.isNotBlank() }

private fun parseTrackKindSuffix(audioTrackId: String?): String? =
    audioTrackId?.substringAfter('.', "")?.trim()?.takeIf { it.isNotBlank() }

internal fun isDescriptiveAudioTrack(fmt: YtmAudioFormat): Boolean =
    parseTrackKindSuffix(fmt.audioTrackId) == "10" ||
        fmt.audioTrackName?.contains("descriptive", ignoreCase = true) == true

internal fun isOriginalAudioTrack(fmt: YtmAudioFormat): Boolean =
    parseTrackKindSuffix(fmt.audioTrackId) == "4" ||
        fmt.audioTrackName?.contains("original", ignoreCase = true) == true

internal fun matchesLanguageCode(trackLang: String?, preferredLanguage: String?): Boolean {
    val a = trackLang?.trim()?.lowercase()?.replace('_', '-')?.takeIf { it.isNotBlank() } ?: return false
    val b = preferredLanguage?.trim()?.lowercase()?.replace('_', '-')?.takeIf { it.isNotBlank() } ?: return false
    if (a == b) return true
    return a.substringBefore('-') == b.substringBefore('-')
}

internal fun resolveAudioTrackDisplayName(fmt: YtmAudioFormat): String? {
    fmt.audioTrackName?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
    val lang = parseTrackLangCode(fmt.audioTrackId) ?: return null
    val baseLang = lang.substringBefore('-')
    val label = LANGUAGE_OPTIONS.firstOrNull { it.value.equals(lang, ignoreCase = true) }?.label
        ?: LANGUAGE_OPTIONS.firstOrNull { it.value.equals(baseLang, ignoreCase = true) }?.label
        ?: lang.uppercase()
    return when (parseTrackKindSuffix(fmt.audioTrackId)) {
        "4" -> "$label (Original)"
        "10" -> "$label (Audio Description)"
        else -> label
    }
}

/**
 * Picks the preferred `audioTrack.id` for a multi-lingual video based on the extension's current
 * language (`preferredLanguage`, e.g. `"en"`, `"hi"`), falling back to YouTube's `audioIsDefault`,
 * then the original audio track (`.4`), while avoiding audio-description (`.10`) tracks unless
 * nothing else exists.
 */
internal fun selectPreferredAudioTrackId(
    formats: List<YtmAudioFormat>,
    preferredLanguage: String?,
): String? {
    val byTrack = linkedMapOf<String, YtmAudioFormat>()
    for (fmt in formats) {
        val tid = fmt.audioTrackId?.takeIf { it.isNotBlank() } ?: continue
        if (tid !in byTrack) byTrack[tid] = fmt
    }
    if (byTrack.isEmpty()) return null
    val prefNorm = preferredLanguage?.trim()?.lowercase()?.replace('_', '-')
    return byTrack.entries.minWithOrNull(
        compareBy<Map.Entry<String, YtmAudioFormat>>(
            { if (isDescriptiveAudioTrack(it.value)) 1 else 0 },
            { if (matchesLanguageCode(parseTrackLangCode(it.key), prefNorm)) 0 else 1 },
            {
                if (matchesLanguageCode(parseTrackLangCode(it.key), prefNorm)) {
                    when {
                        parseTrackLangCode(it.key) == prefNorm && isOriginalAudioTrack(it.value) -> 0
                        isOriginalAudioTrack(it.value) -> 1
                        it.value.audioTrackIsDefault -> 2
                        parseTrackKindSuffix(it.key) == "3" -> 3
                        parseTrackKindSuffix(it.key) == "2" -> 4
                        else -> 5
                    }
                } else {
                    when {
                        it.value.audioTrackIsDefault -> 0
                        isOriginalAudioTrack(it.value) -> 1
                        else -> 2
                    }
                }
            },
        ),
    )?.key
}

internal fun extractAudioFormats(
    playerRoot: JsonObject,
    userAgent: String,
    cipher: YtmPlayerCipher? = null,
    solvedUrlsByIndex: Map<Int, String> = emptyMap(),
): List<YtmAudioFormat> {
    val rawFormats = collectRawAudioFormatObjects(playerRoot)
    val all = rawFormats.mapIndexedNotNull { index, f ->
        val url = solvedUrlsByIndex[index]?.takeIf { it.isNotBlank() }
            ?: resolveFormatUrl(f, cipher)
            ?: return@mapIndexedNotNull null
        val mime = f.str("mimeType") ?: return@mapIndexedNotNull null
        val itag = f.int("itag") ?: 0
        val bitrate = f.int("averageBitrate") ?: f.int("bitrate") ?: 0
        val sampleRate = f.int("audioSampleRate")
        val contentLength = f.lng("contentLength")
        val loudnessDb = f.dbl("loudnessDb")
        val audioQuality = f.str("audioQuality")
        val audioTrack = f.obj("audioTrack")
        val audioTrackId = audioTrack?.str("id")?.takeIf { it.isNotBlank() }
        val audioTrackName = audioTrack?.str("displayName")?.takeIf { it.isNotBlank() }
        val audioTrackIsDefault = audioTrack?.bool("audioIsDefault") == true
        val isDrc = f.bool("isDrc") == true
        YtmAudioFormat(
            itag = itag,
            url = url,
            mimeType = mime.substringBefore(";").trim(),
            bitrate = bitrate,
            sampleRate = sampleRate,
            contentLength = contentLength,
            userAgent = userAgent,
            rawMimeType = mime,
            loudnessDb = loudnessDb,
            audioQuality = audioQuality,
            audioTrackId = audioTrackId,
            audioTrackName = audioTrackName,
            audioTrackIsDefault = audioTrackIsDefault,
            isDrc = isDrc,
        )
    }
    // Drop redundant DRC ("Stable Volume") twins whenever a normal non-DRC format exists for the
    // same (itag, audioTrackId), keeping full dynamic range and avoiding duplicate quality rows.
    val nonDrcKeys = all.filterNot { it.isDrc }.mapTo(HashSet()) { it.itag to it.audioTrackId }
    val deduped = all.filter { !it.isDrc || (it.itag to it.audioTrackId) !in nonDrcKeys }
    // High-quality Premium tiers (e.g. 256k Opus itag 774 / 256k AAC itag 141) always sort first;
    // within the same tier prefer Opus (audio/webm) over AAC, then highest bitrate.
    return deduped.sortedWith(
        compareByDescending<YtmAudioFormat> { isHighQualityAudio(it) }
            .thenByDescending { it.mimeType.contains("webm", ignoreCase = true) }
            .thenByDescending { it.bitrate },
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
private data class HlsAudioEntry(
    val groupId: Int,
    val uri: String,
    val language: String?,
    val name: String?,
    val isDefault: Boolean,
    val isDescriptive: Boolean,
)

private val HLS_GROUP_PRIORITY = listOf(141, 235, 328, 327, 234, 233)

internal fun extractHlsAudioRendition(
    masterText: String,
    userAgent: String,
    preferredLanguage: String? = null,
): YtmHlsFormat? {
    val renditions = mutableListOf<HlsAudioEntry>()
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
        val characteristics = attrs["CHARACTERISTICS"].orEmpty()
        val name = attrs["NAME"]?.takeIf { it.isNotBlank() }
        renditions += HlsAudioEntry(
            groupId = attrs["GROUP-ID"]?.toIntOrNull() ?: 0,
            uri = uri,
            language = attrs["LANGUAGE"]?.takeIf { it.isNotBlank() },
            name = name,
            isDefault = attrs["DEFAULT"].equals("YES", ignoreCase = true),
            isDescriptive = characteristics.contains("describes-video", ignoreCase = true) ||
                name?.contains("descriptive", ignoreCase = true) == true,
        )
    }
    if (renditions.isEmpty()) return null
    val distinctLangs = renditions.mapNotNull { it.language?.lowercase() }.toSet()
    val best = renditions.minWithOrNull(
        compareBy<HlsAudioEntry>(
            { if (it.isDescriptive) 1 else 0 },
            { if (matchesLanguageCode(it.language, preferredLanguage)) 0 else 1 },
            { if (it.isDefault) 0 else 1 },
            {
                val idx = HLS_GROUP_PRIORITY.indexOf(it.groupId)
                if (idx >= 0) idx else HLS_GROUP_PRIORITY.size
            },
            { -it.groupId },
        ),
    ) ?: return null
    return YtmHlsFormat(
        url = best.uri,
        mimeType = HLS_MANIFEST_MIME,
        userAgent = userAgent,
        itag = best.groupId.takeIf { it > 0 },
        isAudioOnly = true,
        audioTrackName = if (distinctLangs.size > 1) best.name else null,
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


internal fun extractVideoFormats(
    playerRoot: JsonObject,
    userAgent: String,
    cipher: YtmPlayerCipher? = null,
): List<YtmVideoFormat> {
    val streaming = playerRoot.obj("streamingData") ?: return emptyList()
    val parsed = mutableListOf<YtmVideoFormat>()

    fun parseList(arr: JsonArray?, isMuxed: Boolean) {
        if (arr == null) return
        for (el in arr) {
            val f = el.asObj() ?: continue
            val url = resolveFormatUrl(f, cipher) ?: continue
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

internal fun extractWatchtimeTrackingUrl(playerRoot: JsonObject): String? =
    playerRoot.obj("playbackTracking")
        ?.obj("videostatsWatchtimeUrl")
        ?.str("baseUrl")
        ?.takeIf { it.isNotBlank() }


/**
 * Computes ReplayGain 2.0 (-18 LUFS reference) track gain in dB from YouTube's player
 * loudness metadata (`trackAbsoluteLoudnessLkfs`, format `loudnessDb`, or
 * `playerConfig.audioConfig.loudnessDb` / `perceptualLoudnessDb`, which are relative to -14 LUFS).
 */
internal fun extractTrackGainDb(
    playerRoot: JsonObject,
    formatLoudnessDb: Double? = null,
): Double? {
    val audioConfig = playerRoot.obj("playerConfig")?.obj("audioConfig")
    val rawGain = audioConfig?.dbl("trackAbsoluteLoudnessLkfs")?.let { lkfs -> -18.0 - lkfs }
        ?: (formatLoudnessDb ?: audioConfig?.dbl("loudnessDb") ?: audioConfig?.dbl("perceptualLoudnessDb"))
            ?.let { db -> -4.0 - db }
        ?: return null
    if (!rawGain.isFinite() || rawGain !in -30.0..30.0) return null
    return round(rawGain * 100.0) / 100.0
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
    resolvedCpn: String? = null,
    trackingRoot: JsonObject? = null,
    preferredLanguage: String? = null,
): Track {
    val vd = playerRoot.obj("videoDetails")
    val title = vd?.str("title")?.takeIf { it.isNotBlank() } ?: fallback.title
    val author = vd?.str("author")?.takeIf { it.isNotBlank() }
    val durationMs = vd?.lng("lengthSeconds")?.let { it * 1000L } ?: fallback.durationMs
    val thumb = extractBestThumbnail(vd?.obj("thumbnail")) ?: fallback.cover
    val artists = fallback.artists.ifEmpty {
        if (author != null) listOf(artist(vd.str("channelId") ?: "author:$author", author)) else emptyList()
    }
    val trackGainDb = extractTrackGainDb(playerRoot)

    val distinctTrackIds = audioFormats.mapNotNull { it.audioTrackId?.takeIf(String::isNotBlank) }.distinct()
    val isMultiLingual = distinctTrackIds.size > 1
    val preferredTrackId = if (isMultiLingual) {
        selectPreferredAudioTrackId(audioFormats, preferredLanguage)
    } else {
        null
    }

    // For multi-lingual tracks, expose every quality of the current/preferred language plus the
    // best quality of each alternate language (Original pinned right after preferred, then A-Z).
    // Echo's adaptive quality coordinator sorts streamables by bitrate DESC (and picks the last
    // equal-bitrate entry in Auto mode), so within the same bitrate tier (~15%) we give the
    // preferred language's top stream +1 bps (no visible kbps change) so Echo auto-selects the
    // current language across Highest, Auto (fast & slow), and Lowest quality preferences.
    val selectedAudioFormats: List<YtmAudioFormat>
    val sameTierPreferredBitrateFloor: Int
    if (isMultiLingual && preferredTrackId != null) {
        val preferredList = audioFormats.filter { it.audioTrackId == preferredTrackId }
        val otherBest = audioFormats
            .filter { it.audioTrackId != preferredTrackId }
            .groupBy { it.audioTrackId }
            .values
            .map { it.first() }
            .sortedWith(
                compareBy<YtmAudioFormat>(
                    { if (isOriginalAudioTrack(it)) 0 else 1 },
                    { if (isDescriptiveAudioTrack(it)) 1 else 0 },
                    { (resolveAudioTrackDisplayName(it) ?: it.audioTrackId.orEmpty()).lowercase() },
                ),
            )
        selectedAudioFormats = preferredList + otherBest
        val prefTopBps = preferredList.firstOrNull()?.bitrate ?: 0
        val maxSameTierOther = otherBest
            .map { it.bitrate }
            .filter { prefTopBps > 0 && it >= prefTopBps && it <= (prefTopBps * 1.15).toInt() }
            .maxOrNull() ?: 0
        sameTierPreferredBitrateFloor = if (maxSameTierOther >= prefTopBps && maxSameTierOther > 0) {
            maxSameTierOther + 1
        } else {
            prefTopBps
        }
    } else {
        selectedAudioFormats = audioFormats
        sameTierPreferredBitrateFloor = 0
    }

    val audioStreamables = selectedAudioFormats.mapIndexed { idx, fmt ->
        val kbps = (fmt.bitrate / 1000).coerceAtLeast(1)
        // Label from the actual codecs parameter, not just the container.
        val codec = codecLabel(fmt.rawMimeType)
            ?: if (fmt.mimeType.contains("webm")) "OPUS" else "AAC"
        val gainDb = extractTrackGainDb(playerRoot, fmt.loudnessDb)
        val isPreferredLang = isMultiLingual && fmt.audioTrackId == preferredTrackId
        val trackDisplayName = if (isMultiLingual) resolveAudioTrackDisplayName(fmt) else null
        val baseLabel = if (fmt.isDrc) "$codec ${kbps}k (DRC)" else "$codec ${kbps}k"
        val label = if (!trackDisplayName.isNullOrBlank()) "$trackDisplayName · $baseLabel" else baseLabel
        val effectiveBitrate = if (isPreferredLang && idx == 0 && sameTierPreferredBitrateFloor > fmt.bitrate) {
            sameTierPreferredBitrateFloor
        } else {
            fmt.bitrate
        }
        val effectiveQuality = when {
            isPreferredLang -> kbps + 10_000
            isMultiLingual && isOriginalAudioTrack(fmt) -> kbps + 5_000
            else -> kbps
        }
        Streamable(
            id = audioStreamableId(fmt),
            kind = Streamable.Kind.Audio,
            quality = effectiveQuality,
            label = label,
            mimeType = fmt.mimeType,
            bitrate = effectiveBitrate,
            sampleRate = fmt.sampleRate,
            extras = buildMap {
                put("url", fmt.url)
                put("ua", fmt.userAgent)
                put("mime", fmt.mimeType)
                fmt.contentLength?.takeIf { it > 0L }?.let { put("contentLength", it.toString()) }
                gainDb?.let { put("replayGainDb", it.toString()) }
                fmt.audioTrackId?.let { put("audioTrackId", it) }
                trackDisplayName?.let { put("audioTrackName", it) }
                // Let stream {} detect expired googlevideo URLs and re-resolve.
                resolvedAtMs?.let { put("fetchedAtMs", it.toString()) }
                expiresAtMs?.let { put("expiresAtMs", it.toString()) }
            },
        )
    }
    val bestAudio = selectedAudioFormats.firstOrNull {
        (!isMultiLingual || it.audioTrackId == preferredTrackId) &&
            it.mimeType.contains("webm", ignoreCase = true)
    } ?: selectedAudioFormats.firstOrNull()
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
            trackGainDb?.let { put("replayGainDb", it.toString()) }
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
        val hlsBase = if (fmt.isAudioOnly) "HLS Audio" else "HLS"
        val hlsLabel = fmt.audioTrackName?.takeIf { it.isNotBlank() }?.let { "$it · $hlsBase" } ?: hlsBase
        Streamable(
            id = hlsStreamableId(fmt),
            kind = Streamable.Kind.Audio,
            quality = 0,
            label = hlsLabel,
            mimeType = fmt.mimeType,
            bitrate = fmt.bitrate.takeIf { it > 0 },
            extras = buildMap {
                put("url", fmt.url)
                put("ua", fmt.userAgent)
                put("mime", fmt.mimeType)
                put("format", "hls")
                put("hlsAudioOnly", fmt.isAudioOnly.toString())
                trackGainDb?.let { put("replayGainDb", it.toString()) }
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
    // Listening history: carry the player response's videostats playback + watchtime URLs in the
    // track extras so tracker {} can report plays & watchtime back to music.youtube.com.
    val effectiveTrackingRoot = trackingRoot ?: playerRoot
    val primaryTracking = extractPlaybackTracking(effectiveTrackingRoot)
    val pingUrl = primaryTracking.first
    val responseCpn = primaryTracking.second
    val fallbackPing = if (pingUrl.isNullOrBlank() && trackingRoot != null) {
        extractPlaybackTracking(playerRoot)
    } else {
        null
    }
    val finalPingUrl = pingUrl ?: fallbackPing?.first
    val watchtimeUrl = extractWatchtimeTrackingUrl(effectiveTrackingRoot)
        ?: if (trackingRoot != null) extractWatchtimeTrackingUrl(playerRoot) else null
    val pingCpn = responseCpn
        ?: fallbackPing?.second
        ?: if (!finalPingUrl.isNullOrBlank()) resolvedCpn?.takeIf { it.isNotBlank() } else null
    val pingUa = (audioStreamables.firstOrNull() ?: videoStreamables.firstOrNull())?.let { st ->
        st.extras["ua"]
    }
    val historyExtras = buildMap {
        if (!finalPingUrl.isNullOrBlank()) put(YtmHistoryExtras.PLAYBACK_URL, finalPingUrl)
        if (!watchtimeUrl.isNullOrBlank()) put(YtmHistoryExtras.WATCHTIME_URL, watchtimeUrl)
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
