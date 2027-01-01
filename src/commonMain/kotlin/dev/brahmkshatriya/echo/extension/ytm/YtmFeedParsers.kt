package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.CategoryColor
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.FeedRef
import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.MediaItem
import dev.brahmkshatriya.echo.models.PartialDate
import dev.brahmkshatriya.echo.models.QuickSearchItem
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.album
import dev.brahmkshatriya.echo.models.artist
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.playlist
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.track
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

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

internal fun parseHomePage(root: JsonObject, isFirstPage: Boolean): FeedPage<FeedItem> {
    val singleCol = root.obj("contents")?.obj("singleColumnBrowseResultsRenderer")
    val tabsArr = singleCol?.arr("tabs")
    val selectedTabRenderer = tabsArr?.firstOrNull { el ->
        el.asObj()?.obj("tabRenderer")?.bool("selected") == true
    }?.asObj()?.obj("tabRenderer")
    val sectionList = selectedTabRenderer?.obj("content")?.obj("sectionListRenderer")
        ?: tabsArr?.firstNotNullOfOrNull { el ->
            el.asObj()?.obj("tabRenderer")?.obj("content")?.obj("sectionListRenderer")
        }
        ?: root.obj("contents")?.obj("sectionListRenderer")
        ?: root.obj("continuationContents")?.obj("sectionListContinuation")

    if (sectionList != null) {
        val items = parseSections(sectionList.arr("contents"))
        val continuation = extractContinuation(sectionList)
        val tabs = if (isFirstPage) extractBrowseTabs(root).takeIf { it.isNotEmpty() } else null
        return items.toFeedPage(nextCursor = continuation, tabs = tabs)
    }

    // Continuation responses may also arrive via onResponseReceivedActions / Endpoints.
    val actionWrapper = (root.arr("onResponseReceivedActions") ?: root.arr("onResponseReceivedEndpoints"))
        ?.firstNotNullOfOrNull { el ->
            val obj = el.asObj()
            obj?.obj("appendContinuationItemsAction") ?: obj?.obj("reloadContinuationItemsCommand")
        }
    if (actionWrapper != null) {
        val items = parseSections(actionWrapper.arr("continuationItems"))
        val continuation = extractContinuation(actionWrapper)
        return items.toFeedPage(nextCursor = continuation)
    }

    // Valid browse envelope whose tabRenderer has no content (e.g. Home continuation at EOF or
    // after visitorData rotation) legitimately represents an empty page rather than a parse crash.
    if (singleCol != null) {
        return emptyList<FeedItem>().toFeedPage(nextCursor = null)
    }

    unrecognizedResponse(
        "parseHomePage",
        "contents.singleColumnBrowseResultsRenderer.tabs[].tabRenderer.content." +
            "sectionListRenderer or continuationContents.sectionListContinuation",
    )
}

/**
 * Parses a Track `Related` (`MPTRt_...`) or Playlist `Related playlists` browse/continuation
 * response, which places `sectionListRenderer` directly under `contents` (or arrives as
 * `continuationContents.sectionListContinuation`).
 */
internal fun parseRelatedBrowsePage(root: JsonObject): FeedPage<FeedItem> {
    val sectionList = root.obj("contents")?.obj("sectionListRenderer")
        ?: root.obj("contents")
            ?.obj("singleColumnBrowseResultsRenderer")
            ?.arr("tabs")?.firstOrNull()?.asObj()
            ?.obj("tabRenderer")?.obj("content")
            ?.obj("sectionListRenderer")
        ?: root.obj("continuationContents")?.obj("sectionListContinuation")
    if (sectionList == null) {
        unrecognizedResponse(
            "parseRelatedBrowsePage",
            "contents.sectionListRenderer, singleColumnBrowseResultsRenderer, or "
                + "continuationContents.sectionListContinuation",
        )
    }
    val items = parseSections(sectionList.arr("contents"))
    return items.toFeedPage(nextCursor = extractContinuation(sectionList))
}

/**
 * Extracts secondary feed shelves embedded in a two-column Album/Playlist browse response
 * (such as "Other versions" or "Releases for you"), skipping the primary tracklist shelf.
 */
