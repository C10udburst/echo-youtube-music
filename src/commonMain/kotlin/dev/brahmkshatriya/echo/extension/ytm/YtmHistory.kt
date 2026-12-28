package dev.brahmkshatriya.echo.extension.ytm

import io.ktor.http.encodeURLQueryComponent

// Sending listening history back to Google: a GET on the player response's
// `playbackTracking.videostatsPlaybackUrl.baseUrl` with `c`/`cpn`/`ver=2` appended.
// Same mechanism as limusic (`register_playback`, crates/innertube/src/transport.rs) and
// SimpMusic (`sendBackToGoogle` + initPlayback, kotlinYtmusicScraper YouTube.kt). Neither
// client uses a `youtubei/v1/...` endpoint for this — the ping URL comes from the player
// response itself (typically https://s.youtube.com/api/stats/playback?...).

/** Track extras keys carrying the ping data captured at stream-resolution time. */
internal object YtmHistoryExtras {
    const val PLAYBACK_URL = "historyPlaybackUrl"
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
 * Build the playback ping URL: chain `c=<client>&cpn=<cpn>&ver=2` onto the baseUrl YouTube
 * issued (it already carries its own query params). Pure — unit-tested. Null when the base URL
 * is missing so callers can skip silently.
 */
internal fun buildPlaybackPingUrl(baseUrl: String?, clientName: String, cpn: String): String? {
    val base = baseUrl?.takeIf { it.isNotBlank() } ?: return null
    val sep = if (base.contains('?')) '&' else '?'
    return buildString {
        append(base)
        append(sep)
        append("c=").append(clientName.encodeURLQueryComponent())
        append("&cpn=").append(cpn.encodeURLQueryComponent())
        append("&ver=2")
    }
}
