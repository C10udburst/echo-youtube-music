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
import dev.brahmkshatriya.echo.models.toImageSource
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

internal const val TTL_HOME_MS = 15 * 60 * 1000L
internal const val TTL_SEARCH_MS = 5 * 60 * 1000L
internal const val TTL_BROWSE_MS = 15 * 60 * 1000L
internal const val TTL_LIBRARY_MS = 10 * 60 * 1000L
internal const val TTL_PLAYER_MS = 10 * 60 * 1000L
internal const val TTL_LYRICS_MS = 24 * 60 * 60 * 1000L
internal const val SESSION_CHECK_INTERVAL_MS = 5 * 60 * 1000L

// Never double-prefix ids that already carry a YouTube browse prefix.
internal fun normalizePlaylistBrowseId(id: String): String = when {
    id.startsWith("MPREb_") || id.startsWith("RD") -> id
    id.startsWith("VL") || id.startsWith("PL") -> id
    // Podcast show pages browse by their raw MPSPPL id; a VL prefix answers with an
    // empty envelope (no contents), which parseListTracks rightly rejects.
    id.startsWith("MPSPPL") -> id
    else -> "VL$id"
}

// Browse ids that only work for a signed-in account.
internal fun String.isLibraryScoped(): Boolean =
    startsWith("FEmusic_library") ||
        startsWith("FEmusic_liked") ||
        startsWith("FEmusic_subscriptions") ||
        startsWith("FEmusic_history") ||
        startsWith("FEmusic_mood")

// An empty account menu means the stored cookie no longer maps to an
// account; clear it so the user gets a clean "sign in again" path.
internal suspend fun verifyYtmSession(
    api: InnerTubeClient,
    creds: EchoCredentials,
    logger: EchoLogger,
) {
    val menu = runCatching { api.accountMenu() }.getOrNull() ?: return
    if (parseAccountMenu(menu) != null) return
    logger.warn("YouTube Music account menu is empty; clearing expired cookie")
    api.cookie = null
    runCatching { creds.remove("ytm_cookie") }
    throw EchoError.LoginRequired.asException(
        "Your YouTube Music session has expired. Please sign in again.",
    )
}

// Cache player resolutions per video so reloading a track does not
// re-run the multi-client resolve; successful results only, short TTL.
// metadata (resolvedAt/expiresAt) travels in the envelope so cached entries
// still know when their URLs go stale.
internal suspend fun resolveMediaFormatsCached(
    api: InnerTubeClient,
    cache: YtmResponseCache,
    json: Json,
    videoId: String,
    ttlMillis: Long,
): YtmResolvedMedia {
    val key = "player:${Sha1.hex(videoId)}"
    cache.get(key, ttlMillis)?.let { raw ->
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
        val playerRoot = root?.obj("playerRoot")
        if (playerRoot != null) {
            val userAgent = root.str("userAgent") ?: YtmClients.VISIONOS.userAgent
            return YtmResolvedMedia(
                playerRoot,
                extractAudioFormats(playerRoot, userAgent),
                extractVideoFormats(playerRoot, userAgent),
                hlsFormats = parseCachedHlsFormats(root, userAgent),
                clientName = root.str("clientName") ?: "UNKNOWN",
                resolvedAtMs = root.lng("resolvedAtMs") ?: nowEpochMs(),
                expiresAtMs = root.lng("expiresAtMs"),
                cipheredFormatCount = root.int("cipheredFormatCount") ?: 0,
            )
        }
    }
    val resolved = api.resolveMediaFormats(videoId)
    if (
        resolved.audioFormats.isNotEmpty() ||
        resolved.videoFormats.isNotEmpty() ||
        resolved.hlsFormats.isNotEmpty()
    ) {
        val envelope = buildJsonObject {
            put("userAgent", (api.lastPlayerProfile ?: YtmClients.VISIONOS).userAgent)
            put("clientName", resolved.clientName)
            put("playerRoot", resolved.playerRoot)
            put("resolvedAtMs", resolved.resolvedAtMs)
            put("expiresAtMs", resolved.expiresAtMs)
            put("cipheredFormatCount", resolved.cipheredFormatCount)
            // HLS rendition URLs are not derivable from playerRoot alone, so they ride the envelope.
            put("hlsFormats", buildJsonArray {
                resolved.hlsFormats.forEach { fmt ->
                    add(
                        buildJsonObject {
                            put("url", fmt.url)
                            put("mimeType", fmt.mimeType)
                            put("userAgent", fmt.userAgent)
                            fmt.itag?.let { put("itag", it) }
                            put("isAudioOnly", fmt.isAudioOnly)
                            put("bitrate", fmt.bitrate)
                        },
                    )
                }
            })
        }
        cache.put(key, json.encodeToString(JsonObject.serializer(), envelope))
    }
    return resolved
}

/** Reads the cached [YtmResolvedMedia.hlsFormats] envelope field back (additive; absent = none). */
private fun parseCachedHlsFormats(root: JsonObject, fallbackUserAgent: String): List<YtmHlsFormat> =
    root.arr("hlsFormats")?.mapNotNull { el ->
        val o = el.asObj() ?: return@mapNotNull null
        val url = o.str("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        YtmHlsFormat(
            url = url,
            mimeType = o.str("mimeType") ?: HLS_MANIFEST_MIME,
            userAgent = o.str("userAgent") ?: fallbackUserAgent,
            itag = o.int("itag"),
            isAudioOnly = o.str("isAudioOnly")?.toBoolean() ?: false,
            bitrate = o.int("bitrate") ?: 0,
        )
    }.orEmpty()

private const val STREAM_EXPIRY_MARGIN_MS = 10 * 60 * 1000L
private const val STREAM_MAX_CACHED_AGE_MS = 5 * 60 * 60 * 1000L

