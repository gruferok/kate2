package com.katplus.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.flow.filterNotNull
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.katplus.app.data.gdrive.LockState
import com.katplus.app.ui.lock.LockOverlay
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavType
import androidx.navigation.compose.*
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dagger.hilt.android.AndroidEntryPoint
import com.katplus.app.data.repository.Playlist
import com.katplus.app.data.repository.VkArtist
import com.katplus.app.data.session.UserSession
import com.katplus.app.ui.auth.LoginScreen
import com.katplus.app.ui.music.DiscoveryNavigator
import com.katplus.app.ui.music.DiscoveryRoutes
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.music.components.ArtistRow
import com.katplus.app.ui.music.components.LocalTrackMenuActions
import com.katplus.app.ui.music.components.MiniPlayer
import com.katplus.app.ui.music.components.TrackMenuActions
import com.katplus.app.ui.music.MusicPlayerScreen
import com.katplus.app.ui.music.screens.ArtistScreen
import com.katplus.app.ui.music.screens.DiscoveryListScreen
import com.katplus.app.ui.music.screens.DownloadsScreen
import com.katplus.app.ui.music.screens.LibraryScreen
import com.katplus.app.ui.music.screens.LikedScreen
import com.katplus.app.ui.music.screens.PairingDialogs
import com.katplus.app.ui.music.screens.FriendsScreen
import com.katplus.app.ui.music.screens.PlaylistScreen
import com.katplus.app.ui.music.screens.SearchScreen
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.KatPlusTheme
import com.katplus.app.ui.theme.Layer
import com.katplus.app.ui.theme.Void
import com.katplus.app.ui.theme.Pink
import com.katplus.app.ui.theme.White
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @javax.inject.Inject
    lateinit var userSession: UserSession

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            KatPlusTheme {
                MainScreen(userSession)
            }
        }
    }

    // K-03 / K-03b — the `katplus-auth://` deep link handler was REMOVED.
    //
    // It took `access_token` straight out of the URL fragment and stored it as
    // the live session. Three problems, none of them fixable by checking the
    // URL a bit harder:
    //   * the activity is exported, and an intent that names the component
    //     directly is not matched against `intent-filter` at all, so the declared
    //     host/path were decoration — any installed app could plant a token
    //     (session fixation). Platform restrictions on exported components have
    //     changed between releases (`5_V11` FIX-09), which is a reason to have
    //     fewer of them, not a reason to keep this one;
    //   * there was no `state`/nonce, so even the implicit path could not tell
    //     our redirect from a forged one;
    //   * nothing in the app ever opened the OAuth page that would produce such
    //     a redirect (no WebView, no CustomTabs, no ACTION_VIEW anywhere), so the
    //     handler was unreachable except by a hostile caller. Login lives on
    //     LoginScreen and posts credentials to oauth.vk.com directly.
    //
    // If a browser-based flow is ever added, reintroduce it as: generate a
    // one-time `state` before opening the page, verify `data.host`/`data.path`
    // IN CODE, verify the nonce, call `userSession.clear()` before
    // `setTokens`, and validate the token with `users.get` before persisting it.
}

/** Bottom-bar destinations; everything else is pushed on top of one of them. */
private val TAB_ROUTES = setOf("library", "search", "liked", "playlists")

/**
 * K-22: on Android 13+ the system silently drops non-media notifications
 * (download progress, errors) until POST_NOTIFICATIONS is granted. Ask ONCE,
 * softly, from the main screen — no nagging loop: the "asked" flag is set the
 * moment the dialog is shown, and a denial never blocks playback (the
 * media-session notification is exempt from the permission).
 */
