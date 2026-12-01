package com.katplus.app.ui.music.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.LibraryAdd
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.katplus.app.data.remote.model.Friend
import com.katplus.app.data.remote.model.TrackObject
import com.katplus.app.data.repository.Playlist
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.music.components.TrackCard
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.Pink
import com.katplus.app.ui.theme.Surface
import com.katplus.app.ui.theme.Void
import com.katplus.app.ui.theme.White

private sealed class FriendsNavState {
    object FriendList : FriendsNavState()
    data class Playlists(val friend: Friend) : FriendsNavState()
    data class Tracks(val friend: Friend, val playlist: Playlist) : FriendsNavState()
}

@Composable
fun FriendsScreen(
    onBack: () -> Unit,
    viewModel: MusicViewModel = sharedMusicViewModel()
) {
    val friends by viewModel.friends.collectAsStateWithLifecycle()
    val friendsLoading by viewModel.friendsLoading.collectAsStateWithLifecycle()
    val friendsError by viewModel.friendsError.collectAsStateWithLifecycle()

    val friendPlaylists by viewModel.friendPlaylists.collectAsStateWithLifecycle()
    val friendPlaylistsLoading by viewModel.friendPlaylistsLoading.collectAsStateWithLifecycle()
    val friendPlaylistsError by viewModel.friendPlaylistsError.collectAsStateWithLifecycle()

    val friendPlaylistTracks by viewModel.friendPlaylistTracks.collectAsStateWithLifecycle()
    val friendPlaylistTracksLoading by viewModel.friendPlaylistTracksLoading.collectAsStateWithLifecycle()

    val followResult by viewModel.followPlaylistResult.collectAsStateWithLifecycle()
    LaunchedEffect(followResult) {
        if (followResult != null) {
            kotlinx.coroutines.delay(3_000)
            viewModel.clearFollowPlaylistResult()
        }
    }

    val savedIds by viewModel.savedTrackIds.collectAsStateWithLifecycle()
    val cachedIds by viewModel.cachedTrackIds.collectAsStateWithLifecycle()
    val downloadingIds by viewModel.downloadingTrackIds.collectAsStateWithLifecycle()
    val libraryIds by viewModel.libraryTrackIds.collectAsStateWithLifecycle()

    var navState by rememberSaveable(stateSaver = androidx.compose.runtime.saveable.Saver(
        save = { state ->
            when (state) {
                is FriendsNavState.FriendList -> listOf("list", 0L, "", "", "")
                is FriendsNavState.Playlists -> listOf("playlists", state.friend.id, state.friend.firstName, state.friend.lastName, state.friend.photoUrl ?: "")
                is FriendsNavState.Tracks -> listOf("tracks", state.friend.id, state.friend.firstName, state.friend.lastName, state.friend.photoUrl ?: "", state.playlist.id, state.playlist.name, state.playlist.ownerId, state.playlist.accessKey ?: "", state.playlist.coverUrl ?: "", state.playlist.trackCount.toString())
            }
        },
        restore = { list ->
            when (list[0]) {
                "playlists" -> FriendsNavState.Playlists(Friend(list[1] as Long, list[2] as String, list[3] as String, (list[4] as String).ifEmpty { null }))
                "tracks" -> FriendsNavState.Tracks(
                    Friend(list[1] as Long, list[2] as String, list[3] as String, (list[4] as String).ifEmpty { null }),
                    Playlist(list[5] as String, list[6] as String, list[7] as String, (list[8] as String).ifEmpty { null }, (list[9] as String).ifEmpty { null }, (list[10] as String).toInt())
                )
                else -> FriendsNavState.FriendList
            }
        }
    )) { mutableStateOf<FriendsNavState>(FriendsNavState.FriendList) }

    var searchQuery by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(Unit) {
        if (friends.isEmpty()) viewModel.loadFriends()
    }

    // followResult is also cleared via the delayed effect above — this block
    // intentionally removed (was clearing instantly, label never rendered).

    BackHandler(enabled = navState !is FriendsNavState.FriendList) {
        when (navState) {
            is FriendsNavState.Tracks -> {
                navState = FriendsNavState.Playlists((navState as FriendsNavState.Tracks).friend)
                viewModel.clearFriendPlaylistTracks()
            }
            is FriendsNavState.Playlists -> {
                navState = FriendsNavState.FriendList
                viewModel.clearFriendPlaylistsError()
            }
            else -> {}
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Void)
    ) {
        when (val state = navState) {
            is FriendsNavState.FriendList -> {
                FriendsTopBar(title = "Плейлисты друзей", onBack = onBack)
                com.katplus.app.ui.music.components.SearchFieldWithSuggestions(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    placeholder = "Поиск друга",
                    scope = com.katplus.app.data.local.dao.SearchScope.FRIENDS,
                    viewModel = viewModel
                )
                FriendListContent(
                    friends = friends,
                    query = searchQuery,
                    isLoading = friendsLoading,
                    error = friendsError,
                    onFriendClick = { friend ->
                        navState = FriendsNavState.Playlists(friend)
                        viewModel.loadFriendPlaylists(friend.id)
                    }
                )
            }
            is FriendsNavState.Playlists -> {
                val friendName = "${state.friend.firstName} ${state.friend.lastName}".trim()
                FriendsTopBar(
                    title = friendName,
                    onBack = {
                        navState = FriendsNavState.FriendList
                        viewModel.clearFriendPlaylistsError()
                    }
                )
                FriendPlaylistsContent(
                    playlists = friendPlaylists,
                    isLoading = friendPlaylistsLoading,
                    error = friendPlaylistsError,
                    onPlaylistClick = { playlist ->
                        navState = FriendsNavState.Tracks(state.friend, playlist)
                        // playlist.ownerId is the ORIGINAL playlist owner (resolved
                        // in MusicRepositoryImpl.getFriendPlaylists from the
                        // `original.owner_id` field for followed playlists).
                        // Passing the friend's id here was the bug — VK returns
                        // empty tracks because the friend doesn't own the album.
                        val ownerForTracks = playlist.ownerId.toLongOrNull() ?: state.friend.id
                        viewModel.loadFriendPlaylistTracks(ownerForTracks, playlist.id, playlist.accessKey)
                    }
                )
            }
            is FriendsNavState.Tracks -> {
                val tracks = friendPlaylistTracks
                FriendsTopBar(
                    title = state.playlist.name,
                    onBack = {
                        navState = FriendsNavState.Playlists(state.friend)
                        viewModel.clearFriendPlaylistTracks()
                    }
                )
                if (tracks.isNotEmpty()) {
                    val saveLabel = followResult ?: "Сохранить плейлист"
                    Button(
                        onClick = {
                            // Same owner-resolution as the tracks-load: VK
                            // wants the ORIGINAL playlist owner (already in
                            // playlist.ownerId), not the friend who follows it.
                            val ownerForFollow = state.playlist.ownerId.toLongOrNull() ?: state.friend.id
                            viewModel.followOrCopyFriendPlaylist(
                                ownerForFollow,
                                state.playlist.id,
                                state.playlist.accessKey,
                                tracks
                            )
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Pink),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.LibraryAdd,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(saveLabel, color = White)
                    }
                }
                FriendPlaylistTracksContent(
                    tracks = tracks,
                    isLoading = friendPlaylistTracksLoading,
                    savedIds = savedIds,
                    cachedIds = cachedIds,
                    downloadingIds = downloadingIds,
                    libraryIds = libraryIds,
                    onPlay = { track, index -> viewModel.playTrack(track, tracks, index) },
                    onLike = { track -> viewModel.toggleLike(track) },
                    onCache = { track -> viewModel.toggleCache(track) },
                    onAddToQueue = { track -> viewModel.addToQueue(track) },
                    onAddToMyMusic = { track -> viewModel.addToMyMusic(track) },
                    onRemoveFromMyMusic = { track -> viewModel.removeFromMyMusic(track) },
                    onSetCover = { track, uri -> viewModel.setCustomCover(track, uri) },
                    onResetCover = { track -> viewModel.clearCustomCover(track) }
                )
            }
        }
    }
}

