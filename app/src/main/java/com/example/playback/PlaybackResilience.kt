package com.example.playback

import androidx.annotation.OptIn
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.HttpDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.pow

/**
 * Three-bucket playback error classification:
 * - [TRANSIENT]: retry the same URL with exponential backoff + jitter (never cooldown on first failure).
 * - [STALE_AUTH]: re-resolve a fresh signed URL for the same track ID (1-2 times) before cooling down.
 * - [PERMANENT]: apply a temporary TTL cooldown (60-300s) instead of permanently blacklisting.
 */
enum class PlaybackErrorBucket {
    TRANSIENT,
    STALE_AUTH,
    PERMANENT
}

/**
 * Carries HTTP status and optional `Retry-After` delay across repository and player boundaries.
 * Extends [IllegalStateException] so existing message checks keep working seamlessly.
 */
class StreamHttpException(
    val httpStatus: Int,
    val retryAfterMs: Long? = null,
    override val message: String = "HTTP $httpStatus"
) : IllegalStateException(message)

data class ErrorClassification(
    val bucket: PlaybackErrorBucket,
    val httpStatus: Int? = null,
    val retryAfterMs: Long? = null,
    val reason: String
)

data class SourceKey(
    val trackId: String,
    val sourceUrl: String
)

data class SourceAttemptState(
    val transientAttempts: Int = 0,
    val refreshAttempts: Int = 0,
    val cooldownUntilMs: Long = 0L,
    val healthyResetApplied: Boolean = false
)

sealed class RecoveryDecision {
    data class ContinueFromBuffer(
        val remainingBufferMs: Long,
        val reason: String
    ) : RecoveryDecision()

    data class RetrySameUrl(
        val attempt: Int,
        val delayMs: Long,
        val httpStatus: Int?,
        val reason: String
    ) : RecoveryDecision()

    data class RefreshUrl(
        val attempt: Int,
        val httpStatus: Int?,
        val reason: String
    ) : RecoveryDecision()

    data class CooldownAndSwitch(
        val cooldownUntilMs: Long,
        val ttlMs: Long,
        val httpStatus: Int?,
        val reason: String
    ) : RecoveryDecision()
}

object PlaybackTimeouts {
    const val CONNECT_TIMEOUT_SECONDS = 4L
    const val READ_TIMEOUT_SECONDS = 12L
    const val FALLBACK_CONNECT_TIMEOUT_SECONDS = 3L
    const val FALLBACK_READ_TIMEOUT_SECONDS = 10L
    const val PROBE_CONNECT_TIMEOUT_SECONDS = 3L
    const val PROBE_READ_TIMEOUT_SECONDS = 6L
    const val SOFT_STALL_CHECK_MS = 4_000L
    const val BUFFER_INDICATOR_DEBOUNCE_MS = 400L
    const val PROACTIVE_REFRESH_MARGIN_MS = 90_000L
}

object RetryPolicy {
    const val DEFAULT_BASE_BACKOFF_MS = 350L
    const val DEFAULT_MAX_BACKOFF_MS = 8_000L
    const val MAX_RETRY_AFTER_MS = 30_000L

    /**
     * Exponential backoff with 50-100% jitter. Honors [retryAfterMs] (capped at [MAX_RETRY_AFTER_MS])
     * when provided by HTTP 429/503 responses.
     */
    fun computeBackoffDelayMs(
        attempt: Int,
        baseDelayMs: Long = DEFAULT_BASE_BACKOFF_MS,
        maxDelayMs: Long = DEFAULT_MAX_BACKOFF_MS,
        retryAfterMs: Long? = null,
        randomFraction: Double = ThreadLocalRandom.current().nextDouble()
    ): Long {
        if (retryAfterMs != null && retryAfterMs > 0L) {
            return retryAfterMs.coerceAtMost(MAX_RETRY_AFTER_MS)
        }
        val safeAttempt = attempt.coerceAtLeast(1)
        val exp = (safeAttempt - 1).coerceAtMost(10)
        val raw = (baseDelayMs.toDouble() * 2.0.pow(exp)).toLong().coerceAtMost(maxDelayMs)
        val clampedRand = randomFraction.coerceIn(0.0, 1.0)
        val jitterFactor = 0.5 + (0.5 * clampedRand)
        return (raw.toDouble() * jitterFactor).toLong().coerceAtLeast(1L)
    }

