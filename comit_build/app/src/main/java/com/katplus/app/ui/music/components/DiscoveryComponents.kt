package com.katplus.app.ui.music.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.katplus.app.data.cache.CoverCacheKey
import com.katplus.app.data.remote.model.TrackObject
import com.katplus.app.data.repository.Playlist
import com.katplus.app.data.repository.VkArtist
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.theme.Blush
import com.katplus.app.ui.theme.Border
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.Layer
import com.katplus.app.ui.theme.Pink
import com.katplus.app.ui.theme.White
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter

/*
 * Building blocks shared by the search tabs, the artist page and the generic
 * discovery list screen. Rows here sit in long lazy lists, so they follow
 * TrackCard's rules: image requests are remembered and sized to the slot,
 * nothing heavy is allocated per row, and click lambdas are built inside the
 * item content (memoised under strong skipping) rather than in the LazyList DSL.
 */

/** "1 трек", "3 трека", "12 треков". */
fun tracksCountLabel(n: Int): String {
    val mod100 = n % 100
    val mod10 = n % 10
    val word = when {
        mod100 in 11..14 -> "треков"
        mod10 == 1 -> "трек"
        mod10 in 2..4 -> "трека"
        else -> "треков"
    }
    return "$n $word"
}

/** Back arrow + title (+ optional second line) for pushed screens. */
@Composable
fun DiscoveryTopBar(
    title: String,
    onBack: () -> Unit,
    subtitle: String? = null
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
                contentDescription = "Назад",
                tint = White
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = Gray,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** Rounded pill used for sort options and toggles. */
@Composable
fun FilterPill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    leadingIcon: ImageVector? = null
) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(if (selected) Pink.copy(alpha = 0.22f) else Layer)
            .border(1.dp, if (selected) Pink.copy(alpha = 0.6f) else Border, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = if (selected) Blush else Gray,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) Blush else White,
            maxLines = 1
        )
    }
}

@Composable
fun CenteredSpinner(modifier: Modifier = Modifier.fillMaxSize()) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        CircularProgressIndicator(color = Pink)
    }
}

/** Empty / error state: an icon, a line of text and, when [onRetry] is set, "Повторить". */
@Composable
fun MessageState(
    text: String,
    icon: ImageVector? = null,
    onRetry: (() -> Unit)? = null,
    modifier: Modifier = Modifier.fillMaxSize()
) {
    Box(modifier = modifier.padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                    tint = Gray
                )
                Spacer(modifier = Modifier.height(12.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodyLarge,
                color = Gray,
                textAlign = TextAlign.Center
            )
            if (onRetry != null) {
                Spacer(modifier = Modifier.height(16.dp))
                RetryButton(onRetry)
            }
        }
    }
}

@Composable
fun RetryButton(onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        border = androidx.compose.foundation.BorderStroke(1.dp, Pink.copy(alpha = 0.6f)),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Blush)
    ) {
        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.width(6.dp))
        Text("Повторить")
    }
}

/**
 * Bottom of a paged list: a spinner while the next page loads, "Повторить"
 * when it failed, otherwise (a cursor exists, nothing loading) an "Ещё"
 * button. [onRetry] loads the next page in both button states.
 */
@Composable
fun LoadMoreFooter(loading: Boolean, failed: Boolean, onRetry: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        when {
            loading -> CircularProgressIndicator(color = Pink, modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
            failed -> RetryButton(onRetry)
            // Cursor present, nothing in flight. Usually the scroll trigger
            // starts the load right away, but a page that added no new rows
            // (all duplicates, or an empty catalog page) leaves the list
            // where it was; the button guarantees the user can always go on.
            else -> OutlinedButton(
                onClick = onRetry,
                border = androidx.compose.foundation.BorderStroke(1.dp, Pink.copy(alpha = 0.6f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Blush)
            ) {
                Text("Ещё")
            }
        }
    }
}

/**
 * Calls [onLoadMore] when the last visible item is within [threshold] items
 * of the end. The flow emits the item count while near the end (and -1
 * otherwise), so it fires again after a page lands and the user is still at
 * the bottom — a plain near-end boolean would stay `true` across that append
 * and never re-fire.
 *
 * Callers must pass [enabled] = false while a page is in flight AND after a
 * failed page. Each finished load then flips the flow through -1 and back, so
 * it re-fires even when the page added no rows (same item count, which
 * distinctUntilChanged alone would swallow), while a failure does not spin
 * retrying — the footer's "Повторить" does that.
 */
@Composable
fun InfiniteScrollEffect(
    listState: LazyListState,
    enabled: Boolean,
    threshold: Int = 10,
    onLoadMore: () -> Unit
) {
    val enabledNow by rememberUpdatedState(enabled)
    val loadMore by rememberUpdatedState(onLoadMore)
    LaunchedEffect(listState, threshold) {
        snapshotFlow {
            if (!enabledNow) return@snapshotFlow -1
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: return@snapshotFlow -1
            if (total > 0 && last >= total - 1 - threshold) total else -1
        }
            .distinctUntilChanged()
            .filter { it >= 0 }
            .collect { loadMore() }
    }
}

/**
 * Inline result line for "add to playlist" (the VM reports it through
 * addToPlaylistStatus, like on the library tabs), auto-cleared.
 */
@Composable
fun AddToPlaylistStatusBanner(viewModel: MusicViewModel) {
    val status by viewModel.addToPlaylistStatus.collectAsStateWithLifecycle()
    LaunchedEffect(status) {
        if (status != null) {
            delay(2500)
            viewModel.clearAddToPlaylistStatus()
        }
    }
    status?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.bodyMedium,
            color = White,
            modifier = Modifier
                .fillMaxWidth()
                .background(Layer)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        )
    }
}

