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
import dev.brahmkshatriya.echo.models.EchoException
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

internal fun EchoScope<StandardFeedItem>.ytmTracker(deps: YtmDeps) {
    val api = deps.api
    val logger = deps.logger
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    tracker {
        mark {
            thresholdMs { details ->
                historyThresholdMs(details.durationMs ?: details.track.durationMs)
            }
            handle { details ->
                if (!canReportListeningHistory(deps.sendListeningHistory(), api.isAuthenticated)) {
                    return@handle
                }
                // null = nothing to ping (no ping data on this track), so only a rejection is loud.
                val sent = runCatching {
                    api.sendListeningHistoryPing(details.track.extras)
                }.onFailure {
                    logger.warn(
                        "Failed to send listening history for ${details.track.id}: ${it.message}",
                    )
                }.getOrNull()
                if (sent == false) {
                    logger.warn(
                        "YouTube Music rejected the listening history ping for ${details.track.id}",
                    )
                }
            }
        }
    }
}

internal fun EchoScope<StandardFeedItem>.ytmLyrics(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson
    val logger = deps.logger
    val captionsEnabled = deps.useCaptionsAsLyrics

    lyrics {
        forTrack { t, _ ->
            // Cache the lyrics-tab lookup (including "no lyrics" results)
            // so reopening lyrics does not trigger a full next() request each time.
            val cacheKey = "lyrics-id:${t.id}"
            val cached = cache.get(cacheKey, TTL_LYRICS_MS)
            val lyricsBrowseId: String? = if (cached != null) {
                cached.takeIf { it.isNotEmpty() && it != "none" }
            } else {
                val found = extractLyricsBrowseId(api.next(videoId = t.id))
                cache.put(cacheKey, found ?: "none")
                found
            }
            if (lyricsBrowseId == null) return@forTrack emptyList<Lyrics>().toFeedPage()
            listOf(
                Lyrics(
                    id = lyricsBrowseId,
                    title = t.title,
                    subtitle = "YouTube Music",
                    // Video id rides along so `load` can fall back to the video's caption
                    // tracks (manual or auto-generated) when Musixmatch timing is absent.
                    extras = mapOf("videoId" to t.id),
                )
            ).toFeedPage()
        }
        load { lyr ->
            // Only IOS_MUSIC returns time-synced lyrics (timedLyricsModel); if that
            // profile fails or returns nothing, plain WEB_REMIX lyrics still work.
            val synced = runCatching {
                val iosRoot = cachedJsonObject(cache, cacheJson, "lyrics-ios:${lyr.id}", TTL_LYRICS_MS, api.isAuthenticated) {
                    api.browse(browseId = lyr.id, profile = YtmClients.IOS_MUSIC)
                }
                extractSyncedLyrics(iosRoot)
            }.getOrNull()
            if (synced != null) {
                return@load lyr.copy(subtitle = "YouTube Music (Synced)", content = synced)
            }
            // Video captions: uploads without Musixmatch timing often still carry manual or
            // auto-generated caption tracks (ASR ones are word-level).
            val videoId = lyr.extras["videoId"]
            if (videoId != null && captionsEnabled()) {
                // Sign-in problems must reach the host; only caption-specific failures fall through.
                val caption = try {
                    loadCaptionLyrics(api, cache, cacheJson, lyr.id, videoId)
                } catch (e: EchoException) {
                    if (e.error is EchoError.LoginRequired) throw e
                    logger.debug("Caption lyrics unavailable for ${lyr.id}: ${e.message}")
                    null
                } catch (e: Exception) {
                    logger.debug("Caption lyrics unavailable for ${lyr.id}: ${e.message}")
                    null
                }
                if (caption != null) {
                    return@load lyr.copy(subtitle = caption.second, content = caption.first)
                }
            }
            val browseRoot = cachedJsonObject(cache, cacheJson, "lyrics-web:${lyr.id}", TTL_LYRICS_MS, api.isAuthenticated) {
                api.browse(browseId = lyr.id)
            }
            val text = extractLyricsText(browseRoot)
                ?: return@load lyr
            lyr.copy(content = Lyrics.Simple(text))
        }
    }
}

