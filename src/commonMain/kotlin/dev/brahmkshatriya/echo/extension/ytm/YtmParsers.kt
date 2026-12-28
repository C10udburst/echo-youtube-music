package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.Chapter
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
import dev.brahmkshatriya.echo.models.playlist
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toImageSource
import dev.brahmkshatriya.echo.models.track
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * Manifest MIME the Echo host maps to HLS playback: `StreamMedia.Http.Format.Hls` resolves to
 * exactly this string in the host's `StreamMedia.toPlayableSource` (compose branch), and the
 * extension API docs list it as the HLS `mimeType` hint.
 */
internal const val HLS_MANIFEST_MIME = "application/x-mpegURL"

internal object YtmParsers {
    private val defaultTrackActions = setOf(
        ItemAction.Play, ItemAction.Radio, ItemAction.Share, ItemAction.Like, ItemAction.Save,
    )
    private val defaultContainerActions = setOf(ItemAction.Play, ItemAction.Share)
    private val defaultAlbumActions = setOf(ItemAction.Play, ItemAction.Share, ItemAction.Save)
    private val defaultArtistActions = setOf(ItemAction.Share, ItemAction.Follow)

    fun extractText(obj: JsonObject?): String? {
        if (obj == null) return null
        obj.str("simpleText")?.takeIf { it.isNotBlank() }?.let { return it }
        val runs = obj.arr("runs") ?: return null
        val joined = buildString {
            for (el in runs) {
                el.asObj()?.str("text")?.let(::append)
            }
        }
        return joined.takeIf { it.isNotBlank() }
    }

    fun extractRuns(obj: JsonObject?): List<JsonObject> =
        obj?.arr("runs")?.mapNotNull { it.asObj() }.orEmpty()

    fun extractBestThumbnail(container: JsonObject?): ImageSource.Url? {
        if (container == null) return null
        val thumbs = container.arr("thumbnails")
            ?: container.obj("musicThumbnailRenderer")?.obj("thumbnail")?.arr("thumbnails")
            ?: container.obj("thumbnail")?.obj("musicThumbnailRenderer")?.obj("thumbnail")?.arr("thumbnails")
            ?: container.obj("thumbnail")?.arr("thumbnails")
            ?: return null
        val best = thumbs.mapNotNull { it.asObj() }
            .maxByOrNull { (it.int("width") ?: 0) * (it.int("height") ?: 0) }
            ?: return null
        val rawUrl = best.str("url") ?: return null
        val url = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl
        return url.toImageSource()
    }

    // PLAN C8: only accept real m:ss / h:mm:ss shapes so stray numbers (years,
    // track counts) are never parsed as durations.
    private val durationShape = Regex("""^\d{1,3}(:\d{1,2}){1,2}$""")

    fun isDurationText(text: String?): Boolean =
        text != null && durationShape.matches(text.trim())

    fun parseDurationMs(text: String?): Long? {
        val trimmed = text?.trim().orEmpty()
        if (!isDurationText(trimmed)) return null
        val parts = trimmed.split(":").map { it.toLong() }
        var seconds = 0L
        for (p in parts) seconds = seconds * 60L + p
        return seconds * 1000L
    }

    // Timestamped tracklist lines from DJ mix / podcast descriptions, e.g.
    // "00:04:23 | 2. Love Of Yesterday - Paul Lock" or "1:02:05 - Title".
    private val chapterTimestampRegex = Regex(
        """^(?:\d{1,3}:){0,2}\d{1,2}:\d{2}(?:\.\d{1,3})?(?:\s+.*)?$""",
    )
    private val chapterTimestampHeadRegex = Regex(
        """^((?:\d{1,3}:){0,2})(\d{1,2}):(\d{2})(?:\.\d{1,3})?\s*[-–—|:•.)]?\s*(.*)$""",
    )

    /**
     * Parse chapters from a video description containing timestamped tracklist lines.
     * Returns an empty list unless at least two ascending timestamps are found, so ordinary
     * song descriptions never produce spurious chapters.
     */
    fun extractChapters(description: String?, durationMs: Long?): List<Chapter> {
        if (description.isNullOrBlank()) return emptyList()
        val parsed = mutableListOf<Pair<Long, String>>()
        for (rawLine in description.lines()) {
            val line = rawLine.trim()
            if (!chapterTimestampRegex.matches(line)) continue
            val m = chapterTimestampHeadRegex.find(line) ?: continue
            val groups = m.groupValues
            val hoursPart = groups[1].trimEnd(':')
            var seconds = 0L
            if (hoursPart.isNotEmpty()) {
                for (h in hoursPart.split(":")) {
                    val hv = h.toLongOrNull() ?: break
                    seconds = seconds * 60L + hv
                }
            }
            val minutes = groups[2].toLongOrNull() ?: continue
            val secs = groups[3].toLongOrNull() ?: continue
            val startMs = ((seconds * 60L + minutes) * 60L + secs) * 1000L
            var name = groups[4].trim().trimStart('-', '–', '—', '|', ':', '•', '.', ')', ' ')
            // Strip leading track numbers like "2." or "12)".
            name = name.replaceFirst(Regex("""^\d{1,3}[.)]\s*"""), "").trim()
            if (name.isEmpty()) continue
            if (parsed.isNotEmpty() && startMs <= parsed.last().first) continue
            parsed += startMs to name
        }
        if (parsed.size < 2) return emptyList()
        return parsed.mapIndexed { idx, (startMs, name) ->
            val endMs = if (idx + 1 < parsed.size) parsed[idx + 1].first else durationMs
            Chapter(name = name, startMs = startMs, endMs = endMs, skip = SkipBehavior.None)
        }
    }