/** true when a cached stream URL is expired or close enough to expiry to refresh. */
internal fun streamIsStale(extras: Map<String, String>): Boolean {
    val now = nowEpochMs()
    extras["expiresAtMs"]?.toLongOrNull()?.let { return now >= it - STREAM_EXPIRY_MARGIN_MS }
    extras["fetchedAtMs"]?.toLongOrNull()?.let { return now - it > STREAM_MAX_CACHED_AGE_MS }
    return false
}

/**
 * Build an RD mix id from a raw playlist id defensively: strip a single VL prefix and pass
 * already-RD ids through untouched — never produce VLRD... ids.
 */
internal fun radioMixId(prefix: String, rawId: String): String {
    val id = rawId.removePrefix("radio:").removePrefix("VL")
    return if (id.startsWith("RD")) id else prefix + id
}

/**
 * Seed an album radio: prefer RDAMPL over the album's own audio playlist (OLAK5uy_…),
 * falling back to RDAMVM over the album's first track. Returns (playlistId, seedVideoId).
 */
internal suspend fun albumRadioSeed(
    api: InnerTubeClient,
    album: dev.brahmkshatriya.echo.models.Album,
): Pair<String, String?> {
    // Deliberately un-caught: a failed browse (HTTP, auth, shape) must reach the user with its
    // own reason instead of collapsing into a generic "failed to seed".
    val root = api.browse(browseId = album.id)
    extractAlbumAudioPlaylistId(root)?.let { audioPlaylist ->
        return radioMixId("RDAMPL", audioPlaylist) to null
    }
    val firstTrack = parseListTracks(root).items.firstOrNull()
    if (firstTrack != null) {
        return "RDAMVM${firstTrack.id}" to firstTrack.id
    }
    throw EchoError.Custom(
        "radio_seed",
        "YouTube Music returned no playable track to seed a radio from for album ${album.id}",
    ).asException()
}

/**
 * Seed an artist radio: RDAMVM does not accept channel ids, so browse the artist page and
 * seed over its first song. Returns (playlistId, seedVideoId).
 */
internal suspend fun artistRadioSeed(
    api: InnerTubeClient,
    artist: dev.brahmkshatriya.echo.models.Artist,
): Pair<String, String?> {
    val root = api.browse(browseId = artist.id)
    val firstTrack = parseListTracks(root).items.firstOrNull()
    if (firstTrack != null) {
        return "RDAMVM${firstTrack.id}" to firstTrack.id
    }
    throw EchoError.Custom(
        "radio_seed",
        "YouTube Music returned no playable track to seed a radio from for artist ${artist.id}",
    ).asException()
}

/** Artist avatars change rarely; memoise them a week so repeat detail views skip the browse. */
internal const val TTL_ARTIST_COVER_MS = 7 * 24 * 60 * 60 * 1000L

/**
 * Fill in missing artist avatars. Album/playlist headers only carry artist names, so the
 * client shows placeholders until each artist page has been visited. Fetch every cover-less
 * artist's browse page — the same response the artist detail screen uses — and lift its
 * header thumbnail, caching the URL under "artist-cover:<id>" for [TTL_ARTIST_COVER_MS].
 */
internal suspend fun hydrateArtistCovers(
    api: InnerTubeClient,
    cache: YtmResponseCache,
    artists: List<dev.brahmkshatriya.echo.models.Artist>,
): List<dev.brahmkshatriya.echo.models.Artist> = hydrateArtistCovers(cache, artists) { artistId ->
    val root = api.browse(browseId = artistId)
    val header = root.obj("header")?.obj("musicImmersiveHeaderRenderer")
        ?: root.obj("header")?.obj("musicVisualHeaderRenderer")
        ?: extractDetailHeader(root)
    extractBestThumbnail(header)?.url
}

/**
 * Caching core of [hydrateArtistCovers] with the cover fetch injected, so the memoisation
 * policy is testable without network access.
 */
internal suspend fun hydrateArtistCovers(
    cache: YtmResponseCache,
    artists: List<dev.brahmkshatriya.echo.models.Artist>,
    fetchCover: suspend (String) -> String?,
): List<dev.brahmkshatriya.echo.models.Artist> {
    if (artists.isEmpty() || artists.all { it.cover != null }) return artists
    // Sequential fetches: cap at the handful of avatars a header actually shows so
    // compilation albums with dozens of credits don't stall the detail screen.
    val limit = minOf(artists.size, 8)
    return artists.mapIndexed { index, ar ->
        if (index >= limit || ar.cover != null) return@mapIndexed ar
        val cacheKey = "artist-cover:${ar.id}"
        val cachedUrl = cache.get(cacheKey, TTL_ARTIST_COVER_MS)
        // Empty entries are legacy negative-cache writes; treat them as a miss and refetch.
        if (!cachedUrl.isNullOrEmpty()) {
            return@mapIndexed ar.copy(cover = cachedUrl.toImageSource())
        }
        val coverUrl = runCatching { fetchCover(ar.id) }.getOrNull()
        // Only successful lookups are memoised: caching a failure would keep the placeholder
        // for the whole TTL after one transient blip, so failures retry on the next view.
        if (coverUrl != null) cache.put(cacheKey, coverUrl)
        if (coverUrl == null) ar else ar.copy(cover = coverUrl.toImageSource())
    }
}

internal fun extractQueryParam(url: String, key: String): String? {
    val query = url.substringAfter("?", "").substringBefore("#")
    if (query.isEmpty()) return null
    for (pair in query.split("&")) {
        val k = pair.substringBefore("=")
        if (k == key) return pair.substringAfter("=", "").takeIf { it.isNotBlank() }
    }
    return null
}
