package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.EchoException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Envelope-vs-empty-result contract for the feed/item parsers: an HTTP 200 response whose
 * root holds NONE of the content containers a parser reads must throw (unrecognised shape),
 * while a recognised envelope that legitimately holds zero rows must return an empty page.
 *
 * Fixtures below are validated real InnerTube shapes trimmed to the fields the parsers read.
 */
class YtmParserEnvelopeTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun assertUnrecognised(parserName: String, block: () -> Unit) {
        val e = assertFailsWith(EchoException::class, block)
        val message = e.message ?: ""
        assertTrue(
            message.contains(parserName),
            "expected error message to name $parserName, got: $message",
        )
        assertTrue(
            message.contains("expected"),
            "expected error message to describe the expected shape, got: $message",
        )
    }

    // --- fixtures ------------------------------------------------------------------------

    private val emptyHomeRoot =
        """{"contents":{"singleColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[]}}}}]}}}"""

    private val homeWithShelf =
        """{"contents":{"singleColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[{"musicShelfRenderer":{"title":{"runs":[{"text":"Quick picks"}]},"contents":[{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"vid1"},"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Song One"}]}}},{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Artist One"}]}}}]}}]}}]}}}}]}}}"""

    private val chipCloudHomeRoot =
        """{"contents":{"singleColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"header":{"chipCloudRenderer":{"chips":[{"chipCloudChipRenderer":{"text":{"runs":[{"text":"For You"}]},"navigationEndpoint":{"browseEndpoint":{"browseId":"FEmusic_home","params":"cfabc"}}}}]}},"contents":[]}}}}]}}}"""

    private val searchNoResultsRoot =
        """{"contents":{"tabbedSearchResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[{"musicShelfRenderer":{"title":{"runs":[{"text":"No results found"}]},"contents":[]}}]}}}}]}}}"""

    private val watchNextEmptyRoot =
        """{"contents":{"singleColumnMusicWatchNextResultsRenderer":{"tabbedRenderer":{"watchNextTabbedResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"musicQueueRenderer":{"content":{"playlistPanelRenderer":{"contents":[]}}}}}}]}}}}}"""

    private val watchNextWithRowsRoot =
        """{"contents":{"singleColumnMusicWatchNextResultsRenderer":{"tabbedRenderer":{"watchNextTabbedResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"musicQueueRenderer":{"content":{"playlistPanelRenderer":{"contents":[{"playlistPanelVideoRenderer":{"videoId":"wn1","title":{"runs":[{"text":"Watch Next Song"}]},"longBylineText":{"runs":[{"text":"Some Artist","navigationEndpoint":{"browseEndpoint":{"browseId":"UCabc","browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_ARTIST"}}}}}]},"lengthText":{"runs":[{"text":"3:21"}]}}}]}}}}}}]}}}}}"""

    private val headerOnlyBrowseRoot =
        """{"contents":{"twoColumnBrowseResultsRenderer":{"secondaryContents":{"sectionListRenderer":{"contents":[{"musicResponsiveHeaderRenderer":{}}]}}}}}"""

    // Trimmed real podcast-show browse (browseId MPSPPL…): episodes are
    // musicMultiRowListItemRenderer rows inside a plain musicShelfRenderer.
    private val podcastBrowseRoot =
        """{"contents":{"twoColumnBrowseResultsRenderer":{"secondaryContents":{"sectionListRenderer":{"contents":[{"musicShelfRenderer":{"contents":[{"musicMultiRowListItemRenderer":{"title":{"runs":[{"text":"Joe Rogan Experience #2601"}]},"subtitle":{"runs":[{"text":"1.5M views"},{"text":" • "},{"text":"4d ago"}]},"overlay":{"musicItemThumbnailOverlayRenderer":{"content":{"musicPlayButtonRenderer":{"playNavigationEndpoint":{"watchEndpoint":{"videoId":"pod1","watchEndpointMusicSupportedConfigs":{"watchEndpointMusicConfig":{"musicVideoType":"MUSIC_VIDEO_TYPE_PODCAST_EPISODE"}}}}}}}}}}],"continuations":[{"nextContinuationData":{"continuation":"podcastctok"}}]}}]}}}}}"""

    // --- parseHomePage ---------------------------------------------------------------------

    @Test
    fun parseHomePageThrowsOnUnrecognisedRoot() {
        assertUnrecognised("parseHomePage") { parseHomePage(json("""{}"""), isFirstPage = true) }
        assertUnrecognised("parseHomePage") {
            parseHomePage(json("""{"contents":{"someFutureRenderer":{}}}"""), isFirstPage = true)
        }
        assertUnrecognised("parseHomePage") {
            parseHomePage(json("""{"someError":{"code":"error"}}"""), isFirstPage = false)
        }
    }

    @Test
    fun parseHomePageReturnsEmptyPageForRecognisedButEmptyRoot() {
        val page = parseHomePage(json(emptyHomeRoot), isFirstPage = true)
        assertEquals(0, page.items.size)
        // Continuation-shaped empty home is recognised too.
        val cont = parseHomePage(
            json("""{"continuationContents":{"sectionListContinuation":{"contents":[]}}}"""),
            isFirstPage = false,
        )
        assertEquals(0, cont.items.size)
    }

    @Test
    fun parseHomePageStillParsesRowsAndTabs() {
        val page = parseHomePage(json(homeWithShelf), isFirstPage = true)
        assertEquals(1, page.items.size)
        val tabbed = parseHomePage(json(chipCloudHomeRoot), isFirstPage = true)
        assertEquals(1, tabbed.tabs?.size)
        assertEquals("For You", tabbed.tabs?.firstOrNull()?.title)
    }

    // --- parseArtistFeed -------------------------------------------------------------------

    @Test
    fun parseArtistFeedThrowsOnUnrecognisedRoot() {
        assertUnrecognised("parseArtistFeed") { parseArtistFeed(json("""{}""")) }
        assertUnrecognised("parseArtistFeed") {
            parseArtistFeed(json("""{"header":{"musicImmersiveHeaderRenderer":{}}}"""))
        }
    }

    @Test
    fun parseArtistFeedReturnsEmptyPageForRecognisedButEmptyRoots() {
        assertEquals(0, parseArtistFeed(json(emptyHomeRoot)).items.size)
        assertEquals(
            0,
            parseArtistFeed(
                json("""{"continuationContents":{"sectionListContinuation":{"contents":[]}}}"""),
            ).items.size,
        )
    }

    // --- extractBrowseTabs -------------------------------------------------------------------

    @Test
    fun extractBrowseTabsThrowsOnUnrecognisedRoot() {
        assertUnrecognised("extractBrowseTabs") { extractBrowseTabs(json("""{}""")) }
        assertUnrecognised("extractBrowseTabs") {
            extractBrowseTabs(json("""{"status":"ok"}"""))
        }
    }

    @Test
    fun extractBrowseTabsReturnsEmptyForRecognisedRootWithoutChipCloud() {
        // A recognised home/library page without a chip cloud legitimately has no tabs.
        assertEquals(0, extractBrowseTabs(json(emptyHomeRoot)).size)
        assertEquals(1, extractBrowseTabs(json(chipCloudHomeRoot)).size)
    }

    // --- parseSearchPage ---------------------------------------------------------------------

    @Test
    fun parseSearchPageThrowsOnUnrecognisedRoot() {
        assertUnrecognised("parseSearchPage") { parseSearchPage(json("""{}""")) }
        assertUnrecognised("parseSearchPage") {
            parseSearchPage(json("""{"contents":{"widgetShelfRenderer":{}}}"""))
        }
    }

    @Test
    fun parseSearchPageReturnsEmptyPageForNoResultsShelf() {
        // A genuine "no hits" search still arrives as a tabbedSearchResultsRenderer with a
        // shelf that holds zero rows.
        assertEquals(0, parseSearchPage(json(searchNoResultsRoot)).items.size)
        // Recognised continuation envelopes with zero rows are empty pages, not errors.
        assertEquals(
            0,
            parseSearchPage(
                json("""{"continuationContents":{"musicShelfContinuation":{"contents":[]}}}"""),
            ).items.size,
        )
        assertEquals(
            0,
            parseSearchPage(
                json("""{"continuationContents":{"sectionListContinuation":{"contents":[]}}}"""),
            ).items.size,
        )
    }

    // --- parseListTracks -----------------------------------------------------------------------

    @Test
    fun parseListTracksThrowsOnUnrecognisedRoot() {
        assertUnrecognised("parseListTracks") { parseListTracks(json("""{}""")) }
        assertUnrecognised("parseListTracks") {
            parseListTracks(json("""{"error":{"message":"gone"}}"""))
        }
    }

    @Test
    fun parseListTracksReturnsEmptyPageForRecognisedButEmptyRoots() {
        // Playlist/album page with a header but no track shelf.
        assertEquals(0, parseListTracks(json(headerOnlyBrowseRoot)).items.size)
        // Empty continuation shelf.
        assertEquals(
            0,
            parseListTracks(
                json("""{"continuationContents":{"musicPlaylistShelfContinuation":{"contents":[]}}}"""),
            ).items.size,
        )
        // Recognised wrapper with no appended rows at all.
        assertEquals(0, parseListTracks(json("""{"onResponseReceivedEndpoints":[]}""")).items.size)
    }

    @Test
    fun parseListTracksReadsPodcastEpisodeShelves() {
        val page = parseListTracks(json(podcastBrowseRoot))
        assertEquals(listOf("pod1"), page.items.map { it.id })
        val episode = page.items.first()
        assertEquals(dev.brahmkshatriya.echo.models.Track.Type.Podcast, episode.type)
        assertEquals("Joe Rogan Experience #2601", episode.title)
        assertEquals("podcastctok", page.nextCursor)
        // Continuation pages of the same shelf carry the same multi-row shape.
        val cont = parseListTracks(
            json(
                """{"continuationContents":{"musicShelfContinuation":{"contents":[{"musicMultiRowListItemRenderer":{"title":{"runs":[{"text":"Episode Two"}]},"onTap":{"watchEndpoint":{"videoId":"pod2"}}}}]}}}""",
            ),
        )
        assertEquals(listOf("pod2"), cont.items.map { it.id })
    }

    @Test
    fun parseListTracksReadsRowsAppendedViaReceivedEndpoints() {
        val row =
            """{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"endp1"},""" +
            """"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Endpoint Track"}]}}}]}}"""
        val page = parseListTracks(
            json(
                """{"onResponseReceivedEndpoints":[{"appendContinuationItemsAction":{"continuationItems":[$row]}}]}""",
            ),
        )
        assertEquals(listOf("endp1"), page.items.map { it.id })
    }

    // --- parseWatchNextTracks --------------------------------------------------------------------

    @Test
    fun parseWatchNextTracksThrowsOnUnrecognisedRoot() {
        assertUnrecognised("parseWatchNextTracks") { parseWatchNextTracks(json("""{}""")) }
        assertUnrecognised("parseWatchNextTracks") {
            parseWatchNextTracks(json("""{"contents":{"someFutureRenderer":{}}}"""))
        }
    }

    @Test
    fun parseWatchNextTracksReturnsEmptyPageForRecognisedButEmptyRoots() {
        assertEquals(0, parseWatchNextTracks(json(watchNextEmptyRoot)).items.size)
        assertEquals(
            0,
            parseWatchNextTracks(
                json("""{"continuationContents":{"playlistPanelContinuation":{"contents":[]}}}"""),
            ).items.size,
        )
    }

    @Test
    fun parseWatchNextTracksStillParsesPanelRows() {
        val page = parseWatchNextTracks(json(watchNextWithRowsRoot))
        assertEquals(1, page.items.size)
        val track = page.items.first()
        assertEquals("wn1", track.id)
        assertEquals(201_000L, track.durationMs)
        assertEquals("Some Artist", track.artists.firstOrNull()?.name)
    }
}