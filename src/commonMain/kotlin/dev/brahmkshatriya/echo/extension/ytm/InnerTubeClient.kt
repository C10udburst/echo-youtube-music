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

internal data class YtmClientProfile(
    val id: String,
    val clientName: String,
    val clientVersion: String,
    val clientId: String,
    val userAgent: String,
    val osName: String? = null,
    val osVersion: String? = null,
    val deviceMake: String? = null,
    val deviceModel: String? = null,
    val androidSdkVersion: String? = null,
    val platform: String? = null,
    val includeUserAgentInContext: Boolean = false,
    val loginSupported: Boolean = false,
)

internal object YtmClients {
    const val ORIGIN = "https://music.youtube.com"
    const val REFERER = "https://music.youtube.com/"
    const val USER_AGENT_WEB =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

    // Matched to MetrolistGroup/innertubex
    val WEB_REMIX = YtmClientProfile(
        id = "web_remix",
        clientName = "WEB_REMIX",
        clientVersion = "1.20260707.12.00",
        clientId = "67",
        userAgent = USER_AGENT_WEB,
        loginSupported = true,
    )

    // Only the iOS Music client receives time-synced lyrics (timedLyricsModel)
    val IOS_MUSIC = YtmClientProfile(
        id = "ios_music",
        clientName = "IOS_MUSIC",
        clientVersion = "7.27.0",
        clientId = "26",
        userAgent = "com.google.ios.youtubemusic/7.27.0 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X;)",
        osName = "iPhone",
        osVersion = "18.1.0.22B83",
        deviceMake = "Apple",
        deviceModel = "iPhone16,2",
        platform = "MOBILE",
    )

    // YouTube iOS (iPhone). NOTE: the InnerTube clientName is "IOS" — the literal "IPHONE"
    // is rejected by InnerTube with HTTP 400 INVALID_ARGUMENT (verified live 2026-12), so this
    // profile carries clientName "IOS" under the id "iphone". It is the identity that serves HLS
    // (streamingData.hlsManifestUrl) to anonymous requests; its adaptiveFormats are SABR-only
    // (no plain url / signatureCipher), so the HLS manifest is its only playable output. Profile
    // matched to MetrolistGroup/innertubex YouTubeClient.IOS.
    val IPHONE = YtmClientProfile(
        id = "iphone",
        clientName = "IOS",
        clientVersion = "21.26.4",
        clientId = "5",
        userAgent = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        osName = "iPhone",
        osVersion = "18.3.2.22D82",
        deviceMake = "Apple",
        deviceModel = "iPhone16,2",
        includeUserAgentInContext = true,
    )

    val VISIONOS = YtmClientProfile(
        id = "visionos",
        clientName = "VISIONOS",
        clientVersion = "1.02",
        clientId = "101",
        userAgent =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        osName = "visionOS",
        osVersion = "26.5.23O471",
        deviceMake = "Apple",
        deviceModel = "RealityDevice17,1",
    )

    val ANDROID_VR_1_65_10 = YtmClientProfile(
        id = "android_vr_1_65_10",
        clientName = "ANDROID_VR",
        clientVersion = "1.65.10",
        clientId = "28",
        userAgent =
            "com.google.android.apps.youtube.vr.oculus/1.65.10 " +
                "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
        osName = "Android",
        osVersion = "12L",
        deviceMake = "Oculus",
        deviceModel = "Quest 3",
        androidSdkVersion = "32",
        includeUserAgentInContext = true,
    )

    val ANDROID_VR_1_61_48 = YtmClientProfile(
        id = "android_vr_1_61_48",
        clientName = "ANDROID_VR",
        clientVersion = "1.61.48",
        clientId = "28",
        userAgent =
            "com.google.android.apps.youtube.vr.oculus/1.61.48 " +
                "(Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1; Cronet/132.0.6808.3)",
        osName = "Android",
        osVersion = "12",
        deviceMake = "Oculus",
        deviceModel = "Quest 3",
        androidSdkVersion = "32",
        includeUserAgentInContext = true,
    )

