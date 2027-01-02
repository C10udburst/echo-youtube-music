package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoScope
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.FeedButtons
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.toFeedPage
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

internal const val TAB_HOME_ALL_ID = "all"
internal const val HOME_INITIAL_MIN_SHELVES = 5

internal fun buildHomeTabs(chipTabs: List<Tab>): List<Tab> = buildList {
    add(Tab(TAB_HOME_ALL_ID, "All", mapOf("browseId" to "FEmusic_home")))
    addAll(chipTabs)
}

/**
 * `FEmusic_home` page 1 typically returns only 2–3 shelves; music.youtube.com immediately follows
 * its first continuation so ~6 shelves fill the initial viewport. Eagerly fetches one continuation
 * page when page 1 has fewer than [minShelves] shelves, keeping any failures non-fatal.
 */
internal suspend fun hydrateInitialHomePage(
    firstPage: FeedPage<FeedItem>,
    minShelves: Int = HOME_INITIAL_MIN_SHELVES,
    fetchContinuation: suspend (String) -> JsonObject,
): FeedPage<FeedItem> {
    val token = firstPage.nextCursor
    if (firstPage.items.size >= minShelves || token.isNullOrBlank()) return firstPage
    val contRoot = try {
        fetchContinuation(token)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return firstPage
    }
    val nextPage = try {
        parseHomePage(contRoot, isFirstPage = false)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return firstPage
    }
    if (nextPage.items.isEmpty()) return firstPage.copy(nextCursor = nextPage.nextCursor)
    val seenIds = firstPage.items.mapTo(HashSet()) { it.id }
    val merged = firstPage.items + nextPage.items.filter { seenIds.add(it.id) }
    return firstPage.copy(
        items = merged,
        nextCursor = nextPage.nextCursor,
    )
}

internal fun EchoScope.ytmHome(deps: YtmDeps) {
    val api = deps.api
    val accounts = deps.accounts
    val logger = deps.logger
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    home {
        feed {
            tabs {
                if (api.isAuthenticated) {
                    val nowMs = nowEpochMs()
                    if (nowMs - deps.lastSessionCheckMs > SESSION_CHECK_INTERVAL_MS) {
                        deps.lastSessionCheckMs = nowMs
                        refreshAccountSubscriptionStatus(api, accounts, logger)
                    }
                }
                val root = cachedRawJsonObject(
                    cache, cacheJson, "home:FEmusic_home:", TTL_HOME_MS, api.isAuthenticated,
                ) {
                    api.browseRaw(browseId = "FEmusic_home")
                }
                deps.pendingHomeRoot = root
                val chips = try {
                    extractBrowseTabs(root)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                buildHomeTabs(chips)
            }
            page { tab, cursor ->
                loadHomePage(deps, tab, cursor)
            }
        }
    }
}

private suspend fun loadHomePage(
    deps: YtmDeps,
    tab: Tab?,
    cursor: String?,
): FeedPage<FeedItem> {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson
    val browseId = tab?.extras?.get("browseId") ?: "FEmusic_home"
    val params = tab?.extras?.get("params")
    val isDefaultHome = cursor == null && (tab == null || tab.id == TAB_HOME_ALL_ID) && params.isNullOrBlank()
    val root = when {
        cursor != null -> api.browse(continuation = cursor)
        isDefaultHome && deps.pendingHomeRoot != null -> {
            val pending = deps.pendingHomeRoot!!
            deps.pendingHomeRoot = null
            pending
        }
        else -> cachedRawJsonObject(
            cache, cacheJson, "home:$browseId:${params.orEmpty()}", TTL_HOME_MS, api.isAuthenticated,
        ) {
            api.browseRaw(browseId = browseId, params = params)
        }
    }
    // Tabs are provided up front by tabs { ... }; keep page.tabs null so switching chips
    // never clobbers the top chip bar. On continuation EOF YouTube may return a bare
    // responseContext with no contents envelope; finish pagination cleanly.
    if (cursor != null && !hasTrackListEnvelope(root)) {
        return emptyList<FeedItem>().toFeedPage(nextCursor = null)
    }
    val page = parseHomePage(root, isFirstPage = false)
    if (cursor != null || browseId != "FEmusic_home") return page
    return hydrateInitialHomePage(page) { cont ->
        cachedRawJsonObject(
            cache, cacheJson, "home-cont:$browseId:${params.orEmpty()}:$cont",
            TTL_HOME_MS, api.isAuthenticated,
        ) {
            api.browseRaw(continuation = cont)
        }
    }
}

internal fun EchoScope.ytmLibrary(deps: YtmDeps) {
    val api = deps.api
    val accounts = deps.accounts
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
                val browseId = tab?.extras?.get("browseId") ?: "FEmusic_liked_playlists"
                // Moods & Genres is public; every personal library tab requires sign-in.
                if (browseId.isLibraryScoped() && !api.isAuthenticated) {
                    throw EchoError.LoginRequired.asException(
                        "Sign in to YouTube Music to see your library, liked songs, and playlists.",
                    )
                }
                if (api.isAuthenticated) {
                    // If the cookie no longer maps to an account, clear it so
                    // the next action offers a fresh sign-in (throttled to one probe).
                    val nowMs = nowEpochMs()
                    if (nowMs - deps.lastSessionCheckMs > SESSION_CHECK_INTERVAL_MS) {
                        deps.lastSessionCheckMs = nowMs
                        verifyYtmSession(api, accounts, logger)
                    }
                }
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    cachedRawJsonObject(cache, cacheJson, "library:$browseId", TTL_LIBRARY_MS, api.isAuthenticated) {
                        api.browseRaw(browseId = browseId)
                    }
                }
                val page = parseBrowseFeedPage(root)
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

internal fun EchoScope.ytmDynamicFeeds(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    feeds {
        feed { ref ->
            page { _, cursor ->
                val browseId = ref.extras["browseId"] ?: ref.id
                // Library/personalized browse ids only work signed in;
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
                    cachedRawJsonObject(
                        cache, cacheJson, "feed:$browseId:${params.orEmpty()}", TTL_BROWSE_MS, api.isAuthenticated,
                    ) {
                        api.browseRaw(browseId = browseId, params = params)
                    }
                }
                val preferWide = ref.extras["preferWide"] == "true"
                parseBrowseFeedPage(root, preferWideVideos = preferWide)
            }
        }
    }
}

