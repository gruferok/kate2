package com.katplus.app

import android.os.Bundle
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.katplus.app.data.gdrive.LockState
import com.katplus.app.ui.lock.LockOverlay
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.*
import androidx.navigation.compose.rememberNavController
import dagger.hilt.android.AndroidEntryPoint
import com.vkontakte.music.R
import com.katplus.app.data.session.UserSession
import com.katplus.app.ui.auth.LoginScreen
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.music.components.MiniPlayer
import com.katplus.app.ui.music.MusicPlayerScreen
import com.katplus.app.ui.music.screens.DownloadsScreen
import com.katplus.app.ui.music.screens.LibraryScreen
import com.katplus.app.ui.music.screens.LikedScreen
import com.katplus.app.ui.music.screens.FriendsScreen
import com.katplus.app.ui.music.screens.PlaylistScreen
import com.katplus.app.ui.music.screens.SearchScreen
import com.katplus.app.ui.theme.KatPlusTheme
import com.katplus.app.ui.theme.Void
import com.katplus.app.ui.theme.Pink

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @javax.inject.Inject
    lateinit var userSession: UserSession

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleAuthIntent(intent)
        setContent {
            KatPlusTheme {
                MainScreen(userSession)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAuthIntent(intent)
    }

    private fun handleAuthIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "katplus-auth") return
        // VK redirects with token in URL fragment: #access_token=...&expires_in=...&user_id=...
        val fragment = data.fragment ?: return
        val params = fragment.split("&").mapNotNull {
            val parts = it.split("=", limit = 2)
            if (parts.size == 2) parts[0] to parts[1] else null
        }.toMap()
        params["access_token"]?.let { token ->
            userSession.setTokens(token, params["user_id"])
        }
    }
}

@Composable
fun MainScreen(userSession: UserSession) {
    val navController = rememberNavController()
    val viewModel: MusicViewModel = sharedMusicViewModel()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    val startDestination = if (userSession.getToken() == null) "login" else "library"

    // Global snackbar for non-error UI feedback (queue add confirmations etc).
    // The full-player screen has its own host; this one covers all the
    // tab screens where long-press additions actually happen.
    val snackbarHostState = remember { SnackbarHostState() }
    val infoMessage by viewModel.infoMessage.collectAsStateWithLifecycle()
    val lockState by viewModel.lockState.collectAsStateWithLifecycle()
    LaunchedEffect(infoMessage) {
        infoMessage?.let {
            if (currentRoute != "player") {
                snackbarHostState.showSnackbar(message = it, duration = SnackbarDuration.Short)
            }
            viewModel.clearInfoMessage()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        bottomBar = {
            if (currentRoute != "login" && currentRoute != "player") {
                // Sit MiniPlayer + nav above the 3-button system bar / gesture indicator.
                Column(modifier = Modifier.navigationBarsPadding()) {
                    MiniPlayerHost(viewModel = viewModel, onExpand = { navController.navigate("player") })
                    BottomNavigationBar(navController)
                }
            }
        },
        containerColor = Void
    ) { innerPadding ->
        Box(modifier = Modifier.padding(innerPadding)) {
            NavHost(
                navController = navController,
                startDestination = startDestination
            ) {
                composable("login") {
                    LoginScreen(
                        userSession = userSession,
                        onLoginSuccess = {
                            navController.navigate("library") {
                                popUpTo("login") { inclusive = true }
                            }
                        }
                    )
                }
                composable("library") {
                    LibraryScreen(
                        onNavigateDownloads = { navController.navigate("downloads") }
                    )
                }
                composable("downloads") {
                    DownloadsScreen(onBack = { navController.popBackStack() })
                }
                composable("search") { SearchScreen() }
                composable("playlists") {
                    PlaylistScreen(onNavigateFriends = { navController.navigate("friends") })
                }
                composable("friends") {
                    FriendsScreen(onBack = { navController.popBackStack() })
                }
                composable("liked") { LikedScreen() }
                composable("player") {
                    MusicPlayerScreen(onClose = { navController.popBackStack() })
                }
            }

            if (lockState is LockState.Locked) {
                LockOverlay(
                    message = (lockState as LockState.Locked).message,
                    onCheckNow = { viewModel.pollNow() }
                )
            }
        }
    }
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

@Composable
fun BottomNavigationBar(navController: NavHostController) {
    val items = listOf(
        Triple("library", Icons.AutoMirrored.Filled.List, "Library"),
        Triple("search", Icons.Default.Search, "Search"),
        Triple("liked", Icons.Default.Favorite, "Liked"),
        Triple("playlists", Icons.AutoMirrored.Filled.QueueMusic, "Playlists")
    )
    val currentRoute = navController.currentDestination?.route
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Void)
            .height(56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        items.forEach { (route, icon, label) ->
            val selected = currentRoute == route
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable {
                        navController.navigate(route) {
                            popUpTo(navController.graph.startDestinationId) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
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
