package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.Chapter
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.FeedRef
import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.ItemAction
import dev.brahmkshatriya.echo.models.Lyrics
import dev.brahmkshatriya.echo.models.MediaItem
import dev.brahmkshatriya.echo.models.PartialDate
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.QuickSearchItem
import dev.brahmkshatriya.echo.models.SkipBehavior
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.album
import dev.brahmkshatriya.echo.models.artist
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.playlist
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toImageSource
import dev.brahmkshatriya.echo.models.track
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull


/**
 * The next-page continuation token from a browse/search/next response, preferring
 * `nextContinuationData.continuation` over `continuationCommand.token`. Also understands
 * the `appendContinuationItemsAction` / `reloadContinuationItemsCommand` wrappers.
 */
internal fun extractContinuation(sectionList: JsonObject?): String? {
    if (sectionList == null) return null
    sectionList.arr("continuations")?.firstOrNull()?.asObj()
        ?.obj("nextContinuationData")?.str("continuation")
        ?.takeIf { it.isNotBlank() }
        ?.let { return it }
    sectionList.obj("appendContinuationItemsAction")?.arr("continuations")
        ?.firstOrNull()?.asObj()?.obj("nextContinuationData")?.str("continuation")
        ?.takeIf { it.isNotBlank() }
        ?.let { return it }
    sectionList.obj("reloadContinuationItemsCommand")?.arr("continuations")
        ?.firstOrNull()?.asObj()?.obj("nextContinuationData")?.str("continuation")
        ?.takeIf { it.isNotBlank() }
        ?.let { return it }
    // appendContinuationItemsAction pages carry their rows under continuationItems, not contents.
    (sectionList.arr("contents") ?: sectionList.arr("continuationItems"))?.lastOrNull()?.asObj()
        ?.obj("continuationItemRenderer")?.obj("continuationEndpoint")
        ?.obj("continuationCommand")?.str("token")
        ?.takeIf { it.isNotBlank() }
        ?.let { return it }
    return null
}


/**
 * Throw when a 200 response holds NONE of the content envelopes a parser knows how to
 * read — an unrecognised shape is a real failure, not an empty result. Distinct from a
 * recognised envelope that legitimately contains zero rows, which still returns empty.
 */
internal fun unrecognizedResponse(parser: String, expected: String): Nothing =
    throw EchoError.Custom(
        "unrecognized_response",
        "YouTube Music $parser received an unrecognised response shape; expected $expected",
    ).asException()


internal fun extractBrowseTabs(root: JsonObject): List<Tab> {
    // No browse envelope at all means the response is unrecognised; a recognised page
    // without a chip cloud legitimately has no tabs, so only that case returns empty.
    if (!root.containsKey("contents") && !root.containsKey("continuationContents")) {
        unrecognizedResponse(
            "extractBrowseTabs",
            "a browse response with contents or continuationContents",
        )
    }
    val headerChips = root.obj("contents")
        ?.obj("singleColumnBrowseResultsRenderer")
        ?.arr("tabs")?.firstOrNull()?.asObj()
        ?.obj("tabRenderer")?.obj("content")
        ?.obj("sectionListRenderer")?.obj("header")
        ?.obj("chipCloudRenderer")?.arr("chips")
        ?: return emptyList()

    return headerChips.mapNotNull { chipEl ->
        val chip = chipEl.asObj()?.obj("chipCloudChipRenderer") ?: return@mapNotNull null
        val title = extractText(chip.obj("text")) ?: return@mapNotNull null
        val browseEndpoint = chip.obj("navigationEndpoint")?.obj("browseEndpoint") ?: return@mapNotNull null
        val browseId = browseEndpoint.str("browseId") ?: "FEmusic_home"
        val params = browseEndpoint.str("params")
        val extras = buildMap {
            put("browseId", browseId)
            if (!params.isNullOrBlank()) put("params", params)
        }
        Tab(id = params ?: browseId, title = title, extras = extras)
    }
}


internal fun parseHomePage(root: JsonObject, isFirstPage: Boolean): FeedPage<StandardFeedItem> {
    val sectionList = root.obj("contents")
        ?.obj("singleColumnBrowseResultsRenderer")
        ?.arr("tabs")?.firstOrNull()?.asObj()
        ?.obj("tabRenderer")?.obj("content")
        ?.obj("sectionListRenderer")
        ?: root.obj("continuationContents")?.obj("sectionListContinuation")

    if (sectionList == null) {
        unrecognizedResponse(
            "parseHomePage",
            "contents.singleColumnBrowseResultsRenderer.tabs[].tabRenderer.content."
                + "sectionListRenderer or continuationContents.sectionListContinuation",
        )
    }
    val items = parseSections(sectionList.arr("contents"))
    val continuation = extractContinuation(sectionList)
    val tabs = if (isFirstPage) extractBrowseTabs(root).takeIf { it.isNotEmpty() } else null
    return items.toFeedPage(nextCursor = continuation, tabs = tabs)
}


