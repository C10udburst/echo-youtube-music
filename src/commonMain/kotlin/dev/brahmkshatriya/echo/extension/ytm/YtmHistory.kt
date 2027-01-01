package dev.brahmkshatriya.echo.extension.ytm

import io.ktor.http.encodeURLQueryComponent
import kotlin.math.roundToLong
import kotlin.random.Random

// Sending listening history back to Google: GETs on the player response's
// `playbackTracking.videostatsPlaybackUrl.baseUrl` (on start) and
// `playbackTracking.videostatsWatchtimeUrl.baseUrl` (progress / pause / seek / finish)
// rewritten to `https://music.youtube.com/api/stats/...` with `c=WEB_REMIX`, `cver`, `cpn`,
// `ver=2`, and `cmt`/`st`/`et`/`rt`/`state` — matching music.youtube.com's telemetry.

private const val CPN_ALPHABET =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
private const val CPN_LENGTH = 16

/**
 * Generates a YouTube Client Playback Nonce (`cpn`): 16 random URL-safe base64 characters.
 * Sent in `/youtubei/v1/player` and echoed in `videostatsPlaybackUrl` / `videostatsWatchtimeUrl`
 * pings because mobile/visionOS player responses omit `cpn` unless supplied by the client.
 */
internal fun generateCpn(random: Random = Random.Default): String = buildString(CPN_LENGTH) {
    repeat(CPN_LENGTH) {
        append(CPN_ALPHABET[random.nextInt(CPN_ALPHABET.length)])
    }
}

/** Track extras keys carrying the ping data captured at stream-resolution time. */
internal object YtmHistoryExtras {
    const val PLAYBACK_URL = "historyPlaybackUrl"
    const val WATCHTIME_URL = "historyWatchtimeUrl"
    const val CPN = "historyCpn"
    const val CLIENT = "historyClient"
    const val USER_AGENT = "historyUa"
}

/** How far into a track a play counts (limusic `history_threshold`): halfway, capped at 30s. */
internal fun historyThresholdMs(durationMs: Long?): Long {
    val d = durationMs ?: return 30_000L
    if (d > 1_000L) return (d / 2L).coerceAtMost(30_000L)
    return 30_000L
}

/** Gating for the listening-history report: needs the toggle on AND a signed-in account. */
internal fun canReportListeningHistory(toggleEnabled: Boolean, signedIn: Boolean): Boolean =
    toggleEnabled && signedIn

/**
 * Rewrites `s.youtube.com` / `www.youtube.com` stats URLs to `music.youtube.com` so playback and
 * watchtime pings feed YouTube Music's own listening history (`FEmusic_history`) and algorithm.
 */
internal fun rewriteToMusicStatsHost(url: String): String = when {
    url.startsWith("https://s.youtube.com/") ->
        "https://music.youtube.com/" + url.removePrefix("https://s.youtube.com/")
    url.startsWith("https://www.youtube.com/") ->
        "https://music.youtube.com/" + url.removePrefix("https://www.youtube.com/")
    else -> url
}

internal fun formatStatsSeconds(seconds: Double): String {
    val clamped = seconds.coerceAtLeast(0.0)
    val millis = (clamped * 1000.0).roundToLong()
    val whole = millis / 1000L
    val frac = (millis % 1000L).toString().padStart(3, '0')
    return "$whole.$frac"
}

/**
 * Build the playback ping URL: chain `c=<client>&cpn=<cpn>&ver=2` (plus optional `cver`, `cmt`,
 * `rt`) onto the baseUrl YouTube issued. Pure — unit-tested. Null when the base URL is missing.
 */
internal fun buildPlaybackPingUrl(
    baseUrl: String?,
    clientName: String,
    cpn: String,
    clientVersion: String? = null,
    cmtSec: Double? = null,
    rtSec: Double? = null,
    useMusicHost: Boolean = false,
): String? {
    val raw = baseUrl?.takeIf { it.isNotBlank() } ?: return null
    val base = if (useMusicHost) rewriteToMusicStatsHost(raw) else raw
    val sep = if (base.contains('?')) '&' else '?'
    return buildString {
        append(base)
        append(sep)
        append("c=").append(clientName.encodeURLQueryComponent())
        if (!clientVersion.isNullOrBlank()) {
            append("&cver=").append(clientVersion.encodeURLQueryComponent())
        }
        append("&cpn=").append(cpn.encodeURLQueryComponent())
        append("&ver=2")
        if (cmtSec != null) append("&cmt=").append(formatStatsSeconds(cmtSec))
        if (rtSec != null) append("&rt=").append(formatStatsSeconds(rtSec))
    }
}

/**
 * Builds a `music.youtube.com/api/stats/watchtime` ping URL matching the web player's progress,
 * pause, seek, and track-end telemetry (`st`, `et`, `cmt`, `rt`, `state`, `final`).
 */
internal fun buildWatchtimePingUrl(
    baseUrl: String?,
    clientName: String,
    clientVersion: String,
    cpn: String,
    startSec: Double,
    endSec: Double,
    currentSec: Double,
    rtSec: Double,
    state: String,
    isFinal: Boolean = false,
    durationSec: Double? = null,
): String? {
    val raw = baseUrl?.takeIf { it.isNotBlank() } ?: return null
    val base = rewriteToMusicStatsHost(raw)
    val sep = if (base.contains('?')) '&' else '?'
    val safeStart = startSec.coerceAtLeast(0.0)
    val safeEnd = endSec.coerceAtLeast(safeStart)
    return buildString {
        append(base)
        append(sep)
        append("c=").append(clientName.encodeURLQueryComponent())
        append("&cver=").append(clientVersion.encodeURLQueryComponent())
        append("&cpn=").append(cpn.encodeURLQueryComponent())
        append("&ver=2")
        append("&cmt=").append(formatStatsSeconds(currentSec))
        append("&st=").append(formatStatsSeconds(safeStart))
        append("&et=").append(formatStatsSeconds(safeEnd))
        append("&rt=").append(formatStatsSeconds(rtSec))
        append("&state=").append(state.encodeURLQueryComponent())
        append("&muted=0&volume=100")
        if (durationSec != null && durationSec > 0.0 && !base.contains("len=")) {
            append("&len=").append(formatStatsSeconds(durationSec))
        }
        if (isFinal) append("&final=1")
    }
}

/** Tracks active playback telemetry state for one playing track to emit accurate watchtime spans. */
internal class YtmHistorySession(
    val trackId: String,
    val trackExtras: Map<String, String>,
    val durationSec: Double?,
    val startedAtWallMs: Long,
    initialMediaSec: Double,
) {
    var playbackPinged: Boolean = false
    var segmentStartSec: Double = initialMediaSec.coerceAtLeast(0.0)
    var lastMediaSec: Double = initialMediaSec.coerceAtLeast(0.0)
    var isPlaying: Boolean = true

    fun elapsedWallSec(nowMs: Long): Double =
        ((nowMs - startedAtWallMs).coerceAtLeast(0L)) / 1000.0
}