    /**
     * Parses HTTP `Retry-After` header in either delta-seconds or IMF-fixdate format.
     */
    fun parseRetryAfterMs(
        headerValue: String?,
        nowMs: Long = System.currentTimeMillis()
    ): Long? {
        val raw = headerValue?.trim().orEmpty()
        if (raw.isEmpty()) return null
        raw.toLongOrNull()?.let { seconds ->
            return if (seconds <= 0L) 0L else (seconds * 1_000L).coerceAtMost(MAX_RETRY_AFTER_MS)
        }
        val formats = arrayOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy"
        )
        for (pattern in formats) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }.parse(raw)?.time
            }.getOrNull()
            if (parsed != null) {
                return (parsed - nowMs).coerceIn(0L, MAX_RETRY_AFTER_MS)
            }
        }
        return null
    }

    /**
     * Returns true when a signed stream URL with a known [expiresAtMs] is within
     * [refreshMarginMs] of expiring so callers can proactively refresh before hitting HTTP 403.
     */
    fun isUrlExpiringSoon(
        expiresAtMs: Long?,
        nowMs: Long = System.currentTimeMillis(),
        refreshMarginMs: Long = PlaybackTimeouts.PROACTIVE_REFRESH_MARGIN_MS
    ): Boolean {
        if (expiresAtMs == null || expiresAtMs <= 0L) return false
        return nowMs >= (expiresAtMs - refreshMarginMs.coerceAtLeast(0L))
    }
}

/**
 * Emits structured key-value diagnostic events for retry, url_refresh, cooldown_add, and fallback_used.
 */
class PlaybackEventLogger(
    private val sink: (tag: String, message: String) -> Unit
) {
    fun logRetry(
        trackId: String,
        url: String,
        httpStatus: Int?,
        attempt: Int,
        remainingBufferMs: Long,
        delayMs: Long,
        reason: String
    ) {
        sink(
            TAG,
            "event=retry trackId=$trackId url=${redactUrl(url)} httpStatus=${httpStatus ?: -1} " +
                "attempt=$attempt remainingBufferMs=${remainingBufferMs.coerceAtLeast(0L)} " +
                "delayMs=$delayMs reason=${sanitize(reason)}"
        )
    }

    fun logUrlRefresh(
        trackId: String,
        url: String,
        httpStatus: Int?,
        attempt: Int,
        remainingBufferMs: Long,
        reason: String
    ) {
        sink(
            TAG,
            "event=url_refresh trackId=$trackId url=${redactUrl(url)} httpStatus=${httpStatus ?: -1} " +
                "attempt=$attempt remainingBufferMs=${remainingBufferMs.coerceAtLeast(0L)} " +
                "reason=${sanitize(reason)}"
        )
    }

    fun logCooldownAdd(
        trackId: String,
        url: String,
        httpStatus: Int?,
        attempt: Int,
        remainingBufferMs: Long,
        ttlMs: Long,
        reason: String
    ) {
        sink(
            TAG,
            "event=cooldown_add trackId=$trackId url=${redactUrl(url)} httpStatus=${httpStatus ?: -1} " +
                "attempt=$attempt remainingBufferMs=${remainingBufferMs.coerceAtLeast(0L)} " +
                "ttlMs=$ttlMs reason=${sanitize(reason)}"
        )
    }

    fun logPrefetchHit(
        trackId: String,
        url: String,
        cachedBytes: Long = 0L,
        remainingBufferMs: Long = 0L,
        reason: String = "cache_hit"
    ) {
        sink(
            TAG,
            "event=prefetch_hit trackId=$trackId url=${redactUrl(url)} httpStatus=-1 " +
                "attempt=0 cachedBytes=${cachedBytes.coerceAtLeast(0L)} " +
                "remainingBufferMs=${remainingBufferMs.coerceAtLeast(0L)} " +
                "reason=${sanitize(reason)}"
        )
    }

    fun logFallbackUsed(
        trackId: String,
        source: String,
        httpStatus: Int? = null,
        attempt: Int = 0,
        remainingBufferMs: Long = 0L,
        reason: String = "primary_candidates_exhausted"
    ) {
        sink(
            TAG,
            "event=fallback_used trackId=$trackId source=${sanitize(source)} httpStatus=${httpStatus ?: -1} " +
                "attempt=$attempt remainingBufferMs=${remainingBufferMs.coerceAtLeast(0L)} " +
                "reason=${sanitize(reason)}"
        )
    }

    companion object {
        private const val TAG = "PlaybackResilience"

        fun redactUrl(rawUrl: String): String {
            if (rawUrl.isBlank()) return "none"
            val withoutQuery = rawUrl.substringBefore('?').substringBefore('#')
            return if (withoutQuery.length > 96) withoutQuery.take(96) + "..." else withoutQuery
        }

        private fun sanitize(value: String): String =
            value.replace('\n', ' ').replace('\r', ' ').replace(' ', '_').take(80)
    }
}