    /** Every bundled profile, in the order settings are declared for them (B7). */
    val ALL: List<YtmClientProfile> = listOf(
        WEB_REMIX,
        IOS_MUSIC,
        VISIONOS,
        ANDROID_VR_1_65_10,
        ANDROID_VR_1_61_48,
        IPHONE,
    )

    // IPHONE (HLS) sits after the plain-URL clients and before WEB_REMIX (the ciphered last
    // resort): when every direct client refuses, an HLS manifest still plays where WEB_REMIX's
    // ciphered formats cannot be deciphered.
    val PLAYER_FALLBACKS: List<YtmClientProfile> = listOf(
        VISIONOS,
        ANDROID_VR_1_65_10,
        ANDROID_VR_1_61_48,
        IPHONE,
    )

    /** Full resolver order: the no-login clients first, WEB_REMIX as the last resort (B2). */
    val PLAYER_CLIENTS: List<YtmClientProfile> = PLAYER_FALLBACKS + WEB_REMIX
}

/** Per-client version/User-Agent overrides sourced from settings (B7). */
internal data class YtmClientOverride(
    val version: String? = null,
    val userAgent: String? = null,
)

/** Why a given client could not serve a track (B2/B3/B5 diagnostics). */
internal enum class YtmPlaybackIssue {
    LOGIN_REQUIRED,
    AGE_RESTRICTED,
    REGION_BLOCKED,
    BOT_CHECK,
    UNAVAILABLE,
    GENERIC,
}

/** Classifies an InnerTube `playabilityStatus` block (B3). */
internal data class YtmPlayability(
    val status: String?,
    val reason: String?,
    val issue: YtmPlaybackIssue?,
) {
    val isOk: Boolean get() = issue == null
    val detail: String get() = listOfNotNull(status, reason).joinToString(": ")
}

internal object YtmPlayabilityMapper {
    fun evaluate(root: JsonObject): YtmPlayability {
        val ps = root.obj("playabilityStatus")
        val status = ps?.str("status")
        val reason = ps?.str("reason")?.takeIf { it.isNotBlank() }
        if (status == null || status == "OK") return YtmPlayability(status, reason, null)
        // Reason keywords first: age gates and bot checks often arrive as LOGIN_REQUIRED or ERROR.
        val issue = classifyReason(reason) ?: when (status) {
            "LOGIN_REQUIRED" -> YtmPlaybackIssue.LOGIN_REQUIRED
            "AGE_VERIFIED", "AGE_CHECK_REQUIRED" -> YtmPlaybackIssue.AGE_RESTRICTED
            "UNPLAYABLE" -> YtmPlaybackIssue.UNAVAILABLE
            else -> YtmPlaybackIssue.GENERIC
        }
        return YtmPlayability(status, reason, issue)
    }

    private fun classifyReason(reason: String?): YtmPlaybackIssue? {
        if (reason.isNullOrBlank()) return null
        val r = reason.lowercase()
        return when {
            r.contains("bot") || r.contains("captcha") || r.contains("unusual") ||
                r.contains("automated") || r.contains("confirm you") ||
                r.contains("sign in to confirm") -> YtmPlaybackIssue.BOT_CHECK
            r.contains("age-restricted") || r.contains("age restricted") ||
                r.contains("age verify") || r.contains("age-verified") ||
                r.contains("age check") || r.contains("mature content") ||
                r.contains("inappropriate content") -> YtmPlaybackIssue.AGE_RESTRICTED
            r.contains("country") || r.contains("region") || r.contains("geo") ||
                r.contains("licensed") || r.contains("not available in your") ->
                YtmPlaybackIssue.REGION_BLOCKED
            r.contains("private") || r.contains("removed") || r.contains("deleted") ||
                r.contains("unavailable") || r.contains("broken") -> YtmPlaybackIssue.UNAVAILABLE
            else -> null
        }
    }