/**
 * TrackCard wired to the shared VM for a catalog list (search results, artist
 * blocks, similar tracks). Playing starts [queue] at [index] — the exact slot,
 * so a list holding the same track twice starts the copy that was tapped.
 * Flags arrive as booleans rather than the id sets, so a like/download on
 * another row doesn't recompose this one.
 */
@Composable
fun DiscoveryTrackCard(
    track: TrackObject,
    queue: List<TrackObject>,
    index: Int,
    isLiked: Boolean,
    isCached: Boolean,
    isDownloading: Boolean,
    inLibrary: Boolean,
    playlists: List<Playlist>,
    viewModel: MusicViewModel
) {
    TrackCard(
        track = track,
        isLiked = isLiked,
        isCached = isCached,
        isDownloading = isDownloading,
        onClick = { viewModel.playTrack(track, queue, index) },
        onSave = { viewModel.toggleLike(track) },
        onCache = { viewModel.toggleCache(track) },
        onAddToQueue = { viewModel.addToQueue(track) },
        onAddToMyMusic = if (inLibrary) null else ({ viewModel.addToMyMusic(track) }),
        onRemoveFromMyMusic = if (inLibrary) ({ viewModel.removeFromMyMusic(track) }) else null,
        onAddToPlaylist = { p -> viewModel.addTrackToPlaylist(track, p) },
        onSetCover = { uri -> viewModel.setCustomCover(track, uri) },
        onResetCover = { viewModel.clearCustomCover(track) },
        availablePlaylists = playlists
    )
}

// ── Artwork ──────────────────────────────────────────────────────────────────

/**
 * Circular artist photo with a person glyph underneath: it shows while the
 * photo loads, when VK has none, and when the load fails (AsyncImage then
 * draws nothing), without an extra painter or state callback per row.
 * [requestPx] sizes the decode to the slot.
 */
@Composable
fun ArtistAvatar(
    artistId: String,
    photoUrl: String?,
    size: Dp,
    requestPx: Int
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(Layer),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Default.Person,
            contentDescription = null,
            tint = Gray,
            modifier = Modifier.size(size * 0.5f)
        )
        if (!photoUrl.isNullOrBlank()) {
            val context = LocalContext.current
            val request = remember(photoUrl, artistId, requestPx, context) {
                // Identity key: VK signs artist photos like covers, so the URL
                // rotates between API calls.
                val key = CoverCacheKey.artist(artistId)
                ImageRequest.Builder(context)
                    .data(photoUrl)
                    .size(requestPx)
                    .memoryCacheKey(key)
                    .diskCacheKey(key)
                    .crossfade(true)
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        }
    }
}

/** Playlist / album cover with a playlist glyph as the no-cover state. */
@Composable
fun RemotePlaylistCover(
    playlist: Playlist,
    size: Dp,
    requestPx: Int,
    corner: Dp = 6.dp
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(corner))
            .background(Layer),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.QueueMusic,
            contentDescription = null,
            tint = Pink,
            modifier = Modifier.size(size * 0.4f)
        )
        val url = playlist.coverUrl
        if (!url.isNullOrBlank()) {
            val context = LocalContext.current
            val request = remember(url, playlist.ownerId, playlist.id, requestPx, context) {
                val key = CoverCacheKey.remotePlaylist(playlist.ownerId, playlist.id)
                ImageRequest.Builder(context)
                    .data(url)
                    .size(requestPx)
                    .memoryCacheKey(key)
                    .diskCacheKey(key)
                    .crossfade(true)
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        }
    }
}

// ── Rows and tiles ───────────────────────────────────────────────────────────

@Composable
fun ArtistRow(artist: VkArtist, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ArtistAvatar(artistId = artist.id, photoUrl = artist.photoUrl, size = 52.dp, requestPx = 156)
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = artist.name,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
fun RemotePlaylistRow(playlist: Playlist, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RemotePlaylistCover(playlist = playlist, size = 52.dp, requestPx = 156)
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = playlist.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val second = listOfNotNull(
                playlist.subtitle?.takeIf { it.isNotBlank() },
                playlist.trackCount.takeIf { it > 0 }?.let { tracksCountLabel(it) }
            ).joinToString(" · ")
            if (second.isNotEmpty()) {
                Text(
                    text = second,
                    style = MaterialTheme.typography.bodySmall,
                    color = Gray,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** Album tile for the artist page's horizontal rows. */
@Composable
fun PlaylistTile(playlist: Playlist, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .width(140.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
    ) {
        RemotePlaylistCover(playlist = playlist, size = 140.dp, requestPx = 420, corner = 8.dp)
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = playlist.name,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        val sub = playlist.subtitle?.takeIf { it.isNotBlank() }
            ?: playlist.trackCount.takeIf { it > 0 }?.let { tracksCountLabel(it) }
        if (sub != null) {
            Text(
                text = sub,
                style = MaterialTheme.typography.bodySmall,
                color = Gray,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** Similar-artist tile for the artist page's horizontal rows. */
@Composable
fun ArtistTile(artist: VkArtist, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .width(104.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        ArtistAvatar(artistId = artist.id, photoUrl = artist.photoUrl, size = 96.dp, requestPx = 288)
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = artist.name,
            style = MaterialTheme.typography.bodyMedium,
            color = White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

/** Block title with an optional trailing action ("Показать все" / "Все треки"). */
@Composable
fun SectionHeader(
    title: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 4.dp, top = 20.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (actionLabel != null && onAction != null) {
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelLarge,
                color = Blush,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onAction)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }
}

/** Horizontal content padding for LazyRows inside the artist page. */
val DiscoveryRowPadding = PaddingValues(horizontal = 12.dp)
val DiscoveryRowSpacing = Arrangement.spacedBy(12.dp)
