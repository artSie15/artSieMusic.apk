@file:OptIn(ExperimentalSharedTransitionApi::class)

package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.model.BrowseDetailUiState
import com.example.data.model.DownloadLocationMode
import com.example.data.model.DownloadStatus
import com.example.data.model.KeepScreenOnMode
import com.example.data.model.Playlist
import com.example.data.model.Track
import com.example.ui.components.ArtworkCutShape
import com.example.ui.components.ArtworkVisualSlot
import com.example.ui.components.FloatingMorphingArtworkOverlay
import com.example.ui.components.FloatingNavTabItem
import com.example.ui.components.FocusedTextBoundsRegistry
import com.example.ui.components.LiquidGlassFloatingNavBar
import com.example.ui.components.LiquidGlassSearchOrb
import com.example.ui.components.LiquidGlassTopActions
import com.example.ui.components.LocalFocusedTextBoundsRegistry
import com.example.ui.components.LocalSharedTransitionScope
import com.example.ui.components.LocalTrackVideoAvailability
import com.example.ui.components.MiniPlayerBar
import com.example.ui.components.TrackRowItem
import com.example.ui.components.VoiceCommandOverlay
import com.example.ui.components.VoiceSessionState
import com.example.ui.components.WallpaperBackgroundLayer
import com.example.ui.components.autoDismissKeyboardOnTapOutside
import com.example.ui.components.clearCustomWallpapers
import com.example.ui.components.copyWallpaperToInternalStorage
import com.example.ui.components.rememberNowPlayingSheetController
import com.example.ui.components.rememberVoiceSessionHost
import com.example.ui.components.unscaleRectFromCenteredContainer
import com.example.ui.screens.AudioPipelineInspectorDialog
import com.example.ui.screens.DiscordSignInWebViewDialog
import com.example.ui.screens.AudioOutputBottomSheet
import com.example.ui.screens.DownloadOptionsSheet
import com.example.ui.screens.GoogleSignInWebViewDialog
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.SpotifySignInWebViewDialog
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.NowPlayingScreen
import com.example.ui.screens.PartyScreen
import com.example.ui.screens.SearchScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.YouTubeBrowseDetailDialog
import androidx.compose.runtime.CompositionLocalProvider
import com.example.ui.components.LocalLiquidGlassEnabled
import com.example.ui.theme.ArtSongTheme
import com.example.ui.theme.argbLongToOpaqueColor
import com.example.ui.theme.rememberAmbientPalette
import com.example.ui.theme.resolveEffectiveThemePalette
import com.example.ui.viewmodel.ArtSongViewModel
import com.example.ui.viewmodel.LibraryTab
import com.example.ui.viewmodel.SearchSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class TopTab(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    HOME("Home", Icons.Filled.Home, Icons.Outlined.Home),
    LIBRARY("Offline", Icons.Filled.LibraryMusic, Icons.Outlined.LibraryMusic),
    SEARCH("Search", Icons.Filled.Search, Icons.Outlined.Search),
    PARTY("Party", Icons.Filled.Groups, Icons.Outlined.Groups),
    SETTINGS("Settings", Icons.Filled.Settings, Icons.Outlined.Settings)
}

class MainActivity : ComponentActivity() {
    private val openDownloadsRequests = MutableStateFlow(0)
    private val externalAudioUriRequests = MutableStateFlow<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            consumeNavigationIntent(intent)
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            val vm: ArtSongViewModel = viewModel()
            val prefs by vm.preferences.collectAsStateWithLifecycle()
            val openDownloadsCount by openDownloadsRequests.collectAsStateWithLifecycle()
            val pendingExternalAudioUri by externalAudioUriRequests.collectAsStateWithLifecycle()
            var nowPlayingExpandedForBars by remember { mutableStateOf(false) }
            val customTextColor = argbLongToOpaqueColor(prefs.customTextColorArgb)
            val customAccentColor = argbLongToOpaqueColor(prefs.customAccentColorArgb)
            val customTealColor = argbLongToOpaqueColor(prefs.customTealColorArgb)
            val effectivePalette = resolveEffectiveThemePalette(
                themeMode = prefs.themeMode,
                hasWallpaper = prefs.wallpaperEnabled,
                customTextColor = customTextColor,
                customAccentColor = customAccentColor,
                customTealColor = customTealColor
            )
            val useDarkBars = nowPlayingExpandedForBars || !effectivePalette.isLight || prefs.wallpaperEnabled
            LaunchedEffect(useDarkBars) {
                val barStyle = if (useDarkBars) {
                    SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT
                    )
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
            }

