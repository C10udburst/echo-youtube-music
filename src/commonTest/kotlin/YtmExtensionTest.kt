package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.Capability
import dev.brahmkshatriya.echo.models.ItemAction
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.track
import dev.brahmkshatriya.echo.testing.EchoTestConfig
import dev.brahmkshatriya.echo.testing.test
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class YtmExtensionTest {
    private fun EchoTestConfig.configureYtm() {
        id = "ytm"
        packageId = "dev.brahmkshatriya.echo.extension.ytm"
        name = "YouTube Music"
        version = "1.0.0"
        permissions {
            http(
                "music.youtube.com",
                "youtube.com",
                "*.youtube.com",
                "googlevideo.com",
                "*.googlevideo.com",
                "googleusercontent.com",
                "*.googleusercontent.com",
                "ytimg.com",
                "*.ytimg.com",
            )
            storage()
            credentials()
            webView(
                "music.youtube.com",
                "youtube.com",
                "*.youtube.com",
                "google.com",
                "*.google.com",
                "accounts.google.com",
            )
        }
    }

    @Test
    fun extensionExpectsMusicCapabilities() = runTest(timeout = 30.seconds) {
        ytmExtension.test(start = false, configure = { configureYtm() }) {
            assertTrue(Capability.HomeFeed in extension.capabilities)
            assertTrue(Capability.SearchFeed in extension.capabilities)
            assertTrue(Capability.TrackStream in extension.capabilities)
            assertTrue(Capability.Like in extension.capabilities)
            assertTrue(Capability.Save in extension.capabilities)
            assertTrue(Capability.Follow in extension.capabilities)
            assertTrue(Capability.Share in extension.capabilities)
        }
    }

    @Test
    fun sha1MatchesKnownVectors() {
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", Sha1.hex(""))
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", Sha1.hex("abc"))
        assertEquals(
            "2fd4e1c67a2d28fced849ee1bb76e7391b93eb12",
            Sha1.hex("The quick brown fox jumps over the lazy dog"),
        )
    }

    @Test
    fun parseDurationHandlesYtmFormats() {
        assertEquals(185_000L, YtmParsers.parseDurationMs("3:05"))
        assertEquals(3_725_000L, YtmParsers.parseDurationMs("1:02:05"))
        assertNull(YtmParsers.parseDurationMs(null))
        assertNull(YtmParsers.parseDurationMs("Live"))
    }

    @Test
    fun parsesResponsiveListItemAsTrack() {
        val json = Json.parseToJsonElement(
            """
            {
              "flexColumns": [
                {
                  "musicResponsiveListItemFlexColumnRenderer": {
                    "text": { "runs": [ { "text": "Never Gonna Give You Up" } ] }
                  }
                },
                {
                  "musicResponsiveListItemFlexColumnRenderer": {
                    "text": {
                      "runs": [
                        {
                          "text": "Rick Astley",
                          "navigationEndpoint": {
                            "browseEndpoint": {
                              "browseId": "UCuAXFkgsw1L7xaCfnd5JJOw",
                              "browseEndpointContextSupportedConfigs": {
                                "browseEndpointContextMusicConfig": { "pageType": "MUSIC_PAGE_TYPE_ARTIST" }
                              }
                            }
                          }
                        }
                      ]
                    }
                  }
                }
              ],
              "playlistItemData": { "videoId": "dQw4w9WgXcQ" },
              "fixedColumns": [
                {
                  "musicResponsiveListItemFixedColumnRenderer": {
                    "text": { "runs": [ { "text": "3:33" } ] }
                  }
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject

        val item = YtmParsers.parseResponsiveItem(json)
        val parsed = assertIs<dev.brahmkshatriya.echo.models.Track>(item)
        assertEquals("dQw4w9WgXcQ", parsed.id)
        assertEquals("Never Gonna Give You Up", parsed.title)
        assertEquals(213_000L, parsed.durationMs)
        assertEquals("UCuAXFkgsw1L7xaCfnd5JJOw", parsed.artists.single().id)
        assertEquals("Rick Astley", parsed.artists.single().name)
        assertTrue(ItemAction.Like in parsed.actions)
        assertTrue(ItemAction.Save in parsed.actions)
    }

    @Test
    fun parsesCompactCounts() {
        assertEquals(1_200_000L, parseCompactCount("1.2M subscribers"))
        assertEquals(12_500L, parseCompactCount("12.5K"))
        assertEquals(12_345L, parseCompactCount("12,345 fans"))
        assertNull(parseCompactCount("Subscribers"))
        assertNull(parseCompactCount(null))
    }

    @Test
    fun parseArtistHeaderExtractsFollowState() {
        val json = Json.parseToJsonElement(
            """
            {
              "header": {
                "musicImmersiveHeaderRenderer": {
                  "title": { "runs": [ { "text": "Daft Punk" } ] },
                  "subscriberCountText": { "runs": [ { "text": "12.5M subscribers" } ] },
                  "subscribeButton": {
                    "buttonRenderer": { "text": { "runs": [ { "text": "Subscribed" } ] } }
                  }
                }
              }
            }
            """.trimIndent(),
        ).jsonObject
        val artist = YtmParsers.parseArtistHeader("UCDa1uGKO7pqToJHVdvkNuA", json, "Daft Punk")
        assertEquals("true", artist.extras["subscribed"])
        assertEquals("12500000", artist.extras["followerCount"])
        assertTrue(ItemAction.Follow in artist.actions)
    }

    @Test
    fun extractsContinuationToken() {
        val json = Json.parseToJsonElement(
            """
            {
              "continuations": [
                { "nextContinuationData": { "continuation": "CONT_TOKEN_123" } }
              ]
            }
            """.trimIndent(),
        ).jsonObject
        assertEquals("CONT_TOKEN_123", YtmParsers.extractContinuation(json))
        assertNull(YtmParsers.extractContinuation(null))
    }

    @Test
    fun resolvesStreamFromCachedStreamableExtras() = runTest(timeout = 30.seconds) {
        ytmExtension.test(start = false, configure = { configureYtm() }) {
            val loaded = track("test-id", "Test Song") {
                streamable(id = "itag_140", quality = 128, label = "AAC 128k", bitrate = 128)
            }
            val streamable = loaded.streamables.single().copy(
                extras = mapOf(
                    "url" to "https://example.com/videoplayback/fake",
                    "ua" to "test-ua",
                    "mime" to "audio/mp4",
                ),
            )
            val stream = extension.resolveStream(loaded, streamable)
            val http = assertIs<dev.brahmkshatriya.echo.models.StreamMedia.Http>(stream)
            assertEquals("https://example.com/videoplayback/fake", http.url)
            assertNotNull(http.headers)
            assertEquals("test-ua", http.headers["User-Agent"])
        }
    }
}