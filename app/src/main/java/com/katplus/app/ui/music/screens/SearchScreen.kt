package com.katplus.app.ui.music.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.music.components.ScreenHeader
import com.katplus.app.ui.music.components.TrackCard
import com.katplus.app.ui.theme.*

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SearchScreen(viewModel: MusicViewModel = sharedMusicViewModel()) {
    val query by viewModel.searchQuery.collectAsStateWithLifecycle()
    val results by viewModel.searchResults.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val savedIds by viewModel.savedTrackIds.collectAsStateWithLifecycle()
    val cachedIds by viewModel.cachedTrackIds.collectAsStateWithLifecycle()
    val downloadingIds by viewModel.downloadingTrackIds.collectAsStateWithLifecycle()
    val libraryIds by viewModel.libraryTrackIds.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
    ) {
        ScreenHeader(title = "Search")
        com.katplus.app.ui.music.components.SearchFieldWithSuggestions(
            query = query,
            onQueryChange = { viewModel.updateSearchQuery(it) },
            placeholder = "Поиск треков...",
            scope = com.katplus.app.data.local.dao.SearchScope.VK,
            modifier = Modifier.padding(horizontal = 12.dp),
            viewModel = viewModel
        )
        Spacer(modifier = Modifier.height(16.dp))
        if (query.isNotEmpty() && results.isEmpty() && !isLoading) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.SearchOff,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = Gray
                    )
                    Text(
                        text = "Nothing found",
                        style = MaterialTheme.typography.bodyLarge,
                        color = Gray
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 80.dp)
            ) {
                items(results, key = { it.id ?: "${it.artist}_${it.title}_${it.duration}" }) { track ->
                    TrackCard(
                        track = track,
                        isLiked = savedIds.contains(track.id),
                        isCached = cachedIds.contains(track.id),
                        isDownloading = downloadingIds.contains(track.id),
                        onClick = { viewModel.playTrack(track, results) },
                        onSave = { viewModel.toggleLike(track) },
                        onCache = { viewModel.toggleCache(track) },
                        onAddToQueue = { viewModel.addToQueue(track) },
                        onAddToMyMusic = if (libraryIds.contains(track.id)) null
                                         else ({ viewModel.addToMyMusic(track) }),
                        onRemoveFromMyMusic = if (libraryIds.contains(track.id))
                                              ({ viewModel.removeFromMyMusic(track) })
                                              else null,
                        onSetCover = { uri -> viewModel.setCustomCover(track, uri) },
                        onResetCover = { viewModel.clearCustomCover(track) }
                    )
                }
            }
        }
    }
}
