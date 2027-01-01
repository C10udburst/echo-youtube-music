package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.models.ByteChunkReader
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.PlatformKind
import dev.brahmkshatriya.echo.models.SeekableByteStream
import dev.brahmkshatriya.echo.models.asException
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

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
 * Expired URLs (`HTTP 403` / `410`) trigger a transparent one-shot refresh via [onRefresh];
 * persistent network failures (googlevideo dropping keep-alive connections mid-body, or the
 * ~1 MiB PO-token cap that cuts ~20% of anonymous `visitorData` sessions) also refresh the
 * URL after the bounded same-URL retries are exhausted, since a freshly resolved URL comes
 * from a new signed request — and, when [onRefresh] rotates `visitorData`, a new session
 * bucket.
 */
internal class YtmChunkedAudioStream(
    initialUrl: String,
    initialUserAgent: String,
    initialContentLength: Long?,
    private val fetchRange: suspend (url: String, userAgent: String, rangeHeader: String) -> YtmRangeResponse,
    private val onRefresh: (suspend () -> YtmStreamUrl?)? = null,
    private val windowSizeBytes: Int = DEFAULT_WINDOW_BYTES,
    private val logger: EchoLogger? = null,
) : SeekableByteStream {

    constructor(
        initialUrl: String,
        initialUserAgent: String,
        initialContentLength: Long?,
        http: HttpClient,
        onRefresh: (suspend () -> YtmStreamUrl?)? = null,
        windowSizeBytes: Int = DEFAULT_WINDOW_BYTES,
        logger: EchoLogger? = null,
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
                // The host bridge defaults extension HTTP to 15 s connect / 20 s socket;
                // googlevideo range windows on congested mobile links need more headroom.
                // The host clamps guest timeouts to [100 ms, 120 s]; the request timeout
                // stays unbounded (the engine always opts responses into host streaming).
                timeout {
                    connectTimeoutMillis = RANGE_CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = RANGE_SOCKET_TIMEOUT_MS
                }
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
        logger = logger,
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
            val startedAtMs = nowEpochMs()
            var refreshAttempts = 0
            var networkRetries = 0
            var lastStatus = -1
            var lastError: Throwable? = null

            while (true) {
                // A null response means either a thrown transport error or an empty 206;
                // both take the same bounded-retry-then-refresh path below.
                val response: YtmRangeResponse? = try {
                    val r = fetchRange(currentUrl, currentUserAgent, rangeHeader)
                    if (r.status == 206 && r.bytes.isEmpty()) {
                        lastError = EchoError.Network(
                            statusCode = 206,
                            message = "YouTube returned an empty 206 for $rangeHeader",
                        ).asException()
                        null
                    } else {
                        r
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    lastError = t
                    null
                }

                if (response == null) {
                    // Bound the stall per window (limusic #188 lesson: cap total reconnect
                    // time, not just per-attempt retries) so a black-holed connection cannot
                    // freeze playback for minutes before the track is skipped.
                    if (networkRetries < MAX_NETWORK_RETRIES &&
                        nowEpochMs() - startedAtMs < RETRY_TIME_BUDGET_MS
                    ) {
                        networkRetries++
                        logger?.warn(
                            "YTM chunk retry $networkRetries/$MAX_NETWORK_RETRIES for $rangeHeader: " +
                                (lastError?.message ?: "unknown error"),
                        )
                        delay(RETRY_BACKOFF_BASE_MS * networkRetries)
                        continue
                    }
                    // Same-URL retries exhausted: googlevideo drops keep-alive connections
                    // mid-body and caps ~20% of anonymous sessions at ~1 MiB, so re-resolve
                    // (fresh signed URL, rotated visitorData) before declaring failure.
                    if (refreshAttempts < MAX_REFRESH_RETRIES &&
                        nowEpochMs() - startedAtMs < REFRESH_TIME_BUDGET_MS &&
                        tryRefreshStream()
                    ) {
                        refreshAttempts++
                        networkRetries = 0
                        logger?.warn(
                            "YTM chunk refresh after network failure, retrying $rangeHeader " +
                                "(refresh #$refreshAttempts)",
                        )
                        continue
                    }
                    break
                }

                when (val status = response.status) {
                    206 -> {
                        // The server's Content-Range total is authoritative; prefer it over
                        // the InnerTube contentLength metadata, which can be stale/wrong.
                        parseContentRangeTotal(response.contentRange)?.let { parsedTotal ->
                            knownContentLength = parsedTotal
                        }
                        val bytes = response.bytes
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
                    416 -> {
                        // Range start past the true content end — usually stale contentLength
                        // metadata. One refresh picks up the real length; otherwise this is EOF.
                        lastStatus = status
                        if (refreshAttempts < MAX_REFRESH_RETRIES && tryRefreshStream()) {
                            refreshAttempts++
                            continue
                        }
                        return false
                    }
                    403, 410 -> {
                        lastStatus = status
                        if (refreshAttempts < MAX_REFRESH_RETRIES && tryRefreshStream()) {
                            refreshAttempts++
                            logger?.warn(
                                "YTM chunk HTTP $status for $rangeHeader; re-resolved URL, " +
                                    "retrying (refresh #$refreshAttempts)",
                            )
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
            logger?.warn("YTM chunk giving up on $rangeHeader after $refreshAttempts refresh(es): $msg")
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
        private const val MAX_NETWORK_RETRIES: Int = 3
        private const val MAX_REFRESH_RETRIES: Int = 3
        private const val RETRY_BACKOFF_BASE_MS: Long = 200L
        private const val RETRY_TIME_BUDGET_MS: Long = 30_000L
        private const val REFRESH_TIME_BUDGET_MS: Long = 120_000L
        private const val RANGE_CONNECT_TIMEOUT_MS: Long = 20_000L
        private const val RANGE_SOCKET_TIMEOUT_MS: Long = 45_000L
    }
}
