package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoScope
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.toFeedPage
import kotlinx.coroutines.CancellationException

internal fun EchoScope.ytmAlbums(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    albums {
        load { partial ->
            val root = cachedJsonObject(cache, cacheJson, "album:${partial.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                api.browse(browseId = partial.id)
            }
            val album = parseAlbumHeader(
                partial.id, root, partial.title,
                fallbackCover = partial.cover,
                cookie = api.cookie,
            )
            // Header artists carry no avatars in the browse response; fetch them so the
            // album screen shows real pictures instead of placeholders.
            album.copy(artists = hydrateArtistCovers(api, cache, album.artists))
        }
        tracks { a, cursor ->
            val root = if (cursor != null) {
                api.browse(continuation = cursor)
            } else {
                // "album:" is the canonical browse cache key; shares load's response.
                cachedJsonObjectIf(
                    cache, cacheJson, "album:${a.id}", TTL_BROWSE_MS, api.isAuthenticated,
                    { parseListTracks(it).items.isNotEmpty() },
                ) {
                    api.browse(browseId = a.id)
                }
            }
            parseListTracks(root, parentAlbum = a)
        }
        feed { a ->
            // Real site secondary shelves (Other versions, Releases for you) as default tab,
            // alongside radio-seeded recommendations and artist-scoped searches.
            tabs(
                Tab("related", "Related"),
                Tab("recommended", "Recommended"),
                Tab("more_artist", "More by Artist"),
                Tab("similar_albums", "Similar Albums"),
            )
            page { tab, cursor ->
                suspend fun loadRecommendedPage(nextCursor: String?): FeedPage<FeedItem> {
                    val seed = albumRadioSeed(api, a, cache, cacheJson)
                    val playlistId = seed.first
                    val seedVideoId = seed.second
                    val root = if (nextCursor != null) {
                        api.next(continuation = nextCursor)
                    } else {
                        api.next(videoId = seedVideoId, playlistId = playlistId)
                    }
                    val page = parseWatchNextTracks(root)
                    return if (page.items.isEmpty()) {
                        emptyList<FeedItem>().toFeedPage(nextCursor = page.nextCursor)
                    } else {
                        listOf(
                            FeedItem.TrackList(
                                id = "recommended:${a.id}",
                                title = "Recommended",
                                layout = FeedItem.Layout.Grid,
                                tracks = page.items,
                            ),
                        ).toFeedPage(nextCursor = page.nextCursor)
                    }
                }

                when (tab?.id) {
                    "more_artist", "similar_albums" -> {
                        val artistName = a.artists.firstOrNull()?.name
                        if (artistName.isNullOrBlank()) {
                            return@page emptyList<FeedItem>().toFeedPage()
                        }
                        val params = if (tab.id == "more_artist") {
                            YtmSearchParams.SONGS
                        } else {
                            YtmSearchParams.ALBUMS
                        }
                        val root = if (cursor != null) {
                            api.search(continuation = cursor)
                        } else {
                            cachedJsonObject(
                                cache, cacheJson, "album-search:${tab.id}:$artistName", TTL_SEARCH_MS, api.isAuthenticated,
                            ) {
                                api.search(query = artistName, params = params)
                            }
                        }
                        val searchPage = parseSearchPage(root)
                        if (tab.id == "similar_albums") {
                            // Drop the album the user is already looking at.
                            searchPage.copy(
                                items = searchPage.items.filterNot {
                                    (it as? FeedItem.Media)?.item?.id == a.id
                                },
                            )
                        } else {
                            searchPage
                        }
                    }
                    "recommended" -> loadRecommendedPage(cursor)
                    else -> {
                        if (cursor != null) {
                            return@page parseRelatedBrowsePage(api.browse(continuation = cursor))
                        }
                        val albumRoot = cachedJsonObject(
                            cache, cacheJson, "album:${a.id}", TTL_BROWSE_MS, api.isAuthenticated,
                        ) {
                            api.browse(browseId = a.id)
                        }
                        val shelves = parseSecondaryBrowseShelves(albumRoot)
                        val cont = extractSecondaryContinuation(albumRoot)
                        if (shelves.isNotEmpty()) {
                            return@page shelves.toFeedPage(nextCursor = cont)
                        }
                        if (!cont.isNullOrBlank()) {
                            val relPage = try {
                                val relRoot = cachedJsonObject(
                                    cache, cacheJson, "album-related:${a.id}",
                                    TTL_BROWSE_MS, api.isAuthenticated,
                                ) {
                                    api.browse(continuation = cont)
                                }
                                parseRelatedBrowsePage(relRoot)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                            if (relPage != null && relPage.items.isNotEmpty()) {
                                return@page relPage
                            }
                        }
                        loadRecommendedPage(null)
                    }
                }
            }
        }
    }
}

internal fun EchoScope.ytmArtists(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    artists {
        load { partial ->
            val root = cachedJsonObject(cache, cacheJson, "artist:${partial.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                api.browse(browseId = partial.id)
            }
            parseArtistHeader(
                partial.id, root, partial.name,
                fallbackCover = partial.cover,
                cookie = api.cookie,
            )
        }
        feed { ar ->
            page { _, cursor ->
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    // Shares the canonical "artist:" cache key with artists { load }.
                    cachedJsonObject(cache, cacheJson, "artist:${ar.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                        api.browse(browseId = ar.id)
                    }
                }
                parseArtistFeed(root)
            }
        }
    }
}