internal fun parseSecondaryBrowseShelves(root: JsonObject): List<FeedItem> {
    val contents = root.obj("contents")
        ?.obj("twoColumnBrowseResultsRenderer")
        ?.obj("secondaryContents")
        ?.obj("sectionListRenderer")
        ?.arr("contents") ?: return emptyList()
    val nonTrackShelves = contents.filter { el ->
        val obj = el.asObj() ?: return@filter false
        !obj.containsKey("musicShelfRenderer") && !obj.containsKey("musicPlaylistShelfRenderer")
    }
    if (nonTrackShelves.isEmpty()) return emptyList()
    return parseSections(JsonArray(nonTrackShelves))
}

/**
 * Extracts the section-level continuation token on a two-column Album/Playlist browse response
 * (e.g. the token that loads "Related playlists" beneath a playlist's track list).
 */
internal fun extractSecondaryContinuation(root: JsonObject): String? {
    val secondary = root.obj("contents")
        ?.obj("twoColumnBrowseResultsRenderer")
        ?.obj("secondaryContents")
        ?.obj("sectionListRenderer") ?: return null
    return extractContinuation(secondary)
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

internal fun parseSearchPage(root: JsonObject): FeedPage<FeedItem> {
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
        if (first != null &&
            (first.containsKey("musicResponsiveListItemRenderer") || first.containsKey("musicMultiRowListItemRenderer"))
        ) {
            val mediaItems = arr.mapNotNull { el ->
                val o = el.asObj() ?: return@mapNotNull null
                (o.obj("musicResponsiveListItemRenderer")?.let(::parseResponsiveItem)
                    ?: o.obj("musicMultiRowListItemRenderer")?.let(::parseMultiRowItem))
                    ?.let(FeedItem::Media)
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

internal fun parseSections(contents: JsonArray?): List<FeedItem> {
    if (contents == null) return emptyList()
    val result = mutableListOf<FeedItem>()
    for ((index, el) in contents.withIndex()) {
        val obj = el.asObj() ?: continue
        obj.obj("musicCarouselShelfRenderer")?.let { shelf ->
            parseCarouselShelf(shelf, index)?.let { result += it }
        }
        obj.obj("musicShelfRenderer")?.let { shelf ->
            result += parseMusicShelf(shelf, index)
        }
        obj.obj("gridRenderer")?.let { grid ->
            result += parseGridShelf(grid, index)
        }
        obj.obj("musicCardShelfRenderer")?.let { card ->
            result += parseCardShelf(card, index)
        }
        // Unfiltered search wraps individual result rows (and occasionally nested shelves)
        // in itemSectionRenderer blocks.
        obj.obj("itemSectionRenderer")?.let { section ->
            result += parseItemSection(section)
        }
        // Track Related ("About the artist") and info pages emit description shelves.
        obj.obj("musicDescriptionShelfRenderer")?.let { desc ->
            val header = extractText(desc.obj("header"))
            val body = extractText(desc.obj("description"))
            if (!header.isNullOrBlank() || !body.isNullOrBlank()) {
                result += FeedItem.Header(
                    id = "desc_$index:${(header ?: body).hashCode()}",
                    title = header ?: body.orEmpty(),
                    subtitle = if (!header.isNullOrBlank()) body else null,
                )
            }
        }
    }
    return result
}

private fun parseCarouselShelf(shelf: JsonObject, index: Int): FeedItem? {
    val header = shelf.obj("header")?.obj("musicCarouselShelfBasicHeaderRenderer")
    val titleObj = header?.obj("title")
    val title = extractText(titleObj) ?: return null
    val strapline = extractText(header?.obj("strapline"))
    val rawContents = shelf.arr("contents") ?: return null
    val moreRef = extractBrowseFeedRef(
        header?.obj("moreContentButton")?.obj("buttonRenderer")
            ?.obj("navigationEndpoint")?.obj("browseEndpoint")
            ?: titleObj?.arr("runs")?.firstOrNull()?.asObj()
                ?.obj("navigationEndpoint")?.obj("browseEndpoint"),
        title,
    )
    val id = moreRef?.id ?: "carousel_$index:${title.hashCode()}"

    // 1. Moods & genres / navigation button carousels -> FeedItem.Categories
    val categories = rawContents.mapNotNull { itemEl ->
        itemEl.asObj()?.obj("musicNavigationButtonRenderer")?.let(::parseNavigationButton)
    }
    if (categories.isNotEmpty()) {
        return FeedItem.Categories(
            id = id,
            title = title,
            subtitle = strapline,
            layout = FeedItem.Layout.Horizontal,
            categories = categories,
            more = moreRef,
        )
    }

    // 2. Inspect whether this carousel holds stacked list rows (Song mixes, Quick picks,
    // Trending, Covers & remixes, Popular episodes, Top artists) vs square/16:9 cards.
    var hasStackedRowItems = false
    val shelfItems = rawContents.mapNotNull { itemEl ->
        val itemObj = itemEl.asObj() ?: return@mapNotNull null
        itemObj.obj("musicTwoRowItemRenderer")?.let(::parseTwoRowItem)
            ?: itemObj.obj("musicResponsiveListItemRenderer")?.let {
                hasStackedRowItems = true
                parseResponsiveItem(it)
            }
            ?: itemObj.obj("musicMultiRowListItemRenderer")?.let {
                hasStackedRowItems = true
                parseMultiRowItem(it)
            }
    }
    if (shelfItems.isEmpty()) return null

    val numPerColumn = shelf.int("numItemsPerColumn") ?: 1
    if (hasStackedRowItems || numPerColumn > 1) {
        val tracks = shelfItems.filterIsInstance<Track>()
        // Song mixes / Quick picks / Trending / Covers & remixes / Popular episodes:
        // Echo renders TrackList(Horizontal) as a horizontal carousel of stacked compact
        // track-row columns with a header play/shuffle action — matching music.youtube.com.
        if (tracks.size == shelfItems.size) {
            return FeedItem.TrackList(
                id = id,
                title = title,
                subtitle = strapline,
                layout = FeedItem.Layout.Horizontal,
                tracks = tracks,
                more = moreRef,
            )
        }
        // Stacked non-track carousels (e.g. Charts "Top artists"): compact tile grid rows.
        return FeedItem.Section(
            id = id,
            title = title,
            subtitle = strapline,
            layout = FeedItem.Layout.Grid,
            items = shelfItems,
            more = moreRef,
        )
    }

    // 3. Standard two-row card carousels (India's biggest hits, Cosy season, Albums, etc.)
    return FeedItem.Section(
        id = id,
        title = title,
        subtitle = strapline,
        layout = FeedItem.Layout.Horizontal,
        items = shelfItems,
        more = moreRef,
    )
}

private fun parseMusicShelf(shelf: JsonObject, index: Int): List<FeedItem> {
    val titleObj = shelf.obj("title")
    val title = extractText(titleObj)
    val shelfItems = shelf.arr("contents")?.mapNotNull { itemEl ->
        val itemObj = itemEl.asObj() ?: return@mapNotNull null
        itemObj.obj("musicResponsiveListItemRenderer")?.let(::parseResponsiveItem)
            ?: itemObj.obj("musicMultiRowListItemRenderer")?.let(::parseMultiRowItem)
    }.orEmpty()
    if (shelfItems.isEmpty()) return emptyList()

    if (title == null) {
        return shelfItems.map(FeedItem::Media)
    }

    val moreRef = extractBrowseFeedRef(
        shelf.obj("bottomEndpoint")?.obj("browseEndpoint")
            ?: titleObj?.arr("runs")?.firstOrNull()?.asObj()
                ?.obj("navigationEndpoint")?.obj("browseEndpoint"),
        title,
    )
    val id = moreRef?.id ?: "shelf_$index:${title.hashCode()}"
    val tracks = shelfItems.filterIsInstance<Track>()
    return if (tracks.size == shelfItems.size) {
        // Vertical song shelves (Artist "Top songs", Search "Songs") render as TrackList(Grid)
        // — numbered vertical rows on compact screens and compact track grids on wide screens.
        listOf(
            FeedItem.TrackList(
                id = id,
                title = title,
                layout = FeedItem.Layout.Grid,
                tracks = tracks,
                more = moreRef,
            ),
        )
    } else {
        listOf(
            FeedItem.Section(
                id = id,
                title = title,
                layout = FeedItem.Layout.Grid,
                items = shelfItems,
                more = moreRef,
            ),
        )
    }
}

private fun parseGridShelf(grid: JsonObject, index: Int): List<FeedItem> {
    val title = extractText(grid.obj("header")?.obj("gridHeaderRenderer")?.obj("title"))
    val rawItems = grid.arr("items") ?: return emptyList()

    // Navigation buttons (Explore quick-nav buttons, Moods & Genres grids)
    val categories = rawItems.mapNotNull { itemEl ->
        itemEl.asObj()?.obj("musicNavigationButtonRenderer")?.let(::parseNavigationButton)
    }
    if (categories.isNotEmpty()) {
        return if (title != null) {
            listOf(
                FeedItem.Categories(
                    id = "grid_cats_$index:${title.hashCode()}",
                    title = title,
                    layout = FeedItem.Layout.Grid,
                    categories = categories,
                ),
            )
        } else {
            // Bare Category items are automatically arranged into a 2+ column grid by Echo.
            categories
        }
    }

    val gridItems = rawItems.mapNotNull { itemEl ->
        val itemObj = itemEl.asObj() ?: return@mapNotNull null
        itemObj.obj("musicTwoRowItemRenderer")?.let(::parseTwoRowItem)
            ?: itemObj.obj("musicResponsiveListItemRenderer")?.let(::parseResponsiveItem)
            ?: itemObj.obj("musicMultiRowListItemRenderer")?.let(::parseMultiRowItem)
    }
    if (gridItems.isEmpty()) return emptyList()

    if (title == null) {
        return gridItems.map(FeedItem::Media)
    }
    val tracks = gridItems.filterIsInstance<Track>()
    return if (tracks.size == gridItems.size) {
        listOf(
            FeedItem.TrackList(
                id = "grid_$index:${title.hashCode()}",
                title = title,
                layout = FeedItem.Layout.Grid,
                tracks = tracks,
            ),
        )
    } else {
        listOf(
            FeedItem.Section(
                id = "grid_$index:${title.hashCode()}",
                title = title,
                layout = FeedItem.Layout.Grid,
                items = gridItems,
            ),
        )
    }
}

private fun parseCardShelf(card: JsonObject, index: Int): List<FeedItem> {
    val title = extractText(card.obj("title")) ?: return emptyList()
    val headerTitle = extractText(card.obj("header")?.obj("musicCardShelfHeaderBasicRenderer")?.obj("title"))
        ?: "Top result"
    val thumb = extractBestThumbnail(card)
    val nav = card.obj("title")?.arr("runs")?.firstOrNull()?.asObj()?.obj("navigationEndpoint")
        ?: card.obj("onTap")
    val topItem = parseEndpointToItem(nav, title, extractText(card.obj("subtitle")), thumb)

    val out = mutableListOf<FeedItem>()
    if (topItem != null) {
        out += FeedItem.Header(id = "card_hdr_$index:${title.hashCode()}", title = headerTitle)
        out += FeedItem.Media(topItem)
    }

    var nestedTitle: String? = null
    val nested = mutableListOf<MediaItem>()
    card.arr("contents")?.forEach { el ->
        val itemObj = el.asObj() ?: return@forEach
        itemObj.obj("messageRenderer")?.let { msg ->
            extractText(msg.obj("text"))?.let { nestedTitle = it }
        }
        itemObj.obj("musicResponsiveListItemRenderer")?.let(::parseResponsiveItem)?.let { nested += it }
        itemObj.obj("musicMultiRowListItemRenderer")?.let(::parseMultiRowItem)?.let { nested += it }
    }
    if (nested.isNotEmpty()) {
        val tracks = nested.filterIsInstance<Track>()
        val sectionTitle = nestedTitle ?: if (topItem == null) headerTitle else "More"
        if (tracks.size == nested.size) {
            out += FeedItem.TrackList(
                id = "top_result_$index:${title.hashCode()}",
                title = sectionTitle,
                layout = FeedItem.Layout.Grid,
                tracks = tracks,
            )
        } else {
            out += FeedItem.Section(
                id = "top_result_$index:${title.hashCode()}",
                title = sectionTitle,
                layout = FeedItem.Layout.Grid,
                items = nested,
            )
        }
    }
    return out
}

private fun parseItemSection(section: JsonObject): List<FeedItem> {
    val items = section.arr("contents") ?: return emptyList()
    val out = mutableListOf<FeedItem>()
    for (el in items) {
        val obj = el.asObj() ?: continue
        if (
            obj.containsKey("musicCarouselShelfRenderer") ||
            obj.containsKey("musicShelfRenderer") ||
            obj.containsKey("gridRenderer") ||
            obj.containsKey("musicCardShelfRenderer")
        ) {
            out += parseSections(JsonArray(listOf(obj)))
        } else {
            val media = obj.obj("musicResponsiveListItemRenderer")?.let(::parseResponsiveItem)
                ?: obj.obj("musicTwoRowItemRenderer")?.let(::parseTwoRowItem)
                ?: obj.obj("musicMultiRowListItemRenderer")?.let(::parseMultiRowItem)
            if (media != null) out += FeedItem.Media(media)
        }
    }
    return out
}

internal fun parseNavigationButton(obj: JsonObject): FeedItem.Category? {
    val title = extractText(obj.obj("buttonText")) ?: return null
    val browse = obj.obj("clickCommand")?.obj("browseEndpoint") ?: return null
    val browseId = browse.str("browseId") ?: return null
    val params = browse.str("params")
    val color = parseStripeColor(obj.obj("solid")?.lng("leftStripeColor"))
    val extras = buildMap {
        put("browseId", browseId)
        if (!params.isNullOrBlank()) put("params", params)
    }
    val id = if (!params.isNullOrBlank()) "$browseId:$params" else browseId
    return FeedItem.Category(
        id = id,
        title = title,
        backgroundColor = color,
        feed = FeedRef(id = id, title = title, extras = extras),
    )
}

internal fun parseStripeColor(argb: Long?): CategoryColor {
    if (argb == null || argb == 0L) return CategoryColor.None
    val rgb = argb and 0x00FFFFFFL
    val hex = rgb.toString(16).uppercase().padStart(6, '0')
    return CategoryColor.Custom("#$hex")
}

private fun extractBrowseFeedRef(browseEndpoint: JsonObject?, title: String): FeedRef? {
    val browseId = browseEndpoint?.str("browseId")?.takeIf { it.isNotBlank() } ?: return null
    val params = browseEndpoint.str("params")
    return FeedRef(
        id = if (!params.isNullOrBlank()) "$browseId:$params" else browseId,
        title = title,
        extras = buildMap {
            put("browseId", browseId)
            if (!params.isNullOrBlank()) put("params", params)
        },
    )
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
            type = parseAlbumType(subtitle)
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
        pageType == "MUSIC_PAGE_TYPE_PLAYLIST" ||
            pageType == "MUSIC_PAGE_TYPE_PODCAST_SHOW_DETAIL_PAGE" ||
            browseId.startsWith("VL") ||
            browseId.startsWith("PL") ||
            browseId.startsWith("MPSPPL") -> {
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
    val isExplicit = hasExplicitBadge(obj.arr("subtitleBadges"))

    val watchEndpoint = nav.obj("watchEndpoint")
    if (watchEndpoint != null) {
        val videoId = watchEndpoint.str("videoId") ?: return null
        val artists = extractArtistsFromRuns(subtitleObj)
        val musicVideoType = watchEndpoint
            .obj("watchEndpointMusicSupportedConfigs")
            ?.obj("watchEndpointMusicConfig")
            ?.str("musicVideoType")
        val isWideVideo = obj.str("aspectRatio") == "MUSIC_TWO_ROW_ITEM_THUMBNAIL_ASPECT_RATIO_RECTANGLE_16_9"
        val mappedType = mapVideoType(musicVideoType)
        val finalType = if (isWideVideo && mappedType == Track.Type.VideoSong) {
            Track.Type.HorizontalVideo
        } else {
            mappedType
        }
        val watchPlaylistId = watchEndpoint.str("playlistId")?.takeIf { it.startsWith("RD") }
        val watchParams = watchEndpoint.str("params")?.takeIf { it.isNotBlank() }
        return track(videoId, title) {
            type = finalType
            this.subtitle = subtitle
            cover = thumb
            this.artists = artists
            this.isExplicit = isExplicit
            plays = extractPlaysCount(subtitleObj)
            extras {
                if (watchPlaylistId != null) put("radioPlaylistId", watchPlaylistId)
                if (watchParams != null) put("radioParams", watchParams)
            }
            actions(*defaultTrackActions.toTypedArray())
        }
    }

    // Home Mix / Supermix / Discover Mix cards use watchPlaylistEndpoint instead of browseEndpoint.
    nav.obj("watchPlaylistEndpoint")?.let { watchPlaylist ->
        val pid = watchPlaylist.str("playlistId")?.takeIf { it.isNotBlank() } ?: return null
        val params = watchPlaylist.str("params")?.takeIf { it.isNotBlank() }
        return playlist(pid, title) {
            this.subtitle = subtitle
            cover = thumb
            this.artists = extractArtistsFromRuns(subtitleObj)
            this.isExplicit = isExplicit
            extras {
                put("isWatchPlaylist", "true")
                if (params != null) put("radioParams", params)
            }
            actions(*defaultContainerActions.toTypedArray())
        }
    }

    val browse = nav.obj("browseEndpoint") ?: return null
    val browseId = browse.str("browseId") ?: return null
    val pageType = browse.obj("browseEndpointContextSupportedConfigs")
        ?.obj("browseEndpointContextMusicConfig")?.str("pageType")
    val artists = extractArtistsFromRuns(subtitleObj)

    return when {
        pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPREb_") -> album(browseId, title) {
            type = parseAlbumType(subtitle)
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
            this.isExplicit = isExplicit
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
    val extraColumnTexts = (2 until flex.size).mapNotNull { idx ->
        flex.getOrNull(idx)?.asObj()
            ?.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text")
    }
    val col1Text = extractText(subtitleRuns)
    val extraVisibleTexts = extraColumnTexts.mapNotNull(::extractText).filter { extra ->
        extra.isNotBlank() && (col1Text == null || !col1Text.contains(extra, ignoreCase = true))
    }
    val subtitle = (listOfNotNull(col1Text) + extraVisibleTexts)
        .joinToString(" • ")
        .ifBlank { null }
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

    val isExplicit = hasExplicitBadge(obj.arr("badges"))

    val allMetadataColumns = listOfNotNull(subtitleRuns) + extraColumnTexts
    val artists = allMetadataColumns.flatMap(::extractArtistsFromRuns).distinctBy { it.id }
    // fixedColumns[0] is not always a duration (dates, indices, play
    // counts); validate the m:ss shape and fall back to subtitle runs.
    val fixedColumnText = obj.arr("fixedColumns")?.firstOrNull()?.asObj()
        ?.obj("musicResponsiveListItemFixedColumnRenderer")?.obj("text")?.let(::extractText)
    val durationMs = parseDurationMs(fixedColumnText)
        ?: allMetadataColumns.firstNotNullOfOrNull { col ->
            extractRuns(col).lastOrNull()?.str("text")?.let(::parseDurationMs)
        }
    val albumRef = allMetadataColumns.firstNotNullOfOrNull(::extractAlbumFromRuns)
    val playsCount = allMetadataColumns.firstNotNullOfOrNull(::extractPlaysCount)

    if (videoId != null && (browse == null || pageType == null || pageType.contains("MUSIC_VIDEO"))) {
        val playWatchEndpoint = obj.obj("overlay")?.obj("musicItemThumbnailOverlayRenderer")
            ?.obj("content")?.obj("musicPlayButtonRenderer")
            ?.obj("playNavigationEndpoint")?.obj("watchEndpoint")
            ?: nav?.obj("watchEndpoint")
        val musicVideoType = playWatchEndpoint
            ?.obj("watchEndpointMusicSupportedConfigs")
            ?.obj("watchEndpointMusicConfig")
            ?.str("musicVideoType")
        val watchPlaylistId = playWatchEndpoint?.str("playlistId")?.takeIf { it.startsWith("RD") }
        val watchParams = playWatchEndpoint?.str("params")?.takeIf { it.isNotBlank() }
        return track(videoId, title) {
            type = mapVideoType(musicVideoType)
            this.subtitle = subtitle
            cover = thumb
            this.artists = artists
            album = albumRef
            this.durationMs = durationMs
            plays = playsCount
            this.isExplicit = isExplicit
            extras {
                if (watchPlaylistId != null) put("radioPlaylistId", watchPlaylistId)
                if (watchParams != null) put("radioParams", watchParams)
            }
            actions(*defaultTrackActions.toTypedArray())
        }
    }

    if (browse != null) {
        val browseId = browse.str("browseId") ?: return null
        return when {
            pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPREb_") -> album(browseId, title) {
                type = parseAlbumType(subtitle)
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
                this.isExplicit = isExplicit
                actions(*defaultContainerActions.toTypedArray())
            }
        }
    }

    return null
}

// Podcast episode shelves deliver musicMultiRowListItemRenderer rows (title, secondTitle show,
// subtitle views/date, and overlay/onTap watchEndpoint), not flexColumns.
internal fun parseMultiRowItem(obj: JsonObject): MediaItem? {
    val title = extractText(obj.obj("title")) ?: return null
    val watch = obj.obj("overlay")?.obj("musicItemThumbnailOverlayRenderer")
        ?.obj("content")?.obj("musicPlayButtonRenderer")
        ?.obj("playNavigationEndpoint")?.obj("watchEndpoint")
        ?: obj.obj("onTap")?.obj("watchEndpoint")
    val videoId = watch?.str("videoId") ?: return null
    val musicVideoType = watch.obj("watchEndpointMusicSupportedConfigs")
        ?.obj("watchEndpointMusicConfig")?.str("musicVideoType")
    val showTitle = extractText(obj.obj("secondTitle"))
    val rawSubtitle = extractText(obj.obj("subtitle"))
    val combinedSubtitle = listOfNotNull(showTitle, rawSubtitle)
        .filter { it.isNotBlank() }
        .joinToString(" • ")
        .ifBlank { null }
    val showBrowse = obj.obj("secondTitle")?.arr("runs")?.firstOrNull()?.asObj()
        ?.obj("navigationEndpoint")?.obj("browseEndpoint")
    val showAlbum = showBrowse?.str("browseId")?.let { bid ->
        showTitle?.let { st -> album(bid, st) { type = Album.Type.Show } }
    }
    return track(videoId, title) {
        type = mapVideoType(musicVideoType ?: "MUSIC_VIDEO_TYPE_PODCAST_EPISODE")
        subtitle = combinedSubtitle
        description = extractText(obj.obj("description"))
        cover = extractBestThumbnail(obj)
        album = showAlbum
        plays = extractPlaysCount(obj.obj("subtitle"))
        durationMs = extractRuns(obj.obj("subtitle")).firstNotNullOfOrNull { run ->
            parseDurationMs(run.str("text"))
        }
        actions(*defaultTrackActions.toTypedArray())
    }
}

internal fun parseArtistFeed(root: JsonObject): FeedPage<FeedItem> {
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

internal fun hasExplicitBadge(badges: JsonArray?): Boolean = badges?.any { badge ->
    badge.asObj()?.obj("musicInlineBadgeRenderer")?.obj("icon")?.str("iconType") ==
        "MUSIC_EXPLICIT_BADGE"
} == true

internal fun parseAlbumType(subtitle: String?): Album.Type {
    val head = subtitle?.split("•")?.firstOrNull()?.trim()?.lowercase() ?: return Album.Type.Album
    return when (head) {
        "single" -> Album.Type.Single
        "ep" -> Album.Type.Ep
        "compilation" -> Album.Type.Compilation
        "live" -> Album.Type.Live
        "podcast", "show" -> Album.Type.Show
        "audiobook" -> Album.Type.Audiobook
        "soundtrack" -> Album.Type.Soundtrack
        else -> Album.Type.Album
    }
}

internal fun extractPlaysCount(textObj: JsonObject?): Long? {
    for (run in extractRuns(textObj)) {
        val text = run.str("text")?.trim().orEmpty()
        val lower = text.lowercase()
        if (lower.contains("play") || lower.contains("view")) {
            parseCompactCount(text)?.let { return it }
        }
    }
    return null
}
