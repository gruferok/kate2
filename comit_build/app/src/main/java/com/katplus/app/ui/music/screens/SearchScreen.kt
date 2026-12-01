package com.katplus.app.ui.music.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.katplus.app.data.local.dao.SearchScope
import com.katplus.app.data.repository.TrackSearchSort
import com.katplus.app.ui.music.DiscoveryNavigator
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.SearchTab
import com.katplus.app.ui.music.SearchUiState
import com.katplus.app.ui.music.components.AddToPlaylistStatusBanner
import com.katplus.app.ui.music.components.ArtistRow
import com.katplus.app.ui.music.components.CenteredSpinner
import com.katplus.app.ui.music.components.DiscoveryTrackCard
import com.katplus.app.ui.music.components.FilterPill
import com.katplus.app.ui.music.components.InfiniteScrollEffect
import com.katplus.app.ui.music.components.LoadMoreFooter
import com.katplus.app.ui.music.components.MessageState
import com.katplus.app.ui.music.components.RemotePlaylistRow
import com.katplus.app.ui.music.components.ScreenHeader
import com.katplus.app.ui.music.components.SearchFieldWithSuggestions
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.theme.*

@Composable
fun SearchScreen(
    navigator: DiscoveryNavigator,
    viewModel: MusicViewModel = sharedMusicViewModel()
) {
    val query by viewModel.searchQuery.collectAsStateWithLifecycle()
    val state by viewModel.searchState.collectAsStateWithLifecycle()

    // One list state per tab, hoisted here so switching tabs (or coming back
    // from an artist page) keeps each tab's scroll position. Each state is
    // keyed on what its results depend on, so a different search starts a
    // fresh state at the top. That beats a scrollToItem(0) effect: an effect
    // would also run when the screen re-enters composition (losing the
    // restored position), and would scroll a list that is currently swapped
    // out for the loading spinner.
    val tracksListState = rememberSaveable(
        state.query, state.sort, state.performerOnly,
        saver = LazyListState.Saver
    ) { LazyListState() }
    val artistsListState = rememberSaveable(state.query, saver = LazyListState.Saver) { LazyListState() }
    val playlistsListState = rememberSaveable(state.query, saver = LazyListState.Saver) { LazyListState() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Void)
    ) {
        ScreenHeader(title = "Search")
        SearchFieldWithSuggestions(
            query = query,
            onQueryChange = { viewModel.updateSearchQuery(it) },
            placeholder = "Треки, исполнители, плейлисты",
            scope = SearchScope.VK,
            viewModel = viewModel
        )
        SearchTabRow(selected = state.tab, onSelect = { viewModel.setSearchTab(it) })
        AddToPlaylistStatusBanner(viewModel)

        when {
            query.isBlank() -> MessageState(
                text = "Ищите треки, исполнителей и плейлисты VK",
                icon = Icons.Default.Search
            )
            // Typed, but the debounced search hasn't started yet.
            state.query.isBlank() -> CenteredSpinner()
            else -> when (state.tab) {
                SearchTab.TRACKS -> TracksTab(state, tracksListState, viewModel)
                SearchTab.ARTISTS -> ArtistsTab(state, artistsListState, navigator) { viewModel.retrySearch() }
                SearchTab.PLAYLISTS -> PlaylistsTab(state, playlistsListState, navigator) { viewModel.retrySearch() }
            }
        }
    }
}

/** Segmented control in the app's style: Layer track, Pink-tinted selected segment. */
@Composable
private fun SearchTabRow(selected: SearchTab, onSelect: (SearchTab) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Layer)
            .padding(4.dp)
    ) {
        SearchTab.entries.forEach { tab ->
            val isSelected = tab == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (isSelected) Pink.copy(alpha = 0.22f) else Color.Transparent)
                    .clickable { onSelect(tab) }
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = tab.label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSelected) Blush else Gray,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun SortRow(
    sort: TrackSearchSort,
    performerOnly: Boolean,
    onSort: (TrackSearchSort) -> Unit,
    onTogglePerformer: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TrackSearchSort.entries.forEach { option ->
            FilterPill(
                text = option.label,
                selected = option == sort,
                onClick = { onSort(option) }
            )
        }
        Box(
            modifier = Modifier
                .padding(horizontal = 2.dp)
                .size(width = 1.dp, height = 20.dp)
                .background(Border)
        )
        FilterPill(
            text = "Только исполнитель",
            selected = performerOnly,
            onClick = onTogglePerformer,
            leadingIcon = if (performerOnly) Icons.Default.Check else Icons.Default.Person
        )
    }
}

