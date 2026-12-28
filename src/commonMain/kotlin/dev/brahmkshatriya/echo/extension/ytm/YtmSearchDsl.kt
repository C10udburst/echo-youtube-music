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

internal fun EchoScope<StandardFeedItem>.ytmSearch(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson
    val suggestionPrefs = deps.suggestionPrefs

    search {
        suggestions {
            load { query ->
                if (query.isBlank()) return@load emptyList()
                // Typed-ahead suggestions never carry the account, so they cannot land in
                // the user's YouTube search history.
                val root = api.searchSuggestions(query, anonymous = true)
                // Hide history suggestions the user has deleted client-side.
                suggestionPrefs.filter(parseSearchSuggestions(root))
            }
            delete { item ->
                if (item is QuickSearchItem.Query) {
                    suggestionPrefs.add(item.query)
                }
            }
        }
        feed { query ->
            tabs(
                Tab("all", "All"),
                Tab("songs", "Songs", mapOf("params" to YtmSearchParams.SONGS)),
                Tab("videos", "Videos", mapOf("params" to YtmSearchParams.VIDEOS)),
                Tab("albums", "Albums", mapOf("params" to YtmSearchParams.ALBUMS)),
                Tab("artists", "Artists", mapOf("params" to YtmSearchParams.ARTISTS)),
                Tab("playlists", "Playlists", mapOf("params" to YtmSearchParams.PLAYLISTS)),
            )
            page { tab, cursor ->
                val queryText = query.trim()
                if (cursor == null && queryText.isEmpty()) {
                    // InnerTube answers a query-less search with HTTP 400; an empty box is
                    // "nothing searched yet", so report no results without asking.
                    return@page emptyList<StandardFeedItem>().toFeedPage()
                }
                val root = if (cursor != null) {
                    // Continuation pages name no query; keep them anonymous.
                    api.search(continuation = cursor, anonymous = true)
                } else {
                    // The user explicitly submitted this query, so it may carry the account.
                    val params = tab?.extras?.get("params").orEmpty()
                    cachedJsonObject(cache, cacheJson, "search:$queryText:$params", TTL_SEARCH_MS, api.isAuthenticated) {
                        api.search(query = queryText, params = tab?.extras?.get("params"))
                    }
                }
                parseSearchPage(root)
            }
        }
    }
}


internal object YtmSearchParams {
    const val SONGS = "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D"
    const val VIDEOS = "EgWKAQIQAWoKEAkQChAFEAMQBA%3D%3D"
    const val ALBUMS = "EgWKAQIYAWoKEAkQChAFEAMQBA%3D%3D"
    const val ARTISTS = "EgWKAQIgAWoKEAkQChAFEAMQBA%3D%3D"
    const val PLAYLISTS = "EgWKAQIoAWoKEAkQChAFEAMQBA%3D%3D"
}
