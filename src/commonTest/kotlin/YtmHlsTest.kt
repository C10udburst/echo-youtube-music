package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.track
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * HLS (iPhone / IOS client) support: master-manifest extraction from the player response,
 * audio-only rendition parsing from a master manifest, mime/UA propagation, and the streamable
 * wiring that carries `format=hls` through to `tracks { load }`.
 */
class YtmHlsTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private val iosUa = YtmClients.IPHONE.userAgent

    // --- IPHONE client profile ---

    @Test
    fun iphoneProfileUsesTheValidIosClientName() {
        // "IPHONE" is rejected by InnerTube (400 INVALID_ARGUMENT); the real clientName is "IOS".
        assertEquals("IOS", YtmClients.IPHONE.clientName)
        assertEquals("5", YtmClients.IPHONE.clientId)
        assertEquals("iphone", YtmClients.IPHONE.id)
        assertTrue(YtmClients.IPHONE.userAgent.startsWith("com.google.ios.youtube/"))
        // Bundled for B7 settings and present in the B2 fallback chain.
        assertTrue(YtmClients.ALL.contains(YtmClients.IPHONE))
        assertTrue(YtmClients.PLAYER_CLIENTS.contains(YtmClients.IPHONE))
    }

    // --- master manifest extraction (pure JSON) ---

    @Test
    fun extractsHlsMasterFromPlayerResponse() {
        val root = json(
            """
            { "streamingData": {
                "hlsManifestUrl": "https://manifest.googlevideo.com/api/manifest/hls_variant/x/playlist/index.m3u8",
                "expiresInSeconds": "21540"
            } }
            """.trimIndent(),
        )
        val hls = YtmParsers.extractHlsFormats(root, iosUa)
        assertEquals(1, hls.size)
        val fmt = hls.first()
        assertTrue(fmt.url.endsWith("/playlist/index.m3u8"))
        assertEquals("application/x-mpegURL", fmt.mimeType)
        assertEquals(iosUa, fmt.userAgent)
        assertEquals(false, fmt.isAudioOnly)
        assertNull(fmt.itag)
    }

    @Test
    fun noHlsWhenManifestAbsentOrBlank() {
        assertTrue(YtmParsers.extractHlsFormats(json("""{ "streamingData": {} }"""), iosUa).isEmpty())
        assertTrue(
            YtmParsers.extractHlsFormats(
                json("""{ "streamingData": { "hlsManifestUrl": "  " } }"""),
                iosUa,
            ).isEmpty(),
        )
        assertTrue(YtmParsers.extractHlsFormats(json("{}"), iosUa).isEmpty())
    }

    // --- audio-only rendition parsing (pure m3u8 text) ---

    private val masterManifest = buildString {
        appendLine("#EXTM3U")
        appendLine(
            "#EXT-X-MEDIA:URI=\"https://manifest.googlevideo.com/a/itag/233/playlist/index.m3u8\"," +
                "TYPE=AUDIO,GROUP-ID=\"233\",NAME=\"Default\",DEFAULT=YES,AUTOSELECT=YES",
        )
        appendLine(
            "#EXT-X-MEDIA:URI=\"https://manifest.googlevideo.com/b/itag/234/playlist/index.m3u8\"," +
                "TYPE=AUDIO,GROUP-ID=\"234\",NAME=\"Default\",DEFAULT=YES,AUTOSELECT=YES",
        )
        appendLine(
            "#EXT-X-MEDIA:URI=\"https://manifest.googlevideo.com/c/playlist/index.m3u8\"," +
                "TYPE=SUBTITLES,GROUP-ID=\"vtt\",LANGUAGE=\"en\",NAME=\"English\",DEFAULT=NO",
        )
        appendLine(
            "#EXT-X-STREAM-INF:BANDWIDTH=385245,CODECS=\"avc1,mp4a.40.2\",RESOLUTION=426x240,AUDIO=\"234\"",
        )
        appendLine("https://manifest.googlevideo.com/d/itag/229/playlist/index.m3u8")
    }

    @Test
    fun prefersAacLcAudioRenditionFromMaster() {
        val rendition = YtmParsers.extractHlsAudioRendition(masterManifest, iosUa)
        assertNotNull(rendition)
        // itag 234 (AAC-LC) wins over 233 (HE-AAC); subtitles and muxed variants are ignored.
        assertEquals(234, rendition.itag)
        assertTrue(rendition.url.contains("/itag/234/"))
        assertEquals(true, rendition.isAudioOnly)
        assertEquals("application/x-mpegURL", rendition.mimeType)
        assertEquals(iosUa, rendition.userAgent)
    }

    @Test
    fun fallsBackToHeAacWhenAacLcAbsent() {
        val only233 = masterManifest.lines()
            .filterNot { it.contains("GROUP-ID=\"234\"") }
            .joinToString("\n")
        val rendition = YtmParsers.extractHlsAudioRendition(only233, iosUa)
        assertNotNull(rendition)
        assertEquals(233, rendition.itag)
        assertTrue(rendition.isAudioOnly)
    }

    @Test
    fun noRenditionWhenMasterHasNoAudioGroup() {
        val videoOnly = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=385245,AUDIO="234"
            https://manifest.googlevideo.com/d/playlist/index.m3u8
        """.trimIndent()
        assertNull(YtmParsers.extractHlsAudioRendition(videoOnly, iosUa))
        assertNull(YtmParsers.extractHlsAudioRendition("", iosUa))
    }

    // --- streamable id stability (B4 re-resolve matching) ---

    @Test
    fun hlsStreamableIdsAreStable() {
        val audio = YtmHlsFormat("u", "application/x-mpegURL", iosUa, itag = 234, isAudioOnly = true)
        val master = YtmHlsFormat("u", "application/x-mpegURL", iosUa)
        assertEquals("hls_audio_234", YtmParsers.hlsStreamableId(audio))
        assertEquals("hls_master", YtmParsers.hlsStreamableId(master))
    }

    // --- streamable wiring: mime/UA/format propagate into the Track ---

    @Test
    fun extractTrackFromPlayerEmitsHlsStreamablesAlongsidePlain() {
        val playerRoot = json(
            """
            { "videoDetails": { "title": "T", "author": "A", "lengthSeconds": "213" } }
            """.trimIndent(),
        )
        val audio = YtmAudioFormat(
            itag = 251,
            url = "https://x/opus",
            mimeType = "audio/webm",
            bitrate = 128930,
            sampleRate = 44100,
            contentLength = null,
            userAgent = iosUa,
            rawMimeType = "audio/webm; codecs=\"opus\"",
        )
        val hls = YtmHlsFormat(
            url = "https://manifest.googlevideo.com/x/playlist/index.m3u8",
            mimeType = "application/x-mpegURL",
            userAgent = iosUa,
            itag = 234,
            isAudioOnly = true,
        )
        val trackOut = YtmParsers.extractTrackFromPlayer(
            fallback = track("vid", "T"),
            playerRoot = playerRoot,
            audioFormats = listOf(audio),
            videoFormats = emptyList(),
            hlsFormats = listOf(hls),
            resolvedAtMs = 1_000L,
            expiresAtMs = 2_000L,
        )
        // C6 ordering: the plain webm stream stays first; HLS is appended as a complement.
        assertEquals(2, trackOut.streamables.size)
        assertEquals("itag_251", trackOut.streamables[0].id)

        val hlsStreamable = trackOut.streamables[1]
        assertEquals(Streamable.Kind.Audio, hlsStreamable.kind)
        assertEquals("hls_audio_234", hlsStreamable.id)
        assertEquals("application/x-mpegURL", hlsStreamable.mimeType)
        assertEquals("hls", hlsStreamable.extras["format"])
        assertEquals("true", hlsStreamable.extras["hlsAudioOnly"])
        assertEquals("https://manifest.googlevideo.com/x/playlist/index.m3u8", hlsStreamable.extras["url"])
        assertEquals(iosUa, hlsStreamable.extras["ua"])
        assertEquals("application/x-mpegURL", hlsStreamable.extras["mime"])
        // B4 expiry metadata travels with the HLS streamable too.
        assertEquals("1000", hlsStreamable.extras["fetchedAtMs"])
        assertEquals("2000", hlsStreamable.extras["expiresAtMs"])
    }

    @Test
    fun extractTrackFromPlayerWithoutHlsIsUnchanged() {
        val playerRoot = json("""{ "videoDetails": { "title": "T", "lengthSeconds": "1" } }""")
        val trackOut = YtmParsers.extractTrackFromPlayer(
            fallback = track("vid", "T"),
            playerRoot = playerRoot,
            audioFormats = emptyList(),
            videoFormats = emptyList(),
        )
        assertTrue(trackOut.streamables.isEmpty())
    }
}