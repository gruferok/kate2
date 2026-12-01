package com.katplus.app.ui.music.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.katplus.app.data.remote.model.TrackObject
import com.katplus.app.data.repository.ArtistPage
import com.katplus.app.data.repository.VkArtist
import com.katplus.app.ui.music.DiscoveryNavigator
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.components.AddToPlaylistStatusBanner
import com.katplus.app.ui.music.components.ArtistAvatar
import com.katplus.app.ui.music.components.ArtistTile
import com.katplus.app.ui.music.components.CenteredSpinner
import com.katplus.app.ui.music.components.DiscoveryRowPadding
import com.katplus.app.ui.music.components.DiscoveryRowSpacing
import com.katplus.app.ui.music.components.DiscoveryTopBar
import com.katplus.app.ui.music.components.DiscoveryTrackCard
import com.katplus.app.ui.music.components.MessageState
import com.katplus.app.ui.music.components.PlaylistTile
import com.katplus.app.ui.music.components.SectionHeader
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.theme.*

/** Tracks blocks on the overview are previews; the full list is one tap away. */
private const val ARTIST_BLOCK_TRACK_LIMIT = 10

@Composable
fun ArtistScreen(
    artistId: String,
    initialName: String?,
    navigator: DiscoveryNavigator,
    onBack: () -> Unit,
    viewModel: MusicViewModel = sharedMusicViewModel()
) {
    val pages by viewModel.artistPages.collectAsStateWithLifecycle()
    val ui = pages[artistId]

    // Also keyed on "missing": the VM keeps only the last few artist pages, so
    // coming back to an evicted one has to load it again. loadArtist is a
    // no-op while a load runs or once the page is held.
    val missing = ui == null
    LaunchedEffect(artistId, missing) {
        viewModel.loadArtist(artistId, initialName)
    }

    val page = ui?.page
    val name = ui?.name?.takeIf { it.isNotBlank() }
        ?: page?.artist?.name?.takeIf { it.isNotBlank() }
        ?: initialName.orEmpty()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Void)
    ) {
        // The header carries the big name once the page is in; until then the
        // bar shows it so the screen isn't anonymous while loading.
        DiscoveryTopBar(title = if (page == null) name else "", onBack = onBack)
        AddToPlaylistStatusBanner(viewModel)
        val error = ui?.error
        when {
            page != null -> ArtistContent(
                artistId = artistId,
                name = name,
                page = page,
                navigator = navigator,
                viewModel = viewModel
            )
            error != null && ui?.loading != true -> MessageState(
                text = error,
                icon = Icons.Default.Person,
                onRetry = { viewModel.loadArtist(artistId, name, force = true) }
            )
            else -> CenteredSpinner()
        }
    }
}

@Composable
private fun ArtistContent(
    artistId: String,
    name: String,
    page: ArtistPage,
    navigator: DiscoveryNavigator,
    viewModel: MusicViewModel
) {
    val savedIds by viewModel.savedTrackIds.collectAsStateWithLifecycle()
    val cachedIds by viewModel.cachedTrackIds.collectAsStateWithLifecycle()
    val downloadingIds by viewModel.downloadingTrackIds.collectAsStateWithLifecycle()
    val libraryIds by viewModel.libraryTrackIds.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()

    val blocks = page.blocks
    val firstTracksBlock = remember(blocks) { blocks.indexOfFirst { it.tracks.isNotEmpty() } }
    val listState = rememberLazyListState()

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 80.dp)
    ) {
        item(key = "header", contentType = "header") {
            ArtistHeader(
                artist = page.artist,
                name = name,
                playable = blocks.getOrNull(firstTracksBlock)?.tracks,
                viewModel = viewModel
            )
        }
        if (blocks.isEmpty()) {
            item(key = "empty", contentType = "empty") {
                MessageState(
                    text = "VK пока ничего не показывает для этого исполнителя",
                    icon = Icons.Default.MusicNote,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 32.dp)
                )
            }
        }
        blocks.forEachIndexed { bi, block ->
            if (block.tracks.isEmpty() && block.playlists.isEmpty() && block.artists.isEmpty()) return@forEachIndexed
            val moreSection = block.moreSectionId
            val isFirstTracks = bi == firstTracksBlock
            item(key = "b$bi:title", contentType = "sectionHeader") {
                when {
                    moreSection != null -> SectionHeader(
                        title = block.title,
                        actionLabel = "Показать все",
                        onAction = { navigator.openSection(moreSection, block.title) }
                    )
                    // VK gave no "show all" for the top tracks: the artist's
                    // full catalogue (audio.getAudiosByArtist) stands in.
                    isFirstTracks -> SectionHeader(
                        title = block.title,
                        actionLabel = "Все треки",
                        onAction = { navigator.openArtistTracks(artistId, name) }
                    )
                    else -> SectionHeader(title = block.title)
                }
            }
            if (block.tracks.isNotEmpty()) {
                val blockTracks = block.tracks
                itemsIndexed(
                    blockTracks.take(ARTIST_BLOCK_TRACK_LIMIT),
                    key = { i, t -> "b$bi:t$i:${t.id ?: "${t.artist}_${t.title}"}" },
                    contentType = { _, _ -> "track" }
                ) { i, track ->
                    val id = track.id
                    // Queue = the block's full list, so playback continues past
                    // the ten rows shown here.
                    DiscoveryTrackCard(
                        track = track,
                        queue = blockTracks,
                        index = i,
                        isLiked = id != null && id in savedIds,
                        isCached = id != null && id in cachedIds,
                        isDownloading = id != null && id in downloadingIds,
                        inLibrary = id != null && id in libraryIds,
                        playlists = playlists,
                        viewModel = viewModel
                    )
                }
            }
            if (block.playlists.isNotEmpty()) {
                item(key = "b$bi:playlists", contentType = "playlistRow") {
                    LazyRow(
                        contentPadding = DiscoveryRowPadding,
                        horizontalArrangement = DiscoveryRowSpacing,
                        modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)
                    ) {
                        itemsIndexed(
                            block.playlists,
                            key = { i, p -> "$i:${p.ownerId}_${p.id}" },
                            contentType = { _, _ -> "playlistTile" }
                        ) { _, playlist ->
                            PlaylistTile(playlist = playlist, onClick = { navigator.openPlaylist(playlist) })
                        }
                    }
                }
            }
            if (block.artists.isNotEmpty()) {
                item(key = "b$bi:artists", contentType = "artistRow") {
                    LazyRow(
                        contentPadding = DiscoveryRowPadding,
                        horizontalArrangement = DiscoveryRowSpacing,
                        modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)
                    ) {
                        itemsIndexed(
                            block.artists,
                            key = { i, a -> "$i:${a.id}" },
                            contentType = { _, _ -> "artistTile" }
                        ) { _, artist ->
                            ArtistTile(artist = artist, onClick = { navigator.openArtist(artist) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistHeader(
    artist: VkArtist,
    name: String,
    playable: List<TrackObject>?,
    viewModel: MusicViewModel
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        ArtistAvatar(artistId = artist.id, photoUrl = artist.photoUrl, size = 168.dp, requestPx = 504)
        Spacer(modifier = Modifier.height(14.dp))
        Text(
            text = name,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
        if (!playable.isNullOrEmpty()) {
            Spacer(modifier = Modifier.height(14.dp))
            Button(
                onClick = { viewModel.playTrack(playable.first(), playable, 0) },
                colors = ButtonDefaults.buttonColors(containerColor = Pink)
            ) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = null,
                    tint = White,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Слушать", color = White, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
