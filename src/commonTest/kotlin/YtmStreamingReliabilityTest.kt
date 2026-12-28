package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.EchoException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * Tests for the B-section streaming-reliability work: continuation tokens (B1/B9),
 * playability mapping (B3), ciphered-format diagnostics (B5), stream expiry (B4) and
 * client-version overrides (B7).
 */
class YtmStreamingReliabilityTest {
    /**
     * Page 1's token for a public playlist, captured live on WEB_REMIX 2026-10-24
     * (limusic crates/innertube ctoken.rs SAMPLE).
     */
    private val sampleToken =
        "4qmFsgKHARIkVkxQTDVkRHg2ODFUNGJSN1pGMUl1V3pPdjFvbWxSYkU3UGlKGjplaDVRVkRwRFIyTnBSVVJCTTFGVlJrWlNWVlV3VWxWRmVFNXJSa1JSZWtXU0FRTUl1Z1R3QVFBJTNEmgIiUEw1ZER4NjgxVDRiUjdaRjFJdVd6T3Yxb21sUmJFN1BpSg%3D%3D"

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    // --- B9: positional continuation tokens ---

    @Test
    fun readsThePositionOfAKnownTokenShape() {
        assertEquals(103L, YtmContinuation.position(sampleToken))
    }

    @Test
    fun movesThePositionAndKeepsTheRest() {
        val moved = YtmContinuation.at(sampleToken, 442)
        // The exact token that answered the last 46 rows live (limusic test fixture).
        assertEquals(
            "4qmFsgJlEiRWTFBMNWREeDY4MVQ0YlI3WkYxSXVXek92MW9tbFJiRTdQaUoaGGVnZFFWRHBEVEc5RWtnRURDTG9FOEFFQZoCIlBMNWREeDY4MVQ0YlI3WkYxSXVXek92MW9tbFJiRTdQaUo%3D",
            moved,
        )
        assertNotNull(moved)
        assertEquals(442L, YtmContinuation.position(moved))
    }

    @Test
    fun leavesOtherShapesAlone() {
        // A params field it has never seen (a sorted list's token might carry one), plus junk.
        val p = YtmContinuation.encodeFields(
            listOf(
                PbField(15L, PbValue.Bytes("PT:CGc".encodeToByteArray())),
                PbField(7L, PbValue.Varint(1)),
            ),
        )
        val wrapped = encodeQueryComponent(base64UrlEncodeForTest(p))
        val inner = YtmContinuation.encodeFields(
            listOf(
                PbField(2L, PbValue.Bytes("VLx".encodeToByteArray())),
                PbField(3L, PbValue.Bytes(wrapped.encodeToByteArray())),
            ),
        )
        val token = encodeQueryComponent(base64UrlEncodeForTest(YtmContinuation.encodeFields(listOf(PbField(80226972L, PbValue.Bytes(inner))))))
        assertNull(YtmContinuation.position(token))
        assertNull(YtmContinuation.at(token, 200))
        assertNull(YtmContinuation.position("fixture-token-3"))
        assertNull(YtmContinuation.position(""))
    }

    // --- B1: continuation carrier + extraction ---

    @Test
    fun buildsTheContinuationQueryCarrier() {
        assertEquals(
            "&ctoken=tok%3D2&continuation=tok%3D2&type=next",
            YtmContinuation.continuationQuery("tok=2"),
        )
    }

    @Test
    fun extractsContinuationFromWrapperActions() {
        val append = json(
            """
            { "appendContinuationItemsAction": { "continuations": [ { "nextContinuationData": { "continuation": "APPEND_TOK" } } ] } }
            """.trimIndent(),
        )
        assertEquals("APPEND_TOK", YtmParsers.extractContinuation(append))
        val reload = json(
            """
            { "reloadContinuationItemsCommand": { "continuations": [ { "nextContinuationData": { "continuation": "RELOAD_TOK" } } ] } }
            """.trimIndent(),
        )
        assertEquals("RELOAD_TOK", YtmParsers.extractContinuation(reload))
    }

