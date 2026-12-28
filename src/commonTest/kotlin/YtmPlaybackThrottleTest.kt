package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.EchoException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Coverage for the "only HLS works" playback investigation (2026-12-28):
 * the Range-pinned plain stream headers (googlevideo rate-limits no-Range sustained
 * responses to ~256 kbps), SABR-only format detection, and the resolve-failure mapping
 * that names SABR-only answers instead of the opaque "no usable formats".
 */
class YtmPlaybackThrottleTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    // --- Range pinning on plain stream requests ---

    @Test
    fun plainStreamHeadersCarryUserAgentAndRange() {
        val headers = plainStreamHeaders("SomeUA/1.0")
        assertEquals("SomeUA/1.0", headers["User-Agent"])
        // googlevideo caps no-Range sustained responses at ~256 kbps; the host's media3
        // data source opens at position 0 without a Range header, so we pin it here.
        assertEquals("bytes=0-", headers["Range"])
        assertEquals(2, headers.size)
    }

    // --- SABR-only format detection (the IOS client's 2026-12 answer shape) ---

    /**
     * Trimmed shape of the live IOS (IPHONE profile) player response of 2026-12-28: 23
     * adaptiveFormats, every one metadata-only (no url, no signatureCipher/cipher), with
     * the payload behind streamingData.serverAbrStreamingUrl and no hlsManifestUrl.
     */
    private val sabrOnlyRoot = json(
        """
        { "playabilityStatus": { "status": "OK" },
          "streamingData": {
            "expiresInSeconds": "21540",
            "serverAbrStreamingUrl": "https://sabr.youtube.youtube.com/youtubei/v1/streaming",
            "probeUrl": "https://sabrialt.youtube.com/stream2",
            "adaptiveFormats": [
              { "itag": 251, "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 128426,
                "initRange": { "start": "0", "end": 567 }, "indexRange": { "start": "568", "end": 1024 },
                "contentLength": "4398951", "quality": "tiny", "qualityLabel": "opus" },
              { "itag": 140, "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 129545,
                "initRange": { "start": "0", "end": 567 }, "indexRange": { "start": "568", "end": 1024 } },
              { "itag": 137, "mimeType": "video/mp4; codecs=\"avc1.640020\"", "bitrate": 176331,
                "initRange": { "start": "0", "end": 567 }, "indexRange": { "start": "568", "end": 1024 } }
            ] } }
        """.trimIndent(),
    )

    @Test
    fun countsSabrOnlyFormatsWithoutAUrlOrCipher() {
        assertEquals(3, countSabrOnlyFormats(sabrOnlyRoot))
        // Plain and ciphered formats are not SABR-only.
        val plain = json(
            """
            { "streamingData": { "adaptiveFormats": [
                { "itag": 251, "url": "https://x/y", "mimeType": "audio/webm" },
                { "itag": 140, "signatureCipher": "url=...&s=...", "mimeType": "audio/mp4" }
            ] } }
            """.trimIndent(),
        )
        assertEquals(0, countSabrOnlyFormats(plain))
        // And ciphered formats still count as ciphered, not SABR.
        assertEquals(1, countCipheredFormats(plain))
        assertEquals(0, countSabrOnlyFormats(json("""{ "streamingData": {} }""")))
        assertEquals(0, countSabrOnlyFormats(json("{}")))
    }

    @Test
    fun sabrOnlyResponseYieldsNoExtractableFormats() {
        // The live IOS answer produces nothing extractable: no plain url (audio/video),
        // no hlsManifestUrl (HLS) — this is why the chain used to dead-end opaquely.
        assertTrue(extractAudioFormats(sabrOnlyRoot, YtmClients.IPHONE.userAgent).isEmpty())
        assertTrue(extractVideoFormats(sabrOnlyRoot, YtmClients.IPHONE.userAgent).isEmpty())
        assertTrue(extractHlsFormats(sabrOnlyRoot, YtmClients.IPHONE.userAgent).isEmpty())
    }

    // --- resolve-failure mapping ---

    @Test
    fun sabrOnlyChainFailsWithASpecificError() {
        val ex = assertIs<EchoException>(
            mapResolveFailure(
                "UmlQD_F8u8E",
                listOf(
                    YtmClientAttempt(
                        clientId = "iphone", clientName = "IOS", playability = null,
                        httpStatus = 200, networkError = null, cipheredFormats = 0,
                        sabrOnlyFormats = 23,
                    ),
                ),
            ),
        )
        val custom = assertIs<EchoError.Custom>(ex.error)
        assertEquals("sabr_only", custom.code)
        assertTrue(custom.message?.contains("SABR") == true)
        assertTrue(custom.message?.contains("UmlQD_F8u8E") == true)
    }

    @Test
    fun playabilityRefusalsStillWinOverSabrDiagnostics() {
        // A bot-check refusal is more actionable than the SABR answer behind it.
        val ex = assertIs<EchoException>(
            mapResolveFailure(
                "vid1",
                listOf(
                    YtmClientAttempt(
                        clientId = "visionos", clientName = "VISIONOS",
                        playability = YtmPlayability(
                            "ERROR", "Sign in to confirm you're not a bot",
                            YtmPlaybackIssue.BOT_CHECK,
                        ),
                        httpStatus = 200, networkError = null, cipheredFormats = 0,
                    ),
                    YtmClientAttempt(
                        clientId = "iphone", clientName = "IOS", playability = null,
                        httpStatus = 200, networkError = null, cipheredFormats = 0,
                        sabrOnlyFormats = 23,
                    ),
                ),
            ),
        )
        assertEquals("bot_check", assertIs<EchoError.Custom>(ex.error).code)
    }

    @Test
    fun cipheredDiagnosticsTakePrecedenceOverSabr() {
        val ex = assertIs<EchoException>(
            mapResolveFailure(
                "vid2",
                listOf(
                    YtmClientAttempt(
                        clientId = "web_remix", clientName = "WEB_REMIX", playability = null,
                        httpStatus = 200, networkError = null, cipheredFormats = 5,
                    ),
                    YtmClientAttempt(
                        clientId = "iphone", clientName = "IOS", playability = null,
                        httpStatus = 200, networkError = null, cipheredFormats = 0,
                        sabrOnlyFormats = 23,
                    ),
                ),
            ),
        )
        assertEquals("ciphered_stream", assertIs<EchoError.Custom>(ex.error).code)
    }

    @Test
    fun sabrOnlyDiagnosisWinsOverHttpRefusalDetails() {
        // Same precedence the ciphered_stream branch set: when any client answered
        // SABR-only, that is the actionable diagnosis, even beside HTTP refusals.
        val ex = assertIs<EchoException>(
            mapResolveFailure(
                "vid3",
                listOf(
                    YtmClientAttempt(
                        clientId = "visionos", clientName = "VISIONOS", playability = null,
                        httpStatus = 400, networkError = null, cipheredFormats = 0,
                    ),
                    YtmClientAttempt(
                        clientId = "iphone", clientName = "IOS", playability = null,
                        httpStatus = 200, networkError = null, cipheredFormats = 0,
                        sabrOnlyFormats = 23,
                    ),
                ),
            ),
        )
        val custom = assertIs<EchoError.Custom>(ex.error)
        assertEquals("sabr_only", custom.code)
        assertTrue(custom.message?.contains("23 format(s)") == true)
    }

    @Test
    fun noFormatsAnywhereStillMapsToNetworkOrRefused() {
        // Nothing served at all (no SABR, no cipher, no refusals): network error.
        val ex = assertIs<EchoException>(
            mapResolveFailure(
                "vid4",
                listOf(
                    YtmClientAttempt(
                        clientId = "iphone", clientName = "IOS", playability = null,
                        httpStatus = null, networkError = "timeout", cipheredFormats = 0,
                    ),
                ),
            ),
        )
        assertIs<EchoError.Network>(ex.error)

        // An empty OK answer without SABR/cipher keeps the generic refused mapping.
        val ex2 = assertIs<EchoException>(
            mapResolveFailure(
                "vid5",
                listOf(
                    YtmClientAttempt(
                        clientId = "iphone", clientName = "IOS", playability = null,
                        httpStatus = 200, networkError = null, cipheredFormats = 0,
                    ),
                ),
            ),
        )
        val custom2 = assertIs<EchoError.Custom>(ex2.error)
        assertEquals("playback_refused", custom2.code)
        assertTrue(custom2.message?.contains("IOS: HTTP 200") == true)

        // A client that answered nothing at all keeps the old "no usable formats" wording.
        val ex3 = assertIs<EchoException>(
            mapResolveFailure(
                "vid6",
                listOf(
                    YtmClientAttempt(
                        clientId = "visionos", clientName = "VISIONOS", playability = null,
                        httpStatus = 400, networkError = null, cipheredFormats = 0,
                    ),
                    YtmClientAttempt(
                        clientId = "iphone", clientName = "IOS", playability = null,
                        httpStatus = null, networkError = null, cipheredFormats = 0,
                    ),
                ),
            ),
        )
        assertTrue(
            assertIs<EchoError.Custom>(ex3.error).message?.contains("no usable formats") == true,
        )
    }

    @Test
    fun attemptDefaultsKeepSabrCountOptional() {
        // Existing call sites (network/HTTP/playability attempts) keep compiling and
        // default to zero SABR formats.
        val attempt = YtmClientAttempt("x", "X", null, 200, null, cipheredFormats = 0)
        assertEquals(0, attempt.sabrOnlyFormats)
        assertNull(attempt.playability)
    }
}