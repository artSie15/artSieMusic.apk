package com.example

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.example.data.remote.FallbackInstanceHealthTracker
import com.example.playback.BufferingIndicatorDebouncer
import com.example.playback.PlaybackErrorBucket
import com.example.playback.PlaybackErrorClassifier
import com.example.playback.PlaybackEventLogger
import com.example.playback.PlaybackSourceStateMachine
import com.example.playback.RangeChunkingDataSource
import com.example.playback.RecoveryDecision
import com.example.playback.RetryPolicy
import com.example.playback.StreamHttpException
import com.example.playback.TtlCooldownMap
import com.example.playback.executeCancellable
import com.example.playback.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlaybackResilienceTest {

    @Test
    fun transientErrorsClassifyAndRetrySameUrlWithJitterWithoutImmediateCooldown() {
        val now = AtomicLong(1_000_000L)
        val logs = mutableListOf<String>()
        val eventLogger = PlaybackEventLogger { _, msg -> logs.add(msg) }
        val sm = PlaybackSourceStateMachine(
            maxTransientRetries = 3,
            baseBackoffMs = 400L,
            maxBackoffMs = 8_000L,
            clockMs = { now.get() },
            randomProvider = { 0.5 } // jitterFactor = 0.75
        )

        val transientCodes = listOf(429, 500, 502, 503, 504)
        for (code in transientCodes) {
            assertEquals(
                "HTTP $code should be TRANSIENT",
                PlaybackErrorBucket.TRANSIENT,
                PlaybackErrorClassifier.classifyHttpStatus(code).bucket
            )
        }
        assertEquals(PlaybackErrorBucket.TRANSIENT, PlaybackErrorClassifier.classifyThrowable(SocketTimeoutException("timeout")).bucket)
        assertEquals(PlaybackErrorBucket.TRANSIENT, PlaybackErrorClassifier.classifyThrowable(SocketException("Connection reset")).bucket)
        assertEquals(PlaybackErrorBucket.TRANSIENT, PlaybackErrorClassifier.classifyThrowable(IOException("Empty buffer stall")).bucket)

        val url = "https://cdn.example.com/audio.opus?sig=secret123"
        val first = sm.decideAction(
            trackId = "t1",
            sourceUrl = url,
            classification = PlaybackErrorClassifier.classifyHttpStatus(503),
            remainingBufferMs = 0L,
            eventLogger = eventLogger
        )
        assertTrue(first is RecoveryDecision.RetrySameUrl)
        first as RecoveryDecision.RetrySameUrl
        assertEquals(1, first.attempt)
        assertEquals(300L, first.delayMs) // 400 * 0.75
        assertFalse("First transient failure must not add cooldown", sm.isInCooldown("t1", url))

        val second = sm.decideAction(
            trackId = "t1",
            sourceUrl = url,
            classification = PlaybackErrorClassifier.classifyHttpStatus(502),
            remainingBufferMs = 0L,
            eventLogger = eventLogger
        )
        assertTrue(second is RecoveryDecision.RetrySameUrl)
        second as RecoveryDecision.RetrySameUrl
        assertEquals(2, second.attempt)
        assertEquals(600L, second.delayMs) // 800 * 0.75

        val third = sm.decideAction(
            trackId = "t1",
            sourceUrl = url,
            classification = PlaybackErrorClassifier.classifyHttpStatus(500),
            remainingBufferMs = 0L,
            eventLogger = eventLogger
        )
        assertTrue(third is RecoveryDecision.RetrySameUrl)
        assertEquals(3, (third as RecoveryDecision.RetrySameUrl).attempt)
        assertFalse(sm.isInCooldown("t1", url))

        val exhausted = sm.decideAction(
            trackId = "t1",
            sourceUrl = url,
            classification = PlaybackErrorClassifier.classifyHttpStatus(504),
            remainingBufferMs = 0L,
            eventLogger = eventLogger
        )
        assertTrue(exhausted is RecoveryDecision.CooldownAndSwitch)
        assertTrue(sm.isInCooldown("t1", url))
        assertTrue(logs.any { it.contains("event=retry") && it.contains("httpStatus=503") && it.contains("attempt=1") && it.contains("remainingBufferMs=0") })
        assertTrue(logs.any { it.contains("event=cooldown_add") && it.contains("httpStatus=504") })
        assertTrue("Logs must redact signed query parameters", logs.none { it.contains("secret123") })
    }

    @Test
    fun backoffJitterStaysWithinFiftyToOneHundredPercentAndHonorsRetryAfterCap() {
        val min = RetryPolicy.computeBackoffDelayMs(attempt = 2, baseDelayMs = 400L, maxDelayMs = 8_000L, randomFraction = 0.0)
        val max = RetryPolicy.computeBackoffDelayMs(attempt = 2, baseDelayMs = 400L, maxDelayMs = 8_000L, randomFraction = 1.0)
        assertEquals(400L, min) // 800 * 0.5
        assertEquals(800L, max) // 800 * 1.0

        assertEquals(7_000L, RetryPolicy.parseRetryAfterMs("7", nowMs = 10_000L))
        assertEquals(RetryPolicy.MAX_RETRY_AFTER_MS, RetryPolicy.parseRetryAfterMs("120", nowMs = 10_000L))

        val nowMs = 1_700_000_000_000L
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
        val headerDate = fmt.format(Date(nowMs + 5_000L))
        assertEquals(5_000L, RetryPolicy.parseRetryAfterMs(headerDate, nowMs = nowMs))

        val honored = RetryPolicy.computeBackoffDelayMs(attempt = 1, retryAfterMs = 12_000L, randomFraction = 0.0)
        assertEquals(12_000L, honored)
        val capped = RetryPolicy.computeBackoffDelayMs(attempt = 1, retryAfterMs = 90_000L, randomFraction = 0.0)
        assertEquals(RetryPolicy.MAX_RETRY_AFTER_MS, capped)
    }

    @Test
    fun continuesPlayingFromBufferDuringBriefTransientStallAndResetsAfterProgress() {
        val sm = PlaybackSourceStateMachine(
            maxTransientRetries = 3,
            minPlayableBufferToContinueMs = 1_500L,
            healthyPlaybackThresholdMs = 4_000L
        )
        val url = "https://cdn.example.com/track.m4a"

        val duringBuffer = sm.decideAction(
            trackId = "t1",
            sourceUrl = url,
            classification = PlaybackErrorClassifier.classifyThrowable(SocketTimeoutException("slow")),
            remainingBufferMs = 3_200L
        )
        assertTrue(duringBuffer is RecoveryDecision.ContinueFromBuffer)
        assertEquals(0, sm.stateFor("t1", url).transientAttempts)

        // Drain buffer -> retry increments
        val retry = sm.decideAction(
            trackId = "t1",
            sourceUrl = url,
            classification = PlaybackErrorClassifier.classifyThrowable(SocketTimeoutException("slow")),
            remainingBufferMs = 400L
        )
        assertTrue(retry is RecoveryDecision.RetrySameUrl)
        assertEquals(1, sm.stateFor("t1", url).transientAttempts)

        // Below healthy threshold with 0 bytes read -> does not reset
        assertFalse(sm.onBytesReadOrProgress("t1", url, playbackProgressMs = 2_000L, bytesRead = 0L))
        assertEquals(1, sm.stateFor("t1", url).transientAttempts)

        // Bytes read -> resets immediately
        assertTrue(sm.onBytesReadOrProgress("t1", url, playbackProgressMs = 0L, bytesRead = 1024L))
        assertEquals(0, sm.stateFor("t1", url).transientAttempts)

        // Another failure then >= 4s healthy playback -> resets
        sm.decideAction("t1", url, PlaybackErrorClassifier.classifyHttpStatus(500), remainingBufferMs = 0L)
        assertEquals(1, sm.stateFor("t1", url).transientAttempts)
        assertTrue(sm.onBytesReadOrProgress("t1", url, playbackProgressMs = 4_500L, bytesRead = 0L))
        assertEquals(0, sm.stateFor("t1", url).transientAttempts)
    }

    @Test
    fun staleAuth403RefreshesUrlBeforeCoolingDownAndLogsRefreshEvents() {
        val now = AtomicLong(2_000_000L)
        val logs = mutableListOf<String>()
        val eventLogger = PlaybackEventLogger { _, msg -> logs.add(msg) }
        val sm = PlaybackSourceStateMachine(
            maxAuthRefreshes = 2,
            defaultCooldownTtlMs = 120_000L,
            clockMs = { now.get() }
        )

        assertEquals(
            PlaybackErrorBucket.STALE_AUTH,
            PlaybackErrorClassifier.classifyThrowable(StreamHttpException(403, message = "Forbidden")).bucket
        )
        assertEquals(
            PlaybackErrorBucket.STALE_AUTH,
            PlaybackErrorClassifier.classifyThrowable(IllegalStateException("expired signature token")).bucket
        )
        assertEquals(
            PlaybackErrorBucket.STALE_AUTH,
            PlaybackErrorClassifier.classifyThrowable(IllegalStateException("HLS manifest mismatch")).bucket
        )

        val url = "https://cdn.example.com/signed.m4a?expire=1"
        val r1 = sm.decideAction("t2", url, PlaybackErrorClassifier.classifyHttpStatus(403), 500L, eventLogger)
        assertTrue(r1 is RecoveryDecision.RefreshUrl)
        assertEquals(1, (r1 as RecoveryDecision.RefreshUrl).attempt)
        assertFalse(sm.isInCooldown("t2", url))

        val r2 = sm.decideAction("t2", url, PlaybackErrorClassifier.classifyHttpStatus(403), 200L, eventLogger)
        assertTrue(r2 is RecoveryDecision.RefreshUrl)
        assertEquals(2, (r2 as RecoveryDecision.RefreshUrl).attempt)
        assertFalse(sm.isInCooldown("t2", url))

        val r3 = sm.decideAction("t2", url, PlaybackErrorClassifier.classifyHttpStatus(403), 0L, eventLogger)
        assertTrue(r3 is RecoveryDecision.CooldownAndSwitch)
        assertTrue(sm.isInCooldown("t2", url))
        assertTrue(logs.any { it.contains("event=url_refresh") && it.contains("httpStatus=403") && it.contains("attempt=1") && it.contains("remainingBufferMs=500") })
        assertTrue(logs.any { it.contains("event=url_refresh") && it.contains("attempt=2") && it.contains("remainingBufferMs=200") })
        assertTrue(logs.any { it.contains("event=cooldown_add") && it.contains("httpStatus=403") })
    }

    @Test
    fun permanentErrorsUseScopedTtlCooldownThatExpiresAutomatically() {
        val now = AtomicLong(5_000_000L)
        val sm = PlaybackSourceStateMachine(
            defaultCooldownTtlMs = 90_000L,
            minCooldownTtlMs = 60_000L,
            maxCooldownTtlMs = 300_000L,
            clockMs = { now.get() }
        )

        assertEquals(PlaybackErrorBucket.PERMANENT, PlaybackErrorClassifier.classifyHttpStatus(404).bucket)
        assertEquals(
            PlaybackErrorBucket.PERMANENT,
            PlaybackErrorClassifier.classifyThrowable(IllegalStateException("Video unavailable due to copyright claim")).bucket
        )
        assertEquals(
            PlaybackErrorBucket.PERMANENT,
            PlaybackErrorClassifier.classifyThrowable(IllegalStateException("Geo-restricted in your region")).bucket
        )
        assertEquals(
            PlaybackErrorBucket.PERMANENT,
            PlaybackErrorClassifier.classifyThrowable(IllegalStateException("Unsupported codec ac-4")).bucket
        )

        val badUrl = "https://cdn.example.com/missing.mp3"
        val goodUrl = "https://cdn.example.com/mirror.mp3"
        val decision = sm.decideAction("t3", badUrl, PlaybackErrorClassifier.classifyHttpStatus(404))
        assertTrue(decision is RecoveryDecision.CooldownAndSwitch)
        assertEquals(90_000L, (decision as RecoveryDecision.CooldownAndSwitch).ttlMs)

        // Scoped to (trackId, sourceUrl): sibling URL and sibling track remain unaffected.
        assertTrue(sm.isInCooldown("t3", badUrl))
        assertFalse(sm.isInCooldown("t3", goodUrl))
        assertFalse(sm.isInCooldown("t4", badUrl))

        // Still cooling down just before expiry.
        now.addAndGet(89_999L)
        assertTrue(sm.isInCooldown("t3", badUrl))

        // Expired once TTL passes.
        now.addAndGet(2L)
        assertFalse(sm.isInCooldown("t3", badUrl))
        assertTrue(sm.getActiveCooldownUrls("t3").isEmpty())

        // TtlCooldownMap also clamps TTL into [60s, 300s] and expires cleanly.
        val map = TtlCooldownMap(defaultTtlMs = 120_000L, clockMs = { now.get() })
        map.put("u1", ttlMs = 1_000L) // clamped to 60_000L
        now.addAndGet(59_000L)
        assertTrue(map.isActive("u1"))
        now.addAndGet(2_000L)
        assertFalse(map.isActive("u1"))
        assertTrue(map.activeKeys().isEmpty())
    }

    @Test
    fun fallbackCatalogSearchIsGatedUntilAllPrimaryCandidatesExhaustedOrCoolingDown() {
        val now = AtomicLong(10_000_000L)
        val sm = PlaybackSourceStateMachine(
            maxTransientRetries = 1,
            maxAuthRefreshes = 1,
            defaultCooldownTtlMs = 60_000L,
            clockMs = { now.get() }
        )
        val primaryA = "https://primary-a.example.com/a.opus"
        val primaryB = "https://primary-b.example.com/b.opus"

        // Both healthy -> do NOT trigger fallback
        assertFalse(sm.shouldTriggerFallbackCatalogSearch("t5", listOf(primaryA, primaryB)))

        // primaryA hits permanent 404 cooldown, primaryB still healthy -> do NOT trigger fallback
        sm.decideAction("t5", primaryA, PlaybackErrorClassifier.classifyHttpStatus(404))
        assertFalse(sm.shouldTriggerFallbackCatalogSearch("t5", listOf(primaryA, primaryB)))

        // primaryB exhausts transient retry -> NOW all primary candidates are exhausted/cooling down
        sm.decideAction("t5", primaryB, PlaybackErrorClassifier.classifyHttpStatus(503))
        assertTrue(sm.shouldTriggerFallbackCatalogSearch("t5", listOf(primaryA, primaryB)))

        // After TTL expires, primaryA is eligible again -> fallback closes again
        now.addAndGet(61_000L)
        assertFalse(sm.shouldTriggerFallbackCatalogSearch("t5", listOf(primaryA, primaryB)))
    }

    @Test
    fun cancellationOnTrackSkipAbortsRetryWithoutPoisoningCooldownOrFiringLateFallback() = runBlocking {
        val sm = PlaybackSourceStateMachine(maxTransientRetries = 3)
        val url = "https://cdn.example.com/slow.opus"
        val fallbackFired = AtomicBoolean(false)
        val retryStarted = CompletableDeferred<Unit>()

        val retryJob = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                retryStarted.complete(Unit)
                delay(10_000L) // simulated backoff wait
                sm.markCooldownExplicit("skip_track", url, reason = "should_not_run")
                fallbackFired.set(true)
            } catch (ce: CancellationException) {
                throw ce
            }
        }

        retryStarted.await()
        retryJob.cancel()
        retryJob.join()

        assertFalse("Cancelled retry must not trigger fallback search", fallbackFired.get())
        assertFalse("Cancelled retry must not poison cooldown map", sm.isInCooldown("skip_track", url))

        // Verify executeCancellable cancels the underlying OkHttp Call when coroutine is cancelled.
        val callCancelled = AtomicBoolean(false)
        val fakeCall = object : Call {
            private val canceled = AtomicBoolean(false)
            override fun request(): Request = Request.Builder().url("https://example.com/audio").build()
            override fun execute() = throw UnsupportedOperationException()
            override fun enqueue(responseCallback: Callback) { /* leave in-flight */ }
            override fun cancel() {
                canceled.set(true)
                callCancelled.set(true)
            }
            override fun isExecuted(): Boolean = true
            override fun isCanceled(): Boolean = canceled.get()
            override fun timeout() = okio.Timeout.NONE
            override fun clone(): Call = this
        }
        val fakeClient = OkHttpClient.Builder().build()
        val callStarted = CompletableDeferred<Unit>()
        val deferred = async {
            val client = object : OkHttpClient() {
                override fun newCall(request: Request): Call {
                    callStarted.complete(Unit)
                    return fakeCall
                }
            }
            assertNotNull(fakeClient)
            client.executeCancellable(Request.Builder().url("https://example.com/audio").build())
        }
        callStarted.await()
        deferred.cancel()
        try {
            deferred.await()
        } catch (_: CancellationException) {
            // Expected
        }
        assertTrue("executeCancellable must cancel OkHttp Call on coroutine cancellation", callCancelled.get())
    }

    @Test
    fun structuredFallbackLogIncludesRequiredFields() {
        val logs = mutableListOf<String>()
        val logger = PlaybackEventLogger { _, msg -> logs.add(msg) }
        logger.logFallbackUsed(
            trackId = "vid42",
            source = "OpenAudioFallback",
            httpStatus = 403,
            attempt = 4,
            remainingBufferMs = 120L,
            reason = "all_primary_exhausted"
        )
        assertEquals(1, logs.size)
        val line = logs.first()
        assertTrue(line.contains("event=fallback_used"))
        assertTrue(line.contains("trackId=vid42"))
        assertTrue(line.contains("httpStatus=403"))
        assertTrue(line.contains("attempt=4"))
        assertTrue(line.contains("remainingBufferMs=120"))
    }

    @OptIn(UnstableApi::class)
    @Test
    fun rangeChunkingRetryabilityMatchesThreeBucketPolicy() {
        val spec = DataSpec.Builder().setUri(android.net.Uri.parse("https://rr1.googlevideo.com/videoplayback")).build()
        fun httpErr(code: Int) = HttpDataSource.InvalidResponseCodeException(
            code,
            "HTTP $code",
            null,
            emptyMap(),
            spec,
            ByteArray(0)
        )

        assertTrue(RangeChunkingDataSource.isRetryableError(httpErr(429)))
        assertTrue(RangeChunkingDataSource.isRetryableError(httpErr(500)))
        assertTrue(RangeChunkingDataSource.isRetryableError(httpErr(502)))
        assertTrue(RangeChunkingDataSource.isRetryableError(httpErr(503)))
        assertTrue(RangeChunkingDataSource.isRetryableError(httpErr(504)))
        assertTrue(RangeChunkingDataSource.isRetryableError(SocketTimeoutException("timeout")))
        assertFalse(RangeChunkingDataSource.isRetryableError(httpErr(401)))
        assertFalse(RangeChunkingDataSource.isRetryableError(httpErr(403)))
        assertFalse(RangeChunkingDataSource.isRetryableError(httpErr(404)))
        assertFalse(RangeChunkingDataSource.isRetryableError(httpErr(410)))
        assertFalse(RangeChunkingDataSource.isRetryableError(httpErr(416)))
    }

    @Test
    fun prefetchHitLogIncludesRequiredFieldsAndRedactsQueryParams() {
        val logs = mutableListOf<String>()
        val logger = PlaybackEventLogger { _, msg -> logs.add(msg) }
        logger.logPrefetchHit(
            trackId = "ytm_abc123",
            url = "https://rr2.googlevideo.com/videoplayback?expire=999&sig=topsecret",
            cachedBytes = 262_144L,
            remainingBufferMs = 6_400L,
            reason = "lookahead_fast_peek"
        )
        assertEquals(1, logs.size)
        val line = logs.first()
        assertTrue(line.contains("event=prefetch_hit"))
        assertTrue(line.contains("trackId=ytm_abc123"))
        assertTrue(line.contains("cachedBytes=262144"))
        assertTrue(line.contains("remainingBufferMs=6400"))
        assertTrue(line.contains("reason=lookahead_fast_peek"))
        assertFalse("Query params must be redacted", line.contains("topsecret"))
    }

    @Test
    fun bufferingIndicatorDebouncerSuppressesBriefBlipsAndResetsImmediately() {
        val debouncer = BufferingIndicatorDebouncer(debounceMs = 400L)
        assertFalse(debouncer.onBufferingState(isBuffering = true, nowMs = 1_000L))
        assertFalse(debouncer.onBufferingState(isBuffering = true, nowMs = 1_399L))
        assertTrue(debouncer.onBufferingState(isBuffering = true, nowMs = 1_400L))
        assertFalse(debouncer.onBufferingState(isBuffering = false, nowMs = 1_450L))
        // After reset, another brief blip must be suppressed again.
        assertFalse(debouncer.onBufferingState(isBuffering = true, nowMs = 2_000L))
        assertFalse(debouncer.onBufferingState(isBuffering = true, nowMs = 2_300L))
    }

    @Test
    fun fallbackInstanceHealthTrackerRequiresConsecutiveFailuresWhenConfigured() {
        var now = 100_000L
        val tracker = FallbackInstanceHealthTracker(
            failureCooldownMs = 120_000L,
            failuresBeforeCooldown = 2
        )
        val host = "https://piped.example.org"
        assertFalse(tracker.isInCooldown(host, now))

        // First transient failure does not cool down host yet.
        tracker.markFailure(host, now)
        assertFalse(tracker.isInCooldown(host, now))

        // Success resets consecutive failure count.
        tracker.markSuccess(host)
        tracker.markFailure(host, now)
        assertFalse(tracker.isInCooldown(host, now))

        // Second consecutive failure enters TTL cooldown.
        tracker.markFailure(host, now)
        assertTrue(tracker.isInCooldown(host, now))

        // Expires after TTL.
        now += 120_001L
        assertFalse(tracker.isInCooldown(host, now))
    }

    @Test
    fun proactiveRefreshDetectsUrlsExpiringWithinMargin() {
        val now = 1_000_000L
        assertFalse(RetryPolicy.isUrlExpiringSoon(expiresAtMs = null, nowMs = now, refreshMarginMs = 90_000L))
        assertFalse(RetryPolicy.isUrlExpiringSoon(expiresAtMs = 0L, nowMs = now, refreshMarginMs = 90_000L))
        assertFalse(RetryPolicy.isUrlExpiringSoon(expiresAtMs = now + 90_001L, nowMs = now, refreshMarginMs = 90_000L))
        assertTrue(RetryPolicy.isUrlExpiringSoon(expiresAtMs = now + 90_000L, nowMs = now, refreshMarginMs = 90_000L))
        assertTrue(RetryPolicy.isUrlExpiringSoon(expiresAtMs = now - 5_000L, nowMs = now, refreshMarginMs = 90_000L))
    }

    @Test
    fun runCatchingCancellableRethrowsCancellationAndCapturesNormalErrors() {
        var threwCancel = false
        try {
            runCatchingCancellable {
                throw CancellationException("track_skip")
            }
        } catch (_: CancellationException) {
            threwCancel = true
        }
        assertTrue("CancellationException must propagate", threwCancel)

        val failure = runCatchingCancellable<String> {
            throw IOException("network reset")
        }
        assertTrue(failure.isFailure)
        assertTrue(failure.exceptionOrNull() is IOException)
    }
}