@Composable
private fun RequestNotificationPermissionOnce() {
    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("app_settings", Context.MODE_PRIVATE) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* denial is fine — we never ask again */ }
    LaunchedEffect(Unit) {
        if (prefs.getBoolean("notifications_permission_asked", false)) return@LaunchedEffect
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            prefs.edit().putBoolean("notifications_permission_asked", true).apply()
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
fun MainScreen(userSession: UserSession) {
    val navController = rememberNavController()
    val viewModel: MusicViewModel = sharedMusicViewModel()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val onPlayer = currentRoute == "player"
    val navigator = remember(navController) { DiscoveryNavigator(navController) }

    val startDestination = if (userSession.getToken().isNullOrBlank()) "login" else "library"

    RequestNotificationPermissionOnce()

    LaunchedEffect(viewModel) {
        viewModel.authRequired.collect {
            viewModel.onSessionExpired()
            if (navController.currentDestination?.route != "login") {
                navController.navigate("login") {
                    popUpTo(0) { inclusive = true }
                    launchSingleTop = true
                }
            }
        }
    }

    // The tab to highlight. Pushed screens (artist page, downloads, ...) keep
    // the tab they were opened from lit, so this remembers the last tab route
    // seen rather than matching only the current one.
    var lastTab by rememberSaveable { mutableStateOf("library") }
    LaunchedEffect(currentRoute) {
        if (currentRoute != null && currentRoute in TAB_ROUTES) lastTab = currentRoute
    }
    val selectedTab = if (currentRoute != null && currentRoute in TAB_ROUTES) currentRoute else lastTab

    // Global snackbar for UI feedback on every screen except the full player,
    // which hosts its own snackbar and clears the messages itself. Returning
    // early there (instead of clearing) matters: clearing the message from
    // here cancelled the player's snackbar the moment it appeared. Keyed on
    // onPlayer too, so a message that arrived while the player was open but
    // wasn't consumed there still shows after leaving it.
    val snackbarHostState = remember { SnackbarHostState() }
    val lockState by viewModel.lockState.collectAsStateWithLifecycle()
    // Clear BEFORE showing, inside a collector that isn't keyed on the message:
    // clearing after the snackbar meant a host torn down mid-snackbar (player
    // opened/closed) never cleared it, so the other host showed it again.
    LaunchedEffect(onPlayer) {
        if (onPlayer) return@LaunchedEffect
        viewModel.infoMessage.filterNotNull().collect { message ->
            viewModel.clearInfoMessage()
            snackbarHostState.showSnackbar(message = message, duration = SnackbarDuration.Short)
        }
    }
    LaunchedEffect(onPlayer) {
        if (onPlayer) return@LaunchedEffect
        viewModel.errorMessage.filterNotNull().collect { message ->
            viewModel.clearErrorMessage()
            snackbarHostState.showSnackbar(message = message, duration = SnackbarDuration.Short)
        }
    }

    // "Перейти к исполнителю" from any track sheet. Resolving the credited
    // artists is a network call, so repeated taps while it runs are dropped.
    val scope = rememberCoroutineScope()
    var resolvingArtist by remember { mutableStateOf(false) }
    var artistChoices by remember { mutableStateOf<List<VkArtist>>(emptyList()) }
    val trackMenuActions = remember(navigator, viewModel) {
        TrackMenuActions(
            onSimilar = { track -> track.id?.let { navigator.openSimilar(it) } },
            onArtist = { track ->
                if (!resolvingArtist) {
                    resolvingArtist = true
                    scope.launch {
                        try {
                            val artists = viewModel.resolveTrackArtists(track)
                            when {
                                artists.size == 1 -> navigator.openArtist(artists[0])
                                artists.size > 1 -> artistChoices = artists
                                else -> {
                                    // No VK artist card (local import, old
                                    // upload): search tracks by the name.
                                    val name = track.artist?.trim().orEmpty()
                                    if (name.isNotEmpty()) {
                                        viewModel.searchByArtistName(name)
                                        navigator.openSearchTab()
                                    }
                                }
                            }
                        } finally {
                            resolvingArtist = false
                        }
                    }
                }
            }
        )
    }

    // The lock overlay is a sibling drawn AFTER the Scaffold, not part of its
    // content: inside the content padding it left the bottom bar and mini
    // player uncovered and usable while the app was locked.
    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (currentRoute != "login" && currentRoute != "player") {
                    // Sit MiniPlayer + nav above the 3-button system bar / gesture indicator.
                    Column(modifier = Modifier.navigationBarsPadding()) {
                        MiniPlayerHost(
                            viewModel = viewModel,
                            onExpand = {
                                // popBackStack first: launchSingleTop only dedupes when the
                                // player is on top, so player → devices → mini player would
                                // otherwise stack a second player.
                                if (!navController.popBackStack("player", inclusive = false)) {
                                    navController.navigate("player") { launchSingleTop = true }
                                }
                            }
                        )
                        BottomNavigationBar(
                            selectedRoute = selectedTab,
                            onSelect = { route ->
                                lastTab = route
                                // Re-tapping the active tab from a page pushed on
                                // it returns to the tab's root.
                                val poppedToRoot = route == selectedTab && currentRoute != route &&
                                    navController.popBackStack(route, inclusive = false)
                                if (!poppedToRoot) {
                                    navController.navigate(route) {
                                        popUpTo(navController.graph.startDestinationId) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            }
                        )
                    }
                }
            },
            containerColor = Void
        ) { innerPadding ->
            Box(modifier = Modifier.padding(innerPadding)) {
                CompositionLocalProvider(LocalTrackMenuActions provides trackMenuActions) {
                    MainNavHost(
                        navController = navController,
                        startDestination = startDestination,
                        userSession = userSession,
                        navigator = navigator,
                        viewModel = viewModel
                    )
                }
            }
        }

        if (resolvingArtist) {
            LinearProgressIndicator(
                color = Pink,
                trackColor = Layer,
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .align(Alignment.TopCenter)
            )
        }

        if (artistChoices.isNotEmpty()) {
            ArtistChooserDialog(
                artists = artistChoices,
                onPick = { artist ->
                    artistChoices = emptyList()
                    navigator.openArtist(artist)
                },
                onDismiss = { artistChoices = emptyList() }
            )
        }

        // LAN sync pairing lives here, not in DevicesScreen: the PC can start
        // pairing while the phone shows any screen, and a PIN nobody sees
        // expires after 120 s while blocking other pairings as "busy".
        val lanSync = viewModel.lanSync
        val pairing by lanSync.pairing.collectAsStateWithLifecycle()
        PairingDialogs(
            state = pairing,
            onSubmitPin = { lanSync.submitPin(it) },
            onCancel = { lanSync.cancelPairing() },
            onDismissResult = { lanSync.dismissPairingResult() }
        )

        if (lockState is LockState.Locked) {
            LockOverlay(
                message = (lockState as LockState.Locked).message,
                onCheckNow = { viewModel.pollNow() }
            )
        }
    }
}

