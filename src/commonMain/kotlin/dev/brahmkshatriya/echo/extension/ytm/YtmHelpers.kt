package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoAccounts
import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.toImageSource
import kotlinx.coroutines.CancellationException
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
// Note: FEmusic_moods_and_genres and FEmusic_moods_and_genres_category are public on music.youtube.com.
internal fun String.isLibraryScoped(): Boolean =
    startsWith("FEmusic_library") ||
        startsWith("FEmusic_liked") ||
        startsWith("FEmusic_subscriptions") ||
        startsWith("FEmusic_history")

/**
 * Updates the active Echo account's subtitle (and optional refreshed profile fields) in place so
 * the account sheet and header always reflect whether the user has YouTube Premium or Free.
 */
internal suspend fun syncAccountSubscriptionStatus(
    accounts: EchoAccounts,
    logger: EchoLogger,
    isPremium: Boolean,
    refreshedAccount: Account? = null,
    expectedAccountId: String? = null,
) {
    val current = try {
        accounts.current()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return
    } ?: return
    if (expectedAccountId != null && current.id != expectedAccountId) return
    val baseIdentity = refreshedAccount?.subtitle ?: current.subtitle
    val nextSubtitle = formatAccountSubtitle(baseIdentity, isPremium)
    val nextName = refreshedAccount?.name?.takeIf { it.isNotBlank() } ?: current.name
    val nextAvatar = refreshedAccount?.avatar ?: current.avatar
    val nextExtras = current.extras + ("is_premium" to isPremium.toString())
    val updated = current.copy(
        name = nextName,
        subtitle = nextSubtitle,
        avatar = nextAvatar,
        extras = nextExtras,
    )
    if (updated == current) return
    try {
        accounts.upsert(updated)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn("Failed to update YouTube Music account subscription subtitle: ${e.message}")
    }
}

/**
 * Refreshes the signed-in account's Premium status from `music.youtube.com` `ytcfg`
 * (`IS_SUBSCRIBER`), falling back to `/youtubei/v1/account/account_menu` when `ytcfg` does not
 * report a logged-in subscriber flag or when the stored account lacks profile identity/avatar.
 */
