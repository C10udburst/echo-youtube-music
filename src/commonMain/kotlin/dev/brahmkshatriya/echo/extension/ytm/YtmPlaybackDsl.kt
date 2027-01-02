package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoScope
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.EchoException
import dev.brahmkshatriya.echo.models.Lyrics
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.toFeedPage
import kotlinx.coroutines.CancellationException

internal fun EchoScope.ytmTracker(deps: YtmDeps) {
    val api = deps.api
    val logger = deps.logger
    var activeSession: YtmHistorySession? = null

    suspend fun ensurePlaybackPinged(session: YtmHistorySession, currentSec: Double) {
        if (session.playbackPinged) return
        val sent = try {
            api.sendListeningHistoryPing(
                trackExtras = session.trackExtras,
                cmtSec = currentSec,
                rtSec = session.elapsedWallSec(nowEpochMs()),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to send listening history for ${session.trackId}: ${e.message}")
            null
        }
        if (sent == true) {
            session.playbackPinged = true
        } else if (sent == false) {
            logger.warn("YouTube Music rejected the listening history ping for ${session.trackId}")
        }
    }

    suspend fun flushWatchtime(
        session: YtmHistorySession,
        endSec: Double,
        state: String,
        isFinal: Boolean = false,
    ) {
        val safeEnd = endSec.coerceAtLeast(session.segmentStartSec)
        if (safeEnd - session.segmentStartSec < 1.0 && !isFinal) return
        ensurePlaybackPinged(session, safeEnd)
        if (!session.playbackPinged) return
        if (safeEnd - session.segmentStartSec < 0.5) return
        val sent = try {
            api.sendWatchtimePing(
                trackExtras = session.trackExtras,
                startSec = session.segmentStartSec,
                endSec = safeEnd,
                currentSec = safeEnd,
                rtSec = session.elapsedWallSec(nowEpochMs()),
                state = state,
                isFinal = isFinal,
                durationSec = session.durationSec,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to send watchtime for ${session.trackId}: ${e.message}")
            null
        }
        if (sent == true) {
            session.segmentStartSec = safeEnd
            session.lastMediaSec = safeEnd
        }
    }

    fun ensureHistorySession(track: Track, durationMs: Long?, initialMediaSec: Double): YtmHistorySession? {
        activeSession?.takeIf { it.trackId == track.id }?.let { return it }
        if (track.extras[YtmHistoryExtras.PLAYBACK_URL].isNullOrBlank()) return null
        val durSec = (durationMs ?: track.durationMs)?.let { it / 1000.0 }
        return YtmHistorySession(
            trackId = track.id,
            trackExtras = track.extras,
            durationSec = durSec,
            startedAtWallMs = nowEpochMs(),
            initialMediaSec = initialMediaSec,
        ).also { activeSession = it }
    }

    tracker {
        onTrackChanged { details ->
            val previous = activeSession
            activeSession = null
            if (previous != null && canReportListeningHistory(deps.sendListeningHistory(), api.isAuthenticated)) {
                flushWatchtime(previous, previous.lastMediaSec, state = "paused", isFinal = true)
            }
            if (details == null || !canReportListeningHistory(deps.sendListeningHistory(), api.isAuthenticated)) {
                return@onTrackChanged
            }
            val startSec = (details.positionMs.coerceAtLeast(0L)) / 1000.0
            val session = ensureHistorySession(details.track, details.durationMs, startSec) ?: return@onTrackChanged
            ensurePlaybackPinged(session, startSec)
        }
        onPlayingChanged { details, isPlaying ->
            if (!canReportListeningHistory(deps.sendListeningHistory(), api.isAuthenticated)) return@onPlayingChanged
            val session = activeSession ?: return@onPlayingChanged
            val posSec = details?.positionMs?.coerceAtLeast(0L)?.let { it / 1000.0 } ?: session.lastMediaSec
            if (!isPlaying && session.isPlaying) {
                session.isPlaying = false
                flushWatchtime(session, posSec, state = "paused", isFinal = details == null)
            } else if (isPlaying && !session.isPlaying) {
                session.isPlaying = true
                session.segmentStartSec = posSec
                session.lastMediaSec = posSec
                ensurePlaybackPinged(session, posSec)
            }
        }
        onSeek { details ->
            if (!canReportListeningHistory(deps.sendListeningHistory(), api.isAuthenticated)) return@onSeek
            val session = activeSession ?: return@onSeek
            if (session.trackId != details.track.id) return@onSeek
            if (session.lastMediaSec > session.segmentStartSec + 1.0) {
                flushWatchtime(session, session.lastMediaSec, state = if (session.isPlaying) "playing" else "paused")
            }
            val newSec = (details.positionMs.coerceAtLeast(0L)) / 1000.0
            session.segmentStartSec = newSec
            session.lastMediaSec = newSec
        }
        onProgress(intervalMs = 15_000L) { details ->
            if (!canReportListeningHistory(deps.sendListeningHistory(), api.isAuthenticated)) return@onProgress
            val currentSec = (details.positionMs.coerceAtLeast(0L)) / 1000.0
            val session = ensureHistorySession(details.track, details.durationMs, initialMediaSec = 0.0)
                ?: return@onProgress
            session.lastMediaSec = currentSec
            flushWatchtime(session, currentSec, state = "playing")
        }
        mark {
            thresholdMs { details ->
                historyThresholdMs(details.durationMs ?: details.track.durationMs)
            }
            handle { details ->
                if (!canReportListeningHistory(deps.sendListeningHistory(), api.isAuthenticated)) {
                    return@handle
                }
                val currentSec = (details.positionMs.coerceAtLeast(0L)) / 1000.0
                val session = ensureHistorySession(details.track, details.durationMs, initialMediaSec = 0.0)
                    ?: return@handle
                ensurePlaybackPinged(session, currentSec)
                flushWatchtime(session, currentSec, state = "playing")
            }
        }
    }
}

private val YOUTUBE_VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")

internal fun EchoScope.ytmLyrics(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson
    val logger = deps.logger
    val captionsEnabled = deps.useCaptionsAsLyrics

    lyrics {
        forTrack { t, _ ->
            // Ignore tracks from foreign extensions (e.g. SoundCloud numeric IDs) that are not
            // valid 11-character YouTube video IDs.
            if (!YOUTUBE_VIDEO_ID_REGEX.matches(t.id)) {
                return@forTrack emptyList<Lyrics>().toFeedPage()
            }
            // Cache the lyrics-tab lookup (including "no lyrics" results)
            // so reopening lyrics does not trigger a full next() request each time.
            val cacheKey = "lyrics-id:${t.id}"
            val cached = cache.get(cacheKey, TTL_LYRICS_MS)
            val lyricsBrowseId: String? = if (cached != null) {
                cached.takeIf { it.isNotEmpty() && it != "none" }
            } else {
                val found = extractLyricsBrowseId(fetchWatchNextCached(api, cache, cacheJson, t.id))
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
                val iosRoot = cachedRawJsonObject(cache, cacheJson, "lyrics-ios:${lyr.id}", TTL_LYRICS_MS, api.isAuthenticated) {
                    api.browseRaw(browseId = lyr.id, profile = YtmClients.IOS_MUSIC)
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
            val browseRoot = cachedRawJsonObject(cache, cacheJson, "lyrics-web:${lyr.id}", TTL_LYRICS_MS, api.isAuthenticated) {
                api.browseRaw(browseId = lyr.id)
            }
            val text = extractLyricsText(browseRoot)
                ?: return@load lyr
            lyr.copy(content = Lyrics.Simple(text))
        }
    }
}

