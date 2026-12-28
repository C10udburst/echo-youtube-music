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

internal fun EchoScope<StandardFeedItem>.ytmHome(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    home {
        feed {
            page { tab, cursor ->
                val browseId = tab?.extras?.get("browseId") ?: "FEmusic_home"
                val params = tab?.extras?.get("params")
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    cachedJsonObject(cache, cacheJson, "home:$browseId:${params.orEmpty()}", TTL_HOME_MS, api.isAuthenticated) {
                        api.browse(browseId = browseId, params = params)
                    }
                }
                parseHomePage(root, isFirstPage = tab == null && cursor == null)
            }
        }
    }
}

internal fun EchoScope<StandardFeedItem>.ytmLibrary(deps: YtmDeps) {
    val api = deps.api
    val creds = deps.credentials
    val logger = deps.logger
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    library {
        feed {
            tabs(
                Tab("playlists", "Playlists", mapOf("browseId" to "FEmusic_liked_playlists")),
                Tab("songs", "Liked Songs", mapOf("browseId" to "FEmusic_liked_videos")),
                Tab("albums", "Albums", mapOf("browseId" to "FEmusic_liked_albums")),
                Tab("artists", "Artists", mapOf("browseId" to "FEmusic_library_corpus_track_artists")),
                Tab("subscriptions", "Subscriptions", mapOf("browseId" to "FEmusic_library_corpus_artists")),
                Tab("uploads", "Uploads", mapOf("browseId" to "FEmusic_library_privately_owned_releases")),
                Tab("history", "History", mapOf("browseId" to "FEmusic_history")),
                Tab("moods", "Moods & Genres", mapOf("browseId" to "FEmusic_moods_and_genres")),
            )
            page { tab, cursor ->
                // PLAN C10: friendly sign-in prompt instead of a raw error for guests.
                if (!api.isAuthenticated) {
                    throw EchoError.LoginRequired.asException(
                        "Sign in to YouTube Music to see your library, liked songs, and playlists.",
                    )
                }
                // PLAN C3: if the cookie no longer maps to an account, clear it so
                // the next action offers a fresh sign-in (throttled to one probe).
                @OptIn(ExperimentalTime::class)
                val nowMs = Clock.System.now().toEpochMilliseconds()
                if (nowMs - deps.lastSessionCheckMs > SESSION_CHECK_INTERVAL_MS) {
                    deps.lastSessionCheckMs = nowMs
                    verifyYtmSession(api, creds, logger)
                }
                val browseId = tab?.extras?.get("browseId") ?: "FEmusic_liked_playlists"
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    cachedJsonObject(cache, cacheJson, "library:$browseId", TTL_LIBRARY_MS, true) {
                        api.browse(browseId = browseId)
                    }
                }
                val page = parseHomePage(root, isFirstPage = false)
                // Reflect like/save state from the library tabs it came from.
                val state = when (tab?.id) {
                    "songs" -> mapOf("liked" to "true", "saved" to "true")
                    "albums", "playlists" -> mapOf("saved" to "true")
                    else -> null
                }
                if (state == null) page else page.copy(items = page.items.map { it.withExtraState(state) })
            }
        }
    }
}

internal fun EchoScope<StandardFeedItem>.ytmDynamicFeeds(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    feeds {
        feed { ref ->
            page { _, cursor ->
                val browseId = ref.extras["browseId"] ?: ref.id
                // PLAN C10: library/personalized browse ids only work signed in;
                // explain that instead of failing with a raw parse/network error.
                if (browseId.isLibraryScoped() && !api.isAuthenticated) {
                    throw EchoError.LoginRequired.asException(
                        "Sign in to YouTube Music to view \"${ref.title ?: browseId}\".",
                    )
                }
                val params = ref.extras["params"]
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    cachedJsonObject(cache, cacheJson, "feed:$browseId:${params.orEmpty()}", TTL_BROWSE_MS, api.isAuthenticated) {
                        api.browse(browseId = browseId, params = params)
                    }
                }
                parseHomePage(root, isFirstPage = false)
            }
        }
    }
}

