package com.katplus.app.ui.music.components

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import coil.imageLoader
import coil.request.ImageRequest
import com.vkontakte.music.R
import androidx.palette.graphics.Palette
import androidx.palette.graphics.Palette.Builder
import android.graphics.Bitmap
import androidx.compose.ui.graphics.toArgb
import coil.request.SuccessResult
import coil.request.ImageResult
import java.util.concurrent.TimeUnit
import com.katplus.app.ui.theme.*

/**
 * Maps a cover string to a model Coil can fetch. Remote covers are http(s)
 * URLs (used as-is); custom covers are absolute filesystem paths which Coil
 * won't resolve as a bare String (no scheme), so we wrap them in a [java.io.File].
 */
fun coverModel(coverUrl: String?): Any? = when {
    coverUrl.isNullOrBlank() -> null
    coverUrl.startsWith("http", ignoreCase = true) -> coverUrl
    coverUrl.startsWith("file://") -> java.io.File(android.net.Uri.parse(coverUrl).path ?: coverUrl)
    coverUrl.startsWith("/") -> java.io.File(coverUrl)
    else -> coverUrl
}

/**
 * Square track artwork with a guaranteed visual: when [coverUrl] is blank or
 * the image fails to load, the EMO mark is shown bright on a dark tile instead
 * of an empty hole. [coverUrl] accepts both remote URLs and local file paths
 * (custom covers live at EMO/_covers/<id>.jpg).
 */
@Composable
fun TrackCover(
    coverUrl: String?,
    modifier: Modifier = Modifier,
    cornerDp: Int = 6,
    /**
     * Stable identity (track id) for remote covers. VK signs album-art URLs —
     * the CDN shard + hash rotate on every library refresh — so keying Coil's
     * cache by the raw URL means a rotated URL misses the disk entry and the
     * cover disappears offline. When [coverId] is set we pin the cache key to
     * the track identity for HTTP covers, so a rotated-but-identical image
     * still resolves from cache (and we skip re-downloading it). Local/custom
     * covers keep Coil's default path-based key so a cover change invalidates.
     */
    coverId: String? = null
) {
    val context = LocalContext.current
    // emo_logo is a square opaque JPG; used (Crop, full-bleed) as both the
    // "no cover" fallback and the load-error image. It rides on the request as
    // Coil drawable resources rather than a painterResource(): that decoded the
    // JPG on the main thread for every row that entered composition, while
    // Coil only resolves it for a row that actually needs it, through the
    // Resources drawable cache (decoded once, then shared). Using
    // Coil's fallback/error instead of an onState callback also avoids a
    // per-item recomposition on every image load — important for smooth fling.
    // The request is remembered so a recomposing row doesn't rebuild it (and
    // AsyncImage sees an equal model and skips).
    val request = remember(coverUrl, coverId, context) {
        val model = coverModel(coverUrl)
        val stableKey = coverId?.takeIf { it.isNotBlank() && model is String }
            ?.let { com.katplus.app.data.cache.CoverCacheKey.track(it) }
        ImageRequest.Builder(context)
            .data(model)
            .size(132)
            .apply {
                if (stableKey != null) {
                    memoryCacheKey(stableKey)
                    diskCacheKey(stableKey)
                }
            }
            .error(R.drawable.emo_logo)
            .fallback(R.drawable.emo_logo)
            .crossfade(true)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        modifier = modifier
            .clip(RoundedCornerShape(cornerDp.dp))
            .background(Layer),
        contentScale = ContentScale.Crop
    )
}

/**
 * Navigation actions of the track context sheet ("Похожие треки",
 * "Перейти к исполнителю"). Provided once in MainScreen via
 * [LocalTrackMenuActions] so every TrackCard on every screen gets them
 * without each screen threading two more callbacks through its rows.
 * Read only while the sheet is open, so rows pay nothing for it.
 */
@Stable
class TrackMenuActions(
    val onSimilar: (com.katplus.app.data.remote.model.TrackObject) -> Unit,
    val onArtist: (com.katplus.app.data.remote.model.TrackObject) -> Unit
)