object PlaybackErrorClassifier {
    private val HTTP_CODE_REGEX = Regex("""\bHTTP[\s/:]*([45]\d{2})\b""", RegexOption.IGNORE_CASE)
    private val STATUS_CODE_REGEX = Regex("""\bstatus(?:\s+code)?[\s:=]+([45]\d{2})\b""", RegexOption.IGNORE_CASE)

    fun classifyHttpStatus(
        httpStatus: Int,
        retryAfterMs: Long? = null,
        message: String = ""
    ): ErrorClassification {
        return when (httpStatus) {
            429, 500, 502, 503, 504 -> ErrorClassification(
                bucket = PlaybackErrorBucket.TRANSIENT,
                httpStatus = httpStatus,
                retryAfterMs = if (httpStatus == 429 || httpStatus == 503) retryAfterMs else null,
                reason = "http_$httpStatus"
            )
            401, 403 -> ErrorClassification(
                bucket = PlaybackErrorBucket.STALE_AUTH,
                httpStatus = httpStatus,
                retryAfterMs = null,
                reason = "http_${httpStatus}_auth_or_expired"
            )
            404, 410, 451 -> ErrorClassification(
                bucket = PlaybackErrorBucket.PERMANENT,
                httpStatus = httpStatus,
                retryAfterMs = null,
                reason = "http_${httpStatus}_invalid"
            )
            400, 416 -> ErrorClassification(
                bucket = PlaybackErrorBucket.PERMANENT,
                httpStatus = httpStatus,
                retryAfterMs = null,
                reason = "http_${httpStatus}_bad_request"
            )
            else -> {
                if (httpStatus in 500..599) {
                    ErrorClassification(
                        bucket = PlaybackErrorBucket.TRANSIENT,
                        httpStatus = httpStatus,
                        retryAfterMs = retryAfterMs,
                        reason = "http_$httpStatus"
                    )
                } else {
                    classifyMessageOnly(message, fallbackStatus = httpStatus)
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    fun classifyThrowable(
        error: Throwable?,
        nowMs: Long = System.currentTimeMillis()
    ): ErrorClassification {
        if (error == null) {
            return ErrorClassification(
                bucket = PlaybackErrorBucket.TRANSIENT,
                reason = "unknown_stall"
            )
        }

        // Walk cause chain so nested OkHttp/Media3 exceptions expose status codes & Retry-After.
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 12) {
            when (cur) {
                is StreamHttpException -> {
                    return classifyHttpStatus(cur.httpStatus, cur.retryAfterMs, cur.message)
                }
                is HttpDataSource.InvalidResponseCodeException -> {
                    val header = findHeaderIgnoreCase(cur.headerFields, "Retry-After")
                    val retryAfter = RetryPolicy.parseRetryAfterMs(header, nowMs)
                    return classifyHttpStatus(cur.responseCode, retryAfter, cur.message.orEmpty())
                }
                is SocketTimeoutException -> {
                    return ErrorClassification(PlaybackErrorBucket.TRANSIENT, reason = "socket_timeout")
                }
                is SocketException, is EOFException, is ConnectException, is UnknownHostException -> {
                    return ErrorClassification(PlaybackErrorBucket.TRANSIENT, reason = cur.javaClass.simpleName)
                }
                is FileNotFoundException -> {
                    return ErrorClassification(PlaybackErrorBucket.PERMANENT, httpStatus = 404, reason = "file_not_found")
                }
                is ParserException -> {
                    val msg = cur.message.orEmpty()
                    return if (looksLikeManifestMismatch(msg)) {
                        ErrorClassification(PlaybackErrorBucket.STALE_AUTH, reason = "manifest_mismatch")
                    } else {
                        ErrorClassification(PlaybackErrorBucket.PERMANENT, reason = "container_parse_error")
                    }
                }
                is DataSourceException -> {
                    if (cur.reason == DataSourceException.POSITION_OUT_OF_RANGE) {
                        return ErrorClassification(PlaybackErrorBucket.PERMANENT, httpStatus = 416, reason = "range_out_of_range")
                    }
                }
            }
            cur = cur.cause
            depth++
        }

        // Inspect PlaybackException code if no lower-level cause matched.
        if (error is PlaybackException) {
            when (error.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_TIMEOUT -> {
                    return ErrorClassification(PlaybackErrorBucket.TRANSIENT, reason = error.errorCodeName)
                }
                PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
                PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE -> {
                    return ErrorClassification(PlaybackErrorBucket.STALE_AUTH, reason = error.errorCodeName)
                }
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> {
                    val msg = error.message.orEmpty()
                    return if (looksLikeManifestMismatch(msg)) {
                        ErrorClassification(PlaybackErrorBucket.STALE_AUTH, reason = "manifest_mismatch")
                    } else {
                        ErrorClassification(PlaybackErrorBucket.PERMANENT, reason = error.errorCodeName)
                    }
                }
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> {
                    val extracted = extractHttpCodeFromMessage(error.message.orEmpty())
                    return if (extracted != null) {
                        classifyHttpStatus(extracted, null, error.message.orEmpty())
                    } else {
                        ErrorClassification(PlaybackErrorBucket.TRANSIENT, reason = "io_unspecified")
                    }
                }
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> {
                    val extracted = extractHttpCodeFromMessage(error.message.orEmpty())
                    return if (extracted != null) {
                        classifyHttpStatus(extracted, null, error.message.orEmpty())
                    } else {
                        ErrorClassification(PlaybackErrorBucket.STALE_AUTH, reason = "bad_http_status_unknown")
                    }
                }
            }
        }

        val combinedMsg = collectMessages(error)
        val extractedCode = extractHttpCodeFromMessage(combinedMsg)
        if (extractedCode != null) {
            return classifyHttpStatus(extractedCode, null, combinedMsg)
        }
        return classifyMessageOnly(combinedMsg, fallbackStatus = null)
    }

    private fun classifyMessageOnly(message: String, fallbackStatus: Int?): ErrorClassification {
        val lower = message.lowercase(Locale.US)
        return when {
            looksLikeExpiredOrAuth(lower) -> ErrorClassification(
                bucket = PlaybackErrorBucket.STALE_AUTH,
                httpStatus = fallbackStatus,
                reason = "expired_signature_or_auth"
            )
            looksLikeManifestMismatch(lower) -> ErrorClassification(
                bucket = PlaybackErrorBucket.STALE_AUTH,
                httpStatus = fallbackStatus,
                reason = "manifest_mismatch"
            )
            looksLikePermanentBlock(lower) -> ErrorClassification(
                bucket = PlaybackErrorBucket.PERMANENT,
                httpStatus = fallbackStatus,
                reason = "blocked_or_unplayable"
            )
            looksLikeTransientMessage(lower) -> ErrorClassification(
                bucket = PlaybackErrorBucket.TRANSIENT,
                httpStatus = fallbackStatus,
                reason = "transient_network_or_stall"
            )
            else -> ErrorClassification(
                bucket = PlaybackErrorBucket.TRANSIENT,
                httpStatus = fallbackStatus,
                reason = "unclassified_transient"
            )
        }
    }

    private fun looksLikeExpiredOrAuth(lower: String): Boolean =
        lower.contains("expired") ||
            lower.contains("signature") ||
            lower.contains("forbidden") ||
            lower.contains("unauthorized") ||
            lower.contains("invalid token") ||
            lower.contains("access denied")

    private fun looksLikeManifestMismatch(lower: String): Boolean =
        lower.contains("manifest") ||
            lower.contains("playlist") ||
            lower.contains("m3u8") ||
            lower.contains("extm3u") ||
            lower.contains("mismatch") ||
            lower.contains("non-media") ||
            lower.contains("text/html")

    private fun looksLikePermanentBlock(lower: String): Boolean =
        lower.contains("geo") ||
            lower.contains("country") ||
            lower.contains("region") ||
            lower.contains("copyright") ||
            lower.contains("age") ||
            lower.contains("not available") ||
            lower.contains("unavailable") ||
            lower.contains("removed") ||
            lower.contains("deleted") ||
            lower.contains("private video") ||
            lower.contains("unplayable") ||
            lower.contains("unsupported codec") ||
            lower.contains("codec") ||
            lower.contains("blocked") ||
            lower.contains("not a bot") ||
            lower.contains("login_required") ||
            lower.contains("playability")

    private fun looksLikeTransientMessage(lower: String): Boolean =
        lower.contains("timeout") ||
            lower.contains("timed out") ||
            lower.contains("socket") ||
            lower.contains("reset") ||
            lower.contains("broken pipe") ||
            lower.contains("empty buffer") ||
            lower.contains("empty chunk") ||
            lower.contains("stall") ||
            lower.contains("eof") ||
            lower.contains("connection closed") ||
            lower.contains("unable to resolve host") ||
            lower.contains("network is unreachable")

    private fun extractHttpCodeFromMessage(message: String): Int? {
        return HTTP_CODE_REGEX.find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: STATUS_CODE_REGEX.find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun collectMessages(error: Throwable): String {
        val sb = StringBuilder()
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 6) {
            cur.message?.takeIf { it.isNotBlank() }?.let {
                if (sb.isNotEmpty()) sb.append(" | ")
                sb.append(it)
            }
            cur = cur.cause
            depth++
        }
        return sb.toString()
    }

    internal fun findHeaderIgnoreCase(
        headers: Map<String, List<String>>?,
        name: String
    ): String? {
        if (headers.isNullOrEmpty()) return null
        headers[name]?.firstOrNull()?.let { return it }
        for ((k, v) in headers) {
            if (k.equals(name, ignoreCase = true)) {
                return v.firstOrNull()
            }
        }
        return null
    }
}

/**
 * Per-(trackId, sourceUrl) retry, refresh, and temporary TTL cooldown state machine.
 * Never blacklists globally or permanently for the entire session.
 */
class PlaybackSourceStateMachine(
    private val maxTransientRetries: Int = 3,
    private val maxAuthRefreshes: Int = 2,
    private val healthyPlaybackThresholdMs: Long = 4_000L,
    private val defaultCooldownTtlMs: Long = 120_000L,
    private val minCooldownTtlMs: Long = 60_000L,
    private val maxCooldownTtlMs: Long = 300_000L,
    private val minPlayableBufferToContinueMs: Long = 1_500L,
    private val baseBackoffMs: Long = RetryPolicy.DEFAULT_BASE_BACKOFF_MS,
    private val maxBackoffMs: Long = RetryPolicy.DEFAULT_MAX_BACKOFF_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val randomProvider: () -> Double = { ThreadLocalRandom.current().nextDouble() }
) {
    private val states = ConcurrentHashMap<SourceKey, SourceAttemptState>()

    fun decideAction(
        trackId: String,
        sourceUrl: String,
        classification: ErrorClassification,
        remainingBufferMs: Long = 0L,
        eventLogger: PlaybackEventLogger? = null
    ): RecoveryDecision {
        val key = SourceKey(trackId, sourceUrl)
        val now = clockMs()
        val safeBuffer = remainingBufferMs.coerceAtLeast(0L)

        // Keep playing from existing buffer during brief transient fetch stalls.
        if (classification.bucket == PlaybackErrorBucket.TRANSIENT &&
            safeBuffer >= minPlayableBufferToContinueMs
        ) {
            return RecoveryDecision.ContinueFromBuffer(
                remainingBufferMs = safeBuffer,
                reason = classification.reason
            )
        }

        val current = pruneIfExpired(key, now)

        return when (classification.bucket) {
            PlaybackErrorBucket.TRANSIENT -> {
                if (current.transientAttempts < maxTransientRetries) {
                    val nextAttempt = current.transientAttempts + 1
                    val delayMs = RetryPolicy.computeBackoffDelayMs(
                        attempt = nextAttempt,
                        baseDelayMs = baseBackoffMs,
                        maxDelayMs = maxBackoffMs,
                        retryAfterMs = classification.retryAfterMs,
                        randomFraction = randomProvider()
                    )
                    states[key] = current.copy(
                        transientAttempts = nextAttempt,
                        healthyResetApplied = false
                    )
                    eventLogger?.logRetry(
                        trackId = trackId,
                        url = sourceUrl,
                        httpStatus = classification.httpStatus,
                        attempt = nextAttempt,
                        remainingBufferMs = safeBuffer,
                        delayMs = delayMs,
                        reason = classification.reason
                    )
                    RecoveryDecision.RetrySameUrl(
                        attempt = nextAttempt,
                        delayMs = delayMs,
                        httpStatus = classification.httpStatus,
                        reason = classification.reason
                    )
                } else {
                    putOnCooldown(
                        key = key,
                        current = current,
                        now = now,
                        httpStatus = classification.httpStatus,
                        retryAfterMs = classification.retryAfterMs,
                        remainingBufferMs = safeBuffer,
                        attempt = current.transientAttempts,
                        reason = "${classification.reason}_retries_exhausted",
                        eventLogger = eventLogger
                    )
                }
            }

            PlaybackErrorBucket.STALE_AUTH -> {
                if (current.refreshAttempts < maxAuthRefreshes) {
                    val nextRefresh = current.refreshAttempts + 1
                    states[key] = current.copy(
                        refreshAttempts = nextRefresh,
                        healthyResetApplied = false
                    )
                    eventLogger?.logUrlRefresh(
                        trackId = trackId,
                        url = sourceUrl,
                        httpStatus = classification.httpStatus,
                        attempt = nextRefresh,
                        remainingBufferMs = safeBuffer,
                        reason = classification.reason
                    )
                    RecoveryDecision.RefreshUrl(
                        attempt = nextRefresh,
                        httpStatus = classification.httpStatus,
                        reason = classification.reason
                    )
                } else {
                    putOnCooldown(
                        key = key,
                        current = current,
                        now = now,
                        httpStatus = classification.httpStatus,
                        retryAfterMs = null,
                        remainingBufferMs = safeBuffer,
                        attempt = current.refreshAttempts,
                        reason = "${classification.reason}_refresh_exhausted",
                        eventLogger = eventLogger
                    )
                }
            }

            PlaybackErrorBucket.PERMANENT -> {
                putOnCooldown(
                    key = key,
                    current = current,
                    now = now,
                    httpStatus = classification.httpStatus,
                    retryAfterMs = null,
                    remainingBufferMs = safeBuffer,
                    attempt = current.transientAttempts + current.refreshAttempts + 1,
                    reason = classification.reason,
                    eventLogger = eventLogger
                )
            }
        }
    }

    /**
     * Resets retry/refresh counters as soon as bytes are read or playback advances past [healthyPlaybackThresholdMs].
     */
    fun onBytesReadOrProgress(
        trackId: String,
        sourceUrl: String,
        playbackProgressMs: Long = 0L,
        bytesRead: Long = 0L
    ): Boolean {
        if (bytesRead <= 0L && playbackProgressMs < healthyPlaybackThresholdMs) {
            return false
        }
        val key = SourceKey(trackId, sourceUrl)
        val existing = states[key] ?: return false
        if (existing.transientAttempts == 0 && existing.refreshAttempts == 0 && existing.cooldownUntilMs <= clockMs()) {
            states.remove(key)
            return false
        }
        states.remove(key)
        return true
    }

    fun markCooldownExplicit(
        trackId: String,
        sourceUrl: String,
        ttlMs: Long = defaultCooldownTtlMs,
        httpStatus: Int? = null,
        remainingBufferMs: Long = 0L,
        reason: String = "explicit_cooldown",
        eventLogger: PlaybackEventLogger? = null
    ): Long {
        val now = clockMs()
        val safeTtl = ttlMs.coerceIn(minCooldownTtlMs, maxCooldownTtlMs)
        val until = now + safeTtl
        val key = SourceKey(trackId, sourceUrl)
        val prev = states[key] ?: SourceAttemptState()
        states[key] = prev.copy(cooldownUntilMs = until)
        eventLogger?.logCooldownAdd(
            trackId = trackId,
            url = sourceUrl,
            httpStatus = httpStatus,
            attempt = prev.transientAttempts + prev.refreshAttempts,
            remainingBufferMs = remainingBufferMs,
            ttlMs = safeTtl,
            reason = reason
        )
        return until
    }

    fun isInCooldown(trackId: String, sourceUrl: String): Boolean {
        val key = SourceKey(trackId, sourceUrl)
        val state = states[key] ?: return false
        val now = clockMs()
        if (state.cooldownUntilMs <= now) {
            if (state.cooldownUntilMs > 0L) {
                states[key] = state.copy(cooldownUntilMs = 0L)
            }
            return false
        }
        return true
    }

    fun getActiveCooldownUrls(trackId: String): Set<String> {
        val now = clockMs()
        val active = HashSet<String>()
        for ((key, state) in states) {
            if (key.trackId != trackId) continue
            if (state.cooldownUntilMs > now) {
                active.add(key.sourceUrl)
            } else if (state.cooldownUntilMs > 0L) {
                states[key] = state.copy(cooldownUntilMs = 0L)
            }
        }
        return active
    }

    fun hasExhaustedRetries(trackId: String, sourceUrl: String): Boolean {
        val state = pruneIfExpired(SourceKey(trackId, sourceUrl), clockMs())
        return state.transientAttempts >= maxTransientRetries || state.refreshAttempts >= maxAuthRefreshes
    }

    fun stateFor(trackId: String, sourceUrl: String): SourceAttemptState {
        return pruneIfExpired(SourceKey(trackId, sourceUrl), clockMs())
    }

    /**
     * Fallback catalog search is gated until ALL primary candidates for [trackId] are either
     * on active TTL cooldown or have exhausted retries/refreshes.
     */
    fun shouldTriggerFallbackCatalogSearch(
        trackId: String,
        primaryCandidateUrls: Collection<String>
    ): Boolean {
        if (primaryCandidateUrls.isEmpty()) return true
        return primaryCandidateUrls.all { url ->
            isInCooldown(trackId, url) || hasExhaustedRetries(trackId, url)
        }
    }

    fun clearForTrack(trackId: String) {
        states.keys.removeIf { it.trackId == trackId }
    }

    fun clearAll() {
        states.clear()
    }

    private fun pruneIfExpired(key: SourceKey, now: Long): SourceAttemptState {
        val existing = states[key] ?: return SourceAttemptState()
        if (existing.cooldownUntilMs in 1L..now) {
            val reset = SourceAttemptState()
            states[key] = reset
            return reset
        }
        return existing
    }

    private fun putOnCooldown(
        key: SourceKey,
        current: SourceAttemptState,
        now: Long,
        httpStatus: Int?,
        retryAfterMs: Long?,
        remainingBufferMs: Long,
        attempt: Int,
        reason: String,
        eventLogger: PlaybackEventLogger?
    ): RecoveryDecision.CooldownAndSwitch {
        val baseTtl = retryAfterMs?.takeIf { it > 0L } ?: defaultCooldownTtlMs
        val ttlMs = baseTtl.coerceIn(minCooldownTtlMs, maxCooldownTtlMs)
        val until = now + ttlMs
        states[key] = current.copy(cooldownUntilMs = until)
        eventLogger?.logCooldownAdd(
            trackId = key.trackId,
            url = key.sourceUrl,
            httpStatus = httpStatus,
            attempt = attempt,
            remainingBufferMs = remainingBufferMs,
            ttlMs = ttlMs,
            reason = reason
        )
        return RecoveryDecision.CooldownAndSwitch(
            cooldownUntilMs = until,
            ttlMs = ttlMs,
            httpStatus = httpStatus,
            reason = reason
        )
    }
}

/**
 * Simple thread-safe TTL cooldown map replacing unbounded session-long blacklist sets.
 */
class TtlCooldownMap(
    private val defaultTtlMs: Long = 120_000L,
    private val minTtlMs: Long = 60_000L,
    private val maxTtlMs: Long = 300_000L,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val entries = ConcurrentHashMap<String, Long>()

    fun put(key: String, ttlMs: Long = defaultTtlMs): Long {
        val safeTtl = ttlMs.coerceIn(minTtlMs, maxTtlMs)
        val until = clockMs() + safeTtl
        entries[key] = until
        return until
    }

    fun isActive(key: String): Boolean {
        val until = entries[key] ?: return false
        return if (until > clockMs()) {
            true
        } else {
            entries.remove(key, until)
            false
        }
    }

    fun activeKeys(): Set<String> {
        val now = clockMs()
        val active = HashSet<String>()
        for ((k, until) in entries) {
            if (until > now) {
                active.add(k)
            } else {
                entries.remove(k, until)
            }
        }
        return active
    }

    fun remove(key: String) {
        entries.remove(key)
    }

    fun clear() {
        entries.clear()
    }
}

/**
 * Executes an OkHttp [Request] inside a cancellable coroutine so skipping a track
 * immediately cancels the underlying network call.
 */
suspend fun OkHttpClient.executeCancellable(request: Request): Response {
    val call = newCall(request)
    return suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            runCatching { call.cancel() }
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isCancelled) return
                cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isCancelled) {
                    runCatching { response.close() }
                    return
                }
                cont.resume(response) { _, res, _ ->
                    runCatching { res.close() }
                }
            }
        })
    }
}

/**
 * Like [runCatching], but always rethrows [CancellationException] so track skips cancel cleanly
 * without routing cancellation into failure handlers or cooldown tracking.
 */
inline fun <T> runCatchingCancellable(block: () -> T): Result<T> {
    return try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }
}

/**
 * Debounces UI buffering indicators so brief network blips under [debounceMs] do not flash spinners.
 */
class BufferingIndicatorDebouncer(
    private val debounceMs: Long = PlaybackTimeouts.BUFFER_INDICATOR_DEBOUNCE_MS
) {
    private var bufferingSinceMs: Long? = null

    fun onBufferingState(isBuffering: Boolean, nowMs: Long): Boolean {
        if (!isBuffering) {
            bufferingSinceMs = null
            return false
        }
        val started = bufferingSinceMs ?: nowMs.also { bufferingSinceMs = it }
        return (nowMs - started) >= debounceMs
    }

    fun reset() {
        bufferingSinceMs = null
    }
}
