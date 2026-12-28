package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.asException
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

internal class InnerTubeClient(
    private val http: HttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }
    var visitorData: String? = null
    var cookie: String? = null
        set(value) {
            field = value?.trim()?.takeIf { it.isNotBlank() }
            sapisid = resolveSapisid(field)
        }
    private var sapisid: String? = null
    var authUser: String = "0"
    var gl: String = "US"
    var hl: String = "en"

    // Profile that produced the last successful resolveMediaFormats result (used to
    // rebuild cached resolutions with the right stream User-Agent).
    var lastPlayerProfile: YtmClientProfile? = null
        private set

    /** Notified (in a suspend context) whenever visitorData is captured from a response. */
    var visitorDataObserver: (suspend (String) -> Unit)? = null

    val isAuthenticated: Boolean
        get() = !cookie.isNullOrBlank() && !sapisid.isNullOrBlank()

    private fun resolveSapisid(rawCookie: String?): String? {
        if (rawCookie.isNullOrBlank()) return null
        val map = linkedMapOf<String, String>()
        for (part in rawCookie.split(";")) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val k = part.substring(0, idx).trim()
            val v = part.substring(idx + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
        }
        return map["SAPISID"]?.takeIf { it.isNotBlank() }
            ?: map["__Secure-3PAPISID"]?.takeIf { it.isNotBlank() }
            ?: map["__Secure-1PAPISID"]?.takeIf { it.isNotBlank() }
    }

    @OptIn(ExperimentalTime::class)
    private fun sapisidAuthHeader(origin: String): String? {
        val sap = sapisid ?: return null
        val ts = Clock.System.now().epochSeconds
        val hash = Sha1.hex("$ts $sap $origin")
        return "SAPISIDHASH ${ts}_$hash"
    }

    internal fun buildContext(profile: YtmClientProfile): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", profile.clientName)
            put("clientVersion", profile.clientVersion)
            put("gl", gl)
            put("hl", hl)
            if (profile.includeUserAgentInContext) put("userAgent", profile.userAgent)
            profile.osName?.let { put("osName", it) }
            profile.osVersion?.let { put("osVersion", it) }
            profile.deviceMake?.let { put("deviceMake", it) }
            profile.deviceModel?.let { put("deviceModel", it) }
            profile.androidSdkVersion?.let { put("androidSdkVersion", it) }
            profile.platform?.let { put("platform", it) }
            visitorData?.takeIf { it.isNotBlank() }?.let { put("visitorData", it) }
        }
    }

    /**
     * POST an InnerTube endpoint, returning (httpStatus, parsedRoot).
     *
     * [continuation] rides the query as `ctoken=&continuation=&type=next`; [anonymous] drops
     * all cookie/auth context so searches/suggestions never land in the account's YouTube history
     */
    internal suspend fun postWithStatus(
        endpoint: String,
        body: JsonObject,
        profile: YtmClientProfile? = null,
        continuation: String? = null,
        anonymous: Boolean = false,
    ): Pair<Int, JsonObject> {
        val resolvedProfile = profile ?: YtmClients.WEB_REMIX
        val url = buildString {
            append("https://music.youtube.com/youtubei/v1/")
            append(endpoint)
            append("?prettyPrint=false")
            if (!continuation.isNullOrBlank()) {
                append(YtmContinuation.continuationQuery(continuation))
            }
        }
        val response = http.post(url) {
            contentType(ContentType.Application.Json)
            header("User-Agent", resolvedProfile.userAgent)
            header("Origin", YtmClients.ORIGIN)
            header("Referer", YtmClients.REFERER)
            header("X-YouTube-Client-Name", resolvedProfile.clientId)
            header("X-YouTube-Client-Version", resolvedProfile.clientVersion)
            if (resolvedProfile.loginSupported && !anonymous && !cookie.isNullOrBlank()) {
                header("Cookie", cookie!!)
                header("X-Origin", YtmClients.ORIGIN)
                header("X-Goog-AuthUser", authUser)
                sapisidAuthHeader(YtmClients.ORIGIN)?.let {
                    header("Authorization", it)
                }
            }
            visitorData?.takeIf { it.isNotBlank() }?.let {
                header("X-Goog-Visitor-Id", it)
            }
            setBody(json.encodeToString(JsonObject.serializer(), body))
        }
        // An expired/revoked cookie shows up as 401/403; surface it as a
        // re-auth prompt instead of an opaque network failure.
        val statusCode = response.status.value
        if (isAuthenticated && (statusCode == 401 || statusCode == 403)) {
            throw EchoError.LoginRequired.asException(
                "YouTube Music rejected the session (HTTP $statusCode); please sign in again",
            )
        }
        val responseText = response.bodyAsText()
        val root = json.parseToJsonElement(responseText).jsonObject
        if (isAuthenticated) {
            val playabilityStatus = root.obj("playabilityStatus")?.str("status")
            if (playabilityStatus == "LOGIN_REQUIRED" || playabilityStatus == "SIGN_IN_REQUIRED") {
                throw EchoError.LoginRequired.asException(
                    "YouTube Music requires a valid sign-in for this request; please sign in again",
                )
            }
        }
        if (visitorData.isNullOrBlank()) {
            root.obj("responseContext")?.str("visitorData")?.takeIf { it.isNotBlank() }?.let {
                visitorData = it
                visitorDataObserver?.invoke(it)
            }
        }
        return response.status.value to root
    }

    /**
     * [postWithStatus] for data endpoints, turning a non-2xx into an error. The player endpoint
     * keeps the raw status because its fallback chain reads it to tell a client refusal apart
     * from a network failure; every other endpoint would otherwise hand its error envelope to a
     * parser that reports "no rows" and the screen silently renders empty.
     */
    internal suspend fun post(
        endpoint: String,
        body: JsonObject,
        profile: YtmClientProfile? = null,
        continuation: String? = null,
        anonymous: Boolean = false,
    ): JsonObject {
        val (status, root) = postWithStatus(endpoint, body, profile, continuation, anonymous)
        if (status !in 200..299) throw httpFailure(status, root, endpoint)
        return root
    }

    /** Maps an InnerTube HTTP failure to a user-facing error, keeping YouTube's own message. */
    private fun httpFailure(status: Int, root: JsonObject, endpoint: String): Exception {
        val detail = root.obj("error")?.str("message")
            ?: root.obj("error")?.str("status")
        val suffix = detail?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
        return when (status) {
            401, 403 -> if (isAuthenticated) {
                EchoError.LoginRequired.asException(
                    "YouTube Music rejected the session (HTTP $status$suffix); please sign in again",
                )
            } else {
                EchoError.Network(message = "YouTube Music refused a $endpoint request (HTTP $status$suffix)").asException()
            }
            429 -> EchoError.RateLimited().asException(
                "YouTube is rate-limiting $endpoint requests; try again shortly",
            )
            else -> EchoError.Network(
                message = "YouTube Music answered HTTP $status for $endpoint$suffix",
            ).asException()
        }
    }

    suspend fun browse(
        browseId: String? = null,
        params: String? = null,
        continuation: String? = null,
        profile: YtmClientProfile? = null,
    ): JsonObject {
        val body = buildJsonObject {
            put("context", buildContext(profile ?: YtmClients.WEB_REMIX))
            if (!browseId.isNullOrBlank()) put("browseId", browseId)
            if (!params.isNullOrBlank()) put("params", params)
            if (!continuation.isNullOrBlank()) put("continuation", continuation)
        }
        return post("browse", body, profile = profile, continuation = continuation)
    }

    suspend fun accountMenu(): JsonObject {
        val body = buildJsonObject {
            put("context", buildContext(YtmClients.WEB_REMIX))
            put("deviceTheme", "DEVICE_THEME_SELECTED")
            put("userInterfaceTheme", "USER_INTERFACE_THEME_DARK")
        }
        return post("account/account_menu", body)
    }

    suspend fun search(
        query: String? = null,
        params: String? = null,
        continuation: String? = null,
        anonymous: Boolean = false,
    ): JsonObject {
        val body = buildJsonObject {
            put("context", buildContext(YtmClients.WEB_REMIX))
            if (!query.isNullOrBlank()) put("query", query)
            if (!params.isNullOrBlank()) put("params", params)
            if (!continuation.isNullOrBlank()) put("continuation", continuation)
        }
        return post("search", body, continuation = continuation, anonymous = anonymous)
    }

    suspend fun searchSuggestions(input: String, anonymous: Boolean = false): JsonObject {
        val body = buildJsonObject {
            put("context", buildContext(YtmClients.WEB_REMIX))
            put("input", input)
        }
        return post("music/get_search_suggestions", body, anonymous = anonymous)
    }

    suspend fun next(
        videoId: String? = null,
        playlistId: String? = null,
        params: String? = null,
        continuation: String? = null,
    ): JsonObject {
        val body = buildJsonObject {
            put("context", buildContext(YtmClients.WEB_REMIX))
            if (!videoId.isNullOrBlank()) put("videoId", videoId)
            if (!playlistId.isNullOrBlank()) put("playlistId", playlistId)
            if (!params.isNullOrBlank()) put("params", params)
            if (!continuation.isNullOrBlank()) put("continuation", continuation)
            put("isAudioOnly", true)
        }
        return post("next", body, continuation = continuation)
    }

    suspend fun player(
        videoId: String,
        profile: YtmClientProfile,
    ): Pair<Int, JsonObject> {
        val body = buildJsonObject {
            put("context", buildContext(profile))
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        return postWithStatus("player", body, profile = profile)
    }

    /**
     * Resolves playable formats across every InnerTube client in [YtmClients.PLAYER_CLIENTS]
     * A client "refuses" when it answers with a non-OK playabilityStatus or an HTTP 4xx —
     * a network failure says nothing about the client and never stops the fallback chain.
     * Throws a mapped [dev.brahmkshatriya.echo.models.EchoError]-based exception when
     * every client fails.
     */
    suspend fun resolveMediaFormats(videoId: String): YtmResolvedMedia {
        val attempts = mutableListOf<YtmClientAttempt>()
        val nowMs = nowEpochMs()
        for (base in YtmClients.PLAYER_CLIENTS) {
            val profile = base
            val status: Int
            val root: JsonObject
            try {
                val (s, r) = player(videoId, profile)
                status = s
                root = r
            } catch (e: Exception) {
                attempts += YtmClientAttempt(
                    profile.id, profile.clientName, null, null,
                    networkError = e.message ?: e::class.simpleName, cipheredFormats = 0,
                )
                continue
            }
            if (status == 429) {
                throw EchoError.RateLimited().asException(
                    "YouTube is rate-limiting playback requests; try again shortly",
                )
            }
            if (status !in 200..299) {
                // player_refused semantics: a 4xx answer is the client refusing (limusic #960).
                attempts += YtmClientAttempt(
                    profile.id, profile.clientName, null, status, null, cipheredFormats = 0,
                )
                continue
            }
            val playability = YtmPlayabilityMapper.evaluate(root)
            if (!playability.isOk) {
                attempts += YtmClientAttempt(
                    profile.id, profile.clientName, playability, status, null, cipheredFormats = 0,
                )
                continue
            }
            val audio = extractAudioFormats(root, profile.userAgent)
            val video = extractVideoFormats(root, profile.userAgent)
            // HLS is a complement for clients that serve it (VISIONOS answers with both plain
            // URLs and hlsManifestUrl); as of 2026-12 the IOS client is SABR-only and exposes
            // neither, so this is the only source of HLS manifests.
            val hls = extractHlsFormats(root, profile.userAgent)
            val ciphered = countCipheredFormats(root)
            if (audio.isEmpty() && video.isEmpty() && hls.isEmpty()) {
                attempts += YtmClientAttempt(
                    profile.id, profile.clientName, null, status, null,
                    cipheredFormats = ciphered, sabrOnlyFormats = countSabrOnlyFormats(root),
                )
                continue
            }
            val expiresAtMs = parseStreamExpiryMs(root)?.let { nowMs + it }
            lastPlayerProfile = profile
            return YtmResolvedMedia(
                playerRoot = root,
                audioFormats = audio,
                videoFormats = video,
                hlsFormats = upgradeHlsToAudioRendition(hls, profile.userAgent),
                clientName = profile.clientName,
                resolvedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                cipheredFormatCount = ciphered,
            )
        }
        throw mapResolveFailure(videoId, attempts)
    }

    /**
     * Caption tracks from the player response (lyrics fallback for video uploads). Walks the
     * player fallback chain until a client answers OK — the first OK answer is authoritative
     * even when it carries no captions. Null when every client failed at the network level.
     */
    suspend fun captionTracks(videoId: String): List<YtmCaptionTrack>? {
        for (base in YtmClients.PLAYER_CLIENTS) {
            val (status, root) = runCatching { player(videoId, base) }.getOrNull() ?: continue
            if (status !in 200..299) continue
            return parseCaptionTracks(
                root.obj("captions")?.obj("playerCaptionsTracklistRenderer")?.get("captionTracks"),
            )
        }
        return null
    }

    /** GET one timedtext caption body as json3 (word-level timing for ASR); null on failure. */
    internal suspend fun fetchCaptionBody(baseUrl: String): JsonObject? = runCatching {
        http.get("$baseUrl&fmt=json3") {
            header("User-Agent", YtmClients.WEB_REMIX.userAgent)
            header("Origin", YtmClients.ORIGIN)
            header("Referer", YtmClients.REFERER)
        }.bodyAsText()
    }.map { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }.getOrNull()

    /** Best-effort plain GET (reads an HLS master manifest); null on any failure. */
    private suspend fun fetchText(url: String, userAgent: String): String? = runCatching {
        http.get(url) {
            header("User-Agent", userAgent)
            header("Origin", YtmClients.ORIGIN)
            header("Referer", YtmClients.REFERER)
        }.bodyAsText()
    }.getOrNull()

    /**
     * Prefers an audio-only HLS rendition over the muxed master ("audio-only HLS when
     * available"): the rendition URLs live only inside the master manifest, so this fetches it
     * (best-effort, one round trip per resolve, cached with the player envelope). Any failure —
     * network, parse, or a master with no audio group — keeps the muxed master, so playback is
     * never worse than handing over the master directly.
     */
    private suspend fun upgradeHlsToAudioRendition(
        hls: List<YtmHlsFormat>,
        userAgent: String,
    ): List<YtmHlsFormat> {
        if (hls.isEmpty()) return hls
        val master = hls.first().url
        val text = fetchText(master, userAgent) ?: return hls
        val rendition = extractHlsAudioRendition(text, userAgent) ?: return hls
        return listOf(rendition)
    }

    /**
     * Send listening history back to Google: GET the player response's
     * `playbackTracking.videostatsPlaybackUrl.baseUrl` (ping data must come from the track's
     * extras, captured from the same client that issued it — limusic `register_playback`).
     * Returns null when there is nothing to ping (signed out, or the track carries no ping
     * data), true on a 2xx answer, and false when YouTube rejected the ping — the caller logs
     * that last case loudly, so "did not try" must never be confused with "was refused".
     */
    internal suspend fun sendListeningHistoryPing(trackExtras: Map<String, String>): Boolean? {
        val baseUrl = trackExtras[YtmHistoryExtras.PLAYBACK_URL]
        val cpn = trackExtras[YtmHistoryExtras.CPN]
        if (baseUrl.isNullOrBlank() || cpn.isNullOrBlank()) return null
        if (!isAuthenticated) return null
        val clientName = trackExtras[YtmHistoryExtras.CLIENT]
            ?.takeIf { it.isNotBlank() } ?: YtmClients.WEB_REMIX.clientName
        val profile =
            YtmClients.ALL.firstOrNull { it.clientName == clientName } ?: YtmClients.WEB_REMIX
        val userAgent = trackExtras[YtmHistoryExtras.USER_AGENT]
            ?.takeIf { it.isNotBlank() } ?: profile.userAgent
        val url = buildPlaybackPingUrl(baseUrl, clientName, cpn) ?: return null
        val response = http.get(url) {
            header("User-Agent", userAgent)
            header("Origin", YtmClients.ORIGIN)
            header("Referer", YtmClients.REFERER)
            if (!cookie.isNullOrBlank()) {
                header("Cookie", cookie!!)
                header("X-Goog-AuthUser", authUser)
                sapisidAuthHeader(YtmClients.ORIGIN)?.let { header("Authorization", it) }
            }
        }
        return response.status.value in 200..299
    }

    /** Re-resolves a streamable's URL after expiry; returns the fresh url + matching UA. */
    suspend fun resolveStreamableUrl(videoId: String, streamableId: String): YtmStreamUrl {
        val resolved = resolveMediaFormats(videoId)
        if (streamableId.startsWith("v_itag_")) {
            val itag = streamableId.removePrefix("v_itag_").toIntOrNull()
            val fmt = resolved.videoFormats.firstOrNull { it.itag == itag }
                ?: resolved.videoFormats.firstOrNull()
                ?: throw EchoError.Custom("no_stream", "Video unavailable for $videoId").asException()
            return YtmStreamUrl(fmt.url, fmt.userAgent)
        }
        if (streamableId.startsWith("hls_")) {
            val hls = resolved.hlsFormats.firstOrNull { hlsStreamableId(it) == streamableId }
                ?: resolved.hlsFormats.firstOrNull()
                ?: throw EchoError.Custom("no_stream", "HLS stream unavailable for $videoId").asException()
            return YtmStreamUrl(hls.url, hls.userAgent)
        }
        val itag = streamableId.removePrefix("itag_").toIntOrNull()
        val fmt = resolved.audioFormats.firstOrNull { it.itag == itag }
            ?: resolved.audioFormats.firstOrNull()
            ?: throw EchoError.Custom("no_stream", "Stream unavailable for $videoId").asException()
        return YtmStreamUrl(fmt.url, fmt.userAgent)
    }

}

