package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoScope
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.QuickSearchItem
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.toFeedPage

private val SEARCH_TABS = listOf(
    Tab("all", "All"),
    Tab("songs", "Songs", mapOf("params" to YtmSearchParams.SONGS)),
    Tab("videos", "Videos", mapOf("params" to YtmSearchParams.VIDEOS)),
    Tab("albums", "Albums", mapOf("params" to YtmSearchParams.ALBUMS)),
    Tab("artists", "Artists", mapOf("params" to YtmSearchParams.ARTISTS)),
    Tab("featured_playlists", "Featured playlists", mapOf("params" to YtmSearchParams.FEATURED_PLAYLISTS)),
    Tab("community_playlists", "Community playlists", mapOf("params" to YtmSearchParams.COMMUNITY_PLAYLISTS)),
    Tab("podcasts", "Podcasts", mapOf("params" to YtmSearchParams.PODCASTS)),
    Tab("episodes", "Episodes", mapOf("params" to YtmSearchParams.EPISODES)),
)

internal fun EchoScope.ytmSearch(deps: YtmDeps) {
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
            tabs {
                if (query.trim().isEmpty()) emptyList() else SEARCH_TABS
            }
            page { tab, cursor ->
                val queryText = query.trim()
                if (queryText.isEmpty()) {
                    // Empty search shows YouTube Music's Explore page (`FEmusic_explore`),
                    // matching music.youtube.com/explore.
                    val root = if (cursor != null) {
                        api.browse(continuation = cursor)
                    } else {
                        cachedJsonObject(
                            cache, cacheJson, "explore:FEmusic_explore", TTL_HOME_MS, api.isAuthenticated,
                        ) {
                            api.browse(browseId = "FEmusic_explore")
                        }
                    }
                    if (cursor != null && !hasTrackListEnvelope(root)) {
                        return@page emptyList<FeedItem>().toFeedPage(nextCursor = null)
                    }
                    return@page parseBrowseFeedPage(root)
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
    const val FEATURED_PLAYLISTS = "EgeKAQQoADgBahIQBRAOEAMQCRAKEAQQFRAQEBE%3D"
    const val COMMUNITY_PLAYLISTS = "EgeKAQQoAEABahIQBRAOEAMQCRAKEAQQFRAQEBE%3D"
    const val PODCASTS = "EgWKAQJQAWoSEAUQDhADEAkQChAEEBUQEBAR"
    const val EPISODES = "EgWKAQJIAWoSEAUQDhADEAkQChAEEBUQEBAR"
}