    /** The user-facing error for a refusal (B3): specific codes + reasons, not a bare no_stream. */
    fun toException(issue: YtmPlaybackIssue, status: String?, reason: String?): Exception {
        val why = listOfNotNull(status, reason).filter { it.isNotBlank() }.joinToString(": ")
        return when (issue) {
            YtmPlaybackIssue.LOGIN_REQUIRED -> EchoError.LoginRequired.asException(
                "Sign in to YouTube Music to play this track" +
                    (why.takeIf { it.isNotBlank() }?.let { " (YouTube returned $it)" } ?: ""),
            )
            YtmPlaybackIssue.AGE_RESTRICTED -> EchoError.Custom(
                "age_restricted",
                "Age-restricted and unavailable here" +
                    (why.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
            ).asException()
            YtmPlaybackIssue.REGION_BLOCKED -> EchoError.Custom(
                "region_blocked",
                "Not available in your region" +
                    (why.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
            ).asException()
            YtmPlaybackIssue.BOT_CHECK -> EchoError.Custom(
                "bot_check",
                "YouTube is asking for a bot check" +
                    (why.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "") +
                    ". Try again later or sign in.",
            ).asException()
            YtmPlaybackIssue.UNAVAILABLE -> EchoError.Custom(
                "unavailable",
                "Track unavailable" + (why.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
            ).asException()
            YtmPlaybackIssue.GENERIC -> EchoError.Custom(
                "playback_error",
                "Playback failed" + (why.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
            ).asException()
        }
    }
}

/** One client's answer during stream resolution (B2). */
internal data class YtmClientAttempt(
    val clientId: String,
    val clientName: String,
    val playability: YtmPlayability?,
    val httpStatus: Int?,
    val networkError: String?,
    val cipheredFormats: Int,
)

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

    /** Notified (in a suspend context) whenever visitorData is captured from a response (B8). */
    var visitorDataObserver: (suspend (String) -> Unit)? = null

    /** Settings-driven client overrides keyed by [YtmClientProfile.id] (B7). */
    var clientOverrides: Map<String, YtmClientOverride> = emptyMap()
        set(value) {
            field = value.toMap()
        }

    val isAuthenticated: Boolean
        get() = !cookie.isNullOrBlank() && !sapisid.isNullOrBlank()

    /** Applies [YtmClientOverride]s to a bundled profile (B7). */
    fun profileFor(base: YtmClientProfile): YtmClientProfile =
        base.withClientOverride(clientOverrides[base.id])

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
     * [continuation] rides the query as `ctoken=&continuation=&type=next` (B1); [anonymous] drops
     * all cookie/auth context so searches/suggestions never land in the account's YouTube history
     * (B6).
     */
    internal suspend fun postWithStatus(
        endpoint: String,
        body: JsonObject,
        profile: YtmClientProfile? = null,
        continuation: String? = null,
        anonymous: Boolean = false,
    ): Pair<Int, JsonObject> {
        val resolvedProfile = profileFor(profile ?: YtmClients.WEB_REMIX)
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
        // PLAN C3: an expired/revoked cookie shows up as 401/403; surface it as a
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

    internal suspend fun post(
        endpoint: String,
        body: JsonObject,
        profile: YtmClientProfile? = null,
        continuation: String? = null,
        anonymous: Boolean = false,
    ): JsonObject = postWithStatus(endpoint, body, profile, continuation, anonymous).second

    suspend fun browse(
        browseId: String? = null,
        params: String? = null,
        continuation: String? = null,
        profile: YtmClientProfile? = null,
    ): JsonObject {
        val body = buildJsonObject {
            put("context", buildContext(profileFor(profile ?: YtmClients.WEB_REMIX)))
            if (!browseId.isNullOrBlank()) put("browseId", browseId)
            if (!params.isNullOrBlank()) put("params", params)
            if (!continuation.isNullOrBlank()) put("continuation", continuation)
        }
        return post("browse", body, profile = profile, continuation = continuation)
    }

    suspend fun accountMenu(): JsonObject {
        val body = buildJsonObject {
            put("context", buildContext(profileFor(YtmClients.WEB_REMIX)))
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
            put("context", buildContext(profileFor(YtmClients.WEB_REMIX)))
            if (!query.isNullOrBlank()) put("query", query)
            if (!params.isNullOrBlank()) put("params", params)
            if (!continuation.isNullOrBlank()) put("continuation", continuation)
        }
        return post("search", body, continuation = continuation, anonymous = anonymous)
    }

    suspend fun searchSuggestions(input: String, anonymous: Boolean = false): JsonObject {
        val body = buildJsonObject {
            put("context", buildContext(profileFor(YtmClients.WEB_REMIX)))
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
            put("context", buildContext(profileFor(YtmClients.WEB_REMIX)))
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
            put("context", buildContext(profileFor(profile)))
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        return postWithStatus("player", body, profile = profile)
    }

    /**
     * Resolves playable formats across every InnerTube client in [YtmClients.PLAYER_CLIENTS]
     * (B2). A client "refuses" when it answers with a non-OK playabilityStatus or an HTTP 4xx —
     * a network failure says nothing about the client and never stops the fallback chain.
     * Throws a mapped [dev.brahmkshatriya.echo.models.EchoError]-based exception (B3/B5) when
     * every client fails.
     */
    suspend fun resolveMediaFormats(videoId: String): YtmResolvedMedia {
        val attempts = mutableListOf<YtmClientAttempt>()
        val nowMs = nowEpochMs()
        for (base in YtmClients.PLAYER_CLIENTS) {
            val profile = profileFor(base)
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
            val audio = YtmParsers.extractAudioFormats(root, profile.userAgent)
            val video = YtmParsers.extractVideoFormats(root, profile.userAgent)
            // HLS is the playable output of SABR-only clients (IPHONE) and a complement for
            // clients that also serve plain URLs (VISIONOS answers with both).
            val hls = YtmParsers.extractHlsFormats(root, profile.userAgent)
            val ciphered = YtmParsers.countCipheredFormats(root)
            if (audio.isEmpty() && video.isEmpty() && hls.isEmpty()) {
                attempts += YtmClientAttempt(
                    profile.id, profile.clientName, null, status, null, cipheredFormats = ciphered,
                )
                continue
            }
            val expiresAtMs = YtmParsers.parseStreamExpiryMs(root)?.let { nowMs + it }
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
        val rendition = YtmParsers.extractHlsAudioRendition(text, userAgent) ?: return hls
        return listOf(rendition)
    }

    /**
     * Send listening history back to Google: GET the player response's
     * `playbackTracking.videostatsPlaybackUrl.baseUrl` (ping data must come from the track's
     * extras, captured from the same client that issued it — limusic `register_playback`).
     * No-op when signed out or the ping data is missing; returns true on a 2xx answer.
     */
    internal suspend fun sendListeningHistoryPing(trackExtras: Map<String, String>): Boolean {
        val baseUrl = trackExtras[YtmHistoryExtras.PLAYBACK_URL]
        val cpn = trackExtras[YtmHistoryExtras.CPN]
        if (baseUrl.isNullOrBlank() || cpn.isNullOrBlank()) return false
        if (!isAuthenticated) return false
        val clientName = trackExtras[YtmHistoryExtras.CLIENT]
            ?.takeIf { it.isNotBlank() } ?: YtmClients.WEB_REMIX.clientName
        val profile = profileFor(
            YtmClients.ALL.firstOrNull { it.clientName == clientName } ?: YtmClients.WEB_REMIX,
        )
        val userAgent = trackExtras[YtmHistoryExtras.USER_AGENT]
            ?.takeIf { it.isNotBlank() } ?: profile.userAgent
        val url = buildPlaybackPingUrl(baseUrl, clientName, cpn) ?: return false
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

    /** Re-resolves a streamable's URL after expiry (B4); returns the fresh url + matching UA. */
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
            val hls = resolved.hlsFormats.firstOrNull { YtmParsers.hlsStreamableId(it) == streamableId }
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

    private fun mapResolveFailure(videoId: String, attempts: List<YtmClientAttempt>): Exception {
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
            // B5: formats existed but every one needs signature deciphering — say so explicitly.
            return EchoError.Custom(
                "ciphered_stream",
                "YouTube returned $cipheredTotal format(s) for $videoId but all of them are " +
                    "ciphered (signatureCipher); this extension cannot decipher them. Try again " +
                    "later — other clients sometimes serve plain URLs.",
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
}

/** Settings-driven version/User-Agent substitution for a bundled client profile (B7). */
internal fun YtmClientProfile.withClientOverride(override: YtmClientOverride?): YtmClientProfile {
    if (override == null) return this
    return copy(
        clientVersion = override.version?.takeIf { it.isNotBlank() } ?: clientVersion,
        userAgent = override.userAgent?.takeIf { it.isNotBlank() } ?: userAgent,
    )
}

@OptIn(ExperimentalTime::class)
internal fun nowEpochMs(): Long = Clock.System.now().toEpochMilliseconds()

internal data class YtmStreamUrl(val url: String, val userAgent: String)

internal data class YtmAudioFormat(
    val itag: Int,
    val url: String,
    val mimeType: String,
    val bitrate: Int,
    val sampleRate: Int?,
    val contentLength: Long?,
    val userAgent: String,
    // PLAN C6: raw mimeType keeps the codecs= parameter for accurate labelling.
    val rawMimeType: String = mimeType,
)

internal data class YtmVideoFormat(
    val itag: Int,
    val url: String,
    val mimeType: String,
    val bitrate: Int,
    val width: Int,
    val height: Int,
    val qualityLabel: String?,
    val isMuxed: Boolean,
    val userAgent: String,
    val rawMimeType: String = mimeType,
)

/**
 * An HLS (.m3u8) stream from a player response. SABR-only clients (IPHONE) expose just the
 * master manifest; [YtmParsers.extractHlsAudioRendition] narrows that to an audio-only media
 * playlist when one is available. [mimeType] is the manifest type the Echo host maps to
 * [dev.brahmkshatriya.echo.models.StreamMedia.Http.Format.Hls] playback.
 */
internal data class YtmHlsFormat(
    val url: String,
    val mimeType: String,
    val userAgent: String,
    val itag: Int? = null,
    val isAudioOnly: Boolean = false,
    val bitrate: Int = 0,
)

internal data class YtmResolvedMedia(
    val playerRoot: JsonObject,
    val audioFormats: List<YtmAudioFormat>,
    val videoFormats: List<YtmVideoFormat>,
    /** HLS (.m3u8) manifests from this resolve — the iOS client's output and a complement elsewhere. */
    val hlsFormats: List<YtmHlsFormat> = emptyList(),
    val clientName: String = "UNKNOWN",
    val resolvedAtMs: Long = 0L,
    /** Wall-clock ms when the stream URLs in [playerRoot] expire, when YouTube said (B4). */
    val expiresAtMs: Long? = null,
    /** Formats present but carrying signatureCipher/cipher instead of a plain url (B5). */
    val cipheredFormatCount: Int = 0,
)

// Safe JsonElement navigation helpers
internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.int(key: String): Int? = str(key)?.toIntOrNull()
internal fun JsonObject.lng(key: String): Long? = str(key)?.toLongOrNull()
internal fun JsonElement.asObj(): JsonObject? = this as? JsonObject
internal fun JsonElement.asArr(): JsonArray? = this as? JsonArray