package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoWebView
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.PlatformKind
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.WebViewResult
import dev.brahmkshatriya.echo.models.WebViewTask
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toImageSource
import dev.brahmkshatriya.echo.models.track
import dev.brahmkshatriya.echo.testing.EchoTestHttpResponse
import dev.brahmkshatriya.echo.testing.test
import io.ktor.client.HttpClient
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class YtmFetchingAndStreamingTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    // --- 1. ytcfg bootstrap & auth headers ---

    @Test
    fun parseWebConfigExtractsLiveClientVersionVisitorAndBrandSession() {
        val html = """
            <script>
              ytcfg.set({
                "INNERTUBE_CLIENT_VERSION": "1.20261213.16.00",
                "VISITOR_DATA": "Cgt6X2FCQ194eXo%3D\u003d",
                "DELEGATED_SESSION_ID": "104298765432109876543",
                "SESSION_INDEX": 2
              });
            </script>
        """.trimIndent()
        val cfg = parseWebConfig(html)
        assertEquals("1.20261213.16.00", cfg.clientVersion)
        assertEquals("Cgt6X2FCQ194eXo%3D=", cfg.visitorData)
        assertEquals("104298765432109876543", cfg.delegatedSessionId)
        assertEquals("2", cfg.sessionIndex)
    }

    @Test
    fun buildSapisidAuthHeaderEmitsAllAvailableSchemes() {
        val cookies = parseCookieMap(
            "SAPISID=sapA; __Secure-1PAPISID=sap1; __Secure-3PAPISID=sap3; SID=ignored",
        )
        val header = buildSapisidAuthHeader(cookies, YtmClients.ORIGIN, 1_700_000_000L)
        assertNotNull(header)
        val expectedPrimary = Sha1.hex("1700000000 sapA https://music.youtube.com")
        val expected1p = Sha1.hex("1700000000 sap1 https://music.youtube.com")
        val expected3p = Sha1.hex("1700000000 sap3 https://music.youtube.com")
        assertEquals(
            "SAPISIDHASH 1700000000_$expectedPrimary " +
                "SAPISID1PHASH 1700000000_$expected1p " +
                "SAPISID3PHASH 1700000000_$expected3p",
            header,
        )
    }

    @Test
    fun buildSapisidAuthHeaderFallsBackToSecure3pCookie() {
        val cookies = parseCookieMap("__Secure-3PAPISID=only3p")
        val header = buildSapisidAuthHeader(cookies, YtmClients.ORIGIN, 1_700_000_000L)
        assertNotNull(header)
        val hash = Sha1.hex("1700000000 only3p https://music.youtube.com")
        assertEquals("SAPISIDHASH 1700000000_$hash SAPISID3PHASH 1700000000_$hash", header)
    }

    @Test
    fun buildContextUsesDynamicWebVersionAndBrandAccountUser() {
        val client = InnerTubeClient(HttpClient())
        client.webClientVersion = "1.20270101.01.00"
        client.cookie = "SAPISID=abc"
        client.delegatedSessionId = "brand-123"

        val authedCtx = client.buildContext(YtmClients.WEB_REMIX, anonymous = false)
        assertEquals("1.20270101.01.00", authedCtx.obj("client")?.str("clientVersion"))
        assertEquals("brand-123", authedCtx.obj("user")?.str("onBehalfOfUser"))

        val anonCtx = client.buildContext(YtmClients.WEB_REMIX, anonymous = true)
        assertNull(anonCtx.obj("user"))
    }

    // --- 2. CPN generation & history propagation ---

    @Test
    fun generateCpnProducesSixteenUrlSafeChars() {
        val cpn = generateCpn(Random(42))
        assertEquals(16, cpn.length)
        assertTrue(cpn.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' })
    }

    @Test
    fun extractTrackFromPlayerFallsBackToResolvedCpnForVisionOsTracking() {
        val playerRoot = json(
            """
            {
              "videoDetails": { "title": "Song", "lengthSeconds": "210" },
              "playbackTracking": {
                "videostatsPlaybackUrl": {
                  "baseUrl": "https://s.youtube.com/api/stats/playback?ns=yt&docid=vid1"
                }
              },
              "streamingData": {
                "adaptiveFormats": [
                  {
                    "itag": 251,
                    "url": "https://rr1---sn-test.googlevideo.com/videoplayback?id=1",
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "averageBitrate": 128000,
                    "contentLength": "5409281",
                    "loudnessDb": 8.15
                  }
                ]
              },
              "playerConfig": {
                "audioConfig": {
                  "trackAbsoluteLoudnessLkfs": -5.85,
                  "loudnessDb": 8.15
                }
              }
            }
            """.trimIndent(),
        )
        val formats = extractAudioFormats(playerRoot, YtmClients.VISIONOS.userAgent)
        val result = extractTrackFromPlayer(
            fallback = track("vid1", "Fallback"),
            playerRoot = playerRoot,
            audioFormats = formats,
            videoFormats = emptyList(),
            resolvedClientName = "VISIONOS",
            resolvedCpn = "ClientGenCpn1234",
        )
        assertEquals("ClientGenCpn1234", result.extras[YtmHistoryExtras.CPN])
        assertEquals("5409281", result.streamables.single().extras["contentLength"])
        assertEquals("-12.15", result.streamables.single().extras["replayGainDb"])
        assertEquals(-12.15, parseReplayGain(result.streamables.single().extras)?.trackGainDb)
    }

    // --- 3. ReplayGain computation ---

    @Test
    fun extractTrackGainDbComputesReplayGain2FromLkfsAndLoudnessDb() {
        val loud = json("""{"playerConfig":{"audioConfig":{"trackAbsoluteLoudnessLkfs":-5.85}}}""")
        assertEquals(-12.15, extractTrackGainDb(loud))

        val fromFormat = json("""{}""")
        assertEquals(-12.15, extractTrackGainDb(fromFormat, formatLoudnessDb = 8.15))
        assertEquals(4.0, extractTrackGainDb(fromFormat, formatLoudnessDb = -8.0))

        val fromAudioConfig = json("""{"playerConfig":{"audioConfig":{"perceptualLoudnessDb":6.5}}}""")
        assertEquals(-10.5, extractTrackGainDb(fromAudioConfig))

        assertNull(extractTrackGainDb(json("""{}""")))
    }

    // --- 4. Chunked Range streaming (SeekableByteStream) ---

    @Test
    fun googleVideoRoutingEnablesChunkedRawOnlyOffWeb() {
        val gv = "https://rr3---sn-aigl6ner.googlevideo.com/videoplayback?expire=123"
        assertTrue(isGoogleVideoUrl(gv))
        assertTrue(shouldUseChunkedRawStream(gv, PlatformKind.Linux))
        assertTrue(shouldUseChunkedRawStream(gv, PlatformKind.Android))
        assertFalse(shouldUseChunkedRawStream(gv, PlatformKind.Web))
        assertFalse(isGoogleVideoUrl("https://example.com/videoplayback/fake"))
        assertFalse(shouldUseChunkedRawStream("https://example.com/videoplayback/fake", PlatformKind.Linux))
    }

    @Test
    fun parseContentRangeTotalParsesKnownAndUnknownLengths() {
        assertEquals(5_409_281L, parseContentRangeTotal("bytes 0-524287/5409281"))
        assertNull(parseContentRangeTotal("bytes 0-524287/*"))
        assertNull(parseContentRangeTotal(null))
    }

    @Test
    fun chunkedAudioStreamReadsAcrossWindowsSeeksAndRefreshesOn403() = runTest(timeout = 30.seconds) {
        val payload = ByteArray(100) { it.toByte() }
        val requestedRanges = mutableListOf<String>()
        var expiredFirstUrl = true
        var refreshCalls = 0

        val stream = YtmChunkedAudioStream(
            initialUrl = "https://rr1.googlevideo.com/old",
            initialUserAgent = "OLD-UA",
            initialContentLength = null,
            windowSizeBytes = 32,
            fetchRange = { url, ua, rangeHeader ->
                requestedRanges += "$url|$ua|$rangeHeader"
                if (url.endsWith("/old") && expiredFirstUrl) {
                    return@YtmChunkedAudioStream YtmRangeResponse(status = 403, bytes = ByteArray(0))
                }
                val spec = rangeHeader.removePrefix("bytes=")
                val start = spec.substringBefore('-').toInt()
                val end = minOf(spec.substringAfter('-').toInt(), payload.lastIndex)
                if (start > payload.lastIndex) {
                    return@YtmChunkedAudioStream YtmRangeResponse(status = 416, bytes = ByteArray(0))
                }
                YtmRangeResponse(
                    status = 206,
                    bytes = payload.copyOfRange(start, end + 1),
                    contentRange = "bytes $start-$end/${payload.size}",
                )
            },
            onRefresh = {
                refreshCalls++
                expiredFirstUrl = false
                YtmStreamUrl("https://rr1.googlevideo.com/fresh", "FRESH-UA", payload.size.toLong())
            },
        )

        // Full sequential read triggers 403 -> refresh -> 4 chunked windows (0-31, 32-63, 64-95, 96-99).
        val reader = stream.open(0L, null)
        val collected = mutableListOf<Byte>()
        try {
            while (true) {
                val chunk = reader.read(20) ?: break
                for (b in chunk) collected += b
            }
        } finally {
            reader.close()
        }
        assertContentEquals(payload, collected.toByteArray())
        assertEquals(1, refreshCalls)
        assertEquals(100L, stream.contentLength)
        assertTrue(requestedRanges.first().startsWith("https://rr1.googlevideo.com/old|OLD-UA|bytes=0-31"))
        assertTrue(requestedRanges.any { it == "https://rr1.googlevideo.com/fresh|FRESH-UA|bytes=96-99" })

        // Random-access seek reuses refreshed URL directly without another refresh.
        val seekReader = stream.open(offset = 50L, length = 15L)
        val sliced = mutableListOf<Byte>()
        try {
            while (true) {
                val chunk = seekReader.read(8) ?: break
                for (b in chunk) sliced += b
            }
        } finally {
            seekReader.close()
        }
        assertContentEquals(payload.copyOfRange(50, 65), sliced.toByteArray())
        assertEquals(1, refreshCalls)
    }

    @Test
    fun chunkedAudioStreamRetriesMultiple403RotationsBeforeSucceeding() = runTest(timeout = 30.seconds) {
        val payload = ByteArray(64) { (it + 1).toByte() }
        var refreshAttempts = 0
        val stream = YtmChunkedAudioStream(
            initialUrl = "https://rr1.googlevideo.com/capped0",
            initialUserAgent = "UA",
            initialContentLength = payload.size.toLong(),
            windowSizeBytes = 32,
            fetchRange = { url, _, rangeHeader ->
                if (!url.endsWith("/uncapped")) {
                    return@YtmChunkedAudioStream YtmRangeResponse(status = 403, bytes = ByteArray(0))
                }
                val spec = rangeHeader.removePrefix("bytes=")
                val start = spec.substringBefore('-').toInt()
                val end = minOf(spec.substringAfter('-').toInt(), payload.lastIndex)
                YtmRangeResponse(status = 206, bytes = payload.copyOfRange(start, end + 1))
            },
            onRefresh = {
                refreshAttempts++
                val nextUrl = if (refreshAttempts < 2) {
                    "https://rr1.googlevideo.com/capped$refreshAttempts"
                } else {
                    "https://rr1.googlevideo.com/uncapped"
                }
                YtmStreamUrl(nextUrl, "UA", payload.size.toLong())
            },
        )
        val reader = stream.open(0L, null)
        val out = mutableListOf<Byte>()
        try {
            while (true) {
                val c = reader.read(64) ?: break
                for (b in c) out += b
            }
        } finally {
            reader.close()
        }
        assertEquals(2, refreshAttempts)
        assertContentEquals(payload, out.toByteArray())
    }

    @Test
    fun resolveStreamReturnsChunkedRawForGoogleVideoWithReplayGain() = runTest(timeout = 30.seconds) {
        ytmExtension.test(start = false, configure = {
            id = "ytm"
            packageId = "dev.brahmkshatriya.echo.extension.ytm"
            name = "YouTube Music"
            version = "1.0.0"
            permissions {
                http("*.googlevideo.com", "music.youtube.com")
            }
        }) {
            val loaded = track("vid1", "Song") {
                streamable(id = "itag_251", quality = 128, label = "OPUS 128k", bitrate = 128000)
            }
            val streamable = loaded.streamables.single().copy(
                extras = mapOf(
                    "url" to "https://rr1---sn-test.googlevideo.com/videoplayback?id=abc",
                    "ua" to YtmClients.VISIONOS.userAgent,
                    "mime" to "audio/webm",
                    "contentLength" to "5409281",
                    "replayGainDb" to "-12.15",
                ),
            )
            val resolved = extension.resolveStream(loaded, streamable)
            val raw = assertIs<StreamMedia.Raw>(resolved)
            assertEquals("audio/webm", raw.mimeType)
            assertEquals(5_409_281L, raw.stream.contentLength)
            assertTrue(raw.stream.seekable)
            assertEquals(-12.15, raw.replayGain?.trackGainDb)
        }
    }

    // --- 5. Real feeds: Home hydration, Track Related, Album secondary, Playlist Related ---

    @Test
    fun hydrateInitialHomePageMergesFirstContinuationWhenFewShelves() = runTest(timeout = 30.seconds) {
        val page1 = listOf(
            FeedItem.Header("s1", "Song mixes"),
            FeedItem.Header("s2", "India's biggest hits"),
        ).toFeedPage(nextCursor = "CONT_PAGE_2")

        val contJson = json(
            """
            {
              "continuationContents": {
                "sectionListContinuation": {
                  "contents": [
                    {
                      "musicCarouselShelfRenderer": {
                        "header": { "musicCarouselShelfBasicHeaderRenderer": { "title": { "runs": [ { "text": "Forgotten favourites" } ] } } },
                        "contents": [
                          {
                            "musicTwoRowItemRenderer": {
                              "title": { "runs": [ { "text": "Album A" } ] },
                              "navigationEndpoint": { "browseEndpoint": { "browseId": "MPREb_1" } }
                            }
                          }
                        ]
                      }
                    }
                  ],
                  "continuations": [
                    { "nextContinuationData": { "continuation": "CONT_PAGE_3" } }
                  ]
                }
              }
            }
            """.trimIndent(),
        )

        val hydrated = hydrateInitialHomePage(page1) { tok ->
            assertEquals("CONT_PAGE_2", tok)
            contJson
        }
        assertEquals(3, hydrated.items.size)
        assertEquals("CONT_PAGE_3", hydrated.nextCursor)
    }

    @Test
    fun extractRelatedBrowseIdAndParseRelatedBrowsePageWithAboutArtist() {
        val nextRoot = json(
            """
            {
              "contents": {
                "singleColumnMusicWatchNextResultsRenderer": {
                  "tabbedRenderer": {
                    "watchNextTabbedResultsRenderer": {
                      "tabs": [
                        { "tabRenderer": { "title": "Up next" } },
                        { "tabRenderer": { "title": "Lyrics", "endpoint": { "browseEndpoint": { "browseId": "MPLYt_abc" } } } },
                        { "tabRenderer": { "title": "Related", "endpoint": { "browseEndpoint": {
                          "browseId": "MPTRt_abc",
                          "browseEndpointContextSupportedConfigs": {
                            "browseEndpointContextMusicConfig": { "pageType": "MUSIC_PAGE_TYPE_TRACK_RELATED" }
                          }
                        } } } }
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        assertEquals("MPLYt_abc", extractLyricsBrowseId(nextRoot))
        assertEquals("MPTRt_abc", extractRelatedBrowseId(nextRoot))

        val relatedRoot = json(
            """
            {
              "contents": {
                "sectionListRenderer": {
                  "contents": [
                    {
                      "musicCarouselShelfRenderer": {
                        "header": { "musicCarouselShelfBasicHeaderRenderer": { "title": { "runs": [ { "text": "You might also like" } ] } } },
                        "contents": [
                          {
                            "musicResponsiveListItemRenderer": {
                              "playlistItemData": { "videoId": "rel1" },
                              "flexColumns": [
                                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Related Song" } ] } } }
                              ]
                            }
                          }
                        ]
                      }
                    },
                    {
                      "musicDescriptionShelfRenderer": {
                        "header": { "runs": [ { "text": "About the artist" } ] },
                        "description": { "runs": [ { "text": "Bio text here." } ] }
                      }
                    }
                  ]
                }
              }
            }
            """.trimIndent(),
        )
        val page = parseRelatedBrowsePage(relatedRoot)
        assertEquals(2, page.items.size)
        val tracksShelf = assertIs<FeedItem.TrackList>(page.items[0])
        assertEquals("You might also like", tracksShelf.title)
        assertEquals("rel1", tracksShelf.tracks.single().id)
        val about = assertIs<FeedItem.Header>(page.items[1])
        assertEquals("About the artist", about.title)
        assertEquals("Bio text here.", about.subtitle)
    }

    @Test
    fun albumSecondaryShelvesSkipTracklistAndPlaylistTracksDoNotLeakRelatedContinuation() {
        val albumRoot = json(
            """
            {
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "secondaryContents": {
                    "sectionListRenderer": {
                      "contents": [
                        {
                          "musicShelfRenderer": {
                            "contents": [
                              {
                                "musicResponsiveListItemRenderer": {
                                  "playlistItemData": { "videoId": "t1" },
                                  "flexColumns": [
                                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Track 1" } ] } } }
                                  ]
                                }
                              }
                            ]
                          }
                        },
                        {
                          "musicCarouselShelfRenderer": {
                            "header": { "musicCarouselShelfBasicHeaderRenderer": { "title": { "runs": [ { "text": "Releases for you" } ] } } },
                            "contents": [
                              {
                                "musicTwoRowItemRenderer": {
                                  "title": { "runs": [ { "text": "Other Album" } ] },
                                  "navigationEndpoint": { "browseEndpoint": { "browseId": "MPREb_other" } }
                                }
                              }
                            ]
                          }
                        }
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val secondary = parseSecondaryBrowseShelves(albumRoot)
        assertEquals(1, secondary.size)
        val section = assertIs<FeedItem.Section>(secondary.single())
        assertEquals("Releases for you", section.title)
        assertEquals("MPREb_other", section.items.single().id)

        val shortPlaylistRoot = json(
            """
            {
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "secondaryContents": {
                    "sectionListRenderer": {
                      "contents": [
                        {
                          "musicPlaylistShelfRenderer": {
                            "contents": [
                              {
                                "musicResponsiveListItemRenderer": {
                                  "playlistItemData": { "videoId": "p1" },
                                  "flexColumns": [
                                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Playlist Track" } ] } } }
                                  ]
                                }
                              }
                            ]
                          }
                        }
                      ],
                      "continuations": [
                        { "nextContinuationData": { "continuation": "RELATED_PLAYLISTS_TOKEN" } }
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        // Track list must NOT leak the section-level Related playlists continuation token.
        val tracksPage = parseListTracks(shortPlaylistRoot)
        assertEquals(listOf("p1"), tracksPage.items.map { it.id })
        assertNull(tracksPage.nextCursor)
        // Playlist feed reads that token explicitly for Related playlists.
        assertEquals("RELATED_PLAYLISTS_TOKEN", extractSecondaryContinuation(shortPlaylistRoot))
    }

    // --- 6. Pure-Kotlin base.js signatureCipher deciphering & Premium 256k sorting ---

    @Test
    fun parsePlayerCipherDeciphersModernTableXorAndRealSignature() {
        // Minimal fixture mirroring live 2027 player_es6 base.js structure (z table + XOR k=5963).
        val zTable = MutableList(80) { "x$it" }.apply {
            this[1] = "length"
            this[16] = ""
            this[17] = "splice"
            this[22] = "Sh"
            this[24] = "join"
            this[40] = "split"
            this[50] = "wo"
            this[65] = "reverse"
            this[77] = "nf"
        }.joinToString("{")
        val fakeBaseJs = """
            var z="$zTable".split("{");
            var foo={signatureTimestamp:20802};
            var eA={wo:function(a,b){a[z[17]](0,b)},nf:function(a){a[z[65]]()},Sh:function(a,b){var c=a[0];a[0]=a[b%a[z[1]]];a[b%a[z[1]]]=c}};
            uj=function(a,b,c){var k=b^a,l;(a&78)==a&&(m=c[z[k^5987]](z[k^5979]),eA[z[k^5981]](m,4),eA[z[k^6009]](m,3),eA[z[k^5981]](m,4),eA[z[k^5894]](m,k^5998),l=m[z[k^5971]](z[k^5979]));return l};
        """.trimIndent()

        val cipher = parsePlayerCipher("https://music.youtube.com/s/player/test/base.js", fakeBaseJs)
        assertNotNull(cipher)
        assertEquals(20802, cipher.signatureTimestamp)
        assertEquals(
            listOf(
                SigStep(SigOp.Swap, 4),
                SigStep(SigOp.Splice, 3),
                SigStep(SigOp.Swap, 4),
                SigStep(SigOp.Reverse, 0),
            ),
            cipher.steps,
        )

        val rawCipher = "s=UUXiiXw%3D01ACkW8LZKBi3ZIfK9hVs9_wNoFiIpxDccnCTOwAEiAD0FyzUfM6p0wnfe49yh6m4A1v_HKldsdiLdZGaX29IIAhIgRwYJ2s0EA&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fid%3D1"
        val decipheredUrl = decipherSignatureCipher(rawCipher, cipher.steps)
        assertEquals(
            "https://rr1.googlevideo.com/videoplayback?id=1&sig=AE0s2JYwRgIhAII92XaGZdLidsdlKH_v1A4m6hy94efnw0p6MfUzyF0DAiEAwOTCnccDxpIiFoNw_9sVh9KfIZ3iBKZL8WkCA10iwXU%3D",
            decipheredUrl,
        )
    }

    @Test
    fun extractAudioFormatsDeciphersAndSortsPremium256kAboveStandardOpus() {
        val cipher = YtmPlayerCipher(
            jsUrl = "https://music.youtube.com/s/player/test/base.js",
            signatureTimestamp = 20802,
            steps = listOf(SigStep(SigOp.Reverse, 0)),
        )
        val root = json(
            """
            {
              "streamingData": {
                "adaptiveFormats": [
                  {
                    "itag": 140,
                    "signatureCipher": "s=cba&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2F140",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "averageBitrate": 128000,
                    "audioQuality": "AUDIO_QUALITY_MEDIUM"
                  },
                  {
                    "itag": 251,
                    "signatureCipher": "s=cba&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2F251",
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "averageBitrate": 136000,
                    "audioQuality": "AUDIO_QUALITY_MEDIUM"
                  },
                  {
                    "itag": 141,
                    "signatureCipher": "s=cba&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2F141",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "averageBitrate": 256000,
                    "audioQuality": "AUDIO_QUALITY_HIGH"
                  },
                  {
                    "itag": 774,
                    "signatureCipher": "s=cba&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2F774",
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "averageBitrate": 256000,
                    "audioQuality": "AUDIO_QUALITY_HIGH"
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        val formats = extractAudioFormats(root, YtmClients.USER_AGENT_WEB, cipher)
        assertEquals(listOf(774, 141, 251, 140), formats.map { it.itag })
        assertTrue(hasHighQualityAudio(formats))
        assertEquals("https://rr1.googlevideo.com/774?sig=abc", formats.first().url)
    }

    // --- 7. Music host playback + watchtime history pings ---

    @Test
    fun watchtimeAndPlaybackUrlsRewriteToMusicHostWithFullParams() {
        val playbackUrl = buildPlaybackPingUrl(
            baseUrl = "https://s.youtube.com/api/stats/playback?docid=abc&ns=yt",
            clientName = "WEB_REMIX",
            cpn = "Cpn1234567890123",
            clientVersion = "1.20261213.16.00",
            cmtSec = 1.25,
            rtSec = 2.5,
            useMusicHost = true,
        )
        assertEquals(
            "https://music.youtube.com/api/stats/playback?docid=abc&ns=yt" +
                "&c=WEB_REMIX&cver=1.20261213.16.00&cpn=Cpn1234567890123&ver=2&cmt=1.250&rt=2.500",
            playbackUrl,
        )

        val watchtimeUrl = buildWatchtimePingUrl(
            baseUrl = "https://s.youtube.com/api/stats/watchtime?docid=abc&ns=yt",
            clientName = "WEB_REMIX",
            clientVersion = "1.20261213.16.00",
            cpn = "Cpn1234567890123",
            startSec = 0.0,
            endSec = 15.5,
            currentSec = 15.5,
            rtSec = 16.0,
            state = "playing",
            isFinal = true,
            durationSec = 213.0,
        )
        assertEquals(
            "https://music.youtube.com/api/stats/watchtime?docid=abc&ns=yt" +
                "&c=WEB_REMIX&cver=1.20261213.16.00&cpn=Cpn1234567890123&ver=2" +
                "&cmt=15.500&st=0.000&et=15.500&rt=16.000&state=playing&muted=0&volume=100&len=213.000&final=1",
            watchtimeUrl,
        )
    }

    // --- 8. Editable playlist cover, watch-only Mixes, and pagination past-EOF ---

    @Test
    fun parsePlaylistHeaderUnwrapsEditableHeaderAndPreservesFallbackCover() {
        val editablePlaylistRoot = json(
            """
            {
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "tabs": [
                    {
                      "tabRenderer": {
                        "content": {
                          "sectionListRenderer": {
                            "contents": [
                              {
                                "musicEditablePlaylistDetailHeaderRenderer": {
                                  "header": {
                                    "musicResponsiveHeaderRenderer": {
                                      "title": { "runs": [ { "text": "My Roadtrip" } ] },
                                      "subtitle": { "runs": [ { "text": "Playlist • 2026" } ] },
                                      "thumbnail": {
                                        "musicThumbnailRenderer": {
                                          "thumbnail": {
                                            "thumbnails": [
                                              { "url": "https://yt3.ggpht.com/cover576", "width": 576, "height": 576 }
                                            ]
                                          }
                                        }
                                      }
                                    }
                                  }
                                }
                              }
                            ]
                          }
                        }
                      }
                    }
                  ]
                }
              }
            }
            """.trimIndent(),
        )
        val loaded = parsePlaylistHeader("VLPL123", editablePlaylistRoot, "Fallback")
        assertEquals("My Roadtrip", loaded.title)
        assertEquals("https://yt3.ggpht.com/cover576", (loaded.cover as? ImageSource.Url)?.url)

        // When browse returns no header (e.g. watch-only mix), preserve partial.cover instead of wiping it.
        val emptyRoot = json("""{"responseContext":{},"microformat":{"microformatDataRenderer":{"noindex":true}}}""")
        val fallbackCover = "https://lh3.googleusercontent.com/mixart".toImageSource()
        val preserved = parsePlaylistHeader(
            id = "VLRDTMAK5uy_mix",
            root = emptyRoot,
            fallbackTitle = "My Supermix",
            fallbackCover = fallbackCover,
            fallbackSubtitle = "Mix",
        )
        assertEquals("My Supermix", preserved.title)
        assertEquals(fallbackCover, preserved.cover)
        assertEquals("Mix", preserved.subtitle)
    }

    @Test
    fun playlistPageAheadHandlesEmptyEofEnvelopeWithoutThrowing() = runTest(timeout = 30.seconds) {
        val sampleToken =
            "4qmFsgKHARIkVkxQTDVkRHg2ODFUNGJSN1pGMUl1V3pPdjFvbWxSYkU3UGlKGjplaDVRVkRwRFIyTnBSVVJCTTFGVlJrWlNWVlV3VWxWRmVFNXJSa1JSZWtXU0FRTUl1Z1R3QVFBJTNEmgIiUEw1ZER4NjgxVDRiUjdaRjFJdVd6T3Yxb21sUmJFN1BpSg%3D%3D"
        val firstTracks = (0 until 100).map { track("v$it", "Track $it") }
        val firstPage = firstTracks.toFeedPage(nextCursor = sampleToken)

        // Simulate a 100-track playlist whose positional jump lands past EOF and receives `{}` (no contents).
        val result = YtmPagination.fetchPlaylistPageAhead({ json("""{"responseContext":{}}""") }, firstPage)
        assertEquals(100, result.items.size)
        assertEquals(sampleToken, result.nextCursor)
    }

    // --- 9. Shelf station params, watchPlaylistEndpoint mixes, and Artist RDEM radio ---

    @Test
    fun parsesShelfRadioExtrasWatchPlaylistCardsAndArtistRdemSeed() {
        val mixSongRow = json(
            """
            {
              "flexColumns": [
                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Song A" } ] } } }
              ],
              "playlistItemData": { "videoId": "vidA" },
              "overlay": {
                "musicItemThumbnailOverlayRenderer": {
                  "content": {
                    "musicPlayButtonRenderer": {
                      "playNavigationEndpoint": {
                        "watchEndpoint": {
                          "videoId": "vidA",
                          "playlistId": "RDAMVMvidA",
                          "params": "wAEB"
                        }
                      }
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val parsedTrack = assertIs<Track>(parseResponsiveItem(mixSongRow))
        assertEquals("RDAMVMvidA", parsedTrack.extras["radioPlaylistId"])
        assertEquals("wAEB", parsedTrack.extras["radioParams"])

        val mixCard = json(
            """
            {
              "title": { "runs": [ { "text": "My Supermix" } ] },
              "subtitle": { "runs": [ { "text": "Artist 1, Artist 2" } ] },
              "navigationEndpoint": {
                "watchPlaylistEndpoint": {
                  "playlistId": "RDTMAK5uy_supermix",
                  "params": "wAEB"
                }
              }
            }
            """.trimIndent(),
        )
        val parsedMix = assertIs<Playlist>(parseTwoRowItem(mixCard))
        assertEquals("RDTMAK5uy_supermix", parsedMix.id)
        assertEquals("true", parsedMix.extras["isWatchPlaylist"])
        assertTrue(isWatchOnlyPlaylistId(parsedMix.id))

        val artistRoot = json(
            """
            {
              "header": {
                "musicImmersiveHeaderRenderer": {
                  "title": { "runs": [ { "text": "Rick Astley" } ] },
                  "startRadioButton": {
                    "buttonRenderer": {
                      "navigationEndpoint": {
                        "watchEndpoint": {
                          "videoId": "NnLO1yupSoM",
                          "playlistId": "RDEMt6MUSQI0t_Ts2EDUDWGRhQ",
                          "params": "wAEB"
                        }
                      }
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val artist = parseArtistHeader("UCwZEU0wAwIyZb4x5G_KJp2w", artistRoot, "Rick Astley")
        assertEquals("RDEMt6MUSQI0t_Ts2EDUDWGRhQ", artist.extras["radioPlaylistId"])
        assertEquals("NnLO1yupSoM", artist.extras["radioVideoId"])
        assertEquals("wAEB", artist.extras["radioParams"])
    }

    // --- 10. Premium subscription detection & Account subtitle sync ---

    @Test
    fun parseWebConfigExtractsLoggedInAndIsSubscriberFlags() {
        val premiumHtml = """<script>ytcfg.set({"LOGGED_IN":true,"IS_SUBSCRIBER":true,"INNERTUBE_CLIENT_VERSION":"1.20261213.16.00"});</script>"""
        val premiumCfg = parseWebConfig(premiumHtml)
        assertEquals(true, premiumCfg.loggedIn)
        assertEquals(true, premiumCfg.isSubscriber)

        val freeHtml = """<script>ytcfg.set({"LOGGED_IN":true,"IS_SUBSCRIBER":false});</script>"""
        val freeCfg = parseWebConfig(freeHtml)
        assertEquals(true, freeCfg.loggedIn)
        assertEquals(false, freeCfg.isSubscriber)

        val loggedOutHtml = """<script>ytcfg.set({"LOGGED_IN":false,"IS_SUBSCRIBER":false});</script>"""
        val loggedOutCfg = parseWebConfig(loggedOutHtml)
        assertEquals(false, loggedOutCfg.loggedIn)
        assertEquals(false, loggedOutCfg.isSubscriber)
    }

    @Test
    fun formatAccountSubtitleFormatsTransitionsIdempotently() {
        assertEquals("Premium • @shivam", formatAccountSubtitle("@shivam", true))
        assertEquals("Free • @shivam", formatAccountSubtitle("@shivam", false))
        assertEquals("@shivam", formatAccountSubtitle("@shivam", null))
        assertEquals("Free • @shivam", formatAccountSubtitle("Premium • @shivam", false))
        assertEquals("Premium • @shivam", formatAccountSubtitle("Free • @shivam", true))
        assertEquals("Premium • @shivam", formatAccountSubtitle("Premium • @shivam", true))
        assertEquals("Premium", formatAccountSubtitle(null, true))
        assertEquals("Free", formatAccountSubtitle("Premium", false))
        assertNull(formatAccountSubtitle(null, null))
    }

    @Test
    fun parseAccountMenuDetectsPremiumAndFreeFromMenuAndYtcfgOverride() {
        val premiumMenu = json(
            """
            {
              "actions": [{
                "openPopupAction": {
                  "popup": {
                    "multiPageMenuRenderer": {
                      "header": {
                        "activeAccountHeaderRenderer": {
                          "accountName": { "runs": [ { "text": "Shivam" } ] },
                          "channelHandle": { "runs": [ { "text": "@shivam" } ] }
                        }
                      },
                      "sections": [{
                        "multiPageMenuSectionRenderer": {
                          "items": [{
                            "compactLinkRenderer": {
                              "title": { "runs": [ { "text": "Paid memberships" } ] },
                              "navigationEndpoint": {
                                "browseEndpoint": { "browseId": "FEmemberships_and_purchases" },
                                "commandMetadata": { "webCommandMetadata": { "url": "/paid_memberships" } }
                              }
                            }
                          }]
                        }
                      }]
                    }
                  }
                }
              }]
            }
            """.trimIndent(),
        )
        assertEquals(true, parseAccountMenuPremium(premiumMenu))
        val premiumAccount = assertNotNull(parseAccountMenu(premiumMenu))
        assertEquals("Premium • @shivam", premiumAccount.subtitle)
        assertEquals("true", premiumAccount.extras["is_premium"])

        val freeMenu = json(
            """
            {
              "actions": [{
                "openPopupAction": {
                  "popup": {
                    "multiPageMenuRenderer": {
                      "header": {
                        "activeAccountHeaderRenderer": {
                          "accountName": { "runs": [ { "text": "Shivam" } ] },
                          "email": { "runs": [ { "text": "shivam@example.com" } ] }
                        }
                      },
                      "sections": [{
                        "multiPageMenuSectionRenderer": {
                          "items": [
                            {
                              "compactLinkRenderer": {
                                "title": { "runs": [ { "text": "Get Music Premium" } ] },
                                "navigationEndpoint": {
                                  "browseEndpoint": { "browseId": "SPunlimited" },
                                  "commandMetadata": { "webCommandMetadata": { "url": "/music_premium" } }
                                }
                              }
                            },
                            {
                              "compactLinkRenderer": {
                                "title": { "runs": [ { "text": "Purchases and memberships" } ] },
                                "navigationEndpoint": {
                                  "browseEndpoint": { "browseId": "FEmemberships_and_purchases" }
                                }
                              }
                            }
                          ]
                        }
                      }]
                    }
                  }
                }
              }]
            }
            """.trimIndent(),
        )
        // Upgrade prompt ("SPunlimited") wins even when Purchases & memberships is also present.
        assertEquals(false, parseAccountMenuPremium(freeMenu))
        val freeAccount = assertNotNull(parseAccountMenu(freeMenu))
        assertEquals("Free • shivam@example.com", freeAccount.subtitle)
        assertEquals("false", freeAccount.extras["is_premium"])

        // Authoritative ytcfg isPremium overrides menu fallback when provided.
        val overridden = assertNotNull(parseAccountMenu(freeMenu, isPremium = true))
        assertEquals("Premium • shivam@example.com", overridden.subtitle)
    }

    @Test
    fun syncAndRefreshAccountSubtitleUpdatesInPlaceOnPremiumChanges() = runTest(timeout = 30.seconds) {
        var ytcfgHtml = """<script>ytcfg.set({"LOGGED_IN":true,"IS_SUBSCRIBER":true,"INNERTUBE_CLIENT_VERSION":"1.20261213.16.00"});</script>"""
        val menuJson = """{"actions":[{"openPopupAction":{"popup":{"multiPageMenuRenderer":{"header":{"activeAccountHeaderRenderer":{"accountName":{"runs":[{"text":"Shivam"}]},"channelHandle":{"runs":[{"text":"@shivam"}]}}},"sections":[{"multiPageMenuSectionRenderer":{"items":[{"compactLinkRenderer":{"navigationEndpoint":{"browseEndpoint":{"browseId":"SPpaid_memberships"}}}}]}}]}}}}]}"""
        val initialAccount = Account(id = "@shivam", name = "Shivam", subtitle = "@shivam")

        ytmExtension.test(
            start = true,
            configure = {
                id = "ytm"
                packageId = "dev.brahmkshatriya.echo.extension.ytm"
                name = "YouTube Music"
                version = "1.0.0"
                permissions {
                    http("music.youtube.com", "youtube.com", "*.youtube.com")
                }
                account(
                    account = initialAccount,
                    secrets = mapOf("ytm_cookie" to "SAPISID=test_sap_1"),
                    active = true,
                )
                http { req ->
                    when {
                        req.url.startsWith("https://music.youtube.com/youtubei/v1/account/account_menu") ->
                            EchoTestHttpResponse(
                                statusCode = 200,
                                headers = mapOf(HttpHeaders.ContentType to listOf("application/json")),
                                body = menuJson.encodeToByteArray(),
                            )
                        req.url.startsWith("https://music.youtube.com/") ->
                            EchoTestHttpResponse(
                                statusCode = 200,
                                headers = mapOf(HttpHeaders.ContentType to listOf("text/html")),
                                body = ytcfgHtml.encodeToByteArray(),
                            )
                        else -> EchoTestHttpResponse(statusCode = 404, body = "not found".encodeToByteArray())
                    }
                }
            },
        ) {
            // 1. Existing signed-in account gets updated to "Premium • @shivam" on account activation.
            extension.notifyAccountChanged(initialAccount, mapOf("ytm_cookie" to "SAPISID=test_sap_1"))
            assertEquals("Premium • @shivam", accounts.current()?.subtitle)
            assertEquals("@shivam", accounts.current()?.id)
            assertEquals("true", accounts.current()?.extras?.get("is_premium"))

            // 2. Switching to a cookie whose ytcfg reports IS_SUBSCRIBER=false updates subtitle to "Free • @shivam".
            ytcfgHtml = """<script>ytcfg.set({"LOGGED_IN":true,"IS_SUBSCRIBER":false,"INNERTUBE_CLIENT_VERSION":"1.20261213.16.00"});</script>"""
            extension.notifyAccountChanged(accounts.current(), mapOf("ytm_cookie" to "SAPISID=test_sap_2"))
            assertEquals("Free • @shivam", accounts.current()?.subtitle)
            assertEquals("false", accounts.current()?.extras?.get("is_premium"))

            // 3. Logged-out HTML (LOGGED_IN=false, IS_SUBSCRIBER=false) does NOT falsely mark Free;
            // falls back to account_menu (SPpaid_memberships -> Premium).
            ytcfgHtml = """<script>ytcfg.set({"LOGGED_IN":false,"IS_SUBSCRIBER":false});</script>"""
            extension.notifyAccountChanged(accounts.current(), mapOf("ytm_cookie" to "SAPISID=test_sap_3"))
            assertEquals("Premium • @shivam", accounts.current()?.subtitle)
            assertEquals("true", accounts.current()?.extras?.get("is_premium"))
        }
    }

    // --- 11. Multi-lingual audio names, DRC deduplication, and current-language auto-selection ---

    @Test
    fun multiLingualAudioFormatsAreNamedDeduplicatedAndAutoSelectCurrentLanguage() {
        val playerRoot = json(
            """
            {
              "videoDetails": { "videoId": "multi1", "title": "Global Video", "lengthSeconds": "200" },
              "streamingData": {
                "adaptiveFormats": [
                  {
                    "itag": 140,
                    "url": "https://rr1.googlevideo.com/es140",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "averageBitrate": 129478,
                    "audioTrack": { "id": "es.3", "displayName": "Spanish", "audioIsDefault": false }
                  },
                  {
                    "itag": 139,
                    "url": "https://rr1.googlevideo.com/es139",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.5\"",
                    "averageBitrate": 48788,
                    "audioTrack": { "id": "es.3", "displayName": "Spanish", "audioIsDefault": false }
                  },
                  {
                    "itag": 140,
                    "url": "https://rr1.googlevideo.com/hi140",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "averageBitrate": 129477,
                    "audioTrack": { "id": "hi.3", "displayName": "Hindi", "audioIsDefault": false }
                  },
                  {
                    "itag": 140,
                    "url": "https://rr1.googlevideo.com/en140drc",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "averageBitrate": 129475,
                    "isDrc": true,
                    "audioTrack": { "id": "en-US.4", "displayName": "English (US) original", "audioIsDefault": true }
                  },
                  {
                    "itag": 140,
                    "url": "https://rr1.googlevideo.com/en140",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "averageBitrate": 129475,
                    "audioTrack": { "id": "en-US.4", "displayName": "English (US) original", "audioIsDefault": true }
                  },
                  {
                    "itag": 139,
                    "url": "https://rr1.googlevideo.com/en139",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.5\"",
                    "averageBitrate": 48788,
                    "audioTrack": { "id": "en-US.4", "displayName": "English (US) original", "audioIsDefault": true }
                  },
                  {
                    "itag": 140,
                    "url": "https://rr1.googlevideo.com/en140desc",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "averageBitrate": 129476,
                    "audioTrack": { "id": "en-US.10", "displayName": "English (US) descriptive", "audioIsDefault": false }
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        val audio = extractAudioFormats(playerRoot, "UA")
        // DRC twin for (140, en-US.4) is deduplicated.
        assertEquals(6, audio.size)
        assertTrue(audio.none { it.isDrc })

        // Current language = "en": selects English (US) original (en-US.4), NOT Spanish (+3 bps) or descriptive (.10).
        val enTrack = extractTrackFromPlayer(
            fallback = track("multi1", "Global Video"),
            playerRoot = playerRoot,
            audioFormats = audio,
            videoFormats = emptyList(),
            preferredLanguage = "en",
        )
        val enStreams = enTrack.streamables
        assertEquals(5, enStreams.size) // 2 English qualities (140, 139) + best of Hindi, Spanish, English descriptive
        assertEquals("itag_140_en-US.4", enStreams[0].id)
        assertEquals("English (US) original · AAC 129k", enStreams[0].label)
        assertEquals("itag_139_en-US.4", enStreams[1].id)
        assertEquals("English (US) original · AAC 48k", enStreams[1].label)
        assertTrue(enStreams.any { it.id == "itag_140_hi.3" && it.label == "Hindi · AAC 129k" })
        assertTrue(enStreams.any { it.id == "itag_140_es.3" && it.label == "Spanish · AAC 129k" })
        // Unique IDs across every streamable and strict +1 bps tie-break so Echo Highest/Auto/Lowest all pick English.
        assertEquals(enStreams.size, enStreams.map { it.id }.distinct().size)
        val maxOtherBps = enStreams.drop(2).maxOf { it.bitrate ?: 0 }
        assertTrue((enStreams[0].bitrate ?: 0) > maxOtherBps)
        assertEquals(129, (enStreams[0].bitrate ?: 0) / 1000)

        // Current language = "hi": selects Hindi first, with English original pinned right after.
        val hiTrack = extractTrackFromPlayer(
            fallback = track("multi1", "Global Video"),
            playerRoot = playerRoot,
            audioFormats = audio,
            videoFormats = emptyList(),
            preferredLanguage = "hi",
        )
        assertEquals("itag_140_hi.3", hiTrack.streamables.first().id)
        assertEquals("Hindi · AAC 129k", hiTrack.streamables.first().label)
        assertEquals("itag_140_en-US.4", hiTrack.streamables[1].id)
        assertTrue((hiTrack.streamables.first().bitrate ?: 0) > (hiTrack.streamables[1].bitrate ?: 0))
    }

    @Test
    fun extractHlsAudioRenditionSelectsPreferredLanguageAndCarriesDisplayName() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="234",NAME="Arabic",LANGUAGE="ar",DEFAULT=NO,URI="https://cdn/ar.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="234",NAME="Hindi",LANGUAGE="hi",DEFAULT=NO,URI="https://cdn/hi.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="234",NAME="English (US) original",LANGUAGE="en-US",DEFAULT=YES,URI="https://cdn/en.m3u8"
        """.trimIndent()
        val hi = assertNotNull(extractHlsAudioRendition(master, "UA", preferredLanguage = "hi"))
        assertEquals("https://cdn/hi.m3u8", hi.url)
        assertEquals("Hindi", hi.audioTrackName)

        val fallbackDefault = assertNotNull(extractHlsAudioRendition(master, "UA", preferredLanguage = "fr"))
        assertEquals("https://cdn/en.m3u8", fallbackDefault.url)
        assertEquals("English (US) original", fallbackDefault.audioTrackName)
    }

    // --- 12. WebView base.js sig + n solver & cache ---

    @Test
    fun jsSolverRunsHiddenWebViewOnceAndCachesNTransforms() = runTest(timeout = 30.seconds) {
        var webViewRuns = 0
        val fakeWebView = object : EchoWebView {
            override suspend fun run(task: WebViewTask): WebViewResult {
                webViewRuns++
                assertFalse(task.interactive)
                assertTrue(task.awaitPostMessage)
                assertEquals("https://music.youtube.com/robots.txt", task.url)
                assertTrue(task.userScripts.single().contains("/s/player/abc/base.js"))
                assertNotNull(task.evaluateJsOnStop)
                // Simulate Echo's observeWebViewTask returning empty messages while jsResult carries the payload.
                return WebViewResult(
                    finalUrl = task.url,
                    jsResult = """{"urls":["https://rr1.googlevideo.com/videoplayback?itag=774&n=SOLVED_N&sig=SOLVED_SIG"]}""",
                    messages = emptyList(),
                )
            }
        }
        val solver = YtmJsSolver(fakeWebView, logger = null)
        val cipher = YtmPlayerCipher(
            jsUrl = "https://music.youtube.com/s/player/abc/base.js",
            signatureTimestamp = 20802,
            steps = listOf(SigStep(SigOp.Reverse)),
        )
        val input = YtmCipherInput(
            url = "https://rr1.googlevideo.com/videoplayback?itag=774&n=ORIG_N",
            sp = "sig",
            s = "CBA",
        )
        val first = solver.solveBatch(cipher.jsUrl, listOf(input), cipher)
        assertEquals(1, webViewRuns)
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=774&n=SOLVED_N&sig=SOLVED_SIG", first.single())

        // Second call with same n-value solves in 0ms from nCache + pure-Kotlin cipher without launching WebView.
        val second = solver.solveBatch(cipher.jsUrl, listOf(input), cipher)
        assertEquals(1, webViewRuns)
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=774&n=SOLVED_N&sig=ABC", second.single())
    }

    // --- 13. parseHomePage empty tabRenderer envelope (paste.rs/gBYEe) ---

    @Test
    fun parseHomePageTreatsContentlessTabEnvelopeAsEmptyPageInsteadOfCrashing() {
        val emptyTabEnvelope = json(
            """
            {
              "responseContext": {},
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "title": "Home",
                      "selected": true,
                      "tabIdentifier": "FEmusic_home"
                    }
                  }]
                }
              }
            }
            """.trimIndent(),
        )
        val page = parseHomePage(emptyTabEnvelope, isFirstPage = false)
        assertTrue(page.items.isEmpty())
        assertNull(page.nextCursor)
    }
}