internal fun parseSearchSuggestions(root: JsonObject): List<QuickSearchItem> {
    val contents = root.arr("contents") ?: return emptyList()
    val results = mutableListOf<QuickSearchItem>()
    for (sectionEl in contents) {
        val section = sectionEl.asObj()?.obj("searchSuggestionsSectionRenderer") ?: continue
        val items = section.arr("contents") ?: continue
        for (itemEl in items) {
            val obj = itemEl.asObj() ?: continue
            obj.obj("searchSuggestionRenderer")?.let { s ->
                val query = extractText(s.obj("suggestion"))
                    ?: s.obj("navigationEndpoint")?.obj("searchEndpoint")?.str("query")
                if (!query.isNullOrBlank()) results += QuickSearchItem.Query(query)
            }
            obj.obj("historySuggestionRenderer")?.let { s ->
                val query = extractText(s.obj("suggestion"))
                    ?: s.obj("navigationEndpoint")?.obj("searchEndpoint")?.str("query")
                if (!query.isNullOrBlank()) results += QuickSearchItem.Query(query, isHistory = true)
            }
            obj.obj("musicResponsiveListItemRenderer")?.let { m ->
                parseResponsiveItem(m)?.let { results += QuickSearchItem.Media(it) }
            }
        }
    }
    return results
}


internal fun parseSearchPage(root: JsonObject): FeedPage<StandardFeedItem> {
    val sectionList = root.obj("contents")
        ?.obj("tabbedSearchResultsRenderer")
        ?.arr("tabs")?.firstOrNull()?.asObj()
        ?.obj("tabRenderer")?.obj("content")
        ?.obj("sectionListRenderer")
        ?: root.obj("continuationContents")?.obj("musicShelfContinuation")
        ?: root.obj("continuationContents")?.obj("sectionListContinuation")

    // An unrecognised search response must not masquerade as "no results"; a search that
    // genuinely has no hits still arrives as a tabbedSearchResultsRenderer envelope.
    if (sectionList == null) {
        unrecognizedResponse(
            "parseSearchPage",
            "contents.tabbedSearchResultsRenderer.tabs[].tabRenderer.content.sectionListRenderer "
                + "or continuationContents.musicShelfContinuation/sectionListContinuation",
        )
    }

    // If continuation was a musicShelfContinuation directly
    if (sectionList.containsKey("contents") && !sectionList.containsKey("header")) {
        val arr = sectionList.arr("contents")
        val first = arr?.firstOrNull()?.asObj()
        if (first != null && first.containsKey("musicResponsiveListItemRenderer")) {
            val mediaItems = arr.mapNotNull {
                it.asObj()?.obj("musicResponsiveListItemRenderer")?.let(::parseResponsiveItem)
                    ?.let(StandardFeedItem::Media)
            }
            return mediaItems.toFeedPage(nextCursor = extractContinuation(sectionList))
        }
    }

    val items = parseSections(sectionList.arr("contents"))
    val continuation = extractContinuation(sectionList)
        ?: sectionList.arr("contents")?.mapNotNull { it.asObj()?.obj("musicShelfRenderer") }
            ?.firstNotNullOfOrNull { extractContinuation(it) }
    return items.toFeedPage(nextCursor = continuation)
}


