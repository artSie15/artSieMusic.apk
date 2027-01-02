package com.example

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import com.example.playback.PlaybackManager
import com.example.playback.RangeChunkingDataSource
import com.example.playback.StreamCacheProvider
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

    @Test
    fun proactiveRefreshSkipsWhenTrackEndsBeforeUrlExpiry() {
        val nowMs = 1_700_000_000_000L
        val expiresIn55s = "https://rr1.googlevideo.com/videoplayback?expire=${(nowMs / 1000L) + 55}&id=abc"

        // Only 30s left in song and URL lives for 55s -> do NOT pause to refresh
        assertFalse(
            PlaybackManager.isProactiveRefreshDue(
                trackId = "ytm_abc",
                streamUrl = expiresIn55s,
                lastRefreshTrackId = null,
                lastRefreshAtMs = 0L,
                nowMs = nowMs,
                remainingTrackMs = 30_000L
            )
        )
        // 120s left in song and URL expires in 55s -> refresh needed
        assertTrue(
            PlaybackManager.isProactiveRefreshDue(
                trackId = "ytm_abc",
                streamUrl = expiresIn55s,
                lastRefreshTrackId = null,
                lastRefreshAtMs = 0L,
                nowMs = nowMs,
                remainingTrackMs = 120_000L
            )
        )
    }

    @Test
    fun shouldReplaceWithRefreshedUrlRejectsIdenticalOrExpiredUrls() {
        val nowMs = 1_700_000_000_000L
        val futureExp = (nowMs / 1000L) + 3600
        val current = "https://rr1.googlevideo.com/videoplayback?expire=$futureExp&id=abc&itag=251&range=0-100"
        val sameCanonical = "https://rr1.googlevideo.com/videoplayback?expire=$futureExp&id=abc&itag=251&range=101-500"
        val distinctFresh = "https://rr2.googlevideo.com/videoplayback?expire=${futureExp + 100}&id=abc&itag=251"
        val expiredNew = "https://rr2.googlevideo.com/videoplayback?expire=${(nowMs / 1000L) + 5}&id=abc&itag=251"

        assertFalse(PlaybackManager.shouldReplaceWithRefreshedUrl(current, sameCanonical, nowMs))
        assertFalse(PlaybackManager.shouldReplaceWithRefreshedUrl(current, expiredNew, nowMs))
        assertFalse(PlaybackManager.shouldReplaceWithRefreshedUrl(current, "", nowMs))
        assertTrue(PlaybackManager.shouldReplaceWithRefreshedUrl(current, distinctFresh, nowMs))
    }

    @Test
    fun displayIsPlayingStaysSmoothDuringRemoteBufferingAndRespectsExplicitPause() {
        // Brief remote rebuffer with playWhenReady -> stays visually playing
        assertTrue(
            PlaybackManager.resolveDisplayIsPlaying(
                playerIsPlaying = false,
                playWhenReady = true,
                playbackState = Player.STATE_BUFFERING,
                userExplicitlyPaused = false,
                isResolving = false,
                isRemoteTrack = true
            )
        )
        // Searching/refreshing remote stream -> stays visually playing
        assertTrue(
            PlaybackManager.resolveDisplayIsPlaying(
                playerIsPlaying = false,
                playWhenReady = false,
                playbackState = Player.STATE_READY,
                userExplicitlyPaused = false,
                isResolving = true,
                isRemoteTrack = true
            )
        )
        // Explicit user pause -> immediately paused
        assertFalse(
            PlaybackManager.resolveDisplayIsPlaying(
                playerIsPlaying = false,
                playWhenReady = true,
                playbackState = Player.STATE_BUFFERING,
                userExplicitlyPaused = true,
                isResolving = true,
                isRemoteTrack = true
            )
        )
        // Local track stopped/buffering -> false
        assertFalse(
            PlaybackManager.resolveDisplayIsPlaying(
                playerIsPlaying = false,
                playWhenReady = true,
                playbackState = Player.STATE_BUFFERING,
                userExplicitlyPaused = false,
                isResolving = false,
                isRemoteTrack = false
            )
        )
    }

    @Test
    fun pauseToggleWorksDuringActiveBufferingAndResolving() {
        assertTrue(
            PlaybackManager.shouldPauseOnToggle(
                playerIsPlaying = false,
                playWhenReady = true,
                playbackState = Player.STATE_BUFFERING,
                userExplicitlyPaused = false,
                isResolving = false
            )
        )
        assertTrue(
            PlaybackManager.shouldPauseOnToggle(
                playerIsPlaying = false,
                playWhenReady = true,
                playbackState = Player.STATE_IDLE,
                userExplicitlyPaused = false,
                isResolving = true
            )
        )
        assertFalse(
            PlaybackManager.shouldPauseOnToggle(
                playerIsPlaying = false,
                playWhenReady = false,
                playbackState = Player.STATE_READY,
                userExplicitlyPaused = true,
                isResolving = false
            )
        )
    }

    @OptIn(UnstableApi::class)
    @Test
    fun fullOfflineCacheDefersWhenPlaybackBusyOrSameTrackIsActive() {
        assertTrue(
            StreamCacheProvider.shouldDeferFullOfflineCache(
                playbackBusy = true,
                activePlayingVideoId = "other",
                targetVideoId = "trackA"
            )
        )
        assertTrue(
            StreamCacheProvider.shouldDeferFullOfflineCache(
                playbackBusy = false,
                activePlayingVideoId = "trackA",
                targetVideoId = "trackA"
            )
        )
        assertFalse(
            StreamCacheProvider.shouldDeferFullOfflineCache(
                playbackBusy = false,
                activePlayingVideoId = "trackB",
                targetVideoId = "trackA"
            )
        )
        assertFalse(
            StreamCacheProvider.shouldDeferFullOfflineCache(
                playbackBusy = false,
                activePlayingVideoId = null,
                targetVideoId = "trackA"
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
