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

internal fun EchoScope<StandardFeedItem>.ytmAlbums(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    albums {
        load { partial ->
            val root = cachedJsonObject(cache, cacheJson, "album:${partial.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                api.browse(browseId = partial.id)
            }
            val album = parseAlbumHeader(partial.id, root, partial.title)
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
            // Album-screen tabs — radio-seeded recommendations plus artist-scoped
            // searches (limusic more_songs()/more_cards() equivalents).
            tabs(
                Tab("recommended", "Recommended"),
                Tab("more_artist", "More by Artist"),
                Tab("similar_albums", "Similar Albums"),
            )
            page { tab, cursor ->
                when (tab?.id) {
                    "more_artist", "similar_albums" -> {
                        val artistName = a.artists.firstOrNull()?.name
                        if (artistName.isNullOrBlank()) {
                            return@page emptyList<StandardFeedItem>().toFeedPage()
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
                                    (it as? StandardFeedItem.Media)?.item?.id == a.id
                                },
                            )
                        } else {
                            searchPage
                        }
                    }
                    else -> {
                        // "Recommended": seed the album radio (RDAMPL over the album's audio
                        // playlist) and serve watch-next tracks, paginated by continuation.
                        val (playlistId, seedVideoId) = albumRadioSeed(api, a)
                        val root = if (cursor != null) {
                            api.next(continuation = cursor)
                        } else {
                            api.next(videoId = seedVideoId, playlistId = playlistId)
                        }
                        val page = parseWatchNextTracks(root)
                        if (page.items.isEmpty()) {
                            emptyList<StandardFeedItem>().toFeedPage(nextCursor = page.nextCursor)
                        } else {
                            listOf(
                                StandardFeedItem.TrackList(
                                    id = "recommended:${a.id}",
                                    title = "Recommended",
                                    tracks = page.items,
                                )
                            ).toFeedPage(nextCursor = page.nextCursor)
                        }
                    }
                }
            }
        }
    }
}

internal fun EchoScope<StandardFeedItem>.ytmArtists(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    artists {
        load { partial ->
            val root = cachedJsonObject(cache, cacheJson, "artist:${partial.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                api.browse(browseId = partial.id)
            }
            parseArtistHeader(partial.id, root, partial.name)
        }
        feed { ar ->
            page { _, cursor ->
                val root = if (cursor != null) {
                    api.browse(continuation = cursor)
                } else {
                    cachedJsonObject(cache, cacheJson, "artist-feed:${ar.id}", TTL_BROWSE_MS, api.isAuthenticated) {
                        api.browse(browseId = ar.id)
                    }
                }
                parseArtistFeed(root)
            }
        }
    }
}

internal fun EchoScope<StandardFeedItem>.ytmPlaylists(deps: YtmDeps) {
    val api = deps.api
    val cache = deps.cache
    val cacheJson = deps.cacheJson

    playlists {
        load { partial ->
            val browseId = normalizePlaylistBrowseId(partial.id)
            // "playlist:" is the canonical browse cache key; tracks/suggestions share it.
            val root = cachedJsonObject(cache, cacheJson, "playlist:$browseId", TTL_BROWSE_MS, api.isAuthenticated) {
                api.browse(browseId = browseId)
            }
            val playlist = parsePlaylistHeader(partial.id, root, partial.title)
            playlist.copy(artists = hydrateArtistCovers(api, cache, playlist.artists))
        }
        tracks { pl, cursor ->
            val root = if (cursor != null) {
                api.browse(continuation = cursor)
            } else {
                val browseId = normalizePlaylistBrowseId(pl.id)
                cachedJsonObjectIf(
                    cache, cacheJson, "playlist:$browseId", TTL_BROWSE_MS, api.isAuthenticated,
                    { parseListTracks(it).items.isNotEmpty() },
                ) {
                    api.browse(browseId = browseId)
                }
            }
            val page = parseListTracks(root)
            // Jump several pages ahead in one call where the token shape allows it.
            YtmPagination.fetchPlaylistPageAhead({ token -> api.browse(continuation = token) }, page)
        }
        feed { pl ->
            // "Suggestions" mirrors limusic's playlist_suggestions() radio fallback —
            // an RDAMPL radio over the playlist, minus tracks the playlist already contains.
            tabs(Tab("suggestions", "Suggestions"))
            page { _, cursor ->
                val playlistId = radioMixId("RDAMPL", pl.id)
                val root = if (cursor != null) {
                    api.next(continuation = cursor)
                } else {
                    api.next(playlistId = playlistId)
                }
                val page = parseWatchNextTracks(root)
                val ownedIds = if (cursor == null) {
                    val browseId = normalizePlaylistBrowseId(pl.id)
                    val ownedRoot = cachedJsonObject(
                        cache, cacheJson, "playlist:$browseId", TTL_BROWSE_MS, api.isAuthenticated,
                    ) {
                        api.browse(browseId = browseId)
                    }
                    parseListTracks(ownedRoot).items.map { it.id }.toSet()
                } else {
                    emptySet()
                }
                val items = page.items.filterNot { it.id in ownedIds }
                if (items.isEmpty()) {
                    emptyList<StandardFeedItem>().toFeedPage(nextCursor = page.nextCursor)
                } else {
                    listOf(
                        StandardFeedItem.TrackList(
                            id = "suggestions:${pl.id}",
                            title = "Suggestions",
                            tracks = items,
                        )
                    ).toFeedPage(nextCursor = page.nextCursor)
                }
            }
        }
    }
}

