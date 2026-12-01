package com.katplus.app.ui.music

import kotlinx.coroutines.flow.filterNotNull
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import sh.calvin.reorderable.ReorderableItem
import com.katplus.app.ui.music.components.DragHandleArea
import com.katplus.app.ui.music.components.rememberDragHandleReady
import sh.calvin.reorderable.rememberReorderableLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.LibraryAdd
import com.katplus.app.ui.music.screens.EqualizerScreen
import androidx.compose.material3.*
import coil.request.ImageRequest
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import androidx.media3.common.Player
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.katplus.app.data.remote.model.TrackObject
import com.katplus.app.ui.music.components.DynamicBackground
import com.katplus.app.ui.music.components.TrackCover
import com.katplus.app.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun MusicPlayerScreen(
    viewModel: MusicViewModel = sharedMusicViewModel(),
    onClose: () -> Unit = {},
    onOpenDevices: () -> Unit = {}
) {
    val currentTrack by viewModel.currentTrack.collectAsStateWithLifecycle()
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val playbackProgress by viewModel.playbackProgress.collectAsStateWithLifecycle()
    val shuffleEnabled by viewModel.shuffleEnabled.collectAsStateWithLifecycle()
    val repeatMode by viewModel.repeatMode.collectAsStateWithLifecycle()
    val playQueue by viewModel.playQueue.collectAsStateWithLifecycle()
    val queueSlotIds by viewModel.playQueueSlotIds.collectAsStateWithLifecycle()
    val queueIndex by viewModel.currentQueueIndex.collectAsStateWithLifecycle()
    val libraryIds by viewModel.libraryTrackIds.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    // EQ overlay state: null = normal player view; "global" = editing the
    // active profile; track id = editing per-track override. Rendered as a
    // full-screen replacement so back navigation lands back on the player.
    var eqMode by remember { mutableStateOf<String?>(null) }
    var showEqChooser by remember { mutableStateOf(false) }

    // Clear before showing (see MainScreen): a message must be consumed by
    // exactly one snackbar host even if this screen leaves mid-snackbar.
    LaunchedEffect(Unit) {
        viewModel.errorMessage.filterNotNull().collect {
            viewModel.clearErrorMessage()
            snackbarHostState.showSnackbar(message = it, duration = SnackbarDuration.Short)
        }
    }
    LaunchedEffect(Unit) {
        viewModel.infoMessage.filterNotNull().collect {
            viewModel.clearInfoMessage()
            snackbarHostState.showSnackbar(message = it, duration = SnackbarDuration.Short)
        }
    }

    // EQ overlay: full-screen replacement of the player content. Wrapping
    // here (instead of routing) keeps state-restoration trivial — when the
    // user backs out, the player is exactly where they left it.
    if (eqMode != null) {
        // System Back must close the EQ overlay like its arrow does, not pop
        // the whole player route.
        androidx.activity.compose.BackHandler { eqMode = null }
        EqualizerScreen(
            viewModel = viewModel,
            trackId = if (eqMode == "__global__") null else eqMode,
            onBack = { eqMode = null }
        )
        return
    }

    if (showEqChooser) {
        EqChooserDialog(
            hasCurrentTrack = currentTrack != null,
            onPickGlobal = {
                showEqChooser = false
                eqMode = "__global__"
            },
            onPickPerTrack = {
                showEqChooser = false
                currentTrack?.id?.let { eqMode = it }
            },
            onDismiss = { showEqChooser = false }
        )
    }

    // Left-edge swipe (or top-bar queue button) reveals the queue panel.
    // ModalNavigationDrawer handles the swipe gesture for us.
    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = Void,
                drawerContentColor = White,
                modifier = Modifier.fillMaxWidth(0.88f)
            ) {
                QueuePanel(
                    tracks = playQueue,
                    slotIds = queueSlotIds,
                    currentIndex = queueIndex,
                    libraryIds = libraryIds,
                    onPlay = { idx ->
                        viewModel.playFromQueue(idx)
                        scope.launch { drawerState.close() }
                    },
                    onRemove = { idx -> viewModel.removeFromQueue(idx) },
                    onClear = { viewModel.clearQueue() },
                    onClose = { scope.launch { drawerState.close() } },
                    onReorder = { from, to -> viewModel.reorderQueue(from, to) },
                    onAddToMyMusic = { track -> viewModel.addToMyMusic(track) }
                )
            }
        }
    ) {
        DynamicBackground(
            imageUrl = currentTrack?.customCoverPath?.takeIf { it.isNotBlank() }
                ?: currentTrack?.coverUrl,
            coverId = currentTrack?.id
        ) {
            Scaffold(
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                containerColor = Color.Transparent
            ) { paddingValues ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues)
                ) {
                    // Top bar
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = onClose) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = "Close",
                                tint = White,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = "NOW PLAYING",
                                // Soft warm white instead of cold gray — warmer, more intimate feel
                                color = Blush.copy(alpha = 0.70f),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        // LAN sync: other devices, handoff, "Слушать вместе".
                        val following by viewModel.lanSync.followingPeerId.collectAsStateWithLifecycle()
                        IconButton(onClick = onOpenDevices) {
                            Icon(
                                imageVector = Icons.Filled.Devices,
                                contentDescription = "Устройства",
                                tint = if (following != null) Pink else White,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        // EQ toggle: chooses between editing the global
                        // profile and the current track's override.
                        IconButton(onClick = { showEqChooser = true }) {
                            Icon(
                                imageVector = Icons.Filled.Tune,
                                contentDescription = "Эквалайзер",
                                tint = White,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        // Queue toggle: opens the same drawer the left-edge
                        // swipe reveals. Discoverable for users who don't try the gesture.
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                                contentDescription = "Queue",
                                tint = White,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }

                    ExpandedPlayer(
                        track = currentTrack,
                        isPlaying = isPlaying,
                        progress = playbackProgress,
                        duration = currentTrack?.duration ?: 0L,
                        shuffleEnabled = shuffleEnabled,
                        repeatMode = repeatMode,
                        onPlayPause = { viewModel.togglePlayPause() },
                        onNext = { viewModel.nextTrack() },
                        onPrevious = { viewModel.previousTrack() },
                        onSeek = { viewModel.seekTo(it) },
                        onToggleShuffle = { viewModel.toggleShuffle() },
                        onCycleRepeat = { viewModel.cycleRepeat() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    )
                }
            }
        }
    }
}

