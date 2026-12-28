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

internal val defaultTrackActions = setOf(
    ItemAction.Play, ItemAction.Radio, ItemAction.Share, ItemAction.Like, ItemAction.Save,
)

internal val defaultContainerActions = setOf(ItemAction.Play, ItemAction.Radio, ItemAction.Share)

internal val defaultAlbumActions = setOf(ItemAction.Play, ItemAction.Radio, ItemAction.Share, ItemAction.Save)

internal val defaultArtistActions = setOf(ItemAction.Radio, ItemAction.Share, ItemAction.Follow)


/**
 * Parse chapters from a video description containing timestamped tracklist lines.
 * Returns an empty list unless at least two ascending timestamps are found, so ordinary
 * song descriptions never produce spurious chapters.
 */
internal fun extractChapters(description: String?, durationMs: Long?): List<Chapter> {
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


// Timestamped tracklist lines from DJ mix / podcast descriptions, e.g.
// "00:04:23 | 2. Love Of Yesterday - Paul Lock" or "1:02:05 - Title".
internal val chapterTimestampRegex = Regex(
    """^(?:\d{1,3}:){0,2}\d{1,2}:\d{2}(?:\.\d{1,3})?(?:\s+.*)?$""",
)

internal val chapterTimestampHeadRegex = Regex(
    """^((?:\d{1,3}:){0,2})(\d{1,2}):(\d{2})(?:\.\d{1,3})?\s*[-–—|:•.)]?\s*(.*)$""",
)

/**
 * Parse chapters from a video description containing timestamped tracklist lines.
 * Returns an empty list unless at least two ascending timestamps are found, so ordinary
 * song descriptions never produce spurious chapters.
 */


/**
 * The album's own audio playlist id (`OLAK5uy_…`), read from its track rows' watch endpoints.
 * Scoped to `musicResponsiveListItemRenderer` rows so carousels of other albums don't leak in.
 */
internal fun extractAlbumAudioPlaylistId(root: JsonObject): String? {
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
 * `nextContinuationData.continuation` over `continuationCommand.token`. Also understands
 * the `appendContinuationItemsAction` / `reloadContinuationItemsCommand` wrappers.
 */


internal fun extractArtistsFromRuns(textObj: JsonObject?): List<Artist> {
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


internal fun extractAlbumFromRuns(textObj: JsonObject?): Album? {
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


internal fun extractYear(subtitle: String?): Int? {
    if (subtitle.isNullOrBlank()) return null
    val match = Regex("""\b(19|20)\d{2}\b""").find(subtitle)
    return match?.value?.toIntOrNull()
}


internal fun parseAlbumHeader(id: String, root: JsonObject, fallbackTitle: String): Album {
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


internal fun parsePlaylistHeader(id: String, root: JsonObject, fallbackTitle: String): Playlist {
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


internal fun parseArtistHeader(id: String, root: JsonObject, fallbackName: String): Artist {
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


internal fun parseListTracks(root: JsonObject, parentAlbum: Album? = null): FeedPage<Track> {
    // Every shape this parser reads is wrapped in one of these containers; a response
    // with none of them is unrecognised, not "an empty playlist".
    if (
        !root.containsKey("contents") && !root.containsKey("continuationContents") &&
        !root.containsKey("onResponseReceivedActions") && !root.containsKey("onResponseReceivedEndpoints")
    ) {
        unrecognizedResponse(
            "parseListTracks",
            "contents, continuationContents, or onResponseReceivedActions/"
                + "onResponseReceivedEndpoints",
        )
    }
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

    // Continuation pages arrive wrapped: onResponseReceivedActions[].appendContinuationItemsAction
    // carries the rows under continuationItems (verified live on WEB_REMIX, 2026-12).
    // appendContinuationItemsAction can arrive under either wrapper; reading both keeps
    // the recognised onResponseReceivedEndpoints envelope from silently yielding zero rows.
    val appended = listOfNotNull(
        root.arr("onResponseReceivedActions"),
        root.arr("onResponseReceivedEndpoints"),
    ).flatten().firstNotNullOfOrNull { el ->
        el.asObj()?.obj("appendContinuationItemsAction")
    }
    val browseShelf = (secondary ?: primary)?.arr("contents")?.firstNotNullOfOrNull { el ->
        val o = el.asObj() ?: return@firstNotNullOfOrNull null
        o.obj("musicPlaylistShelfRenderer") ?: o.obj("musicShelfRenderer")
    }

    val rows = contShelf?.arr("contents")
        ?: appended?.arr("continuationItems")
        ?: browseShelf?.arr("contents")

    val items = rows?.mapIndexedNotNull { idx, el ->
        val row = el.asObj() ?: return@mapIndexedNotNull null
        // Podcast episode shelves carry musicMultiRowListItemRenderer rows; everything
        // else is the familiar musicResponsiveListItemRenderer.
        val media = (row.obj("musicResponsiveListItemRenderer")?.let(::parseResponsiveItem)
            ?: row.obj("musicMultiRowListItemRenderer")?.let(::parseMultiRowItem)) as? Track
            ?: return@mapIndexedNotNull null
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

    val next = extractContinuation(contShelf ?: appended ?: browseShelf)
        ?: extractContinuation(secondary ?: primary)
    return items.toFeedPage(nextCursor = next)
}


internal fun extractDetailHeader(root: JsonObject): JsonObject? {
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

// Flatten a parsed feed page (e.g. a filtered search response) down to its
// Track rows, so search-backed tabs can render as plain track lists.
internal fun collectFeedTracks(page: FeedPage<StandardFeedItem>): List<Track> {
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


internal fun parseWatchNextTracks(root: JsonObject): FeedPage<Track> {
    val playlistPanel = root.obj("contents")
        ?.obj("singleColumnMusicWatchNextResultsRenderer")
        ?.obj("tabbedRenderer")?.obj("watchNextTabbedResultsRenderer")
        ?.arr("tabs")?.firstOrNull()?.asObj()
        ?.obj("tabRenderer")?.obj("content")
        ?.obj("musicQueueRenderer")?.obj("content")
        ?.obj("playlistPanelRenderer")
        ?: root.obj("continuationContents")?.obj("playlistPanelContinuation")

    // A watch-next response with neither envelope is unrecognised; an empty
    // playlistPanelRenderer/playlistPanelContinuation is a legitimate zero-track result.
    if (
        root.obj("contents")?.containsKey("singleColumnMusicWatchNextResultsRenderer") != true &&
        root.obj("continuationContents")?.containsKey("playlistPanelContinuation") != true
    ) {
        unrecognizedResponse(
            "parseWatchNextTracks",
            "contents.singleColumnMusicWatchNextResultsRenderer.tabs[].tabRenderer.content."
                + "musicQueueRenderer.content.playlistPanelRenderer or "
                + "continuationContents.playlistPanelContinuation",
        )
    }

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


internal fun mapVideoType(musicVideoType: String?): Track.Type = when (musicVideoType) {
    "MUSIC_VIDEO_TYPE_OMV",
    "MUSIC_VIDEO_TYPE_UGC",
    "MUSIC_VIDEO_TYPE_OFFICIAL_SOURCE_MUSIC",
    -> Track.Type.VideoSong
    "MUSIC_VIDEO_TYPE_PODCAST_EPISODE" -> Track.Type.Podcast
    else -> Track.Type.Song
}


internal fun parseAccountMenu(root: JsonObject): Account? {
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


internal fun findObjectByKey(element: kotlinx.serialization.json.JsonElement, targetKey: String): JsonObject? {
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