    @Test
    fun urlDecodeHandlesPercentEncoding() {
        assertEquals("a=b", urlDecode("a%3Db"))
        assertEquals("plain", urlDecode("plain"))
        assertNull(urlDecode("100%"))
    }

    // --- B3: playability mapping ---

    @Test
    fun mapsPlayabilityStatusesToSpecificIssues() {
        val ok = json("""{ "playabilityStatus": { "status": "OK" } }""")
        assertNull(YtmPlayabilityMapper.evaluate(ok).issue)

        val login = json(
            """{ "playabilityStatus": { "status": "LOGIN_REQUIRED", "reason": "Sign in" } }""",
        )
        assertEquals(YtmPlaybackIssue.LOGIN_REQUIRED, YtmPlayabilityMapper.evaluate(login).issue)

        val region = json(
            """{ "playabilityStatus": { "status": "ERROR", "reason": "This video is not available in your country." } }""",
        )
        assertEquals(YtmPlaybackIssue.REGION_BLOCKED, YtmPlayabilityMapper.evaluate(region).issue)

        val bot = json(
            """{ "playabilityStatus": { "status": "ERROR", "reason": "Sign in to confirm you're not a bot" } }""",
        )
        assertEquals(YtmPlaybackIssue.BOT_CHECK, YtmPlayabilityMapper.evaluate(bot).issue)

        val age = json(
            """{ "playabilityStatus": { "status": "AGE_VERIFIED", "reason": "Age-restricted content" } }""",
        )
        assertEquals(YtmPlaybackIssue.AGE_RESTRICTED, YtmPlayabilityMapper.evaluate(age).issue)
    }

    @Test
    fun mapsIssuesToUserFacingErrors() {
        val loginEx = assertIs<EchoException>(
            YtmPlayabilityMapper.toException(YtmPlaybackIssue.LOGIN_REQUIRED, "LOGIN_REQUIRED", "Sign in"),
        )
        assertEquals(EchoError.LoginRequired, loginEx.error)

        val regionEx = assertIs<EchoException>(
            YtmPlayabilityMapper.toException(YtmPlaybackIssue.REGION_BLOCKED, "ERROR", "not available in your country"),
        )
        val regionError = assertIs<EchoError.Custom>(regionEx.error)
        assertEquals("region_blocked", regionError.code)
        assertEquals(true, regionError.message?.contains("not available in your country"))

        val botEx = assertIs<EchoException>(
            YtmPlayabilityMapper.toException(YtmPlaybackIssue.BOT_CHECK, "ERROR", "confirm you're not a bot"),
        )
        assertEquals("bot_check", assertIs<EchoError.Custom>(botEx.error).code)
    }

    // --- B4: stream expiry ---

    @Test
    fun parsesStreamExpiryFromEitherJsonShape() {
        val stringShape = json("""{ "streamingData": { "expiresInSeconds": "21540" } }""")
        assertEquals(21_540_000L, YtmParsers.parseStreamExpiryMs(stringShape))
        val numberShape = json("""{ "streamingData": { "expiresInSeconds": 21540 } }""")
        assertEquals(21_540_000L, YtmParsers.parseStreamExpiryMs(numberShape))
        assertNull(YtmParsers.parseStreamExpiryMs(json("""{ "streamingData": {} }""")))
    }

    // --- B5: ciphered-format diagnostics ---

    @Test
    fun countsCipheredFormats() {
        val root = json(
            """
            { "streamingData": { "adaptiveFormats": [
                { "itag": 140, "url": "https://x/y", "mimeType": "audio/mp4" },
                { "itag": 251, "signatureCipher": "url=...&s=...", "mimeType": "audio/webm" },
                { "itag": 139, "cipher": "abc", "mimeType": "audio/mp4" }
            ] } }
            """.trimIndent(),
        )
        assertEquals(2, YtmParsers.countCipheredFormats(root))
        assertEquals(0, YtmParsers.countCipheredFormats(json("""{ "streamingData": {} }""")))
    }

    // --- B7: client overrides ---

