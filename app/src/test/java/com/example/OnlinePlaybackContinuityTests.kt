package com.example

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import com.example.playback.PlaybackManager
import com.example.playback.RangeChunkingDataSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlinePlaybackContinuityTests {

    @Test
    fun onlineTracksNeverAutoSkipOnPlaybackError() {
        assertFalse(PlaybackManager.shouldAutoAdvanceOnPlaybackError(isRemoteTrack = true))
        assertTrue(PlaybackManager.shouldAutoAdvanceOnPlaybackError(isRemoteTrack = false))
    }

    @Test
    fun recoveryResumesUnlessUserExplicitlyPausedOrTrackChanged() {
        assertTrue(
            PlaybackManager.shouldResumeAfterRecovery(
                userExplicitlyPaused = false,
                sameTrack = true,
                isPlaying = false
            )
        )
        assertFalse(
            PlaybackManager.shouldResumeAfterRecovery(
                userExplicitlyPaused = true,
                sameTrack = true,
                isPlaying = false
            )
        )
        assertFalse(
            PlaybackManager.shouldResumeAfterRecovery(
                userExplicitlyPaused = false,
                sameTrack = false,
                isPlaying = false
            )
        )
        assertFalse(
            PlaybackManager.shouldResumeAfterRecovery(
                userExplicitlyPaused = false,
                sameTrack = true,
                isPlaying = true
            )
        )
    }

    @Test
    fun prematureRemoteEndDetectsMidTrackCutoffsOnly() {
        // Remote 4-minute track stopped at 1:30 -> premature end, must recover
        assertTrue(
            PlaybackManager.isPrematureRemoteEnd(
                isRemote = true,
                currentPositionMs = 90_000L,
                expectedDurationMs = 240_000L
            )
        )
        // Normal end within final 6s -> NOT premature
        assertFalse(
            PlaybackManager.isPrematureRemoteEnd(
                isRemote = true,
                currentPositionMs = 236_000L,
                expectedDurationMs = 240_000L
            )
        )
        // Very short clip (< 30s) -> NOT premature
        assertFalse(
            PlaybackManager.isPrematureRemoteEnd(
                isRemote = true,
                currentPositionMs = 5_000L,
                expectedDurationMs = 20_000L
            )
        )
        // Local file -> NOT premature
        assertFalse(
            PlaybackManager.isPrematureRemoteEnd(
                isRemote = false,
                currentPositionMs = 90_000L,
                expectedDurationMs = 240_000L
            )
        )
    }

    @Test
    fun proactiveRefreshTriggersNearExpiryAndRespectsCooldown() {
        val nowMs = 1_700_000_000_000L
        val nearExpiryUrl = "https://rr1.googlevideo.com/videoplayback?expire=${(nowMs / 1000L) + 60}&id=abc"
        val healthyUrl = "https://rr1.googlevideo.com/videoplayback?expire=${(nowMs / 1000L) + 3600}&id=abc"

        assertTrue(
            PlaybackManager.isProactiveRefreshDue(
                trackId = "ytm_abc",
                streamUrl = nearExpiryUrl,
                lastRefreshTrackId = null,
                lastRefreshAtMs = 0L,
                nowMs = nowMs
            )
        )
        // Throttled within cooldown window for same track
        assertFalse(
            PlaybackManager.isProactiveRefreshDue(
                trackId = "ytm_abc",
                streamUrl = nearExpiryUrl,
                lastRefreshTrackId = "ytm_abc",
                lastRefreshAtMs = nowMs - 10_000L,
                nowMs = nowMs
            )
        )
        // Allowed again once cooldown elapses
        assertTrue(
            PlaybackManager.isProactiveRefreshDue(
                trackId = "ytm_abc",
                streamUrl = nearExpiryUrl,
                lastRefreshTrackId = "ytm_abc",
                lastRefreshAtMs = nowMs - 31_000L,
                nowMs = nowMs
            )
        )
        // Healthy URL does not trigger proactive refresh
        assertFalse(
            PlaybackManager.isProactiveRefreshDue(
                trackId = "ytm_abc",
                streamUrl = healthyUrl,
                lastRefreshTrackId = null,
                lastRefreshAtMs = 0L,
                nowMs = nowMs
            )
        )
    }

    @OptIn(UnstableApi::class)
    @Test
    fun rangeChunkingDoesNotTreatMidStream416AsEof() {
        // Mid-stream 416 while bytes remain -> NOT EOF (must throw & refresh)
        assertFalse(
            RangeChunkingDataSource.shouldTreat416AsEof(
                chunkIndex = 3,
                reason = DataSourceException.POSITION_OUT_OF_RANGE,
                currentPosition = 1_048_576L,
                knownTotalLength = 4_000_000L
            )
        )
        // 416 at exact end -> valid EOF
        assertTrue(
            RangeChunkingDataSource.shouldTreat416AsEof(
                chunkIndex = 3,
                reason = DataSourceException.POSITION_OUT_OF_RANGE,
                currentPosition = 4_000_000L,
                knownTotalLength = 4_000_000L
            )
        )
        // 416 when total length unknown -> EOF allowed
        assertTrue(
            RangeChunkingDataSource.shouldTreat416AsEof(
                chunkIndex = 3,
                reason = DataSourceException.POSITION_OUT_OF_RANGE,
                currentPosition = 1_048_576L,
                knownTotalLength = C.LENGTH_UNSET.toLong()
            )
        )
        // First chunk (index 0) 416 -> NEVER EOF
        assertFalse(
            RangeChunkingDataSource.shouldTreat416AsEof(
                chunkIndex = 0,
                reason = DataSourceException.POSITION_OUT_OF_RANGE,
                currentPosition = 0L,
                knownTotalLength = C.LENGTH_UNSET.toLong()
            )
        )
    }
}