internal suspend fun refreshAccountSubscriptionStatus(
    api: InnerTubeClient,
    accounts: EchoAccounts,
    logger: EchoLogger,
    currentAccount: Account? = null,
) {
    if (!api.isAuthenticated) return
    val expectedId = currentAccount?.id
    val cfg = try {
        api.bootstrapWebConfig(force = true, notifyPremium = false)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    val account = currentAccount ?: try {
        accounts.current()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    val needsProfileFallback = account == null ||
        stripPlanTierFromSubtitle(account.subtitle).isNullOrBlank() ||
        account.name == "YouTube Music"
    // Avoid chaining a second failing request when the initial network fetch failed offline.
    if (cfg != null && (api.isPremium == null || needsProfileFallback)) {
        val menu = try {
            api.accountMenu()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (menu != null) {
            val resolvedPremium = api.isPremium ?: parseAccountMenuPremium(menu)
            val parsed = parseAccountMenu(menu, isPremium = resolvedPremium)
            if (resolvedPremium != null) {
                api.updatePremiumStatus(resolvedPremium, notify = false)
                syncAccountSubscriptionStatus(
                    accounts, logger, resolvedPremium, refreshedAccount = parsed, expectedAccountId = expectedId,
                )
            }
            return
        }
    }
    api.isPremium?.let { premium ->
        syncAccountSubscriptionStatus(accounts, logger, premium, expectedAccountId = expectedId)
    }
}

// An empty account menu means the stored cookie no longer maps to an
// account; clear it so the user gets a clean "sign in again" path.
internal suspend fun verifyYtmSession(
    api: InnerTubeClient,
    accounts: EchoAccounts,
    logger: EchoLogger,
) {
    try {
        api.bootstrapWebConfig(force = true, notifyPremium = false)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Non-fatal; fall back to account_menu below.
    }
    val menu = try {
        api.accountMenu()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } ?: return
    val resolvedPremium = api.isPremium ?: parseAccountMenuPremium(menu)
    val parsed = parseAccountMenu(menu, isPremium = resolvedPremium)
    if (parsed != null) {
        if (resolvedPremium != null) {
            api.updatePremiumStatus(resolvedPremium, notify = false)
            syncAccountSubscriptionStatus(accounts, logger, resolvedPremium, refreshedAccount = parsed)
        }
        return
    }
    logger.warn("YouTube Music account menu is empty; clearing expired cookie")
    api.cookie = null
    try {
        accounts.signOut()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Session is already being cleared locally.
    }
    throw EchoError.LoginRequired.asException(
        "Your YouTube Music session has expired. Please sign in again.",
    )
}

internal data class YtmRadioSeed(
    val playlistId: String,
    val videoId: String? = null,
    val params: String? = null,
)

/** Playlist IDs that only serve tracks via `/youtubei/v1/next` rather than `/youtubei/v1/browse`. */
internal fun isWatchOnlyPlaylistId(id: String): Boolean {
    val bare = id.removePrefix("VL")
    return bare.startsWith("RDTMAK") ||
        bare.startsWith("RDAM") ||
        bare.startsWith("RDEM") ||
        bare.startsWith("OLAK5uy_")
}

// Cache player resolutions per video + auth state so signing in with YouTube Premium immediately
// resolves fresh 256k streams, and deciphered audioFormats + trackingRoot survive cache hits.
internal suspend fun resolveMediaFormatsCached(
    api: InnerTubeClient,
    cache: YtmResponseCache,
    json: Json,
    videoId: String,
    ttlMillis: Long,
): YtmResolvedMedia {
    val key = "player:v4:${Sha1.hex("$videoId|${api.isAuthenticated}|${api.hl}")}"
    cache.get(key, ttlMillis)?.let { raw ->
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
        val playerRoot = root?.obj("playerRoot")
        if (playerRoot != null) {
            val userAgent = root.str("userAgent") ?: YtmClients.VISIONOS.userAgent
            val cachedAudio = parseCachedAudioFormats(root, userAgent)
                .ifEmpty { extractAudioFormats(playerRoot, userAgent) }
            return YtmResolvedMedia(
                playerRoot = playerRoot,
                audioFormats = cachedAudio,
                videoFormats = extractVideoFormats(playerRoot, userAgent),
                hlsFormats = parseCachedHlsFormats(root, userAgent),
                clientName = root.str("clientName") ?: "UNKNOWN",
                resolvedAtMs = root.lng("resolvedAtMs") ?: nowEpochMs(),
                expiresAtMs = root.lng("expiresAtMs"),
                cipheredFormatCount = root.int("cipheredFormatCount") ?: 0,
                cpn = root.str("cpn"),
                trackingRoot = root.obj("trackingRoot"),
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
            resolved.cpn?.let { put("cpn", it) }
            resolved.trackingRoot?.let { put("trackingRoot", it) }
            // Deciphered signatureCipher URLs are not plain in playerRoot, so cache audioFormats explicitly.
            put("audioFormats", buildJsonArray {
                resolved.audioFormats.forEach { fmt ->
                    add(
                        buildJsonObject {
                            put("itag", fmt.itag)
                            put("url", fmt.url)
                            put("mimeType", fmt.mimeType)
                            put("bitrate", fmt.bitrate)
                            fmt.sampleRate?.let { put("sampleRate", it) }
                            fmt.contentLength?.let { put("contentLength", it) }
                            put("userAgent", fmt.userAgent)
                            put("rawMimeType", fmt.rawMimeType)
                            fmt.loudnessDb?.let { put("loudnessDb", it) }
                            fmt.audioQuality?.let { put("audioQuality", it) }
                            fmt.audioTrackId?.let { put("audioTrackId", it) }
                            fmt.audioTrackName?.let { put("audioTrackName", it) }
                            if (fmt.audioTrackIsDefault) put("audioTrackIsDefault", true)
                            if (fmt.isDrc) put("isDrc", true)
                        },
                    )
                }
            })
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
                            fmt.audioTrackName?.let { put("audioTrackName", it) }
                        },
                    )
                }
            })
        }
        cache.put(key, json.encodeToString(JsonObject.serializer(), envelope))
    }
    return resolved
}

