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

private val REGION_OPTIONS = listOf(
    ChoiceOption("US", "United States"),
    ChoiceOption("GB", "United Kingdom"),
    ChoiceOption("DE", "Germany"),
    ChoiceOption("FR", "France"),
    ChoiceOption("NL", "Netherlands"),
    ChoiceOption("ES", "Spain"),
    ChoiceOption("IT", "Italy"),
    ChoiceOption("BR", "Brazil"),
    ChoiceOption("IN", "India"),
    ChoiceOption("JP", "Japan"),
    ChoiceOption("KR", "South Korea"),
    ChoiceOption("AU", "Australia"),
    ChoiceOption("CA", "Canada"),
)

private val LANGUAGE_OPTIONS = listOf(
    ChoiceOption("en", "English"),
    ChoiceOption("es", "Spanish"),
    ChoiceOption("de", "German"),
    ChoiceOption("fr", "French"),
    ChoiceOption("it", "Italian"),
    ChoiceOption("pt", "Portuguese"),
    ChoiceOption("nl", "Dutch"),
    ChoiceOption("ja", "Japanese"),
    ChoiceOption("ko", "Korean"),
    ChoiceOption("zh", "Chinese"),
    ChoiceOption("hi", "Hindi"),
    ChoiceOption("ar", "Arabic"),
)

internal class YtmDeps(
    val api: InnerTubeClient,
    val credentials: EchoCredentials,
    val logger: EchoLogger,
    val cache: YtmResponseCache,
    val suggestionPrefs: YtmSuggestionPrefs,
    val cacheJson: Json,
    val sendListeningHistory: () -> Boolean,
) {
    var lastSessionCheckMs: Long = 0L
}

@Extension("ytm")
val ytmExtension = extension {
    val api = InnerTubeClient(http)
    val creds = credentials
    // Capture the logger: @DslMarker scopes inside auth {} hide the outer EchoScope.log.
    val logger = log
    // PLAN C7/C9: capture storage-backed helpers up front; nested DSL scopes may
    // shadow the outer EchoScope properties the same way they hide `log`.
    val cache = YtmResponseCache(storage)
    val suggestionPrefs = YtmSuggestionPrefs(storage)
    val cacheJson = Json { ignoreUnknownKeys = true }
    // A6: region (gl) and language (hl) feed InnerTubeClient.buildContext on every request.
    val regionSetting by settings.choice(
        "region", "Region", REGION_OPTIONS, "US",
        "Content region used for charts, availability, and search results",
    )
    val languageSetting by settings.choice(
        "language", "Language", LANGUAGE_OPTIONS, "en",
        "Display language for YouTube Music metadata",
    )
    regionSetting.onChange { value -> api.gl = value }
    languageSetting.onChange { value -> api.hl = value }

    // "Send listening history to Google" (default OFF): reports plays to the player
    // response's videostats ping so YouTube's recommendations see them. Signed-in only.
    val sendListeningHistoryProp = settings.switch(
        "send_listening_history",
        "Send listening history to Google",
        false,
        "Upload your listening history to YouTube Music so recommendations improve. " +
            "Works only when signed in.",
    )
    val sendListeningHistory by sendListeningHistoryProp

    val deps = YtmDeps(api, credentials, logger, cache, suggestionPrefs, cacheJson) { sendListeningHistory.value }

    // B7: client versions/user agents are settings-driven; keep the client in sync with them.
    val clientConfig = YtmClientConfig(settings)
    settings.onChange { _, _ -> clientConfig.applyTo(api) }

    onStart {
        api.gl = regionSetting.value
        api.hl = languageSetting.value
        clientConfig.applyTo(api)
        val savedCookie = runCatching { credentials.get("ytm_cookie") }.getOrNull()
        if (!savedCookie.isNullOrBlank()) {
            api.cookie = savedCookie
        }
        // B8: reuse visitorData across sessions; persist it whenever a response mints a new one.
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
    ytmLinks(deps)
}
