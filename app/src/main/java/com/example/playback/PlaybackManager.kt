package com.example.playback

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.example.data.local.DacProfileDao
import com.example.data.local.RecentPlaysStore
import com.example.data.local.TasteMemoryDao
import com.example.data.local.TrackDao
import com.example.data.local.UserPreferencesRepository
import com.example.data.model.AudioCodec
import com.example.data.model.AutoplayMode
import com.example.data.model.PartySessionState
import com.example.data.model.TasteMemory
import com.example.data.model.Track
import com.example.data.model.UserPreferences
import com.example.data.model.VideoQualityOption
import com.example.data.remote.InnerTubeClient
import com.example.data.remote.StreamRequestHeadersRegistry
import com.example.data.remote.YouTubeVideoSearchHelper
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

enum class RepeatModeState {
    OFF,
    ALL,
    ONE
}

data class PlaybackUiState(
    val currentTrack: Track? = null,
    val queue: List<Track> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatModeState = RepeatModeState.OFF,
    val volumePercent: Int = 100,
    val showFloatingVolumeBar: Boolean = false,
    val sleepTimerRemainingMs: Long? = null,
    val isVideoModeActive: Boolean = false,
    val isLoadingVideo: Boolean = false,
    val activeVideoUri: String? = null,
    val availableVideoQualities: List<VideoQualityOption> = emptyList(),
    val isLoadingVideoQualities: Boolean = false,
    val activeVideoHeightPx: Int = 0,
    val activeVideoQualityLabel: String? = null,
    val isAutoVideoQuality: Boolean = true,
    val queueHistory: List<Track> = emptyList(),
    val isCurrentTrackArtTrackOnly: Boolean = false,
    val canUndoQueueChange: Boolean = false,
    val playbackError: String? = null,
    val requiresGoogleSignIn: Boolean = false
) {
    val activeVideoShortLabel: String?
        get() = when {
            isAutoVideoQuality -> "AUTO"
            activeVideoHeightPx >= 2160 -> "4K"
            activeVideoHeightPx >= 1440 -> "2K"
            activeVideoHeightPx > 0 -> "${activeVideoHeightPx}P"
            !activeVideoQualityLabel.isNullOrBlank() -> activeVideoQualityLabel.uppercase(java.util.Locale.US).removeSuffix(" HD").trim()
            else -> availableVideoQualities.firstOrNull { it.streamUrl == activeVideoUri }?.shortPillLabel
        }
}