/**
 * Side-panel queue. Shows every track currently queued; the row at
 * [currentIndex] is highlighted and labelled "Сейчас играет". Tapping any row
 * jumps playback to that track; the X button removes it from the queue
 * (every row except the playing one).
 * Long-press on a row's cover starts a drag-reorder. Each row also exposes
 * a "library-add" icon when the track isn't yet in the user's VK library.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun QueuePanel(
    tracks: List<TrackObject>,
    slotIds: List<Long>,
    currentIndex: Int,
    libraryIds: Set<String>,
    onPlay: (Int) -> Unit,
    onRemove: (Int) -> Unit,
    onClear: () -> Unit,
    onClose: () -> Unit,
    onReorder: (from: Int, to: Int) -> Unit,
    onAddToMyMusic: (TrackObject) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close queue",
                    tint = White
                )
            }
            Text(
                text = "Очередь",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = White,
                modifier = Modifier.weight(1f)
            )
            if (tracks.isNotEmpty()) {
                TextButton(onClick = onClear) {
                    Text("Очистить", color = Blush)
                }
            }
        }
        HorizontalDivider(color = Border)
        if (tracks.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                        contentDescription = null,
                        modifier = Modifier.size(56.dp),
                        tint = Gray
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("Очередь пуста", color = Gray)
                }
            }
        } else {
            // Stable per-SLOT keys are required for ReorderableItem: a position-
            // based key changes on every drop and breaks the drag mid-gesture,
            // and an id-based key collapses duplicate tracks. slotIds run
            // parallel to tracks and are unique + stable across reorder.
            val lazyListState = rememberLazyListState()
            val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
                onReorder(from.index, to.index)
            }
            val dragHandleReady = rememberDragHandleReady(
                lazyListState, reorderableState
            )
            LazyColumn(state = lazyListState, modifier = Modifier.fillMaxSize()) {
                itemsIndexed(
                    items = tracks,
                    key = { idx, _ -> slotIds.getOrNull(idx) ?: "idx$idx" }
                ) { idx, track ->
                    val itemKey: Any = slotIds.getOrNull(idx) ?: "idx$idx"
                    ReorderableItem(reorderableState, key = itemKey) { _ ->
                        // Handle on the wrapper, not on the row, and only while
                        // the queue is settled — see DragHandleArea.
                        DragHandleArea(
                            enabled = dragHandleReady
                        ) {
                            QueueRow(
                                track = track,
                                isCurrent = idx == currentIndex,
                                canAddToLibrary = track.id != null && !libraryIds.contains(track.id),
                                onPlay = { onPlay(idx) },
                                onRemove = { onRemove(idx) },
                                onAddToMyMusic = { onAddToMyMusic(track) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueRow(
    track: TrackObject,
    isCurrent: Boolean,
    canAddToLibrary: Boolean,
    onPlay: () -> Unit,
    onRemove: () -> Unit,
    onAddToMyMusic: () -> Unit
) {
    // Long-press anywhere on the row starts the drag — the handle sits on the
    // wrapper Box the caller provides, which covers exactly this row. The queue
    // UI has no context-sheet long-press conflict (unlike TrackCard in
    // Liked/Library), and confining drag to the 44dp cover made the handle
    // effectively invisible to users — they'd long-press the title and nothing
    // happened.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (isCurrent) Surface else Color.Transparent)
            .clickable(onClick = onPlay)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(44.dp),
            contentAlignment = Alignment.Center
        ) {
            TrackCover(
                coverUrl = track.customCoverPath?.takeIf { it.isNotBlank() } ?: track.coverUrl,
                modifier = Modifier.fillMaxSize(),
                coverId = track.id
            )
            if (isCurrent) {
                // Subtle "now playing" overlay
                Icon(
                    imageVector = Icons.Default.GraphicEq,
                    contentDescription = null,
                    tint = Blush,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title ?: "Unknown",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (isCurrent) Blush else White,
                maxLines = 1
            )
            Text(
                text = track.artist ?: "Unknown Artist",
                style = MaterialTheme.typography.bodySmall,
                color = Gray,
                maxLines = 1
            )
        }
        // Quick "add to my music" — only shown when the track isn't already
        // in the VK library, so the user doesn't have to leave the player to
        // save a track they're hearing for the first time (e.g. from
        // recommendations).
        if (canAddToLibrary) {
            IconButton(onClick = onAddToMyMusic, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = Icons.Outlined.LibraryAdd,
                    contentDescription = "Add to my music",
                    tint = Blush,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        // No remove on the playing row: removing it shifts the next track into
        // the current slot, and the next advance (queueIndex + 1) then skips
        // that track. A same-size spacer keeps the rows aligned.
        if (isCurrent) {
            Spacer(modifier = Modifier.size(36.dp))
        } else {
            IconButton(onClick = onRemove, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Remove from queue",
                    tint = Gray,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ExpandedPlayer(
    track: TrackObject?,
    isPlaying: Boolean,
    progress: Long,
    duration: Long,
    shuffleEnabled: Boolean,
    repeatMode: Int,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeek: (Long) -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (track == null) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Ничего не играет", color = Gray)
        }
        return
    }

    // --- Pause-snap: snaps to 0.92 on pause, springs back to 1.0 on play ---
    val snapScale by animateFloatAsState(
        targetValue = if (isPlaying) 1.0f else 0.92f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy),
        label = "coverSnapScale"
    )

    // --- Breathing animation: gentle 0.97↔1.03 pulse when playing ---
    val breathTransition = rememberInfiniteTransition(label = "breathTransition")
    val breathScale by breathTransition.animateFloat(
        initialValue = 0.97f,
        targetValue = 1.03f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breathScale"
    )

    // --- Bloom glow pulse behind the cover ---
    val bloomAlpha by breathTransition.animateFloat(
        initialValue = 0.10f,
        targetValue = 0.28f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "bloomAlpha"
    )

    // Combine snap + breath: breath is only applied when playing. Read inside
    // graphicsLayer's block (draw phase), NOT here in composition: breathScale
    // changes every frame, and reading it during composition recomposed the
    // whole ExpandedPlayer every frame while playing.
    val coverScale = Modifier.graphicsLayer {
        val s = snapScale * (if (isPlaying) breathScale else 1.0f)
        scaleX = s
        scaleY = s
    }

    // Blush-to-peach gradient brush reused for play button and slider thumb
    val blushPeachGradient = Brush.linearGradient(
        colors = listOf(Blush, Peach)
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 32.dp, end = 32.dp, bottom = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly
    ) {
        // Cover art with bloom glow behind it
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
            contentAlignment = Alignment.Center
        ) {
            // Peach radial bloom — breathes gently behind the cover
            Box(
                modifier = Modifier
                    .fillMaxSize(1.05f)
                    .graphicsLayer { alpha = if (isPlaying) bloomAlpha else 0.06f }
                    .background(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Peach.copy(alpha = 0.60f),
                                Blush.copy(alpha = 0.30f),
                                Color.Transparent
                            )
                        ),
                        shape = CircleShape
                    )
                    .blur(radius = 28.dp)
            )

            // Prefer a user-set custom cover over the VK one in the hero art too.
            val heroArt = track.customCoverPath?.takeIf { it.isNotBlank() } ?: track.coverUrl
            if (heroArt.isNullOrBlank()) {
                // No artwork → show the EMO mark filling the hero square (same
                // logo used as the track-row placeholder), not a generic icon.
                androidx.compose.foundation.Image(
                    painter = androidx.compose.ui.res.painterResource(com.vkontakte.music.R.drawable.emo_logo),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize(0.85f)
                        .then(coverScale)
                        .clip(RoundedCornerShape(16.dp))
                )
            } else {
                // Cap decode resolution. Without this Coil decodes the VK
                // cover at its native size (often 600+ px) and scales down
                // to the ~320dp slot — wasted bitmap memory and a long
                // first-frame on track switch. 720 ≈ 3× density at 240dp.
                val heroKey = track.id
                    ?.takeIf { it.isNotBlank() && heroArt.startsWith("http", ignoreCase = true) }
                    ?.let { com.katplus.app.data.cache.CoverCacheKey.track(it) }
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current)
                        .data(com.katplus.app.ui.music.components.coverModel(heroArt))
                        .size(720)
                        .apply {
                            if (heroKey != null) {
                                // Share the disk entry with the 132px list
                                // thumbnails (same "vkart:<id>" key) so the hero
                                // renders offline after VK rotates the URL; the
                                // @hero memory key keeps the 720px decode from
                                // colliding with the thumbnail-sized entries.
                                diskCacheKey(heroKey)
                                memoryCacheKey("$heroKey@hero")
                            }
                        }
                        .crossfade(true)
                        .build(),
                    contentDescription = null,
                    modifier = Modifier
                        .fillMaxSize(0.85f)
                        .then(coverScale)
                        .clip(RoundedCornerShape(16.dp)),
                    contentScale = ContentScale.Crop
                )
            }
        }

        // Title / artist
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = track.title ?: "Unknown",
                modifier = Modifier
                    .fillMaxWidth()
                    .basicMarquee(),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = White,
                maxLines = 1,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(6.dp))
            // Artist: soft warm white at 65% instead of cold Gray — feels more intimate
            Text(
                text = track.artist ?: "Unknown Artist",
                modifier = Modifier
                    .fillMaxWidth()
                    .basicMarquee(),
                style = MaterialTheme.typography.titleMedium,
                color = White.copy(alpha = 0.55f),
                maxLines = 1,
                textAlign = TextAlign.Center
            )
        }

        // Progress slider. We keep a local drag-state so the thumb follows
        // the finger smoothly even though `progress` (from MediaController)
        // doesn't update until the seek lands. Without this the thumb keeps
        // snapping back to the live position mid-drag — feels like "ползунок
        // не двигается". seek fires only on release via onValueChangeFinished.
        var dragValue by remember { mutableStateOf<Float?>(null) }
        val liveFraction = if (duration > 0L) (progress.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
        Column(modifier = Modifier.fillMaxWidth()) {
            Slider(
                value = dragValue ?: liveFraction,
                onValueChange = { v -> dragValue = v },
                onValueChangeFinished = {
                    dragValue?.let { v -> if (duration > 0L) onSeek((v * duration).toLong()) }
                    dragValue = null
                },
                modifier = Modifier.fillMaxWidth(),
                colors = SliderDefaults.colors(
                    // Thumb and active track use blush — softer than harsh Pink
                    thumbColor = Blush,
                    activeTrackColor = BlushMuted,
                    inactiveTrackColor = Border
                )
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(formatTime(progress), style = MaterialTheme.typography.bodySmall, color = Gray)
                Text(formatTime(duration), style = MaterialTheme.typography.bodySmall, color = Gray)
            }
        }

        // Controls row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            // Shuffle — blush when active, gray when off
            IconButton(onClick = onToggleShuffle, modifier = Modifier.size(44.dp)) {
                Icon(
                    Icons.Default.Shuffle,
                    contentDescription = "Shuffle",
                    modifier = Modifier.size(24.dp),
                    tint = if (shuffleEnabled) Blush else Gray
                )
            }

            // Previous — 32dp icon
            IconButton(onClick = onPrevious, modifier = Modifier.size(56.dp)) {
                Icon(
                    Icons.Default.SkipPrevious,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                    tint = White
                )
            }

            // Play/Pause — blush-to-peach gradient circle with soft drop shadow
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(72.dp)
            ) {
                // Simulated soft shadow layer: slightly larger blurred circle behind
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .graphicsLayer { alpha = 0.40f }
                        .background(
                            brush = Brush.radialGradient(
                                colors = listOf(Blush, Color.Transparent)
                            ),
                            shape = CircleShape
                        )
                        .blur(radius = 12.dp)
                )
                // Gradient play button circle
                IconButton(
                    onClick = onPlayPause,
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(brush = blushPeachGradient)
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(40.dp),
                        // Dark icon on light gradient for contrast
                        tint = Color(0xFF2A1520)
                    )
                }
            }

            // Next — 32dp icon
            IconButton(onClick = onNext, modifier = Modifier.size(56.dp)) {
                Icon(
                    Icons.Default.SkipNext,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                    tint = White
                )
            }

            // Repeat — blush when active
            IconButton(onClick = onCycleRepeat, modifier = Modifier.size(44.dp)) {
                val icon = when (repeatMode) {
                    Player.REPEAT_MODE_ONE -> Icons.Default.RepeatOne
                    else -> Icons.Default.Repeat
                }
                val tint = if (repeatMode != Player.REPEAT_MODE_OFF) Blush else Gray
                Icon(
                    icon,
                    contentDescription = "Repeat",
                    modifier = Modifier.size(24.dp),
                    tint = tint
                )
            }
        }
    }
}

fun formatTime(ms: Long): String {
    val totalSeconds = ms / 1000
    val s = totalSeconds % 60
    val totalMinutes = totalSeconds / 60
    val m = totalMinutes % 60
    val h = totalMinutes / 60

    val sStr = s.toString().padStart(2, '0')
    val mStr = m.toString().padStart(2, '0')

    return if (h > 0) "$h:$mStr:$sStr" else "$m:$sStr"
}

@Composable
private fun EqChooserDialog(
    hasCurrentTrack: Boolean,
    onPickGlobal: () -> Unit,
    onPickPerTrack: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Layer,
        title = { Text("Эквалайзер", color = White, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text(
                    text = "Что настраиваем?",
                    color = Gray,
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(12.dp))
                ChooserRow(
                    title = "Общий профиль",
                    subtitle = "Применяется ко всем трекам, кроме тех, у кого свой EQ.",
                    onClick = onPickGlobal
                )
                Spacer(Modifier.height(8.dp))
                ChooserRow(
                    title = "Этот трек",
                    subtitle = if (hasCurrentTrack)
                        "Сохранится и применится автоматически при следующем воспроизведении. Стартуем со снимка общего профиля."
                    else "Сейчас ничего не играет — выбери трек.",
                    onClick = onPickPerTrack,
                    enabled = hasCurrentTrack
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть", color = Blush) } }
    )
}

@Composable
private fun ChooserRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    enabled: Boolean = true
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (enabled) Void else Void.copy(alpha = 0.5f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(12.dp)
    ) {
        Text(
            title,
            color = if (enabled) White else Gray,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            subtitle,
            color = Gray,
            style = MaterialTheme.typography.bodySmall
        )
    }
}