/**
 * Parses a browse response that may be either a single-column feed page (Home, Explore, Charts,
 * Moods & Genres, New Releases, Artist Discography) or a playlist/track shelf page (either
 * two-column or single-column `musicPlaylistShelfRenderer`, such as "More" on Explore's Trending,
 * Artist's "Top songs" / "Videos", or Liked Songs).
 */
internal fun parseBrowseFeedPage(
    root: JsonObject,
    preferWideVideos: Boolean = false,
) = if (isTwoColumnTrackListResponse(root)) {
    val trackPage = parseListTracks(root)
    val mapped = if (preferWideVideos) {
        trackPage.mapItems { track ->
            val adjusted = if (track.type == Track.Type.VideoSong) {
                track.copy(type = Track.Type.HorizontalVideo)
            } else {
                track
            }
            FeedItem.Media(adjusted)
        }
    } else {
        trackPage.mapItems(FeedItem::Media)
    }
    mapped.copy(buttons = FeedButtons(showPlayAndShuffle = true))
} else {
    parseHomePage(root, isFirstPage = false)
}

internal fun isTwoColumnTrackListResponse(root: JsonObject): Boolean {
    if (root.obj("contents")?.containsKey("twoColumnBrowseResultsRenderer") == true) return true
    if (root.obj("continuationContents")?.containsKey("musicPlaylistShelfContinuation") == true) return true
    if (root.obj("continuationContents")?.containsKey("musicShelfContinuation") == true) return true
    if (hasSingleColumnPlaylistShelf(root)) return true
    val actions = root.arr("onResponseReceivedActions") ?: root.arr("onResponseReceivedEndpoints")
    if (actions != null) {
        val contItems = actions.firstNotNullOfOrNull { el ->
            el.asObj()?.obj("appendContinuationItemsAction")?.arr("continuationItems")
        }
        val first = contItems?.firstOrNull()?.asObj()
        if (first == null ||
            first.containsKey("musicResponsiveListItemRenderer") ||
            first.containsKey("musicMultiRowListItemRenderer")
        ) {
            return true
        }
    }
    return false
}

private fun hasSingleColumnPlaylistShelf(root: JsonObject): Boolean {
    val tabs = root.obj("contents")
        ?.obj("singleColumnBrowseResultsRenderer")
        ?.arr("tabs") ?: return false
    val selected = tabs.firstOrNull { it.asObj()?.obj("tabRenderer")?.bool("selected") == true }
        ?.asObj()?.obj("tabRenderer")
        ?: tabs.firstOrNull()?.asObj()?.obj("tabRenderer")
        ?: return false
    val contents = selected.obj("content")?.obj("sectionListRenderer")?.arr("contents") ?: return false
    return contents.any { it.asObj()?.containsKey("musicPlaylistShelfRenderer") == true }
}