private fun parseCachedAudioFormats(root: JsonObject, fallbackUserAgent: String): List<YtmAudioFormat> =
    root.arr("audioFormats")?.mapNotNull { el ->
        val o = el.asObj() ?: return@mapNotNull null
        val url = o.str("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val mime = o.str("mimeType")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        YtmAudioFormat(
            itag = o.int("itag") ?: 0,
            url = url,
            mimeType = mime,
            bitrate = o.int("bitrate") ?: 0,
            sampleRate = o.int("sampleRate"),
            contentLength = o.lng("contentLength"),
            userAgent = o.str("userAgent") ?: fallbackUserAgent,
            rawMimeType = o.str("rawMimeType") ?: mime,
            loudnessDb = o.dbl("loudnessDb"),
            audioQuality = o.str("audioQuality"),
            audioTrackId = o.str("audioTrackId"),
            audioTrackName = o.str("audioTrackName"),
            audioTrackIsDefault = o.bool("audioTrackIsDefault") == true,
            isDrc = o.bool("isDrc") == true,
        )
    }.orEmpty()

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
            audioTrackName = o.str("audioTrackName"),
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
 * Fetches and briefly caches `/youtubei/v1/next` for [videoId] so `tracks { feed }` (Related /
 * Up Next) and `lyrics { forTrack }` reuse the same watch-next envelope instead of duplicating
 * the request.
 */
internal suspend fun fetchWatchNextCached(
    api: InnerTubeClient,
    cache: YtmResponseCache,
    json: Json,
    videoId: String,
): JsonObject = cachedJsonObject(
    cache, json, "next:$videoId", TTL_BROWSE_MS, api.isAuthenticated,
) {
    api.next(videoId = videoId, playlistId = "RDAMVM$videoId")
}

/**
 * Seed an album radio: prefer RDAMPL over the album's own audio playlist (OLAK5uy_…),
 * falling back to RDAMVM over the album's first track. Returns (playlistId, seedVideoId).
 */
internal suspend fun albumRadioSeed(
    api: InnerTubeClient,
    album: dev.brahmkshatriya.echo.models.Album,
    cache: YtmResponseCache? = null,
    cacheJson: Json? = null,
): Pair<String, String?> {
    // Deliberately un-caught: a failed browse (HTTP, auth, shape) must reach the user with its
    // own reason instead of collapsing into a generic "failed to seed".
    val root = if (cache != null && cacheJson != null) {
        cachedJsonObject(cache, cacheJson, "album:${album.id}", TTL_BROWSE_MS, api.isAuthenticated) {
            api.browse(browseId = album.id)
        }
    } else {
        api.browse(browseId = album.id)
    }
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
 * Seed an artist radio: prefer the artist page's dedicated `Mix` / `startRadioButton` watch
 * endpoint (`RDEM...`), falling back to `RDAMVM` over the artist's first song.
 */
internal suspend fun artistRadioSeed(
    api: InnerTubeClient,
    artist: dev.brahmkshatriya.echo.models.Artist,
    cache: YtmResponseCache? = null,
    cacheJson: Json? = null,
): YtmRadioSeed {
    artist.extras["radioPlaylistId"]?.takeIf { it.isNotBlank() }?.let { pid ->
        return YtmRadioSeed(
            playlistId = pid,
            videoId = artist.extras["radioVideoId"],
            params = artist.extras["radioParams"],
        )
    }
    val root = if (cache != null && cacheJson != null) {
        cachedJsonObject(cache, cacheJson, "artist:${artist.id}", TTL_BROWSE_MS, api.isAuthenticated) {
            api.browse(browseId = artist.id)
        }
    } else {
        api.browse(browseId = artist.id)
    }
    extractArtistRadioSeed(root)?.let { return it }
    val firstTrack = if (hasTrackListEnvelope(root)) parseListTracks(root).items.firstOrNull() else null
    if (firstTrack != null) {
        return YtmRadioSeed(playlistId = "RDAMVM${firstTrack.id}", videoId = firstTrack.id, params = "wAEB")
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