/** Null outside MainScreen (previews, the login flow): the sheet just omits the rows. */
val LocalTrackMenuActions = staticCompositionLocalOf<TrackMenuActions?> { null }

/**
 * Hosts the reorderable drag handle for one list row.
 *
 * `longPressDraggableHandle()` (sh.calvin.reorderable 2.2.0) is a `composed`
 * modifier that writes the handle's position and size from
 * `onGloballyPositioned` into snapshot state it also READS while composing.
 * A composed modifier is materialised inside the composable it is attached to,
 * so during a fling — when every item's position in the window changes on every
 * frame — that composable is invalidated on every frame. Attached to
 * [TrackCard] this recomposed the entire row ~8x more often than rows actually
 * entered the viewport (measured with atrace: 475 vs 55 compositions per 10 s
 * fling).
 *
 * Keeping the handle on this wrapper made each of those invalidations cheap
 * (one empty Box; [content] is a memoised lambda, so the row inside skips), but
 * it did not make them go away: every visible row still re-materialised a
 * `composed` modifier chain on every frame of every scroll.
 *
 * So [enabled] exists. Pass `false` while the list is scrolling — see
 * [rememberDragHandleReady] — and the per-frame work disappears entirely,
 * because with no handle attached there is nothing reading the position state.
 * The handle comes back the moment the list settles, which is the only state a
 * long-press-to-drag can start from anyway.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun sh.calvin.reorderable.ReorderableCollectionItemScope.DragHandleArea(
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    Box(modifier = if (enabled) Modifier.longPressDraggableHandle() else Modifier) {
        content()
    }
}

/**
 * "Is it worth attaching drag handles right now?" — false while the list is
 * scrolling, true when it settles.
 *
 * The `isAnyItemDragging` term is what keeps this safe: a reorder drag
 * auto-scrolls the list near its edges, which sets `isScrollInProgress`, and
 * dropping the handle mid-gesture would abort the drag. A drag can only START
 * from a settled list, so by the time auto-scroll kicks in this is already
 * true and stays true.
 *
 * Wrapped in [derivedStateOf] so rows recompose when the answer flips (twice
 * per gesture) rather than on every scroll frame.
 */
@Composable
fun rememberDragHandleReady(
    listState: androidx.compose.foundation.lazy.LazyListState,
    reorderableState: sh.calvin.reorderable.ReorderableLazyListState
): Boolean {
    val ready by remember(listState, reorderableState) {
        derivedStateOf { reorderableState.isAnyItemDragging || !listState.isScrollInProgress }
    }
    return ready
}

/**
 * Icon button for a track row. Material3's [IconButton] wraps its content in a
 * minimum-touch-target Box plus a content-colour provider; in a list row that
 * is three extra layout nodes and a measurable slice of the row's composition
 * cost, for a size we override anyway. This keeps the circular ripple
 * (`clickable` uses `LocalIndication`) and drops the rest.
 */
