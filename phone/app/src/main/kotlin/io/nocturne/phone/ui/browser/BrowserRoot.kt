package io.nocturne.phone.ui.browser

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import io.nocturne.phone.ui.browser.components.LocalVibeMix
import io.nocturne.phone.ui.browser.components.NocturneBottomNav
import io.nocturne.phone.ui.gap.GapSheet
import io.nocturne.phone.ui.player.MiniPlayer
import io.nocturne.phone.ui.player.NowPlayingScreen
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import io.nocturne.phone.ui.home.HomeScreen
import io.nocturne.phone.ui.home.HomeVMFactory
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.flow.first
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import io.nocturne.phone.ui.theme.JetBrainsMono
import androidx.compose.ui.text.withStyle
import androidx.navigation.navArgument
import io.nocturne.phone.data.AppContainer
import io.nocturne.phone.player.PlayerVMFactory
import io.nocturne.phone.player.PlayerViewModel
import io.nocturne.phone.ui.search.SearchOverlay
import io.nocturne.phone.ui.system.RotationScreen
import io.nocturne.phone.ui.system.StatsScreen
import io.nocturne.phone.ui.system.StorageScreen
import io.nocturne.phone.ui.system.SyncScreen
import io.nocturne.phone.ui.system.UtilityBar

/**
 * Top-level browser surface. Hosts the three-tab bottom bar plus detail
 * destinations. AppRoot mounts this once it has confirmed metaTreeUri is
 * persisted AND the DB has at least one track.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserRoot(
    container: AppContainer,
    requestPlay: (() -> Unit) -> Unit,
) {
    // requestPlay is the AppRoot-hosted gate's submission
    // lambda. Tap-to-play sites below wrap their playback action inside
    // requestPlay { ... } so the FirstPlayNotifGate decides whether to show the
    // rationale (first time) or run immediately.
    val vm: BrowserViewModel = viewModel(factory = BrowserVMFactory(container))
    val playerVm: PlayerViewModel = viewModel(factory = PlayerVMFactory(container))
    DisposableEffect(playerVm) {
        playerVm.connect()
        onDispose { playerVm.disconnect() }
    }
    val nav = rememberNavController()

    // Cold-start reset. `rememberNavController` persists the back stack across
    // process death, and `onPlayStarted` pushes NOW_PLAYING — so an app that
    // Android reclaimed while the player was open reopens on the player, with
    // nothing playing. That contradicts the rule stated for `inUtility` below:
    // process death should reset to browse for predictability. Anything still
    // playing stays one tap away on the mini-player.
    //
    // Fires once, after the graph publishes its first entry (the flow suspends
    // until the NavHost below has composed, so currentBackStackEntry is never
    // read as null here).
    LaunchedEffect(Unit) {
        // A rotation recreates the activity too; that is not a cold start.
        if (container.browserShown) return@LaunchedEffect
        container.browserShown = true
        val restored = nav.currentBackStackEntryFlow.first()
        if (restored.destination.route == Routes.NOW_PLAYING) {
            if (!nav.popBackStack(Routes.HOME, false)) {
                nav.navigate(Routes.HOME) { popUpTo(0) }
            }
        }
    }
    var showSearch by remember { mutableStateOf(false) }
    // the System affordance is now an in-place utility
    // mode toggle (◇ → ◆) instead of a routed hub. `inUtility` flips the shell
    // to render UtilityBar + inline rotation/sync/storage/stats content; the
    // bottom nav + mini-player hide while in utility. plain `remember` (not
    // Saveable) is intentional — utility mode is an ephemeral focus state and
    // process death / rotation should reset to browse for predictability.
    var inUtility by remember { mutableStateOf(false) }
    var activeUtility by remember { mutableStateOf("rotation") }
    // Hold the mini-player → unpin directly, with an undo snackbar. The unpin is staged in PlayerViewModel and only written
    // once the snackbar goes away without undo.
    val snackbarHostState = remember { androidx.compose.material3.SnackbarHostState() }
    val snackScope = androidx.compose.runtime.rememberCoroutineScope()
    // Friction log, opened from the app's launcher shortcut.
    var showGapSheet by rememberSaveable { mutableStateOf(false) }
    val gapRequested by container.gapRequests.collectAsStateWithLifecycle()
    LaunchedEffect(gapRequested) {
        if (gapRequested) {
            showGapSheet = true
            container.gapRequests.value = false
        }
    }
    // System back exits utility mode rather than the app — utility is an
    // overlay state, not a navigation destination.
    BackHandler(enabled = inUtility) { inUtility = false }

    // Hold a song anywhere, then "vibe shuffle".
    val startVibeMix: (String) -> Unit = { trackId ->
        showSearch = false
        inUtility = false
        requestPlay {
            playerVm.playVibe(trackId)
            nav.navigate(Routes.NOW_PLAYING) { launchSingleTop = true }
        }
    }

    androidx.compose.runtime.CompositionLocalProvider(LocalVibeMix provides startVibeMix) {
    Box(modifier = Modifier.fillMaxSize()) {
        // Track the active route so we can hide the bottom-bar (nav + mini-player)
        // on the NowPlaying / detail screens that own their own bottom chrome.
        // Utility mode is hosted in-place (no route change) — its chrome is
        // gated separately via `inUtility` below.
        val currentRoute = nav.currentBackStackEntryAsState().value?.destination?.route
        val isFullscreen = currentRoute == Routes.NOW_PLAYING

        // Live mini-player visibility — drives both the inclusion of the
        // mini-row in the bottom-bar slot AND its content.
        val activeController = playerVm.controller.collectAsStateWithLifecycle().value
        var hasMediaItem by remember(activeController) {
            mutableStateOf(activeController?.currentMediaItem != null)
        }
        if (activeController != null) {
            DisposableEffect(activeController) {
                val listener = object : androidx.media3.common.Player.Listener {
                    override fun onMediaItemTransition(
                        mediaItem: androidx.media3.common.MediaItem?,
                        reason: Int,
                    ) {
                        hasMediaItem = mediaItem != null
                    }
                    override fun onTimelineChanged(
                        timeline: androidx.media3.common.Timeline,
                        reason: Int,
                    ) {
                        hasMediaItem = activeController.currentMediaItem != null
                    }
                }
                activeController.addListener(listener)
                onDispose { activeController.removeListener(listener) }
            }
        }

        // Queue actions shared by every list that can queue (tracks, albums,
        // stats, search): "play next" and "add to queue", one toast each.
        val toastCtx = androidx.compose.ui.platform.LocalContext.current
        val queueScope = androidx.compose.runtime.rememberCoroutineScope()
        val playNextWithToast: (io.nocturne.phone.data.db.entity.TrackEntity) -> Unit = { track ->
            playerVm.playNextTrack(track)
            android.widget.Toast.makeText(toastCtx, "Playing next", android.widget.Toast.LENGTH_SHORT).show()
        }
        val enqueueWithToast: (io.nocturne.phone.data.db.entity.TrackEntity) -> Unit = { track ->
            playerVm.enqueueTrack(track)
            android.widget.Toast.makeText(toastCtx, "Added to queue", android.widget.Toast.LENGTH_SHORT).show()
        }
        val playNextAlbum: (String) -> Unit = { albumId ->
            queueScope.launch {
                playerVm.playNext(vm.tracksByAlbumList(albumId))
                android.widget.Toast.makeText(toastCtx, "Album playing next", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        val enqueueAlbum: (String) -> Unit = { albumId ->
            queueScope.launch {
                playerVm.addToQueue(vm.tracksByAlbumList(albumId))
                android.widget.Toast.makeText(toastCtx, "Album added to queue", android.widget.Toast.LENGTH_SHORT).show()
            }
        }

        Scaffold(
            snackbarHost = {
                androidx.compose.material3.SnackbarHost(snackbarHostState) { data ->
                    androidx.compose.material3.Snackbar(
                        snackbarData = data,
                        containerColor = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        actionColor = MaterialTheme.colorScheme.primary,
                    )
                }
            },
            topBar = {
                if (!isFullscreen) {
                    Column {
                        TopAppBar(
                            title = { BrandWordmark() },
                            actions = {
                                // ◇ toggles the shell
                                // into utility mode in place (no nav, no
                                // back-stack). Active mode swaps the glyph to
                                // ◆ + primary tint so the affordance reads
                                // engaged. Text-as-glyph (JetBrains Mono is
                                // bundled — see Typography.kt) avoids adding
                                // a material-icons-extended dependency for
                                // one monogram. Positioned BEFORE Search so
                                // the glyph sits to the left of the magnifier.
                                IconButton(onClick = { inUtility = !inUtility }) {
                                    Text(
                                        text = if (inUtility) "◆" else "◇",
                                        style = MaterialTheme.typography.titleMedium.copy(
                                            fontFamily = JetBrainsMono,
                                            fontWeight = FontWeight.Normal,
                                        ),
                                        color = if (inUtility) MaterialTheme.colorScheme.primary
                                                else MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                                IconButton(onClick = { showSearch = true }) {
                                    Icon(
                                        imageVector = Icons.Default.Search,
                                        contentDescription = "Search",
                                    )
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                                titleContentColor = MaterialTheme.colorScheme.onSurface,
                                actionIconContentColor = MaterialTheme.colorScheme.onSurface,
                            ),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(androidx.compose.ui.graphics.Color(0xFFC5C0B9)),
                        )
                        // when in utility mode, render
                        // the 4-tab UtilityBar directly below the brand row so
                        // Scaffold lays content out below it without manual
                        // offset math.
                        if (inUtility) {
                            UtilityBar(
                                active = activeUtility,
                                onChange = { activeUtility = it },
                            )
                        }
                    }
                }
            },
            bottomBar = {
                if (isFullscreen || inUtility) {
                    // NowPlaying owns its own bottom transport block — no mini,
                    // no nav. Utility mode hides both so the inline rotation/
                    // sync/storage/stats content occupies the full slot below
                    // the UtilityBar.
                    return@Scaffold
                }
                // Bottom slot is mini-player (when present) stacked on top of the
                // navigation bar. Stacked in one slot so they don't overlap and
                // the mini stays anchored above the system gesture inset.
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (hasMediaItem && activeController != null) {
                        MiniPlayer(
                            controller = activeController,
                            onTap = { nav.navigate(Routes.NOW_PLAYING) },
                            onLongPress = {
                                val item = activeController.currentMediaItem ?: return@MiniPlayer
                                val token = playerVm.stageUnpin(item.mediaId)
                                snackScope.launch {
                                    try {
                                        val title = playerVm.getTrack(item.mediaId)?.title
                                            ?: item.mediaMetadata.title?.toString().orEmpty()
                                        // A newer hold replaces the visible snackbar;
                                        // the dismissed one commits its own unpin.
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        val result = snackbarHostState.showSnackbar(
                                            message = "unpinned · $title",
                                            actionLabel = "undo",
                                            duration = androidx.compose.material3.SnackbarDuration.Long,
                                        )
                                        if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
                                            playerVm.undoUnpin(token)
                                        } else {
                                            playerVm.commitUnpin(token)
                                        }
                                    } finally {
                                        // Left the screen mid-snackbar: no undo
                                        // happened, so the unpin stands.
                                        playerVm.commitUnpin(token)
                                    }
                                }
                            },
                        )
                    }
                    // Warm tan hairline separates nav from mini-player / content above.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(androidx.compose.ui.graphics.Color(0xFF837A6C)),
                    )
                    // Map active route to its tab so the selected state survives
                    // navigation into detail screens (album / artist detail).
                    val activeTabRoute: String? = when {
                        currentRoute == Routes.HOME -> Routes.HOME
                        currentRoute == Routes.TRACKS -> Routes.TRACKS
                        currentRoute == Routes.LIBRARY -> Routes.LIBRARY
                        currentRoute == Routes.ALBUM_DETAIL_PATTERN -> Routes.LIBRARY
                        currentRoute == Routes.ARTIST_DETAIL_PATTERN -> Routes.LIBRARY
                        currentRoute == Routes.GENRE_DETAIL_PATTERN -> Routes.LIBRARY
                        else -> null
                    }
                    NocturneBottomNav(
                        activeRoute = activeTabRoute,
                        onTab = { route ->
                            // On a page inside this tab: back to the tab itself.
                            if (route == activeTabRoute && nav.popBackStack(route, inclusive = false)) {
                                return@NocturneBottomNav
                            }
                            nav.navigate(route) {
                                popUpTo(nav.graph.findStartDestination().id) {
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                    )
                }
            },
        ) { padding ->

            if (inUtility) {
                // utility mode is hosted in-place
                // (no nav transition, no back-stack). The 4 sub-screens are
                // selected by activeUtility and render as inline content
                // composables below the UtilityBar slot owned by the topBar.
                Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                    when (activeUtility) {
                        "rotation" -> RotationScreen(container = container)
                        "sync"     -> SyncScreen(container = container, browserVm = vm)
                        "storage"  -> StorageScreen(container = container)
                        "stats"    -> StatsScreen(
                            container = container,
                            onPlayNext = playNextWithToast,
                            onAddToQueue = enqueueWithToast,
                        )
                    }
                }
                return@Scaffold
            }
            NavHost(
                navController = nav,
                startDestination = Routes.HOME,
                modifier = Modifier.padding(padding),
            ) {
                // Home / For You — Discovery picks and recommendations, the
                // surfaces the resolver has been computing with nowhere to show.
                composable(Routes.HOME) {
                    HomeScreen(
                        vm = viewModel(factory = HomeVMFactory(container)),
                        browser = vm,
                        onTrackTap = { track, shown ->
                            requestPlay {
                                playerVm.playFromList(shown, track)
                                nav.navigate(Routes.NOW_PLAYING)
                            }
                        },
                        onShuffle = { tracks ->
                            requestPlay {
                                playerVm.playShuffled(tracks)
                                nav.navigate(Routes.NOW_PLAYING)
                            }
                        },
                        onPlayNext = playNextWithToast,
                        onAddToQueue = enqueueWithToast,
                    )
                }
                composable(Routes.LIBRARY) {
                    LibraryScreen(
                        vm = vm,
                        albums = {
                            AlbumsScreen(
                                vm,
                                onNavigate = { id -> nav.navigate(Routes.albumDetail(id)) },
                                container = container,
                                onPlayNextAlbum = playNextAlbum,
                                onAddAlbumToQueue = enqueueAlbum,
                            )
                        },
                        artists = {
                            ArtistsScreen(
                                vm,
                                onNavigate = { id -> nav.navigate(Routes.artistDetail(id)) },
                                container = container,
                            )
                        },
                        genres = {
                            GenresScreen(vm, onOpen = { page -> nav.navigate(Routes.genreDetail(page)) })
                        },
                    )
                }
                composable(Routes.TRACKS) {
                    TracksScreen(
                        vm = vm,
                        onTrackTap = { track, shown ->
                            // Queue the list in the order it is shown (a-z /
                            // most / recent / added), not always a-z — the
                            // track after the tapped one is the one below it.
                            requestPlay {
                                playerVm.playFromList(shown, track)
                                nav.navigate(Routes.NOW_PLAYING)
                            }
                        },
                        onPlayNext = playNextWithToast,
                        onAddToQueue = enqueueWithToast,
                        container = container,
                    )
                }
                composable(
                    route = Routes.GENRE_DETAIL_PATTERN,
                    arguments = listOf(
                        navArgument("name") { type = NavType.StringType },
                        navArgument("family") { type = NavType.BoolType },
                    ),
                ) { entry ->
                    val name = entry.arguments?.getString("name") ?: return@composable
                    GenreDetailScreen(
                        page = GenrePage(name, entry.arguments?.getBoolean("family") == true),
                        vm = vm,
                        onBack = { nav.popBackStack() },
                        onTrackTap = { track, shown ->
                            requestPlay {
                                playerVm.playFromList(shown, track)
                                nav.navigate(Routes.NOW_PLAYING)
                            }
                        },
                        onShuffle = { tracks ->
                            requestPlay {
                                playerVm.playShuffled(tracks)
                                nav.navigate(Routes.NOW_PLAYING)
                            }
                        },
                        onPlayNext = playNextWithToast,
                        onAddToQueue = enqueueWithToast,
                    )
                }
                composable(
                    route = Routes.ALBUM_DETAIL_PATTERN,
                    arguments = listOf(navArgument("albumId") { type = NavType.StringType }),
                ) { entry ->
                    val id = entry.arguments?.getString("albumId") ?: return@composable
                    AlbumDetailScreen(
                        albumId = id,
                        vm = vm,
                        playerVm = playerVm,
                        requestPlay = requestPlay,
                        onBack = { nav.popBackStack() },
                        onPlayStarted = { nav.navigate(Routes.NOW_PLAYING) },
                    )
                }
                composable(
                    route = Routes.ARTIST_DETAIL_PATTERN,
                    arguments = listOf(navArgument("artistId") { type = NavType.StringType }),
                ) { entry ->
                    val id = entry.arguments?.getString("artistId") ?: return@composable
                    ArtistDetailScreen(
                        artistId = id,
                        vm = vm,
                        onBack = { nav.popBackStack() },
                        onAlbumTap = { albumId -> nav.navigate(Routes.albumDetail(albumId)) },
                        onPlayNextAlbum = playNextAlbum,
                        onAddAlbumToQueue = enqueueAlbum,
                        onTrackTap = { track ->
                            requestPlay {
                                playerVm.playSingleTrack(track)
                                nav.navigate(Routes.NOW_PLAYING)
                            }
                        },
                        onPlayNext = playNextWithToast,
                        onAddToQueue = enqueueWithToast,
                        container = container,
                    )
                }
                composable(Routes.NOW_PLAYING) {
                    val activeController = playerVm.controller.collectAsStateWithLifecycle().value
                    if (activeController != null) {
                        NowPlayingScreen(
                            controller = activeController,
                            playerVm = playerVm,
                            onBack = { nav.popBackStack() },
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background),
                        )
                    }
                }
            }
        }
        if (showSearch) {
            val pinnedIds by vm.pinnedIdSet.collectAsStateWithLifecycle()
            SearchOverlay(
                container = container,
                onDismiss = { showSearch = false },
                pinnedIds = pinnedIds,
                onPinTrack = { vm.togglePinTrack(it) },
                onPlayNext = playNextWithToast,
                onAddToQueue = enqueueWithToast,
                onUnsync = { vm.unsyncTrack(it.id) },
                onDelete = { vm.deleteTrack(it.id) },
                onTrackTap = { track ->
                    // dismiss the overlay BEFORE submitting
                    // to requestPlay so the gate's AlertDialog (if any) is not
                    // rendered behind the still-present overlay scrim.
                    showSearch = false
                    inUtility = false // it would hide the player behind its own screen
                    requestPlay {
                        playerVm.playSingleTrack(track)
                        nav.navigate(Routes.NOW_PLAYING)
                    }
                },
            )
        }
        if (showGapSheet) {
            GapSheet(
                send = { text ->
                    container.gapsWriter.emit(
                        text = text,
                        screen = "launcher",
                        track = playerVm.controller.value?.currentMediaItem?.mediaId,
                    )
                },
                onDismiss = { showGapSheet = false },
            )
        }
    }
    }
}

/**
 * Top-bar wordmark — `$ nocturne▌` prompt-style in JetBrains Mono, with the
 * prompt and cursor block in the primary accent color.
 */
@Composable
private fun BrandWordmark() {
    val nameColor = MaterialTheme.colorScheme.onSurface
    val accent = MaterialTheme.colorScheme.primary
    val cursorColor = accent
    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(color = accent)) { append("$ ") }
            withStyle(SpanStyle(color = nameColor)) { append("nocturne") }
            withStyle(SpanStyle(color = cursorColor)) { append(" ▌") }
        },
        style = MaterialTheme.typography.titleMedium.copy(fontFamily = JetBrainsMono),
    )
}
