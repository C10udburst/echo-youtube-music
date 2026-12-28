package dev.brahmkshatriya.echo.extension.ytm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
internal fun nowEpochMs(): Long = Clock.System.now().toEpochMilliseconds()

internal data class YtmStreamUrl(val url: String, val userAgent: String)

internal data class YtmAudioFormat(
    val itag: Int,
    val url: String,
    val mimeType: String,
    val bitrate: Int,
    val sampleRate: Int?,
    val contentLength: Long?,
    val userAgent: String,
    // PLAN C6: raw mimeType keeps the codecs= parameter for accurate labelling.
    val rawMimeType: String = mimeType,
)

internal data class YtmVideoFormat(
    val itag: Int,
    val url: String,
    val mimeType: String,
    val bitrate: Int,
    val width: Int,
    val height: Int,
    val qualityLabel: String?,
    val isMuxed: Boolean,
    val userAgent: String,
    val rawMimeType: String = mimeType,
)

/**
 * An HLS (.m3u8) stream from a player response. SABR-only clients (IPHONE) expose just the
 * master manifest; [extractHlsAudioRendition] narrows that to an audio-only media
 * playlist when one is available. [mimeType] is the manifest type the Echo host maps to
 * [dev.brahmkshatriya.echo.models.StreamMedia.Http.Format.Hls] playback.
 */
internal data class YtmHlsFormat(
    val url: String,
    val mimeType: String,
    val userAgent: String,
    val itag: Int? = null,
    val isAudioOnly: Boolean = false,
    val bitrate: Int = 0,
)

internal data class YtmResolvedMedia(
    val playerRoot: JsonObject,
    val audioFormats: List<YtmAudioFormat>,
    val videoFormats: List<YtmVideoFormat>,
    /** HLS (.m3u8) manifests from this resolve — the iOS client's output and a complement elsewhere. */
    val hlsFormats: List<YtmHlsFormat> = emptyList(),
    val clientName: String = "UNKNOWN",
    val resolvedAtMs: Long = 0L,
    /** Wall-clock ms when the stream URLs in [playerRoot] expire, when YouTube said (B4). */
    val expiresAtMs: Long? = null,
    /** Formats present but carrying signatureCipher/cipher instead of a plain url (B5). */
    val cipheredFormatCount: Int = 0,
)

// Safe JsonElement navigation helpers
internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.int(key: String): Int? = str(key)?.toIntOrNull()
internal fun JsonObject.lng(key: String): Long? = str(key)?.toLongOrNull()
internal fun JsonElement.asObj(): JsonObject? = this as? JsonObject
internal fun JsonElement.asArr(): JsonArray? = this as? JsonArray
