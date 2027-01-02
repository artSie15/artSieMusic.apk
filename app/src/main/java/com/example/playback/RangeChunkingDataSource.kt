package com.example.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.example.data.remote.InnerTubeClient
import com.example.data.remote.StreamRequestHeadersRegistry
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/**
 * Wraps an HTTP [DataSource] and transparently splits open-ended progressive
 * `googlevideo.com/videoplayback` reads into bounded HTTP Range requests.
 * This keeps each request inside unthrottled CDN burst windows and lets
 * transient mid-stream drops retry just the remaining bytes of the active
 * chunk without resetting ExoPlayer.
 */
@OptIn(UnstableApi::class)
class RangeChunkingDataSource(
    private val upstream: DataSource,
    private val initialChunkBytes: Long = DEFAULT_INITIAL_CHUNK_BYTES,
    private val chunkBytes: Long = DEFAULT_CHUNK_BYTES,
    private val maxChunkRetries: Int = DEFAULT_MAX_CHUNK_RETRIES,
    private val onEvent: ((String) -> Unit)? = null
) : DataSource {

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val initialChunkBytes: Long = DEFAULT_INITIAL_CHUNK_BYTES,
        private val chunkBytes: Long = DEFAULT_CHUNK_BYTES,
        private val maxChunkRetries: Int = DEFAULT_MAX_CHUNK_RETRIES,
        private val onEvent: ((String) -> Unit)? = null
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = RangeChunkingDataSource(
            upstream = upstreamFactory.createDataSource(),
            initialChunkBytes = initialChunkBytes,
            chunkBytes = chunkBytes,
            maxChunkRetries = maxChunkRetries,
            onEvent = onEvent
        )
    }

    private var originalSpec: DataSpec? = null
    private var chunkingActive = false
    private var chunkOpen = false
    private var initialPosition = 0L
    private var currentPosition = 0L
    private var remainingRequested = C.LENGTH_UNSET.toLong()
    private var knownTotalLength = C.LENGTH_UNSET.toLong()
    private var chunkIndex = 0
    private var lastChunkRequestedLen = C.LENGTH_UNSET.toLong()
    private var bytesReadInChunk = 0L
    private var retriesForPosition = 0
    private var consecutiveShortUnknownChunks = 0
    private var cachedResponseHeaders: Map<String, List<String>> = emptyMap()

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        closeUpstreamQuietly()
        originalSpec = dataSpec
        initialPosition = dataSpec.position
        currentPosition = dataSpec.position
        remainingRequested = dataSpec.length
        knownTotalLength = parseClenFromUri(dataSpec.uri)
        chunkIndex = 0
        lastChunkRequestedLen = C.LENGTH_UNSET.toLong()
        bytesReadInChunk = 0L
        retriesForPosition = 0
        consecutiveShortUnknownChunks = 0
        cachedResponseHeaders = emptyMap()

        val shouldChunk = shouldChunkUri(dataSpec.uri) &&
            dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET &&
            (dataSpec.length == C.LENGTH_UNSET.toLong() || dataSpec.length > initialChunkBytes)

        if (!shouldChunk) {
            chunkingActive = false
            val len = upstream.open(dataSpec)
            chunkOpen = true
            return len
        }

        chunkingActive = true
        val openedChunkLen = openChunkWithRetry()
        if (!chunkingActive) {
            return openedChunkLen
        }
        return when {
            remainingRequested != C.LENGTH_UNSET.toLong() && knownTotalLength != C.LENGTH_UNSET.toLong() ->
                minOf(remainingRequested, (knownTotalLength - dataSpec.position).coerceAtLeast(0L))
            remainingRequested != C.LENGTH_UNSET.toLong() -> remainingRequested
            knownTotalLength != C.LENGTH_UNSET.toLong() -> (knownTotalLength - dataSpec.position).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!chunkingActive) {
            return upstream.read(buffer, offset, length)
        }

        while (true) {
            if (chunkOpen) {
                val readCount = try {
                    upstream.read(buffer, offset, length)
                } catch (e: IOException) {
                    if (isRetryableError(e) && retriesForPosition < maxChunkRetries) {
                        retriesForPosition++
                        onEvent?.invoke("Chunk $chunkIndex read retry $retriesForPosition/$maxChunkRetries at byte $currentPosition: ${e.message}")
                        closeUpstreamQuietly()
                        sleepBeforeRetry(retriesForPosition, e)
                        continue
                    }
                    onEvent?.invoke("Chunk $chunkIndex read error at byte $currentPosition/$knownTotalLength: ${e.javaClass.simpleName}: ${e.message}")
                    throw e
                }

                if (readCount != C.RESULT_END_OF_INPUT) {
                    if (readCount > 0) {
                        currentPosition += readCount
                        bytesReadInChunk += readCount
                        if (remainingRequested != C.LENGTH_UNSET.toLong()) {
                            remainingRequested = (remainingRequested - readCount).coerceAtLeast(0L)
                        }
                        retriesForPosition = 0
                    }
                    return readCount
                }

                closeUpstreamQuietly()
                if (remainingRequested == 0L) return C.RESULT_END_OF_INPUT
                if (knownTotalLength != C.LENGTH_UNSET.toLong() && currentPosition >= knownTotalLength) {
                    return C.RESULT_END_OF_INPUT
                }
                val hasMoreKnownBytes =
                    knownTotalLength != C.LENGTH_UNSET.toLong() && currentPosition < knownTotalLength
                if (bytesReadInChunk == 0L) {
                    if (retriesForPosition < maxChunkRetries && !Thread.currentThread().isInterrupted) {
                        retriesForPosition++
                        onEvent?.invoke("Chunk $chunkIndex empty at byte $currentPosition, retry $retriesForPosition/$maxChunkRetries")
                        sleepBeforeRetry(retriesForPosition, IOException("Empty chunk at $currentPosition"))
                        continue
                    }
                    if (hasMoreKnownBytes) {
                        onEvent?.invoke("Premature end of stream at byte $currentPosition of $knownTotalLength (chunk $chunkIndex)")
                        throw IOException("Premature end of stream at $currentPosition of $knownTotalLength")
                    }
                    onEvent?.invoke("Stream ended after empty chunk $chunkIndex at byte $currentPosition (unknown total length)")
                    return C.RESULT_END_OF_INPUT
                }
                if (hasMoreKnownBytes) {
                    // Server closed or truncated this range before the known end of the media.
                    // Continue reading from currentPosition instead of silently terminating audio.
                    if (lastChunkRequestedLen != C.LENGTH_UNSET.toLong() && bytesReadInChunk < lastChunkRequestedLen) {
                        onEvent?.invoke("Chunk $chunkIndex short read ($bytesReadInChunk/$lastChunkRequestedLen bytes) at $currentPosition/$knownTotalLength; continuing")
                    }
                    consecutiveShortUnknownChunks = 0
                    chunkIndex++
                    continue
                }
                if (lastChunkRequestedLen != C.LENGTH_UNSET.toLong() &&
                    bytesReadInChunk < lastChunkRequestedLen
                ) {
                    if (consecutiveShortUnknownChunks < maxChunkRetries && !Thread.currentThread().isInterrupted) {
                        consecutiveShortUnknownChunks++
                        onEvent?.invoke("Chunk $chunkIndex short read ($bytesReadInChunk/$lastChunkRequestedLen) with unknown length; probing next at byte $currentPosition")
                        chunkIndex++
                        continue
                    }
                    onEvent?.invoke("Chunk $chunkIndex truncated at byte $currentPosition after $consecutiveShortUnknownChunks retries (unknown total length)")
                    return C.RESULT_END_OF_INPUT
                }
                consecutiveShortUnknownChunks = 0
                chunkIndex++
            }

            if (remainingRequested == 0L) return C.RESULT_END_OF_INPUT
            if (knownTotalLength != C.LENGTH_UNSET.toLong() && currentPosition >= knownTotalLength) {
                return C.RESULT_END_OF_INPUT
            }

            val nextLen = try {
                openChunkWithRetry()
            } catch (e: DataSourceException) {
                if (chunkIndex > 0 && e.reason == DataSourceException.POSITION_OUT_OF_RANGE) {
                    return C.RESULT_END_OF_INPUT
                }
                throw e
            }
            if (nextLen == 0L) return C.RESULT_END_OF_INPUT
        }
    }

    @Throws(IOException::class)
    private fun openChunkWithRetry(): Long {
        while (true) {
            try {
                return openNextChunk()
            } catch (e: IOException) {
                closeUpstreamQuietly()
                val hasProgress = chunkIndex > 0 || currentPosition > initialPosition
                if (hasProgress && isRetryableError(e) && retriesForPosition < maxChunkRetries) {
                    retriesForPosition++
                    onEvent?.invoke("Chunk $chunkIndex open retry $retriesForPosition/$maxChunkRetries at byte $currentPosition: ${e.message}")
                    sleepBeforeRetry(retriesForPosition, e)
                    continue
                }
                onEvent?.invoke("Chunk $chunkIndex open error at byte $currentPosition/$knownTotalLength: ${e.javaClass.simpleName}: ${e.message}")
                throw e
            }
        }
    }

    @Throws(IOException::class)
    private fun openNextChunk(): Long {
        val spec = originalSpec ?: throw IOException("DataSource is closed")
        var reqLen = if (chunkIndex == 0 && currentPosition == initialPosition) initialChunkBytes else chunkBytes
        if (remainingRequested != C.LENGTH_UNSET.toLong()) {
            reqLen = minOf(reqLen, remainingRequested)
        }
        if (knownTotalLength != C.LENGTH_UNSET.toLong()) {
            val available = (knownTotalLength - currentPosition).coerceAtLeast(0L)
            if (available == 0L) return 0L
            reqLen = minOf(reqLen, available)
        }

        val chunkSpec = spec.buildUpon()
            .setPosition(currentPosition)
            .setLength(reqLen)
            .build()

        val returned = upstream.open(chunkSpec)
        chunkOpen = true
        lastChunkRequestedLen = reqLen
        bytesReadInChunk = 0L

        val headers = upstream.responseHeaders
        val contentRange = findHeaderIgnoreCase(headers, "Content-Range")
        val docSize = parseDocumentSizeFromContentRange(contentRange)
        if (docSize != C.LENGTH_UNSET.toLong()) {
            knownTotalLength = docSize
        }

        if (chunkIndex == 0 && currentPosition == initialPosition) {
            val contentLengthHeader = findHeaderIgnoreCase(headers, "Content-Length")?.trim()?.toLongOrNull()
            if (contentRange == null && !isQueryRangeRequest(spec.uri)) {
                // Server returned 200 OK instead of 206 Partial Content; reopen without length cap so audio isn't truncated.
                if (contentLengthHeader != null && contentLengthHeader > reqLen) {
                    onEvent?.invoke("Server ignored Range (200 OK full length=$contentLengthHeader); disabling chunking at byte $currentPosition")
                    chunkingActive = false
                    cachedResponseHeaders = headers
                    return returned
                }
                closeUpstreamQuietly()
                chunkingActive = false
                val fullLen = upstream.open(spec)
                chunkOpen = true
                cachedResponseHeaders = upstream.responseHeaders
                return fullLen
            }
            if (contentRange == null && contentLengthHeader != null && contentLengthHeader > reqLen) {
                onEvent?.invoke("Query-range returned full response (length=$contentLengthHeader > $reqLen); disabling chunking")
                chunkingActive = false
                cachedResponseHeaders = headers
                return returned
            }
            cachedResponseHeaders = headers
        }

        return returned
    }

    @Throws(IOException::class)
    private fun sleepBeforeRetry(attempt: Int, cause: IOException) {
        val classification = PlaybackErrorClassifier.classifyThrowable(cause)
        val delayMs = RetryPolicy.computeBackoffDelayMs(
            attempt = attempt,
            baseDelayMs = 250L,
            maxDelayMs = 3_000L,
            retryAfterMs = classification.retryAfterMs
        )
        try {
            Thread.sleep(delayMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw cause
        }
    }

    private fun closeUpstreamQuietly() {
        if (chunkOpen) {
            chunkOpen = false
            runCatching { upstream.close() }
        }
    }

    override fun getUri(): Uri? = upstream.uri ?: originalSpec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        cachedResponseHeaders.ifEmpty { upstream.responseHeaders }

    @Throws(IOException::class)
    override fun close() {
        try {
            if (chunkOpen) {
                chunkOpen = false
                upstream.close()
            }
        } finally {
            originalSpec = null
            chunkingActive = false
            cachedResponseHeaders = emptyMap()
        }
    }

    companion object {
        // Use 1 MB initial / 2 MB subsequent chunks so playback doesn't hit a chunk boundary right at ~25-30s.
        const val DEFAULT_INITIAL_CHUNK_BYTES = 1024L * 1024L
        const val DEFAULT_CHUNK_BYTES = 2L * 1024L * 1024L
        const val DEFAULT_MAX_CHUNK_RETRIES = 4

        internal fun isQueryRangeRequest(uri: Uri): Boolean {
            if (uri.getQueryParameter("range") != null) return true
            return StreamRequestHeadersRegistry.lookup(uri.toString())?.preferQueryRange == true
        }

        internal fun shouldChunkUri(uri: Uri): Boolean {
            val scheme = uri.scheme?.lowercase() ?: return false
            if (scheme != "http" && scheme != "https") return false
            val host = uri.host?.lowercase() ?: return false
            val path = uri.path?.lowercase().orEmpty()
            if (!host.contains("googlevideo.com") || !path.contains("/videoplayback")) return false
            return !InnerTubeClient.isHlsStreamUrl(uri.toString())
        }

        internal fun parseClenFromUri(uri: Uri): Long {
            val queryClen = uri.getQueryParameter("clen")?.toLongOrNull()
            if (queryClen != null && queryClen > 0L) return queryClen
            val pathClen = Regex("""/clen/(\d+)""").find(uri.path.orEmpty())
                ?.groupValues?.getOrNull(1)?.toLongOrNull()
            return if (pathClen != null && pathClen > 0L) pathClen else C.LENGTH_UNSET.toLong()
        }

        internal fun parseDocumentSizeFromContentRange(header: String?): Long {
            if (header.isNullOrBlank()) return C.LENGTH_UNSET.toLong()
            val slashIdx = header.lastIndexOf('/')
            if (slashIdx < 0 || slashIdx >= header.lastIndex) return C.LENGTH_UNSET.toLong()
            val total = header.substring(slashIdx + 1).trim().toLongOrNull()
            return if (total != null && total > 0L) total else C.LENGTH_UNSET.toLong()
        }

        private fun findHeaderIgnoreCase(headers: Map<String, List<String>>, name: String): String? {
            headers[name]?.firstOrNull()?.let { return it }
            for ((k, v) in headers) {
                if (k.equals(name, ignoreCase = true)) {
                    return v.firstOrNull()
                }
            }
            return null
        }

        internal fun isRetryableError(e: IOException): Boolean {
            if (Thread.currentThread().isInterrupted) return false
            if (e is InterruptedIOException && e !is SocketTimeoutException) return false
            return PlaybackErrorClassifier.classifyThrowable(e).bucket == PlaybackErrorBucket.TRANSIENT
        }
    }
}

/**
 * Upstream wrapper used during stream probing/seeding to reject HTML error/captcha
 * responses before they can be written into the Media3 [SimpleCache].
 */
@OptIn(UnstableApi::class)
internal class NonHtmlGuardDataSource(
    private val upstream: DataSource
) : DataSource {
    class Factory(private val upstreamFactory: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = NonHtmlGuardDataSource(upstreamFactory.createDataSource())
    }

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        val len = upstream.open(dataSpec)
        val contentType = upstream.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value?.firstOrNull().orEmpty().lowercase()
        val urlStr = dataSpec.uri.toString().lowercase()
        val isPlaylist = InnerTubeClient.isHlsStreamUrl(urlStr) || urlStr.contains(".mpd")
        if (contentType.startsWith("text/html") ||
            contentType.startsWith("application/json") ||
            (contentType.startsWith("text/plain") && !isPlaylist)
        ) {
            runCatching { upstream.close() }
            throw IOException("Rejected unexpected non-media stream response ($contentType)")
        }
        return len
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = upstream.read(buffer, offset, length)

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    @Throws(IOException::class)
    override fun close() = upstream.close()
}