class PlaybackManager(
    private val context: Context,
    private val trackDao: TrackDao,
    private val dacProfileDao: DacProfileDao,
    private val tasteMemoryDao: TasteMemoryDao,
    private val prefsRepo: UserPreferencesRepository,
    val audioPipeline: AudioPipelineEngine,
    val logger: DiagnosticLogger,
    private val recentPlaysStore: RecentPlaysStore? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val _controllerFlow = MutableStateFlow<MediaController?>(null)
    val controllerFlow: StateFlow<MediaController?> = _controllerFlow.asStateFlow()

    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    val librarySnapshot = MutableStateFlow<List<Track>>(emptyList())

    private val _partyState = MutableStateFlow(PartySessionState())
    val partyState: StateFlow<PartySessionState> = _partyState.asStateFlow()

    private var prefs: UserPreferences = UserPreferences()
    private var previousQueueSnapshot: Pair<List<Track>, Int>? = null
    private var positionTickerJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var floatingVolJob: Job? = null
    private var queueBuildJob: Job? = null
    private var seekResolveJob: Job? = null
    private var lookaheadJob: Job? = null
    private var bufferingWatchdogJob: Job? = null
    private var activeRetryJob: Job? = null
    private var proactiveRefreshJob: Job? = null
    private var videoResolveJob: Job? = null
    private var videoQualitiesJob: Job? = null
    private var isResolvingActiveTrack = false
    private var isBufferingActiveTrack = false
    private var lastPlaybackBusyReported = false
    private var stallRecoveryCount = 0
    private var onlineErrorRecoveryAttempts = 0
    private var prematureEndRecoveryCount = 0
    private var lastProactiveRefreshTrackId: String? = null
    private var lastProactiveRefreshAtMs: Long = 0L
    @Volatile private var userExplicitlyPaused = false
    @Volatile private var trackTransitionGeneration: Long = 0L
    private var healthyProgressTrackId: String? = null
    private var healthyProgressUrl: String? = null
    private var healthyProgressAnchorPosMs: Long = 0L
    private var healthyProgressResetDoneForActive: Boolean = false
    internal val eventLogger = PlaybackEventLogger { tag, msg -> logger.log(tag, msg) }
    internal val sourceStateMachine = PlaybackSourceStateMachine(
        maxTransientRetries = 4,
        maxAuthRefreshes = 3,
        healthyPlaybackThresholdMs = HEALTHY_PLAYBACK_THRESHOLD_MS,
        defaultCooldownTtlMs = DEFAULT_COOLDOWN_TTL_MS,
        minCooldownTtlMs = MIN_COOLDOWN_TTL_MS,
        maxCooldownTtlMs = MAX_COOLDOWN_TTL_MS
    )
    private val videoSourceStateMachine = PlaybackSourceStateMachine(
        maxTransientRetries = 2,
        maxAuthRefreshes = 2,
        healthyPlaybackThresholdMs = HEALTHY_PLAYBACK_THRESHOLD_MS,
        defaultCooldownTtlMs = DEFAULT_COOLDOWN_TTL_MS,
        minCooldownTtlMs = MIN_COOLDOWN_TTL_MS,
        maxCooldownTtlMs = MAX_COOLDOWN_TTL_MS
    )
    private val audioTrackBackupById = mutableMapOf<String, Track>()
    private val resolvedVideoUrlById = mutableMapOf<String, String>()
    private val selectedVideoHeightById = mutableMapOf<String, Int>()
    private val sessionPlayedOrSuggestedIds = mutableSetOf<String>()
    @Volatile private var swappingVideoQualityTrackId: String? = null
    @Volatile private var swappingVideoQualityAtMs: Long = 0L
    @Volatile private var lastObservedLikedIds: Set<String> = emptySet()
    private var consecutiveFailureCount = 0
    private var lastRecordedPlayTrackId: String? = null
    private var lastRecordedPlayAtMs: Long = 0L
    private var voiceDuckingActive = false
    private var preDuckVolumePercent: Int? = null
    private var volumeFadeJob: Job? = null
    private var leadInJob: Job? = null
    private var lastSkipSilenceApplied: Boolean? = null
    private var lastDolbyAtmosApplied: Boolean? = null
    private var pendingPreferredOutputDevice: DetectedOutputDevice? = null
    private var lastSpeedApplied: Float? = null
    private var sleepFadeMultiplier: Float = 1f
    private var lastCrossfadeInTrackId: String? = null

    private fun refreshPlaybackBusyState() {
        val busy = isResolvingActiveTrack || isBufferingActiveTrack
        if (busy != lastPlaybackBusyReported) {
            lastPlaybackBusyReported = busy
            onPlaybackBusyChanged?.invoke(busy)
        }
    }

    private fun isRemoteTrack(track: Track?): Boolean {
        val t = track ?: return false
        return t.isUnresolvedRemoteUri || t.uri.startsWith("http://") || t.uri.startsWith("https://")
    }

    private fun syncPlaybackUiState(player: Player) {
        val activeTrack = _uiState.value.queue.getOrNull(player.currentMediaItemIndex) ?: _uiState.value.currentTrack
        val remote = isRemoteTrack(activeTrack)
        val isBuffering = player.playbackState == Player.STATE_BUFFERING &&
            player.playWhenReady &&
            !userExplicitlyPaused
        val displayIsPlaying = resolveDisplayIsPlaying(
            playerIsPlaying = player.isPlaying,
            playWhenReady = player.playWhenReady,
            playbackState = player.playbackState,
            userExplicitlyPaused = userExplicitlyPaused,
            isResolving = isResolvingActiveTrack,
            isRemoteTrack = remote
        )
        val currentState = _uiState.value
        if (currentState.isPlaying != displayIsPlaying || currentState.isBuffering != isBuffering) {
            _uiState.value = currentState.copy(
                isPlaying = displayIsPlaying,
                isBuffering = isBuffering
            )
        }
        if (displayIsPlaying) {
            if (positionTickerJob?.isActive != true) startPositionTicker()
        } else {
            positionTickerJob?.cancel()
        }
    }

    fun currentPlayingVideoId(): String? = _uiState.value.currentTrack?.let { extractVideoId(it) }

    private fun recordPlayedTrackAsync(track: Track) {
        val now = System.currentTimeMillis()
        if (track.id == lastRecordedPlayTrackId && (now - lastRecordedPlayAtMs) < 1500L) {
            return
        }
        lastRecordedPlayTrackId = track.id
        lastRecordedPlayAtMs = now
        sessionPlayedOrSuggestedIds.add(track.id)
        if (track.uri.startsWith("http://") || track.uri.startsWith("https://")) {
            onCachePlayedTrackForOffline?.invoke(track)
        }
        scope.launch(Dispatchers.IO) {
            trackDao.recordPlay(track.id)
            recentPlaysStore?.recordPlay(track)
            updateTasteMemory(track, skipped = false)
        }
    }

    var streamingFastPeek: ((Track) -> Track?)? = null
    var streamingUriResolver: (suspend (Track, Boolean) -> Track)? = null
    var streamingResultResolver: (suspend (Track, Boolean) -> Result<Track>)? = null
    var streamingVideoFastPeek: ((Track) -> Track?)? = null
    var streamingVideoQualityPeek: ((Track) -> Pair<Int, String?>?)? = null
    var streamingIsArtTrackOnlyPeek: ((Track) -> Boolean)? = null
    var onTrackVideoAvailabilityDetected: ((Track, Boolean) -> Unit)? = null
    var streamingVideoResolver: (suspend (Track, Boolean) -> Result<Track>)? = null
    var streamingVideoByHeightResolver: (suspend (Track, Boolean, Int) -> Result<Track>)? = null
    var streamingVideoQualitiesResolver: (suspend (Track, Boolean) -> Result<List<VideoQualityOption>>)? = null
    var onVideoQualitySelected: ((Track, VideoQualityOption) -> Unit)? = null
    private val artTrackOnlyVideoIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun isTrackArtTrackOnly(track: Track?): Boolean {
        if (track == null) return false
        val peek = streamingIsArtTrackOnlyPeek
        if (peek != null) {
            return peek(track)
        }
        return track.id in artTrackOnlyVideoIds
    }

    private fun shouldAutoStartVideo(track: Track?, artTrackOnly: Boolean, activePrefs: UserPreferences = prefs): Boolean =
        track != null &&
            track.canPlayVideoMode &&
            !artTrackOnly &&
            !activePrefs.preferMusicOnly
    var onStreamPlaybackError: ((Track) -> Unit)? = null
    var onStreamPlaybackErrorWithDetails: ((Track, String, Long, Int?, String) -> Unit)? = null
    var onStreamPlaybackSuccess: ((Track) -> Unit)? = null
    var onVideoStreamPlaybackError: ((Track, String?) -> Unit)? = null
    var onVideoStreamPlaybackErrorWithDetails: ((Track, String?, Long, Int?, String) -> Unit)? = null
    var onVideoStreamPlaybackSuccess: ((Track) -> Unit)? = null
    var onPlaybackBusyChanged: ((Boolean) -> Unit)? = null
    var onCancelPrewarmForVideo: ((String) -> Unit)? = null
    var onPrebufferNextTrack: ((Track) -> Unit)? = null
    var onCachePlayedTrackForOffline: ((Track) -> Unit)? = null

    private fun cancelInFlightTrackWork(reason: String = "track_skip") {
        trackTransitionGeneration++
        activeRetryJob?.cancel(CancellationException(reason))
        activeRetryJob = null
        proactiveRefreshJob?.cancel(CancellationException(reason))
        proactiveRefreshJob = null
        seekResolveJob?.cancel(CancellationException(reason))
        seekResolveJob = null
        bufferingWatchdogJob?.cancel(CancellationException(reason))
        bufferingWatchdogJob = null
        videoResolveJob?.cancel(CancellationException(reason))
        videoResolveJob = null
        isResolvingActiveTrack = false
        isBufferingActiveTrack = false
        refreshPlaybackBusyState()
    }

    private fun notifyStreamCooldown(
        track: Track,
        failedUrl: String,
        ttlMs: Long,
        httpStatus: Int?,
        reason: String
    ) {
        val detailed = onStreamPlaybackErrorWithDetails
        if (detailed != null) {
            detailed.invoke(track, failedUrl, ttlMs, httpStatus, reason)
        } else {
            onStreamPlaybackError?.invoke(track)
        }
    }

    private fun notifyVideoStreamCooldown(
        track: Track,
        failedUrl: String?,
        ttlMs: Long,
        httpStatus: Int?,
        reason: String
    ) {
        val detailed = onVideoStreamPlaybackErrorWithDetails
        if (detailed != null) {
            detailed.invoke(track, failedUrl, ttlMs, httpStatus, reason)
        } else {
            onVideoStreamPlaybackError?.invoke(track, failedUrl)
        }
    }

    fun updateLikedState(trackId: String, isLiked: Boolean, likeOrder: Int = 0) {
        lastObservedLikedIds = if (isLiked) lastObservedLikedIds + trackId else lastObservedLikedIds - trackId
        audioTrackBackupById[trackId]?.let { backup ->
            audioTrackBackupById[trackId] = backup.copy(isLiked = isLiked, likeOrder = likeOrder)
        }
        val state = _uiState.value
        val updatedCurrent = state.currentTrack?.let { cur ->
            if (cur.id == trackId) cur.copy(isLiked = isLiked, likeOrder = likeOrder) else cur
        }
        val updatedQueue = state.queue.map { item ->
            if (item.id == trackId) item.copy(isLiked = isLiked, likeOrder = likeOrder) else item
        }
        val updatedHistory = state.queueHistory.map { item ->
            if (item.id == trackId) item.copy(isLiked = isLiked, likeOrder = likeOrder) else item
        }
        if (updatedCurrent != state.currentTrack || updatedQueue != state.queue || updatedHistory != state.queueHistory) {
            _uiState.value = state.copy(
                currentTrack = updatedCurrent,
                queue = updatedQueue,
                queueHistory = updatedHistory
            )
        }
    }

    private suspend fun resolveTrackResult(track: Track, forceRefresh: Boolean): Result<Track> {
        streamingResultResolver?.let { return it.invoke(track, forceRefresh) }
        val resolved = streamingUriResolver?.invoke(track, forceRefresh) ?: track
        return if (resolved.isUnresolvedRemoteUri) {
            Result.failure(IllegalStateException("Could not load stream for '${track.title}'."))
        } else {
            Result.success(resolved)
        }
    }

    fun clearPlaybackError() {
        if (_uiState.value.playbackError != null || _uiState.value.requiresGoogleSignIn) {
            _uiState.value = _uiState.value.copy(
                playbackError = null,
                requiresGoogleSignIn = false
            )
        }
    }

    init {
        scope.launch {
            prefsRepo.preferencesFlow.collect { latest ->
                prefs = latest
                StudioDspController.updateFromPreferences(latest)
                applyPlaybackSpeed(latest.playbackSpeed)
                applySkipSilence(latest.skipSilenceEnabled)
                applyDolbyAtmos(latest.dolbyAtmosEnabled || latest.spatialAudioEnabled)
                updatePipelineForCurrent()
            }
        }
        scope.launch {
            trackDao.observeVisibleTracks().collect { tracks ->
                librarySnapshot.value = tracks
            }
        }
        scope.launch {
            trackDao.observeLikedTracks().collect { liked ->
                val likedIds = liked.map { it.id }.toSet()
                lastObservedLikedIds = likedIds
                val state = _uiState.value
                val nextCur = state.currentTrack?.let { cur ->
                    val shouldBeLiked = cur.id in likedIds
                    if (cur.isLiked != shouldBeLiked) cur.copy(isLiked = shouldBeLiked) else cur
                }
                val nextQueue = state.queue.map { item ->
                    val shouldBeLiked = item.id in likedIds
                    if (item.isLiked != shouldBeLiked) item.copy(isLiked = shouldBeLiked) else item
                }
                val nextHistory = state.queueHistory.map { item ->
                    val shouldBeLiked = item.id in likedIds
                    if (item.isLiked != shouldBeLiked) item.copy(isLiked = shouldBeLiked) else item
                }
                if (nextCur != state.currentTrack || nextQueue != state.queue || nextHistory != state.queueHistory) {
                    _uiState.value = state.copy(
                        currentTrack = nextCur,
                        queue = nextQueue,
                        queueHistory = nextHistory
                    )
                }
            }
        }
        connectController()
        registerCallStateWatcher()
    }

    fun getMediaController(): MediaController? = controller

    private fun connectController() {
        val token = SessionToken(context, ComponentName(context, ArtSongPlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        controllerFuture = future
        future.addListener({
            runCatching {
                val ctrl = future.get()
                controller = ctrl
                _controllerFlow.value = ctrl
                attachPlayerListener(ctrl)
                lastSpeedApplied = null
                lastSkipSilenceApplied = null
                lastDolbyAtmosApplied = null
                applyPlaybackSpeed(prefs.playbackSpeed)
                applySkipSilence(prefs.skipSilenceEnabled)
                applyDolbyAtmos(prefs.dolbyAtmosEnabled || prefs.spatialAudioEnabled)
                pendingPreferredOutputDevice?.let { sendPreferredOutputDeviceCommand(ctrl, it) }
                logger.log("Playback", "Connected to ArtSongPlaybackService MediaController")
            }.onFailure { err ->
                logger.log("Playback", "Controller connect error: ${err.message}")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun attachPlayerListener(player: Player) {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    consecutiveFailureCount = 0
                    stallRecoveryCount = 0
                    onlineErrorRecoveryAttempts = 0
                    prematureEndRecoveryCount = 0
                    isBufferingActiveTrack = false
                    bufferingWatchdogJob?.cancel()
                    refreshPlaybackBusyState()
                    _uiState.value.currentTrack?.let { active ->
                        val activeUrl = if (_uiState.value.isVideoModeActive && !_uiState.value.activeVideoUri.isNullOrBlank()) {
                            _uiState.value.activeVideoUri!!
                        } else {
                            active.uri
                        }
                        if (healthyProgressTrackId != active.id || healthyProgressUrl != activeUrl) {
                            healthyProgressTrackId = active.id
                            healthyProgressUrl = activeUrl
                            healthyProgressAnchorPosMs = player.currentPosition.coerceAtLeast(0L)
                            healthyProgressResetDoneForActive = false
                        }
                        // Only reset retry/cooldown counters after sustained healthy playback (3-5s)
                        // for remote streams; local tracks can clear immediately.
                        if (!isRemoteTrack(active)) {
                            sourceStateMachine.onBytesReadOrProgress(active.id, active.uri, bytesRead = 1L)
                            onStreamPlaybackSuccess?.invoke(active)
                        }
                        recordPlayedTrackAsync(active)
                    }
                } else {
                    updateBufferingStateAndWatchdog(player)
                }
                syncPlaybackUiState(player)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                stallRecoveryCount = 0
                bufferingWatchdogJob?.cancel()
                val idx = player.currentMediaItemIndex
                val queue = _uiState.value.queue
                var current = queue.getOrNull(idx)
                current?.let { extractVideoId(it) }?.let { onCancelPrewarmForVideo?.invoke(it) }
                if (current != null && current.isUnresolvedRemoteUri) {
                    val fastHit = streamingFastPeek?.invoke(current)?.takeIf { !it.isUnresolvedRemoteUri }
                    if (fastHit != null) {
                        current = fastHit
                        updateQueueTrackAt(idx, fastHit)
                        if (idx in 0 until player.mediaItemCount) {
                            player.replaceMediaItem(idx, toMediaItem(fastHit))
                            player.prepare()
                            player.play()
                        }
                    } else if (streamingResultResolver != null || streamingUriResolver != null) {
                        val target = current
                        seekResolveJob?.cancel()
                        seekResolveJob = scope.launch {
                            isResolvingActiveTrack = true
                            refreshPlaybackBusyState()
                            try {
                                val result = resolveTrackResult(target, false)
                                val resolved = result.getOrNull()
                                if (resolved != null && !resolved.isUnresolvedRemoteUri &&
                                    player.currentMediaItemIndex == idx &&
                                    _uiState.value.queue.getOrNull(idx)?.id == target.id &&
                                    shouldResumeAfterRecovery(
                                        userExplicitlyPaused = userExplicitlyPaused,
                                        sameTrack = true,
                                        isPlaying = player.isPlaying
                                    ) &&
                                    !(_uiState.value.isVideoModeActive && _uiState.value.activeVideoUri != null)
                                ) {
                                    updateQueueTrackAt(idx, resolved)
                                    if (idx in 0 until player.mediaItemCount) {
                                        player.replaceMediaItem(idx, toMediaItem(resolved, forceAudioOnly = !_uiState.value.isVideoModeActive))
                                        player.prepare()
                                        player.play()
                                    }
                                } else if (resolved == null &&
                                    _uiState.value.queue.getOrNull(idx)?.id == target.id
                                ) {
                                    val err = result.exceptionOrNull()
                                    val errClass = PlaybackErrorClassifier.classifyThrowable(err)
                                    if (!userExplicitlyPaused &&
                                        errClass.bucket != PlaybackErrorBucket.PERMANENT &&
                                        onlineErrorRecoveryAttempts < MAX_ONLINE_RECOVERY_ATTEMPTS
                                    ) {
                                        onlineErrorRecoveryAttempts++
                                        val retryDelay = RetryPolicy.computeBackoffDelayMs(
                                            attempt = onlineErrorRecoveryAttempts,
                                            baseDelayMs = 800L,
                                            maxDelayMs = 6_000L,
                                            retryAfterMs = errClass.retryAfterMs
                                        )
                                        scheduleOnlineTrackRecovery(
                                            player = player,
                                            track = target,
                                            index = idx,
                                            resumePosMs = 0L,
                                            forceRefresh = true,
                                            delayMs = retryDelay,
                                            expectedGen = trackTransitionGeneration
                                        )
                                    } else {
                                        val errMsg = err?.message
                                            ?.takeIf { it.isNotBlank() && !InnerTubeClient.isBotCheckError(it) }
                                            ?: "Could not load stream for '${target.title}'."
                                        _uiState.value = _uiState.value.copy(
                                            playbackError = errMsg,
                                            requiresGoogleSignIn = false
                                        )
                                    }
                                }
                            } finally {
                                isResolvingActiveTrack = false
                                refreshPlaybackBusyState()
                            }
                        }
                    }
                }
                _positionMs.value = player.currentPosition.coerceAtLeast(0L)
                val prevTrack = _uiState.value.currentTrack
                val artTrackOnly = isTrackArtTrackOnly(current)
                val sameTrack = current?.id != null && current.id == prevTrack?.id
                val inVideoQualitySwap = sameTrack &&
                    swappingVideoQualityTrackId == current?.id &&
                    (System.currentTimeMillis() - swappingVideoQualityAtMs) < 10_000L
                val transitioningUri = mediaItem?.localConfiguration?.uri?.toString()
                val expectedVideoUri = if (current != null) {
                    resolvedVideoUrlById[current.id]
                        ?: _uiState.value.activeVideoUri
                        ?: current.videoStreamUrl?.takeIf { !InnerTubeClient.isWatchPageUrl(it) && it.isNotBlank() }
                } else {
                    null
                }
                val isSwappingSameTrackToVideo = sameTrack &&
                    _uiState.value.isVideoModeActive &&
                    !artTrackOnly &&
                    (
                        inVideoQualitySwap ||
                            reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED ||
                            (!expectedVideoUri.isNullOrBlank() && transitioningUri == expectedVideoUri)
                        )
                val autoStartVideo = !sameTrack && shouldAutoStartVideo(current, artTrackOnly)
                val keepVideoForNext = isSwappingSameTrackToVideo || autoStartVideo
                val nextActiveVideoUri = when {
                    !keepVideoForNext || current == null -> null
                    current.hasDirectVideoContainer -> current.uri
                    else -> expectedVideoUri
                }
                if (!sameTrack) {
                    cancelInFlightTrackWork("media_item_transition")
                    videoQualitiesJob?.cancel()
                    swappingVideoQualityTrackId = null
                    onlineErrorRecoveryAttempts = 0
                    prematureEndRecoveryCount = 0
                    stallRecoveryCount = 0
                    healthyProgressTrackId = current?.id
                    healthyProgressUrl = nextActiveVideoUri ?: current?.uri
                    healthyProgressAnchorPosMs = 0L
                    healthyProgressResetDoneForActive = false
                }
                val nextHistory = if (!sameTrack && prevTrack != null) {
                    (listOf(prevTrack) + _uiState.value.queueHistory.filter { it.id != prevTrack.id && it.id != current?.id })
                        .take(MAX_QUEUE_HISTORY)
                } else {
                    _uiState.value.queueHistory
                }
                val normalizedCurrent = current?.let { c ->
                    val liked = c.id in lastObservedLikedIds || (c.isLiked && lastObservedLikedIds.isEmpty())
                    if (c.isLiked != liked) c.copy(isLiked = liked) else c
                }
                val cachedQualityInfo = if (keepVideoForNext && normalizedCurrent != null && !normalizedCurrent.hasDirectVideoContainer && nextActiveVideoUri != null) {
                    if (sameTrack && (_uiState.value.activeVideoHeightPx > 0 || !_uiState.value.activeVideoQualityLabel.isNullOrBlank())) {
                        _uiState.value.activeVideoHeightPx to _uiState.value.activeVideoQualityLabel
                    } else {
                        streamingVideoQualityPeek?.invoke(normalizedCurrent)
                    }
                } else {
                    null
                }
                _uiState.value = _uiState.value.copy(
                    currentTrack = normalizedCurrent,
                    currentIndex = idx,
                    durationMs = normalizedCurrent?.durationMs ?: player.duration.coerceAtLeast(0L),
                    isVideoModeActive = keepVideoForNext,
                    isLoadingVideo = keepVideoForNext && nextActiveVideoUri == null,
                    activeVideoUri = nextActiveVideoUri,
                    availableVideoQualities = if (keepVideoForNext && sameTrack) _uiState.value.availableVideoQualities else emptyList(),
                    isLoadingVideoQualities = if (keepVideoForNext && sameTrack) _uiState.value.isLoadingVideoQualities else false,
                    activeVideoHeightPx = cachedQualityInfo?.first ?: 0,
                    activeVideoQualityLabel = cachedQualityInfo?.second,
                    isAutoVideoQuality = if (keepVideoForNext && sameTrack) _uiState.value.isAutoVideoQuality else true,
                    queueHistory = nextHistory,
                    isCurrentTrackArtTrackOnly = artTrackOnly,
                    playbackError = null,
                    requiresGoogleSignIn = false
                )
                if (current != null) {
                    if (keepVideoForNext && !current.hasDirectVideoContainer) {
                        if (nextActiveVideoUri == null) {
                            resolveAndSwitchToVideo(
                                track = current,
                                index = idx,
                                forceRefresh = false,
                                fallbackToAudioOnFailure = autoStartVideo,
                                silentFallback = autoStartVideo
                            )
                        } else if (!sameTrack || _uiState.value.availableVideoQualities.isEmpty()) {
                            loadAvailableVideoQualities(current, forceRefresh = false)
                        }
                    }
                    recordPlayedTrackAsync(current)
                    handleDacLeadInAndPipeline(current, _uiState.value.queue, idx)
                    scheduleLookahead(idx, delayMs = 600L)
                    if (prefs.crossfadeSeconds > 0 &&
                        reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                        current.id != lastCrossfadeInTrackId
                    ) {
                        lastCrossfadeInTrackId = current.id
                        animateControllerVolume(
                            from = 0f,
                            to = targetEffectiveVolume(),
                            durationMs = (prefs.crossfadeSeconds * 1000L).coerceAtMost(2500L)
                        )
                    }
                }
                updateBufferingStateAndWatchdog(player)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    consecutiveFailureCount = 0
                    stallRecoveryCount = 0
                    onlineErrorRecoveryAttempts = 0
                    val idx = player.currentMediaItemIndex
                    if (idx in _uiState.value.queue.indices) {
                        scheduleLookahead(idx, delayMs = 450L)
                    }
                }
                updateBufferingStateAndWatchdog(player)
                syncPlaybackUiState(player)
                if (playbackState == Player.STATE_ENDED) {
                    val idx = player.currentMediaItemIndex
                    val activeTrack = _uiState.value.queue.getOrNull(idx) ?: _uiState.value.currentTrack
                    val curPos = player.currentPosition.coerceAtLeast(0L)
                    val expectedDur = maxOf(
                        player.duration.coerceAtLeast(0L),
                        activeTrack?.durationMs ?: 0L
                    )
                    val hasResolver = streamingResultResolver != null || streamingUriResolver != null
                    if (activeTrack != null &&
                        hasResolver &&
                        !userExplicitlyPaused &&
                        prematureEndRecoveryCount < MAX_PREMATURE_END_RECOVERIES &&
                        isPrematureRemoteEnd(isRemoteTrack(activeTrack), curPos, expectedDur)
                    ) {
                        prematureEndRecoveryCount++
                        logger.log(
                            "Playback",
                            "Detected premature end for '${activeTrack.title}' at ${curPos}ms/${expectedDur}ms; recovering stream"
                        )
                        scheduleOnlineTrackRecovery(
                            player = player,
                            track = activeTrack,
                            index = idx,
                            resumePosMs = curPos,
                            forceRefresh = true,
                            delayMs = 250L,
                            expectedGen = trackTransitionGeneration
                        )
                        return
                    }
                    if (prefs.autoplayMode != AutoplayMode.OFF || prefs.continueToNextAlbum) {
                        triggerAutoplay()
                    }
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) {
                    userExplicitlyPaused = false
                } else if (
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM
                ) {
                    userExplicitlyPaused = true
                }
                updateBufferingStateAndWatchdog(player)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width <= 0 || videoSize.height <= 0) return
                val current = _uiState.value.currentTrack ?: return
                if (!YouTubeVideoSearchHelper.isLikelySquareArtTrackVideo(videoSize.width, videoSize.height)) {
                    if (_uiState.value.isVideoModeActive || current.hasDirectVideoContainer) {
                        artTrackOnlyVideoIds.remove(current.id)
                        onTrackVideoAvailabilityDetected?.invoke(current, true)
                    }
                    return
                }
                if (!current.hasDirectVideoContainer && !_uiState.value.isVideoModeActive) return
                artTrackOnlyVideoIds.add(current.id)
                onTrackVideoAvailabilityDetected?.invoke(current, false)
                resolvedVideoUrlById.remove(current.id)
                val wasVideoActive = _uiState.value.isVideoModeActive
                val normalizedTrack = if (current.codec == AudioCodec.WEBM || current.codec == AudioCodec.OPUS) {
                    val base = current.fileName.substringBeforeLast('.', current.title.take(40)).ifBlank { current.title.take(40) }
                    val opusTrack = current.copy(codec = AudioCodec.OPUS, fileName = "$base.opus", videoStreamUrl = null)
                    updateQueueTrackAt(_uiState.value.currentIndex, opusTrack)
                    opusTrack
                } else {
                    current
                }
                if (wasVideoActive && !current.hasDirectVideoContainer) {
                    fallBackVideoToAudio(
                        track = normalizedTrack,
                        index = _uiState.value.currentIndex,
                        resumePosMs = player.currentPosition.coerceAtLeast(0L),
                        message = "Album cover only — no music video available."
                    )
                    _uiState.value = _uiState.value.copy(
                        currentTrack = normalizedTrack,
                        isCurrentTrackArtTrackOnly = true
                    )
                } else {
                    _uiState.value = _uiState.value.copy(
                        currentTrack = normalizedTrack,
                        isVideoModeActive = false,
                        isLoadingVideo = false,
                        activeVideoUri = null,
                        availableVideoQualities = emptyList(),
                        isLoadingVideoQualities = false,
                        activeVideoHeightPx = 0,
                        activeVideoQualityLabel = null,
                        isCurrentTrackArtTrackOnly = true,
                        playbackError = if (wasVideoActive) "Album cover only — no music video available." else _uiState.value.playbackError
                    )
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val errorGen = trackTransitionGeneration
                val classification = PlaybackErrorClassifier.classifyThrowable(error)
                val remainingBufferMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L)
                logger.log(
                    "Playback",
                    "Player error: ${error.errorCodeName} bucket=${classification.bucket} " +
                        "http=${classification.httpStatus ?: -1} bufferMs=$remainingBufferMs - ${error.message}"
                )
                bufferingWatchdogJob?.cancel()
                activeRetryJob?.cancel(CancellationException("superseded_by_new_error"))
                activeRetryJob = null
                isBufferingActiveTrack = false
                refreshPlaybackBusyState()

                val idx = player.currentMediaItemIndex
                val current = _uiState.value.queue.getOrNull(idx)
                val resumePositionMs = player.currentPosition.coerceAtLeast(0L)

                // If Video Mode failed on a resolved video stream, classify the error per (trackId, videoUrl):
                // retry transient drops, refresh 403/expired URLs 1-2 times, and fall back to audio only when exhausted.
                val failedVideoUri = _uiState.value.activeVideoUri
                val isRecentQualitySwap = current != null &&
                    swappingVideoQualityTrackId == current.id &&
                    (System.currentTimeMillis() - swappingVideoQualityAtMs) < 10_000L
                if (current != null &&
                    (_uiState.value.isVideoModeActive || isRecentQualitySwap) &&
                    !current.hasDirectVideoContainer &&
                    (streamingVideoByHeightResolver != null || streamingVideoResolver != null)
                ) {
                    val activeHeight = selectedVideoHeightById[current.id] ?: _uiState.value.activeVideoHeightPx
                    val videoKeyUrl = failedVideoUri ?: current.videoStreamUrl ?: current.uri
                    val vDecision = videoSourceStateMachine.decideAction(
                        trackId = current.id,
                        sourceUrl = videoKeyUrl,
                        classification = classification,
                        remainingBufferMs = remainingBufferMs,
                        eventLogger = eventLogger
                    )
                    swappingVideoQualityTrackId = null
                    when (vDecision) {
                        is RecoveryDecision.ContinueFromBuffer -> {
                            return
                        }
                        is RecoveryDecision.RetrySameUrl -> {
                            activeRetryJob = scope.launch {
                                delay(vDecision.delayMs)
                                if (errorGen != trackTransitionGeneration) return@launch
                                if (player.currentMediaItemIndex == idx &&
                                    shouldResumeAfterRecovery(
                                        userExplicitlyPaused = userExplicitlyPaused,
                                        sameTrack = _uiState.value.queue.getOrNull(idx)?.id == current.id,
                                        isPlaying = player.isPlaying
                                    )
                                ) {
                                    player.seekTo(idx, resumePositionMs)
                                    player.prepare()
                                    player.play()
                                }
                            }
                            return
                        }
                        is RecoveryDecision.RefreshUrl -> {
                            resolvedVideoUrlById.remove(current.id)
                            val retryHeight = if (vDecision.attempt <= 1 && activeHeight > 0) activeHeight else 0
                            if (retryHeight == 0) {
                                selectedVideoHeightById.remove(current.id)
                                _uiState.value = _uiState.value.copy(isAutoVideoQuality = true)
                            } else {
                                selectedVideoHeightById[current.id] = retryHeight
                            }
                            resolveAndSwitchToVideo(
                                track = current,
                                index = idx,
                                forceRefresh = true,
                                fallbackToAudioOnFailure = true,
                                preferredHeightPx = retryHeight
                            )
                            return
                        }
                        is RecoveryDecision.CooldownAndSwitch -> {
                            if (!failedVideoUri.isNullOrBlank()) {
                                notifyVideoStreamCooldown(
                                    track = current,
                                    failedUrl = failedVideoUri,
                                    ttlMs = vDecision.ttlMs,
                                    httpStatus = vDecision.httpStatus,
                                    reason = vDecision.reason
                                )
                            }
                            resolvedVideoUrlById.remove(current.id)
                            eventLogger.logFallbackUsed(
                                trackId = current.id,
                                source = "audio_only",
                                httpStatus = vDecision.httpStatus,
                                remainingBufferMs = remainingBufferMs,
                                reason = vDecision.reason
                            )
                            fallBackVideoToAudio(current, idx, resumePositionMs, "Video stream interrupted — switched to audio only.")
                            return
                        }
                    }
                }

                val hasResolver = streamingResultResolver != null || streamingUriResolver != null
                val isUnresolvedRemote = current != null && current.isUnresolvedRemoteUri
                val isResolvableRemote = current != null &&
                    (current.id.startsWith("ytm_") || current.isOpenMusicTrack || isUnresolvedRemote)

                if (current != null && !isUnresolvedRemote) {
                    val decision = sourceStateMachine.decideAction(
                        trackId = current.id,
                        sourceUrl = current.uri,
                        classification = classification,
                        remainingBufferMs = remainingBufferMs,
                        eventLogger = eventLogger
                    )
                    when (decision) {
                        is RecoveryDecision.ContinueFromBuffer -> {
                            // Still have buffered audio; avoid surfacing a stall or triggering fallback.
                            return
                        }
                        is RecoveryDecision.RetrySameUrl -> {
                            activeRetryJob = scope.launch {
                                try {
                                    delay(decision.delayMs)
                                    ensureActive()
                                    if (errorGen != trackTransitionGeneration) return@launch
                                    if (player.currentMediaItemIndex == idx &&
                                        shouldResumeAfterRecovery(
                                            userExplicitlyPaused = userExplicitlyPaused,
                                            sameTrack = _uiState.value.queue.getOrNull(idx)?.id == current.id,
                                            isPlaying = player.isPlaying
                                        )
                                    ) {
                                        player.seekTo(idx, resumePositionMs)
                                        player.prepare()
                                        player.play()
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                }
                            }
                            return
                        }
                        is RecoveryDecision.RefreshUrl -> {
                            if (isResolvableRemote && hasResolver) {
                                _uiState.value = _uiState.value.copy(
                                    playbackError = null,
                                    requiresGoogleSignIn = false
                                )
                                activeRetryJob = scope.launch {
                                    try {
                                        if (errorGen != trackTransitionGeneration ||
                                            player.currentMediaItemIndex != idx ||
                                            !shouldResumeAfterRecovery(
                                                userExplicitlyPaused = userExplicitlyPaused,
                                                sameTrack = _uiState.value.queue.getOrNull(idx)?.id == current.id,
                                                isPlaying = player.isPlaying
                                            )
                                        ) {
                                            return@launch
                                        }
                                        isResolvingActiveTrack = true
                                        refreshPlaybackBusyState()
                                        val result = try {
                                            resolveTrackResult(current, true)
                                        } finally {
                                            isResolvingActiveTrack = false
                                            refreshPlaybackBusyState()
                                        }
                                        ensureActive()
                                        if (errorGen != trackTransitionGeneration ||
                                            _uiState.value.queue.getOrNull(idx)?.id != current.id
                                        ) {
                                            return@launch
                                        }
                                        val refreshed = result.getOrNull()
                                        if (refreshed != null && !refreshed.isUnresolvedRemoteUri) {
                                            if (idx in 0 until player.mediaItemCount &&
                                                player.currentMediaItemIndex == idx &&
                                                shouldResumeAfterRecovery(
                                                    userExplicitlyPaused = userExplicitlyPaused,
                                                    sameTrack = true,
                                                    isPlaying = player.isPlaying
                                                )
                                            ) {
                                                updateQueueTrackAt(idx, refreshed)
                                                player.replaceMediaItem(idx, toMediaItem(refreshed))
                                                if (resumePositionMs > 1_500L) {
                                                    player.seekTo(idx, resumePositionMs)
                                                }
                                                player.prepare()
                                                player.play()
                                            }
                                            _uiState.value = _uiState.value.copy(playbackError = null, requiresGoogleSignIn = false)
                                            return@launch
                                        }
                                        val err = result.exceptionOrNull()
                                        val refreshClass = PlaybackErrorClassifier.classifyThrowable(err)
                                        if (!userExplicitlyPaused && onlineErrorRecoveryAttempts < MAX_ONLINE_RECOVERY_ATTEMPTS) {
                                            onlineErrorRecoveryAttempts++
                                            val retryDelay = RetryPolicy.computeBackoffDelayMs(
                                                attempt = onlineErrorRecoveryAttempts,
                                                baseDelayMs = 800L,
                                                maxDelayMs = 6_000L,
                                                retryAfterMs = refreshClass.retryAfterMs
                                            )
                                            eventLogger.logRetry(
                                                trackId = current.id,
                                                url = current.uri,
                                                httpStatus = refreshClass.httpStatus,
                                                attempt = onlineErrorRecoveryAttempts,
                                                remainingBufferMs = remainingBufferMs,
                                                delayMs = retryDelay,
                                                reason = "online_refresh_retry_${refreshClass.reason}"
                                            )
                                            scheduleOnlineTrackRecovery(
                                                player = player,
                                                track = current,
                                                index = idx,
                                                resumePosMs = resumePositionMs,
                                                forceRefresh = true,
                                                delayMs = retryDelay,
                                                expectedGen = errorGen
                                            )
                                            return@launch
                                        }
                                        if (refreshClass.bucket == PlaybackErrorBucket.PERMANENT ||
                                            sourceStateMachine.hasExhaustedRetries(current.id, current.uri)
                                        ) {
                                            val cooldownUntil = sourceStateMachine.markCooldownExplicit(
                                                trackId = current.id,
                                                sourceUrl = current.uri,
                                                httpStatus = refreshClass.httpStatus,
                                                remainingBufferMs = remainingBufferMs,
                                                reason = "refresh_failed_${refreshClass.reason}",
                                                eventLogger = eventLogger
                                            )
                                            val ttl = (cooldownUntil - System.currentTimeMillis()).coerceAtLeast(MIN_COOLDOWN_TTL_MS)
                                            notifyStreamCooldown(current, current.uri, ttl, refreshClass.httpStatus, refreshClass.reason)
                                        }
                                        val rawMsg = err?.message?.takeIf { it.isNotBlank() && !InnerTubeClient.isBotCheckError(it) }
                                        val msg = rawMsg ?: if (current.isOpenMusicTrack) {
                                            "Unable to stream '${current.title}' from ${current.onlineSourceDisplayName ?: "online source"}."
                                        } else {
                                            "Stream interrupted for '${current.title}' — tap play to retry."
                                        }
                                        eventLogger.logFallbackUsed(
                                            trackId = current.id,
                                            source = "pause_keep_track",
                                            httpStatus = refreshClass.httpStatus,
                                            remainingBufferMs = remainingBufferMs,
                                            reason = refreshClass.reason
                                        )
                                        fallbackAfterPlayerError(
                                            player = player,
                                            reason = msg,
                                            requiresSignIn = false,
                                            autoAdvance = shouldAutoAdvanceOnPlaybackError(isRemoteTrack = true)
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    }
                                }
                                return
                            }
                        }
                        is RecoveryDecision.CooldownAndSwitch -> {
                            notifyStreamCooldown(
                                track = current,
                                failedUrl = current.uri,
                                ttlMs = decision.ttlMs,
                                httpStatus = decision.httpStatus,
                                reason = decision.reason
                            )
                            if (isResolvableRemote && hasResolver) {
                                _uiState.value = _uiState.value.copy(
                                    playbackError = null,
                                    requiresGoogleSignIn = false
                                )
                                activeRetryJob = scope.launch {
                                    try {
                                        if (errorGen != trackTransitionGeneration ||
                                            player.currentMediaItemIndex != idx ||
                                            !shouldResumeAfterRecovery(
                                                userExplicitlyPaused = userExplicitlyPaused,
                                                sameTrack = _uiState.value.queue.getOrNull(idx)?.id == current.id,
                                                isPlaying = player.isPlaying
                                            )
                                        ) {
                                            return@launch
                                        }
                                        isResolvingActiveTrack = true
                                        refreshPlaybackBusyState()
                                        val result = try {
                                            resolveTrackResult(current, true)
                                        } finally {
                                            isResolvingActiveTrack = false
                                            refreshPlaybackBusyState()
                                        }
                                        ensureActive()
                                        if (errorGen != trackTransitionGeneration ||
                                            _uiState.value.queue.getOrNull(idx)?.id != current.id
                                        ) {
                                            return@launch
                                        }
                                        val alternate = result.getOrNull()
                                        if (alternate != null &&
                                            !alternate.isUnresolvedRemoteUri &&
                                            !sourceStateMachine.isInCooldown(current.id, alternate.uri)
                                        ) {
                                            if (idx in 0 until player.mediaItemCount &&
                                                player.currentMediaItemIndex == idx &&
                                                shouldResumeAfterRecovery(
                                                    userExplicitlyPaused = userExplicitlyPaused,
                                                    sameTrack = true,
                                                    isPlaying = player.isPlaying
                                                )
                                            ) {
                                                updateQueueTrackAt(idx, alternate)
                                                player.replaceMediaItem(idx, toMediaItem(alternate))
                                                if (resumePositionMs > 1_500L) {
                                                    player.seekTo(idx, resumePositionMs)
                                                }
                                                player.prepare()
                                                player.play()
                                            }
                                            _uiState.value = _uiState.value.copy(playbackError = null, requiresGoogleSignIn = false)
                                            return@launch
                                        }
                                        if (!userExplicitlyPaused && onlineErrorRecoveryAttempts < MAX_ONLINE_RECOVERY_ATTEMPTS) {
                                            onlineErrorRecoveryAttempts++
                                            val retryDelay = RetryPolicy.computeBackoffDelayMs(
                                                attempt = onlineErrorRecoveryAttempts,
                                                baseDelayMs = 1_000L,
                                                maxDelayMs = 8_000L
                                            )
                                            scheduleOnlineTrackRecovery(
                                                player = player,
                                                track = current,
                                                index = idx,
                                                resumePosMs = resumePositionMs,
                                                forceRefresh = true,
                                                delayMs = retryDelay,
                                                expectedGen = errorGen
                                            )
                                            return@launch
                                        }
                                        val err = result.exceptionOrNull()
                                        val rawMsg = err?.message?.takeIf { it.isNotBlank() && !InnerTubeClient.isBotCheckError(it) }
                                        val msg = rawMsg ?: if (current.isOpenMusicTrack) {
                                            "Unable to stream '${current.title}' from ${current.onlineSourceDisplayName ?: "online source"}."
                                        } else {
                                            "Stream interrupted for '${current.title}' — tap play to retry."
                                        }
                                        eventLogger.logFallbackUsed(
                                            trackId = current.id,
                                            source = "pause_keep_track",
                                            httpStatus = decision.httpStatus,
                                            remainingBufferMs = remainingBufferMs,
                                            reason = decision.reason
                                        )
                                        fallbackAfterPlayerError(
                                            player = player,
                                            reason = msg,
                                            requiresSignIn = false,
                                            autoAdvance = shouldAutoAdvanceOnPlaybackError(isRemoteTrack = true)
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    }
                                }
                                return
                            }
                        }
                    }
                } else if (isUnresolvedRemote && hasResolver) {
                    if (seekResolveJob?.isActive == true) {
                        // Avoid racing a second concurrent resolve against onMediaItemTransition.
                        return
                    }
                    activeRetryJob = scope.launch {
                        try {
                            if (errorGen != trackTransitionGeneration ||
                                player.currentMediaItemIndex != idx ||
                                _uiState.value.queue.getOrNull(idx)?.id != current.id
                            ) {
                                return@launch
                            }
                            isResolvingActiveTrack = true
                            refreshPlaybackBusyState()
                            val result = try {
                                resolveTrackResult(current, false)
                            } finally {
                                isResolvingActiveTrack = false
                                refreshPlaybackBusyState()
                            }
                            ensureActive()
                            if (errorGen != trackTransitionGeneration ||
                                _uiState.value.queue.getOrNull(idx)?.id != current.id
                            ) {
                                return@launch
                            }
                            val resolved = result.getOrNull()
                            if (resolved != null && !resolved.isUnresolvedRemoteUri) {
                                if (idx in 0 until player.mediaItemCount &&
                                    player.currentMediaItemIndex == idx &&
                                    shouldResumeAfterRecovery(
                                        userExplicitlyPaused = userExplicitlyPaused,
                                        sameTrack = true,
                                        isPlaying = player.isPlaying
                                    )
                                ) {
                                    updateQueueTrackAt(idx, resolved)
                                    player.replaceMediaItem(idx, toMediaItem(resolved))
                                    player.prepare()
                                    player.play()
                                }
                                _uiState.value = _uiState.value.copy(playbackError = null, requiresGoogleSignIn = false)
                                return@launch
                            }
                            if (!userExplicitlyPaused && onlineErrorRecoveryAttempts < MAX_ONLINE_RECOVERY_ATTEMPTS) {
                                onlineErrorRecoveryAttempts++
                                val retryDelay = RetryPolicy.computeBackoffDelayMs(
                                    attempt = onlineErrorRecoveryAttempts,
                                    baseDelayMs = 800L,
                                    maxDelayMs = 6_000L
                                )
                                scheduleOnlineTrackRecovery(
                                    player = player,
                                    track = current,
                                    index = idx,
                                    resumePosMs = 0L,
                                    forceRefresh = true,
                                    delayMs = retryDelay,
                                    expectedGen = errorGen
                                )
                                return@launch
                            }
                            val err = result.exceptionOrNull()
                            val rawMsg = err?.message?.takeIf { it.isNotBlank() && !InnerTubeClient.isBotCheckError(it) }
                            val msg = rawMsg ?: "Could not load audio stream for '${current.title}'"
                            fallbackAfterPlayerError(
                                player = player,
                                reason = msg,
                                requiresSignIn = false,
                                autoAdvance = shouldAutoAdvanceOnPlaybackError(isRemoteTrack = true)
                            )
                        } catch (e: CancellationException) {
                            throw e
                        }
                    }
                    return
                }

                val fallbackMsg = if (current?.isOpenMusicTrack == true) {
                    "Unable to stream '${current.title}' from ${current.onlineSourceDisplayName ?: "online source"} (${error.errorCodeName})."
                } else {
                    "Unable to play '${current?.title ?: "track"}' (${error.errorCodeName})"
                }
                fallbackAfterPlayerError(
                    player = player,
                    reason = fallbackMsg,
                    autoAdvance = shouldAutoAdvanceOnPlaybackError(
                        isRemoteTrack = isResolvableRemote || isRemoteTrack(current)
                    )
                )
            }
        })
    }

    private fun updateBufferingStateAndWatchdog(player: Player) {
        val idx = player.currentMediaItemIndex
        val current = _uiState.value.queue.getOrNull(idx) ?: _uiState.value.currentTrack
        val activeBuffering = player.playbackState == Player.STATE_BUFFERING &&
            player.playWhenReady &&
            isRemoteTrack(current) &&
            !isResolvingActiveTrack
        isBufferingActiveTrack = activeBuffering
        refreshPlaybackBusyState()

        if (!activeBuffering) {
            bufferingWatchdogJob?.cancel()
            bufferingWatchdogJob = null
            return
        }
        if (bufferingWatchdogJob?.isActive == true || current == null) return
        val trackId = current.id
        val watchdogGen = trackTransitionGeneration
        bufferingWatchdogJob = scope.launch {
            val startPos = player.currentPosition.coerceAtLeast(0L)
            var lastBuffered = player.bufferedPosition.coerceAtLeast(0L)
            var progressExtensions = 0
            var watchdogRefreshAttempts = 0
            val waitMs = if (startPos < 1_000L) 10_000L else 12_000L

            while (true) {
                delay(waitMs)
                ensureActive()
                if (watchdogGen != trackTransitionGeneration || userExplicitlyPaused) return@launch
                val latest = _uiState.value.queue.getOrNull(idx)
                if (player.playbackState != Player.STATE_BUFFERING ||
                    player.currentMediaItemIndex != idx ||
                    latest?.id != trackId
                ) {
                    return@launch
                }
                val curPos = player.currentPosition.coerceAtLeast(0L)
                if (curPos > startPos + 300L) {
                    return@launch
                }
                val curBuffered = player.bufferedPosition.coerceAtLeast(0L)
                val remainingBufferMs = (curBuffered - curPos).coerceAtLeast(0L)
                // Keep playing from existing buffer during brief stalls; do not wipe buffered bytes
                // with seekTo/prepare while data is still arriving from the CDN.
                if (remainingBufferMs > 800L && progressExtensions < 10) {
                    progressExtensions++
                    continue
                }
                if (curBuffered > lastBuffered + 128L && progressExtensions < 10) {
                    lastBuffered = curBuffered
                    progressExtensions++
                    continue
                }
                if (!latest.isUnresolvedRemoteUri) {
                    val decision = sourceStateMachine.decideAction(
                        trackId = latest.id,
                        sourceUrl = latest.uri,
                        classification = ErrorClassification(
                            bucket = PlaybackErrorBucket.TRANSIENT,
                            reason = "empty_buffer_stall"
                        ),
                        remainingBufferMs = remainingBufferMs,
                        eventLogger = eventLogger
                    )
                    if (decision is RecoveryDecision.RetrySameUrl) {
                        stallRecoveryCount++
                        delay(decision.delayMs)
                        ensureActive()
                        if (watchdogGen != trackTransitionGeneration ||
                            userExplicitlyPaused ||
                            player.currentMediaItemIndex != idx ||
                            _uiState.value.queue.getOrNull(idx)?.id != trackId
                        ) {
                            return@launch
                        }
                        player.seekTo(idx, curPos)
                        player.prepare()
                        player.play()
                        continue
                    }
                }
                if (watchdogRefreshAttempts < MAX_WATCHDOG_REFRESH_ATTEMPTS &&
                    _uiState.value.isVideoModeActive &&
                    !latest.hasDirectVideoContainer &&
                    !_uiState.value.activeVideoUri.isNullOrBlank() &&
                    (streamingVideoByHeightResolver != null || streamingVideoResolver != null)
                ) {
                    watchdogRefreshAttempts++
                    stallRecoveryCount = watchdogRefreshAttempts
                    val stalledVideoUri = _uiState.value.activeVideoUri!!
                    eventLogger.logUrlRefresh(
                        trackId = latest.id,
                        url = stalledVideoUri,
                        httpStatus = null,
                        attempt = watchdogRefreshAttempts,
                        remainingBufferMs = remainingBufferMs,
                        reason = "video_buffer_stall"
                    )
                    resolvedVideoUrlById.remove(latest.id)
                    selectedVideoHeightById.remove(latest.id)
                    resolveAndSwitchToVideo(
                        track = latest,
                        index = idx,
                        forceRefresh = true,
                        fallbackToAudioOnFailure = true,
                        preferredHeightPx = 0
                    )
                    return@launch
                }
                if (watchdogRefreshAttempts < MAX_WATCHDOG_REFRESH_ATTEMPTS &&
                    (latest.id.startsWith("ytm_") || latest.isOpenMusicTrack) &&
                    (streamingResultResolver != null || streamingUriResolver != null)
                ) {
                    watchdogRefreshAttempts++
                    stallRecoveryCount = watchdogRefreshAttempts
                    eventLogger.logUrlRefresh(
                        trackId = latest.id,
                        url = latest.uri,
                        httpStatus = null,
                        attempt = watchdogRefreshAttempts,
                        remainingBufferMs = remainingBufferMs,
                        reason = "audio_buffer_stall"
                    )
                    isResolvingActiveTrack = true
                    refreshPlaybackBusyState()
                    val refreshed = try {
                        resolveTrackResult(latest, true).getOrNull()
                    } finally {
                        isResolvingActiveTrack = false
                        refreshPlaybackBusyState()
                    }
                    ensureActive()
                    if (watchdogGen != trackTransitionGeneration || userExplicitlyPaused) return@launch
                    if (refreshed != null &&
                        !refreshed.isUnresolvedRemoteUri &&
                        player.currentMediaItemIndex == idx &&
                        shouldResumeAfterRecovery(
                            userExplicitlyPaused = userExplicitlyPaused,
                            sameTrack = _uiState.value.queue.getOrNull(idx)?.id == trackId,
                            isPlaying = player.isPlaying
                        )
                    ) {
                        val shouldSwap = shouldReplaceWithRefreshedUrl(
                            currentUrl = latest.uri,
                            refreshedUrl = refreshed.uri
                        ) || remainingBufferMs <= 0L
                        if (shouldSwap) {
                            updateQueueTrackAt(idx, refreshed)
                            if (idx in 0 until player.mediaItemCount) {
                                player.replaceMediaItem(idx, toMediaItem(refreshed))
                                if (curPos > 1_500L) {
                                    player.seekTo(idx, curPos)
                                }
                                player.prepare()
                                player.play()
                            }
                        }
                        // Keep watching in case the refreshed URL also stalls.
                        continue
                    }
                    // Refresh failed transiently; wait briefly and retry instead of freezing forever.
                    delay(RetryPolicy.computeBackoffDelayMs(attempt = watchdogRefreshAttempts, baseDelayMs = 1_500L, maxDelayMs = 6_000L))
                    continue
                }
                return@launch
            }
        }
    }

    private fun scheduleOnlineTrackRecovery(
        player: Player,
        track: Track,
        index: Int,
        resumePosMs: Long,
        forceRefresh: Boolean,
        delayMs: Long,
        expectedGen: Long
    ) {
        activeRetryJob?.cancel(CancellationException("superseded_by_online_recovery"))
        activeRetryJob = scope.launch {
            try {
                if (delayMs > 0L) delay(delayMs)
                ensureActive()
                if (expectedGen != trackTransitionGeneration ||
                    userExplicitlyPaused ||
                    player.currentMediaItemIndex != index ||
                    _uiState.value.queue.getOrNull(index)?.id != track.id
                ) {
                    return@launch
                }
                isResolvingActiveTrack = true
                refreshPlaybackBusyState()
                val result = try {
                    resolveTrackResult(track, forceRefresh)
                } finally {
                    isResolvingActiveTrack = false
                    refreshPlaybackBusyState()
                }
                ensureActive()
                if (expectedGen != trackTransitionGeneration ||
                    _uiState.value.queue.getOrNull(index)?.id != track.id
                ) {
                    return@launch
                }
                val refreshed = result.getOrNull()
                if (refreshed != null && !refreshed.isUnresolvedRemoteUri) {
                    if (index in 0 until player.mediaItemCount &&
                        player.currentMediaItemIndex == index &&
                        shouldResumeAfterRecovery(
                            userExplicitlyPaused = userExplicitlyPaused,
                            sameTrack = true,
                            isPlaying = player.isPlaying
                        )
                    ) {
                        updateQueueTrackAt(index, refreshed)
                        player.replaceMediaItem(index, toMediaItem(refreshed))
                        if (resumePosMs > 1_500L) {
                            player.seekTo(index, resumePosMs)
                        }
                        player.prepare()
                        player.play()
                    }
                    _uiState.value = _uiState.value.copy(playbackError = null, requiresGoogleSignIn = false)
                    return@launch
                }
                if (!userExplicitlyPaused && onlineErrorRecoveryAttempts < MAX_ONLINE_RECOVERY_ATTEMPTS) {
                    onlineErrorRecoveryAttempts++
                    val errClass = PlaybackErrorClassifier.classifyThrowable(result.exceptionOrNull())
                    val nextDelay = RetryPolicy.computeBackoffDelayMs(
                        attempt = onlineErrorRecoveryAttempts,
                        baseDelayMs = 1_000L,
                        maxDelayMs = 8_000L,
                        retryAfterMs = errClass.retryAfterMs
                    )
                    scheduleOnlineTrackRecovery(
                        player = player,
                        track = track,
                        index = index,
                        resumePosMs = resumePosMs,
                        forceRefresh = true,
                        delayMs = nextDelay,
                        expectedGen = expectedGen
                    )
                    return@launch
                }
                val errMsg = result.exceptionOrNull()?.message
                    ?.takeIf { it.isNotBlank() && !InnerTubeClient.isBotCheckError(it) }
                    ?: "Stream interrupted for '${track.title}' — tap play to retry."
                fallbackAfterPlayerError(
                    player = player,
                    reason = errMsg,
                    requiresSignIn = false,
                    autoAdvance = shouldAutoAdvanceOnPlaybackError(isRemoteTrack = true)
                )
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    private fun refreshActiveTrackPreservingPosition(
        ctrl: MediaController,
        index: Int,
        track: Track,
        resumePosMs: Long,
        resumePlayback: Boolean
    ) {
        if (streamingResultResolver == null && streamingUriResolver == null) return
        val expectedGen = trackTransitionGeneration
        lastProactiveRefreshTrackId = track.id
        lastProactiveRefreshAtMs = System.currentTimeMillis()
        proactiveRefreshJob?.cancel(CancellationException("superseded_proactive_refresh"))
        proactiveRefreshJob = scope.launch {
            try {
                isResolvingActiveTrack = true
                refreshPlaybackBusyState()
                val refreshed = try {
                    resolveTrackResult(track, true).getOrNull()
                } finally {
                    isResolvingActiveTrack = false
                    refreshPlaybackBusyState()
                }
                ensureActive()
                if (expectedGen != trackTransitionGeneration ||
                    _uiState.value.queue.getOrNull(index)?.id != track.id
                ) {
                    return@launch
                }
                if (refreshed != null &&
                    !refreshed.isUnresolvedRemoteUri &&
                    shouldReplaceWithRefreshedUrl(currentUrl = track.uri, refreshedUrl = refreshed.uri) &&
                    index in 0 until ctrl.mediaItemCount &&
                    ctrl.currentMediaItemIndex == index
                ) {
                    val livePos = ctrl.currentPosition.coerceAtLeast(resumePosMs)
                    val shouldPlay = resumePlayback && !userExplicitlyPaused
                    updateQueueTrackAt(index, refreshed)
                    ctrl.replaceMediaItem(index, toMediaItem(refreshed, forceAudioOnly = !_uiState.value.isVideoModeActive))
                    if (livePos > 500L) {
                        ctrl.seekTo(index, livePos)
                    }
                    ctrl.prepare()
                    if (shouldPlay) {
                        ctrl.volume = targetEffectiveVolume()
                        ctrl.play()
                    }
                    _uiState.value = _uiState.value.copy(playbackError = null, requiresGoogleSignIn = false)
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    private fun fallbackAfterPlayerError(
        player: Player,
        reason: String = "Playback error. Advancing if available...",
        requiresSignIn: Boolean = false,
        autoAdvance: Boolean = true
    ) {
        consecutiveFailureCount++
        _uiState.value = _uiState.value.copy(
            playbackError = reason,
            requiresGoogleSignIn = requiresSignIn
        )
        if (_partyState.value.isActive) {
            _partyState.value = _partyState.value.copy(
                lastError = "Recovered party queue after stream interruption",
                statusNote = "Active • Auto-recovered"
            )
        }
        if (autoAdvance && !requiresSignIn && consecutiveFailureCount < 2 && player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
            player.prepare()
            player.play()
        } else {
            player.pause()
        }
    }

    private fun handleDacLeadInAndPipeline(current: Track, queue: List<Track>, idx: Int) {
        val upcoming = if (idx + 1 < queue.size) queue.subList(idx + 1, queue.size) else emptyList()
        val rateChanged = audioPipeline.planPath(current, upcoming, prefs)
        if (rateChanged && prefs.leadInSilenceMs > 0) {
            leadInJob?.cancel()
            leadInJob = scope.launch {
                val ctrl = controller ?: return@launch
                if (volumeFadeJob?.isActive != true) {
                    ctrl.volume = 0f
                }
                delay(prefs.leadInSilenceMs.toLong())
                if (volumeFadeJob?.isActive != true) {
                    ctrl.volume = targetEffectiveVolume()
                }
                audioPipeline.clearLeadInFlag()
            }
        }
    }

    private fun updatePipelineForCurrent() {
        val state = _uiState.value
        val upcoming = if (state.currentIndex >= 0 && state.currentIndex + 1 < state.queue.size) {
            state.queue.subList(state.currentIndex + 1, state.queue.size)
        } else emptyList()
        audioPipeline.planPath(state.currentTrack, upcoming, prefs)
    }

    fun playTrack(track: Track, contextQueue: List<Track> = listOf(track), keepShuffleOverride: Boolean? = null) {
        if (track.isHidden) {
            logger.log("Playback", "Blocked playback of hidden track: ${track.title}")
            return
        }
        val safeContext = contextQueue.filter { !it.isHidden }
        val useShuffle = keepShuffleOverride ?: (if (prefs.playKeepsShuffle) _uiState.value.shuffleEnabled else false)
        val baseList = if (safeContext.any { it.id == track.id }) safeContext else listOf(track) + safeContext
        val orderedQueue = if (useShuffle) {
            val rest = baseList.filter { it.id != track.id }.shuffled()
            listOf(track) + rest
        } else {
            baseList
        }
        val startIndex = orderedQueue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        saveQueueForUndo()
        setQueueAndPlay(orderedQueue, startIndex, useShuffle)
    }

    fun shuffleAndPlay(tracks: List<Track>) {
        val playable = tracks.filter { !it.isHidden }
        if (playable.isEmpty()) return
        saveQueueForUndo()
        val shuffled = playable.shuffled()
        setQueueAndPlay(shuffled, 0, true)
    }

    private fun setQueueAndPlay(queue: List<Track>, startIndex: Int, shuffle: Boolean) {
        queueBuildJob?.cancel(CancellationException("new_queue"))
        lookaheadJob?.cancel()
        cancelInFlightTrackWork("new_queue")
        healthyProgressTrackId = null
        healthyProgressUrl = null
        healthyProgressAnchorPosMs = 0L
        healthyProgressResetDoneForActive = false
        consecutiveFailureCount = 0
        stallRecoveryCount = 0
        onlineErrorRecoveryAttempts = 0
        prematureEndRecoveryCount = 0
        userExplicitlyPaused = false
        val initialWorkingQueue = queue.map { item ->
            if (item.isUnresolvedRemoteUri) {
                streamingFastPeek?.invoke(item)?.takeIf { !it.isUnresolvedRemoteUri } ?: item
            } else {
                item
            }
        }.toMutableList()
        val initialCurrent = initialWorkingQueue.getOrNull(startIndex)
        initialCurrent?.let { extractVideoId(it) }?.let { onCancelPrewarmForVideo?.invoke(it) }
        val needsRemoteStart = isRemoteTrack(initialCurrent)
        val artTrackOnly = isTrackArtTrackOnly(initialCurrent)
        val startInVideoMode = shouldAutoStartVideo(initialCurrent, artTrackOnly)
        val initialVideoUri = when {
            !startInVideoMode || initialCurrent == null -> null
            initialCurrent.hasDirectVideoContainer -> initialCurrent.uri
            else -> resolvedVideoUrlById[initialCurrent.id]
                ?: initialCurrent.videoStreamUrl?.takeIf { !InnerTubeClient.isWatchPageUrl(it) && it.isNotBlank() }
        }
        isResolvingActiveTrack = needsRemoteStart
        isBufferingActiveTrack = false
        refreshPlaybackBusyState()

        _positionMs.value = 0L
        _uiState.value = _uiState.value.copy(
            queue = initialWorkingQueue.toList(),
            currentIndex = startIndex,
            currentTrack = initialCurrent,
            shuffleEnabled = shuffle,
            durationMs = initialCurrent?.durationMs ?: 0L,
            positionMs = 0L,
            isVideoModeActive = startInVideoMode,
            isLoadingVideo = startInVideoMode && initialVideoUri == null,
            activeVideoUri = initialVideoUri,
            isCurrentTrackArtTrackOnly = artTrackOnly,
            playbackError = null,
            requiresGoogleSignIn = false
        )

        queueBuildJob = scope.launch {
            try {
                val workingQueue = initialWorkingQueue
                val hasResolver = streamingResultResolver != null || streamingUriResolver != null
                if (initialCurrent != null && hasResolver && initialCurrent.isUnresolvedRemoteUri) {
                    if (controller?.isPlaying == true) {
                        controller?.pause()
                    }
                    val result = resolveTrackResult(initialCurrent, false)
                    val resolved = result.getOrNull()
                    if (resolved == null || resolved.isUnresolvedRemoteUri) {
                        val err = result.exceptionOrNull()
                        val rawMsg = err?.message?.takeIf { it.isNotBlank() && !InnerTubeClient.isBotCheckError(it) }
                        val msg = rawMsg ?: "Could not load stream for '${initialCurrent.title}'."
                        _uiState.value = _uiState.value.copy(
                            playbackError = msg,
                            requiresGoogleSignIn = false
                        )
                        return@launch
                    }
                    workingQueue[startIndex] = resolved
                    _uiState.value = _uiState.value.copy(
                        queue = workingQueue.toList(),
                        currentTrack = resolved
                    )
                }

                var ctrl = controller
                if (ctrl == null) {
                    repeat(100) {
                        delay(25)
                        ctrl = controller
                        if (ctrl != null) return@repeat
                    }
                }
                if (ctrl != null) {
                    val activeCtrl = ctrl!!
                    val liveVideoActive = _uiState.value.isVideoModeActive &&
                        initialCurrent != null &&
                        initialCurrent.canPlayVideoMode &&
                        !_uiState.value.isCurrentTrackArtTrackOnly &&
                        !isTrackArtTrackOnly(initialCurrent)
                    val liveVideoUri = _uiState.value.activeVideoUri ?: initialVideoUri
                    val useInitialVideo = liveVideoActive &&
                        (initialCurrent!!.hasDirectVideoContainer || liveVideoUri != null)
                    val mediaItems = workingQueue.mapIndexed { idx, item ->
                        toMediaItem(
                            item,
                            useVideo = useInitialVideo && idx == startIndex,
                            forceAudioOnly = !liveVideoActive && idx == startIndex
                        )
                    }
                    activeCtrl.setMediaItems(mediaItems, startIndex, 0L)
                    activeCtrl.prepare()
                    activeCtrl.play()
                    updateBufferingStateAndWatchdog(activeCtrl)
                } else {
                    logger.log("Playback", "Controller not yet bound; could not start playback")
                    _uiState.value = _uiState.value.copy(
                        playbackError = "Playback service is still initializing. Tap play again."
                    )
                }

                val current = workingQueue.getOrNull(startIndex)
                if (current != null) {
                    val liveVideoActive = _uiState.value.isVideoModeActive &&
                        current.canPlayVideoMode &&
                        !_uiState.value.isCurrentTrackArtTrackOnly &&
                        !isTrackArtTrackOnly(current)
                    val liveVideoUri = _uiState.value.activeVideoUri ?: initialVideoUri
                    if (liveVideoActive && !current.hasDirectVideoContainer && liveVideoUri == null) {
                        resolveAndSwitchToVideo(
                            track = current,
                            index = startIndex,
                            forceRefresh = false,
                            fallbackToAudioOnFailure = true,
                            silentFallback = true
                        )
                    }
                    handleDacLeadInAndPipeline(current, workingQueue, startIndex)
                    scheduleLookahead(startIndex, delayMs = 650L)
                }
            } finally {
                isResolvingActiveTrack = false
                refreshPlaybackBusyState()
            }
        }
    }

    fun onExternalStreamResolved(videoId: String, streamUrl: String, codec: AudioCodec, bitrateKbps: Int) {
        if (videoId.isBlank() || streamUrl.startsWith("ytm://") ||
            streamUrl.startsWith("ia://") || streamUrl.startsWith("jam://") ||
            streamUrl.startsWith("sub://") || streamUrl.startsWith("jf://")
        ) return
        scope.launch {
            val state = _uiState.value
            val ctrl = controller
            val activeIdx = state.currentIndex
            state.queue.forEachIndexed { idx, track ->
                if (idx != activeIdx && track.isUnresolvedRemoteUri && extractVideoId(track) == videoId) {
                    val updated = track.copy(uri = streamUrl, codec = codec, bitrateKbps = bitrateKbps)
                    updateQueueTrackAt(idx, updated)
                    if (ctrl != null && idx in 0 until ctrl.mediaItemCount && ctrl.currentMediaItemIndex != idx) {
                        ctrl.replaceMediaItem(idx, toMediaItem(updated))
                    }
                }
            }
        }
    }

    private fun scheduleLookahead(activeIndex: Int, delayMs: Long = 500L) {
        if (streamingResultResolver == null && streamingUriResolver == null) return
        lookaheadJob?.cancel()
        lookaheadJob = scope.launch {
            delay(delayMs)
            // Wait until the active track is no longer resolving or buffering before pulling lookahead tracks.
            var waited = 0
            while ((isResolvingActiveTrack || isBufferingActiveTrack) && waited < 40) {
                delay(250L)
                waited++
            }
            if (_uiState.value.currentIndex != activeIndex) return@launch
            preResolveLookahead(activeIndex + 1, activeIndex - 1, activeIndex + 2, activeIndex + 3)
        }
    }

    private fun preResolveLookahead(vararg indices: Int) {
        if (streamingResultResolver == null && streamingUriResolver == null) return
        val activeIndex = _uiState.value.currentIndex
        val ordered = indices.distinct().filter { it != activeIndex }
        scope.launch {
            for (idx in ordered) {
                if (_uiState.value.currentIndex != activeIndex) return@launch
                if (isResolvingActiveTrack || isBufferingActiveTrack) return@launch
                val q = _uiState.value.queue
                val candidate = q.getOrNull(idx) ?: continue
                if (!candidate.isUnresolvedRemoteUri) {
                    if (idx == activeIndex + 1 && isRemoteTrack(candidate)) {
                        onPrebufferNextTrack?.invoke(candidate)
                    }
                    continue
                }

                val fastHit = streamingFastPeek?.invoke(candidate)?.takeIf { !it.isUnresolvedRemoteUri }
                val resolved = fastHit ?: resolveTrackResult(candidate, false).getOrNull() ?: continue
                if (resolved.isUnresolvedRemoteUri) continue

                val latestQueue = _uiState.value.queue
                val latestCandidate = latestQueue.getOrNull(idx) ?: continue
                if (latestCandidate.id != candidate.id || !latestCandidate.isUnresolvedRemoteUri) {
                    continue
                }
                val ctrl = controller
                if (ctrl != null && ctrl.currentMediaItemIndex == idx &&
                    (ctrl.isPlaying || ctrl.playbackState == Player.STATE_READY || ctrl.playbackState == Player.STATE_BUFFERING)
                ) {
                    continue
                }
                updateQueueTrackAt(idx, resolved)
                if (ctrl != null && idx in 0 until ctrl.mediaItemCount && ctrl.currentMediaItemIndex != idx) {
                    ctrl.replaceMediaItem(idx, toMediaItem(resolved))
                }
                if (idx == activeIndex + 1) {
                    onPrebufferNextTrack?.invoke(resolved)
                }
            }
        }
    }

    private fun updateQueueTrackAt(index: Int, updated: Track) {
        val q = _uiState.value.queue.toMutableList()
        if (index !in q.indices) return
        q[index] = updated
        val currentIdx = _uiState.value.currentIndex
        _uiState.value = _uiState.value.copy(
            queue = q,
            currentTrack = if (index == currentIdx) updated else _uiState.value.currentTrack
        )
    }

    fun updateTrackArtwork(trackId: String, artworkUri: String) {
        scope.launch {
            val state = _uiState.value
            var changed = false
            val updatedQueue = state.queue.map { t ->
                if (t.id == trackId && t.artworkUri != artworkUri) {
                    changed = true
                    t.copy(artworkUri = artworkUri)
                } else t
            }
            val updatedCurrent = if (state.currentTrack?.id == trackId && state.currentTrack.artworkUri != artworkUri) {
                changed = true
                state.currentTrack.copy(artworkUri = artworkUri)
            } else {
                state.currentTrack
            }
            if (changed) {
                _uiState.value = state.copy(
                    queue = updatedQueue,
                    currentTrack = updatedCurrent
                )
            }
        }
    }

    fun updateTrackMetadata(updated: Track) {
        scope.launch {
            val state = _uiState.value
            var changed = false
            val nextQueue = state.queue.map { t ->
                if (t.id == updated.id) {
                    changed = true
                    t.copy(
                        title = updated.title,
                        artist = updated.artist,
                        albumArtist = updated.albumArtist,
                        album = updated.album,
                        trackNumber = updated.trackNumber,
                        genre = updated.genre,
                        year = updated.year
                    )
                } else t
            }
            val nextCurrent = if (state.currentTrack?.id == updated.id) {
                changed = true
                state.currentTrack.copy(
                    title = updated.title,
                    artist = updated.artist,
                    albumArtist = updated.albumArtist,
                    album = updated.album,
                    trackNumber = updated.trackNumber,
                    genre = updated.genre,
                    year = updated.year
                )
            } else state.currentTrack
            if (changed) {
                _uiState.value = state.copy(
                    queue = nextQueue,
                    currentTrack = nextCurrent
                )
            }
        }
    }

    fun removeTrackCompletely(trackId: String) {
        scope.launch {
            previousQueueSnapshot = previousQueueSnapshot?.let { (q, idx) ->
                val filtered = q.filterNot { it.id == trackId }
                if (filtered.isEmpty()) null else filtered to idx.coerceIn(0, filtered.lastIndex)
            }
            val state = _uiState.value
            val matchingIndices = state.queue.mapIndexedNotNull { idx, t -> if (t.id == trackId) idx else null }
            if (matchingIndices.isEmpty() && state.currentTrack?.id != trackId) return@launch

            val remaining = state.queue.filterNot { it.id == trackId }
            val ctrl = controller
            if (remaining.isEmpty()) {
                cancelInFlightTrackWork("track_removed")
                userExplicitlyPaused = true
                ctrl?.stop()
                ctrl?.clearMediaItems()
                _positionMs.value = 0L
                _uiState.value = state.copy(
                    queue = emptyList(),
                    currentIndex = -1,
                    currentTrack = null,
                    isPlaying = false,
                    durationMs = 0L,
                    positionMs = 0L,
                    isVideoModeActive = false,
                    canUndoQueueChange = previousQueueSnapshot != null
                )
                audioPipeline.planPath(null, emptyList(), prefs)
            } else if (state.currentTrack?.id == trackId) {
                val nextIdx = state.currentIndex.coerceIn(0, remaining.lastIndex)
                setQueueAndPlay(remaining, nextIdx, state.shuffleEnabled)
            } else {
                val curId = state.currentTrack?.id
                val newCurIdx = remaining.indexOfFirst { it.id == curId }.coerceAtLeast(0)
                _uiState.value = state.copy(
                    queue = remaining,
                    currentIndex = newCurIdx,
                    currentTrack = remaining.getOrNull(newCurIdx),
                    canUndoQueueChange = previousQueueSnapshot != null
                )
                if (ctrl != null) {
                    for (idx in matchingIndices.asReversed()) {
                        if (idx in 0 until ctrl.mediaItemCount) {
                            ctrl.removeMediaItem(idx)
                        }
                    }
                }
                updatePipelineForCurrent()
            }
        }
    }

    private fun extractVideoId(track: Track): String? {
        if (track.isOpenMusicTrack) {
            return track.openMusicCacheId
        }
        return when {
            track.uri.startsWith("ytm://play/") -> track.uri.removePrefix("ytm://play/")
            track.id.startsWith("ytm_") -> track.id.removePrefix("ytm_")
            track.uri.contains("/streams/") -> track.uri.substringAfterLast("/streams/")
            else -> null
        }?.trim()?.takeIf { it.isNotBlank() }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun toMediaItem(
        track: Track,
        useVideo: Boolean = false,
        forceAudioOnly: Boolean = false
    ): MediaItem {
        val candidateVideoUrl = resolvedVideoUrlById[track.id] ?: track.videoStreamUrl
        val playableVideoUrl = candidateVideoUrl?.takeIf {
            it.isNotBlank() && !InnerTubeClient.isWatchPageUrl(it)
        }
        val effectiveUri = when {
            forceAudioOnly -> if (prefs.seamlessQualityUpgrade && !track.upgradeFlacUri.isNullOrBlank()) {
                track.upgradeFlacUri
            } else {
                track.uri
            }
            useVideo && track.canPlayVideoMode && track.hasDirectVideoContainer -> track.uri
            useVideo && track.canPlayVideoMode && playableVideoUrl != null -> playableVideoUrl
            prefs.seamlessQualityUpgrade && !track.upgradeFlacUri.isNullOrBlank() -> track.upgradeFlacUri
            else -> track.uri
        }
        val isPlayingVideoOverride = playableVideoUrl != null && effectiveUri == playableVideoUrl && effectiveUri != track.uri
        val builder = MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(Uri.parse(effectiveUri))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .setAlbumTitle(track.album)
                    .setAlbumArtist(track.albumArtist)
                    .setArtworkUri(track.artworkUri?.let { Uri.parse(it) })
                    .build()
            )
        StreamCacheProvider.computeCacheKey(extractVideoId(track), effectiveUri)?.let { cacheKey ->
            builder.setCustomCacheKey(cacheKey)
        }
        // Explicitly tag MIME type for HLS and extensionless GoogleVideo WebM/MP4 streams so
        // Media3 selects the exact extractor (Matroska/WebM, MP4, or HLS) immediately.
        val queryMime = runCatching {
            Uri.parse(effectiveUri).getQueryParameter("mime")?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.US)
        }.getOrNull().orEmpty()
        val cleanPath = effectiveUri.substringBefore('?').substringBefore('#').lowercase(java.util.Locale.US)
        when {
            InnerTubeClient.isHlsStreamUrl(effectiveUri) || (!isPlayingVideoOverride && track.codec == AudioCodec.HLS) ->
                builder.setMimeType(MimeTypes.APPLICATION_M3U8)
            queryMime == "video/webm" || (isPlayingVideoOverride && cleanPath.endsWith(".webm")) ->
                builder.setMimeType(MimeTypes.VIDEO_WEBM)
            queryMime == "video/mp4" || (isPlayingVideoOverride && cleanPath.endsWith(".mp4")) ->
                builder.setMimeType(MimeTypes.VIDEO_MP4)
            queryMime == "audio/webm" ->
                builder.setMimeType(MimeTypes.AUDIO_WEBM)
            queryMime == "audio/mp4" ->
                builder.setMimeType(MimeTypes.AUDIO_MP4)
        }
        return builder.build()
    }

    private fun swapActiveMediaItemPreservingPosition(
        ctrl: MediaController,
        index: Int,
        track: Track,
        useVideo: Boolean,
        overrideResumePosMs: Long? = null
    ) {
        val state = _uiState.value
        val liveIdx = state.queue.indexOfFirst { it.id == track.id }
            .takeIf { it in 0 until ctrl.mediaItemCount }
            ?: index.takeIf { it in 0 until ctrl.mediaItemCount && ctrl.getMediaItemAt(it).mediaId == track.id }
            ?: ctrl.currentMediaItemIndex.takeIf { it in 0 until ctrl.mediaItemCount && ctrl.getMediaItemAt(it).mediaId == track.id }
            ?: return
        val resumePos = (overrideResumePosMs ?: _positionMs.value.takeIf { prefs.smartAudioAlignment && it > 0L } ?: ctrl.currentPosition).coerceAtLeast(0L)
        val wasPlaying = ctrl.isPlaying || ctrl.playWhenReady
        val mediaItem = toMediaItem(track, useVideo = useVideo, forceAudioOnly = !useVideo)
        if (useVideo) {
            swappingVideoQualityTrackId = track.id
            swappingVideoQualityAtMs = System.currentTimeMillis()
        }
        val wasOnSameIndex = ctrl.currentMediaItemIndex == liveIdx
        ctrl.replaceMediaItem(liveIdx, mediaItem)
        if (!wasOnSameIndex || resumePos > 0L) {
            ctrl.seekTo(liveIdx, resumePos)
        }
        ctrl.prepare()
        ctrl.volume = targetEffectiveVolume()
        if (wasPlaying) {
            ctrl.play()
        }
    }

    fun togglePlayPause() {
        val ctrl = controller ?: return
        val fadeMs = prefs.fadeOnPlayPauseSkipMs.coerceIn(0, 1000).toLong()
        if (shouldPauseOnToggle(
                playerIsPlaying = ctrl.isPlaying,
                playWhenReady = ctrl.playWhenReady,
                playbackState = ctrl.playbackState,
                userExplicitlyPaused = userExplicitlyPaused,
                isResolving = isResolvingActiveTrack
            )
        ) {
            userExplicitlyPaused = true
            _uiState.value = _uiState.value.copy(isPlaying = false, isBuffering = false)
            if (fadeMs > 0L && ctrl.isPlaying) {
                animateControllerVolume(from = ctrl.volume, to = 0f, durationMs = fadeMs) {
                    ctrl.pause()
                    ctrl.volume = targetEffectiveVolume()
                }
            } else {
                ctrl.pause()
            }
        } else {
            userExplicitlyPaused = false
            val state = _uiState.value
            val cur = state.currentTrack
            val hasResolver = streamingResultResolver != null || streamingUriResolver != null
            if (cur != null && cur.isUnresolvedRemoteUri && ctrl.playbackState == Player.STATE_IDLE) {
                setQueueAndPlay(
                    state.queue.ifEmpty { listOf(cur) },
                    state.currentIndex.coerceAtLeast(0),
                    state.shuffleEnabled
                )
            } else if (cur != null &&
                hasResolver &&
                cur.uri.startsWith("http") &&
                InnerTubeClient.isStreamUrlExpired(cur.uri)
            ) {
                refreshActiveTrackPreservingPosition(
                    ctrl = ctrl,
                    index = state.currentIndex.coerceAtLeast(0),
                    track = cur,
                    resumePosMs = ctrl.currentPosition.coerceAtLeast(0L),
                    resumePlayback = true
                )
            } else {
                if (ctrl.playbackState == Player.STATE_IDLE) ctrl.prepare()
                if (fadeMs > 0L) {
                    ctrl.volume = 0f
                    ctrl.play()
                    animateControllerVolume(from = 0f, to = targetEffectiveVolume(), durationMs = fadeMs)
                } else {
                    ctrl.volume = targetEffectiveVolume()
                    ctrl.play()
                }
            }
        }
    }

    fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceIn(0L, (_uiState.value.durationMs).coerceAtLeast(1L))
        controller?.seekTo(clamped)
        _positionMs.value = clamped
    }

    fun skipNext() {
        val state = _uiState.value
        state.currentTrack?.let { current ->
            if (_positionMs.value < 15_000L) {
                scope.launch(Dispatchers.IO) {
                    trackDao.recordSkip(current.id)
                    updateTasteMemory(current, skipped = true)
                }
            }
        }
        val ctrl = controller
        if (ctrl != null && ctrl.hasNextMediaItem()) {
            seekToQueueIndexSafely(ctrl, state.currentIndex + 1)
        } else if (state.queue.isNotEmpty() && state.repeatMode == RepeatModeState.ALL) {
            if (ctrl != null) seekToQueueIndexSafely(ctrl, 0)
        } else if (prefs.autoplayMode != AutoplayMode.OFF) {
            triggerAutoplay()
        }
    }

    fun skipPrevious(forcePreviousTrack: Boolean = false) {
        val state = _uiState.value
        val ctrl = controller
        if (!forcePreviousTrack && ctrl != null && ctrl.currentPosition > 3_500L) {
            ctrl.seekTo(0L)
        } else if (ctrl != null && ctrl.hasPreviousMediaItem()) {
            seekToQueueIndexSafely(ctrl, (state.currentIndex - 1).coerceAtLeast(0))
        } else if (forcePreviousTrack && state.queue.isNotEmpty() && state.repeatMode == RepeatModeState.ALL) {
            if (ctrl != null) seekToQueueIndexSafely(ctrl, state.queue.lastIndex)
        } else if (ctrl != null) {
            ctrl.seekTo(0L)
        }
    }

    private fun seekToQueueIndexSafely(ctrl: MediaController, targetIndex: Int) {
        cancelInFlightTrackWork("skip_to_index")
        userExplicitlyPaused = false
        onlineErrorRecoveryAttempts = 0
        prematureEndRecoveryCount = 0
        val rawTarget = _uiState.value.queue.getOrNull(targetIndex)
        rawTarget?.let { extractVideoId(it) }?.let { onCancelPrewarmForVideo?.invoke(it) }
        val fastHit = if (rawTarget != null && rawTarget.isUnresolvedRemoteUri) {
            streamingFastPeek?.invoke(rawTarget)?.takeIf { !it.isUnresolvedRemoteUri }
        } else null
        val target = if (fastHit != null) {
            updateQueueTrackAt(targetIndex, fastHit)
            if (targetIndex < ctrl.mediaItemCount) {
                ctrl.replaceMediaItem(targetIndex, toMediaItem(fastHit))
            }
            fastHit
        } else rawTarget

        val hasResolver = streamingResultResolver != null || streamingUriResolver != null
        if (target != null && target.isUnresolvedRemoteUri && hasResolver) {
            _uiState.value = _uiState.value.copy(
                currentTrack = target,
                currentIndex = targetIndex,
                positionMs = 0L,
                durationMs = target.durationMs,
                playbackError = null,
                requiresGoogleSignIn = false
            )
            _positionMs.value = 0L
            seekResolveJob = scope.launch {
                isResolvingActiveTrack = true
                refreshPlaybackBusyState()
                try {
                    val result = resolveTrackResult(target, false)
                    val resolved = result.getOrNull()
                    if (_uiState.value.queue.getOrNull(targetIndex)?.id != target.id) return@launch
                    if (resolved != null && !resolved.isUnresolvedRemoteUri) {
                        updateQueueTrackAt(targetIndex, resolved)
                        if (targetIndex < ctrl.mediaItemCount) {
                            ctrl.replaceMediaItem(targetIndex, toMediaItem(resolved))
                        }
                        ctrl.seekTo(targetIndex, 0L)
                        ctrl.prepare()
                        ctrl.play()
                    } else {
                        val err = result.exceptionOrNull()
                        val rawMsg = err?.message?.takeIf { it.isNotBlank() && !InnerTubeClient.isBotCheckError(it) }
                        val msg = rawMsg ?: "Could not load stream for '${target.title}'."
                        _uiState.value = _uiState.value.copy(
                            playbackError = msg,
                            requiresGoogleSignIn = false
                        )
                    }
                } finally {
                    isResolvingActiveTrack = false
                    refreshPlaybackBusyState()
                }
            }
        } else {
            val fadeMs = prefs.fadeOnPlayPauseSkipMs.coerceIn(0, 1000).toLong()
            if (fadeMs > 0L && ctrl.isPlaying) {
                animateControllerVolume(from = ctrl.volume, to = 0f, durationMs = (fadeMs / 2).coerceAtLeast(40L)) {
                    ctrl.seekTo(targetIndex, 0L)
                    if (ctrl.playbackState == Player.STATE_IDLE) ctrl.prepare()
                    ctrl.play()
                    animateControllerVolume(from = 0f, to = targetEffectiveVolume(), durationMs = fadeMs)
                }
            } else {
                ctrl.seekTo(targetIndex, 0L)
                if (ctrl.playbackState == Player.STATE_IDLE) {
                    ctrl.prepare()
                }
                ctrl.volume = targetEffectiveVolume()
                ctrl.play()
            }
        }
    }

    fun toggleShuffle() {
        val next = !_uiState.value.shuffleEnabled
        _uiState.value = _uiState.value.copy(shuffleEnabled = next)
        val state = _uiState.value
        val current = state.currentTrack ?: return
        saveQueueForUndo()
        val reordered = if (next) {
            listOf(current) + state.queue.filter { it.id != current.id }.shuffled()
        } else {
            state.queue
        }
        if (next) {
            setQueueAndPlay(reordered, 0, true)
        }
    }

    fun cycleRepeatMode() {
        val next = when (_uiState.value.repeatMode) {
            RepeatModeState.OFF -> RepeatModeState.ALL
            RepeatModeState.ALL -> RepeatModeState.ONE
            RepeatModeState.ONE -> RepeatModeState.OFF
        }
        _uiState.value = _uiState.value.copy(repeatMode = next)
        controller?.repeatMode = when (next) {
            RepeatModeState.OFF -> Player.REPEAT_MODE_OFF
            RepeatModeState.ALL -> Player.REPEAT_MODE_ALL
            RepeatModeState.ONE -> Player.REPEAT_MODE_ONE
        }
    }

    fun enqueueNext(track: Track) {
        if (track.isHidden) return
        saveQueueForUndo()
        val state = _uiState.value
        if (state.queue.isEmpty()) {
            playTrack(track)
            return
        }
        val insertIdx = (state.currentIndex + 1).coerceIn(0, state.queue.size)
        val updated = state.queue.toMutableList().apply { add(insertIdx, track) }
        _uiState.value = state.copy(queue = updated)
        controller?.addMediaItem(insertIdx, toMediaItem(track))
        updatePipelineForCurrent()
        preResolveLookahead(insertIdx)
    }

    fun enqueueLater(track: Track) {
        if (track.isHidden) return
        saveQueueForUndo()
        val state = _uiState.value
        if (state.queue.isEmpty()) {
            playTrack(track)
            return
        }
        val insertIdx = state.queue.size
        val updated = state.queue + track
        _uiState.value = state.copy(queue = updated)
        controller?.addMediaItem(toMediaItem(track))
        updatePipelineForCurrent()
        preResolveLookahead(insertIdx)
    }

    fun removeFromQueue(index: Int) {
        val state = _uiState.value
        if (index !in state.queue.indices || index == state.currentIndex) return
        saveQueueForUndo()
        val updated = state.queue.toMutableList().apply { removeAt(index) }
        val newCurrentIdx = if (index < state.currentIndex) state.currentIndex - 1 else state.currentIndex
        _uiState.value = state.copy(queue = updated, currentIndex = newCurrentIdx)
        controller?.removeMediaItem(index)
        updatePipelineForCurrent()
    }

    fun undoQueueChange() {
        val snap = previousQueueSnapshot ?: return
        previousQueueSnapshot = null
        setQueueAndPlay(snap.first, snap.second, _uiState.value.shuffleEnabled)
        _uiState.value = _uiState.value.copy(canUndoQueueChange = false)
    }

    private fun saveQueueForUndo() {
        val state = _uiState.value
        if (state.queue.isNotEmpty()) {
            previousQueueSnapshot = state.queue to state.currentIndex.coerceAtLeast(0)
            _uiState.value = state.copy(canUndoQueueChange = true)
        }
    }

    fun setVolumePercent(percent: Int) {
        voiceDuckingActive = false
        preDuckVolumePercent = null
        val capped = percent.coerceIn(0, prefs.safeVolumeCapPercent)
        val floatVol = audioPipeline.applySafeVolume(capped, prefs)
        controller?.volume = floatVol
        _uiState.value = _uiState.value.copy(
            volumePercent = capped,
            showFloatingVolumeBar = true
        )
        floatingVolJob?.cancel()
        floatingVolJob = scope.launch {
            delay(2500)
            _uiState.value = _uiState.value.copy(showFloatingVolumeBar = false)
        }
    }

    fun setVoiceDucking(ducked: Boolean) {
        if (ducked) {
            if (!voiceDuckingActive) {
                voiceDuckingActive = true
                preDuckVolumePercent = _uiState.value.volumePercent
                val duckedGain = (audioPipeline.applySafeVolume(_uiState.value.volumePercent, prefs) * 0.18f)
                    .coerceIn(0f, 0.25f)
                controller?.volume = duckedGain
            }
        } else if (voiceDuckingActive) {
            voiceDuckingActive = false
            val restorePercent = preDuckVolumePercent ?: _uiState.value.volumePercent
            preDuckVolumePercent = null
            controller?.volume = audioPipeline.applySafeVolume(restorePercent, prefs)
        }
    }

    fun toggleVideoMode() {
        val state = _uiState.value
        val current = state.currentTrack ?: return
        if (!current.canPlayVideoMode || isTrackArtTrackOnly(current)) return
        val idx = state.currentIndex
        val ctrl = controller
        videoResolveJob?.cancel()
        videoQualitiesJob?.cancel()

        if (state.isVideoModeActive) {
            // Switch back to Audio Only cleanly without losing playback position
            val activeVideoUri = state.activeVideoUri
            _uiState.value = state.copy(
                isVideoModeActive = false,
                isLoadingVideo = false,
                activeVideoUri = null,
                availableVideoQualities = emptyList(),
                isLoadingVideoQualities = false,
                activeVideoHeightPx = 0,
                activeVideoQualityLabel = null
            )
            if (current.hasDirectVideoContainer || ctrl == null) return
            val currentMediaUri = ctrl.currentMediaItem?.localConfiguration?.uri?.toString()
            if (activeVideoUri != null && currentMediaUri == activeVideoUri) {
                val audioBackup = audioTrackBackupById[current.id] ?: current
                if (!audioBackup.isUnresolvedRemoteUri && !audioBackup.hasDirectVideoContainer) {
                    updateQueueTrackAt(idx, audioBackup)
                    swapActiveMediaItemPreservingPosition(ctrl, idx, audioBackup, useVideo = false)
                } else {
                    fallBackVideoToAudio(current, idx, ctrl.currentPosition.coerceAtLeast(0L), null)
                }
            }
            return
        }

        // Turning Video Mode ON
        if (!current.hasDirectVideoContainer && !current.isUnresolvedRemoteUri) {
            audioTrackBackupById[current.id] = current
        }

        if (current.hasDirectVideoContainer) {
            _uiState.value = state.copy(
                isVideoModeActive = true,
                isLoadingVideo = false,
                activeVideoUri = current.uri,
                availableVideoQualities = emptyList(),
                isLoadingVideoQualities = false,
                activeVideoHeightPx = 0,
                activeVideoQualityLabel = null,
                playbackError = null
            )
            if (ctrl != null) {
                val activeUri = ctrl.currentMediaItem?.localConfiguration?.uri?.toString()
                if (activeUri != current.uri && idx in 0 until ctrl.mediaItemCount) {
                    swapActiveMediaItemPreservingPosition(ctrl, idx, current, useVideo = true)
                } else if (ctrl.playbackState == Player.STATE_IDLE) {
                    ctrl.prepare()
                    ctrl.play()
                }
            }
            return
        }

        val fastVideoTrack = (
            resolvedVideoUrlById[current.id]?.let { current.copy(videoStreamUrl = it) }
                ?: current.takeIf { it.hasDirectPlayableVideoUrl }
                ?: streamingVideoFastPeek?.invoke(current)?.takeIf { it.hasDirectPlayableVideoUrl }
            )
        if (fastVideoTrack != null && ctrl != null && idx in 0 until ctrl.mediaItemCount) {
            val videoUrl = fastVideoTrack.videoStreamUrl!!
            resolvedVideoUrlById[current.id] = videoUrl
            val cachedQuality = streamingVideoQualityPeek?.invoke(current)
            updateQueueTrackAt(idx, fastVideoTrack)
            _uiState.value = _uiState.value.copy(
                isVideoModeActive = true,
                isLoadingVideo = false,
                activeVideoUri = videoUrl,
                activeVideoHeightPx = cachedQuality?.first ?: 0,
                activeVideoQualityLabel = cachedQuality?.second,
                playbackError = null
            )
            swapActiveMediaItemPreservingPosition(ctrl, idx, fastVideoTrack, useVideo = true)
            loadAvailableVideoQualities(current, forceRefresh = false)
            return
        }

        // Default to lowest available resolution (0) so video playback starts almost instantaneously.
        selectedVideoHeightById.remove(current.id)
        _uiState.value = state.copy(
            isVideoModeActive = true,
            isLoadingVideo = true,
            activeVideoUri = null,
            availableVideoQualities = emptyList(),
            isLoadingVideoQualities = false,
            activeVideoHeightPx = 0,
            activeVideoQualityLabel = null,
            playbackError = null
        )
        resolveAndSwitchToVideo(
            track = current,
            index = idx,
            forceRefresh = false,
            fallbackToAudioOnFailure = false,
            preferredHeightPx = 0
        )
    }

    fun selectVideoQuality(option: VideoQualityOption) {
        val state = _uiState.value
        val current = state.currentTrack ?: return
        if (!state.isVideoModeActive || current.hasDirectVideoContainer) return
        val ctrl = controller ?: return
        if (option.id == VideoQualityOption.AUTO_OPTION_ID) {
            selectAutoVideoQuality()
            return
        }
        val liveIdx = state.queue.indexOfFirst { it.id == current.id }
            .takeIf { it in 0 until ctrl.mediaItemCount }
            ?: state.currentIndex
        if (liveIdx !in 0 until ctrl.mediaItemCount) return
        if (option.streamUrl.isBlank()) return
        if (option.streamUrl == state.activeVideoUri && !state.isAutoVideoQuality) return

        videoResolveJob?.cancel()
        onVideoQualitySelected?.invoke(current, option)
        resolvedVideoUrlById[current.id] = option.streamUrl
        if (option.heightPx > 0) {
            selectedVideoHeightById[current.id] = option.heightPx
        } else {
            selectedVideoHeightById.remove(current.id)
        }
        videoSourceStateMachine.clearForTrack(current.id)
        swappingVideoQualityTrackId = current.id
        swappingVideoQualityAtMs = System.currentTimeMillis()
        if (!current.hasDirectVideoContainer && !current.isUnresolvedRemoteUri) {
            audioTrackBackupById.putIfAbsent(current.id, current)
        }
        val merged = current.copy(videoStreamUrl = option.streamUrl)
        updateQueueTrackAt(liveIdx, merged)
        _uiState.value = _uiState.value.copy(
            isLoadingVideo = false,
            activeVideoUri = option.streamUrl,
            activeVideoHeightPx = option.heightPx,
            activeVideoQualityLabel = option.label,
            isAutoVideoQuality = false,
            isCurrentTrackArtTrackOnly = false,
            playbackError = null
        )
        val alreadyLoadedSameUrl =
            ctrl.currentMediaItem?.localConfiguration?.uri?.toString() == option.streamUrl &&
                ctrl.playbackState != Player.STATE_IDLE
        if (!alreadyLoadedSameUrl) {
            swapActiveMediaItemPreservingPosition(ctrl, liveIdx, merged, useVideo = true)
        }
    }

    fun selectAutoVideoQuality() {
        val state = _uiState.value
        val current = state.currentTrack ?: return
        if (!state.isVideoModeActive || current.hasDirectVideoContainer) return
        val ctrl = controller ?: return
        val liveIdx = state.queue.indexOfFirst { it.id == current.id }
            .takeIf { it in 0 until ctrl.mediaItemCount }
            ?: state.currentIndex
        if (liveIdx !in 0 until ctrl.mediaItemCount) return

        selectedVideoHeightById.remove(current.id)
        videoSourceStateMachine.clearForTrack(current.id)
        val autoCandidate = VideoQualityOption.pickDefaultLowestQuality(state.availableVideoQualities)
        if (autoCandidate != null && autoCandidate.streamUrl.isNotBlank()) {
            onVideoQualitySelected?.invoke(current, autoCandidate)
            resolvedVideoUrlById[current.id] = autoCandidate.streamUrl
            val merged = current.copy(videoStreamUrl = autoCandidate.streamUrl)
            updateQueueTrackAt(liveIdx, merged)
            _uiState.value = _uiState.value.copy(
                isLoadingVideo = false,
                activeVideoUri = autoCandidate.streamUrl,
                activeVideoHeightPx = autoCandidate.heightPx,
                activeVideoQualityLabel = autoCandidate.label,
                isAutoVideoQuality = true,
                playbackError = null
            )
            if (ctrl.currentMediaItem?.localConfiguration?.uri?.toString() != autoCandidate.streamUrl) {
                swapActiveMediaItemPreservingPosition(ctrl, liveIdx, merged, useVideo = true)
            }
            return
        }
        _uiState.value = _uiState.value.copy(
            isLoadingVideo = true,
            isAutoVideoQuality = true,
            playbackError = null
        )
        resolveAndSwitchToVideo(
            track = current,
            index = liveIdx,
            forceRefresh = false,
            fallbackToAudioOnFailure = true,
            preferredHeightPx = 0
        )
    }

    private fun loadAvailableVideoQualities(track: Track, forceRefresh: Boolean = false) {
        val qualitiesResolver = streamingVideoQualitiesResolver ?: return
        if (track.hasDirectVideoContainer) return
        videoQualitiesJob?.cancel()
        _uiState.value = _uiState.value.copy(isLoadingVideoQualities = true)
        videoQualitiesJob = scope.launch {
            val result = qualitiesResolver.invoke(track, forceRefresh)
            val latest = _uiState.value
            if (latest.currentTrack?.id != track.id || !latest.isVideoModeActive) {
                return@launch
            }
            val list = result.getOrNull().orEmpty()
            val sorted = VideoQualityOption.dedupeByResolutionLowestFirst(list)
            val matched = sorted.firstOrNull { it.streamUrl == latest.activeVideoUri }
                ?: sorted.firstOrNull { latest.activeVideoHeightPx > 0 && it.heightPx == latest.activeVideoHeightPx }
            _uiState.value = latest.copy(
                availableVideoQualities = sorted,
                isLoadingVideoQualities = false,
                activeVideoHeightPx = matched?.heightPx ?: latest.activeVideoHeightPx,
                activeVideoQualityLabel = matched?.label ?: latest.activeVideoQualityLabel
            )
        }
    }

    private fun resolveAndSwitchToVideo(
        track: Track,
        index: Int,
        forceRefresh: Boolean,
        fallbackToAudioOnFailure: Boolean = false,
        preferredHeightPx: Int = 0,
        silentFallback: Boolean = false
    ) {
        if (isTrackArtTrackOnly(track)) {
            _uiState.value = _uiState.value.copy(
                isVideoModeActive = false,
                isLoadingVideo = false,
                activeVideoUri = null,
                availableVideoQualities = emptyList(),
                isLoadingVideoQualities = false,
                activeVideoHeightPx = 0,
                activeVideoQualityLabel = null,
                isCurrentTrackArtTrackOnly = true,
                playbackError = if (silentFallback) null else "Album cover only — no music video available."
            )
            return
        }
        val hasResolver = streamingVideoByHeightResolver != null || streamingVideoResolver != null
        if (!hasResolver) {
            _uiState.value = _uiState.value.copy(
                isVideoModeActive = false,
                isLoadingVideo = false,
                activeVideoUri = null,
                availableVideoQualities = emptyList(),
                isLoadingVideoQualities = false,
                activeVideoHeightPx = 0,
                activeVideoQualityLabel = null,
                playbackError = if (silentFallback) null else "Video streaming is not available for this track."
            )
            return
        }
        videoResolveJob?.cancel()
        videoResolveJob = scope.launch {
            val result = streamingVideoByHeightResolver?.invoke(track, forceRefresh, preferredHeightPx)
                ?: streamingVideoResolver!!.invoke(track, forceRefresh)
            val latestState = _uiState.value
            if (latestState.currentTrack?.id != track.id || !latestState.isVideoModeActive) {
                return@launch
            }
            val resolved = result.getOrNull()
            val videoUrl = resolved?.videoStreamUrl?.takeIf {
                it.isNotBlank() && !InnerTubeClient.isWatchPageUrl(it)
            }
            val ctrl = controller
            val liveIdx = latestState.queue.indexOfFirst { it.id == track.id }
                .takeIf { it >= 0 } ?: latestState.currentIndex
            if (resolved != null && videoUrl != null && isTrackArtTrackOnly(track)) {
                resolvedVideoUrlById.remove(track.id)
                val normalizedTrack = if (track.codec == AudioCodec.WEBM || track.codec == AudioCodec.OPUS) {
                    val base = track.fileName.substringBeforeLast('.', track.title.take(40)).ifBlank { track.title.take(40) }
                    val opusTrack = track.copy(codec = AudioCodec.OPUS, fileName = "$base.opus", videoStreamUrl = null)
                    updateQueueTrackAt(liveIdx, opusTrack)
                    opusTrack
                } else {
                    track
                }
                _uiState.value = _uiState.value.copy(
                    currentTrack = normalizedTrack,
                    isVideoModeActive = false,
                    isLoadingVideo = false,
                    activeVideoUri = null,
                    availableVideoQualities = emptyList(),
                    isLoadingVideoQualities = false,
                    activeVideoHeightPx = 0,
                    activeVideoQualityLabel = null,
                    isCurrentTrackArtTrackOnly = true,
                    playbackError = if (silentFallback) null else "Album cover only — no music video available."
                )
                return@launch
            }
            if (resolved != null && videoUrl != null && ctrl != null &&
                liveIdx in 0 until ctrl.mediaItemCount &&
                ctrl.currentMediaItemIndex == liveIdx
            ) {
                resolvedVideoUrlById[track.id] = videoUrl
                if (!track.hasDirectVideoContainer && !track.isUnresolvedRemoteUri) {
                    audioTrackBackupById.putIfAbsent(track.id, track)
                }
                val qualityInfo = streamingVideoQualityPeek?.invoke(track)
                val merged = resolved.copy(videoStreamUrl = videoUrl)
                updateQueueTrackAt(liveIdx, merged)
                _uiState.value = _uiState.value.copy(
                    isLoadingVideo = false,
                    activeVideoUri = videoUrl,
                    activeVideoHeightPx = qualityInfo?.first ?: preferredHeightPx,
                    activeVideoQualityLabel = qualityInfo?.second,
                    isCurrentTrackArtTrackOnly = false,
                    playbackError = null
                )
                if (ctrl.currentMediaItem?.localConfiguration?.uri?.toString() != videoUrl) {
                    swapActiveMediaItemPreservingPosition(ctrl, liveIdx, merged, useVideo = true)
                } else if (ctrl.playbackState == Player.STATE_IDLE) {
                    ctrl.prepare()
                    ctrl.play()
                }
                loadAvailableVideoQualities(track, forceRefresh = forceRefresh)
            } else if (resolved != null && videoUrl != null) {
                // Keep resolved URL so setQueueAndPlay picks it up if controller is still binding
                resolvedVideoUrlById[track.id] = videoUrl
                val qualityInfo = streamingVideoQualityPeek?.invoke(track)
                _uiState.value = _uiState.value.copy(
                    isLoadingVideo = false,
                    activeVideoUri = videoUrl,
                    activeVideoHeightPx = qualityInfo?.first ?: preferredHeightPx,
                    activeVideoQualityLabel = qualityInfo?.second,
                    playbackError = null
                )
                loadAvailableVideoQualities(track, forceRefresh = forceRefresh)
            } else {
                val err = result.exceptionOrNull()
                val msg = if (isLikelyOfflineError(err)) {
                    "Video unavailable offline — connect to stream music video."
                } else {
                    err?.message?.takeIf { it.isNotBlank() && !InnerTubeClient.isBotCheckError(it) }
                        ?: "Could not load video — playing audio only."
                }
                if (fallbackToAudioOnFailure) {
                    fallBackVideoToAudio(track, index, ctrl?.currentPosition ?: 0L, if (silentFallback) null else msg)
                } else {
                    _uiState.value = _uiState.value.copy(
                        isVideoModeActive = false,
                        isLoadingVideo = false,
                        activeVideoUri = null,
                        availableVideoQualities = emptyList(),
                        isLoadingVideoQualities = false,
                        activeVideoHeightPx = 0,
                        activeVideoQualityLabel = null,
                        playbackError = if (silentFallback) null else msg
                    )
                }
            }
        }
    }

    private fun fallBackVideoToAudio(
        track: Track,
        index: Int,
        resumePosMs: Long,
        message: String?
    ) {
        videoQualitiesJob?.cancel()
        _uiState.value = _uiState.value.copy(
            isVideoModeActive = false,
            isLoadingVideo = false,
            activeVideoUri = null,
            availableVideoQualities = emptyList(),
            isLoadingVideoQualities = false,
            activeVideoHeightPx = 0,
            activeVideoQualityLabel = null,
            playbackError = message
        )
        val ctrl = controller ?: return
        val backup = audioTrackBackupById[track.id]
        if (backup != null && !backup.isUnresolvedRemoteUri) {
            updateQueueTrackAt(index, backup)
            swapActiveMediaItemPreservingPosition(ctrl, index, backup, useVideo = false, overrideResumePosMs = resumePosMs)
            return
        }
        scope.launch {
            val audioResult = resolveTrackResult(track, false)
            val audioTrack = audioResult.getOrNull() ?: return@launch
            if (_uiState.value.currentTrack?.id != track.id) return@launch
            updateQueueTrackAt(index, audioTrack)
            swapActiveMediaItemPreservingPosition(ctrl, index, audioTrack, useVideo = false, overrideResumePosMs = resumePosMs)
        }
    }

    private fun isLikelyOfflineError(err: Throwable?): Boolean {
        var cur: Throwable? = err
        while (cur != null) {
            if (cur is java.net.UnknownHostException ||
                cur is java.net.ConnectException ||
                cur is java.net.SocketTimeoutException
            ) {
                return true
            }
            cur = cur.cause
        }
        val msg = err?.message.orEmpty().lowercase()
        return msg.contains("unable to resolve host") ||
            msg.contains("failed to connect") ||
            msg.contains("network is unreachable")
    }

    fun setSleepTimerMinutes(minutes: Int?) {
        sleepTimerJob?.cancel()
        sleepFadeMultiplier = 1f
        if (minutes == null || minutes <= 0) {
            _uiState.value = _uiState.value.copy(sleepTimerRemainingMs = null)
            controller?.volume = targetEffectiveVolume()
            return
        }
        val totalMs = minutes * 60_000L
        _uiState.value = _uiState.value.copy(sleepTimerRemainingMs = totalMs)
        sleepTimerJob = scope.launch {
            var remaining = totalMs
            val fadeWindowMs = 30_000L
            while (remaining > 0) {
                delay(1000)
                remaining -= 1000
                val clamped = remaining.coerceAtLeast(0L)
                _uiState.value = _uiState.value.copy(sleepTimerRemainingMs = clamped)
                if (prefs.sleepTimerFadeOutEnabled && clamped <= fadeWindowMs) {
                    sleepFadeMultiplier = (clamped.toFloat() / fadeWindowMs.toFloat()).coerceIn(0f, 1f)
                    if (volumeFadeJob?.isActive != true) {
                        controller?.volume = targetEffectiveVolume()
                    }
                } else if (sleepFadeMultiplier < 1f) {
                    sleepFadeMultiplier = 1f
                    if (volumeFadeJob?.isActive != true) {
                        controller?.volume = targetEffectiveVolume()
                    }
                }
            }
            userExplicitlyPaused = true
            controller?.pause()
            sleepFadeMultiplier = 1f
            controller?.volume = targetEffectiveVolume()
            _uiState.value = _uiState.value.copy(sleepTimerRemainingMs = null)
        }
    }

    private fun targetEffectiveVolume(): Float {
        val base = audioPipeline.applySafeVolume(_uiState.value.volumePercent, prefs)
        val duck = if (voiceDuckingActive) 0.18f else 1f
        return (base * duck * sleepFadeMultiplier).coerceIn(0f, 1f)
    }

    private fun animateControllerVolume(
        from: Float,
        to: Float,
        durationMs: Long,
        onComplete: (() -> Unit)? = null
    ) {
        leadInJob?.cancel()
        volumeFadeJob?.cancel()
        val ctrl = controller ?: run {
            onComplete?.invoke()
            return
        }
        if (durationMs <= 16L) {
            ctrl.volume = to.coerceIn(0f, 1f)
            onComplete?.invoke()
            return
        }
        volumeFadeJob = scope.launch {
            val steps = (durationMs / 20L).toInt().coerceIn(2, 60)
            val stepDelay = (durationMs / steps).coerceAtLeast(10L)
            for (i in 1..steps) {
                val frac = i.toFloat() / steps.toFloat()
                ctrl.volume = (from + (to - from) * frac).coerceIn(0f, 1f)
                delay(stepDelay)
            }
            ctrl.volume = to.coerceIn(0f, 1f)
            onComplete?.invoke()
        }
    }

    private fun applyPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        val ctrl = controller ?: return
        if (lastSpeedApplied == clamped) return
        lastSpeedApplied = clamped
        ctrl.setPlaybackSpeed(clamped)
    }

    private fun applySkipSilence(enabled: Boolean) {
        val ctrl = controller ?: return
        if (lastSkipSilenceApplied == enabled) return
        lastSkipSilenceApplied = enabled
        val args = Bundle().apply {
            putBoolean(ArtSongPlaybackService.ARG_SKIP_SILENCE_ENABLED, enabled)
        }
        ctrl.sendCustomCommand(
            SessionCommand(ArtSongPlaybackService.CMD_SET_SKIP_SILENCE, Bundle.EMPTY),
            args
        )
    }

    private fun applyDolbyAtmos(enabled: Boolean) {
        val ctrl = controller ?: return
        if (lastDolbyAtmosApplied == enabled) return
        lastDolbyAtmosApplied = enabled
        val args = Bundle().apply {
            putBoolean(ArtSongPlaybackService.ARG_DOLBY_ATMOS_ENABLED, enabled)
        }
        ctrl.sendCustomCommand(
            SessionCommand(ArtSongPlaybackService.CMD_SET_DOLBY_ATMOS, Bundle.EMPTY),
            args
        )
    }

    fun applyPreferredOutputDevice(device: DetectedOutputDevice) {
        pendingPreferredOutputDevice = device
        val ctrl = controller ?: return
        sendPreferredOutputDeviceCommand(ctrl, device)
    }

    private fun sendPreferredOutputDeviceCommand(ctrl: MediaController, device: DetectedOutputDevice) {
        val isBuiltinSpeaker = device.id == "speaker_builtin"
        val args = Bundle().apply {
            putInt(ArtSongPlaybackService.ARG_OUTPUT_DEVICE_ID, device.androidDeviceId ?: -1)
            putBoolean(ArtSongPlaybackService.ARG_OUTPUT_IS_BUILTIN_SPEAKER, isBuiltinSpeaker)
        }
        ctrl.sendCustomCommand(
            SessionCommand(ArtSongPlaybackService.CMD_SET_PREFERRED_OUTPUT_DEVICE, Bundle.EMPTY),
            args
        )
    }

    private fun triggerAutoplay() {
        scope.launch {
            val all = librarySnapshot.value
            val currentIds = _uiState.value.queue.map { it.id }.toSet()
            val excludedSessionIds = if (prefs.dontRepeatSongsInSession) sessionPlayedOrSuggestedIds else emptySet()
            val candidates = all.filter { it.id !in currentIds && it.id !in excludedSessionIds }
                .ifEmpty { if (prefs.dontRepeatSongsInSession) emptyList() else all.filter { it.id !in currentIds } }
            if (candidates.isEmpty()) return@launch

            if (prefs.continueToNextAlbum) {
                val currentAlbum = _uiState.value.currentTrack?.album.orEmpty()
                val nextAlbumTrack = candidates
                    .filter { it.album.isNotBlank() && !it.album.equals(currentAlbum, ignoreCase = true) }
                    .minByOrNull { it.album.lowercase() + "_" + it.trackNumber.toString().padStart(3, '0') }
                if (nextAlbumTrack != null) {
                    val albumTracks = all
                        .filter { it.album.equals(nextAlbumTrack.album, ignoreCase = true) }
                        .sortedBy { it.trackNumber }
                    val startTrack = albumTracks.firstOrNull() ?: nextAlbumTrack
                    sessionPlayedOrSuggestedIds.add(startTrack.id)
                    enqueueLater(startTrack)
                    controller?.seekToNextMediaItem()
                    controller?.play()
                    return@launch
                }
            }

            val nextTrack = when (prefs.autoplayMode) {
                AutoplayMode.FAMILIAR -> candidates.maxByOrNull { it.playCount - it.skipCount + (if (it.isLiked) 5 else 0) }
                AutoplayMode.DISCOVERY -> candidates.minByOrNull { it.playCount }
                AutoplayMode.OFF -> null
            } ?: return@launch

            sessionPlayedOrSuggestedIds.add(nextTrack.id)
            enqueueLater(nextTrack)
            controller?.seekToNextMediaItem()
            controller?.play()
        }
    }

    private suspend fun updateTasteMemory(track: Track, skipped: Boolean) {
        val profileName = prefs.activeProfileName
        val existing = tasteMemoryDao.getMemory(profileName) ?: TasteMemory(profileName = profileName)
        val artists = existing.preferredArtistsCsv.split(",").filter { it.isNotBlank() }.toMutableSet()
        val genres = existing.preferredGenresCsv.split(",").filter { it.isNotBlank() }.toMutableSet()
        if (!skipped) {
            artists.add(track.artist)
            genres.add(track.genre)
        }
        tasteMemoryDao.upsertMemory(
            existing.copy(
                preferredArtistsCsv = artists.take(30).joinToString(","),
                preferredGenresCsv = genres.take(15).joinToString(","),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    // Listen Together / Party Mode (local manual queue sharing + recovery)
    fun startPartySession(hostName: String = prefs.activeProfileName) {
        val code = "ART-" + (1000..9999).random()
        _partyState.value = PartySessionState(
            roomCode = code,
            hostName = hostName,
            isHost = true,
            isActive = true,
            connectedPeers = listOf("$hostName (Host)"),
            statusNote = "Party active • Share code $code or export queue link"
        )
        logger.log("Party", "Started Listen Together session $code")
    }

    fun joinPartySession(code: String, peerName: String) {
        val clean = code.trim().uppercase()
        if (clean.length < 4) {
            _partyState.value = _partyState.value.copy(lastError = "Enter a valid party room code")
            return
        }
        _partyState.value = PartySessionState(
            roomCode = clean,
            hostName = "Remote Host",
            isHost = false,
            isActive = true,
            connectedPeers = listOf("Remote Host", peerName.ifBlank { "Guest" }),
            statusNote = "Synced to room $clean • Clean queue mode enabled"
        )
        logger.log("Party", "Joined Listen Together room $clean")
    }

    fun leavePartySession() {
        _partyState.value = PartySessionState()
    }

    fun exportPartyQueueText(): String {
        val queue = _uiState.value.queue
        val code = _partyState.value.roomCode.ifBlank { "LOCAL" }
        return buildString {
            appendLine("artSie Listen Together [$code]")
            queue.forEachIndexed { i, t ->
                appendLine("${i + 1}. ${t.title} — ${t.artist} [${t.formatBadge}]")
            }
        }
    }

    private fun startPositionTicker() {
        positionTickerJob?.cancel()
        positionTickerJob = scope.launch {
            while (true) {
                val ctrl = controller
                if (ctrl != null) {
                    val activeTrack = _uiState.value.currentTrack
                    val isCurrentlyPlaying = ctrl.isPlaying
                    val displayIsPlaying = resolveDisplayIsPlaying(
                        playerIsPlaying = isCurrentlyPlaying,
                        playWhenReady = ctrl.playWhenReady,
                        playbackState = ctrl.playbackState,
                        userExplicitlyPaused = userExplicitlyPaused,
                        isResolving = isResolvingActiveTrack,
                        isRemoteTrack = isRemoteTrack(activeTrack)
                    )
                    if (!displayIsPlaying) {
                        if (_uiState.value.isPlaying || _uiState.value.isBuffering) {
                            _uiState.value = _uiState.value.copy(isPlaying = false, isBuffering = false)
                        }
                        break
                    }
                    val pos = if (isCurrentlyPlaying) {
                        ctrl.currentPosition.coerceAtLeast(0L).also {
                            if (it != _positionMs.value) _positionMs.value = it
                        }
                    } else {
                        _positionMs.value.coerceAtLeast(0L)
                    }
                    if (activeTrack != null && !healthyProgressResetDoneForActive) {
                        val activeUrl = if (_uiState.value.isVideoModeActive && !_uiState.value.activeVideoUri.isNullOrBlank()) {
                            _uiState.value.activeVideoUri!!
                        } else {
                            activeTrack.uri
                        }
                        if (healthyProgressTrackId == activeTrack.id &&
                            healthyProgressUrl == activeUrl &&
                            (pos - healthyProgressAnchorPosMs) >= HEALTHY_PLAYBACK_THRESHOLD_MS
                        ) {
                            healthyProgressResetDoneForActive = true
                            if (_uiState.value.isVideoModeActive && !_uiState.value.activeVideoUri.isNullOrBlank()) {
                                videoSourceStateMachine.onBytesReadOrProgress(
                                    trackId = activeTrack.id,
                                    sourceUrl = activeUrl,
                                    playbackProgressMs = pos - healthyProgressAnchorPosMs
                                )
                                onVideoStreamPlaybackSuccess?.invoke(activeTrack)
                            } else {
                                sourceStateMachine.onBytesReadOrProgress(
                                    trackId = activeTrack.id,
                                    sourceUrl = activeUrl,
                                    playbackProgressMs = pos - healthyProgressAnchorPosMs
                                )
                                onStreamPlaybackSuccess?.invoke(activeTrack)
                            }
                        }
                    }
                    val dur = ctrl.duration
                    if (dur > 0 && dur != _uiState.value.durationMs) {
                        _uiState.value = _uiState.value.copy(durationMs = dur)
                    }
                    // Proactively refresh expiring signed audio URLs before the CDN returns 403 mid-song.
                    val remainingTrackMs = if (dur > 0L) (dur - pos).coerceAtLeast(0L) else Long.MAX_VALUE
                    if (activeTrack != null &&
                        !_uiState.value.isVideoModeActive &&
                        !activeTrack.isUnresolvedRemoteUri &&
                        activeTrack.uri.startsWith("http") &&
                        (streamingResultResolver != null || streamingUriResolver != null) &&
                        !isResolvingActiveTrack &&
                        proactiveRefreshJob?.isActive != true &&
                        activeRetryJob?.isActive != true &&
                        isProactiveRefreshDue(
                            trackId = activeTrack.id,
                            streamUrl = activeTrack.uri,
                            lastRefreshTrackId = lastProactiveRefreshTrackId,
                            lastRefreshAtMs = lastProactiveRefreshAtMs,
                            remainingTrackMs = remainingTrackMs
                        )
                    ) {
                        refreshActiveTrackPreservingPosition(
                            ctrl = ctrl,
                            index = _uiState.value.currentIndex.coerceAtLeast(0),
                            track = activeTrack,
                            resumePosMs = pos,
                            resumePlayback = true
                        )
                    }
                    // Smooth crossfade-out near end of track when enabled; otherwise self-heal
                    // volume if a prior fade or lead-in left controller volume silenced.
                    val cfMs = prefs.crossfadeSeconds * 1000L
                    if (volumeFadeJob?.isActive != true && leadInJob?.isActive != true) {
                        val expectedVol = targetEffectiveVolume()
                        if (cfMs > 0L &&
                            dur > cfMs + 3000L &&
                            ctrl.hasNextMediaItem()
                        ) {
                            val remainingMs = (dur - pos).coerceAtLeast(0L)
                            if (remainingMs <= cfMs) {
                                val cfFactor = (remainingMs.toFloat() / cfMs.toFloat()).coerceIn(0.08f, 1f)
                                ctrl.volume = (expectedVol * cfFactor).coerceIn(0f, 1f)
                            } else if (kotlin.math.abs(ctrl.volume - expectedVol) > 0.01f) {
                                ctrl.volume = expectedVol
                            }
                        } else if (kotlin.math.abs(ctrl.volume - expectedVol) > 0.01f) {
                            ctrl.volume = expectedVol
                        }
                    }
                }
                delay(33L)
            }
        }
    }

    private fun registerCallStateWatcher() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                tm.registerTelephonyCallback(
                    ContextCompat.getMainExecutor(context),
                    object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                        override fun onCallStateChanged(state: Int) {
                            if (prefs.pauseOnPhoneCall && state != TelephonyManager.CALL_STATE_IDLE) {
                                if (controller?.isPlaying == true) {
                                    userExplicitlyPaused = true
                                    controller?.pause()
                                    logger.log("Playback", "Paused playback due to incoming/active phone call")
                                }
                            }
                        }
                    }
                )
            }
        }
    }

    companion object {
        private const val MAX_QUEUE_HISTORY = 25
        internal const val HEALTHY_PLAYBACK_THRESHOLD_MS = 4_000L
        internal const val DEFAULT_COOLDOWN_TTL_MS = 120_000L
        internal const val MIN_COOLDOWN_TTL_MS = 60_000L
        internal const val MAX_COOLDOWN_TTL_MS = 300_000L
        internal const val MAX_ONLINE_RECOVERY_ATTEMPTS = 5
        internal const val MAX_WATCHDOG_REFRESH_ATTEMPTS = 4
        internal const val MAX_PREMATURE_END_RECOVERIES = 2
        internal const val PROACTIVE_REFRESH_COOLDOWN_MS = 30_000L
        internal const val PROACTIVE_REFRESH_MARGIN_MS = 60_000L
        internal const val PROACTIVE_REFRESH_END_SAFETY_MS = 15_000L

        internal fun shouldAutoAdvanceOnPlaybackError(isRemoteTrack: Boolean): Boolean = !isRemoteTrack

        internal fun shouldResumeAfterRecovery(
            userExplicitlyPaused: Boolean,
            sameTrack: Boolean,
            isPlaying: Boolean
        ): Boolean = !userExplicitlyPaused && sameTrack && !isPlaying

        internal fun resolveDisplayIsPlaying(
            playerIsPlaying: Boolean,
            playWhenReady: Boolean,
            playbackState: Int,
            userExplicitlyPaused: Boolean,
            isResolving: Boolean,
            isRemoteTrack: Boolean
        ): Boolean {
            if (playerIsPlaying) return true
            if (userExplicitlyPaused || !isRemoteTrack) return false
            return isResolving || (playWhenReady && playbackState == Player.STATE_BUFFERING)
        }

        internal fun shouldPauseOnToggle(
            playerIsPlaying: Boolean,
            playWhenReady: Boolean,
            playbackState: Int,
            userExplicitlyPaused: Boolean,
            isResolving: Boolean
        ): Boolean = playerIsPlaying ||
            (playWhenReady && !userExplicitlyPaused && (playbackState == Player.STATE_BUFFERING || isResolving))

        internal fun shouldReplaceWithRefreshedUrl(
            currentUrl: String,
            refreshedUrl: String,
            nowMs: Long = System.currentTimeMillis()
        ): Boolean {
            if (!refreshedUrl.startsWith("http://") && !refreshedUrl.startsWith("https://")) return false
            val curCanonical = StreamRequestHeadersRegistry.canonicalizeStreamUrl(currentUrl)
            val newCanonical = StreamRequestHeadersRegistry.canonicalizeStreamUrl(refreshedUrl)
            if (curCanonical == newCanonical) return false
            if (InnerTubeClient.isStreamUrlExpired(refreshedUrl, marginMs = 10_000L, nowMs = nowMs)) return false
            return true
        }

        internal fun isPrematureRemoteEnd(
            isRemote: Boolean,
            currentPositionMs: Long,
            expectedDurationMs: Long
        ): Boolean =
            isRemote &&
                expectedDurationMs >= 30_000L &&
                currentPositionMs in 1_000L until (expectedDurationMs - 6_000L)

        internal fun isProactiveRefreshDue(
            trackId: String,
            streamUrl: String,
            lastRefreshTrackId: String?,
            lastRefreshAtMs: Long,
            nowMs: Long = System.currentTimeMillis(),
            remainingTrackMs: Long = Long.MAX_VALUE
        ): Boolean {
            if (lastRefreshTrackId == trackId && (nowMs - lastRefreshAtMs) < PROACTIVE_REFRESH_COOLDOWN_MS) {
                return false
            }
            val expiryMs = InnerTubeClient.extractStreamExpiryMs(streamUrl) ?: return false
            val msUntilExpiry = expiryMs - nowMs
            // Never interrupt playback to refresh a signed URL that will outlive the rest of the track.
            if (remainingTrackMs != Long.MAX_VALUE && msUntilExpiry > remainingTrackMs + PROACTIVE_REFRESH_END_SAFETY_MS) {
                return false
            }
            return msUntilExpiry <= PROACTIVE_REFRESH_MARGIN_MS
        }
    }
}