internal fun parseSections(contents: JsonArray?): List<StandardFeedItem> {
    if (contents == null) return emptyList()
    val result = mutableListOf<StandardFeedItem>()
    for ((index, el) in contents.withIndex()) {
        val obj = el.asObj() ?: continue
        obj.obj("musicCarouselShelfRenderer")?.let { shelf ->
            val title = extractText(
                shelf.obj("header")?.obj("musicCarouselShelfBasicHeaderRenderer")?.obj("title")
            ) ?: return@let
            val shelfItems = shelf.arr("contents")?.mapNotNull { itemEl ->
                val itemObj = itemEl.asObj() ?: return@mapNotNull null
                itemObj.obj("musicTwoRowItemRenderer")?.let(::parseTwoRowItem)
                    ?: itemObj.obj("musicResponsiveListItemRenderer")?.let(::parseResponsiveItem)
            }.orEmpty()
            if (shelfItems.isEmpty()) return@let
            val moreEndpoint = shelf.obj("header")
                ?.obj("musicCarouselShelfBasicHeaderRenderer")
                ?.obj("moreContentButton")?.obj("buttonRenderer")
                ?.obj("navigationEndpoint")?.obj("browseEndpoint")
            val moreRef = moreEndpoint?.str("browseId")?.let { bid ->
                FeedRef(
                    id = bid,
                    title = title,
                    extras = buildMap {
                        put("browseId", bid)
                        moreEndpoint.str("params")?.let { put("params", it) }
                    },
                )
            }
            val id = moreRef?.id ?: "carousel_$index:${title.hashCode()}"
            result += StandardFeedItem.Section(
                id = id,
                title = title,
                items = shelfItems,
                more = moreRef,
            )
        }
        obj.obj("musicShelfRenderer")?.let { shelf ->
            val title = extractText(shelf.obj("title"))
            val shelfItems = shelf.arr("contents")?.mapNotNull { itemEl ->
                itemEl.asObj()?.obj("musicResponsiveListItemRenderer")?.let(::parseResponsiveItem)
            }.orEmpty()
            if (shelfItems.isEmpty()) return@let
            if (title != null) {
                val moreEndpoint = shelf.obj("bottomEndpoint")?.obj("browseEndpoint")
                val moreRef = moreEndpoint?.str("browseId")?.let { bid ->
                    FeedRef(
                        id = bid,
                        title = title,
                        extras = buildMap {
                            put("browseId", bid)
                            moreEndpoint.str("params")?.let { put("params", it) }
                        },
                    )
                }
                result += StandardFeedItem.Section(
                    id = moreRef?.id ?: "shelf_$index:${title.hashCode()}",
                    title = title,
                    items = shelfItems,
                    more = moreRef,
                )
            } else {
                shelfItems.forEach { result += StandardFeedItem.Media(it) }
            }
        }
        obj.obj("gridRenderer")?.let { grid ->
            val title = extractText(grid.obj("header")?.obj("gridHeaderRenderer")?.obj("title"))
            val gridItems = grid.arr("items")?.mapNotNull { itemEl ->
                itemEl.asObj()?.obj("musicTwoRowItemRenderer")?.let(::parseTwoRowItem)
            }.orEmpty()
            if (gridItems.isNotEmpty()) {
                if (title != null) {
                    result += StandardFeedItem.Section(
                        id = "grid_$index:${title.hashCode()}",
                        title = title,
                        layout = StandardFeedItem.Layout.Grid,
                        items = gridItems,
                    )
                } else {
                    gridItems.forEach { result += StandardFeedItem.Media(it) }
                }
            }
        }
        obj.obj("musicCardShelfRenderer")?.let { card ->
            val title = extractText(card.obj("title")) ?: return@let
            val thumb = extractBestThumbnail(card)
            val nav = card.obj("title")?.arr("runs")?.firstOrNull()?.asObj()?.obj("navigationEndpoint")
            val topItem = parseEndpointToItem(nav, title, extractText(card.obj("subtitle")), thumb)
            if (topItem != null) result += StandardFeedItem.Media(topItem)
            val nested = card.arr("contents")?.mapNotNull {
                it.asObj()?.obj("musicResponsiveListItemRenderer")?.let(::parseResponsiveItem)
            }.orEmpty()
            if (nested.isNotEmpty()) {
                result += StandardFeedItem.Section(
                    id = "top_result_${title.hashCode()}",
                    title = extractText(card.obj("header")?.obj("musicCardShelfHeaderBasicRenderer")?.obj("title"))
                        ?: "Top result",
                    items = nested,
                )
            }
        }
    }
    return result
}


internal fun parseEndpointToItem(
    nav: JsonObject?,
    title: String,
    subtitle: String?,
    thumb: ImageSource.Url?,
): MediaItem? {
    if (nav == null) return null
    nav.obj("watchEndpoint")?.str("videoId")?.let { vid ->
        return track(vid, title) {
            this.subtitle = subtitle
            cover = thumb
            actions(*defaultTrackActions.toTypedArray())
        }
    }
    val browse = nav.obj("browseEndpoint") ?: return null
    val browseId = browse.str("browseId") ?: return null
    val pageType = browse.obj("browseEndpointContextSupportedConfigs")
        ?.obj("browseEndpointContextMusicConfig")?.str("pageType")
    return when {
        pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPREb_") -> album(browseId, title) {
            this.subtitle = subtitle
            cover = thumb
            actions(*defaultAlbumActions.toTypedArray())
        }
        pageType == "MUSIC_PAGE_TYPE_ARTIST" || browseId.startsWith("UC") -> artist(browseId, title) {
            this.subtitle = subtitle
            cover = thumb
            actions(*defaultArtistActions.toTypedArray())
        }
        // Podcast shows (MPSPPL, MUSIC_PAGE_TYPE_PODCAST_SHOW_DETAIL_PAGE) render as
        // playlists whose episode shelf parseListTracks reads.
        pageType == "MUSIC_PAGE_TYPE_PLAYLIST" || pageType == "MUSIC_PAGE_TYPE_PODCAST_SHOW_DETAIL_PAGE" ||
            browseId.startsWith("VL") || browseId.startsWith("PL") -> {
            playlist(browseId, title) {
                this.subtitle = subtitle
                cover = thumb
                actions(*defaultContainerActions.toTypedArray())
            }
        }
        else -> null
    }
}


