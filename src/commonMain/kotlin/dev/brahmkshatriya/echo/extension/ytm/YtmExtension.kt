package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.Extension
import dev.brahmkshatriya.echo.dsl.EchoAccounts
import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoStorage
import dev.brahmkshatriya.echo.dsl.extension
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal class YtmDeps(
    val api: InnerTubeClient,
    val accounts: EchoAccounts,
    val logger: EchoLogger,
    val cache: YtmResponseCache,
    val suggestionPrefs: YtmSuggestionPrefs,
    val cacheJson: Json,
    val sendListeningHistory: () -> Boolean,
    val useCaptionsAsLyrics: () -> Boolean,
) {
    var lastSessionCheckMs: Long = 0L
    var pendingHomeRoot: JsonObject? = null
}

@Extension("ytm")
val ytmExtension = extension {
    // Capture services up front: @DslMarker scopes inside auth {} hide outer EchoScope members.
    val logger = log
    val api = InnerTubeClient(http, webView = webView, logger = logger)
    val cache = YtmResponseCache(storage)
    val suggestionPrefs = YtmSuggestionPrefs(storage)
    val cacheJson = Json { ignoreUnknownKeys = true }
    // Region (gl) and language (hl) feed InnerTubeClient.buildContext on every request.
    // Defaulting to AUTO omits `gl` so YouTube Music matches the user's IP region like music.youtube.com.
    val regionSetting by settings.choice(
        "region", "Region", REGION_OPTIONS, REGION_AUTO,
        "Content region used for charts, availability, and search results",
    )
    val languageSetting by settings.choice(
        "language", "Language", LANGUAGE_OPTIONS, "en",
        "Display language for YouTube Music metadata",
    )
    regionSetting.onChange { value ->
        api.gl = value.takeUnless { it.equals(REGION_AUTO, ignoreCase = true) }
    }
    languageSetting.onChange { value -> api.hl = value }

    // "Send listening history to Google" (default ON when signed in): reports playback start and
    // watchtime pings to music.youtube.com so YouTube Music history and recommendations stay updated.
    val sendListeningHistoryProp = settings.switch(
        "send_listening_history",
        "Send listening history to Google",
        true,
        "Upload your listening history and watchtime to YouTube Music so recommendations improve. " +
            "Works only when signed in.",
    )
    val sendListeningHistory by sendListeningHistoryProp

    // "Use YouTube captions as lyrics" (default ON): lets manual/auto caption tracks stand in
    // for Musixmatch lyrics. Off means only real lyrics (synced or plain text) are returned.
    val useCaptionsProp = settings.switch(
        "use_captions_as_lyrics",
        "Use YouTube captions as lyrics",
        true,
        "When Musixmatch lyrics are missing, fall back to the video's caption tracks " +
            "(line- or word-synced). Turn off to only use proper lyrics.",
    )
    val captionLyrics by useCaptionsProp

    val deps = YtmDeps(
        api = api,
        accounts = accounts,
        logger = logger,
        cache = cache,
        suggestionPrefs = suggestionPrefs,
        cacheJson = cacheJson,
        sendListeningHistory = { sendListeningHistory.value },
        useCaptionsAsLyrics = { captionLyrics.value },
    )

    onStart {
        api.gl = regionSetting.value.takeUnless { it.equals(REGION_AUTO, ignoreCase = true) }
        api.hl = languageSetting.value
        val savedCookie = try {
            accounts.getSecret("ytm_cookie")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (!savedCookie.isNullOrBlank()) {
            api.cookie = savedCookie
            try {
                accounts.getSecret("ytm_delegated_session_id")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }?.takeIf { it.isNotBlank() }?.let { api.delegatedSessionId = it }
            try {
                accounts.getSecret("ytm_auth_user")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }?.takeIf { it.isNotBlank() }?.let { api.authUser = it }
        }
        // Reuse visitorData across sessions; persist it whenever a response mints a new one.
        val savedVisitor = runCatching {
            storage.readText(EchoStorage.StorageArea.Persistent, "ytm_visitor_data")
        }.getOrNull()
        if (!savedVisitor.isNullOrBlank()) {
            api.visitorData = savedVisitor
        }
        api.visitorDataObserver = { value ->
            if (runCatching {
                    storage.writeText(EchoStorage.StorageArea.Persistent, "ytm_visitor_data", value)
                }.isFailure
            ) {
                logger.warn("Failed to persist YouTube Music visitorData")
            }
        }
        api.premiumStatusObserver = { isPremium ->
            syncAccountSubscriptionStatus(accounts, logger, isPremium)
        }
        log.info("YouTube Music extension started (${info.version}) [signed in=${api.isAuthenticated}]")
    }

    ytmAuth(deps)
    ytmHome(deps)
    ytmLibrary(deps)
    ytmSearch(deps)
    ytmDynamicFeeds(deps)
    ytmTracks(deps)
    ytmAlbums(deps)
    ytmArtists(deps)
    ytmPlaylists(deps)
    ytmRadio(deps)
    ytmTracker(deps)
    ytmLyrics(deps)
    ytmActions(deps)
    ytmLinks()
}
