package com.katplus.app.ui.music.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.LibraryAddCheck
import androidx.compose.material.icons.filled.OfflinePin
import androidx.compose.material3.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.music.components.PullToRefreshBox
import com.katplus.app.ui.music.components.ScreenHeader
import com.katplus.app.ui.music.components.TrackCard
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.Void
import sh.calvin.reorderable.ReorderableItem
import com.katplus.app.ui.music.components.DragHandleArea
import com.katplus.app.ui.music.components.rememberDragHandleReady
import sh.calvin.reorderable.rememberReorderableLazyListState

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LikedScreen(viewModel: MusicViewModel = sharedMusicViewModel()) {
    val tracks by viewModel.savedTracks.collectAsStateWithLifecycle()
    val cachedIds by viewModel.cachedTrackIds.collectAsStateWithLifecycle()
    val downloadingIds by viewModel.downloadingTrackIds.collectAsStateWithLifecycle()
    val libraryIds by viewModel.libraryTrackIds.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val addToPlaylistStatus by viewModel.addToPlaylistStatus.collectAsStateWithLifecycle()
    LaunchedEffect(addToPlaylistStatus) {
        if (addToPlaylistStatus != null) {
            kotlinx.coroutines.delay(2500)
            viewModel.clearAddToPlaylistStatus()
        }
    }

    // Offline cache browser lives behind the header icon — same screen-swap
    // pattern LibraryScreen uses for the log viewer.
    var showCached by rememberSaveable { mutableStateOf(false) }
    if (showCached) {
        // System Back returns to Liked like the browser's own arrow does,
        // instead of leaving the Liked route.
        androidx.activity.compose.BackHandler { showCached = false }
        CachedAudioScreen(onBack = { showCached = false })
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Void)
    ) {
        ScreenHeader(title = "Liked") {
            // Offline cache browser + live search over downloaded tracks.
            IconButton(
                onClick = { showCached = true },
                modifier = Modifier.size(40.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.OfflinePin,
                    contentDescription = "Скачанное (кэш)",
                    tint = com.katplus.app.ui.theme.Blush,
                    modifier = Modifier.size(22.dp)
                )
            }
            if (tracks.isNotEmpty()) {
                // ENQUEUE-only button (download management moved to Downloads
                // screen). Tap = queue every liked track for caching.
                IconButton(
                    onClick = { viewModel.cacheTracks(tracks) },
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.LibraryAddCheck,
                        contentDescription = "Скачать лайкнутое",
                        tint = com.katplus.app.ui.theme.Blush,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }

        addToPlaylistStatus?.let { status ->
            Text(
                text = status,
                style = MaterialTheme.typography.bodyMedium,
                color = com.katplus.app.ui.theme.White,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(com.katplus.app.ui.theme.Layer)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }

        DownloadProgressSection(viewModel)

        if (tracks.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.FavoriteBorder,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = Gray
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Здесь будут лайкнутые треки",
                        style = MaterialTheme.typography.bodyLarge,
                        color = Gray
                    )
                }
            }
        } else {
            // Drag-reorder support: long-press on the cover art starts a drag
            // (the rest of the card still responds to tap/long-press normally
            // — long-press on the card body opens the context sheet).
            val lazyListState = rememberLazyListState()
            val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
                viewModel.reorderLiked(from.index, to.index)
            }
            val dragHandleReady = rememberDragHandleReady(
                lazyListState, reorderableState
            )
            // Liked rows reference TrackEntity by id; refreshing the library
            // re-fetches the stream URLs the entries share, which is the
            // mechanism that flips "Недоступно" → playable again. There's no
            // separate liked-from-VK fetch.
            PullToRefreshBox(
                isRefreshing = isLoading,
                onRefresh = { viewModel.loadLibrary() },
                modifier = Modifier.fillMaxSize()
            ) {
                LazyColumn(
                    state = lazyListState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 80.dp)
                ) {
                    itemsIndexed(tracks, key = { _, item -> item.id ?: "${item.artist}_${item.title}_${item.duration}" }) { index, track ->
                        val itemKey = track.id ?: "${track.artist}_${track.title}_${track.duration}"
                        ReorderableItem(reorderableState, key = itemKey) { _ ->
                          // Handle on the wrapper, not on the card, and only
                          // while the list is settled — see DragHandleArea.
                          DragHandleArea(
                            enabled = dragHandleReady
                          ) {
                            TrackCard(
                                track = track,
                                isLiked = true,
                                isCached = cachedIds.contains(track.id),
                                isDownloading = downloadingIds.contains(track.id),
                                onClick = { viewModel.playTrack(track, tracks, targetIndex = index) },
                                onSave = { viewModel.unlikeTrack(track) },
                                onCache = { viewModel.toggleCache(track) },
                                onAddToQueue = { viewModel.addToQueue(track) },
                                onRemoveFromMyMusic = if (libraryIds.contains(track.id))
                                                      ({ viewModel.removeFromMyMusic(track) })
                                                      else null,
                                onAddToPlaylist = { p -> viewModel.addTrackToPlaylist(track, p) },
                                onSetCover = { uri -> viewModel.setCustomCover(track, uri) },
                                onResetCover = { viewModel.clearCustomCover(track) },
                                availablePlaylists = playlists,
                                inReorderableList = true,
                                onUnavailableInfo = { viewModel.loadLibrary() }
                            )
                          }
                        }
                    }
                }
            }
        }
    }
}
