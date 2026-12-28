package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.Capability
import dev.brahmkshatriya.echo.models.track
import dev.brahmkshatriya.echo.testing.EchoTestConfig
import dev.brahmkshatriya.echo.testing.test
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Listening-history ("send back listening data to Google") reporting. */
class YtmHistoryTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun pingUrlChainsStatsParamsOntoBaseUrl() {
        assertEquals(
            "https://s.youtube.com/api/stats/playback?ns=yt&docid=abc" +
                "&c=VISIONOS&cpn=12345&ver=2",
            buildPlaybackPingUrl(
                "https://s.youtube.com/api/stats/playback?ns=yt&docid=abc",
                "VISIONOS",
                "12345",
            ),
        )
    }

    @Test
    fun pingUrlAddsQuestionMarkWhenBaseUrlHasNoQuery() {
        assertEquals(
            "https://s.youtube.com/api/stats/playback?c=WEB_REMIX&cpn=x&ver=2",
            buildPlaybackPingUrl("https://s.youtube.com/api/stats/playback", "WEB_REMIX", "x"),
        )
    }

    @Test
    fun pingUrlIsNullWithoutBaseUrl() {
        assertNull(buildPlaybackPingUrl(null, "WEB_REMIX", "x"))
        assertNull(buildPlaybackPingUrl("", "WEB_REMIX", "x"))
        assertNull(buildPlaybackPingUrl("   ", "WEB_REMIX", "x"))
    }

    @Test
    fun thresholdIsHalfCappedAtThirtySeconds() {
        assertEquals(30_000L, historyThresholdMs(null))
        assertEquals(30_000L, historyThresholdMs(500L))
        assertEquals(20_000L, historyThresholdMs(40_000L))
        assertEquals(30_000L, historyThresholdMs(200_000L))
        assertEquals(30_000L, historyThresholdMs(10_000_000L))
    }

    @Test
    fun reportingRequiresToggleAndSignIn() {
        assertTrue(canReportListeningHistory(toggleEnabled = true, signedIn = true))
        assertFalse(canReportListeningHistory(toggleEnabled = false, signedIn = true))
        assertFalse(canReportListeningHistory(toggleEnabled = true, signedIn = false))
        assertFalse(canReportListeningHistory(toggleEnabled = false, signedIn = false))
    }

    @Test
    fun extractPlaybackTrackingReadsVideostatsAndCpn() {
        val root = json(
            """
            {
              "cpn": "cpnXYZ",
              "playbackTracking": {
                "videostatsPlaybackUrl": {
                  "baseUrl": "https://s.youtube.com/api/stats/playback?ns=yt&docid=vid1"
                },
                "videostatsWatchtimeUrl": {
                  "baseUrl": "https://s.youtube.com/api/stats/watchtime?ns=yt"
                }
              }
            }
            """.trimIndent(),
        )
        val (url, cpn) = YtmParsers.extractPlaybackTracking(root)
        assertEquals("https://s.youtube.com/api/stats/playback?ns=yt&docid=vid1", url)
        assertEquals("cpnXYZ", cpn)
    }

    @Test
    fun extractPlaybackTrackingToleratesMissingBlocks() {
        val (url, cpn) = YtmParsers.extractPlaybackTracking(json("""{"cpn": "x"}"""))
        assertNull(url)
        assertEquals("x", cpn)
    }

    @Test
    fun trackFromPlayerCarriesHistoryExtras() {
        val playerRoot = json(
            """
            {
              "cpn": "cpnABC",
              "videoDetails": { "title": "Song", "lengthSeconds": "180" },
              "playbackTracking": {
                "videostatsPlaybackUrl": {
                  "baseUrl": "https://s.youtube.com/api/stats/playback?ns=yt&docid=vid1"
                }
              },
              "streamingData": {
                "adaptiveFormats": [
                  {
                    "itag": 140,
                    "url": "https://googlevideo/v/140",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "averageBitrate": 128000
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        val formats = YtmParsers.extractAudioFormats(playerRoot, "TEST-UA")
        val result = YtmParsers.extractTrackFromPlayer(
            track("vid1", "Fallback"),
            playerRoot,
            formats,
            emptyList(),
            resolvedClientName = "VISIONOS",
        )
        assertEquals("https://s.youtube.com/api/stats/playback?ns=yt&docid=vid1",
            result.extras[YtmHistoryExtras.PLAYBACK_URL])
        assertEquals("cpnABC", result.extras[YtmHistoryExtras.CPN])
        assertEquals("VISIONOS", result.extras[YtmHistoryExtras.CLIENT])
        assertEquals("TEST-UA", result.extras[YtmHistoryExtras.USER_AGENT])
    }

    @Test
    fun trackFromPlayerWithoutTrackingHasNoHistoryExtras() {
        val playerRoot = json(
            """
            {
              "videoDetails": { "title": "Song" },
              "streamingData": {
                "adaptiveFormats": [
                  {
                    "itag": 140,
                    "url": "https://googlevideo/v/140",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "averageBitrate": 128000
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        val formats = YtmParsers.extractAudioFormats(playerRoot, "TEST-UA")
        val result = YtmParsers.extractTrackFromPlayer(
            track("vid1", "Fallback"),
            playerRoot,
            formats,
            emptyList(),
        )
        assertFalse(YtmHistoryExtras.PLAYBACK_URL in result.extras)
        assertFalse(YtmHistoryExtras.CPN in result.extras)
    }

    @Test
    fun extensionRegistersTrackerMarkCapability() = runTest(timeout = 30.seconds) {
        ytmExtension.test(start = false, configure = {
            id = "ytm"
            packageId = "dev.brahmkshatriya.echo.extension.ytm"
            name = "YouTube Music"
            version = "1.0.0"
            permissions {
                http("*.youtube.com")
                storage()
                credentials()
            }
        }) {
            assertTrue(Capability.TrackerMark in extension.capabilities)
        }
    }
}