@Composable
private fun FriendsTopBar(title: String, onBack: () -> Unit) {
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
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = White,
            maxLines = 1,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun FriendListContent(
    friends: List<Friend>,
    query: String,
    isLoading: Boolean,
    error: String?,
    onFriendClick: (Friend) -> Unit
) {
    val filtered = remember(friends, query) {
        if (query.isBlank()) friends
        else friends.filter { f ->
            val name = "${f.firstName} ${f.lastName}"
            name.contains(query, ignoreCase = true)
        }
    }

    when {
        isLoading && friends.isEmpty() -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Pink)
            }
        }
        error != null && friends.isEmpty() -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(error, color = Gray)
            }
        }
        filtered.isEmpty() && !isLoading -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.Group,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = Gray
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = if (query.isBlank()) "Список друзей пуст" else "Не найдено",
                        color = Gray
                    )
                }
            }
        }
        else -> {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 80.dp)
            ) {
                items(filtered, key = { it.id }) { friend ->
                    FriendRow(friend = friend, onClick = { onFriendClick(friend) })
                }
            }
        }
    }
}

@Composable
private fun FriendRow(friend: Friend, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (friend.photoUrl != null) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current)
                    .data(friend.photoUrl)
                    .size(100)
                    .crossfade(true)
                    .build(),
                contentDescription = null,
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape),
                contentScale = ContentScale.Crop
            )
        } else {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(Surface),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Person,
                    contentDescription = null,
                    tint = Gray,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = "${friend.firstName} ${friend.lastName}".trim(),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = White,
            maxLines = 1
        )
    }
}

