package com.katplus.app.ui.music.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.OfflinePin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.components.TrackCard
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.theme.Blush
import com.katplus.app.ui.theme.Border
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.Layer
import com.katplus.app.ui.theme.Void
import com.katplus.app.ui.theme.White

/**
 * Offline browser: every track currently cached on disk, with LIVE search
 * (filters as you type — no submit). Reached from the Liked header icon.
 *
 * The filter runs against the already-in-memory cached list, so there's no
 * network and no DB round-trip per keystroke.
 */
@Composable
fun CachedAudioScreen(
    onBack: () -> Unit,
    viewModel: MusicViewModel = sharedMusicViewModel()
) {
    val cached by viewModel.cachedTracks.collectAsStateWithLifecycle()
    val savedIds by viewModel.savedTrackIds.collectAsStateWithLifecycle()
    val cachedIds by viewModel.cachedTrackIds.collectAsStateWithLifecycle()
    val downloadingIds by viewModel.downloadingTrackIds.collectAsStateWithLifecycle()
    val libraryIds by viewModel.libraryTrackIds.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()

    var query by rememberSaveable { mutableStateOf("") }

    // Live filter. derivedStateOf keeps this off the recomposition hot path —
    // it only recomputes when the query or the cached list actually changes.
    val filtered by remember(cached) {
        derivedStateOf {
            val q = query.trim()
            if (q.isBlank()) cached
            else cached.filter {
                it.title?.contains(q, ignoreCase = true) == true ||
                it.artist?.contains(q, ignoreCase = true) == true
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Void)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, top = 12.dp, end = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = White)
            }
            Text(
                text = "Кэш",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = White
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "${filtered.size}",
                style = MaterialTheme.typography.bodySmall,
                color = Gray,
                modifier = Modifier.weight(1f)
            )
        }

        com.katplus.app.ui.music.components.SearchFieldWithSuggestions(
            query = query,
            onQueryChange = { query = it },
            placeholder = "Поиск по скачанному",
            scope = com.katplus.app.data.local.dao.SearchScope.CACHED,
            viewModel = viewModel
        )

        when {
            cached.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.OfflinePin,
                            contentDescription = null,
                            modifier = Modifier.size(56.dp),
                            tint = Gray
                        )
                        Spacer(Modifier.height(10.dp))
                        Text("Нет скачанных треков", color = Gray)
                    }
                }
            }
            filtered.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Ничего не найдено", color = Gray)
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 80.dp)
                ) {
                    itemsIndexed(filtered, key = { _, item -> item.id ?: "${item.artist}_${item.title}_${item.duration}" }) { index, track ->
                        TrackCard(
                            track = track,
                            isLiked = savedIds.contains(track.id),
                            isCached = cachedIds.contains(track.id),
                            isDownloading = downloadingIds.contains(track.id),
                            onClick = { viewModel.playTrack(track, filtered, targetIndex = index) },
                            onSave = { viewModel.toggleLike(track) },
                            onCache = { viewModel.toggleCache(track) },
                            onAddToQueue = { viewModel.addToQueue(track) },
                            onAddToMyMusic = if (libraryIds.contains(track.id)) null
                                             else ({ viewModel.addToMyMusic(track) }),
                            onAddToPlaylist = { p -> viewModel.addTrackToPlaylist(track, p) },
                            onSetCover = { uri -> viewModel.setCustomCover(track, uri) },
                            onResetCover = { viewModel.clearCustomCover(track) },
                            availablePlaylists = playlists
                        )
                        HorizontalDivider(color = Border)
                    }
                }
            }
        }
    }
}

/**
 * Shared live-search input: filters as you type, no submit action. The trailing
 * X clears it. Used by the cache browser and the Library slide-out search.
 */
@Composable
fun LiveSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        placeholder = { Text(placeholder, color = Gray) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = Gray) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Default.Close, contentDescription = "Очистить", tint = Gray)
                }
            }
        },
        singleLine = true,
        // Search-as-you-type: the IME action is cosmetic, filtering already
        // happened on every keystroke.
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = White,
            unfocusedTextColor = White,
            cursorColor = Blush,
            focusedBorderColor = Blush,
            unfocusedBorderColor = Border,
            focusedContainerColor = Layer,
            unfocusedContainerColor = Layer
        )
    )
}