@Composable
private fun RowIconButton(
    onClick: () -> Unit,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun TrackCard(
    track: com.katplus.app.data.remote.model.TrackObject,
    onClick: () -> Unit,
    onSave: () -> Unit,
    onCache: () -> Unit = {},
    onAddToQueue: () -> Unit = {},
    onAddToMyMusic: (() -> Unit)? = null,
    onRemoveFromMyMusic: (() -> Unit)? = null,
    /**
     * Optional "remove from THIS playlist" callback. Wired by [PlaylistScreen]
     * when the user is viewing a specific playlist's tracks. The sheet shows
     * a separate "Удалить из плейлиста" row when non-null so the user can tell
     * the action apart from "Удалить из моей музыки" (which deletes from the
     * library entirely via audio.delete).
     */
    onRemoveFromPlaylist: (() -> Unit)? = null,
    onStartSelection: (() -> Unit)? = null,
    /**
     * Optional snackbar/info-message hook. When the user taps an unavailable
     * track we surface a hint so they understand why nothing played; if
     * unset, the tap is just a no-op.
     */
    onUnavailableInfo: (() -> Unit)? = null,
    /**
     * Optional "add to playlist" callback. When non-null AND
     * [availablePlaylists] has entries, the long-press sheet shows the
     * "Добавить в плейлист" row which opens a secondary picker; tapping a
     * playlist there invokes this lambda with the chosen [com.katplus.app.data.repository.Playlist].
     */
    onAddToPlaylist: ((com.katplus.app.data.repository.Playlist) -> Unit)? = null,
    /**
     * Optional "set custom cover" callback. When non-null the long-press sheet
     * shows a "Сменить обложку" row that opens the system image picker; the
     * chosen image Uri is handed back here.
     */
    onSetCover: ((android.net.Uri) -> Unit)? = null,
    /**
     * Optional "reset cover to default" callback. The sheet only shows the
     * "Сбросить обложку" row when this is non-null AND the track currently has
     * a custom cover (so we don't offer a reset that does nothing).
     */
    onResetCover: (() -> Unit)? = null,
    availablePlaylists: List<com.katplus.app.data.repository.Playlist> = emptyList(),
    isSelected: Boolean = false,
    isLiked: Boolean = false,
    isCached: Boolean = false,
    isDownloading: Boolean = false,
    /**
     * Signals that this card lives inside a reorderable list. Long-press is
     * then owned by the drag handle the CALLER hosts on a wrapper around this
     * card (see the screens), so the card only takes taps and exposes a 3-dot
     * menu as the alternative way to open the context sheet.
     *
     * The handle deliberately does NOT come in as a Modifier parameter:
     * `longPressDraggableHandle()` is a `composed` modifier that writes the
     * handle position/size from `onGloballyPositioned` into snapshot state it
     * reads during composition, and a composed modifier is materialised inside
     * the composable it is attached to. Attaching it here therefore
     * invalidated the whole row on every scroll frame (measured: 475 TrackCard
     * compositions per 10 s fling vs 55 rows actually entering the viewport),
     * and the fresh Modifier instance per composition also made the card
     * unskippable. Keep it on the wrapper.
     */
    inReorderableList: Boolean = false
) {
    // Long-press opens a context sheet whose only action right now is "add to
    // queue". Keeping the menu in TrackCard means screens don't need to
    // duplicate the dismiss/state plumbing per-list.
    var showSheet by remember { mutableStateOf(false) }
    var showPlaylistPicker by remember { mutableStateOf(false) }
    // NOTE: the two ModalBottomSheet states are created lazily INSIDE their
    // `if (showSheet)` / `if (showPlaylistPicker)` blocks below, not here. Each
    // rememberModalBottomSheetState builds an AnchoredDraggableState with
    // animation specs — allocating two per row for every TrackCard made fling
    // scrolling janky (the sheets are open one-at-a-time, rarely). Deferring
    // them keeps the per-row composition cost down.
    // System image picker for "Сменить обложку". GetContent gives a one-shot
    // readable Uri which is enough since saveCustomCover copies the bytes into
    // our own EMO/_covers file immediately (no persistable permission needed).
    // Composed LAZILY (same reasoning as the deferred sheet states above):
    // rememberLauncherForActivityResult registers a saveable UUID + registry
    // entry per call, and paying that for every row that scrolls past is
    // measurable jank in a fling. The launcher only exists while the sheet is
    // open or a pick is in flight; coverPickInFlight is saveable so a pick
    // survives the row's own recompositions until the result lands.
    var coverPickInFlight by rememberSaveable { mutableStateOf(false) }
    val coverPickLauncher = if (showSheet || coverPickInFlight) {
        androidx.activity.compose.rememberLauncherForActivityResult(
            contract = androidx.activity.result.contract.ActivityResultContracts.GetContent()
        ) { uri: android.net.Uri? ->
            coverPickInFlight = false
            if (uri != null) onSetCover?.invoke(uri)
        }
    } else null
    // Prefer a user-set custom cover (local file path) over the VK cover.
    val coverUrl = track.customCoverPath?.takeIf { it.isNotBlank() } ?: track.coverUrl
    // A VK track without a streamUrl is unplayable from network — VK removed
    // it, the user's region is blocked, or the library row predates the last
    // refresh. EXCEPT when we have a cached copy on disk (`isCached`), in
    // which case the file plays locally regardless of what VK is currently
    // serving. Local (`local:`) tracks always play from disk too.
    val isUnavailable = !(track.id?.startsWith("local:") ?: false) &&
        !isCached &&
        track.streamUrl.isNullOrBlank()
    // Tap routing: unavailable tracks no-op (or fire the info hook) so the
    // user doesn't see a playback error after tapping; everything else falls
    // through to the regular onClick.
    val effectiveOnClick: () -> Unit = if (isUnavailable) {
        { onUnavailableInfo?.invoke() }
    } else onClick
    val rowGestureModifier = if (inReorderableList) {
        // In a reorderable list, long-press starts a drag on the wrapper the
        // caller provides. Plain clickable handles the tap so we don't
        // double-bind the long-press.
        Modifier.clickable(onClick = effectiveOnClick)
    } else {
        Modifier.combinedClickable(
            onClick = effectiveOnClick,
            onLongClick = { showSheet = true }
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (isSelected) Layer else androidx.compose.ui.graphics.Color.Transparent)
            .then(rowGestureModifier)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TrackCover(
            coverUrl = coverUrl,
            modifier = Modifier.size(52.dp),
            coverId = track.id
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            // Title/artist colors dim to gray@50% when unavailable so the row
            // visually recedes — the user still sees the track exists (so
            // they can re-find it after a library refresh) but it doesn't
            // compete with the playable rows around it.
            val titleColor = if (isUnavailable) Gray.copy(alpha = 0.5f) else White
            val subColor = if (isUnavailable) Gray.copy(alpha = 0.5f) else Gray
            Text(
                text = track.title ?: "Unknown",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = titleColor,
                maxLines = 1
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = track.artist ?: "Unknown Artist",
                    style = MaterialTheme.typography.bodyMedium,
                    color = subColor,
                    maxLines = 1,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (isUnavailable) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0x33FFFFFF))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "Недоступно",
                            style = MaterialTheme.typography.labelSmall,
                            color = White,
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }
        // Cache toggle: separate from like. Three visual states:
        //  - cached (filled cloud-done) → tap clears the cache for this track
        //  - downloading (small spinner/sync icon) → already in queue, tap is a no-op
        //  - not cached (cloud-download outline) → tap enqueues
        //  - unavailable → disabled (nothing to download)
        RowIconButton(
            onClick = onCache,
            enabled = !isDownloading && !isUnavailable
        ) {
            val (icon, tint) = when {
                isCached -> Icons.Default.CloudDone to Blush
                isDownloading -> Icons.Default.Downloading to Gray
                else -> Icons.Default.CloudDownload to Gray
            }
            Icon(
                imageVector = icon,
                contentDescription = when {
                    isCached -> "Remove from cache"
                    isDownloading -> "Downloading"
                    else -> "Cache"
                },
                tint = tint,
                modifier = Modifier.size(20.dp)
            )
        }
        if (onAddToMyMusic != null) {
            RowIconButton(onClick = onAddToMyMusic) {
                Icon(
                    imageVector = Icons.Outlined.LibraryAdd,
                    contentDescription = "Add to my music",
                    tint = Blush,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        RowIconButton(onClick = onSave) {
            Icon(
                imageVector = if (isLiked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                contentDescription = if (isLiked) "Unlike" else "Save",
                tint = Pink,
                modifier = Modifier.size(20.dp)
            )
        }
        // 3-dot menu on every row: it's the discoverable way into the context
        // sheet (long-press is invisible, and in reorderable lists it's taken
        // by drag anyway).
        RowIconButton(onClick = { showSheet = true }) {
            Icon(
                imageVector = Icons.Default.MoreVert,
                contentDescription = "Ещё",
                tint = Gray,
                modifier = Modifier.size(20.dp)
            )
        }
    }

    if (showSheet) {
        // skipPartiallyExpanded: open at full content height immediately so the
        // last row (e.g. "Выбрать несколько") isn't clipped at a half detent.
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val menuActions = LocalTrackMenuActions.current
        ModalBottomSheet(
            onDismissRequest = { showSheet = false },
            sheetState = sheetState,
            containerColor = Surface
        ) {
            Column(modifier = Modifier.padding(bottom = 16.dp)) {
                // Track header — title + artist for confirmation
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TrackCover(
                        coverUrl = coverUrl,
                        modifier = Modifier.size(48.dp),
                        coverId = track.id
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = track.title ?: "Unknown",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = White,
                            maxLines = 1
                        )
                        Text(
                            text = track.artist ?: "Unknown Artist",
                            style = MaterialTheme.typography.bodySmall,
                            color = Gray,
                            maxLines = 1
                        )
                    }
                }
                HorizontalDivider(color = Border)
                if (!isUnavailable) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onAddToQueue()
                                showSheet = false
                            }
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                            contentDescription = null,
                            tint = Pink,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = "Добавить в очередь",
                            style = MaterialTheme.typography.bodyLarge,
                            color = White
                        )
                    }
                }
                // VK has no recommendations for tracks it doesn't know, so
                // local imports don't get "similar".
                if (menuActions != null && track.id != null && !track.id.startsWith("local:")) {
                    HorizontalDivider(color = Border)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showSheet = false
                                menuActions.onSimilar(track)
                            }
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = Blush,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = "Похожие треки",
                            style = MaterialTheme.typography.bodyLarge,
                            color = White
                        )
                    }
                }
                // Local tracks still get this row: the handler falls back to a
                // search by the artist name when VK has no artist card.
                if (menuActions != null && !track.artist.isNullOrBlank()) {
                    HorizontalDivider(color = Border)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showSheet = false
                                menuActions.onArtist(track)
                            }
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Person,
                            contentDescription = null,
                            tint = Blush,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = "Перейти к исполнителю",
                            style = MaterialTheme.typography.bodyLarge,
                            color = White
                        )
                    }
                }
                if (onAddToMyMusic != null) {
                    HorizontalDivider(color = Border)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onAddToMyMusic()
                                showSheet = false
                            }
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.LibraryAdd,
                            contentDescription = null,
                            tint = Blush,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = "Добавить в мою музыку",
                            style = MaterialTheme.typography.bodyLarge,
                            color = White
                        )
                    }
                }
                if (onRemoveFromPlaylist != null) {
                    HorizontalDivider(color = Border)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onRemoveFromPlaylist()
                                showSheet = false
                            }
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlaylistRemove,
                            contentDescription = null,
                            tint = androidx.compose.ui.graphics.Color(0xFFFF6B6B),
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = "Удалить из плейлиста",
                            style = MaterialTheme.typography.bodyLarge,
                            color = White
                        )
                    }
                }
                if (onRemoveFromMyMusic != null) {
                    HorizontalDivider(color = Border)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onRemoveFromMyMusic()
                                showSheet = false
                            }
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = null,
                            tint = androidx.compose.ui.graphics.Color(0xFFFF6B6B),
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = "Удалить из моей музыки",
                            style = MaterialTheme.typography.bodyLarge,
                            color = White
                        )
                    }
                }
                if (onAddToPlaylist != null && !isUnavailable) {
                    HorizontalDivider(color = Border)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                // Close the primary sheet first; the picker
                                // sheet opens via its own state guard below.
                                showSheet = false
                                showPlaylistPicker = true
                            }
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.PlaylistAdd,
                            contentDescription = null,
                            tint = Blush,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = "Добавить в плейлист",
                            style = MaterialTheme.typography.bodyLarge,
                            color = White
                        )
                    }
                }
                if (onSetCover != null) {
                    HorizontalDivider(color = Border)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                // Order matters: flag the pick BEFORE closing
                                // the sheet so the conditional launcher above
                                // stays composed through the recomposition.
                                coverPickInFlight = true
                                showSheet = false
                                coverPickLauncher?.launch("image/*")
                            }
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Image,
                            contentDescription = null,
                            tint = Blush,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = "Сменить обложку",
                            style = MaterialTheme.typography.bodyLarge,
                            color = White
                        )
                    }
                }
                // Reset-to-default only when a custom cover is actually set.
                if (onResetCover != null && !track.customCoverPath.isNullOrBlank()) {
                    HorizontalDivider(color = Border)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onResetCover()
                                showSheet = false
                            }
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.HideImage,
                            contentDescription = null,
                            tint = Gray,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = "Сбросить обложку",
                            style = MaterialTheme.typography.bodyLarge,
                            color = White
                        )
                    }
                }
                if (onStartSelection != null) {
                    HorizontalDivider(color = Border)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onStartSelection()
                                showSheet = false
                            }
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Checklist,
                            contentDescription = null,
                            tint = Blush,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = "Выбрать несколько",
                            style = MaterialTheme.typography.bodyLarge,
                            color = White
                        )
                    }
                }
            }
        }
    }

    if (showPlaylistPicker) {
        val pickerSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showPlaylistPicker = false },
            sheetState = pickerSheetState,
            containerColor = Surface
        ) {
            Column(modifier = Modifier.padding(bottom = 16.dp)) {
                Text(
                    text = "Добавить в плейлист",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = White,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                )
                HorizontalDivider(color = Border)
                if (availablePlaylists.isEmpty()) {
                    Text(
                        text = "Нет плейлистов",
                        color = Gray,
                        modifier = Modifier.padding(16.dp)
                    )
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 480.dp)) {
                        items(availablePlaylists, key = { "${it.ownerId}:${it.id}" }) { p ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onAddToPlaylist?.invoke(p)
                                        showPlaylistPicker = false
                                    }
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = p.name,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = White,
                                        maxLines = 1
                                    )
                                }
                                Text(
                                    text = "${p.trackCount}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Gray
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun DynamicBackground(
    imageUrl: String?,
    /** Track identity for remote covers — shares the stable disk entry with
     *  [TrackCover] so the palette resolves offline after VK rotates the URL. */
    coverId: String? = null,
    content: @Composable () -> Unit
) {
    var backgroundColor by remember { mutableStateOf(Color.Black) }
    var accentColor by remember { mutableStateOf(Color.Black) }

    val context = LocalContext.current

    LaunchedEffect(imageUrl) {
        if (imageUrl != null) {
            val loader = context.imageLoader
            val request = ImageRequest.Builder(context)
                .data(coverModel(imageUrl))
                .allowHardware(false)
                // Two colours don't need the full-resolution art; a small
                // bitmap keeps both the decode and the palette pass cheap.
                .size(128)
                .apply {
                    if (!coverId.isNullOrBlank() && imageUrl.startsWith("http", ignoreCase = true)) {
                        diskCacheKey(com.katplus.app.data.cache.CoverCacheKey.track(coverId))
                        // Decode-only pass for the palette: memory entries would
                        // be software bitmaps competing with the UI's keys.
                        memoryCachePolicy(coil.request.CachePolicy.DISABLED)
                    }
                }
                .build()

            val result = loader.execute(request)
            if (result is SuccessResult) {
                val bitmap = (result.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                if (bitmap != null) {
                    // generate() quantises every pixel; LaunchedEffect runs on
                    // Main, where that cost lands as a dropped frame on each
                    // track change.
                    val palette = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        Palette.from(bitmap).generate()
                    }
                    accentColor = getDominantColor(palette)
                    backgroundColor = getDarkVibrantColor(palette)
                }
            }
        }
    }

    val gradientBrush = remember(accentColor, backgroundColor) {
        Brush.verticalGradient(
            colors = listOf(
                accentColor.copy(alpha = 0.6f),
                backgroundColor.copy(alpha = 0.95f),
                Color.Black
            )
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .background(gradientBrush)
    ) {
        content()
    }
}

fun getDominantColor(palette: Palette): Color {
    return Color(palette.getDominantColor(Color.Black.toArgb()))
}

fun getDarkVibrantColor(palette: Palette): Color {
    return Color(palette.getDarkVibrantColor(Color.Black.toArgb()))
}