/**
 * The graph lives in its own composable taking only stable, remembered inputs:
 * NavHost rebuilds its graph whenever the builder lambda changes, so nothing
 * that changes per navigation (current route, snackbar state, ...) may be
 * captured in it.
 */
@Composable
private fun MainNavHost(
    navController: androidx.navigation.NavHostController,
    startDestination: String,
    userSession: UserSession,
    navigator: DiscoveryNavigator,
    viewModel: MusicViewModel
) {
    NavHost(
        navController = navController,
        startDestination = startDestination
    ) {
        composable("login") {
            LoginScreen(
                userSession = userSession,
                onLoginSuccess = {
                    viewModel.loadLibrary()
                    viewModel.loadPlaylists()
                    navController.navigate("library") {
                        popUpTo("login") { inclusive = true }
                    }
                }
            )
        }
        composable("library") {
            LibraryScreen(
                onNavigateDownloads = { navController.navigate("downloads") { launchSingleTop = true } },
                onNavigateDevices = { navController.navigate("devices") { launchSingleTop = true } },
                onLogout = {
                    viewModel.logout()
                    navController.navigate("login") {
                        popUpTo(0) { inclusive = true }
                        launchSingleTop = true
                    }
                }
            )
        }
        composable("downloads") { entry ->
            DownloadsScreen(onBack = { navigator.back(entry) })
        }
        composable("search") { SearchScreen(navigator = navigator) }
        composable("playlists") {
            PlaylistScreen(onNavigateFriends = { navController.navigate("friends") { launchSingleTop = true } })
        }
        composable("friends") { entry ->
            FriendsScreen(onBack = { navigator.back(entry) })
        }
        composable("liked") { LikedScreen() }
        composable("player") { entry ->
            MusicPlayerScreen(
                onClose = { navigator.back(entry) },
                onOpenDevices = { navController.navigate("devices") { launchSingleTop = true } }
            )
        }
        composable("devices") { entry ->
            com.katplus.app.ui.music.screens.DevicesScreen(onBack = { navigator.back(entry) })
        }

        // ── Discovery ────────────────────────────────────────────────────
        composable(
            DiscoveryRoutes.ARTIST,
            arguments = listOf(
                navArgument("artistId") { type = NavType.StringType },
                navArgument("name") { type = NavType.StringType; nullable = true; defaultValue = null }
            )
        ) { entry ->
            val args = entry.arguments
            ArtistScreen(
                artistId = args?.getString("artistId").orEmpty(),
                initialName = args?.getString("name"),
                navigator = navigator,
                onBack = { navigator.back(entry) }
            )
        }
        composable(
            DiscoveryRoutes.SIMILAR,
            arguments = listOf(navArgument("trackId") { type = NavType.StringType })
        ) { entry ->
            val trackId = entry.arguments?.getString("trackId").orEmpty()
            DiscoveryListScreen(
                listKey = viewModel.similarKey(trackId),
                fallbackTitle = "Похожие треки",
                onEnsure = { viewModel.ensureSimilar(trackId) },
                navigator = navigator,
                onBack = { navigator.back(entry) }
            )
        }
        composable(
            DiscoveryRoutes.PLAYLIST,
            arguments = listOf(
                navArgument("ownerId") { type = NavType.StringType },
                navArgument("playlistId") { type = NavType.StringType },
                navArgument("key") { type = NavType.StringType; nullable = true; defaultValue = null },
                navArgument("title") { type = NavType.StringType; nullable = true; defaultValue = null },
                navArgument("subtitle") { type = NavType.StringType; nullable = true; defaultValue = null }
            )
        ) { entry ->
            val args = entry.arguments
            val ownerId = args?.getString("ownerId").orEmpty()
            val playlistId = args?.getString("playlistId").orEmpty()
            val title = args?.getString("title")?.takeIf { it.isNotBlank() } ?: "Плейлист"
            // Rebuilt from the route alone so it survives process death; the
            // VM only needs owner/id/access key to fetch the tracks.
            val playlist = remember(ownerId, playlistId) {
                Playlist(
                    id = playlistId,
                    name = title,
                    ownerId = ownerId,
                    accessKey = args?.getString("key"),
                    coverUrl = null,
                    trackCount = 0,
                    subtitle = args?.getString("subtitle")
                )
            }
            DiscoveryListScreen(
                listKey = viewModel.remotePlaylistKey(ownerId, playlistId),
                fallbackTitle = title,
                onEnsure = { viewModel.ensureRemotePlaylist(playlist) },
                navigator = navigator,
                onBack = { navigator.back(entry) }
            )
        }
        composable(
            DiscoveryRoutes.SECTION,
            arguments = listOf(
                navArgument("sectionId") { type = NavType.StringType },
                navArgument("title") { type = NavType.StringType; nullable = true; defaultValue = null }
            )
        ) { entry ->
            val args = entry.arguments
            val sectionId = args?.getString("sectionId").orEmpty()
            val title = args?.getString("title")?.takeIf { it.isNotBlank() } ?: "Подборка"
            DiscoveryListScreen(
                listKey = viewModel.sectionKey(sectionId),
                fallbackTitle = title,
                onEnsure = { viewModel.ensureCatalogSection(sectionId, title) },
                navigator = navigator,
                onBack = { navigator.back(entry) }
            )
        }
        composable(
            DiscoveryRoutes.ARTIST_TRACKS,
            arguments = listOf(
                navArgument("artistId") { type = NavType.StringType },
                navArgument("name") { type = NavType.StringType; nullable = true; defaultValue = null }
            )
        ) { entry ->
            val args = entry.arguments
            val artistId = args?.getString("artistId").orEmpty()
            val name = args?.getString("name").orEmpty()
            DiscoveryListScreen(
                listKey = viewModel.artistTracksKey(artistId),
                fallbackTitle = "Все треки",
                onEnsure = { viewModel.ensureArtistTracks(artistId, name) },
                navigator = navigator,
                onBack = { navigator.back(entry) }
            )
        }
    }
}

