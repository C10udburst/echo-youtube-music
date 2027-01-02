package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoScope
import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.MediaCardStyle
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.SectionLayout
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toSection
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private suspend fun loadSecondaryRelatedShelves(
    root: JsonObject,
    cacheKey: String,
    api: InnerTubeClient,
    cache: YtmResponseCache,
    cacheJson: Json,
): FeedPage<FeedItem>? {
    val shelves = parseSecondaryBrowseShelves(root)
    val cont = extractSecondaryContinuation(root)
    if (shelves.isNotEmpty()) {
        return shelves.toFeedPage(nextCursor = cont)
    }
    if (cont.isNullOrBlank()) return null
    val relPage = try {
        val relRoot = cachedRawJsonObject(
            cache, cacheJson, cacheKey, TTL_BROWSE_MS, api.isAuthenticated,
        ) {
            api.browseRaw(continuation = cont)
        }
        parseRelatedBrowsePage(relRoot)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    return relPage?.takeIf { it.items.isNotEmpty() }
}

internal fun EchoScope.ytmAlbums(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    albums {
        load { partial ->
            val root = cachedRawJsonObject(cache, cacheJson, "album:${partial.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                api.browseRaw(browseId = partial.id)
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
                cachedRawJsonObjectIf(
                    cache, cacheJson, "album:${a.id}", TTL_BROWSE_MS, api.isAuthenticated,
                    { parseListTracks(it).items.isNotEmpty() },
                ) {
                    api.browseRaw(browseId = a.id)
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
                loadAlbumFeedPage(deps, a, tab, cursor)
            }
        }
    }
}

private suspend fun loadAlbumRecommendedPage(
    deps: YtmDeps,
    album: Album,
    nextCursor: String?,
): FeedPage<FeedItem> {
    val api = deps.api
    val seed = albumRadioSeed(api, album, deps.cache, deps.cacheJson)
    val root = if (nextCursor != null) {
        api.next(continuation = nextCursor)
    } else {
        api.next(videoId = seed.second, playlistId = seed.first)
    }
    val page = parseWatchNextTracks(root)
    return if (page.items.isEmpty()) {
        emptyList<FeedItem>().toFeedPage(nextCursor = page.nextCursor)
    } else {
        listOf(
            page.items.toSection(
                id = "recommended:${album.id}",
                title = "Recommended",
                style = MediaCardStyle.Row,
                layout = SectionLayout.Vertical,
            ),
        ).toFeedPage(nextCursor = page.nextCursor)
    }
}

private suspend fun loadAlbumFeedPage(
    deps: YtmDeps,
    album: Album,
    tab: Tab?,
    cursor: String?,
): FeedPage<FeedItem> {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson
    return when (tab?.id) {
        "more_artist", "similar_albums" -> {
            val artistName = album.artists.firstOrNull()?.name
            if (artistName.isNullOrBlank()) {
                return emptyList<FeedItem>().toFeedPage()
            }
            val params = if (tab.id == "more_artist") YtmSearchParams.SONGS else YtmSearchParams.ALBUMS
            val root = if (cursor != null) {
                api.search(continuation = cursor)
            } else {
                cachedRawJsonObject(
                    cache, cacheJson, "album-search:${tab.id}:$artistName", TTL_SEARCH_MS, api.isAuthenticated,
                ) {
                    api.searchRaw(query = artistName, params = params)
                }
            }
            val searchPage = parseSearchPage(root)
            if (tab.id == "similar_albums") {
                // Drop the album the user is already looking at.
                searchPage.copy(
                    items = searchPage.items.filterNot { (it as? FeedItem.Media)?.item?.id == album.id },
                )
            } else {
                searchPage
            }
        }
        "recommended" -> loadAlbumRecommendedPage(deps, album, cursor)
        else -> {
            if (cursor != null) {
                return parseRelatedBrowsePage(api.browse(continuation = cursor))
            }
            val albumRoot = cachedRawJsonObject(
                cache, cacheJson, "album:${album.id}", TTL_BROWSE_MS, api.isAuthenticated,
            ) {
                api.browseRaw(browseId = album.id)
            }
            loadSecondaryRelatedShelves(
                root = albumRoot,
                cacheKey = "album-related:${album.id}",
                api = api,
                cache = cache,
                cacheJson = cacheJson,
            ) ?: loadAlbumRecommendedPage(deps, album, null)
        }
    }
}

private fun extractOwnedTrackIds(ownedRoot: JsonObject?): Set<String> =
    if (ownedRoot != null && hasTrackListEnvelope(ownedRoot)) {
        parseListTracks(ownedRoot).items.map { it.id }.toSet()
    } else {
        emptySet()
    }

internal fun EchoScope.ytmArtists(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    artists {
        load { partial ->
            val root = cachedRawJsonObject(cache, cacheJson, "artist:${partial.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                api.browseRaw(browseId = partial.id)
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
                    cachedRawJsonObject(cache, cacheJson, "artist:${ar.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                        api.browseRaw(browseId = ar.id)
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

    suspend fun browsePlaylistSafeRaw(rawId: String): YtmRawJson {
        val browseId = normalizePlaylistBrowseId(rawId)
        return try {
            api.browseRaw(browseId = browseId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Bare PL... / RDCLAK... playlist IDs (e.g. from deep links) need a VL prefix for /browse.
            if (!browseId.startsWith("VL") && !browseId.startsWith("MPREb_") && !browseId.startsWith("MPSPPL")) {
                api.browseRaw(browseId = "VL$browseId")
            } else {
                throw e
            }
        }
    }

    suspend fun fetchCachedPlaylistRootOrNull(pl: Playlist): JsonObject? {
        val browseId = normalizePlaylistBrowseId(pl.id)
        return try {
            cachedRawJsonObjectIf(
                cache, cacheJson, "playlist:$browseId", TTL_BROWSE_MS, api.isAuthenticated,
                { hasTrackListEnvelope(it) },
            ) {
                browsePlaylistSafeRaw(pl.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun fetchWatchPlaylistTracks(pl: Playlist): FeedPage<Track> {
        val nextRoot = api.next(
            playlistId = pl.id.removePrefix("VL"),
            params = pl.extras["radioParams"],
        )
        return parseWatchNextTracks(nextRoot)
            .let { p -> p.copy(nextCursor = p.nextCursor?.let { "next:$it" }) }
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
            val root = cachedRawJsonObjectIf(
                cache, cacheJson, "playlist:$browseId", TTL_BROWSE_MS, api.isAuthenticated,
                { hasTrackListEnvelope(it) },
            ) {
                browsePlaylistSafeRaw(partial.id)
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
                return@tracks fetchWatchPlaylistTracks(pl)
            }
            val browseId = normalizePlaylistBrowseId(pl.id)
            val root = cachedRawJsonObjectIf(
                cache, cacheJson, "playlist:$browseId", TTL_BROWSE_MS, api.isAuthenticated,
                { hasTrackListEnvelope(it) && parseListTracks(it).items.isNotEmpty() },
            ) {
                browsePlaylistSafeRaw(pl.id)
            }
            // Some personalized mixes / album playlists answer /browse with HTTP 200 and no
            // contents envelope; fall back cleanly to /youtubei/v1/next instead of throwing.
            if (!hasTrackListEnvelope(root)) {
                return@tracks fetchWatchPlaylistTracks(pl)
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
                        extractOwnedTrackIds(fetchCachedPlaylistRootOrNull(pl))
                    } else {
                        emptySet()
                    }
                    val items = page.items.filterNot { it.id in ownedIds }
                    return if (items.isEmpty()) {
                        emptyList<FeedItem>().toFeedPage(nextCursor = page.nextCursor)
                    } else {
                        listOf(
                            items.toSection(
                                id = "suggestions:${pl.id}",
                                title = "Suggestions",
                                style = MediaCardStyle.Row,
                                layout = SectionLayout.Vertical,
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
                val plRoot = fetchCachedPlaylistRootOrNull(pl)
                if (plRoot != null && hasTrackListEnvelope(plRoot)) {
                    loadSecondaryRelatedShelves(
                        root = plRoot,
                        cacheKey = "playlist-related:$browseId",
                        api = api,
                        cache = cache,
                        cacheJson = cacheJson,
                    )?.let { return@page it }
                }
                loadSuggestionsPage(null)
            }
        }
    }
}