/**
 * Maps the per-client attempts of a failed [InnerTubeClient.resolveMediaFormats] run onto a
 * user-facing error. Top-level (not a member) so it is unit-testable offline.
 */
internal fun mapResolveFailure(videoId: String, attempts: List<YtmClientAttempt>): Exception {
    val refused = attempts.filter { it.playability != null && !it.playability.isOk }
    // Prefer the most actionable diagnosis across clients.
    val order = listOf(
        YtmPlaybackIssue.LOGIN_REQUIRED,
        YtmPlaybackIssue.BOT_CHECK,
        YtmPlaybackIssue.AGE_RESTRICTED,
        YtmPlaybackIssue.REGION_BLOCKED,
        YtmPlaybackIssue.UNAVAILABLE,
        YtmPlaybackIssue.GENERIC,
    )
    for (issue in order) {
        val attempt = refused.firstOrNull { it.playability?.issue == issue } ?: continue
        val play = attempt.playability!!
        return YtmPlayabilityMapper.toException(issue, play.status, play.reason)
    }
    val cipheredTotal = attempts.sumOf { it.cipheredFormats }
    if (cipheredTotal > 0) {
        // Formats existed but every one needs signature deciphering — say so explicitly.
        return EchoError.Custom(
            "ciphered_stream",
            "YouTube returned $cipheredTotal format(s) for $videoId but all of them are " +
                "ciphered (signatureCipher); this extension cannot decipher them. Try again " +
                "later — other clients sometimes serve plain URLs.",
        ).asException()
    }
    val sabrTotal = attempts.sumOf { it.sabrOnlyFormats }
    if (sabrTotal > 0) {
        // A client answered OK but served only SABR streams (no url, no cipher — the
        // IOS client's shape since 2026-12). Nothing here can open those; say so plainly
        // instead of the opaque "no usable formats". Same precedence the ciphered branch
        // set: the playable-format diagnosis beats HTTP-refusal details.
        return EchoError.Custom(
            "sabr_only",
            "YouTube served only SABR streams for $videoId ($sabrTotal format(s) without a " +
                "playable URL); this extension cannot open SABR streams. Try again later or " +
                "pick another track.",
        ).asException()
    }
    val httpRefusals = attempts.filter { it.httpStatus != null }
    if (attempts.isNotEmpty() && refused.isEmpty() && httpRefusals.isEmpty()) {
        return EchoError.Network(
            message = "Could not reach YouTube to resolve streams for $videoId",
        ).asException()
    }
    val details = attempts.joinToString("; ") { attempt ->
        val play = attempt.playability
        when {
            play != null -> "${attempt.clientName}: ${play.detail}"
            attempt.httpStatus != null -> "${attempt.clientName}: HTTP ${attempt.httpStatus}"
            else -> "${attempt.clientName}: ${attempt.networkError ?: "no usable formats"}"
        }
    }
    return EchoError.Custom(
        "playback_refused",
        "Every InnerTube client refused playback of $videoId — $details",
    ).asException()
}