@Composable
private fun FriendPlaylistsContent(
    playlists: List<Playlist>,
    isLoading: Boolean,
    error: String?,
    onPlaylistClick: (Playlist) -> Unit
) {
    when {
        isLoading && playlists.isEmpty() -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Pink)
            }
        }
        error != null -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = Gray
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(error, color = Gray)
                }
            }
        }
        playlists.isEmpty() && !isLoading -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = Gray
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("Плейлисты не найдены", color = Gray)
                }
            }
        }
        else -> {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 80.dp)
            ) {
                items(playlists, key = { "${it.ownerId}:${it.id}" }) { playlist ->
                    FriendPlaylistRow(playlist = playlist, onClick = { onPlaylistClick(playlist) })
                }
            }
        }
    }
}

@Composable
private fun FriendPlaylistRow(playlist: Playlist, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (playlist.coverUrl != null) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current)
                    .data(playlist.coverUrl)
                    .size(144)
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
private fun FriendPlaylistTracksContent(
    tracks: List<TrackObject>,
    isLoading: Boolean,
    savedIds: Set<String?>,
    cachedIds: Set<String?>,
    downloadingIds: Set<String?>,
    libraryIds: Set<String>,
    onPlay: (TrackObject, Int) -> Unit,
    onLike: (TrackObject) -> Unit,
    onCache: (TrackObject) -> Unit,
    onAddToQueue: (TrackObject) -> Unit,
    onAddToMyMusic: (TrackObject) -> Unit,
    onRemoveFromMyMusic: (TrackObject) -> Unit,
    onSetCover: (TrackObject, android.net.Uri) -> Unit,
    onResetCover: (TrackObject) -> Unit
) {
    when {
        isLoading && tracks.isEmpty() -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Pink)
            }
        }
        tracks.isEmpty() -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Пусто", color = Gray)
            }
        }
        else -> {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 80.dp)
            ) {
                // VK playlists legally hold the same track twice; an id-only
                // key then collides and LazyColumn throws. The index keeps
                // keys unique, and playing by index starts the tapped copy.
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