internal fun EchoScope.ytmPlaylists(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    suspend fun browsePlaylistSafe(rawId: String): kotlinx.serialization.json.JsonObject {
        val browseId = normalizePlaylistBrowseId(rawId)
        return try {
            api.browse(browseId = browseId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Bare PL... / RDCLAK... playlist IDs (e.g. from deep links) need a VL prefix for /browse.
            if (!browseId.startsWith("VL") && !browseId.startsWith("MPREb_") && !browseId.startsWith("MPSPPL")) {
                api.browse(browseId = "VL$browseId")
            } else {
                throw e
            }
        }
    }

    playlists {
        load { partial ->
            if (partial.extras["isWatchPlaylist"] == "true" || isWatchOnlyPlaylistId(partial.id)) {
                return@load partial.copy(
                    actions = partial.actions.ifEmpty { defaultContainerActions },
                )
            }
            val browseId = normalizePlaylistBrowseId(partial.id)
            // "playlist:" is the canonical browse cache key; only cache responses that actually
            // carry content so watch-only mixes never poison playlist track lookups.
            val root = cachedJsonObjectIf(
                cache, cacheJson, "playlist:$browseId", TTL_BROWSE_MS, api.isAuthenticated,
                { hasTrackListEnvelope(it) },
            ) {
                browsePlaylistSafe(partial.id)
            }
            val playlist = parsePlaylistHeader(
                id = partial.id,
                root = root,
                fallbackTitle = partial.title,
                fallbackCover = partial.cover,
                fallbackSubtitle = partial.subtitle,
                cookie = api.cookie,
            )
            playlist.copy(
                artists = hydrateArtistCovers(api, cache, playlist.artists),
                extras = partial.extras + playlist.extras,
            )
        }
        tracks { pl, cursor ->
            if (cursor != null) {
                if (cursor.startsWith("next:")) {
                    return@tracks parseWatchNextTracks(api.next(continuation = cursor.removePrefix("next:")))
                        .let { p -> p.copy(nextCursor = p.nextCursor?.let { "next:$it" }) }
                }
                val page = parseListTracks(api.browse(continuation = cursor))
                return@tracks YtmPagination.fetchPlaylistPageAhead({ token -> api.browse(continuation = token) }, page)
            }
            if (pl.extras["isWatchPlaylist"] == "true" || isWatchOnlyPlaylistId(pl.id)) {
                val nextRoot = api.next(
                    playlistId = pl.id.removePrefix("VL"),
                    params = pl.extras["radioParams"],
                )
                return@tracks parseWatchNextTracks(nextRoot)
                    .let { p -> p.copy(nextCursor = p.nextCursor?.let { "next:$it" }) }
            }
            val browseId = normalizePlaylistBrowseId(pl.id)
            val root = cachedJsonObjectIf(
                cache, cacheJson, "playlist:$browseId", TTL_BROWSE_MS, api.isAuthenticated,
                { hasTrackListEnvelope(it) && parseListTracks(it).items.isNotEmpty() },
            ) {
                browsePlaylistSafe(pl.id)
            }
            // Some personalized mixes / album playlists answer /browse with HTTP 200 and no
            // contents envelope; fall back cleanly to /youtubei/v1/next instead of throwing.
            if (!hasTrackListEnvelope(root)) {
                val nextRoot = api.next(
                    playlistId = pl.id.removePrefix("VL"),
                    params = pl.extras["radioParams"],
                )
                return@tracks parseWatchNextTracks(nextRoot)
                    .let { p -> p.copy(nextCursor = p.nextCursor?.let { "next:$it" }) }
            }
            val page = parseListTracks(root)
            // Jump several pages ahead in one call where the token shape allows it.
            YtmPagination.fetchPlaylistPageAhead({ token -> api.browse(continuation = token) }, page)
        }
        feed { pl ->
            // Real site "Related playlists" continuation as default tab, alongside RDAMPL
            // radio "Suggestions" minus tracks the playlist already contains.
            tabs(
                Tab("related", "Related"),
                Tab("suggestions", "Suggestions"),
            )
            page { tab, cursor ->
                val browseId = normalizePlaylistBrowseId(pl.id)

                suspend fun loadSuggestionsPage(nextCursor: String?): FeedPage<FeedItem> {
                    val playlistId = radioMixId("RDAMPL", pl.id)
                    val root = if (nextCursor != null) {
                        api.next(continuation = nextCursor)
                    } else {
                        api.next(playlistId = playlistId)
                    }
                    val page = parseWatchNextTracks(root)
                    val ownedIds = if (nextCursor == null && !isWatchOnlyPlaylistId(pl.id)) {
                        val ownedRoot = try {
                            cachedJsonObjectIf(
                                cache, cacheJson, "playlist:$browseId", TTL_BROWSE_MS, api.isAuthenticated,
                                { hasTrackListEnvelope(it) },
                            ) {
                                browsePlaylistSafe(pl.id)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        if (ownedRoot != null && hasTrackListEnvelope(ownedRoot)) {
                            parseListTracks(ownedRoot).items.map { it.id }.toSet()
                        } else {
                            emptySet()
                        }
                    } else {
                        emptySet()
                    }
                    val items = page.items.filterNot { it.id in ownedIds }
                    return if (items.isEmpty()) {
                        emptyList<FeedItem>().toFeedPage(nextCursor = page.nextCursor)
                    } else {
                        listOf(
                            FeedItem.TrackList(
                                id = "suggestions:${pl.id}",
                                title = "Suggestions",
                                layout = FeedItem.Layout.Grid,
                                tracks = items,
                            ),
                        ).toFeedPage(nextCursor = page.nextCursor)
                    }
                }

                if (tab?.id == "suggestions" || isWatchOnlyPlaylistId(pl.id)) {
                    return@page loadSuggestionsPage(cursor)
                }
                if (cursor != null) {
                    return@page parseRelatedBrowsePage(api.browse(continuation = cursor))
                }
                val plRoot = try {
                    cachedJsonObjectIf(
                        cache, cacheJson, "playlist:$browseId", TTL_BROWSE_MS, api.isAuthenticated,
                        { hasTrackListEnvelope(it) },
                    ) {
                        browsePlaylistSafe(pl.id)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (plRoot != null && hasTrackListEnvelope(plRoot)) {
                    val inlineShelves = parseSecondaryBrowseShelves(plRoot)
                    val cont = extractSecondaryContinuation(plRoot)
                    if (inlineShelves.isNotEmpty()) {
                        return@page inlineShelves.toFeedPage(nextCursor = cont)
                    }
                    if (!cont.isNullOrBlank()) {
                        val relPage = try {
                            val relRoot = cachedJsonObject(
                                cache, cacheJson, "playlist-related:$browseId",
                                TTL_BROWSE_MS, api.isAuthenticated,
                            ) {
                                api.browse(continuation = cont)
                            }
                            parseRelatedBrowsePage(relRoot)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        if (relPage != null && relPage.items.isNotEmpty()) {
                            return@page relPage
                        }
                    }
                }
                loadSuggestionsPage(null)
            }
        }
    }
}

