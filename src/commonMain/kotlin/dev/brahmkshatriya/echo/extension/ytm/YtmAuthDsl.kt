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

internal fun EchoScope<StandardFeedItem>.ytmAuth(deps: YtmDeps) {
    val api = deps.api
    val creds = deps.credentials
    val logger = deps.logger

    auth {
        onAccountChanged { account ->
            if (account == null) {
                api.cookie = null
                if (runCatching { creds.remove("ytm_cookie") }.isFailure) {
                    logger.warn("Failed to remove saved YouTube Music cookie")
                }
            } else {
                val saved = runCatching { creds.get("ytm_cookie") }.getOrNull()
                if (!saved.isNullOrBlank()) api.cookie = saved
            }
        }

        webLogin(
            id = "google",
            label = "Sign in with Google",
            initialUrl = "https://accounts.google.com/ServiceLogin?continue=https://music.youtube.com",
        ) {
            profile = WebProfile.Persistent("ytm-session")
            // PLAN C4: Google's flow may land on any YouTube domain after sign-in
            // (music., www., m., or bare), so stop on any of them, not just music.
            stopUrlPattern = "^https://(?:[\\w-]+\\.)*youtube\\.com(/|\\?|$)"
            captureCookieUrls = listOf(
                "https://music.youtube.com",
                "https://www.youtube.com",
                "https://youtube.com",
                "https://accounts.google.com",
                "https://myaccount.google.com",
                "https://google.com",
            )
            onComplete { result ->
                val merged = linkedMapOf<String, String>()
                for (cookieList in result.cookies.values) {
                    for (c in cookieList) {
                        if (c.name.isNotBlank() && c.value.isNotBlank()) {
                            merged[c.name] = c.value
                        }
                    }
                }
                val cookieHeader = merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
                if (cookieHeader.isBlank()) {
                    throw EchoError.LoginRequired.asException("No YouTube Music cookies captured")
                }
                api.cookie = cookieHeader
                if (!api.isAuthenticated) {
                    api.cookie = null
                    throw EchoError.LoginRequired.asException(
                        "Missing SAPISID cookie; finish signing in to music.youtube.com",
                    )
                }
                if (runCatching { creds.put("ytm_cookie", cookieHeader) }.isFailure) {
                    logger.warn("Failed to persist YouTube Music cookie")
                }
                val account = runCatching {
                    parseAccountMenu(api.accountMenu())
                }.getOrNull() ?: Account(id = "ytm_user", name = "YouTube Music")
                AuthResult(account, secrets = mapOf("ytm_cookie" to cookieHeader))
            }
        }

        formLogin(
            id = "cookie",
            label = "Sign in with Cookie",
        ) {
            field(
                key = "cookie",
                label = "music.youtube.com Cookie header",
                type = FormField.FieldType.Multiline,
                hint = "SAPISID=...; __Secure-3PAPISID=...; SID=...",
            )
            onSubmit { values ->
                val raw = values["cookie"]?.trim().orEmpty()
                if (raw.isBlank()) {
                    throw EchoError.LoginRequired.asException("Cookie header cannot be empty")
                }
                api.cookie = raw
                if (!api.isAuthenticated) {
                    api.cookie = null
                    throw EchoError.LoginRequired.asException(
                        "Cookie header must include SAPISID (or __Secure-3PAPISID)",
                    )
                }
                if (runCatching { creds.put("ytm_cookie", raw) }.isFailure) {
                    logger.warn("Failed to persist YouTube Music cookie")
                }
                val account = runCatching {
                    parseAccountMenu(api.accountMenu())
                }.getOrNull() ?: Account(id = "ytm_user", name = "YouTube Music")
                AuthResult(account, secrets = mapOf("ytm_cookie" to raw))
            }
        }
    }
}

