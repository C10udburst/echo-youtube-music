package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoWebView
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

internal data class YtmWebConfig(
    val clientVersion: String? = null,
    val visitorData: String? = null,
    val delegatedSessionId: String? = null,
    val sessionIndex: String? = null,
    val jsUrl: String? = null,
    val loggedIn: Boolean? = null,
    val isSubscriber: Boolean? = null,
)

private val ytcfgClientVersionRegex = Regex(""""INNERTUBE_CLIENT_VERSION"\s*:\s*"([^"]+)"""")
private val ytcfgVisitorDataRegex = Regex(""""VISITOR_DATA"\s*:\s*"([^"]+)"""")
private val ytcfgDelegatedSessionRegex = Regex(""""DELEGATED_SESSION_ID"\s*:\s*"([^"]+)"""")
private val ytcfgSessionIndexRegex = Regex(""""SESSION_INDEX"\s*:\s*(?:"([^"]+)"|(\d+))""")
private val ytcfgJsUrlRegex = Regex(""""jsUrl"\s*:\s*"([^"]+base\.js)"""")
private val ytcfgFallbackJsUrlRegex = Regex("""(/s/player/[^"'\s]+base\.js)""")
private val ytcfgLoggedInRegex = Regex(""""LOGGED_IN"\s*:\s*(true|false)""")
private val ytcfgIsSubscriberRegex = Regex(""""IS_SUBSCRIBER"\s*:\s*(true|false)""")
private val unicodeEscapeRegex = Regex("""\\u([0-9a-fA-F]{4})""")

internal fun unescapeYtcfgString(raw: String): String {
    val withUnicode = unicodeEscapeRegex.replace(raw) { match ->
        match.groupValues[1].toInt(16).toChar().toString()
    }
    return withUnicode.replace("\\/", "/").replace("\\\\", "\\")
}

private fun findYtcfgMatch(html: String, anchor: String, regex: Regex): MatchResult? {
    var from = 0
    while (from < html.length) {
        val idx = html.indexOf(anchor, from)
        if (idx < 0) return null
        val sliceEnd = minOf(html.length, idx + 512)
        val match = regex.find(html.substring(idx, sliceEnd))
        if (match != null) return match
        from = idx + anchor.length
    }
    return null
}

internal fun parseWebConfig(html: String): YtmWebConfig {
    val version = findYtcfgMatch(html, "\"INNERTUBE_CLIENT_VERSION\"", ytcfgClientVersionRegex)
        ?.groupValues?.get(1)
        ?.let(::unescapeYtcfgString)
        ?.trim()
        ?.takeIf { it.isNotBlank() && it[0].isDigit() }
    val visitor = findYtcfgMatch(html, "\"VISITOR_DATA\"", ytcfgVisitorDataRegex)
        ?.groupValues?.get(1)
        ?.let(::unescapeYtcfgString)
        ?.trim()
        ?.takeIf { it.isNotBlank() }
    val delegated = findYtcfgMatch(html, "\"DELEGATED_SESSION_ID\"", ytcfgDelegatedSessionRegex)
        ?.groupValues?.get(1)
        ?.let(::unescapeYtcfgString)
        ?.trim()
        ?.takeIf { it.isNotBlank() }
    val sessionIndexMatch = findYtcfgMatch(html, "\"SESSION_INDEX\"", ytcfgSessionIndexRegex)
    val sessionIndex = sessionIndexMatch?.let { m ->
        m.groupValues[1].ifBlank { m.groupValues[2] }.trim().takeIf { it.isNotBlank() }
    }
    val rawJsUrl = (
        findYtcfgMatch(html, "\"jsUrl\"", ytcfgJsUrlRegex)
            ?: findYtcfgMatch(html, "/s/player/", ytcfgFallbackJsUrlRegex)
        )
        ?.groupValues?.get(1)
        ?.let(::unescapeYtcfgString)
        ?.trim()
        ?.takeIf { it.isNotBlank() }
    val normalizedJsUrl = when {
        rawJsUrl == null -> null
        rawJsUrl.startsWith("http://") || rawJsUrl.startsWith("https://") -> rawJsUrl
        rawJsUrl.startsWith("//") -> "https:$rawJsUrl"
        rawJsUrl.startsWith("/") -> "${YtmClients.ORIGIN}$rawJsUrl"
        else -> "${YtmClients.ORIGIN}/$rawJsUrl"
    }
    val loggedIn = findYtcfgMatch(html, "\"LOGGED_IN\"", ytcfgLoggedInRegex)
        ?.groupValues?.get(1)?.toBooleanStrictOrNull()
    val isSubscriber = findYtcfgMatch(html, "\"IS_SUBSCRIBER\"", ytcfgIsSubscriberRegex)
        ?.groupValues?.get(1)?.toBooleanStrictOrNull()
    return YtmWebConfig(
        clientVersion = version,
        visitorData = visitor,
        delegatedSessionId = delegated,
        sessionIndex = sessionIndex,
        jsUrl = normalizedJsUrl,
        loggedIn = loggedIn,
        isSubscriber = isSubscriber,
    )
}

internal fun parseCookieMap(rawCookie: String?): Map<String, String> {
    if (rawCookie.isNullOrBlank()) return emptyMap()
    val map = linkedMapOf<String, String>()
    for (part in rawCookie.split(";")) {
        val idx = part.indexOf('=')
        if (idx <= 0) continue
        val k = part.substring(0, idx).trim()
        val v = part.substring(idx + 1).trim()
        if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
    }
    return map
}

internal fun buildSapisidAuthHeader(
    cookies: Map<String, String>,
    origin: String,
    epochSeconds: Long,
): String? {
    val sap = cookies["SAPISID"]?.takeIf { it.isNotBlank() }
    val sap1p = cookies["__Secure-1PAPISID"]?.takeIf { it.isNotBlank() }
    val sap3p = cookies["__Secure-3PAPISID"]?.takeIf { it.isNotBlank() }
    val primary = sap ?: sap3p ?: sap1p ?: return null
    val parts = mutableListOf<String>()
    parts += "SAPISIDHASH ${epochSeconds}_${Sha1.hex("$epochSeconds $primary $origin")}"
    if (sap1p != null) {
        parts += "SAPISID1PHASH ${epochSeconds}_${Sha1.hex("$epochSeconds $sap1p $origin")}"
    }
    if (sap3p != null) {
        parts += "SAPISID3PHASH ${epochSeconds}_${Sha1.hex("$epochSeconds $sap3p $origin")}"
    }
    return parts.joinToString(" ")
}

internal class InnerTubeClient(
    private val http: HttpClient,
    webView: EchoWebView? = null,
    private val logger: EchoLogger? = null,
    private val cache: YtmResponseCache? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val jsSolver = YtmJsSolver(webView, logger)
    private var inFlightBootstrap: CompletableDeferred<YtmWebConfig?>? = null
    private var inFlightCipher: CompletableDeferred<YtmPlayerCipher?>? = null
    private val inFlightPlayer = mutableMapOf<String, CompletableDeferred<YtmResolvedMedia>>()
    private val inFlightWatchNext = mutableMapOf<String, CompletableDeferred<JsonObject>>()
    var visitorData: String? = null
    var cookie: String? = null
        set(value) {
            val normalized = value?.trim()?.takeIf { it.isNotBlank() }
            if (normalized == field) return
            field = normalized
            cookieMap = parseCookieMap(field)
            delegatedSessionId = null
            authUser = "0"
            webConfigBootstrapped = false
            isPremium = null
        }
    private var cookieMap: Map<String, String> = emptyMap()
    var authUser: String = "0"
    var delegatedSessionId: String? = null
    var webClientVersion: String = YtmClients.WEB_REMIX.clientVersion
    var gl: String? = null
    var hl: String = "en"
    var isPremium: Boolean? = null
        private set
    private var webConfigBootstrapped: Boolean = false
    private var webJsUrl: String? = null
    private var webSignatureTimestamp: Int? = null
    private var cachedCipher: YtmPlayerCipher? = null
    private var forceProbeNext: Boolean = false

    /** Restores the last cached `music.youtube.com` clientVersion + `base.js` URL on startup. */
    internal suspend fun restoreCachedWebConfig() {
        val raw = cache?.get(CACHE_KEY_WEB_CFG, TTL_WEB_CFG_MS) ?: return
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        obj.str("clientVersion")?.takeIf { it.isNotBlank() }?.let { webClientVersion = it }
        obj.str("jsUrl")?.takeIf { it.isNotBlank() }?.let { webJsUrl = it }
        if (webJsUrl != null && !visitorData.isNullOrBlank()) {
            webConfigBootstrapped = true
        }
    }

    internal suspend fun coalescePlayer(
        key: String,
        fetch: suspend () -> YtmResolvedMedia,
    ): YtmResolvedMedia {
        inFlightPlayer[key]?.let { return it.await() }
        val deferred = CompletableDeferred<YtmResolvedMedia>()
        inFlightPlayer[key] = deferred
        try {
            val value = fetch()
            deferred.complete(value)
            return value
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            if (inFlightPlayer[key] === deferred) inFlightPlayer.remove(key)
        }
    }

    internal suspend fun coalesceWatchNext(
        key: String,
        fetch: suspend () -> JsonObject,
    ): JsonObject {
        inFlightWatchNext[key]?.let { return it.await() }
        val deferred = CompletableDeferred<JsonObject>()
        inFlightWatchNext[key] = deferred
        try {
            val value = fetch()
            deferred.complete(value)
            return value
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            if (inFlightWatchNext[key] === deferred) inFlightWatchNext.remove(key)
        }
    }

    // Profile that produced the last successful resolveMediaFormats result (used to
    // rebuild cached resolutions with the right stream User-Agent).
    var lastPlayerProfile: YtmClientProfile? = null
        private set

    /** Notified (in a suspend context) whenever visitorData is captured from a response. */
    var visitorDataObserver: (suspend (String) -> Unit)? = null

    /** Notified (in a suspend context) whenever the signed-in account's Premium tier is detected. */
    var premiumStatusObserver: (suspend (Boolean) -> Unit)? = null

    internal fun resetSessionBootstrap() {
        webConfigBootstrapped = false
        isPremium = null
    }

    internal suspend fun updatePremiumStatus(premium: Boolean, notify: Boolean = true) {
        if (!isAuthenticated) return
        isPremium = premium
        if (notify) {
            premiumStatusObserver?.invoke(premium)
        }
    }

    val isAuthenticated: Boolean
        get() = !cookie.isNullOrBlank() && (
            !cookieMap["SAPISID"].isNullOrBlank() ||
                !cookieMap["__Secure-3PAPISID"].isNullOrBlank() ||
                !cookieMap["__Secure-1PAPISID"].isNullOrBlank()
            )

    @OptIn(ExperimentalTime::class)
    private fun sapisidAuthHeader(origin: String): String? =
        buildSapisidAuthHeader(cookieMap, origin, Clock.System.now().epochSeconds)

    private fun resolveProfile(profile: YtmClientProfile?): YtmClientProfile {
        val base = profile ?: YtmClients.WEB_REMIX
        return if (base.id == YtmClients.WEB_REMIX.id) {
            base.copy(clientVersion = webClientVersion)
        } else {
            base
        }
    }

    /**
     * Fetches the live `https://music.youtube.com/` bootstrap page (`ytcfg`) once per session
     * (or on sign-in) to capture the live `INNERTUBE_CLIENT_VERSION`, fresh `VISITOR_DATA`
     * (required before cold-start `/player` calls to avoid bot checks), and Brand Account
     * `DELEGATED_SESSION_ID` / `SESSION_INDEX` headers.
     */
    internal suspend fun bootstrapWebConfig(
        force: Boolean = false,
        notifyPremium: Boolean = true,
    ): YtmWebConfig? {
        if (!force && webConfigBootstrapped) return null
        if (!force) {
            inFlightBootstrap?.let { return it.await() }
        }
        val deferred = CompletableDeferred<YtmWebConfig?>()
        if (!force) inFlightBootstrap = deferred
        try {
            val cfg = fetchWebConfigOnce(force = force, notifyPremium = notifyPremium)
            deferred.complete(cfg)
            return cfg
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            if (inFlightBootstrap === deferred) inFlightBootstrap = null
        }
    }

    private suspend fun fetchWebConfigOnce(
        force: Boolean,
        notifyPremium: Boolean,
    ): YtmWebConfig? {
        webConfigBootstrapped = true
        val bootstrapUrl = if (isAuthenticated && authUser != "0") {
            "${YtmClients.REFERER}?authuser=$authUser"
        } else {
            YtmClients.REFERER
        }
        val html = try {
            val response = http.get(bootstrapUrl) {
                header("User-Agent", YtmClients.USER_AGENT_WEB)
                header("Accept-Language", "$hl,en;q=0.9")
                if (!cookie.isNullOrBlank()) {
                    header("Cookie", cookie!!)
                }
            }
            if (response.status.value !in 200..299) return null
            response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        val cfg = parseWebConfig(html)
        cfg.clientVersion?.let { webClientVersion = it }
        cfg.jsUrl?.let { webJsUrl = it }
        if (cfg.clientVersion != null || cfg.jsUrl != null) {
            val cfgJson = buildJsonObject {
                put("clientVersion", webClientVersion)
                webJsUrl?.let { put("jsUrl", it) }
            }
            cache?.put(CACHE_KEY_WEB_CFG, json.encodeToString(JsonObject.serializer(), cfgJson))
        }
        cfg.visitorData?.let { freshVisitor ->
            if (visitorData.isNullOrBlank() || force) {
                visitorData = freshVisitor
                visitorDataObserver?.invoke(freshVisitor)
            }
        }
        if (isAuthenticated) {
            cfg.delegatedSessionId?.let { delegatedSessionId = it }
            cfg.sessionIndex?.let { authUser = it }
            if (cfg.loggedIn == true && cfg.isSubscriber != null) {
                updatePremiumStatus(cfg.isSubscriber, notify = notifyPremium)
            }
        }
        return cfg
    }

    /**
     * Loads the parsed `base.js` cipher + pure-Kotlin `n`-challenge solver once per player URL
     * (single-flight across concurrent callers, backed by a ~12 KB disk snapshot cache so app
     * restarts never re-download the 2.7 MB `base.js`).
     */
    internal suspend fun ensurePlayerCipher(): YtmPlayerCipher? {
        if (webJsUrl == null) bootstrapWebConfig(force = false)
        val url = webJsUrl ?: return cachedCipher
        cachedCipher?.takeIf { it.jsUrl == url }?.let { return it }
        inFlightCipher?.let { return it.await() }
        val deferred = CompletableDeferred<YtmPlayerCipher?>()
        inFlightCipher = deferred
        try {
            val resolved = loadOrFetchPlayerCipher(url)
            deferred.complete(resolved)
            return resolved
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            if (inFlightCipher === deferred) inFlightCipher = null
        }
    }

    private suspend fun loadOrFetchPlayerCipher(url: String): YtmPlayerCipher? {
        val totalStart = nowEpochMs()
        val cacheKey = "cipher:v1:${Sha1.hex(url)}"
        cache?.get(cacheKey, TTL_CIPHER_MS)?.let { raw ->
            val parseStart = nowEpochMs()
            decodePlayerCipherCache(raw, json)?.takeIf { it.jsUrl == url }?.let { restored ->
                webSignatureTimestamp = restored.signatureTimestamp
                cachedCipher = restored
                logger?.info(
                    "YTM cipher: source=disk restoreMs=${nowEpochMs() - parseStart} " +
                        "totalMs=${nowEpochMs() - totalStart} nLocal=${restored.nSolver != null}",
                )
                return restored
            }
        }
        val fetchStart = nowEpochMs()
        val js = try {
            val response = http.get(url) {
                header("User-Agent", YtmClients.USER_AGENT_WEB)
                header("Origin", YtmClients.ORIGIN)
                header("Referer", YtmClients.REFERER)
            }
            if (response.status.value !in 200..299) return null
            response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        val fetchMs = nowEpochMs() - fetchStart
        val parseStart = nowEpochMs()
        extractSignatureTimestamp(js)?.let { webSignatureTimestamp = it }
        return parsePlayerCipher(url, js)?.also { parsed ->
            val parseMs = nowEpochMs() - parseStart
            webSignatureTimestamp = parsed.signatureTimestamp
            cachedCipher = parsed
            cache?.put(cacheKey, encodePlayerCipherCache(parsed, json))
            logger?.info(
                "YTM cipher: source=net bytes=${js.length} fetchMs=$fetchMs parseMs=$parseMs " +
                    "totalMs=${nowEpochMs() - totalStart} nLocal=${parsed.nSolver != null}",
            )
        }
    }

    private suspend fun solveAudioFormatUrls(
        playerRoot: JsonObject,
        cipher: YtmPlayerCipher?,
        forceWebView: Boolean = false,
    ): Map<Int, String> {
        val rawAudio = collectRawAudioFormatObjects(playerRoot)
        if (rawAudio.isEmpty()) return emptyMap()
        val jsUrl = webJsUrl ?: return emptyMap()
        val indexedInputs = mutableListOf<Pair<Int, YtmCipherInput>>()
        rawAudio.forEachIndexed { idx, obj ->
            val input = extractCipherInput(obj) ?: return@forEachIndexed
            // Only invoke JS solver when a signatureCipher OR an n-challenge parameter is present.
            if (input.s.isNotBlank() || extractUrlNParam(input.url) != null) {
                indexedInputs += idx to input
            }
        }
        if (indexedInputs.isEmpty()) return emptyMap()
        val solved = jsSolver.solveBatch(
            jsUrl = jsUrl,
            inputs = indexedInputs.map { it.second },
            cipher = cipher,
            forceWebView = forceWebView,
        )
        return buildMap {
            indexedInputs.forEachIndexed { pos, entry ->
                solved.getOrNull(pos)?.takeIf { it.isNotBlank() }?.let { put(entry.first, it) }
            }
        }
    }

    private suspend fun probeAudioUrlStatus(url: String, userAgent: String, origin: String): Int = try {
        val response = http.get(url) {
            header("User-Agent", userAgent)
            header("Origin", origin)
            header("Referer", "$origin/")
            header("Range", "bytes=0-1")
            header("Accept-Encoding", "identity")
        }
        response.status.value
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        -1
    }

    /**
     * Mints a fresh anonymous `VISITOR_DATA` token without altering login cookies or Brand
     * Account headers. YouTube A/B tests a 1 MiB PO-token cap (~20% of `visitorData` sessions)
     * that triggers HTTP 403 at byte 1,048,576 on `VISIONOS` streams; rotating `visitorData`
     * before re-resolving moves the session out of that bucket.
     *
     * Primary source: an InnerTube `/player` POST sent *without* `visitorData` (neither in the
     * context nor as `X-Goog-Visitor-Id`) is answered with a freshly minted anonymous session
     * token in `responseContext.visitorData`. It is a tiny API call, immune to the consent
     * redirect wall that can bounce the HTML bootstrap through hosts the extension has no HTTP
     * permission for (seen in the field as "does not have HTTP permission for host
     * 'www.google.com'"), which silently broke rotation and kept capped sessions 403-ing at the
     * 1 MiB boundary. [postWithStatus] adopts the minted token automatically while
     * [visitorData] is blank. The HTML bootstrap stays as a fallback.
     */
    private fun anonymousPlayerBody(): JsonObject = buildJsonObject {
        putJsonObject("context") {
            putJsonObject("client") {
                put("clientName", YtmClients.WEB_REMIX.clientName)
                put("clientVersion", webClientVersion)
                put("hl", hl)
            }
        }
    }

    internal suspend fun rotateVisitorData(): String? {
        val previousVisitor = visitorData
        visitorData = null
        val minted: String? = try {
            val root = post("player", anonymousPlayerBody(), anonymous = true)
            root.obj("responseContext")?.str("visitorData")?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val fresh = minted ?: visitorData?.takeIf { it.isNotBlank() }
        if (fresh != null) {
            if (fresh != previousVisitor) {
                forceProbeNext = true
                visitorDataObserver?.invoke(fresh)
            }
            return fresh
        }
        visitorData = previousVisitor
        // Fallback: homepage ytcfg parse. May fail behind the consent wall; the caller then
        // simply re-resolves with the previous token.
        val html = try {
            val response = http.get(YtmClients.REFERER) {
                header("User-Agent", YtmClients.USER_AGENT_WEB)
                header("Accept-Language", "$hl,en;q=0.9")
            }
            if (response.status.value !in 200..299) return null
            response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        val cfg = parseWebConfig(html)
        cfg.clientVersion?.let { webClientVersion = it }
        val freshVisitor = cfg.visitorData ?: return null
        forceProbeNext = true
        visitorData = freshVisitor
        visitorDataObserver?.invoke(freshVisitor)
        return freshVisitor
    }

    internal fun buildContext(
        profile: YtmClientProfile,
        anonymous: Boolean = false,
    ): JsonObject {
        val resolved = resolveProfile(profile)
        return buildJsonObject {
            putJsonObject("client") {
                put("clientName", resolved.clientName)
                put("clientVersion", resolved.clientVersion)
                gl?.takeIf { it.isNotBlank() && !it.equals(REGION_AUTO, ignoreCase = true) }?.let { put("gl", it) }
                put("hl", hl)
                if (resolved.includeUserAgentInContext) put("userAgent", resolved.userAgent)
                resolved.osName?.let { put("osName", it) }
                resolved.osVersion?.let { put("osVersion", it) }
                resolved.deviceMake?.let { put("deviceMake", it) }
                resolved.deviceModel?.let { put("deviceModel", it) }
                resolved.androidSdkVersion?.let { put("androidSdkVersion", it) }
                resolved.platform?.let { put("platform", it) }
                visitorData?.takeIf { it.isNotBlank() }?.let { put("visitorData", it) }
            }
            if (resolved.loginSupported && !anonymous && isAuthenticated && !delegatedSessionId.isNullOrBlank()) {
                putJsonObject("user") {
                    put("onBehalfOfUser", delegatedSessionId!!)
                }
            }
        }
    }

    /**
     * POST an InnerTube endpoint, returning (httpStatus, parsedRoot).
     *
     * [continuation] rides the query as `ctoken=&continuation=&type=next`; [anonymous] drops
     * all cookie/auth context so searches/suggestions never land in the account's YouTube history
     */
    internal suspend fun postWithStatusRaw(
        endpoint: String,
        body: JsonObject,
        profile: YtmClientProfile? = null,
        continuation: String? = null,
        anonymous: Boolean = false,
    ): Pair<Int, YtmRawJson> {
        val resolvedProfile = resolveProfile(profile)
        val origin = resolvedProfile.baseUrl
        val url = buildString {
            append(origin)
            append("/youtubei/v1/")
            append(endpoint)
            append("?prettyPrint=false")
            if (!continuation.isNullOrBlank()) {
                append(YtmContinuation.continuationQuery(continuation))
            }
        }
        val response = http.post(url) {
            contentType(ContentType.Application.Json)
            header("User-Agent", resolvedProfile.userAgent)
            header("Accept-Language", "$hl,en;q=0.9")
            header("Origin", origin)
            header("Referer", "$origin/")
            header("X-YouTube-Client-Name", resolvedProfile.clientId)
            header("X-YouTube-Client-Version", resolvedProfile.clientVersion)
            if (resolvedProfile.loginSupported && !anonymous && !cookie.isNullOrBlank()) {
                header("Cookie", cookie!!)
                header("X-Origin", origin)
                header("X-Goog-AuthUser", authUser)
                header("X-YouTube-Bootstrap-Logged-In", "true")
                delegatedSessionId?.takeIf { it.isNotBlank() }?.let {
                    header("X-Goog-PageId", it)
                }
                sapisidAuthHeader(origin)?.let {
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
        return response.status.value to YtmRawJson(responseText, root)
    }

    internal suspend fun postWithStatus(
        endpoint: String,
        body: JsonObject,
        profile: YtmClientProfile? = null,
        continuation: String? = null,
        anonymous: Boolean = false,
    ): Pair<Int, JsonObject> {
        val result = postWithStatusRaw(endpoint, body, profile, continuation, anonymous)
        return result.first to result.second.root
    }

    /**
     * [postWithStatusRaw] for data endpoints, turning a non-2xx into an error while preserving the
     * raw response text for zero-re-encode disk caching.
     */
    internal suspend fun postRaw(
        endpoint: String,
        body: JsonObject,
        profile: YtmClientProfile? = null,
        continuation: String? = null,
        anonymous: Boolean = false,
    ): YtmRawJson {
        val result = postWithStatusRaw(endpoint, body, profile, continuation, anonymous)
        val status = result.first
        val raw = result.second
        if (status !in 200..299) throw httpFailure(status, raw.root, endpoint)
        return raw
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
    ): JsonObject = postRaw(endpoint, body, profile, continuation, anonymous).root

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

    internal suspend fun browseRaw(
        browseId: String? = null,
        params: String? = null,
        continuation: String? = null,
        profile: YtmClientProfile? = null,
    ): YtmRawJson {
        bootstrapWebConfig(force = false)
        val body = buildJsonObject {
            put("context", buildContext(profile ?: YtmClients.WEB_REMIX))
            if (!browseId.isNullOrBlank()) put("browseId", browseId)
            if (!params.isNullOrBlank()) put("params", params)
            if (!continuation.isNullOrBlank()) put("continuation", continuation)
        }
        return postRaw("browse", body, profile = profile, continuation = continuation)
    }

    suspend fun browse(
        browseId: String? = null,
        params: String? = null,
        continuation: String? = null,
        profile: YtmClientProfile? = null,
    ): JsonObject = browseRaw(browseId, params, continuation, profile).root

    suspend fun accountMenu(): JsonObject {
        bootstrapWebConfig(force = false)
        val body = buildJsonObject {
            put("context", buildContext(YtmClients.WEB_REMIX))
            put("deviceTheme", "DEVICE_THEME_SELECTED")
            put("userInterfaceTheme", "USER_INTERFACE_THEME_DARK")
        }
        return post("account/account_menu", body)
    }

    internal suspend fun searchRaw(
        query: String? = null,
        params: String? = null,
        continuation: String? = null,
        anonymous: Boolean = false,
    ): YtmRawJson {
        if (!anonymous) bootstrapWebConfig(force = false)
        val body = buildJsonObject {
            put("context", buildContext(YtmClients.WEB_REMIX, anonymous = anonymous))
            if (!query.isNullOrBlank()) put("query", query)
            if (!params.isNullOrBlank()) put("params", params)
            if (!continuation.isNullOrBlank()) put("continuation", continuation)
        }
        return postRaw("search", body, continuation = continuation, anonymous = anonymous)
    }

    suspend fun search(
        query: String? = null,
        params: String? = null,
        continuation: String? = null,
        anonymous: Boolean = false,
    ): JsonObject = searchRaw(query, params, continuation, anonymous).root

    suspend fun searchSuggestions(input: String, anonymous: Boolean = false): JsonObject {
        if (!anonymous) bootstrapWebConfig(force = false)
        val body = buildJsonObject {
            put("context", buildContext(YtmClients.WEB_REMIX, anonymous = anonymous))
            put("input", input)
        }
        return post("music/get_search_suggestions", body, anonymous = anonymous)
    }

    internal suspend fun nextRaw(
        videoId: String? = null,
        playlistId: String? = null,
        params: String? = null,
        continuation: String? = null,
    ): YtmRawJson {
        bootstrapWebConfig(force = false)
        val body = buildJsonObject {
            put("context", buildContext(YtmClients.WEB_REMIX))
            if (!videoId.isNullOrBlank()) put("videoId", videoId)
            if (!playlistId.isNullOrBlank()) put("playlistId", playlistId)
            if (!params.isNullOrBlank()) put("params", params)
            if (!continuation.isNullOrBlank()) put("continuation", continuation)
            put("isAudioOnly", true)
            put("enablePersistentPlaylistPanel", true)
            put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
        }
        return postRaw("next", body, continuation = continuation)
    }

    suspend fun next(
        videoId: String? = null,
        playlistId: String? = null,
        params: String? = null,
        continuation: String? = null,
    ): JsonObject = nextRaw(videoId, playlistId, params, continuation).root

    suspend fun player(
        videoId: String,
        profile: YtmClientProfile,
        cpn: String = generateCpn(),
        signatureTimestamp: Int? = null,
    ): Pair<Int, JsonObject> {
        bootstrapWebConfig(force = false)
        val body = buildJsonObject {
            put("context", buildContext(profile))
            put("videoId", videoId)
            put("cpn", cpn)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            if (signatureTimestamp != null) {
                putJsonObject("playbackContext") {
                    putJsonObject("contentPlaybackContext") {
                        put("signatureTimestamp", signatureTimestamp)
                    }
                }
            }
        }
        return postWithStatus("player", body, profile = profile)
    }

    /**
     * Resolves playable formats across InnerTube clients.
     *
     * When signed in (and [skipPremiumAuth] is false), probes cookie-authenticated `WEB_REMIX`
     * and `TV_DOWNGRADED` first with `signatureTimestamp` + pure-Kotlin `signatureCipher`
     * deciphering to unlock YouTube Premium 256 kbps audio (`itag 774` Opus / `itag 141` AAC),
     * verifying the stream with a 2-byte Range probe before committing. Also preserves
     * `WEB_REMIX`'s authenticated `playbackTracking` URLs when falling back to PO-token-free
     * clients (`VISIONOS`, `ANDROID_VR_1_65_10`, `IPHONE`) for standard-tier or non-Premium tracks.
     */
    suspend fun resolveMediaFormats(
        videoId: String,
        skipPremiumAuth: Boolean = false,
    ): YtmResolvedMedia {
        bootstrapWebConfig(force = false)
        val attempts = mutableListOf<YtmClientAttempt>()
        val nowMs = nowEpochMs()
        var authedTrackingRoot: JsonObject? = null
        var authedTrackingCpn: String? = null
        var cipher: YtmPlayerCipher? = null

        if (isAuthenticated && !skipPremiumAuth) {
            cipher = ensurePlayerCipher()
            val sts = cipher?.signatureTimestamp ?: webSignatureTimestamp
            for (base in YtmClients.PREMIUM_AUTH_CLIENTS) {
                val profile = resolveProfile(base)
                val requestCpn = generateCpn()
                val playerStartMs = nowEpochMs()
                val pair = try {
                    player(videoId, profile, cpn = requestCpn, signatureTimestamp = sts)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    continue
                }
                val playerMs = nowEpochMs() - playerStartMs
                val status = pair.first
                val root = pair.second
                val playability = YtmPlayabilityMapper.evaluate(root)
                val rawAudio = collectRawAudioFormatObjects(root)
                val rawItags = rawAudio.mapNotNull { it.int("itag") }.distinct()
                val hasHqRaw = status in 200..299 && playability.isOk && hasHighQualityRawAudio(root)
                logger?.info(
                    "YTM premium probe [${profile.clientName}]: status=$status ok=${playability.isOk} " +
                        "itags=$rawItags hq=$hasHqRaw sts=$sts playerMs=$playerMs",
                )
                if (status !in 200..299 || !playability.isOk) continue
                val resolvedCpn = root.str("cpn")?.takeIf { it.isNotBlank() } ?: requestCpn
                if (authedTrackingRoot == null && root.obj("playbackTracking")?.obj("videostatsPlaybackUrl") != null) {
                    authedTrackingRoot = root
                    authedTrackingCpn = resolvedCpn
                }
                if (!hasHqRaw) continue
                val solveStartMs = nowEpochMs()
                var solvedByIndex = solveAudioFormatUrls(root, cipher)
                var audio = extractAudioFormats(root, profile.userAgent, cipher, solvedByIndex)
                val solveElapsedMs = nowEpochMs() - solveStartMs
                val video = extractVideoFormats(root, profile.userAgent, cipher)
                val hls = extractHlsFormats(root, profile.userAgent)
                var top = audio.firstOrNull()
                val hasLocalSolver = cipher?.nSolver != null
                val skipProbe = hasLocalSolver && !forceProbeNext
                var probeStatus = when {
                    top == null || !hasHighQualityAudio(audio) -> 0
                    skipProbe -> 206
                    else -> probeAudioUrlStatus(top.url, profile.userAgent, profile.baseUrl)
                }
                // If a probed local solve unexpectedly returned 403, fall back once to hidden
                // WebView so Premium playback still succeeds on a changed base.js.
                if (probeStatus == 403 && hasLocalSolver && !skipProbe) {
                    solvedByIndex = solveAudioFormatUrls(root, cipher, forceWebView = true)
                    audio = extractAudioFormats(root, profile.userAgent, cipher, solvedByIndex)
                    top = audio.firstOrNull()
                    probeStatus = if (top != null && hasHighQualityAudio(audio)) {
                        probeAudioUrlStatus(top.url, profile.userAgent, profile.baseUrl)
                    } else {
                        0
                    }
                }
                logger?.info(
                    "YTM premium solve [${profile.clientName}]: solved=${solvedByIndex.size}/${rawAudio.size} " +
                        "nLocal=$hasLocalSolver skipProbe=$skipProbe solveMs=$solveElapsedMs " +
                        "topItag=${top?.itag} topKbps=${(top?.bitrate ?: 0) / 1000} probe=$probeStatus",
                )
                if (probeStatus == 206 || probeStatus == 200) {
                    if (!skipProbe && hasLocalSolver) {
                        forceProbeNext = false
                    }
                    updatePremiumStatus(true)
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
                        cipheredFormatCount = countCipheredFormats(root),
                        cpn = resolvedCpn,
                        trackingRoot = authedTrackingRoot ?: root,
                    )
                }
            }
        }

        val fallbackChain = if (isAuthenticated) {
            YtmClients.PLAYER_FALLBACKS + YtmClients.PREMIUM_AUTH_CLIENTS
        } else {
            YtmClients.PLAYER_CLIENTS
        }
        for (base in fallbackChain) {
            val profile = resolveProfile(base)
            val useCipher = profile.loginSupported
            val activeCipher = if (useCipher) (cipher ?: ensurePlayerCipher().also { cipher = it }) else null
            val requestCpn = generateCpn()
            val status: Int
            val root: JsonObject
            try {
                val res = player(
                    videoId = videoId,
                    profile = profile,
                    cpn = requestCpn,
                    signatureTimestamp = activeCipher?.signatureTimestamp,
                )
                status = res.first
                root = res.second
            } catch (e: CancellationException) {
                throw e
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
            val solvedByIndex = if (useCipher) solveAudioFormatUrls(root, activeCipher) else emptyMap()
            val audio = extractAudioFormats(root, profile.userAgent, activeCipher, solvedByIndex)
            val video = extractVideoFormats(root, profile.userAgent, activeCipher)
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
            val resolvedCpn = root.str("cpn")?.takeIf { it.isNotBlank() } ?: requestCpn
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
                cpn = authedTrackingCpn ?: resolvedCpn,
                trackingRoot = authedTrackingRoot,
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
            val res = runCatching { player(videoId, base) }.getOrNull() ?: continue
            if (res.first !in 200..299) continue
            return parseCaptionTracks(
                res.second.obj("captions")?.obj("playerCaptionsTracklistRenderer")?.get("captionTracks"),
            )
        }
        return null
    }

    /** GET one timedtext caption body as json3 (word-level timing for ASR); null on failure. */
    internal suspend fun fetchCaptionBodyRaw(baseUrl: String): YtmRawJson? = runCatching {
        http.get("$baseUrl&fmt=json3") {
            header("User-Agent", YtmClients.WEB_REMIX.userAgent)
            header("Origin", YtmClients.ORIGIN)
            header("Referer", YtmClients.REFERER)
        }.bodyAsText()
    }.map { raw ->
        runCatching { YtmRawJson(raw, json.parseToJsonElement(raw).jsonObject) }.getOrNull()
    }.getOrNull()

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
        val rendition = extractHlsAudioRendition(text, userAgent, preferredLanguage = hl) ?: return hls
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
    internal suspend fun sendListeningHistoryPing(
        trackExtras: Map<String, String>,
        cmtSec: Double? = null,
        rtSec: Double? = null,
    ): Boolean? {
        val baseUrl = trackExtras[YtmHistoryExtras.PLAYBACK_URL]
        val cpn = trackExtras[YtmHistoryExtras.CPN]
        if (baseUrl.isNullOrBlank() || cpn.isNullOrBlank()) return null
        if (!isAuthenticated) return null
        val url = buildPlaybackPingUrl(
            baseUrl = baseUrl,
            clientName = YtmClients.WEB_REMIX.clientName,
            cpn = cpn,
            clientVersion = webClientVersion,
            cmtSec = cmtSec,
            rtSec = rtSec,
            useMusicHost = true,
        ) ?: return null
        return sendAuthedMusicStatsPing(url)
    }

    internal suspend fun sendWatchtimePing(
        trackExtras: Map<String, String>,
        startSec: Double,
        endSec: Double,
        currentSec: Double,
        rtSec: Double,
        state: String,
        isFinal: Boolean = false,
        durationSec: Double? = null,
    ): Boolean? {
        val baseUrl = trackExtras[YtmHistoryExtras.WATCHTIME_URL]
        val cpn = trackExtras[YtmHistoryExtras.CPN]
        if (baseUrl.isNullOrBlank() || cpn.isNullOrBlank()) return null
        if (!isAuthenticated) return null
        val url = buildWatchtimePingUrl(
            baseUrl = baseUrl,
            clientName = YtmClients.WEB_REMIX.clientName,
            clientVersion = webClientVersion,
            cpn = cpn,
            startSec = startSec,
            endSec = endSec,
            currentSec = currentSec,
            rtSec = rtSec,
            state = state,
            isFinal = isFinal,
            durationSec = durationSec,
        ) ?: return null
        return sendAuthedMusicStatsPing(url)
    }

    private suspend fun sendAuthedMusicStatsPing(url: String): Boolean {
        val response = http.get(url) {
            header("User-Agent", YtmClients.USER_AGENT_WEB)
            header("Accept-Language", "$hl,en;q=0.9")
            header("Origin", YtmClients.ORIGIN)
            header("Referer", YtmClients.REFERER)
            if (!cookie.isNullOrBlank()) {
                header("Cookie", cookie!!)
                header("X-Origin", YtmClients.ORIGIN)
                header("X-Goog-AuthUser", authUser)
                header("X-YouTube-Bootstrap-Logged-In", "true")
                delegatedSessionId?.takeIf { it.isNotBlank() }?.let {
                    header("X-Goog-PageId", it)
                }
                sapisidAuthHeader(YtmClients.ORIGIN)?.let { header("Authorization", it) }
            }
            visitorData?.takeIf { it.isNotBlank() }?.let {
                header("X-Goog-Visitor-Id", it)
            }
        }
        return response.status.value in 200..299
    }

    /** Re-resolves a streamable's URL after expiry; returns the fresh url + matching UA. */
    suspend fun resolveStreamableUrl(
        videoId: String,
        streamableId: String,
        skipPremiumAuth: Boolean = false,
    ): YtmStreamUrl {
        if (skipPremiumAuth) forceProbeNext = true
        val resolved = resolveMediaFormats(videoId, skipPremiumAuth = skipPremiumAuth)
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
        val fmt = findAudioFormatByStreamableId(resolved.audioFormats, streamableId)
            ?: throw EchoError.Custom("no_stream", "Stream unavailable for $videoId").asException()
        return YtmStreamUrl(fmt.url, fmt.userAgent, fmt.contentLength)
    }

    companion object {
        private const val CACHE_KEY_WEB_CFG = "ytm_web_cfg_v1"
        private const val TTL_WEB_CFG_MS = 6 * 60 * 60 * 1000L
        private const val TTL_CIPHER_MS = 24 * 60 * 60 * 1000L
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