@Composable
private fun TracksTab(
    state: SearchUiState,
    listState: LazyListState,
    viewModel: MusicViewModel
) {
    val savedIds by viewModel.savedTrackIds.collectAsStateWithLifecycle()
    val cachedIds by viewModel.cachedTrackIds.collectAsStateWithLifecycle()
    val downloadingIds by viewModel.downloadingTrackIds.collectAsStateWithLifecycle()
    val libraryIds by viewModel.libraryTrackIds.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()

    // Disabled while any page is in flight or the last one failed, so every
    // finished load re-arms the trigger (see InfiniteScrollEffect).
    InfiniteScrollEffect(
        listState = listState,
        enabled = state.tracksCursor != null && !state.tracksLoading &&
            !state.tracksLoadingMore && !state.tracksFailed
    ) { viewModel.loadMoreSearchTracks() }

    Column(modifier = Modifier.fillMaxSize()) {
        SortRow(
            sort = state.sort,
            performerOnly = state.performerOnly,
            onSort = { viewModel.setSearchSort(it) },
            onTogglePerformer = { viewModel.setSearchPerformerOnly(!state.performerOnly) }
        )
        val tracks = state.tracks
        when {
            state.tracksLoading -> CenteredSpinner()
            tracks.isEmpty() && state.tracksFailed -> MessageState(
                text = "Не удалось выполнить поиск",
                icon = Icons.Default.SearchOff,
                // Nothing shown yet: re-run the whole search (artists and
                // playlists came from the same failed request).
                onRetry = { viewModel.retrySearch() }
            )
            tracks.isEmpty() -> MessageState(text = "Ничего не найдено", icon = Icons.Default.SearchOff)
            else -> LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 80.dp)
            ) {
                // Index-prefixed keys: VK can return one track twice across
                // pages, and a duplicate key crashes LazyColumn.
                itemsIndexed(
                    tracks,
                    key = { i, t -> "$i:${t.id ?: "${t.artist}_${t.title}_${t.duration}"}" },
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
                        playlists = playlists,
                        viewModel = viewModel
                    )
                }
                if (state.tracksCursor != null || state.tracksLoadingMore || state.tracksFailed) {
                    item(key = "footer", contentType = "footer") {
                        LoadMoreFooter(
                            loading = state.tracksLoadingMore,
                            failed = state.tracksFailed,
                            onRetry = {
                                if (state.tracksCursor != null) viewModel.loadMoreSearchTracks()
                                else viewModel.retrySearch()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistsTab(
    state: SearchUiState,
    listState: LazyListState,
    navigator: DiscoveryNavigator,
    onRetry: () -> Unit
) {
    val artists = state.artists
    when {
        artists.isEmpty() && (state.artistsLoading || state.tracksLoading) -> CenteredSpinner()
        // Empty because a request failed, not because nothing matched: offer
        // a retry. The first search page feeds this tab too, so its failure
        // counts (tracks empty + failed); a failed track load-more does not.
        artists.isEmpty() && (state.artistsFailed || (state.tracksFailed && state.tracks.isEmpty())) -> MessageState(
            text = "Не удалось выполнить поиск",
            icon = Icons.Default.SearchOff,
            onRetry = onRetry
        )
        artists.isEmpty() -> MessageState(text = "Ничего не найдено", icon = Icons.Default.Person)
        else -> LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 80.dp)
        ) {
            itemsIndexed(
                artists,
                key = { i, a -> "$i:${a.id}" },
                contentType = { _, _ -> "artist" }
            ) { _, artist ->
                ArtistRow(artist = artist, onClick = { navigator.openArtist(artist) })
            }
            // The dedicated artist search merges in below the catalog hits.
            if (state.artistsLoading) {
                item(key = "loading", contentType = "footer") {
                    LoadMoreFooter(loading = true, failed = false, onRetry = {})
                }
            }
        }
    }
}

@Composable
private fun PlaylistsTab(
    state: SearchUiState,
    listState: LazyListState,
    navigator: DiscoveryNavigator,
    onRetry: () -> Unit
) {
    val playlists = state.playlists
    when {
        playlists.isEmpty() && (state.playlistsLoading || state.tracksLoading) -> CenteredSpinner()
        // See ArtistsTab.
        playlists.isEmpty() && (state.playlistsFailed || (state.tracksFailed && state.tracks.isEmpty())) -> MessageState(
            text = "Не удалось выполнить поиск",
            icon = Icons.Default.SearchOff,
            onRetry = onRetry
        )
        playlists.isEmpty() -> MessageState(
            text = "Ничего не найдено",
            icon = Icons.AutoMirrored.Filled.QueueMusic
        )
        else -> LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 80.dp)
        ) {
            itemsIndexed(
                playlists,
                key = { i, p -> "$i:${p.ownerId}_${p.id}" },
                contentType = { _, _ -> "playlist" }
            ) { _, playlist ->
                RemotePlaylistRow(playlist = playlist, onClick = { navigator.openPlaylist(playlist) })
            }
            if (state.playlistsLoading) {
                item(key = "loading", contentType = "footer") {
                    LoadMoreFooter(loading = true, failed = false, onRetry = {})
                }
            }
        }
    }
}
