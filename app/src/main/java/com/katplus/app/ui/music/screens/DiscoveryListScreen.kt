package com.katplus.app.ui.music.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.LibraryAdd
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.katplus.app.ui.music.DiscoveryListState
import com.katplus.app.ui.music.DiscoveryNavigator
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.components.AddToPlaylistStatusBanner
import com.katplus.app.ui.music.components.ArtistRow
import com.katplus.app.ui.music.components.CenteredSpinner
import com.katplus.app.ui.music.components.DiscoveryTopBar
import com.katplus.app.ui.music.components.DiscoveryTrackCard
import com.katplus.app.ui.music.components.InfiniteScrollEffect
import com.katplus.app.ui.music.components.LoadMoreFooter
import com.katplus.app.ui.music.components.MessageState
import com.katplus.app.ui.music.components.RemotePlaylistRow
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.theme.*

/**
 * One `discoveryLists[listKey]` entry: similar tracks, a catalog playlist or
 * album, a block's "Показать все", or all tracks of an artist.
 *
 * [onEnsure] is the matching `ensure*` call built from the route arguments, so
 * the list rebuilds itself after process death or after the VM evicted it
 * (it keeps only the last few lists).
 */
@Composable
fun DiscoveryListScreen(
    listKey: String,
    fallbackTitle: String,
    onEnsure: () -> Unit,
    navigator: DiscoveryNavigator,
    onBack: () -> Unit,
    viewModel: MusicViewModel = sharedMusicViewModel()
) {
    val lists by viewModel.discoveryLists.collectAsStateWithLifecycle()
    val state = lists[listKey]

    // Keyed on "missing" as well, so an entry evicted while this screen sat in
    // the back stack is fetched again. The ensure* calls are no-ops for a list
    // that is loading or loaded; a previously failed EMPTY one is retried (a
    // failed load-more keeps its pages and retries from the footer).
    val missing = state == null
    LaunchedEffect(listKey, missing) { onEnsure() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Void)
    ) {
        DiscoveryTopBar(
            title = state?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle,
            subtitle = state?.subtitle,
            onBack = onBack
        )
        AddToPlaylistStatusBanner(viewModel)
        val empty = state == null ||
            (state.tracks.isEmpty() && state.playlists.isEmpty() && state.artists.isEmpty())
        when {
            state == null || (state.loading && empty) -> CenteredSpinner()
            empty -> MessageState(
                text = state.message ?: "Пусто",
                icon = Icons.AutoMirrored.Filled.QueueMusic,
                onRetry = if (state.failed) ({ viewModel.retryDiscovery(listKey) }) else null
            )
            else -> DiscoveryListContent(listKey, state, navigator, viewModel)
        }
    }
}

@Composable
private fun DiscoveryListContent(
    listKey: String,
    state: DiscoveryListState,
    navigator: DiscoveryNavigator,
    viewModel: MusicViewModel
) {
    val savedIds by viewModel.savedTrackIds.collectAsStateWithLifecycle()
    val cachedIds by viewModel.cachedTrackIds.collectAsStateWithLifecycle()
    val downloadingIds by viewModel.downloadingTrackIds.collectAsStateWithLifecycle()
    val libraryIds by viewModel.libraryTrackIds.collectAsStateWithLifecycle()
    val ownPlaylists by viewModel.playlists.collectAsStateWithLifecycle()

    val listState = rememberLazyListState()
    // Disabled while a page is in flight or the last one failed, so every
    // finished load re-arms the trigger (see InfiniteScrollEffect).
    InfiniteScrollEffect(
        listState = listState,
        enabled = state.canLoadMore && !state.loading && !state.loadingMore && !state.failed
    ) { viewModel.loadMoreDiscovery(listKey) }

    val tracks = state.tracks
    val savable = state.savable
    // Follow/copy is not idempotent from the user's point of view (a second
    // tap copies the tracks again), so the button stays disarmed while the
    // save runs and after it succeeded. The VM owns that state: a local flag
    // could not tell a failed save apart and left the button dead.
    val savingKeys by viewModel.savingPlaylistKeys.collectAsStateWithLifecycle()
    val saveBlocked = savable != null &&
        viewModel.remotePlaylistKey(savable.ownerId, savable.id) in savingKeys

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 80.dp)
    ) {
        if (tracks.isNotEmpty()) {
            item(key = "actions", contentType = "actions") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = { viewModel.playTrack(tracks.first(), tracks, 0) },
                        colors = ButtonDefaults.buttonColors(containerColor = Pink)
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = White,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Слушать", color = White, fontWeight = FontWeight.SemiBold)
                    }
                    if (savable != null) {
                        OutlinedButton(
                            onClick = { viewModel.saveDiscoveredPlaylist(savable, tracks) },
                            enabled = !saveBlocked,
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                if (saveBlocked) Border else Pink.copy(alpha = 0.6f)
                            ),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = Blush,
                                disabledContentColor = Gray
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Default.LibraryAdd,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            // The outcome (saved / copied / failed) arrives
                            // as a snackbar from the VM.
                            Text("Сохранить плейлист")
                        }
                    }
                }
            }
        }
        itemsIndexed(
            state.playlists,
            key = { i, p -> "p$i:${p.ownerId}_${p.id}" },
            contentType = { _, _ -> "playlist" }
        ) { _, playlist ->
            RemotePlaylistRow(playlist = playlist, onClick = { navigator.openPlaylist(playlist) })
        }
        itemsIndexed(
            state.artists,
            key = { i, a -> "a$i:${a.id}" },
            contentType = { _, _ -> "artist" }
        ) { _, artist ->
            ArtistRow(artist = artist, onClick = { navigator.openArtist(artist) })
        }
        // Index-prefixed keys: playlists legally contain the same track twice.
        itemsIndexed(
            tracks,
            key = { i, t -> "t$i:${t.id ?: "${t.artist}_${t.title}_${t.duration}"}" },
            contentType = { _, _ -> "track" }
        ) { index, track ->
            val id = track.id
            DiscoveryTrackCard(
                track = track,
                queue = tracks,
                index = index,
                isLiked = id != null && id in savedIds,
                isCached = id != null && id in cachedIds,
                isDownloading = id != null && id in downloadingIds,
                inLibrary = id != null && id in libraryIds,
                playlists = ownPlaylists,
                viewModel = viewModel
            )
        }
        if (state.canLoadMore || state.loadingMore || state.failed) {
            item(key = "footer", contentType = "footer") {
                LoadMoreFooter(
                    loading = state.loadingMore,
                    failed = state.failed,
                    onRetry = {
                        if (state.canLoadMore) viewModel.loadMoreDiscovery(listKey)
                        else viewModel.retryDiscovery(listKey)
                    }
                )
            }
        }
    }
}