/** A track credits several artists: let the user pick (main artist first, as VK lists them). */
@Composable
private fun ArtistChooserDialog(
    artists: List<VkArtist>,
    onPick: (VkArtist) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Layer,
        title = { Text("Исполнители", color = White, fontWeight = FontWeight.Bold) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                itemsIndexed(artists, key = { i, a -> "$i:${a.id}" }) { _, artist ->
                    ArtistRow(artist = artist, onClick = { onPick(artist) })
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена", color = Gray) }
        }
    )
}

@Composable
private fun MiniPlayerHost(
    viewModel: MusicViewModel,
    onExpand: () -> Unit
) {
    val track by viewModel.currentTrack.collectAsStateWithLifecycle()
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val progress by viewModel.playbackProgress.collectAsStateWithLifecycle()
    track?.let { t ->
        MiniPlayer(
            track = t,
            isPlaying = isPlaying,
            progress = progress,
            duration = t.duration ?: 0L,
            onPlayPause = { viewModel.togglePlayPause() },
            onNext = { viewModel.nextTrack() },
            onPrev = { viewModel.previousTrack() },
            onExpand = onExpand
        )
    }
}

/**
 * [selectedRoute] comes from the caller's `currentBackStackEntryAsState()`.
 * Reading `navController.currentDestination` here was not observable state:
 * under strong skipping the bar skipped every recomposition (its only
 * parameter, the NavController, never changes) and the highlight froze on the
 * start tab.
 */
@Composable
fun BottomNavigationBar(
    selectedRoute: String?,
    onSelect: (String) -> Unit
) {
    val items = listOf(
        Triple("library", Icons.AutoMirrored.Filled.List, "Library"),
        Triple("search", Icons.Default.Search, "Search"),
        Triple("liked", Icons.Default.Favorite, "Liked"),
        Triple("playlists", Icons.AutoMirrored.Filled.QueueMusic, "Playlists")
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Void)
            .height(56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        items.forEach { (route, icon, label) ->
            val selected = selectedRoute == route
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable { onSelect(route) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = Pink,
                    modifier = Modifier.size(if (selected) 22.dp else 20.dp)
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = label,
                    color = Pink,
                    fontSize = 10.sp
                )
            }
        }
    }
}
