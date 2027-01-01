package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.ByteChunkReader
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.PlatformKind
import dev.brahmkshatriya.echo.models.SeekableByteStream
import dev.brahmkshatriya.echo.models.asException
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException

internal class YtmRangeResponse(
    val status: Int,
    val bytes: ByteArray,
    val contentRange: String? = null,
)

internal fun isGoogleVideoUrl(url: String): Boolean {
    val afterScheme = url.substringAfter("://", "")
    if (afterScheme.isEmpty()) return false
    val host = afterScheme
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
        .substringBefore(':')
        .lowercase()
    return host == "googlevideo.com" || host.endsWith(".googlevideo.com")
}

internal fun shouldUseChunkedRawStream(url: String, platform: PlatformKind): Boolean =
    platform != PlatformKind.Web && isGoogleVideoUrl(url)

/**
 * Parses the total stream byte length from an HTTP `Content-Range` header such as
 * `bytes 0-524287/5409281`. Returns `null` when absent, malformed, or unknown (`*`).
 */
internal fun parseContentRangeTotal(header: String?): Long? {
    if (header.isNullOrBlank()) return null
    val slashIdx = header.lastIndexOf('/')
    if (slashIdx < 0 || slashIdx + 1 >= header.length) return null
    return header.substring(slashIdx + 1).trim().toLongOrNull()?.takeIf { it > 0L }
}

/**
 * Pull-based [SeekableByteStream] that fetches bounded 512 KiB byte ranges from YouTube's
 * `googlevideo.com` CDN.
 *
 * Unranged progressive GETs to `googlevideo.com` are throttled server-side to ~34 KB/s,
 * whereas bounded `Range: bytes=start-end` windows run at full CDN speed (~4–6 MB/s) and
 * allow instant random-access seeking without hanging players on static Range headers.
 * Expired URLs (`HTTP 403` / `410`) trigger a transparent one-shot refresh via [onRefresh].
 */
