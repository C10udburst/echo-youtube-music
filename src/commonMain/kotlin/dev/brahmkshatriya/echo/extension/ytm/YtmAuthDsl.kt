package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoScope
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.AuthResult
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.FormField
import dev.brahmkshatriya.echo.models.WebProfile
import dev.brahmkshatriya.echo.models.asException
import kotlinx.coroutines.CancellationException

internal fun EchoScope.ytmAuth(deps: YtmDeps) {
    val api = deps.api
    val accounts = deps.accounts
    val logger = deps.logger

    suspend fun resolveLoggedInAccount(): Account {
        val menu = try {
            api.accountMenu()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val resolvedPremium = api.isPremium ?: menu?.let(::parseAccountMenuPremium)
        if (resolvedPremium != null) {
            api.updatePremiumStatus(resolvedPremium, notify = false)
        }
        val parsed = menu?.let { parseAccountMenu(it, isPremium = resolvedPremium) }
        if (parsed != null) return parsed
        val extras = buildMap {
            resolvedPremium?.let { put("is_premium", it.toString()) }
        }
        return Account(
            id = "ytm_user",
            name = "YouTube Music",
            subtitle = formatAccountSubtitle(null, resolvedPremium),
            extras = extras,
        )
    }

    auth {
        onAccountChanged { account, secrets ->
            deps.pendingHomeRoot = null
            deps.lastSessionCheckMs = 0L
            if (account == null) {
                api.cookie = null
            } else {
                val saved = secrets["ytm_cookie"]?.takeIf { it.isNotBlank() }
                val prevDelegated = api.delegatedSessionId
                val prevAuthUser = api.authUser
                val sameCookie = saved == api.cookie
                api.cookie = saved
                val nextDelegated = secrets["ytm_delegated_session_id"]?.takeIf { it.isNotBlank() }
                val nextAuthUser = secrets["ytm_auth_user"]?.takeIf { it.isNotBlank() } ?: "0"
                if (nextDelegated != null) api.delegatedSessionId = nextDelegated
                if (nextAuthUser != "0") api.authUser = nextAuthUser
                if (sameCookie && (api.delegatedSessionId != prevDelegated || api.authUser != prevAuthUser)) {
                    api.resetSessionBootstrap()
                }
                if (api.isAuthenticated) {
                    val knownPremium = api.isPremium
                    if (knownPremium != null) {
                        syncAccountSubscriptionStatus(
                            accounts, logger, knownPremium, expectedAccountId = account.id,
                        )
                    } else {
                        refreshAccountSubscriptionStatus(api, accounts, logger, currentAccount = account)
                    }
                    deps.lastSessionCheckMs = nowEpochMs()
                }
            }
        }

        webLogin(
            id = "google",
            label = "Sign in with Google",
            initialUrl = "https://accounts.google.com/ServiceLogin?continue=https://music.youtube.com",
        ) {
            profile = WebProfile.Persistent("ytm-session")
            // Google's flow may land on any YouTube domain after sign-in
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
                // Bootstrap ytcfg immediately with the new cookie to pick up Brand Account
                // DELEGATED_SESSION_ID (X-Goog-PageId), SESSION_INDEX (X-Goog-AuthUser), and
                // IS_SUBSCRIBER (YouTube Premium tier). Suppress observer notification so an
                // existing active account is never mutated while adding a new account.
                api.bootstrapWebConfig(force = true, notifyPremium = false)
                val account = resolveLoggedInAccount()
                val authSecrets = buildMap {
                    put("ytm_cookie", cookieHeader)
                    api.delegatedSessionId?.let { put("ytm_delegated_session_id", it) }
                    if (api.authUser != "0") put("ytm_auth_user", api.authUser)
                }
                AuthResult(account, secrets = authSecrets)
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
                api.bootstrapWebConfig(force = true, notifyPremium = false)
                val account = resolveLoggedInAccount()
                val authSecrets = buildMap {
                    put("ytm_cookie", raw)
                    api.delegatedSessionId?.let { put("ytm_delegated_session_id", it) }
                    if (api.authUser != "0") put("ytm_auth_user", api.authUser)
                }
                AuthResult(account, secrets = authSecrets)
            }
        }
    }
}

