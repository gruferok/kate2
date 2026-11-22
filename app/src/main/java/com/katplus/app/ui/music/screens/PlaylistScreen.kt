package com.katplus.app.ui.music.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import sh.calvin.reorderable.ReorderableItem
import com.katplus.app.ui.music.components.DragHandleArea
import com.katplus.app.ui.music.components.rememberDragHandleReady
import sh.calvin.reorderable.rememberReorderableLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import coil.request.ImageRequest
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.katplus.app.data.repository.Playlist
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.music.components.PullToRefreshBox
import com.katplus.app.ui.music.components.ScreenHeader
import com.katplus.app.ui.music.components.TrackCard
import com.katplus.app.ui.theme.Blush
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.Layer
import com.katplus.app.ui.theme.Pink
import com.katplus.app.ui.theme.Surface
import com.katplus.app.ui.theme.Void
import com.katplus.app.ui.theme.White

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PlaylistScreen(
    onNavigateFriends: () -> Unit = {},
    viewModel: MusicViewModel = sharedMusicViewModel()
) {
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val currentUserId by viewModel.currentUserIdFlow.collectAsStateWithLifecycle()
    val playlistTracks by viewModel.playlistTracks.collectAsStateWithLifecycle()
    val recommendations by viewModel.recommendationTracks.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val savedIds by viewModel.savedTrackIds.collectAsStateWithLifecycle()
    val cachedIds by viewModel.cachedTrackIds.collectAsStateWithLifecycle()
    val downloadingIds by viewModel.downloadingTrackIds.collectAsStateWithLifecycle()
    val libraryIds by viewModel.libraryTrackIds.collectAsStateWithLifecycle()
    val localImportStatus by viewModel.localImportStatus.collectAsStateWithLifecycle()
    val addToPlaylistStatus by viewModel.addToPlaylistStatus.collectAsStateWithLifecycle()
    LaunchedEffect(addToPlaylistStatus) {
        if (addToPlaylistStatus != null) {
            kotlinx.coroutines.delay(2500)
            viewModel.clearAddToPlaylistStatus()
        }
    }
    LaunchedEffect(localImportStatus) {
        if (localImportStatus != null) {
            kotlinx.coroutines.delay(2500)
            viewModel.clearLocalImportStatus()
        }
    }
    var selectedPlaylistId by rememberSaveable { mutableStateOf<String?>(null) }
    /**
     * Tri-state navigation:
     *  null + showRecommendations=false → playlists list (default)
     *  selectedPlaylistId != null       → tracks of a real playlist
     *  showRecommendations=true         → recommendations (virtual playlist)
     */
    var showRecommendations by rememberSaveable { mutableStateOf(false) }
    val selected = selectedPlaylistId?.let { id -> playlists.firstOrNull { it.id == id } }

    /**
     * Multi-select state for bulk actions on the playlist list. Entered via
     * long-press on a [PlaylistRow]; tap toggles membership while non-empty.
     * Derive `selectionMode` from the set rather than tracking it as a
     * separate boolean — that way process-death restore can never leave
     * selectedIds non-empty while selectionMode is false (or vice versa).
     */
    val selectedIds = rememberSaveable(saver = androidx.compose.runtime.saveable.listSaver(
        save = { it.toList() },
        restore = { it.toMutableStateList() }
    )) { mutableStateListOf<String>() }
    val selectionMode = selectedIds.isNotEmpty()
    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }
    var showCreateDialog by rememberSaveable { mutableStateOf(false) }

    // Refresh from VK every time the tab opens — NOT only when the Room cache
    // is empty. The cache is seeded once at first login, so an empty-only
    // trigger meant playlists created later (official app / web) never showed
    // up and trackCounts froze at the first snapshot. Offline this degrades
    // silently: getPlaylists falls back to the cached rows.
    LaunchedEffect(Unit) {
        viewModel.loadPlaylists()
    }

    // System back button: collapse the navigation tree one level instead of
    // dropping back to the previous tab. Only enabled when there's something
    // to collapse — otherwise the OS handles back as usual.
    BackHandler(enabled = selectionMode) {
        selectedIds.clear()
    }
    BackHandler(enabled = !selectionMode && (selected != null || showRecommendations)) {
        if (showRecommendations) {
            showRecommendations = false
            viewModel.clearRecommendations()
        } else {
            selectedPlaylistId = null
            viewModel.clearPlaylistTracks()
        }
    }

    if (showCreateDialog) {
        // Name is kept in the dialog's own scope so dismissing always starts
        // from an empty field on the next open.
        var newName by rememberSaveable { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            containerColor = Layer,
            title = { Text("Новый плейлист", color = White, fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true,
                    placeholder = { Text("Название", color = Gray) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = White,
                        unfocusedTextColor = White,
                        cursorColor = Pink,
                        focusedBorderColor = Pink,
                        unfocusedBorderColor = Gray
                    )
                )
            },
            confirmButton = {
                TextButton(
                    enabled = newName.isNotBlank(),
                    onClick = {
                        viewModel.createPlaylist(newName)
                        showCreateDialog = false
                    }
                ) { Text("Создать", color = if (newName.isNotBlank()) Pink else Gray) }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) {
                    Text("Отмена", color = Gray)
                }
            }
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = Layer,
            title = { Text("Удалить плейлисты?", color = White, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Выбрано: ${selectedIds.size}. Удаление снимет подписку " +
                        "на followed-плейлисты или полностью удалит свои.",
                    color = Gray
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val toDelete = playlists.filter { it.id in selectedIds }
                    viewModel.deletePlaylists(toDelete)
                    selectedIds.clear()
                    showDeleteConfirm = false
                }) { Text("Удалить", color = Color(0xFFFF6B6B)) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("Отмена", color = Gray)
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Void)
    ) {
        if (selected == null && !showRecommendations) {
            if (selectionMode) {
                SelectionTopBar(
                    count = selectedIds.size,
                    onCancel = {
                        selectedIds.clear()
                    },
                    onDownload = {
                        val toCache = playlists.filter { it.id in selectedIds }
                        viewModel.cachePlaylists(toCache)
                        selectedIds.clear()
                    },
                    onDelete = { showDeleteConfirm = true }
                )
            } else {
                ScreenHeader(title = "Playlists")
            }

            when {
                isLoading && playlists.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Pink)
                    }
                }
                else -> PullToRefreshBox(
                    isRefreshing = isLoading,
                    onRefresh = { viewModel.loadPlaylists() },
                    modifier = Modifier.fillMaxSize()
                ) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 80.dp)
                    ) {
                        // Pinned virtual playlist at the top — not part of the
                        // user's saved playlists; sources its tracks from
                        // audio.getRecommendations on demand. Hidden in
                        // selection mode (can't be bulk-downloaded — VK
                        // rotates the list server-side).
                        if (!selectionMode) {
                            item(key = "__recommendations__") {
                                RecommendationsRow(onClick = {
                                    showRecommendations = true
                                    viewModel.loadRecommendations()
                                })
                            }
                            item(key = "__friends_playlists__") {
                                FriendsPlaylistsRow(onClick = onNavigateFriends)
                            }
                            item(key = "__create_playlist__") {
                                CreatePlaylistRow(onClick = { showCreateDialog = true })
                            }
                        }
                        if (playlists.isEmpty()) {
                            item(key = "__empty__") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 64.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                                            contentDescription = null,
                                            modifier = Modifier.size(64.dp),
                                            tint = Gray
                                        )
                                        Text(
                                            text = "Плейлисты не найдены",
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = Gray
                                        )
                                    }
                                }
                            }
                        } else {
                            items(playlists, key = { "${it.ownerId}:${it.id}" }) { playlist ->
                                PlaylistRow(
                                    playlist = playlist,
                                    selectionMode = selectionMode,
                                    isSelected = playlist.id in selectedIds,
                                    onClick = {
                                        if (selectionMode) {
                                            if (playlist.id in selectedIds) selectedIds.remove(playlist.id)
                                            else selectedIds.add(playlist.id)
                                        } else {
                                            selectedPlaylistId = playlist.id
                                            viewModel.loadPlaylistTracks(playlist)
                                        }
                                    },
                                    onLongClick = {
                                        if (!selectionMode) {
                                            selectedIds.add(playlist.id)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        } else if (showRecommendations) {
            RecommendationsView(
                tracks = recommendations,
                isLoading = isLoading,
                savedIds = savedIds,
                cachedIds = cachedIds,
                downloadingIds = downloadingIds,
                libraryIds = libraryIds,
                onBack = {
                    showRecommendations = false
                    viewModel.clearRecommendations()
                },
                onRefresh = { viewModel.loadRecommendations() },
                onPlay = { track, index -> viewModel.playTrack(track, recommendations, index) },
                onLike = { track -> viewModel.toggleLike(track) },
                onCache = { track -> viewModel.toggleCache(track) },
                onAddToQueue = { track -> viewModel.addToQueue(track) },
                onAddToMyMusic = { track -> viewModel.addToMyMusic(track) },
                onRemoveFromMyMusic = { track -> viewModel.removeFromMyMusic(track) },
                onSetCover = { track, uri -> viewModel.setCustomCover(track, uri) },
                onResetCover = { track -> viewModel.clearCustomCover(track) }
            )
        } else {
            // Tracks of selected playlist
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, top = 12.dp, end = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = {
                    selectedPlaylistId = null
                    viewModel.clearPlaylistTracks()
                }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = White
                    )
                }
                Text(
                    text = selected?.name ?: "",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = White,
                    maxLines = 1,
                    modifier = Modifier.weight(1f)
                )
                // Import-into-this-playlist: SAF picker; on result each
                // imported track is added straight into the current playlist
                // via `LocalTrackImporter` (no manual route through Library).
                val pl = selected
                if (pl != null) {
                    val importLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                        contract = androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()
                    ) { uris: List<android.net.Uri> ->
                        if (uris.isNotEmpty()) viewModel.importLocalTracksToPlaylist(uris, pl)
                    }
                    IconButton(onClick = { importLauncher.launch(arrayOf("audio/*")) }) {
                        Icon(
                            imageVector = Icons.Default.FileUpload,
                            contentDescription = "Импорт в плейлист",
                            tint = Blush
                        )
                    }
                    // Foreign/followed playlists are personal copies: removes
                    // and reorders are local-only. This button re-pulls the
                    // playlist from VK so the user can undo their local edits.
                    val isForeign = pl.ownerId != currentUserId
                    if (isForeign) {
                        var showResetConfirm by remember(pl.id) { mutableStateOf(false) }
                        IconButton(onClick = { showResetConfirm = true }) {
                            Icon(
                                imageVector = Icons.Default.Restore,
                                contentDescription = "Сбросить к исходному",
                                tint = Blush
                            )
                        }
                        if (showResetConfirm) {
                            AlertDialog(
                                onDismissRequest = { showResetConfirm = false },
                                title = { Text("Сбросить плейлист?") },
                                text = {
                                    Text(
                                        "Локальные изменения (удалённые треки, порядок) будут отменены и плейлист загрузится заново из VK."
                                    )
                                },
                                confirmButton = {
                                    TextButton(onClick = {
                                        showResetConfirm = false
                                        // Destructive reset that only wipes when
                                        // VK actually returns tracks (won't blank
                                        // the playlist on an offline VK).
                                        viewModel.resetForeignPlaylist(pl)
                                    }) { Text("Сбросить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showResetConfirm = false }) {
                                        Text("Отмена")
                                    }
                                }
                            )
                        }
                    }
                }
                if (playlistTracks.isNotEmpty()) {
                    if (pl != null) {
                        // ENQUEUE-only (management moved to Downloads screen).
                        IconButton(
                            onClick = { viewModel.cachePlaylist(pl) },
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CloudDownload,
                                contentDescription = "Скачать плейлист",
                                tint = Blush,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
            }

            addToPlaylistStatus?.let { status ->
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = White,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Layer)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
            localImportStatus?.let { status ->
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = White,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Layer)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }

            DownloadProgressSection(viewModel)

            when {
                isLoading && playlistTracks.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Pink)
                    }
                }
                playlistTracks.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Пусто", color = Gray)
                    }
                }
                else -> {
                    // Playlist-track reorder is local-only (VK doesn't expose
                    // a playlist-track reorder RPC in the surface we use), but
                    // it survives reboots — Room writes the new positions and
                    // the playlist Flow re-emits with the new order.
                    val playlistId = selectedPlaylistId
                    val lazyListState = rememberLazyListState()
                    val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
                        if (playlistId != null) {
                            viewModel.reorderPlaylistTracks(playlistId, from.index, to.index)
                        }
                    }
                    val dragHandleReady = rememberDragHandleReady(
                        lazyListState, reorderableState
                    )
                    // Pull-to-refresh re-fetches the playlist's tracks from VK,
                    // which goes through the same upsertFromNetwork path that
                    // repopulates streamUrls (and thus clears any "Недоступно"
                    // badges on tracks VK has un-blocked).
                    PullToRefreshBox(
                        isRefreshing = isLoading,
                        onRefresh = { selected?.let { viewModel.loadPlaylistTracks(it) } },
                        modifier = Modifier.fillMaxSize()
                    ) {
                        LazyColumn(
                            state = lazyListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 80.dp)
                        ) {
                            itemsIndexed(playlistTracks, key = { _, item -> item.id ?: "${item.artist}_${item.title}_${item.duration}" }) { index, track ->
                                val itemKey = track.id ?: "${track.artist}_${track.title}_${track.duration}"
                                ReorderableItem(reorderableState, key = itemKey) { _ ->
                                  // Handle on the wrapper, not on the card, and
                                  // only while settled — see DragHandleArea.
                                  DragHandleArea(
                                    enabled = dragHandleReady
                                  ) {
                                    TrackCard(
                                        track = track,
                                        isLiked = savedIds.contains(track.id),
                                        isCached = cachedIds.contains(track.id),
                                        isDownloading = downloadingIds.contains(track.id),
                                        onClick = { viewModel.playTrack(track, playlistTracks, targetIndex = index) },
                                        onSave = { viewModel.toggleLike(track) },
                                        onCache = { viewModel.toggleCache(track) },
                                        onAddToQueue = { viewModel.addToQueue(track) },
                                        onAddToMyMusic = if (libraryIds.contains(track.id)) null
                                                         else ({ viewModel.addToMyMusic(track) }),
                                        // Inside a playlist view, "delete" should
                                        // mean "remove from THIS playlist" — not
                                        // "delete from my library". For followed/
                                        // foreign playlists the removal is local-
                                        // only (VK rejects mutating other users'
                                        // playlists); the header carries a
                                        // "Сбросить к исходному" button that
                                        // re-syncs from VK to restore.
                                        onRemoveFromPlaylist = selected?.let { pl ->
                                            { viewModel.removeTrackFromPlaylist(track, pl) }
                                        },
                                        onAddToPlaylist = { p -> viewModel.addTrackToPlaylist(track, p) },
                                        onSetCover = { uri -> viewModel.setCustomCover(track, uri) },
                                        onResetCover = { viewModel.clearCustomCover(track) },
                                        availablePlaylists = playlists,
                                        inReorderableList = true,
                                        onUnavailableInfo = {
                                            selected?.let { viewModel.loadPlaylistTracks(it) }
                                        }
                                    )
                                  }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CreatePlaylistRow(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Pink.copy(alpha = 0.2f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = null,
                tint = Pink
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Создать плейлист",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = White,
                maxLines = 1
            )
            Text(
                text = "Новый пустой плейлист в твоём VK",
                style = MaterialTheme.typography.bodySmall,
                color = Gray,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun RecommendationsRow(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Pink.copy(alpha = 0.2f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.AutoAwesome,
                contentDescription = null,
                tint = Pink
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Рекомендации",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = White,
                maxLines = 1
            )
            Text(
                text = "Персональная подборка от VK · обновляется",
                style = MaterialTheme.typography.bodySmall,
                color = Gray,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun FriendsPlaylistsRow(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Pink.copy(alpha = 0.2f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Group,
                contentDescription = null,
                tint = Pink
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Плейлисты друзей",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = White,
                maxLines = 1
            )
            Text(
                text = "Музыка из плейлистов твоих друзей в VK",
                style = MaterialTheme.typography.bodySmall,
                color = Gray,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun RecommendationsView(
    tracks: List<com.katplus.app.data.remote.model.TrackObject>,
    isLoading: Boolean,
    savedIds: Set<String?>,
    cachedIds: Set<String?>,
    downloadingIds: Set<String?>,
    libraryIds: Set<String>,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onPlay: (com.katplus.app.data.remote.model.TrackObject, Int) -> Unit,
    onLike: (com.katplus.app.data.remote.model.TrackObject) -> Unit,
    onCache: (com.katplus.app.data.remote.model.TrackObject) -> Unit,
    onAddToQueue: (com.katplus.app.data.remote.model.TrackObject) -> Unit,
    onAddToMyMusic: (com.katplus.app.data.remote.model.TrackObject) -> Unit,
    onRemoveFromMyMusic: (com.katplus.app.data.remote.model.TrackObject) -> Unit,
    onSetCover: (com.katplus.app.data.remote.model.TrackObject, android.net.Uri) -> Unit,
    onResetCover: (com.katplus.app.data.remote.model.TrackObject) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, top = 12.dp, end = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Back",
                tint = White
            )
        }
        Text(
            text = "Рекомендации",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = White,
            maxLines = 1,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onRefresh) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = "Refresh",
                tint = Pink
            )
        }
    }

    when {
        isLoading && tracks.isEmpty() -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Pink)
            }
        }
        tracks.isEmpty() -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Нет рекомендаций", color = Gray)
            }
        }
        else -> {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 80.dp)
            ) {
                // VK recommendations can repeat a track; index-prefixed keys
                // stay unique where an id-only key would crash LazyColumn.
                itemsIndexed(
                    tracks,
                    key = { i, t -> "$i:${t.id ?: "${t.artist}_${t.title}_${t.duration}"}" }
                ) { index, track ->
                    TrackCard(
                        track = track,
                        isLiked = savedIds.contains(track.id),
                        isCached = cachedIds.contains(track.id),
                        isDownloading = downloadingIds.contains(track.id),
                        onClick = { onPlay(track, index) },
                        onSave = { onLike(track) },
                        onCache = { onCache(track) },
                        onAddToQueue = { onAddToQueue(track) },
                        onAddToMyMusic = if (libraryIds.contains(track.id)) null
                                         else ({ onAddToMyMusic(track) }),
                        onRemoveFromMyMusic = if (libraryIds.contains(track.id))
                                              ({ onRemoveFromMyMusic(track) })
                                              else null,
                        onSetCover = { uri -> onSetCover(track, uri) },
                        onResetCover = { onResetCover(track) }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PlaylistRow(
    playlist: Playlist,
    selectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val rowBackground = if (selectionMode && isSelected) Pink.copy(alpha = 0.18f) else Void
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(rowBackground)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (selectionMode) {
            Icon(
                imageVector = if (isSelected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                contentDescription = if (isSelected) "Selected" else "Not selected",
                tint = if (isSelected) Blush else Gray,
                modifier = Modifier
                    .padding(end = 10.dp)
                    .size(22.dp)
            )
        }
        if (playlist.coverUrl != null) {
            // Cover slot is 48dp; without a size hint Coil would decode the
            // VK image at its native ~300px resolution and downscale, which
            // costs both memory and a frame in the LazyList scroll.
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current)
                    .data(playlist.coverUrl)
                    .size(144)
                    // Identity keys: VK signs playlist covers like track covers,
                    // so the URL rotates per refresh and a URL-keyed entry
                    // would miss offline.
                    .diskCacheKey(com.katplus.app.data.cache.CoverCacheKey.playlist(playlist.id))
                    .memoryCacheKey(com.katplus.app.data.cache.CoverCacheKey.playlist(playlist.id))
                    .crossfade(true)
                    .build(),
                contentDescription = null,
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(6.dp)),
                contentScale = ContentScale.Crop
            )
        } else {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Surface),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                    contentDescription = null,
                    tint = Pink
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = playlist.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = White,
                maxLines = 1
            )
            Text(
                text = "${playlist.trackCount} треков",
                style = MaterialTheme.typography.bodySmall,
                color = Gray,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun SelectionTopBar(
    count: Int,
    onCancel: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Layer)
            .padding(start = 8.dp, top = 12.dp, end = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onCancel) {
            Icon(Icons.Default.Close, contentDescription = "Cancel", tint = White)
        }
        Text(
            text = "Выбрано: $count",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = White,
            modifier = Modifier.weight(1f)
        )
        IconButton(
            onClick = onDownload,
            enabled = count > 0
        ) {
            Icon(
                Icons.Default.CloudDownload,
                contentDescription = "Cache selected",
                tint = if (count > 0) Blush else Gray
            )
        }
        IconButton(
            onClick = onDelete,
            enabled = count > 0
        ) {
            Icon(
                Icons.Default.Delete,
                contentDescription = "Delete selected",
                tint = if (count > 0) Color(0xFFFF6B6B) else Gray
            )
        }
    }
}