internal class YtmChunkedAudioStream(
    initialUrl: String,
    initialUserAgent: String,
    initialContentLength: Long?,
    private val fetchRange: suspend (url: String, userAgent: String, rangeHeader: String) -> YtmRangeResponse,
    private val onRefresh: (suspend () -> YtmStreamUrl?)? = null,
    private val windowSizeBytes: Int = DEFAULT_WINDOW_BYTES,
) : SeekableByteStream {

    constructor(
        initialUrl: String,
        initialUserAgent: String,
        initialContentLength: Long?,
        http: HttpClient,
        onRefresh: (suspend () -> YtmStreamUrl?)? = null,
        windowSizeBytes: Int = DEFAULT_WINDOW_BYTES,
    ) : this(
        initialUrl = initialUrl,
        initialUserAgent = initialUserAgent,
        initialContentLength = initialContentLength,
        fetchRange = { url, ua, rangeHeader ->
            val response = http.get(url) {
                header(HttpHeaders.Range, rangeHeader)
                header(HttpHeaders.AcceptEncoding, "identity")
                header(HttpHeaders.UserAgent, ua)
                header(HttpHeaders.Origin, YtmClients.ORIGIN)
                header("Referer", YtmClients.REFERER)
            }
            val status = response.status.value
            val body = if (status == 200 || status == 206) response.bodyAsBytes() else ByteArray(0)
            YtmRangeResponse(
                status = status,
                bytes = body,
                contentRange = response.headers[HttpHeaders.ContentRange],
            )
        },
        onRefresh = onRefresh,
        windowSizeBytes = windowSizeBytes,
    )

    init {
        require(initialUrl.isNotBlank()) { "Initial stream URL must not be blank" }
        require(windowSizeBytes > 0) { "windowSizeBytes must be positive: $windowSizeBytes" }
    }

    private var currentUrl: String = initialUrl
    private var currentUserAgent: String = initialUserAgent
    private var knownContentLength: Long? = initialContentLength?.takeIf { it > 0L }

    override val contentLength: Long?
        get() = knownContentLength

    override val seekable: Boolean = true

    override suspend fun open(offset: Long, length: Long?): ByteChunkReader {
        val safeOffset = offset.coerceAtLeast(0L)
        val total = knownContentLength
        if (length == 0L || (total != null && safeOffset >= total)) {
            return EmptyByteChunkReader
        }
        val boundedLength = when {
            length != null && total != null -> minOf(length, (total - safeOffset).coerceAtLeast(0L))
            length != null -> length.coerceAtLeast(0L)
            total != null -> (total - safeOffset).coerceAtLeast(0L)
            else -> null
        }
        return ChunkedReader(
            startOffset = safeOffset,
            initialRemaining = boundedLength,
        )
    }

    private object EmptyByteChunkReader : ByteChunkReader {
        override suspend fun read(maxBytes: Int): ByteArray? = null
        override suspend fun close() {}
    }

    private inner class ChunkedReader(
        startOffset: Long,
        initialRemaining: Long?,
    ) : ByteChunkReader {
        private var currentOffset: Long = startOffset
        private var remaining: Long? = initialRemaining
        private var buffer: ByteArray = ByteArray(0)
        private var bufferPos: Int = 0
        private var bufferEnd: Int = 0
        private var chunksFetched: Int = 0
        private var closed: Boolean = false

        override suspend fun read(maxBytes: Int): ByteArray? {
            if (closed) return null
            val want = maxBytes.coerceAtLeast(1)
            val rem = remaining
            if (rem != null && rem <= 0L) return null

            if (bufferPos >= bufferEnd) {
                if (!fillBuffer()) return null
            }

            val avail = bufferEnd - bufferPos
            if (avail <= 0) return null
            val clamped = rem?.let { minOf(want.toLong(), it).toInt() } ?: want
            val count = minOf(avail, clamped)
            if (count <= 0) return null

            val chunk = buffer.copyOfRange(bufferPos, bufferPos + count)
            bufferPos += count
            currentOffset += count.toLong()
            if (rem != null) {
                remaining = rem - count.toLong()
            }
            return chunk
        }

        override suspend fun close() {
            closed = true
            buffer = ByteArray(0)
            bufferPos = 0
            bufferEnd = 0
        }

        private suspend fun fillBuffer(): Boolean {
            val rem = remaining
            if (rem != null && rem <= 0L) return false
            val total = knownContentLength
            if (total != null && currentOffset >= total) return false

            val chunkWindow = if (chunksFetched == 0) {
                minOf(windowSizeBytes, INITIAL_WINDOW_BYTES)
            } else {
                windowSizeBytes
            }
            val desired = rem?.let { minOf(it, chunkWindow.toLong()) } ?: chunkWindow.toLong()
            var rangeEnd = currentOffset + desired - 1L
            if (total != null) {
                rangeEnd = minOf(rangeEnd, total - 1L)
            }
            if (rangeEnd < currentOffset) return false

            val rangeHeader = "bytes=$currentOffset-$rangeEnd"
            var refreshAttempts = 0
            var networkRetries = 0
            var lastStatus = -1
            var lastError: Throwable? = null

            while (true) {
                val response = try {
                    fetchRange(currentUrl, currentUserAgent, rangeHeader)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    lastError = t
                    if (networkRetries < MAX_NETWORK_RETRIES) {
                        networkRetries++
                        continue
                    }
                    break
                }

                when (val status = response.status) {
                    206 -> {
                        parseContentRangeTotal(response.contentRange)?.let { parsedTotal ->
                            if (knownContentLength == null) {
                                knownContentLength = parsedTotal
                            }
                        }
                        val bytes = response.bytes
                        if (bytes.isEmpty()) return false
                        val clampedEnd = rem?.let { minOf(bytes.size.toLong(), it).toInt() } ?: bytes.size
                        buffer = bytes
                        bufferPos = 0
                        bufferEnd = clampedEnd
                        chunksFetched++
                        return bufferPos < bufferEnd
                    }
                    200 -> {
                        val bytes = response.bytes
                        knownContentLength = bytes.size.toLong()
                        if (currentOffset >= bytes.size.toLong()) return false
                        val start = currentOffset.toInt()
                        val avail = bytes.size - start
                        val count = rem?.let { minOf(avail.toLong(), it).toInt() } ?: avail
                        buffer = bytes
                        bufferPos = start
                        bufferEnd = start + count
                        chunksFetched++
                        return bufferPos < bufferEnd
                    }
                    416 -> return false
                    403, 410 -> {
                        lastStatus = status
                        if (refreshAttempts < MAX_REFRESH_RETRIES && tryRefreshStream()) {
                            refreshAttempts++
                            continue
                        }
                        break
                    }
                    else -> {
                        lastStatus = status
                        break
                    }
                }
            }

            val msg = "YouTube audio range request $rangeHeader failed" +
                if (lastStatus > 0) " (HTTP $lastStatus)" else ""
            throw EchoError.Network(
                statusCode = lastStatus.takeIf { it > 0 },
                message = msg,
            ).asException(msg, cause = lastError)
        }

        private suspend fun tryRefreshStream(): Boolean {
            val refresh = onRefresh ?: return false
            val fresh = try {
                refresh.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return false
            }
            if (fresh == null || fresh.url.isBlank()) return false
            currentUrl = fresh.url
            currentUserAgent = fresh.userAgent
            fresh.contentLength?.takeIf { it > 0L }?.let { knownContentLength = it }
            return true
        }
    }

    companion object {
        const val INITIAL_WINDOW_BYTES: Int = 64 * 1024
        const val DEFAULT_WINDOW_BYTES: Int = 512 * 1024
        private const val MAX_NETWORK_RETRIES: Int = 1
        private const val MAX_REFRESH_RETRIES: Int = 3
    }
}