internal fun parseTwoRowItem(obj: JsonObject): MediaItem? {
    val titleObj = obj.obj("title") ?: return null
    val title = extractText(titleObj) ?: return null
    val subtitleObj = obj.obj("subtitle")
    val subtitle = extractText(subtitleObj)
    val thumb = extractBestThumbnail(obj.obj("thumbnailRenderer"))
    val nav = obj.obj("navigationEndpoint")
        ?: titleObj.arr("runs")?.firstOrNull()?.asObj()?.obj("navigationEndpoint")
        ?: return null

    val watchEndpoint = nav.obj("watchEndpoint")
    if (watchEndpoint != null) {
        val videoId = watchEndpoint.str("videoId") ?: return null
        val artists = extractArtistsFromRuns(subtitleObj)
        val musicVideoType = watchEndpoint
            .obj("watchEndpointMusicSupportedConfigs")
            ?.obj("watchEndpointMusicConfig")
            ?.str("musicVideoType")
        return track(videoId, title) {
            type = mapVideoType(musicVideoType)
            this.subtitle = subtitle
            cover = thumb
            this.artists = artists
            actions(*defaultTrackActions.toTypedArray())
        }
    }

    val browse = nav.obj("browseEndpoint") ?: return null
    val browseId = browse.str("browseId") ?: return null
    val pageType = browse.obj("browseEndpointContextSupportedConfigs")
        ?.obj("browseEndpointContextMusicConfig")?.str("pageType")
    val artists = extractArtistsFromRuns(subtitleObj)

    return when {
        pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPREb_") -> album(browseId, title) {
            this.subtitle = subtitle
            cover = thumb
            this.artists = artists
            releaseDate = extractYear(subtitle)?.let { PartialDate(it) }
            actions(*defaultAlbumActions.toTypedArray())
        }
        pageType == "MUSIC_PAGE_TYPE_ARTIST" || browseId.startsWith("UC") -> artist(browseId, title) {
            this.subtitle = subtitle
            cover = thumb
            actions(*defaultArtistActions.toTypedArray())
        }
        else -> playlist(browseId, title) {
            this.subtitle = subtitle
            cover = thumb
            this.artists = artists
            actions(*defaultContainerActions.toTypedArray())
        }
    }
}