            ArtSongTheme(
                themeMode = prefs.themeMode,
                hasWallpaper = prefs.wallpaperEnabled,
                customTextColor = customTextColor,
                customAccentColor = customAccentColor,
                customTealColor = customTealColor
            ) {
                CompositionLocalProvider(
                    LocalLiquidGlassEnabled provides prefs.liquidGlassEnabled
                ) {
                    ArtSongRootApp(
                        vm = vm,
                        openDownloadsRequestCount = openDownloadsCount,
                        externalAudioUri = pendingExternalAudioUri,
                        onExternalAudioUriConsumed = { externalAudioUriRequests.value = null },
                        onKeepScreenOnChanged = { keepOn ->
                            if (keepOn) {
                                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            } else {
                                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                        },
                        onNowPlayingBarStyleChanged = { expandedDark ->
                            nowPlayingExpandedForBars = expandedDark
                        },
                        onHideStatusBarChanged = { hide ->
                            val controller = WindowCompat.getInsetsController(window, window.decorView)
                            controller.systemBarsBehavior =
                                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                            if (hide) {
                                controller.hide(WindowInsetsCompat.Type.statusBars())
                            } else {
                                controller.show(WindowInsetsCompat.Type.statusBars())
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeNavigationIntent(intent)
    }

    private fun consumeNavigationIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_OPEN_DOWNLOADS_TAB, false)) {
            intent.removeExtra(EXTRA_OPEN_DOWNLOADS_TAB)
            openDownloadsRequests.value += 1
        }
        if (intent.action == Intent.ACTION_VIEW && intent.data != null) {
            val dataUri = intent.data!!
            if ((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        dataUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            externalAudioUriRequests.value = dataUri
            intent.action = Intent.ACTION_MAIN
        }
    }

    companion object {
        const val EXTRA_OPEN_DOWNLOADS_TAB = "com.example.extra.OPEN_DOWNLOADS_TAB"
    }
}

@Composable
fun ArtSongRootApp(
    vm: ArtSongViewModel,
    openDownloadsRequestCount: Int = 0,
    externalAudioUri: Uri? = null,
    onExternalAudioUriConsumed: () -> Unit = {},
    onKeepScreenOnChanged: (Boolean) -> Unit,
    onNowPlayingBarStyleChanged: (Boolean) -> Unit = {},
    onHideStatusBarChanged: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    val prefs by vm.preferences.collectAsStateWithLifecycle()
    val playbackState by vm.playbackState.collectAsStateWithLifecycle()
    val pipelineState by vm.pipelineState.collectAsStateWithLifecycle()
    val activeOutput by vm.activeOutputDevice.collectAsStateWithLifecycle()
    val availableOutputs by vm.availableOutputs.collectAsStateWithLifecycle()
    val partyState by vm.partyState.collectAsStateWithLifecycle()
    val diagnosticLogs by vm.diagnosticLogs.collectAsStateWithLifecycle()
    val songCacheBytes by vm.songCacheBytes.collectAsStateWithLifecycle()
    val imageCacheBytes by vm.imageCacheBytes.collectAsStateWithLifecycle()
    val cachedOnlineSongs by vm.cachedOnlineSongs.collectAsStateWithLifecycle()
    val visibleTracks by vm.visibleTracks.collectAsStateWithLifecycle()
    val likedTracks by vm.likedTracks.collectAsStateWithLifecycle()
    val hiddenTracks by vm.hiddenTracks.collectAsStateWithLifecycle()
    val hiddenFolders by vm.hiddenFolders.collectAsStateWithLifecycle()
    val hiddenAlbumArtists by vm.hiddenAlbumArtists.collectAsStateWithLifecycle()
    val recentlyPlayedTracks by vm.recentlyPlayedTracks.collectAsStateWithLifecycle()
    val isNowPlayingOpen by vm.isNowPlayingOpen.collectAsStateWithLifecycle()
    val playlists by vm.playlists.collectAsStateWithLifecycle()
    val playlistTracksMap by vm.playlistTracksMap.collectAsStateWithLifecycle()
    val folders by vm.folders.collectAsStateWithLifecycle()
    val dacProfiles by vm.dacProfiles.collectAsStateWithLifecycle()
    val downloads by vm.downloads.collectAsStateWithLifecycle()
    val downloadMetas by vm.downloadMetas.collectAsStateWithLifecycle()
    val downloadSheetState by vm.downloadSheetState.collectAsStateWithLifecycle()
    val addonServers by vm.addonServers.collectAsStateWithLifecycle()
    val lyricsDoc by vm.lyricsDoc.collectAsStateWithLifecycle()
    val canUndoSync by vm.canUndoLyricsSync.collectAsStateWithLifecycle()
    val searchQuery by vm.searchQuery.collectAsStateWithLifecycle()
    val searchSource by vm.searchSource.collectAsStateWithLifecycle()
    val localMatches by vm.localSearchMatches.collectAsStateWithLifecycle()
    val streamingResults by vm.streamingResults.collectAsStateWithLifecycle()
    val searchOnlinePlaylists by vm.searchOnlinePlaylists.collectAsStateWithLifecycle()
    val streamingSourceNote by vm.streamingSourceNote.collectAsStateWithLifecycle()
    val isSearchingStream by vm.isSearchingStream.collectAsStateWithLifecycle()
    val isScanning by vm.isScanning.collectAsStateWithLifecycle()
    val selectedIds by vm.selectedTrackIds.collectAsStateWithLifecycle()
    val statusBanner by vm.statusBanner.collectAsStateWithLifecycle()
    val googleAuthState by vm.googleAuthState.collectAsStateWithLifecycle()
    val integrationsState by vm.integrationsState.collectAsStateWithLifecycle()
    val integrationBusy by vm.integrationBusy.collectAsStateWithLifecycle()
    val spotifyPlaylists by vm.spotifyPlaylists.collectAsStateWithLifecycle()
    val homeFeedState by vm.homeFeedState.collectAsStateWithLifecycle()
    val browseDetailState by vm.browseDetailState.collectAsStateWithLifecycle()
    val homeSearchQuery by vm.homeSearchQuery.collectAsStateWithLifecycle()
    val homeSearchResults by vm.homeSearchResults.collectAsStateWithLifecycle()
    val homeSearchPlaylists by vm.homeSearchPlaylists.collectAsStateWithLifecycle()
    val homeSearchSourceNote by vm.homeSearchSourceNote.collectAsStateWithLifecycle()
    val homeSearchError by vm.homeSearchError.collectAsStateWithLifecycle()
    val isSearchingHome by vm.isSearchingHome.collectAsStateWithLifecycle()
    val selectedMoodId by vm.selectedMoodId.collectAsStateWithLifecycle()
    val moodPlaylistsState by vm.moodPlaylistsState.collectAsStateWithLifecycle()
    val trackVideoAvailability by vm.trackVideoAvailability.collectAsStateWithLifecycle()
    val likedTrackIds = remember(likedTracks) { likedTracks.map { it.id }.toSet() }
    val downloadStatusByTrackId = remember(downloads) {
        val map = LinkedHashMap<String, DownloadStatus>()
        for (task in downloads) {
            val existing = map[task.trackId]
            if (existing == null ||
                (task.status == DownloadStatus.DOWNLOADING && existing != DownloadStatus.DOWNLOADING) ||
                (task.status == DownloadStatus.COMPLETED && existing != DownloadStatus.DOWNLOADING && existing != DownloadStatus.QUEUED)
            ) {
                map[task.trackId] = task.status
            }
        }
        map
    }

    var currentTab by rememberSaveable { mutableStateOf(TopTab.HOME) }
    var lastMainTab by rememberSaveable { mutableStateOf(TopTab.HOME) }
    var partyReturnTab by rememberSaveable { mutableStateOf(TopTab.SETTINGS) }
    var isBottomBarCollapsed by rememberSaveable { mutableStateOf(false) }
    val sheetController = rememberNowPlayingSheetController(
        initialExpanded = isNowPlayingOpen,
        onExpandedChanged = vm::setNowPlayingOpen
    )
    var activeSharedKey by remember { mutableStateOf<String?>(null) }
    var showAudioOutputSheet by remember { mutableStateOf(false) }
    var showPipelineInspector by remember { mutableStateOf(false) }
    var showGoogleSignIn by remember { mutableStateOf(false) }
    var showSpotifySignIn by remember { mutableStateOf(false) }
    var showDiscordSignIn by remember { mutableStateOf(false) }
    var activePlaylistDetail by remember { mutableStateOf<Playlist?>(null) }
    var requestedLibraryTab by remember { mutableStateOf<LibraryTab?>(null) }
    var requestedLibraryTabToken by remember { mutableIntStateOf(0) }
    var lastHandledOpenDownloadsCount by rememberSaveable { mutableIntStateOf(0) }

    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(prefs.appMode) {
        if (prefs.appMode == com.example.data.model.AppMode.LOCAL_ONLY) {
            if (lastMainTab == TopTab.HOME || lastMainTab == TopTab.SEARCH) {
                lastMainTab = TopTab.LIBRARY
            }
            if (currentTab == TopTab.HOME || currentTab == TopTab.SEARCH) {
                vm.closeBrowseDetail()
                vm.clearHomeSearch()
                currentTab = TopTab.LIBRARY
            }
        }
    }

    LaunchedEffect(openDownloadsRequestCount) {
        if (openDownloadsRequestCount > 0 && openDownloadsRequestCount != lastHandledOpenDownloadsCount) {
            lastHandledOpenDownloadsCount = openDownloadsRequestCount
            if (sheetController.isExpanded) {
                sheetController.close(reduceAnimation = prefs.reduceAnimation)
            }
            activePlaylistDetail = null
            showAudioOutputSheet = false
            showPipelineInspector = false
            vm.dismissDownloadOptions()
            lastMainTab = TopTab.LIBRARY
            currentTab = TopTab.LIBRARY
            requestedLibraryTab = LibraryTab.DOWNLOADS
            requestedLibraryTabToken += 1
        }
    }

    LaunchedEffect(externalAudioUri) {
        val uri = externalAudioUri ?: return@LaunchedEffect
        onExternalAudioUriConsumed()
        vm.playExternalAudioUri(uri) {
            sheetController.open(reduceAnimation = prefs.reduceAnimation)
        }
    }

    val playInBackground: (Track, List<Track>, String) -> Unit = { track, list, _ ->
        vm.playTrack(track, list)
    }

    // Keep screen on logic
    val keepScreenOn = when (prefs.keepScreenOnMode) {
        KeepScreenOnMode.ALWAYS -> true
        KeepScreenOnMode.NOW_PLAYING -> sheetController.isExpanded
        KeepScreenOnMode.OFF -> false
    }
    LaunchedEffect(keepScreenOn) {
        onKeepScreenOnChanged(keepScreenOn)
    }

    // Status snackbars (fall back to Toast when Now Playing covers the scaffold snackbar host)
    LaunchedEffect(statusBanner) {
        statusBanner?.let { msg ->
            if (playbackState.currentTrack != null && sheetController.isSheetVisible) {
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            } else {
                snackbarHostState.showSnackbar(msg)
            }
            vm.dismissBanner()
        }
    }

    LaunchedEffect(playbackState.playbackError) {
        val err = playbackState.playbackError
        if (!err.isNullOrBlank() && err != "Refreshing stream link..." && err != "Loading stream...") {
            if (playbackState.currentTrack != null && sheetController.isSheetVisible) {
                Toast.makeText(context, err, Toast.LENGTH_LONG).show()
            } else {
                snackbarHostState.showSnackbar(
                    message = err,
                    withDismissAction = true,
                    duration = SnackbarDuration.Long
                )
            }
            vm.clearPlaybackError()
        }
    }

    // Permissions launchers (Notifications on Android 13+, Local Audio read only)
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val audioGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            results[Manifest.permission.READ_MEDIA_AUDIO] == true
        } else {
            results[Manifest.permission.READ_EXTERNAL_STORAGE] == true
        }
        if (audioGranted) {
            vm.scanLocalDevice(isManual = false)
        }
    }

    LaunchedEffect(Unit) {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
                add(Manifest.permission.READ_MEDIA_AUDIO)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    // SAF Manual Import Pickers (Audio files, Video files, Folder) + Custom Downloads
    val importAudioLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            vm.importMediaUris(uris, isVideo = false)
        }
    }

    val importVideoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            vm.importMediaUris(uris, isVideo = true)
        }
    }

    val librarySafLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            vm.addSafFolder(uri)
        }
    }

    val downloadSafLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            vm.updatePreferences {
                it.copy(
                    downloadLocationMode = DownloadLocationMode.CUSTOM_SAF,
                    downloadCustomSafUri = uri.toString()
                )
            }
        }
    }

    val exportBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        uri?.let { vm.exportBackupToUri(it) }
    }

    val restoreBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { vm.restoreBackupFromUri(it) }
    }

    val wallpaperPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                val savedPath = withContext(Dispatchers.IO) {
                    copyWallpaperToInternalStorage(context, uri)
                }
                if (savedPath != null) {
                    vm.updatePreferences {
                        it.copy(
                            wallpaperEnabled = true,
                            customWallpaperPath = savedPath
                        )
                    }
                }
            }
        }
    }

    LaunchedEffect(playbackState.currentTrack == null) {
        if (playbackState.currentTrack == null) {
            sheetController.resetClosedImmediate()
        }
    }

    val isNowPlayingVisible by remember {
        derivedStateOf { playbackState.currentTrack != null && sheetController.isSheetVisible }
    }
    val isExpandedPastMidpoint by remember {
        derivedStateOf { isNowPlayingVisible && sheetController.expandProgress > 0.35f }
    }
    val selectMainTab: (TopTab) -> Unit = { target ->
        lastMainTab = target
        currentTab = target
        isBottomBarCollapsed = false
        vm.closeBrowseDetail()
        activePlaylistDetail = null
    }
    val openSettingsFromCurrent: () -> Unit = {
        if (currentTab == TopTab.HOME || currentTab == TopTab.LIBRARY || currentTab == TopTab.SEARCH) {
            lastMainTab = currentTab
        }
        currentTab = TopTab.SETTINGS
        isBottomBarCollapsed = false
        vm.closeBrowseDetail()
        activePlaylistDetail = null
    }
    val openPartyFrom: (TopTab) -> Unit = { origin ->
        partyReturnTab = origin
        currentTab = TopTab.PARTY
        isBottomBarCollapsed = false
        vm.closeBrowseDetail()
        activePlaylistDetail = null
    }
    val openSearchAndCollapse: () -> Unit = {
        selectMainTab(TopTab.SEARCH)
        if (sheetController.isSheetVisible) {
            sheetController.close(prefs.reduceAnimation)
        }
    }
    val navigateTabAndCollapse: (String) -> Unit = { tabKey ->
        TopTab.entries.firstOrNull { it.name == tabKey }?.let { target ->
            when (target) {
                TopTab.SETTINGS -> openSettingsFromCurrent()
                TopTab.PARTY -> openPartyFrom(
                    if (currentTab == TopTab.SETTINGS) TopTab.SETTINGS else lastMainTab
                )
                else -> selectMainTab(target)
            }
            if (sheetController.isSheetVisible) {
                sheetController.close(prefs.reduceAnimation)
            }
        }
    }
    val voiceHost = rememberVoiceSessionHost(
        spokenFeedbackEnabled = prefs.voiceSpokenFeedbackEnabled,
        onSetDucking = vm::setVoiceDucking,
        onExecuteCommand = { transcript ->
            vm.executeVoiceCommand(
                rawText = transcript,
                onOpenSearchScreen = openSearchAndCollapse,
                onNavigateTab = navigateTabAndCollapse,
                onSetNowPlayingOpen = { open ->
                    if (open) {
                        if (vm.playbackState.value.currentTrack != null) {
                            sheetController.open(prefs.reduceAnimation)
                        }
                    } else if (sheetController.isSheetVisible) {
                        sheetController.close(prefs.reduceAnimation)
                    }
                }
            )
        }
    )
    val voicePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            voiceHost.startListening()
        } else {
            val msg = context.getString(R.string.voice_permission_denied)
            if (isNowPlayingVisible || voiceHost.isVisible) {
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            } else {
                coroutineScope.launch {
                    snackbarHostState.showSnackbar(msg)
                }
            }
        }
    }
    val launchVoiceWithPermission: () -> Unit = {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            voiceHost.startListening()
        } else {
            voicePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    LaunchedEffect(prefs.voiceButtonEnabled) {
        if (!prefs.voiceButtonEnabled && voiceHost.isVisible) {
            voiceHost.dismiss()
        }
    }
    val targetVoiceBlurDp = if (
        voiceHost.isVisible &&
        !prefs.reduceDynamicBlur &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    ) 18.dp else 0.dp
    val voiceBackdropBlurDp by animateDpAsState(
        targetValue = targetVoiceBlurDp,
        animationSpec = tween(durationMillis = if (prefs.reduceAnimation) 0 else 200),
        label = "voice_backdrop_blur"
    )
    val voiceBackdropModifier = if (
        voiceBackdropBlurDp > 0.dp &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    ) {
        Modifier.blur(voiceBackdropBlurDp)
    } else {
        Modifier
    }
    val useDarkOverlayBars = isExpandedPastMidpoint || voiceHost.isVisible
    LaunchedEffect(useDarkOverlayBars) {
        onNowPlayingBarStyleChanged(useDarkOverlayBars)
    }
    val shouldHideStatusBar = isExpandedPastMidpoint && prefs.hideStatusBarInPlayer && !voiceHost.isVisible
    LaunchedEffect(shouldHideStatusBar) {
        onHideStatusBarChanged(shouldHideStatusBar)
    }
    if (isNowPlayingVisible) {
        BackHandler { sheetController.close(prefs.reduceAnimation) }
    } else if (currentTab == TopTab.PARTY && !voiceHost.isVisible) {
        BackHandler {
            currentTab = partyReturnTab
        }
    } else if (currentTab == TopTab.HOME &&
        homeSearchQuery.isNotBlank() &&
        !voiceHost.isVisible &&
        activePlaylistDetail == null &&
        browseDetailState is BrowseDetailUiState.Hidden
    ) {
        BackHandler { vm.clearHomeSearch() }
    } else if (currentTab == TopTab.SEARCH &&
        !voiceHost.isVisible &&
        activePlaylistDetail == null &&
        browseDetailState is BrowseDetailUiState.Hidden
    ) {
        BackHandler {
            selectMainTab(
                if (prefs.appMode == com.example.data.model.AppMode.LOCAL_ONLY) {
                    TopTab.LIBRARY
                } else {
                    TopTab.HOME
                }
            )
        }
    }

    val density = LocalDensity.current
    val miniCornerPx = remember(density) { with(density) { 22.dp.toPx() } }
    val expectedSlotConfigKey = remember(
        prefs.nowPlayingSkin,
        prefs.vinylFinish,
        prefs.vinylLandscapeFullDisc,
        sheetController.containerWidthPx.toInt(),
        sheetController.containerHeightPx.toInt()
    ) {
        "${prefs.nowPlayingSkin.name}_${prefs.vinylFinish.name}_${prefs.vinylLandscapeFullDisc}_${sheetController.containerWidthPx.toInt()}x${sheetController.containerHeightPx.toInt()}"
    }

    val updateMiniArtFromScreenRect: (androidx.compose.ui.geometry.Rect) -> Unit = { screenRect ->
        if (!sheetController.isDraggingSheet &&
            sheetController.containerWidthPx > 0f &&
            sheetController.containerHeightPx > 0f &&
            (sheetController.miniArtSlot == null || sheetController.artworkMorphProgress < 0.01f)
        ) {
            val p = if (prefs.reduceAnimation) 0f else sheetController.artworkMorphProgress
            val bgScale = 1f - 0.035f * p
            val ty = sheetController.miniPlayerVisuals().first
            val unscaled = unscaleRectFromCenteredContainer(
                leftPx = screenRect.left,
                topPx = screenRect.top,
                rightPx = screenRect.right,
                bottomPx = screenRect.bottom,
                containerWidthPx = sheetController.containerWidthPx,
                containerHeightPx = sheetController.containerHeightPx,
                scale = bgScale,
                translationY = ty
            )
            sheetController.updateMiniArtSlot(
                ArtworkVisualSlot(
                    leftPx = unscaled.leftPx,
                    topPx = unscaled.topPx,
                    rightPx = unscaled.rightPx,
                    bottomPx = unscaled.bottomPx,
                    cutShape = ArtworkCutShape.CIRCLE,
                    cornerRadiusPx = miniCornerPx,
                    configKey = "mini"
                )
            )
        }
    }

    val updateMiniAnchorFromScreenY: (Float) -> Unit = { topY ->
        if (!sheetController.isDraggingSheet &&
            sheetController.containerHeightPx > 0f &&
            (sheetController.measuredAnchorTopPx < 0f || sheetController.artworkMorphProgress < 0.01f)
        ) {
            val p = if (prefs.reduceAnimation) 0f else sheetController.artworkMorphProgress
            val bgScale = (1f - 0.035f * p).coerceAtLeast(0.5f)
            val cy = sheetController.containerHeightPx * 0.5f
            val unscaledTop = ((topY - cy) / bgScale) + cy
            sheetController.updateMiniAnchorTop(unscaledTop)
        }
    }

    val rootBoundsRegistry = remember { FocusedTextBoundsRegistry() }
    SharedTransitionLayout(modifier = Modifier.fillMaxSize()) {
        CompositionLocalProvider(
            LocalSharedTransitionScope provides this,
            LocalFocusedTextBoundsRegistry provides rootBoundsRegistry,
            LocalTrackVideoAvailability provides trackVideoAvailability
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .autoDismissKeyboardOnTapOutside(rootBoundsRegistry)
                    .onSizeChanged { sheetController.updateContainerSize(it.width.toFloat(), it.height.toFloat()) }
            ) {
                val rootBackdropLayer = rememberGraphicsLayer()
                var rootBackdropCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
                val shouldCaptureRootBackdrop = (showPipelineInspector || showAudioOutputSheet || downloadSheetState != null) &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(voiceBackdropModifier)
                        .onGloballyPositioned { coords -> rootBackdropCoords = coords }
                        .drawWithContent {
                            if (shouldCaptureRootBackdrop &&
                                !rootBackdropLayer.isReleased &&
                                size.width >= 1f &&
                                size.height >= 1f
                            ) {
                                rootBackdropLayer.record {
                                    this@drawWithContent.drawContent()
                                }
                                drawLayer(rootBackdropLayer)
                            } else {
                                drawContent()
                            }
                        }
                ) {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            val p = if (prefs.reduceAnimation) 0f else sheetController.artworkMorphProgress
                            val scale = 1f - 0.035f * p
                            scaleX = scale
                            scaleY = scale
                        }
                ) {
                    val containerMaxWidthDp = maxWidth
                    val useSideRail = containerMaxWidthDp >= 600.dp
                    val isMainBrowseTab = currentTab == TopTab.HOME ||
                        currentTab == TopTab.LIBRARY ||
                        currentTab == TopTab.SEARCH
                    val hasBlockingDetailOpen = browseDetailState !is BrowseDetailUiState.Hidden ||
                        activePlaylistDetail != null
                    val showTopGlassActions = isMainBrowseTab && !hasBlockingDetailOpen
                    val showFloatingNavBar = !useSideRail && isMainBrowseTab
                    val collapseTarget = if (showFloatingNavBar && isBottomBarCollapsed) 1f else 0f
                    val collapseProgress by animateFloatAsState(
                        targetValue = collapseTarget,
                        animationSpec = if (prefs.reduceAnimation) {
                            snap()
                        } else {
                            spring(dampingRatio = 0.86f, stiffness = 360f)
                        },
                        label = "bottom_chrome_collapse"
                    )
                    val topActionsEndPadding = if (prefs.voiceButtonEnabled) 118.dp else 64.dp
                    val backdropLayer = rememberGraphicsLayer()
                    var backdropCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
                    var navBarHeightPx by remember { mutableIntStateOf(0) }
                    LaunchedEffect(showFloatingNavBar) {
                        if (!showFloatingNavBar) navBarHeightPx = 0
                    }
                    val shouldCaptureBackdrop = prefs.liquidGlassEnabled &&
                        !isExpandedPastMidpoint &&
                        (playbackState.currentTrack != null || showTopGlassActions || showFloatingNavBar) &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .onGloballyPositioned { coords -> backdropCoords = coords }
                            .drawWithContent {
                                if (shouldCaptureBackdrop &&
                                    !backdropLayer.isReleased &&
                                    size.width >= 1f &&
                                    size.height >= 1f
                                ) {
                                    backdropLayer.record {
                                        this@drawWithContent.drawContent()
                                    }
                                    drawLayer(backdropLayer)
                                } else {
                                    drawContent()
                                }
                            }
                    ) {
                    val currentAmbientPalette = rememberAmbientPalette(playbackState.currentTrack)
                    WallpaperBackgroundLayer(
                        enabled = prefs.wallpaperEnabled,
                        customWallpaperPath = prefs.customWallpaperPath,
                        blurDp = prefs.wallpaperBlurDp,
                        dimAlpha = prefs.wallpaperDimAlpha,
                        useDynamicArtworkColor = prefs.dynamicArtworkWallpaperEnabled,
                        dynamicPalette = currentAmbientPalette,
                        modifier = Modifier.fillMaxSize()
                    )

                    val bottomChromeScrollConnection = remember(showFloatingNavBar, isNowPlayingVisible) {
                        object : NestedScrollConnection {
                            private var accumulatedDy = 0f
                            private val collapseThresholdPx = 24f
                            private val expandThresholdPx = 18f

                            override fun onPostScroll(
                                consumed: Offset,
                                available: Offset,
                                source: NestedScrollSource
                            ): Offset {
                                if (!showFloatingNavBar || isNowPlayingVisible) {
                                    return Offset.Zero
                                }
                                if (source == NestedScrollSource.UserInput) {
                                    // At top edge pulling downward -> always expand
                                    if (available.y > 4f && consumed.y >= 0f) {
                                        accumulatedDy = 0f
                                        if (isBottomBarCollapsed) isBottomBarCollapsed = false
                                        return Offset.Zero
                                    }
                                    val dy = consumed.y
                                    if (dy != 0f) {
                                        // Reset accumulator when scroll direction reverses
                                        if ((dy < 0f && accumulatedDy > 0f) || (dy > 0f && accumulatedDy < 0f)) {
                                            accumulatedDy = 0f
                                        }
                                        accumulatedDy += dy
                                        if (accumulatedDy <= -collapseThresholdPx) {
                                            if (!isBottomBarCollapsed) isBottomBarCollapsed = true
                                            accumulatedDy = 0f
                                        } else if (accumulatedDy >= expandThresholdPx) {
                                            if (isBottomBarCollapsed) isBottomBarCollapsed = false
                                            accumulatedDy = 0f
                                        }
                                    }
                                }
                                return Offset.Zero
                            }
                        }
                    }
                    val detailResetKey = when {
                        browseDetailState is BrowseDetailUiState.Loaded ->
                            "browse_${(browseDetailState as BrowseDetailUiState.Loaded).detail.title}"
                        activePlaylistDetail != null -> "playlist_${activePlaylistDetail?.id}"
                        else -> "main"
                    }
                    LaunchedEffect(showFloatingNavBar, detailResetKey) {
                        isBottomBarCollapsed = false
                    }
                    val snackbarBottomOffset = when {
                        showFloatingNavBar && isBottomBarCollapsed -> 82.dp
                        showFloatingNavBar && playbackState.currentTrack != null -> 168.dp
                        showFloatingNavBar -> 96.dp
                        playbackState.currentTrack != null -> 92.dp
                        else -> 20.dp
                    }

                    Scaffold(
                        containerColor = if (prefs.wallpaperEnabled) {
                            Color.Transparent
                        } else {
                            MaterialTheme.colorScheme.background
                        },
                        contentColor = MaterialTheme.colorScheme.onBackground,
                        contentWindowInsets = WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Top + WindowInsetsSides.Horizontal
                        ),
                        snackbarHost = {
                            SnackbarHost(
                                hostState = snackbarHostState,
                                modifier = Modifier
                                    .navigationBarsPadding()
                                    .padding(bottom = snackbarBottomOffset)
                            )
                        }
                    ) { innerPadding ->
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                        ) {
                            if (useSideRail && isMainBrowseTab) {
                                val railTabs = if (prefs.appMode == com.example.data.model.AppMode.LOCAL_ONLY) {
                                    listOf(TopTab.LIBRARY)
                                } else {
                                    listOf(TopTab.HOME, TopTab.LIBRARY, TopTab.SEARCH)
                                }
                                val navRailItemColors = if (prefs.wallpaperEnabled) {
                                    NavigationRailItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.onSurface,
                                        selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                        indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f),
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
                                    )
                                } else {
                                    NavigationRailItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                        selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                        indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                NavigationRail(
                                    containerColor = if (prefs.wallpaperEnabled) {
                                        Color.Black.copy(alpha = 0.34f)
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    },
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .navigationBarsPadding()
                                ) {
                                    Spacer(Modifier.height(12.dp))
                                    railTabs.forEach { tab ->
                                        val selected = currentTab == tab
                                        NavigationRailItem(
                                            selected = selected,
                                            onClick = { selectMainTab(tab) },
                                            icon = {
                                                Icon(
                                                    imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                    contentDescription = tab.label
                                                )
                                            },
                                            label = { Text(tab.label) },
                                            colors = navRailItemColors,
                                            modifier = Modifier.testTag("nav_rail_${tab.name.lowercase()}")
                                        )
                                    }
                                }
                            }

                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxSize()
                                            .nestedScroll(bottomChromeScrollConnection)
                                    ) {
                                        when (currentTab) {
                                            TopTab.HOME -> HomeScreen(
                                                homeState = homeFeedState,
                                                authState = googleAuthState,
                                                prefs = prefs,
                                                pipelineState = pipelineState,
                                                currentTrackId = playbackState.currentTrack?.id,
                                                recentPlayedTracks = recentlyPlayedTracks,
                                                onPlayRecentTrack = { t, list -> vm.playTrack(t, list) },
                                                onShuffleRecentTracks = vm::shuffleAll,
                                                onRefresh = { vm.loadHomeFeed(forceRefresh = true) },
                                                onLoadMore = vm::loadMoreHomeFeed,
                                                onPlaySong = vm::playShelfSong,
                                                onPlayNext = vm::enqueueShelfSongNext,
                                                onAddToQueue = vm::enqueueShelfSongLater,
                                                onToggleLike = vm::toggleLikeShelfSong,
                                                onDownload = vm::downloadShelfSong,
                                                onOpenBrowse = vm::openShelfOrBrowse,
                                                onOpenSearch = { selectMainTab(TopTab.SEARCH) },
                                                onOpenPipelineInspector = { showPipelineInspector = true },
                                                onPrewarmVisibleTracks = vm::prewarmVisibleTracks,
                                                onPrewarmVisibleShelfItems = vm::prewarmVisibleShelfItems,
                                                searchQuery = homeSearchQuery,
                                                searchResults = homeSearchResults,
                                                searchPlaylists = homeSearchPlaylists,
                                                searchSourceNote = homeSearchSourceNote,
                                                searchError = homeSearchError,
                                                isSearching = isSearchingHome,
                                                likedTrackIds = likedTrackIds,
                                                selectedMoodId = selectedMoodId,
                                                moodPlaylistsState = moodPlaylistsState,
                                                onSelectMood = vm::selectMood,
                                                onRetryMoodPlaylists = vm::retryMoodPlaylists,
                                                onSearchQueryChange = vm::setHomeSearchQuery,
                                                onSubmitSearch = { q -> vm.submitHomeSearch(q) },
                                                onClearSearch = vm::clearHomeSearch,
                                                onPlaySearchTrack = { t, list -> vm.playTrack(t, list) },
                                                onToggleLikeTrack = vm::toggleLike,
                                                onPlayTrackNext = vm::enqueueNext,
                                                onAddTrackToQueue = vm::enqueueLater,
                                                onDownloadTrack = { t -> vm.downloadTrack(t) },
                                                onHideTrack = vm::hideTrack,
                                                downloadStatusByTrackId = downloadStatusByTrackId,
                                                topActionsEndPadding = topActionsEndPadding
                                            )

                                            TopTab.LIBRARY -> LibraryScreen(
                                                tracks = visibleTracks,
                                                likedTracks = likedTracks,
                                                hiddenTracks = hiddenTracks,
                                                hiddenFolders = hiddenFolders,
                                                hiddenAlbumArtists = hiddenAlbumArtists,
                                                folders = folders,
                                                playlists = playlists,
                                                playlistTracksMap = playlistTracksMap,
                                                downloads = downloads,
                                                downloadMetas = downloadMetas,
                                                selectedTrackIds = selectedIds,
                                                currentTrackId = playbackState.currentTrack?.id,
                                                isScanning = isScanning,
                                                onPlayTrack = playInBackground,
                                                onShuffleTracks = vm::shuffleAll,
                                                onToggleLike = vm::toggleLike,
                                                onMoveLiked = vm::moveLikedTrack,
                                                onReorderLikedTracks = vm::reorderLikedTracks,
                                                onPlayNext = vm::enqueueNext,
                                                onAddToQueue = vm::enqueueLater,
                                                onDownload = { t -> vm.downloadTrack(t) },
                                                onSaveTags = vm::saveEditedTags,
                                                onLoadEditableLyrics = vm::loadEditableLyricsForTrack,
                                                onFormatLrcForExport = vm::formatLrcForExport,
                                                onSaveTrackLyrics = vm::saveCustomLyricsForTrack,
                                                onRemoveOnlineLyrics = vm::removeOnlineLyricsForTrack,
                                                onHideTrack = vm::hideTrack,
                                                onRestoreTrack = vm::restoreTrack,
                                                onDeleteTrack = vm::deleteTrack,
                                                onStartRadio = vm::startRadioFromTrack,
                                                onChangeArtworkFromUri = { t, uri -> vm.changeTrackArtworkFromUri(t, uri) },
                                                onRemoveFromLibrary = vm::removeTrackFromLibrary,
                                                onFinalizeDeleteFromMobile = vm::finalizeDeleteFromMobile,
                                                onToggleSelection = vm::toggleTrackSelection,
                                                onInvertSelection = vm::invertSelection,
                                                onClearSelection = vm::clearSelection,
                                                onCreatePlaylist = vm::createPlaylist,
                                                onAddTrackToPlaylist = vm::addTrackToPlaylist,
                                                onOpenPlaylist = { pl -> activePlaylistDetail = pl },
                                                onScanDevice = {
                                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                                        permissionLauncher.launch(
                                                            arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
                                                        )
                                                    } else {
                                                        permissionLauncher.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
                                                    }
                                                    vm.scanLocalDevice(isManual = true)
                                                },
                                                onImportAudio = {
                                                    importAudioLauncher.launch(arrayOf("audio/*", "application/ogg"))
                                                },
                                                onImportVideo = {
                                                    importVideoLauncher.launch(arrayOf("video/*"))
                                                },
                                                onImportFolder = { librarySafLauncher.launch(null) },
                                                onRemoveFolder = vm::removeFolder,
                                                onRemoveFolderAndTracks = { entry ->
                                                    vm.removeFolderAndTracks(
                                                        folderPath = entry.path,
                                                        displayName = entry.displayName,
                                                        tracksInFolder = entry.tracks,
                                                        safFolder = entry.removableSafFolder
                                                    )
                                                },
                                                onRestoreHiddenFolder = vm::restoreHiddenFolder,
                                                onDeleteHiddenFolder = vm::deleteHiddenFolder,
                                                onHideAlbumArtist = vm::hideAlbumArtist,
                                                onRestoreHiddenAlbumArtist = vm::restoreHiddenAlbumArtist,
                                                onDeleteHiddenAlbumArtist = vm::deleteHiddenAlbumArtist,
                                                fastScrollMode = prefs.libraryFastScrollMode,
                                                showCachedSongsFolder = prefs.showCachedSongsFolder,
                                                cachedOnlineSongs = cachedOnlineSongs,
                                                onRemoveCachedSong = vm::removeCachedSong,
                                                onPauseDownload = { dl -> vm.pauseDownload(dl.id) },
                                                onResumeDownload = { dl -> vm.resumeDownload(dl.id) },
                                                onStopDownload = { dl -> vm.stopDownload(dl.id) },
                                                onRemoveDownload = { dl -> vm.removeDownload(dl.id) },
                                                onDeleteDownloadFromStorage = { dl, targetTrack, savedUri ->
                                                    vm.deleteDownloadAndStorage(dl.id, targetTrack, savedUri)
                                                },
                                                requestedTab = requestedLibraryTab,
                                                requestedTabToken = requestedLibraryTabToken,
                                                playNextOnSwipe = prefs.playNextOnSwipe,
                                                topActionsEndPadding = topActionsEndPadding
                                            )

                                            TopTab.SEARCH -> SearchScreen(
                                                query = searchQuery,
                                                searchSource = searchSource,
                                                enabledAddonCount = addonServers.count { it.isEnabled },
                                                localMatches = localMatches,
                                                streamingResults = streamingResults,
                                                onlinePlaylists = searchOnlinePlaylists,
                                                streamingSourceNote = streamingSourceNote,
                                                isSearchingStream = isSearchingStream,
                                                currentTrackId = playbackState.currentTrack?.id,
                                                onQueryChange = vm::setSearchQuery,
                                                onSearchSourceChange = vm::setSearchSource,
                                                onSearchStreaming = { vm.searchStreaming() },
                                                onOpenPlaylist = { playlistItem ->
                                                    vm.openShelfOrBrowse(playlistItem.title, playlistItem.browseId, playlistItem.params, emptyList())
                                                },
                                                onImportPlaylistUrl = vm::importPlaylistUrl,
                                                onPlayTrack = playInBackground,
                                                onShuffleTracks = vm::shuffleAll,
                                                onToggleLike = vm::toggleLike,
                                                onPlayNext = vm::enqueueNext,
                                                onAddToQueue = vm::enqueueLater,
                                                onDownload = { t -> vm.downloadTrack(t) },
                                                onHideTrack = vm::hideTrack,
                                                onPrewarmVisibleTracks = vm::prewarmVisibleTracks,
                                                onBack = null,
                                                topActionsEndPadding = topActionsEndPadding
                                            )

                                            TopTab.PARTY -> PartyScreen(
                                                partyState = partyState,
                                                queue = playbackState.queue,
                                                currentIndex = playbackState.currentIndex,
                                                canUndoQueue = playbackState.canUndoQueueChange,
                                                authState = googleAuthState,
                                                serverUrl = prefs.partyServerUrl,
                                                onSignInGoogle = { showGoogleSignIn = true },
                                                onSignOutGoogle = vm::signOutGoogle,
                                                onUpdateServerUrl = { url ->
                                                    vm.updatePreferences { it.copy(partyServerUrl = url.trim()) }
                                                },
                                                onStartParty = vm::startParty,
                                                onJoinParty = vm::joinParty,
                                                onLeaveParty = vm::leaveParty,
                                                onExportPartyQueue = vm::exportPartyQueue,
                                                onRemoveFromQueue = vm::removeFromQueue,
                                                onUndoQueue = vm::undoQueueChange,
                                                onPlayFromQueue = { t -> vm.playTrack(t, playbackState.queue) },
                                                onBack = { currentTab = partyReturnTab }
                                            )

                                            TopTab.SETTINGS -> SettingsScreen(
                                                prefs = prefs,
                                                authState = googleAuthState,
                                                dacProfiles = dacProfiles,
                                                addonServers = addonServers,
                                                diagnosticLogs = diagnosticLogs,
                                                onSignInGoogle = { showGoogleSignIn = true },
                                                onSignOutGoogle = vm::signOutGoogle,
                                                onUpdatePrefs = vm::updatePreferences,
                                                onPickWallpaper = {
                                                    wallpaperPickerLauncher.launch(
                                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                                    )
                                                },
                                                onRemoveWallpaper = {
                                                    clearCustomWallpapers(context)
                                                    vm.updatePreferences {
                                                        it.copy(
                                                            wallpaperEnabled = false,
                                                            customWallpaperPath = null
                                                        )
                                                    }
                                                },
                                                onResetDefaultWallpaper = {
                                                    clearCustomWallpapers(context)
                                                    vm.updatePreferences {
                                                        it.copy(
                                                            wallpaperEnabled = true,
                                                            customWallpaperPath = null
                                                        )
                                                    }
                                                },
                                                onPickDownloadSafFolder = { downloadSafLauncher.launch(null) },
                                                onOpenPipelineInspector = { showPipelineInspector = true },
                                                onAddAddonServer = vm::addAddonServer,
                                                onDeleteAddonServer = vm::deleteAddonServer,
                                                onExportBackup = { exportBackupLauncher.launch("artsie_backup.json") },
                                                onRestoreBackup = { restoreBackupLauncher.launch(arrayOf("application/json", "*/*")) },
                                                onExportDiagnostics = vm::exportDiagnosticLogFile,
                                                sleepTimerRemainingMs = playbackState.sleepTimerRemainingMs,
                                                onSetSleepTimerMinutes = vm::setSleepTimer,
                                                songCacheBytes = songCacheBytes,
                                                imageCacheBytes = imageCacheBytes,
                                                onRefreshStorageStats = vm::refreshStorageStats,
                                                onClearSongCache = vm::clearSongCache,
                                                onClearImageCache = vm::clearImageCache,
                                                integrationsState = integrationsState,
                                                integrationBusy = integrationBusy,
                                                spotifyPlaylists = spotifyPlaylists,
                                                onOpenSpotifyWebSignIn = { showSpotifySignIn = true },
                                                onSaveSpotifySpDc = vm::saveSpotifySpDc,
                                                onDisconnectSpotify = vm::disconnectSpotify,
                                                onToggleDisableSpotifyCanvas = vm::setDisableSpotifyCanvas,
                                                onTogglePrioritizeSpotifyCanvas = vm::setPrioritizeSpotifyCanvas,
                                                onLoadSpotifyPlaylists = vm::loadSpotifyPlaylists,
                                                onImportSpotifyPlaylist = vm::importSpotifyPlaylist,
                                                onOpenDiscordWebSignIn = { showDiscordSignIn = true },
                                                onSaveDiscordToken = vm::saveDiscordToken,
                                                onDisconnectDiscord = vm::disconnectDiscord,
                                                onDismissDiscordWarning = vm::dismissDiscordWarning,
                                                onUpdateDiscordPrefs = vm::updateDiscordPrefs,
                                                onToggleListenBrainz = vm::setListenBrainzEnabled,
                                                onSaveListenBrainzToken = vm::saveListenBrainzToken,
                                                onDisconnectListenBrainz = vm::disconnectListenBrainz,
                                                onBack = {
                                                    currentTab = if (prefs.appMode == com.example.data.model.AppMode.LOCAL_ONLY) {
                                                        TopTab.LIBRARY
                                                    } else {
                                                        lastMainTab
                                                    }
                                                },
                                                onOpenListenTogether = { openPartyFrom(TopTab.SETTINGS) },
                                                dynamicAmbientPalette = currentAmbientPalette,
                                                onClearLocalLibrary = vm::clearLocalLibrary
                                            )
                                        }

                                        // Inline Song / Album / Artist / Shelf detail view (keeps MiniPlayerBar visible!)
                                        YouTubeBrowseDetailDialog(
                                            state = browseDetailState,
                                            currentTrackId = playbackState.currentTrack?.id,
                                            wallpaperEnabled = prefs.wallpaperEnabled,
                                            customWallpaperPath = prefs.customWallpaperPath,
                                            wallpaperBlurDp = prefs.wallpaperBlurDp,
                                            wallpaperDimAlpha = prefs.wallpaperDimAlpha,
                                            dynamicArtworkWallpaperEnabled = prefs.dynamicArtworkWallpaperEnabled,
                                            dynamicAmbientPalette = currentAmbientPalette,
                                            onDismiss = vm::closeBrowseDetail,
                                            onRetry = { title, browseId, params ->
                                                vm.openShelfOrBrowse(title, browseId, params)
                                            },
                                            onLoadMore = vm::loadMoreBrowseDetail,
                                            onPlaySong = vm::playShelfSong,
                                            onShuffleSongs = { items ->
                                                val tracks = items.filter { !it.videoId.isNullOrBlank() }.map { it.toTrack() }
                                                vm.shuffleAll(tracks)
                                            },
                                            onPlayNext = vm::enqueueShelfSongNext,
                                            onAddToQueue = vm::enqueueShelfSongLater,
                                            onToggleLike = vm::toggleLikeShelfSong,
                                            onDownload = vm::downloadShelfSong,
                                            onOpenSubBrowse = { title, browseId, params ->
                                                vm.openShelfOrBrowse(title, browseId, params)
                                            },
                                            onPrewarmVisibleShelfItems = vm::prewarmVisibleShelfItems,
                                            downloadStatusByTrackId = downloadStatusByTrackId,
                                            likedTrackIds = likedTrackIds
                                        )

                                        // Inline Local Playlist detail view (keeps MiniPlayerBar visible!)
                                        activePlaylistDetail?.let { pl ->
                                            val plTracks by vm.observePlaylistTracks(pl.id).collectAsStateWithLifecycle(initialValue = emptyList())
                                            InlinePlaylistDetailView(
                                                playlist = pl,
                                                tracks = plTracks,
                                                currentTrackId = playbackState.currentTrack?.id,
                                                wallpaperEnabled = prefs.wallpaperEnabled,
                                                customWallpaperPath = prefs.customWallpaperPath,
                                                wallpaperBlurDp = prefs.wallpaperBlurDp,
                                                wallpaperDimAlpha = prefs.wallpaperDimAlpha,
                                                dynamicArtworkWallpaperEnabled = prefs.dynamicArtworkWallpaperEnabled,
                                                dynamicAmbientPalette = currentAmbientPalette,
                                                onBack = { activePlaylistDetail = null },
                                                onPlayTrack = { t -> vm.playTrack(t, plTracks) },
                                                onPlayAll = { plTracks.firstOrNull()?.let { vm.playTrack(it, plTracks) } },
                                                onShuffleAll = { vm.shuffleAll(plTracks) },
                                                onToggleLike = vm::toggleLike,
                                                onPlayNext = vm::enqueueNext,
                                                onAddToQueue = vm::enqueueLater,
                                                onDownload = { t -> vm.downloadTrack(t, pl.name) },
                                                onHide = vm::hideTrack,
                                                onStartRadio = vm::startRadioFromTrack
                                            )
                                        }

                                    }
                                }
                            }
                    }

                    // Floating top-right Liquid Glass Voice (left) and Account Profile / Settings (right) orbs
                    if (showTopGlassActions) {
                        LiquidGlassTopActions(
                            showVoiceButton = prefs.voiceButtonEnabled,
                            voiceActive = voiceHost.isVisible,
                            authState = googleAuthState,
                            onVoiceClick = launchVoiceWithPermission,
                            onSettingsClick = openSettingsFromCurrent,
                            backdropLayer = if (shouldCaptureBackdrop) backdropLayer else null,
                            backdropCoordsProvider = { backdropCoords },
                            reduceAnimation = prefs.reduceAnimation,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .statusBarsPadding()
                                .padding(top = 8.dp, end = 14.dp)
                        )
                    }

                    val showSearchOrb = showFloatingNavBar && prefs.appMode != com.example.data.model.AppMode.LOCAL_ONLY
                    val orbSize = 56.dp
                    val bottomRowPadH = 12.dp
                    val bottomRowGap = 8.dp
                    val bottomRowPadV = 10.dp
                    val expandedNavHeightDp = with(density) {
                        if (navBarHeightPx > 0) navBarHeightPx.toDp() else orbSize
                    }

                    // Single floating Liquid Glass mini-player pill rendered as a sibling above the recorded backdrop.
                    // Smoothly glides down onto the bottom row between the collapsed active-tab orb and Search orb.
                    playbackState.currentTrack?.let { activeTrack ->
                        val miniKey = "mini_${activeTrack.id}"
                        val miniModifier = when {
                            useSideRail -> Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                                .padding(start = if (isMainBrowseTab) 88.dp else 16.dp, end = 16.dp, bottom = 14.dp)
                                .widthIn(max = 560.dp)
                            showFloatingNavBar -> {
                                val startPad = lerp(bottomRowPadH, bottomRowPadH + orbSize + bottomRowGap, collapseProgress)
                                val collapsedEndPad = if (showSearchOrb) bottomRowPadH + orbSize + bottomRowGap else bottomRowPadH
                                val endPad = lerp(bottomRowPadH, collapsedEndPad, collapseProgress)
                                val miniBottomPad = lerp(bottomRowPadV + expandedNavHeightDp + 10.dp, bottomRowPadV, collapseProgress)
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .navigationBarsPadding()
                                    .padding(start = startPad, end = endPad, bottom = miniBottomPad)
                                    .widthIn(max = 560.dp)
                            }
                            else -> Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 12.dp)
                                .widthIn(max = 560.dp)
                        }
                        MiniPlayerBar(
                            track = activeTrack,
                            isPlaying = playbackState.isPlaying,
                            positionFlow = vm.playbackPositionMs,
                            durationMs = playbackState.durationMs,
                            pipelineState = pipelineState,
                            sharedKey = miniKey,
                            onOpenNowPlaying = {
                                activeSharedKey = miniKey
                                sheetController.open(prefs.reduceAnimation)
                            },
                            onTogglePlayPause = vm::togglePlayPause,
                            onNext = vm::skipNext,
                            miniTranslationYProvider = { sheetController.miniPlayerVisuals().first },
                            miniAlphaProvider = { sheetController.miniPlayerVisuals().second },
                            artworkAlphaProvider = {
                                sheetController.miniArtworkAlpha(
                                    expectedTargetConfigKey = expectedSlotConfigKey,
                                    isVideoMode = playbackState.isVideoModeActive || prefs.reduceAnimation
                                )
                            },
                            onArtworkBoundsMeasured = updateMiniArtFromScreenRect,
                            onAnchorTopMeasured = updateMiniAnchorFromScreenY,
                            onBeginDrag = sheetController::beginMiniDrag,
                            onDragDelta = sheetController::dragMiniBy,
                            onEndDrag = { vy -> sheetController.endMiniDrag(vy, prefs.reduceAnimation) },
                            backdropLayer = if (shouldCaptureBackdrop) backdropLayer else null,
                            backdropCoordsProvider = { backdropCoords },
                            reduceDynamicBlur = false,
                            reduceAnimation = prefs.reduceAnimation,
                            compactProgress = if (showFloatingNavBar) collapseProgress else 0f,
                            modifier = miniModifier
                        )
                    }

                    // Floating Liquid Glass bottom tab pill (Home, Offline) + separate Search orb
                    if (showFloatingNavBar) {
                        val bottomNavTabs = if (prefs.appMode == com.example.data.model.AppMode.LOCAL_ONLY) {
                            listOf(TopTab.LIBRARY)
                        } else {
                            listOf(TopTab.HOME, TopTab.LIBRARY)
                        }
                        val pillSelectedTab = if (currentTab == TopTab.SEARCH) {
                            lastMainTab.takeIf { it in bottomNavTabs } ?: bottomNavTabs.first()
                        } else {
                            currentTab
                        }
                        val navItems = bottomNavTabs.map { tab ->
                            FloatingNavTabItem(
                                id = tab.name,
                                label = tab.label,
                                selectedIcon = tab.selectedIcon,
                                unselectedIcon = tab.unselectedIcon,
                                isSelected = currentTab == tab,
                                testTag = "nav_tab_${tab.name.lowercase()}",
                                onClick = { selectMainTab(tab) }
                            )
                        }
                        val fallbackActiveItem = FloatingNavTabItem(
                            id = pillSelectedTab.name,
                            label = pillSelectedTab.label,
                            selectedIcon = pillSelectedTab.selectedIcon,
                            unselectedIcon = pillSelectedTab.unselectedIcon,
                            isSelected = true,
                            testTag = "nav_tab_${pillSelectedTab.name.lowercase()}",
                            onClick = { selectMainTab(pillSelectedTab) }
                        )
                        val maxExpandedPillWidth = (containerMaxWidthDp - bottomRowPadH * 2 - if (showSearchOrb) orbSize + bottomRowGap else 0.dp)
                            .coerceAtLeast(orbSize)
                            .coerceAtMost(360.dp)
                        val animatedPillWidth = lerp(maxExpandedPillWidth, orbSize, collapseProgress)

                        LiquidGlassFloatingNavBar(
                            items = navItems,
                            backdropLayer = if (shouldCaptureBackdrop) backdropLayer else null,
                            backdropCoordsProvider = { backdropCoords },
                            collapseProgress = collapseProgress,
                            activeFallbackItem = fallbackActiveItem,
                            onCollapsedClick = {
                                isBottomBarCollapsed = false
                                if (currentTab == TopTab.SEARCH) {
                                    selectMainTab(pillSelectedTab)
                                }
                            },
                            reduceAnimation = prefs.reduceAnimation,
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .navigationBarsPadding()
                                .padding(start = bottomRowPadH, bottom = bottomRowPadV)
                                .width(animatedPillWidth)
                                .onSizeChanged { navBarHeightPx = it.height }
                        )

                        if (showSearchOrb) {
                            LiquidGlassSearchOrb(
                                label = TopTab.SEARCH.label,
                                isSelected = currentTab == TopTab.SEARCH,
                                onClick = { selectMainTab(TopTab.SEARCH) },
                                backdropLayer = if (shouldCaptureBackdrop) backdropLayer else null,
                                backdropCoordsProvider = { backdropCoords },
                                reduceAnimation = prefs.reduceAnimation,
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .navigationBarsPadding()
                                    .padding(end = bottomRowPadH, bottom = bottomRowPadV)
                            )
                        }
                    }
                        }

                if (isNowPlayingVisible) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                alpha = (sheetController.artworkMorphProgress * 0.62f).coerceIn(0f, 0.62f)
                            }
                            .background(Color.Black)
                    )

                    val currentSharedKey = playbackState.currentTrack?.let { "mini_${it.id}" } ?: activeSharedKey
                    val mediaController by vm.mediaControllerFlow.collectAsStateWithLifecycle()
                    NowPlayingScreen(
                        playbackState = playbackState,
                        positionFlow = vm.playbackPositionMs,
                        pipelineState = pipelineState,
                        prefs = prefs,
                        lyricsDoc = lyricsDoc,
                        canUndoSync = canUndoSync,
                        mediaController = mediaController ?: vm.getMediaController(),
                        sharedKey = currentSharedKey,
                        onBack = { sheetController.close(prefs.reduceAnimation) },
                        onSelectSkin = { skin -> vm.updatePreferences { it.copy(nowPlayingSkin = skin) } },
                        onSelectVinylFinish = { finish -> vm.updatePreferences { it.copy(vinylFinish = finish) } },
                        onSelectSpeakerDesign = { design -> vm.updatePreferences { it.copy(speakerDesign = design) } },
                        onToggleSpinCoverArt = { spin -> vm.updatePreferences { it.copy(spinCoverArt = spin) } },
                        onToggleVinylCoverDynamicBlur = { enabled -> vm.updatePreferences { it.copy(vinylCoverDynamicBlur = enabled) } },
                        onToggleVinylFullDisc = { full -> vm.updatePreferences { it.copy(vinylLandscapeFullDisc = full) } },
                        onSelectQueueTrack = { chosen -> vm.playTrack(chosen, playbackState.queue) },
                        onPrewarmVisibleTracks = vm::prewarmVisibleTracks,
                        onTogglePlayPause = vm::togglePlayPause,
                        onSeekTo = vm::seekTo,
                        onNext = vm::skipNext,
                        onPrevious = vm::skipPrevious,
                        onSwipePrevious = vm::skipPreviousTrack,
                        onToggleShuffle = vm::toggleShuffle,
                        onCycleRepeat = vm::cycleRepeatMode,
                        onToggleLike = vm::toggleLike,
                        onDownload = { t -> vm.downloadTrack(t) },
                        onSetVolumePercent = vm::setVolumePercent,
                        onSetSleepTimer = vm::setSleepTimer,
                        onToggleVideoMode = vm::toggleVideoMode,
                        onSelectVideoQuality = vm::selectVideoQuality,
                        onOpenPipelineInspector = { showPipelineInspector = true },
                        onOpenAudioOutput = {
                            vm.refreshAudioDevices()
                            showAudioOutputSheet = true
                        },
                        onOpenVoiceCommand = launchVoiceWithPermission,
                        onUpdatePosterLyricsOptions = { fontSizeSp, position, lineCount ->
                            vm.updatePreferences {
                                it.copy(
                                    posterLyricsFontSizeSp = fontSizeSp,
                                    posterLyricsPosition = position,
                                    posterLyricsLineCount = lineCount
                                )
                            }
                        },
                        onToggleRomanize = { enabled ->
                            vm.updatePreferences { it.copy(autoRomanizeLyrics = enabled) }
                            playbackState.currentTrack?.let { vm.loadLyrics(it) }
                        },
                        onSelectLyricsStyle = { style -> vm.updatePreferences { it.copy(lyricsAnimationStyle = style) } },
                        onAdjustLyricsOffset = vm::adjustLyricsOffset,
                        onResetLyricsOffset = vm::resetLyricsOffset,
                        onAutoSyncLyrics = vm::autoSyncLyricsToCurrentPosition,
                        onUndoLyricsSync = vm::undoLyricsSync,
                        onSaveCustomLyrics = vm::saveCustomLyrics,
                        onRemoveOnlineLyrics = vm::removeOnlineLyrics,
                        onRestoreOnlineLyrics = vm::restoreOnlineLyrics,
                        onTapSyncLine = vm::tapSyncLine,
                        onSaveEditedTags = vm::saveEditedTags,
                        onLoadEditableLyrics = vm::loadEditableLyricsForTrack,
                        onFormatLrcForExport = vm::formatLrcForExport,
                        onSaveTrackLyrics = vm::saveCustomLyricsForTrack,
                        onRemoveOnlineLyricsForTrack = vm::removeOnlineLyricsForTrack,
                        onSearchCoverArt = vm::searchOnlineCoverArt,
                        onApplyCoverArt = vm::applyOnlineCoverArt,
                        onRemoveFromLibrary = vm::removeTrackFromLibrary,
                        onFinalizeDeleteFromMobile = vm::finalizeDeleteFromMobile,
                        sheetOffsetPxProvider = { sheetController.currentOffsetPx },
                        sheetAlphaProvider = { sheetController.sheetCardAlpha },
                        sheetCornerRadiusDpProvider = { sheetController.sheetCornerRadiusDp },
                        expectedSlotConfigKey = expectedSlotConfigKey,
                        onTargetArtworkSlotMeasured = sheetController::updateTargetArtSlot,
                        targetArtworkAlphaProvider = {
                            sheetController.targetArtworkAlpha(
                                expectedTargetConfigKey = expectedSlotConfigKey,
                                isVideoMode = playbackState.isVideoModeActive || prefs.reduceAnimation
                            )
                        },
                        onCollapseDragStart = sheetController::beginSheetCollapseDrag,
                        onCollapseDragDelta = sheetController::dragSheetCollapseBy,
                        onCollapseDragEnd = { vy -> sheetController.endSheetCollapseDrag(vy, prefs.reduceAnimation) }
                    )

                    val morphTrack = playbackState.currentTrack
                    val suppressMorph = prefs.reduceAnimation || playbackState.isVideoModeActive
                    if (!suppressMorph && morphTrack != null) {
                        FloatingMorphingArtworkOverlay(
                            track = morphTrack,
                            fromSlotProvider = { sheetController.miniArtSlot },
                            toSlotProvider = { sheetController.detachedTargetArtSlot() },
                            progressProvider = { sheetController.artworkHandoffProgress },
                            alphaProvider = {
                                sheetController.morphOverlayAlpha(
                                    expectedTargetConfigKey = expectedSlotConfigKey,
                                    isVideoMode = suppressMorph
                                )
                            },
                            miniCornerPx = miniCornerPx
                        )
                    }
                }
                }

                VoiceCommandOverlay(
                    state = voiceHost.state,
                    reduceAnimation = prefs.reduceAnimation,
                    onDismiss = voiceHost::dismiss,
                    onPrimaryOrbClick = {
                        when (voiceHost.state) {
                            is VoiceSessionState.Result,
                            is VoiceSessionState.Unavailable -> launchVoiceWithPermission()
                            else -> voiceHost.onPrimaryOrbClick()
                        }
                    },
                    onExampleCommandClick = voiceHost::submitCommand,
                    onSearchFallbackClick = { query ->
                        vm.setSearchSource(SearchSource.ONLINE)
                        vm.setSearchQuery(query)
                        vm.searchStreaming(SearchSource.ONLINE)
                        openSearchAndCollapse()
                        voiceHost.dismiss()
                    }
                )
                AnimatedVisibility(
                    visible = showAudioOutputSheet,
                    enter = fadeIn(tween(if (prefs.reduceAnimation) 0 else 180)) +
                        slideInVertically(tween(if (prefs.reduceAnimation) 0 else 240)) { it / 2 },
                    exit = fadeOut(tween(if (prefs.reduceAnimation) 0 else 150)) +
                        slideOutVertically(tween(if (prefs.reduceAnimation) 0 else 180)) { it / 2 },
                    modifier = Modifier.fillMaxSize()
                ) {
                    AudioOutputBottomSheet(
                        availableOutputs = availableOutputs,
                        activeOutput = activeOutput,
                        pipelineState = pipelineState,
                        volumePercent = playbackState.volumePercent,
                        spatialAudioEnabled = prefs.spatialAudioEnabled,
                        onSelectOutput = vm::selectOutputDevice,
                        onOpenCastPicker = {
                            val openedMediaOutput = runCatching {
                                val panelIntent = Intent("com.android.settings.panel.action.MEDIA_OUTPUT")
                                    .putExtra("com.android.settings.panel.extra.PACKAGE_NAME", context.packageName)
                                context.startActivity(panelIntent)
                            }.isSuccess
                            if (!openedMediaOutput) {
                                val openedBt = runCatching {
                                    context.startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
                                }.isSuccess
                                if (!openedBt) {
                                    Toast.makeText(context, "Cast picker unavailable on this device", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        onOpenListenTogether = {
                            showAudioOutputSheet = false
                            sheetController.close(reduceAnimation = prefs.reduceAnimation)
                            openPartyFrom(lastMainTab)
                        },
                        onToggleSpatialAudio = {
                            vm.updatePreferences { it.copy(spatialAudioEnabled = !it.spatialAudioEnabled) }
                        },
                        onSetVolumePercent = vm::setVolumePercent,
                        onOpenAudioPipeline = {
                            showAudioOutputSheet = false
                            showPipelineInspector = true
                        },
                        onDismiss = { showAudioOutputSheet = false },
                        backdropLayer = if (shouldCaptureRootBackdrop) rootBackdropLayer else null,
                        backdropCoordsProvider = { rootBackdropCoords },
                        accentTint = MaterialTheme.colorScheme.primary,
                        reduceAnimation = prefs.reduceAnimation
                    )
                }

                AnimatedVisibility(
                    visible = showPipelineInspector,
                    enter = fadeIn(tween(if (prefs.reduceAnimation) 0 else 160)),
                    exit = fadeOut(tween(if (prefs.reduceAnimation) 0 else 140)),
                    modifier = Modifier.fillMaxSize()
                ) {
                    AudioPipelineInspectorDialog(
                        pipelineState = pipelineState,
                        availableOutputs = availableOutputs,
                        activeOutput = activeOutput,
                        onSelectOutput = vm::selectOutputDevice,
                        onRefreshDevices = vm::refreshAudioDevices,
                        backdropLayer = if (shouldCaptureRootBackdrop) rootBackdropLayer else null,
                        backdropCoordsProvider = { rootBackdropCoords },
                        accentTint = MaterialTheme.colorScheme.primary,
                        reduceAnimation = prefs.reduceAnimation,
                        onOpenAudioSettings = {
                            showPipelineInspector = false
                            sheetController.close(reduceAnimation = prefs.reduceAnimation)
                            openSettingsFromCurrent()
                        },
                        onDismiss = { showPipelineInspector = false }
                    )
                }

                var retainedDownloadSheetState by remember {
                    mutableStateOf<com.example.data.model.DownloadOptionsSheetState?>(null)
                }
                if (downloadSheetState != null) {
                    retainedDownloadSheetState = downloadSheetState
                }
                AnimatedVisibility(
                    visible = downloadSheetState != null,
                    enter = fadeIn(tween(if (prefs.reduceAnimation) 0 else 180)) +
                        slideInVertically(tween(if (prefs.reduceAnimation) 0 else 240)) { it / 3 },
                    exit = fadeOut(tween(if (prefs.reduceAnimation) 0 else 150)) +
                        slideOutVertically(tween(if (prefs.reduceAnimation) 0 else 180)) { it / 3 },
                    modifier = Modifier.fillMaxSize()
                ) {
                    retainedDownloadSheetState?.let { sheetState ->
                        DownloadOptionsSheet(
                            state = sheetState,
                            prefs = prefs,
                            backdropLayer = if (shouldCaptureRootBackdrop) rootBackdropLayer else null,
                            backdropCoordsProvider = { rootBackdropCoords },
                            reduceAnimation = prefs.reduceAnimation,
                            onDismiss = vm::dismissDownloadOptions,
                            onRename = vm::renamePendingDownload,
                            onChangeFolder = { downloadSafLauncher.launch(null) },
                            onSelectFormat = vm::selectDownloadFormat,
                            onRetryFormats = vm::retryLoadDownloadFormats,
                            onConfirmDownload = vm::confirmPendingDownload
                        )
                    }
                }
            }
        }
    }

    if (showGoogleSignIn) {
        GoogleSignInWebViewDialog(
            onSessionCaptured = { cookies ->
                showGoogleSignIn = false
                vm.onGoogleSessionCaptured(cookies)
            },
            onDismiss = { showGoogleSignIn = false }
        )
    }

    if (showSpotifySignIn) {
        SpotifySignInWebViewDialog(
            onSessionCaptured = { session ->
                showSpotifySignIn = false
                vm.saveSpotifySession(
                    rawSpDc = session.spDc,
                    accessToken = session.accessToken,
                    expiresAtMs = session.expiresAtMs,
                    fromWebView = true
                )
            },
            onDismiss = { showSpotifySignIn = false }
        )
    }

    if (showDiscordSignIn) {
        DiscordSignInWebViewDialog(
            onTokenCaptured = { token ->
                showDiscordSignIn = false
                vm.saveDiscordToken(token)
            },
            onDismiss = { showDiscordSignIn = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InlinePlaylistDetailView(
    playlist: Playlist,
    tracks: List<Track>,
    currentTrackId: String?,
    wallpaperEnabled: Boolean,
    customWallpaperPath: String?,
    wallpaperBlurDp: Float,
    wallpaperDimAlpha: Float,
    dynamicArtworkWallpaperEnabled: Boolean = false,
    dynamicAmbientPalette: com.example.ui.theme.AmbientPalette? = null,
    onBack: () -> Unit,
    onPlayTrack: (Track) -> Unit,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit = {},
    onToggleLike: (Track) -> Unit,
    onPlayNext: (Track) -> Unit,
    onAddToQueue: (Track) -> Unit,
    onDownload: (Track) -> Unit,
    onHide: (Track) -> Unit,
    onStartRadio: (Track) -> Unit = {}
) {
    BackHandler(onBack = onBack)

    Box(modifier = Modifier.fillMaxSize()) {
        WallpaperBackgroundLayer(
            enabled = wallpaperEnabled,
            customWallpaperPath = customWallpaperPath,
            blurDp = wallpaperBlurDp,
            dimAlpha = wallpaperDimAlpha,
            useDynamicArtworkColor = dynamicArtworkWallpaperEnabled,
            dynamicPalette = dynamicAmbientPalette,
            modifier = Modifier.fillMaxSize()
        )
        Scaffold(
            containerColor = if (wallpaperEnabled) Color.Transparent else MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                TopAppBar(
                    windowInsets = WindowInsets(0, 0, 0, 0),
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = if (wallpaperEnabled) Color.Transparent else MaterialTheme.colorScheme.surface,
                        scrolledContainerColor = if (wallpaperEnabled) Color.Black.copy(alpha = 0.28f) else MaterialTheme.colorScheme.surface,
                        titleContentColor = MaterialTheme.colorScheme.onSurface,
                        navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
                        actionIconContentColor = MaterialTheme.colorScheme.onSurface
                    ),
                    title = {
                        Text(
                            text = playlist.name,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                    actions = {
                        if (tracks.isNotEmpty()) {
                            TextButton(
                                onClick = onShuffleAll,
                                modifier = Modifier.testTag("playlist_detail_shuffle_all_btn")
                            ) {
                                Icon(Icons.Filled.Shuffle, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Shuffle")
                            }
                            TextButton(onClick = onPlayAll) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = null)
                                Text("Play All")
                            }
                        }
                    }
                )
            }
        ) { innerPadding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(
                    bottom = 180.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                )
            ) {
                if (tracks.isEmpty()) {
                    item {
                        Text(
                            text = "No tracks in this playlist yet.",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(20.dp)
                        )
                    }
                } else {
                    items(tracks, key = { it.id }, contentType = { "playlist_track" }) { track ->
                        val key = "pl_${playlist.id}_${track.id}"
                        TrackRowItem(
                            track = track,
                            isCurrent = track.id == currentTrackId,
                            sharedKey = key,
                            onPlay = { onPlayTrack(track) },
                            onToggleLike = { onToggleLike(track) },
                            onPlayNext = { onPlayNext(track) },
                            onAddToQueue = { onAddToQueue(track) },
                            onDownload = { onDownload(track) },
                            onEditTags = {},
                            onHide = { onHide(track) },
                            onAddToPlaylist = {},
                            onStartRadio = { onStartRadio(track) }
                        )
                    }
                }
            }
        }
    }
}