    @Test
    fun appliesClientVersionOverrides() {
        val overridden = YtmClients.WEB_REMIX.withClientOverride(
            YtmClientOverride(version = "9.99999999.99.00", userAgent = null),
        )
        assertEquals("9.99999999.99.00", overridden.clientVersion)
        assertEquals(YtmClients.WEB_REMIX.userAgent, overridden.userAgent)
        assertEquals(YtmClients.WEB_REMIX, YtmClients.WEB_REMIX.withClientOverride(null))
        // Blank overrides are ignored.
        assertEquals(
            YtmClients.VISIONOS,
            YtmClients.VISIONOS.withClientOverride(YtmClientOverride(version = "  ", userAgent = "")),
        )
    }

    // --- B9 integration: page-ahead merge ---

    private fun itemJson(videoId: String): String =
        """
        { "musicResponsiveListItemRenderer": {
            "flexColumns": [ { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Track $videoId" } ] } } } ],
            "playlistItemData": { "videoId": "$videoId" }
        } }
        """.trimIndent()

    private fun shelfPage(items: List<String>, continuation: String?): String = buildString {
        append("""{ "continuationContents": { "musicPlaylistShelfContinuation": { "contents": [""")
        append(items.joinToString(","))
        append("] ")
        if (continuation != null) {
            append(""", "continuations": [ { "nextContinuationData": { "continuation": "$continuation" } } ] """)
        }
        append("} } }")
    }

    @Test
    fun playlistPageAheadMergesPositionalPages() = runTest(timeout = 30.seconds) {
        val firstItems = (0 until 50).map { itemJson("v$it") }
        val firstPage = YtmParsers.parseListTracks(
            json(shelfPage(firstItems, sampleToken)),
        )
        assertEquals(50, firstPage.items.size)
        assertEquals(sampleToken, firstPage.nextCursor)

        val aheadPage = json(shelfPage(listOf(itemJson("v50"), itemJson("v51")), "NEXT_TOKEN"))
        val result = YtmPagination.fetchPlaylistPageAhead({ aheadPage }, firstPage)
        assertEquals(52, result.items.size)
        assertEquals("v50", result.items[50].id)
        assertEquals("NEXT_TOKEN", result.nextCursor)
    }

    @Test
    fun playlistPageAheadStopsOnRepeatRows() = runTest(timeout = 30.seconds) {
        val firstItems = (0 until 50).map { itemJson("v$it") }
        val firstPage = YtmParsers.parseListTracks(json(shelfPage(firstItems, sampleToken)))
        // A built page that repeats a row from earlier means YouTube answered another position.
        val poisoned = json(shelfPage(listOf(itemJson("v0"), itemJson("v99")), "NEXT_TOKEN"))
        val result = YtmPagination.fetchPlaylistPageAhead({ poisoned }, firstPage)
        assertEquals(50, result.items.size)
        assertEquals(sampleToken, result.nextCursor)
    }

    @Test
    fun playlistPageAheadIgnoresUnknownTokenShapes() = runTest(timeout = 30.seconds) {
        val firstItems = (0 until 50).map { itemJson("v$it") }
        val firstRoot = json(shelfPage(firstItems, "opaque-token"))
        val firstPage = YtmParsers.parseListTracks(firstRoot)
        var called = 0
        val result = YtmPagination.fetchPlaylistPageAhead({ called++; firstRoot }, firstPage)
        assertEquals(0, called)
        assertEquals(firstPage, result)
    }
}

/** Test-only bridge to the private base64url encoder in [YtmContinuation]. */
private fun base64UrlEncodeForTest(bytes: ByteArray): String {
    // Re-encode via the public at()/position() path is not possible; use a local copy.
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    return buildString {
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
            append(alphabet[b0 shr 2])
            append(alphabet[((b0 and 0x03) shl 4) or (b1 shr 4)])
            if (i + 1 < bytes.size) append(alphabet[((b1 and 0x0F) shl 2) or (b2 shr 6)])
            if (i + 2 < bytes.size) append(alphabet[b2 and 0x3F])
            i += 3
        }
    }
}