internal fun parseResponsiveItem(obj: JsonObject): MediaItem? {
    val flex = obj.arr("flexColumns") ?: return null
    val titleRuns = flex.getOrNull(0)?.asObj()
        ?.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text")
    val title = extractText(titleRuns) ?: return null
    val subtitleRuns = flex.getOrNull(1)?.asObj()
        ?.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text")
    val subtitle = extractText(subtitleRuns)
    val thumb = extractBestThumbnail(obj)

    val videoId = obj.obj("playlistItemData")?.str("videoId")
        ?: obj.obj("overlay")?.obj("musicItemThumbnailOverlayRenderer")
            ?.obj("content")?.obj("musicPlayButtonRenderer")
            ?.obj("playNavigationEndpoint")?.obj("watchEndpoint")?.str("videoId")
        ?: titleRuns?.arr("runs")?.firstOrNull()?.asObj()
            ?.obj("navigationEndpoint")?.obj("watchEndpoint")?.str("videoId")

    val nav = obj.obj("navigationEndpoint")
        ?: titleRuns?.arr("runs")?.firstOrNull()?.asObj()?.obj("navigationEndpoint")

    val browse = nav?.obj("browseEndpoint")
    val pageType = browse?.obj("browseEndpointContextSupportedConfigs")
        ?.obj("browseEndpointContextMusicConfig")?.str("pageType")

    val isExplicit = obj.arr("badges")?.any { badge ->
        badge.asObj()?.obj("musicInlineBadgeRenderer")?.obj("icon")?.str("iconType") ==
            "MUSIC_EXPLICIT_BADGE"
    } == true

    val artists = extractArtistsFromRuns(subtitleRuns)
    // fixedColumns[0] is not always a duration (dates, indices, play
    // counts); validate the m:ss shape and fall back to subtitle runs.
    val fixedColumnText = obj.arr("fixedColumns")?.firstOrNull()?.asObj()
        ?.obj("musicResponsiveListItemFixedColumnRenderer")?.obj("text")?.let(::extractText)
    val durationMs = parseDurationMs(fixedColumnText)
        ?: parseDurationMs(extractRuns(subtitleRuns).lastOrNull()?.str("text"))
    val albumRef = extractAlbumFromRuns(subtitleRuns)

    if (videoId != null && (browse == null || pageType == null || pageType.contains("MUSIC_VIDEO"))) {
        val musicVideoType = obj.obj("overlay")?.obj("musicItemThumbnailOverlayRenderer")
            ?.obj("content")?.obj("musicPlayButtonRenderer")
            ?.obj("playNavigationEndpoint")?.obj("watchEndpoint")
            ?.obj("watchEndpointMusicSupportedConfigs")
            ?.obj("watchEndpointMusicConfig")
            ?.str("musicVideoType")
            ?: nav?.obj("watchEndpoint")
                ?.obj("watchEndpointMusicSupportedConfigs")
                ?.obj("watchEndpointMusicConfig")
                ?.str("musicVideoType")
        return track(videoId, title) {
            type = mapVideoType(musicVideoType)
            this.subtitle = subtitle
            cover = thumb
            this.artists = artists
            album = albumRef
            this.durationMs = durationMs
            this.isExplicit = isExplicit
            actions(*defaultTrackActions.toTypedArray())
        }
    }

    if (browse != null) {
        val browseId = browse.str("browseId") ?: return null
        return when {
            pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPREb_") -> album(browseId, title) {
                this.subtitle = subtitle
                cover = thumb
                this.artists = artists
                this.isExplicit = isExplicit
                releaseDate = extractYear(subtitle)?.let { PartialDate(it) }
                actions(*defaultAlbumActions.toTypedArray())
            }
            pageType == "MUSIC_PAGE_TYPE_ARTIST" || browseId.startsWith("UC") -> artist(browseId, title) {
                this.subtitle = subtitle
                cover = thumb
                actions(*defaultArtistActions.toTypedArray())
            }
            else -> playlist(browseId, title) {
                this.subtitle = subtitle
                cover = thumb
                this.artists = artists
                actions(*defaultContainerActions.toTypedArray())
            }
        }
    }

    return null
}


// Podcast episode shelves deliver musicMultiRowListItemRenderer rows (title runs plus an
// overlay watchEndpoint), not the flexColumns shape parseResponsiveItem reads.
internal fun parseMultiRowItem(obj: JsonObject): MediaItem? {
    val title = extractText(obj.obj("title")) ?: return null
    val watch = obj.obj("overlay")?.obj("musicItemThumbnailOverlayRenderer")
        ?.obj("content")?.obj("musicPlayButtonRenderer")
        ?.obj("playNavigationEndpoint")?.obj("watchEndpoint")
        ?: obj.obj("onTap")?.obj("watchEndpoint")
    val videoId = watch?.str("videoId") ?: return null
    val musicVideoType = watch.obj("watchEndpointMusicSupportedConfigs")
        ?.obj("watchEndpointMusicConfig")?.str("musicVideoType")
    return track(videoId, title) {
        type = mapVideoType(musicVideoType)
        subtitle = extractText(obj.obj("subtitle"))
        cover = extractBestThumbnail(obj)
        actions(*defaultTrackActions.toTypedArray())
    }
}


internal fun parseArtistFeed(root: JsonObject): FeedPage<StandardFeedItem> {
    val sectionList = root.obj("contents")
        ?.obj("singleColumnBrowseResultsRenderer")
        ?.arr("tabs")?.firstOrNull()?.asObj()
        ?.obj("tabRenderer")?.obj("content")
        ?.obj("sectionListRenderer")
        ?: root.obj("continuationContents")?.obj("sectionListContinuation")
    if (sectionList == null) {
        unrecognizedResponse(
            "parseArtistFeed",
            "contents.singleColumnBrowseResultsRenderer.tabs[].tabRenderer.content."
                + "sectionListRenderer or continuationContents.sectionListContinuation",
        )
    }
    return parseSections(sectionList.arr("contents")).toFeedPage(nextCursor = extractContinuation(sectionList))
}