    /**
     * The album's own audio playlist id (`OLAK5uy_…`), read from its track rows' watch endpoints.
     * Scoped to `musicResponsiveListItemRenderer` rows so carousels of other albums don't leak in.
     */
    fun extractAlbumAudioPlaylistId(root: JsonObject): String? {
        fun scan(el: JsonElement, insideRow: Boolean): String? = when (el) {
            is JsonObject -> {
                val row = insideRow || el.containsKey("musicResponsiveListItemRenderer")
                if (row) {
                    val pid = (el["playlistId"] as? kotlinx.serialization.json.JsonPrimitive)
                        ?.contentOrNull
                    if (pid != null && pid.startsWith("OLAK5uy_")) return pid
                }
                for (value in el.values) scan(value, row)?.let { return it }
                null
            }
            is JsonArray -> {
                for (item in el) scan(item, insideRow)?.let { return it }
                null
            }
            else -> null
        }
        return scan(root, false)
    }

    /**
     * The next-page continuation token from a browse/search/next response, preferring
     * `nextContinuationData.continuation` over `continuationCommand.token` (B1). Also understands
     * the `appendContinuationItemsAction` / `reloadContinuationItemsCommand` wrappers.
     */
    fun extractContinuation(sectionList: JsonObject?): String? {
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
        sectionList.arr("contents")?.lastOrNull()?.asObj()
            ?.obj("continuationItemRenderer")?.obj("continuationEndpoint")
            ?.obj("continuationCommand")?.str("token")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return null
    }

    fun extractBrowseTabs(root: JsonObject): List<Tab> {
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

    fun parseHomePage(root: JsonObject, isFirstPage: Boolean): FeedPage<StandardFeedItem> {
        val sectionList = root.obj("contents")
            ?.obj("singleColumnBrowseResultsRenderer")
            ?.arr("tabs")?.firstOrNull()?.asObj()
            ?.obj("tabRenderer")?.obj("content")
            ?.obj("sectionListRenderer")
            ?: root.obj("continuationContents")?.obj("sectionListContinuation")

        val items = parseSections(sectionList?.arr("contents"))
        val continuation = extractContinuation(sectionList)
        val tabs = if (isFirstPage) extractBrowseTabs(root).takeIf { it.isNotEmpty() } else null
        return items.toFeedPage(nextCursor = continuation, tabs = tabs)
    }

    fun parseSearchSuggestions(root: JsonObject): List<QuickSearchItem> {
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

    fun parseSearchPage(root: JsonObject): FeedPage<StandardFeedItem> {
        val sectionList = root.obj("contents")
            ?.obj("tabbedSearchResultsRenderer")
            ?.arr("tabs")?.firstOrNull()?.asObj()
            ?.obj("tabRenderer")?.obj("content")
            ?.obj("sectionListRenderer")
            ?: root.obj("continuationContents")?.obj("musicShelfContinuation")
            ?: root.obj("continuationContents")?.obj("sectionListContinuation")

        if (sectionList == null) return emptyList<StandardFeedItem>().toFeedPage()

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

    private fun parseSections(contents: JsonArray?): List<StandardFeedItem> {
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

    private fun parseEndpointToItem(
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
            pageType == "MUSIC_PAGE_TYPE_PLAYLIST" || browseId.startsWith("VL") || browseId.startsWith("PL") -> {
                playlist(browseId, title) {
                    this.subtitle = subtitle
                    cover = thumb
                    actions(*defaultContainerActions.toTypedArray())
                }
            }
            else -> null
        }
    }

    fun parseTwoRowItem(obj: JsonObject): MediaItem? {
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

    fun parseResponsiveItem(obj: JsonObject): MediaItem? {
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
        // PLAN C8: fixedColumns[0] is not always a duration (dates, indices, play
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

    private fun extractArtistsFromRuns(textObj: JsonObject?): List<Artist> {
        val runs = extractRuns(textObj)
        val list = mutableListOf<Artist>()
        for (run in runs) {
            val name = run.str("text")?.trim().orEmpty()
            if (name.isEmpty()) continue
            val browse = run.obj("navigationEndpoint")?.obj("browseEndpoint") ?: continue
            val browseId = browse.str("browseId") ?: continue
            val pageType = browse.obj("browseEndpointContextSupportedConfigs")
                ?.obj("browseEndpointContextMusicConfig")?.str("pageType")
            if (pageType == "MUSIC_PAGE_TYPE_ARTIST" || browseId.startsWith("UC")) {
                list += artist(browseId, name)
            }
        }
        return list
    }

    private fun extractAlbumFromRuns(textObj: JsonObject?): Album? {
        for (run in extractRuns(textObj)) {
            val name = run.str("text")?.trim().orEmpty()
            if (name.isEmpty()) continue
            val browse = run.obj("navigationEndpoint")?.obj("browseEndpoint") ?: continue
            val browseId = browse.str("browseId") ?: continue
            val pageType = browse.obj("browseEndpointContextSupportedConfigs")
                ?.obj("browseEndpointContextMusicConfig")?.str("pageType")
            if (pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPREb_")) {
                return album(browseId, name)
            }
        }
        return null
    }

    private fun extractYear(subtitle: String?): Int? {
        if (subtitle.isNullOrBlank()) return null
        val match = Regex("""\b(19|20)\d{2}\b""").find(subtitle)
        return match?.value?.toIntOrNull()
    }

    fun parseAlbumHeader(id: String, root: JsonObject, fallbackTitle: String): Album {
        val header = extractDetailHeader(root)
        val title = header?.let { extractText(it.obj("title")) } ?: fallbackTitle
        val subtitleObj = header?.obj("subtitle")
        val subtitle = extractText(subtitleObj)
        val secondSubtitle = extractText(header?.obj("secondSubtitle"))
        val description = extractText(header?.obj("description")?.obj("musicDescriptionShelfRenderer")?.obj("description"))
            ?: extractText(header?.obj("description"))
        val thumb = extractBestThumbnail(header)
        val artists = extractArtistsFromRuns(header?.obj("straplineTextOne") ?: subtitleObj)
        val year = extractYear(subtitle)
        // Audio playlist id (OLAK5uy_...) is what the like endpoint targets for library saves.
        val audioPlaylistId = header?.str("audioPlaylistId")
        return album(id, title) {
            this.subtitle = listOfNotNull(subtitle, secondSubtitle).joinToString(" • ").ifBlank { null }
            this.description = description
            cover = thumb
            this.artists = artists
            releaseDate = year?.let { PartialDate(it) }
            extras { if (!audioPlaylistId.isNullOrBlank()) put("audioPlaylistId", audioPlaylistId) }
            actions(*defaultAlbumActions.toTypedArray())
        }
    }

    fun parsePlaylistHeader(id: String, root: JsonObject, fallbackTitle: String): Playlist {
        val header = extractDetailHeader(root)
        val title = header?.let { extractText(it.obj("title")) } ?: fallbackTitle
        val subtitleObj = header?.obj("subtitle")
        val subtitle = extractText(subtitleObj)
        val secondSubtitle = extractText(header?.obj("secondSubtitle"))
        val description = extractText(header?.obj("description")?.obj("musicDescriptionShelfRenderer")?.obj("description"))
            ?: extractText(header?.obj("description"))
        val thumb = extractBestThumbnail(header)
        val artists = extractArtistsFromRuns(header?.obj("straplineTextOne") ?: subtitleObj)
        return playlist(id, title) {
            this.subtitle = listOfNotNull(subtitle, secondSubtitle).joinToString(" • ").ifBlank { null }
            this.description = description
            cover = thumb
            this.artists = artists
            actions(*defaultContainerActions.toTypedArray())
        }
    }

    fun parseArtistHeader(id: String, root: JsonObject, fallbackName: String): Artist {
        val header = root.obj("header")?.obj("musicImmersiveHeaderRenderer")
            ?: root.obj("header")?.obj("musicVisualHeaderRenderer")
            ?: extractDetailHeader(root)
        val name = header?.let { extractText(it.obj("title")) } ?: fallbackName
        val description = extractText(header?.obj("description"))
        val thumb = extractBestThumbnail(header)
        // Subscribe button text reflects follow state; subscriber count feeds actions { follow }.
        val subscribeText = extractText(
            header?.obj("subscribeButton")?.obj("buttonRenderer")?.obj("text")
        )?.lowercase()
        val subscribed = when {
            subscribeText == null -> null
            subscribeText.contains("subscribed") || subscribeText.contains("unsubscribe") -> true
            subscribeText.contains("subscribe") -> false
            else -> null
        }
        val followerCount = parseCompactCount(extractText(header?.obj("subscriberCountText")))
        return artist(id, name) {
            bio = description
            cover = thumb
            extras {
                if (subscribed != null) put("subscribed", subscribed.toString())
                if (followerCount != null) put("followerCount", followerCount.toString())
            }
            actions(*defaultArtistActions.toTypedArray())
        }
    }

    fun parseArtistFeed(root: JsonObject): FeedPage<StandardFeedItem> {
        val sectionList = root.obj("contents")
            ?.obj("singleColumnBrowseResultsRenderer")
            ?.arr("tabs")?.firstOrNull()?.asObj()
            ?.obj("tabRenderer")?.obj("content")
            ?.obj("sectionListRenderer")
            ?: root.obj("continuationContents")?.obj("sectionListContinuation")
        return parseSections(sectionList?.arr("contents")).toFeedPage(nextCursor = extractContinuation(sectionList))
    }

    fun parseListTracks(root: JsonObject, parentAlbum: Album? = null): FeedPage<Track> {
        val secondary = root.obj("contents")
            ?.obj("twoColumnBrowseResultsRenderer")
            ?.obj("secondaryContents")
            ?.obj("sectionListRenderer")
        val primary = root.obj("contents")
            ?.obj("singleColumnBrowseResultsRenderer")
            ?.arr("tabs")?.firstOrNull()?.asObj()
            ?.obj("tabRenderer")?.obj("content")
            ?.obj("sectionListRenderer")
        val contShelf = root.obj("continuationContents")?.obj("musicPlaylistShelfContinuation")
            ?: root.obj("continuationContents")?.obj("musicShelfContinuation")
            ?: root.obj("continuationContents")?.obj("sectionListContinuation")

        val shelf = contShelf
            ?: (secondary ?: primary)?.arr("contents")?.firstNotNullOfOrNull { el ->
                val o = el.asObj() ?: return@firstNotNullOfOrNull null
                o.obj("musicPlaylistShelfRenderer") ?: o.obj("musicShelfRenderer")
            }

        val items = shelf?.arr("contents")?.mapIndexedNotNull { idx, el ->
            val renderer = el.asObj()?.obj("musicResponsiveListItemRenderer") ?: return@mapIndexedNotNull null
            val media = parseResponsiveItem(renderer) as? Track ?: return@mapIndexedNotNull null
            if (parentAlbum != null) {
                media.copy(
                    album = media.album ?: parentAlbum,
                    cover = media.cover ?: parentAlbum.cover,
                    artists = media.artists.ifEmpty { parentAlbum.artists },
                    albumOrderNumber = idx + 1,
                )
            } else {
                media
            }
        }.orEmpty()

        val next = extractContinuation(shelf) ?: extractContinuation(secondary ?: primary)
        return items.toFeedPage(nextCursor = next)
    }

    private fun extractDetailHeader(root: JsonObject): JsonObject? {
        root.obj("contents")?.obj("twoColumnBrowseResultsRenderer")
            ?.arr("tabs")?.firstOrNull()?.asObj()
            ?.obj("tabRenderer")?.obj("content")
            ?.obj("sectionListRenderer")?.arr("contents")
            ?.firstOrNull()?.asObj()
            ?.obj("musicResponsiveHeaderRenderer")
            ?.let { return it }
        return root.obj("header")?.obj("musicDetailHeaderRenderer")
            ?: root.obj("header")?.obj("musicResponsiveHeaderRenderer")
            ?: root.obj("header")?.obj("musicEditablePlaylistDetailHeaderRenderer")
                ?.obj("header")?.obj("musicDetailHeaderRenderer")
    }

    // A13: flatten a parsed feed page (e.g. a filtered search response) down to its
    // Track rows, so search-backed tabs can render as plain track lists.
    fun collectFeedTracks(page: FeedPage<StandardFeedItem>): List<Track> {
        val out = mutableListOf<Track>()
        fun collect(item: StandardFeedItem) {
            when (item) {
                is StandardFeedItem.Media -> (item.item as? Track)?.let { out += it }
                is StandardFeedItem.Section -> out += item.items.filterIsInstance<Track>()
                is StandardFeedItem.TrackList -> out += item.tracks
                else -> Unit
            }
        }
        page.items.forEach(::collect)
        return out
    }

    fun parseWatchNextTracks(root: JsonObject): FeedPage<Track> {
        val playlistPanel = root.obj("contents")
            ?.obj("singleColumnMusicWatchNextResultsRenderer")
            ?.obj("tabbedRenderer")?.obj("watchNextTabbedResultsRenderer")
            ?.arr("tabs")?.firstOrNull()?.asObj()
            ?.obj("tabRenderer")?.obj("content")
            ?.obj("musicQueueRenderer")?.obj("content")
            ?.obj("playlistPanelRenderer")
            ?: root.obj("continuationContents")?.obj("playlistPanelContinuation")

        val tracks = playlistPanel?.arr("contents")?.mapNotNull { el ->
            val renderer = el.asObj()?.obj("playlistPanelVideoRenderer") ?: return@mapNotNull null
            val videoId = renderer.str("videoId") ?: return@mapNotNull null
            val title = extractText(renderer.obj("title")) ?: return@mapNotNull null
            val byline = renderer.obj("longBylineText") ?: renderer.obj("shortBylineText")
            val artists = extractArtistsFromRuns(byline)
            val durationMs = parseDurationMs(extractText(renderer.obj("lengthText")))
            val thumb = extractBestThumbnail(renderer)
            track(videoId, title) {
                subtitle = extractText(byline)
                cover = thumb
                this.artists = artists
                this.durationMs = durationMs
                actions(*defaultTrackActions.toTypedArray())
            }
        }.orEmpty()

        val next = extractContinuation(playlistPanel)
        return tracks.toFeedPage(nextCursor = next)
    }

    fun extractLyricsBrowseId(nextRoot: JsonObject): String? {
        val tabs = nextRoot.obj("contents")
            ?.obj("singleColumnMusicWatchNextResultsRenderer")
            ?.obj("tabbedRenderer")?.obj("watchNextTabbedResultsRenderer")
            ?.arr("tabs") ?: return null
        for (tabEl in tabs) {
            val renderer = tabEl.asObj()?.obj("tabRenderer") ?: continue
            val browseId = renderer.obj("endpoint")?.obj("browseEndpoint")?.str("browseId") ?: continue
            val pageType = renderer.obj("endpoint")?.obj("browseEndpoint")
                ?.obj("browseEndpointContextSupportedConfigs")
                ?.obj("browseEndpointContextMusicConfig")?.str("pageType")
            if (pageType == "MUSIC_PAGE_TYPE_TRACK_LYRICS" || browseId.startsWith("MPLYt_")) {
                return browseId
            }
        }
        return null
    }

    fun extractLyricsText(browseRoot: JsonObject): String? {
        val sections = browseRoot.obj("contents")
            ?.obj("sectionListRenderer")?.arr("contents") ?: return null
        for (secEl in sections) {
            val shelf = secEl.asObj()?.obj("musicDescriptionShelfRenderer") ?: continue
            val text = extractText(shelf.obj("description"))
            if (!text.isNullOrBlank()) return text
        }
        return null
    }

    fun extractSyncedLyrics(browseRoot: JsonObject): Lyrics.Line? {
        // PLAN C5: tolerate both the timedLyricsModel wrapper and a bare lyricsData
        // so a profile response-shape change doesn't kill synced lyrics entirely.
        val data = findObjectByKey(browseRoot, "timedLyricsModel")
            ?.obj("lyricsData")?.arr("timedLyricsData")
            ?: browseRoot.obj("lyricsData")?.arr("timedLyricsData")
            ?: findObjectByKey(browseRoot, "lyricsData")?.arr("timedLyricsData")
            ?: return null
        val lines = data.mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val text = obj.str("lyricLine") ?: return@mapNotNull null
            val cue = obj.obj("cueRange") ?: return@mapNotNull null
            val startMs = cue.lng("startTimeMilliseconds") ?: return@mapNotNull null
            val endMs = cue.lng("endTimeMilliseconds") ?: return@mapNotNull null
            Lyrics.LineLyric(
                startMs = startMs,
                endMs = endMs.coerceAtLeast(startMs),
                text = text,
            )
        }
        return if (lines.isNotEmpty()) Lyrics.Line(lines) else null
    }

    fun parseAccountMenu(root: JsonObject): Account? {
        val header = findObjectByKey(root, "activeAccountHeaderRenderer") ?: return null
        val name = extractText(header.obj("accountName")) ?: return null
        val handle = extractText(header.obj("channelHandle"))
        val email = extractText(header.obj("email"))
        val avatar = extractBestThumbnail(header.obj("accountPhoto"))
        val id = handle ?: email ?: name
        return Account(
            id = id,
            name = name,
            avatar = avatar,
            subtitle = handle ?: email,
        )
    }

    private fun findObjectByKey(element: kotlinx.serialization.json.JsonElement, targetKey: String): JsonObject? {
        when (element) {
            is JsonObject -> {
                element[targetKey]?.asObj()?.let { return it }
                for (value in element.values) {
                    findObjectByKey(value, targetKey)?.let { return it }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    findObjectByKey(item, targetKey)?.let { return it }
                }
            }
            else -> {}
        }
        return null
    }

    /** Formats YouTube served ciphered (signatureCipher/cipher, no plain url) — B5 diagnostics. */
    fun countCipheredFormats(playerRoot: JsonObject): Int {
        val streaming = playerRoot.obj("streamingData") ?: return 0
        var count = 0
        for (key in listOf("adaptiveFormats", "formats")) {
            streaming.arr(key)?.forEach { el ->
                val f = el.asObj() ?: return@forEach
                val hasUrl = !f.str("url").isNullOrBlank()
                val isCiphered = !f.str("signatureCipher").isNullOrBlank() ||
                    !f.str("cipher").isNullOrBlank()
                if (!hasUrl && isCiphered) count++
            }
        }
        return count
    }

    /**
     * Stream URL lifetime in ms, from `streamingData.expiresInSeconds` (B4). YouTube sends it as
     * a string on some clients ("21540"), a number on others.
     */
    fun parseStreamExpiryMs(playerRoot: JsonObject): Long? {
        val seconds = playerRoot.obj("streamingData")?.str("expiresInSeconds")?.toLongOrNull()
            ?: return null
        return if (seconds > 0) seconds * 1000L else null
    }

    fun extractAudioFormats(playerRoot: JsonObject, userAgent: String): List<YtmAudioFormat> {
        val streaming = playerRoot.obj("streamingData") ?: return emptyList()
        val rawFormats = buildList {
            streaming.arr("adaptiveFormats")?.forEach { it.asObj()?.let(::add) }
            streaming.arr("formats")?.forEach { it.asObj()?.let(::add) }
        }
        val all = rawFormats.mapNotNull { f ->
            val url = f.str("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val mime = f.str("mimeType") ?: return@mapNotNull null
            if (!mime.startsWith("audio/")) return@mapNotNull null
            val itag = f.int("itag") ?: 0
            val bitrate = f.int("averageBitrate") ?: f.int("bitrate") ?: 0
            val sampleRate = f.int("audioSampleRate")
            val contentLength = f.lng("contentLength")
            YtmAudioFormat(
                itag = itag,
                url = url,
                mimeType = mime.substringBefore(";").trim(),
                bitrate = bitrate,
                sampleRate = sampleRate,
                contentLength = contentLength,
                userAgent = userAgent,
                rawMimeType = mime,
            )
        }
        // PLAN C6: prefer Opus (audio/webm) but never drop AAC wholesale — if the
        // webm streams turn out broken, AAC formats remain as fallbacks.
        return all.sortedWith(
            compareByDescending<YtmAudioFormat> { it.mimeType.contains("webm", ignoreCase = true) }
                .thenByDescending { it.bitrate }
        )
    }

    /**
     * HLS (.m3u8) manifests from a player response. SABR-only clients (IPHONE) expose just
     * `streamingData.hlsManifestUrl`; clients that also serve plain URLs (VISIONOS) expose it
     * alongside them, so this is both the iOS client's playable output and a complement elsewhere.
     * The manifest is a multi-variant master; [extractHlsAudioRendition] narrows it to audio-only.
     */
    fun extractHlsFormats(playerRoot: JsonObject, userAgent: String): List<YtmHlsFormat> {
        val manifest = playerRoot.obj("streamingData")
            ?.str("hlsManifestUrl")
            ?.takeIf { it.isNotBlank() }
            ?: return emptyList()
        return listOf(
            YtmHlsFormat(
                url = manifest,
                mimeType = HLS_MANIFEST_MIME,
                userAgent = userAgent,
            ),
        )
    }

    // #EXT-X-MEDIA attribute extractor: values are quoted (URI="…", GROUP-ID="234") or bare
    // (TYPE=AUDIO, DEFAULT=YES), so capture either form.
    private val hlsMediaAttrRegex = Regex("""([A-Z0-9-]+)=(?:"([^"]*)"|([^",\s]+))""")

    /**
     * The best audio-only rendition from an HLS master manifest's `#EXT-X-MEDIA:TYPE=AUDIO`
     * entries. Prefers AAC-LC (group/itag 234) over HE-AAC (233) — the former needs no SBR —
     * then any audio group. Returns null when the master carries no audio rendition, so the
     * caller keeps the muxed master instead.
     */
    fun extractHlsAudioRendition(masterText: String, userAgent: String): YtmHlsFormat? {
        val renditions = mutableListOf<Pair<Int, String>>()
        for (rawLine in masterText.lineSequence()) {
            val line = rawLine.trim()
            if (!line.startsWith("#EXT-X-MEDIA:")) continue
            val attrs = hlsMediaAttrRegex.findAll(line).associate { match ->
                val key = match.groupValues[1]
                val value = match.groupValues[2].ifEmpty { match.groupValues[3] }
                key to value
            }
            if (attrs["TYPE"] != "AUDIO") continue
            val uri = attrs["URI"]?.takeIf { it.isNotBlank() } ?: continue
            renditions += (attrs["GROUP-ID"]?.toIntOrNull() ?: 0) to uri
        }
        if (renditions.isEmpty()) return null
        val best = renditions.firstOrNull { it.first == 234 }
            ?: renditions.firstOrNull { it.first == 233 }
            ?: renditions.maxByOrNull { it.first }
            ?: return null
        return YtmHlsFormat(
            url = best.second,
            mimeType = HLS_MANIFEST_MIME,
            userAgent = userAgent,
            itag = best.first.takeIf { it > 0 },
            isAudioOnly = true,
        )
    }

    /** Stable streamable id for an HLS format, so B4 re-resolve can find it again. */
    fun hlsStreamableId(fmt: YtmHlsFormat): String = when {
        fmt.isAudioOnly && fmt.itag != null -> "hls_audio_${fmt.itag}"
        fmt.isAudioOnly -> "hls_audio"
        else -> "hls_master"
    }

    /** Extract the codecs parameter (e.g. `opus`, `mp4a.40.2`) from a raw mimeType. */
    fun codecFromMime(mime: String?): String? {
        if (mime.isNullOrBlank()) return null
        val match = Regex("""codecs="?([^";,\s]+)""").find(mime) ?: return null
        return match.groupValues[1].lowercase()
    }

    /** Human-readable codec name for user-facing streamable labels. */
    fun codecLabel(mime: String?): String? = when (val codecs = codecFromMime(mime)) {
        null -> null
        "opus" -> "OPUS"
        "vorbis" -> "VORBIS"
        "flac" -> "FLAC"
        "ec-3" -> "EC3"
        "ac-3" -> "AC3"
        else -> if (codecs.startsWith("mp4a")) "AAC" else codecs.uppercase()
    }

    private fun mapVideoType(musicVideoType: String?): Track.Type = when (musicVideoType) {
        "MUSIC_VIDEO_TYPE_OMV",
        "MUSIC_VIDEO_TYPE_UGC",
        "MUSIC_VIDEO_TYPE_OFFICIAL_SOURCE_MUSIC",
        -> Track.Type.VideoSong
        "MUSIC_VIDEO_TYPE_PODCAST_EPISODE" -> Track.Type.Podcast
        else -> Track.Type.Song
    }

    fun extractVideoFormats(playerRoot: JsonObject, userAgent: String): List<YtmVideoFormat> {
        val streaming = playerRoot.obj("streamingData") ?: return emptyList()
        val parsed = mutableListOf<YtmVideoFormat>()

        fun parseList(arr: JsonArray?, isMuxed: Boolean) {
            if (arr == null) return
            for (el in arr) {
                val f = el.asObj() ?: continue
                val url = f.str("url")?.takeIf { it.isNotBlank() } ?: continue
                val mimeRaw = f.str("mimeType") ?: continue
                if (!mimeRaw.startsWith("video/")) continue
                // Skip AV1 (av01) which often renders black without a dedicated decoder on Windows Media Foundation
                if (mimeRaw.contains("av01", ignoreCase = true)) continue
                val itag = f.int("itag") ?: 0
                val bitrate = f.int("averageBitrate") ?: f.int("bitrate") ?: 0
                val width = f.int("width") ?: 0
                val height = f.int("height") ?: 0
                val qualityLabel = f.str("qualityLabel")
                parsed += YtmVideoFormat(
                    itag = itag,
                    url = url,
                    mimeType = mimeRaw.substringBefore(";").trim(),
                    bitrate = bitrate,
                    width = width,
                    height = height,
                    qualityLabel = qualityLabel,
                    isMuxed = isMuxed,
                    userAgent = userAgent,
                    rawMimeType = mimeRaw,
                )
            }
        }

        // Adaptive video-only formats (paired with Opus audio via StreamMedia.Merged)
        parseList(streaming.arr("adaptiveFormats"), isMuxed = false)
        // Progressive muxed formats as fallback
        parseList(streaming.arr("formats"), isMuxed = true)

        // Deduplicate by (height, mimeType), preferring H.264/MP4 (native Windows Media Foundation decoder)
        return parsed
            .sortedWith(
                compareByDescending<YtmVideoFormat> { it.height }
                    .thenByDescending { it.mimeType == "video/mp4" }
                    .thenByDescending { !it.isMuxed }
                    .thenByDescending { it.bitrate }
            )
            .distinctBy { (it.height to it.mimeType) }
            .take(8)
    }

    /**
     * Listening-history ping data from a player response (limusic `playback_ping` /
     * SimpMusic `initPlayback`): `playbackTracking.videostatsPlaybackUrl.baseUrl` plus the
     * response's `cpn`. Both are required for the ping; either missing means no reporting.
     */
    fun extractPlaybackTracking(playerRoot: JsonObject): Pair<String?, String?> {
        val tracking = playerRoot.obj("playbackTracking")
        val url = tracking?.obj("videostatsPlaybackUrl")?.str("baseUrl")
            ?.takeIf { it.isNotBlank() }
        return url to playerRoot.str("cpn")?.takeIf { it.isNotBlank() }
    }

    fun extractTrackFromPlayer(
        fallback: Track,
        playerRoot: JsonObject,
        audioFormats: List<YtmAudioFormat>,
        videoFormats: List<YtmVideoFormat>,
        hlsFormats: List<YtmHlsFormat> = emptyList(),
        resolvedAtMs: Long? = null,
        expiresAtMs: Long? = null,
        resolvedClientName: String? = null,
    ): Track {
        val vd = playerRoot.obj("videoDetails")
        val title = vd?.str("title")?.takeIf { it.isNotBlank() } ?: fallback.title
        val author = vd?.str("author")?.takeIf { it.isNotBlank() }
        val durationMs = vd?.lng("lengthSeconds")?.let { it * 1000L } ?: fallback.durationMs
        val thumb = extractBestThumbnail(vd?.obj("thumbnail")) ?: fallback.cover
        val artists = fallback.artists.ifEmpty {
            if (author != null) listOf(artist(vd.str("channelId") ?: "author:$author", author)) else emptyList()
        }
        val audioStreamables = audioFormats.map { fmt ->
            val kbps = (fmt.bitrate / 1000).coerceAtLeast(1)
            // PLAN C6: label from the actual codecs parameter, not just the container.
            val codec = YtmParsers.codecLabel(fmt.rawMimeType)
                ?: if (fmt.mimeType.contains("webm")) "OPUS" else "AAC"
            Streamable(
                id = "itag_${fmt.itag}",
                kind = Streamable.Kind.Audio,
                quality = kbps,
                label = "$codec ${kbps}k",
                mimeType = fmt.mimeType,
                bitrate = fmt.bitrate,
                sampleRate = fmt.sampleRate,
                extras = buildMap {
                    put("url", fmt.url)
                    put("ua", fmt.userAgent)
                    put("mime", fmt.mimeType)
                    // B4: let stream {} detect expired googlevideo URLs and re-resolve.
                    resolvedAtMs?.let { put("fetchedAtMs", it.toString()) }
                    expiresAtMs?.let { put("expiresAtMs", it.toString()) }
                },
            )
        }
        val bestAudio = audioFormats.firstOrNull { it.mimeType.contains("webm", ignoreCase = true) }
            ?: audioFormats.firstOrNull()
        val videoStreamables = videoFormats.mapNotNull { fmt ->
            val resLabel = fmt.qualityLabel ?: if (fmt.height > 0) "${fmt.height}p" else "Video"
            val container = if (fmt.mimeType.contains("mp4")) "MP4" else "WEBM"
            val videoCodec = YtmParsers.codecLabel(fmt.rawMimeType)
            val isMerged = !fmt.isMuxed
            if (isMerged && bestAudio == null) return@mapNotNull null
            val extras = buildMap {
                put("url", fmt.url)
                put("ua", fmt.userAgent)
                put("mime", fmt.mimeType)
                resolvedAtMs?.let { put("fetchedAtMs", it.toString()) }
                expiresAtMs?.let { put("expiresAtMs", it.toString()) }
                if (isMerged && bestAudio != null) {
                    put("mode", "merged")
                    put("audioUrl", bestAudio.url)
                    put("audioUa", bestAudio.userAgent)
                    put("audioMime", bestAudio.mimeType)
                } else {
                    put("mode", "muxed")
                }
            }
            Streamable(
                id = "v_itag_${fmt.itag}",
                kind = Streamable.Kind.Video,
                quality = fmt.height.coerceAtLeast(1),
                label = if (videoCodec != null) "$resLabel ($videoCodec · $container)" else "$resLabel ($container)",
                mimeType = fmt.mimeType,
                bitrate = fmt.bitrate,
                extras = extras,
            )
        }
        // HLS complements the plain audio selections — appended after them so the C6 webm/AAC
        // ordering is untouched — and is the only selection when a SABR-only client resolved.
        val hlsStreamables = hlsFormats.map { fmt ->
            Streamable(
                id = hlsStreamableId(fmt),
                kind = Streamable.Kind.Audio,
                quality = 0,
                label = if (fmt.isAudioOnly) "HLS Audio" else "HLS",
                mimeType = fmt.mimeType,
                bitrate = fmt.bitrate.takeIf { it > 0 },
                extras = buildMap {
                    put("url", fmt.url)
                    put("ua", fmt.userAgent)
                    put("mime", fmt.mimeType)
                    put("format", "hls")
                    put("hlsAudioOnly", fmt.isAudioOnly.toString())
                    // B4: same expiry/re-resolve metadata the plain streamables carry.
                    resolvedAtMs?.let { put("fetchedAtMs", it.toString()) }
                    expiresAtMs?.let { put("expiresAtMs", it.toString()) }
                },
            )
        }
        val isOfficialVideo = fallback.type == Track.Type.VideoSong ||
            fallback.type == Track.Type.Video ||
            fallback.type == Track.Type.HorizontalVideo
        // Echo 0.2.0 does not have a finished video player yet, so expose audio-only Opus streams
        // and keep Track.Type.Song so the player renders album artwork instead of a black surface.
        // Listening history: carry the player response's videostats ping data in the track
        // extras so tracker { mark } can report the play later (see YtmHistory.kt).
        val (pingUrl, pingCpn) = extractPlaybackTracking(playerRoot)
        val pingUa = (audioStreamables.firstOrNull() ?: videoStreamables.firstOrNull())?.let { st ->
            st.extras["ua"]
        }
        val historyExtras = buildMap {
            if (!pingUrl.isNullOrBlank()) put(YtmHistoryExtras.PLAYBACK_URL, pingUrl)
            if (!pingCpn.isNullOrBlank()) put(YtmHistoryExtras.CPN, pingCpn)
            if (!resolvedClientName.isNullOrBlank()) put(YtmHistoryExtras.CLIENT, resolvedClientName)
            if (!pingUa.isNullOrBlank()) put(YtmHistoryExtras.USER_AGENT, pingUa)
        }
        return fallback.copy(
            title = title,
            type = if (isOfficialVideo) Track.Type.Song else fallback.type,
            artists = artists,
            durationMs = durationMs,
            cover = thumb,
            streamables = audioStreamables + hlsStreamables,
            actions = if (fallback.actions.isEmpty()) defaultTrackActions else fallback.actions,
            extras = fallback.extras + historyExtras,
        )
    }
}
