package com.katplus.app.ui.music.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import sh.calvin.reorderable.ReorderableItem
import com.katplus.app.ui.music.components.DragHandleArea
import com.katplus.app.ui.music.components.rememberDragHandleReady
import sh.calvin.reorderable.rememberReorderableLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.LibraryAddCheck
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.katplus.app.data.gdrive.LockState
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.music.components.PullToRefreshBox
import com.katplus.app.ui.music.components.ScreenHeader
import com.katplus.app.ui.music.components.TrackCard
import com.katplus.app.ui.settings.ReportComposeDialog
import com.katplus.app.ui.theme.Blush
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.Layer
import com.katplus.app.ui.theme.Pink
import com.katplus.app.ui.theme.Void
import com.katplus.app.ui.theme.White
import com.vkontakte.music.BuildConfig

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LibraryScreen(
    onNavigateDownloads: () -> Unit = {},
    onNavigateDevices: () -> Unit = {},
    onLogout: () -> Unit = {},
    viewModel: MusicViewModel = sharedMusicViewModel()
) {
    val tracks by viewModel.libraryTracks.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val savedIds by viewModel.savedTrackIds.collectAsStateWithLifecycle()
    val cachedIds by viewModel.cachedTrackIds.collectAsStateWithLifecycle()
    val downloadingIds by viewModel.downloadingTrackIds.collectAsStateWithLifecycle()
    val localImportStatus by viewModel.localImportStatus.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val addToPlaylistStatus by viewModel.addToPlaylistStatus.collectAsStateWithLifecycle()
    LaunchedEffect(addToPlaylistStatus) {
        if (addToPlaylistStatus != null) {
            kotlinx.coroutines.delay(2500)
            viewModel.clearAddToPlaylistStatus()
        }
    }

    // SAF picker for local audio import. Multi-select; mime audio/*.
    val importLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<android.net.Uri> ->
        if (uris.isNotEmpty()) viewModel.importLocalTracks(uris)
    }

    // Snackbar feedback for local import outcome.
    LaunchedEffect(localImportStatus) {
        if (localImportStatus != null) {
            kotlinx.coroutines.delay(4_000)
            viewModel.clearLocalImportStatus()
        }
    }

    LaunchedEffect(Unit) {
        if (tracks.isEmpty()) viewModel.loadLibrary()
    }

    var showSettings by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }

    // Live library search: toggled by tapping the EMO logo in the header.
    // Filters as you type — no submit. Survives rotation via rememberSaveable.
    var showLibrarySearch by rememberSaveable { mutableStateOf(false) }
    var libraryQuery by rememberSaveable { mutableStateOf("") }
    val isFiltering = libraryQuery.isNotBlank()
    val visibleTracks by remember(tracks) {
        derivedStateOf {
            val q = libraryQuery.trim()
            if (q.isBlank()) tracks
            else tracks.filter {
                it.title?.contains(q, ignoreCase = true) == true ||
                it.artist?.contains(q, ignoreCase = true) == true
            }
        }
    }

    // Track multi-select mode. Long-press a track → "Выбрать несколько" in
    // the sheet flips this on with that track pre-selected. Tap toggles
    // additional tracks; trash icon in top bar bulk-deletes after confirm.
    val selectedTrackIds = rememberSaveable(
        saver = androidx.compose.runtime.saveable.listSaver(
            save = { it.toList() },
            restore = { restored -> mutableStateListOf<String>().apply { addAll(restored) } }
        )
    ) { mutableStateListOf<String>() }
    val trackSelectionMode = selectedTrackIds.isNotEmpty()
    var showBulkDeleteConfirm by remember { mutableStateOf(false) }

    androidx.activity.compose.BackHandler(enabled = trackSelectionMode) {
        selectedTrackIds.clear()
    }

    if (showLogs) {
        // System Back closes the log viewer like its arrow does instead of
        // leaving the Library route (or the app) altogether.
        androidx.activity.compose.BackHandler { showLogs = false }
        LogViewerScreen(
            logger = viewModel.logger,
            shipper = viewModel.remoteLogShipper,
            onBack = { showLogs = false }
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Void)
    ) {
        if (trackSelectionMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Layer)
                    .padding(start = 8.dp, top = 12.dp, end = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { selectedTrackIds.clear() }) {
                    Icon(Icons.Default.Close, contentDescription = "Cancel", tint = White)
                }
                Text(
                    text = "Выбрано: ${selectedTrackIds.size}",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = White,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { showBulkDeleteConfirm = true }, enabled = selectedTrackIds.isNotEmpty()) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "Delete selected",
                        tint = if (selectedTrackIds.isNotEmpty()) Color(0xFFFF6B6B) else Gray
                    )
                }
            }
        } else {
            ScreenHeader(
                title = "Library",
                // Tap the EMO mark → slide out the live library search.
                onLogoClick = {
                    showLibrarySearch = !showLibrarySearch
                    if (!showLibrarySearch) libraryQuery = ""
                }
            ) {
                IconButton(onClick = { showSettings = true }) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = "Settings",
                        tint = Gray
                    )
                }
                IconButton(onClick = onNavigateDevices) {
                    Icon(
                        imageVector = Icons.Default.Devices,
                        contentDescription = "Устройства",
                        tint = Blush
                    )
                }
                IconButton(onClick = onNavigateDownloads) {
                    Icon(
                        imageVector = Icons.Default.Download,
                        contentDescription = "Очередь загрузок",
                        tint = Blush
                    )
                }
                IconButton(onClick = {
                    // mime "audio/*" filters the picker to playable formats.
                    importLauncher.launch(arrayOf("audio/*"))
                }) {
                    Icon(
                        imageVector = Icons.Default.FileUpload,
                        contentDescription = "Импорт из памяти",
                        tint = Blush
                    )
                }
                if (tracks.isNotEmpty()) {
                    // Separate "download My Music" button — enqueues the whole
                    // library. Kept distinct from the queue-control button so a
                    // tap doesn't get confused with "resume".
                    IconButton(
                        onClick = { viewModel.cacheLibrary() },
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.LibraryAddCheck,
                            contentDescription = "Скачать мою музыку",
                            tint = Blush,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    // Download management (pause / resume / clear / errors) now
                    // lives entirely on the Downloads screen — reachable via the
                    // download icon above. This header only ENQUEUES.
                }
            }
        }

        if (showBulkDeleteConfirm) {
            AlertDialog(
                onDismissRequest = { showBulkDeleteConfirm = false },
                containerColor = Layer,
                title = { Text("Удалить треки?", color = White, fontWeight = FontWeight.Bold) },
                text = {
                    Text(
                        "Из моей музыки будет удалено ${selectedTrackIds.size} трек(ов). Действие нельзя отменить.",
                        color = Gray
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val toDelete = tracks.filter { it.id in selectedTrackIds }
                        viewModel.removeFromMyMusicBulk(toDelete)
                        selectedTrackIds.clear()
                        showBulkDeleteConfirm = false
                    }) { Text("Удалить", color = Color(0xFFFF6B6B)) }
                },
                dismissButton = {
                    TextButton(onClick = { showBulkDeleteConfirm = false }) {
                        Text("Отмена", color = Gray)
                    }
                }
            )
        }
        if (showSettings) {
            SettingsDialog(
                viewModel = viewModel,
                onDismiss = { showSettings = false },
                onOpenLogs = {
                    showSettings = false
                    showLogs = true
                },
                onLogout = {
                    showSettings = false
                    onLogout()
                }
            )
        }

        // Raised when the user tries to cache without storage access. Without
        // it the visible /sdcard/EMO/ folder is never created and tracks land in
        // the invisible internal cache. Offer to grant the permission — K-12:
        // the All-files screen is API 30+ only; 24–29 need the runtime dialog.
        val storagePrompt by viewModel.storagePermissionPrompt.collectAsStateWithLifecycle()
        if (storagePrompt) {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            val storagePermLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
            ) { viewModel.refreshStoragePermission() }
            val runtimePermMode = viewModel.needsRuntimeStoragePermission
            AlertDialog(
                onDismissRequest = { viewModel.dismissStoragePermissionPrompt() },
                containerColor = Layer,
                title = { Text("Нужен доступ к файлам", color = White, fontWeight = FontWeight.Bold) },
                text = {
                    Text(
                        if (runtimePermMode) {
                            "Чтобы треки скачивались в видимую папку /sdcard/EMO/, разрешите доступ к хранилищу. " +
                            "Без него папка не создаётся, а треки уходят во внутренний кэш и пропадают при его очистке. " +
                            "После выдачи доступа уже скачанное перенесётся в EMO автоматически."
                        } else {
                            "Чтобы треки скачивались в видимую папку /sdcard/EMO/, включите «Доступ ко всем файлам». " +
                            "Без него папка не создаётся, а треки уходят во внутренний кэш и пропадают при его очистке. " +
                            "После выдачи доступа уже скачанное перенесётся в EMO автоматически."
                        },
                        color = Gray
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.dismissStoragePermissionPrompt()
                        if (runtimePermMode) {
                            storagePermLauncher.launch(viewModel.legacyStoragePermissions)
                        } else {
                            runCatching { ctx.startActivity(viewModel.requestExternalStoragePermissionIntent()) }
                        }
                    }) { Text("Выдать доступ", color = Blush) }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.dismissStoragePermissionPrompt() }) {
                        Text("Позже", color = Gray)
                    }
                }
            )
        }

        // Slide-out live search over the library (toggled by the logo tap).
        androidx.compose.animation.AnimatedVisibility(visible = showLibrarySearch) {
            com.katplus.app.ui.music.components.SearchFieldWithSuggestions(
                query = libraryQuery,
                onQueryChange = { libraryQuery = it },
                placeholder = "Поиск по библиотеке",
                scope = com.katplus.app.data.local.dao.SearchScope.LIBRARY,
                viewModel = viewModel
            )
        }

        DownloadProgressSection(viewModel)

        when {
            isLoading && tracks.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Pink)
                }
            }
            tracks.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.MusicNote,
                            contentDescription = null,
                            modifier = Modifier.size(64.dp),
                            tint = Gray
                        )
                        Text(
                            text = "Здесь будет твоя добавленная музыка",
                            style = MaterialTheme.typography.bodyLarge,
                            color = Gray
                        )
                    }
                }
            }
            else -> {
                // Drag-reorder: only active OUTSIDE of multi-select mode.
                // In selection mode the long-press gesture toggles selection
                // via the cards' own context sheet, so wiring a drag-handle
                // would conflict. We keep the same LazyColumn either way —
                // just gate the handle modifier on `!trackSelectionMode`.
                val lazyListState = rememberLazyListState()
                val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
                    viewModel.reorderLibrary(from.index, to.index)
                }
                val dragHandleReady = rememberDragHandleReady(
                    lazyListState, reorderableState
                )
                // Pull-to-refresh hits loadLibrary() which calls repository.refreshLibrary()
                // → upsertFromNetwork repopulates streamUrls; tracks that VK
                // removed/blocked stay with empty streamUrl and continue to
                // render the "Недоступно" badge, but everything reachable
                // becomes playable again on the next emission of libraryTracks.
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
                        itemsIndexed(visibleTracks, key = { _, item -> item.id ?: "${item.artist}_${item.title}_${item.duration}" }) { index, track ->
                            val itemKey = track.id ?: "${track.artist}_${track.title}_${track.duration}"
                            ReorderableItem(reorderableState, key = itemKey) { _ ->
                              // The handle lives on this wrapper, never on the
                              // card, and only while the list is settled — see
                              // DragHandleArea for why both matter.
                              // Reorder is disabled while a search filter is
                              // active: reorderLibrary() works on positions in
                              // the FULL library, but the visible indices here
                              // are those of the filtered subset — dragging
                              // would write the wrong order.
                              DragHandleArea(
                                enabled = dragHandleReady && !trackSelectionMode && !isFiltering
                              ) {
                                TrackCard(
                                    track = track,
                                    isLiked = savedIds.contains(track.id),
                                    isCached = cachedIds.contains(track.id),
                                    isDownloading = downloadingIds.contains(track.id),
                                    isSelected = trackSelectionMode && track.id != null && track.id in selectedTrackIds,
                                    onClick = {
                                        if (trackSelectionMode) {
                                            track.id?.let { id ->
                                                if (id in selectedTrackIds) selectedTrackIds.remove(id)
                                                else selectedTrackIds.add(id)
                                            }
                                        } else {
                                            // Queue = what's on screen, so playing a
                                            // search hit advances through the results.
                                            viewModel.playTrack(track, visibleTracks, targetIndex = index)
                                        }
                                    },
                                    onSave = { viewModel.toggleLike(track) },
                                    onCache = { viewModel.toggleCache(track) },
                                    onAddToQueue = { viewModel.addToQueue(track) },
                                    onRemoveFromMyMusic = { viewModel.removeFromMyMusic(track) },
                                    onStartSelection = {
                                        track.id?.let { id ->
                                            if (id !in selectedTrackIds) selectedTrackIds.add(id)
                                        }
                                    },
                                    onAddToPlaylist = { p -> viewModel.addTrackToPlaylist(track, p) },
                                    onSetCover = { uri -> viewModel.setCustomCover(track, uri) },
                                    onResetCover = { viewModel.clearCustomCover(track) },
                                    availablePlaylists = playlists,
                                    inReorderableList = !trackSelectionMode && !isFiltering,
                                    onUnavailableInfo = {
                                        viewModel.loadLibrary()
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

/** K-24: human-readable export timestamp for the settings screen. */
private fun formatExportDate(ms: Long): String =
    java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ms))

@Composable
private fun SettingsDialog(
    viewModel: MusicViewModel,
    onDismiss: () -> Unit,
    onOpenLogs: () -> Unit,
    onLogout: () -> Unit = {}
) {
    val useRoot by viewModel.useRootFallback.collectAsStateWithLifecycle()
    val gdriveAutoShip by viewModel.gdriveAutoShipEnabled.collectAsStateWithLifecycle()
    val downloadDelayMs by viewModel.downloadDelayMs.collectAsStateWithLifecycle()
    val lockState by viewModel.lockState.collectAsStateWithLifecycle()
    val reportSending by viewModel.reportSending.collectAsStateWithLifecycle()
    val reportResult by viewModel.reportResult.collectAsStateWithLifecycle()
    val shipResult by viewModel.shipResult.collectAsStateWithLifecycle()
    val clearCacheState by viewModel.clearCacheState.collectAsStateWithLifecycle()
    val pendingUploadCount by viewModel.pendingUploadCount.collectAsStateWithLifecycle()
    val storageReady by viewModel.externalStorageReady.collectAsStateWithLifecycle()
    val migrationStatus by viewModel.migrationStatus.collectAsStateWithLifecycle()
    val mp3ConversionStatus by viewModel.mp3ConversionStatus.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current

    // Re-check the permission flag when the dialog opens AND on every resume
    // while it is open, so a user returning from the Settings → "All files
    // access" screen gets an updated indicator without re-opening the dialog.
    // (A LaunchedEffect(Unit) ran only once; ON_RESUME is also delivered on
    // first composition, which covers the "dialog opens" case.)
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        viewModel.refreshStoragePermission()
    }

    var showReportDialog by remember { mutableStateOf(false) }
    var showClearCacheConfirm by remember { mutableStateOf(false) }
    var showCacheAllConfirm by remember { mutableStateOf(false) }
    var showLogoutConfirm by remember { mutableStateOf(false) }
    // K-24: restore overwrites the database — always confirm first.
    var showRestoreConfirm by remember { mutableStateOf(false) }
    var exportAtMs by remember { mutableStateOf(viewModel.exportTimestampMs()) }
    val backupInfo by viewModel.infoMessage.collectAsStateWithLifecycle()

    LaunchedEffect(backupInfo) {
        // The export file's mtime lands with the atomic rename; re-read it as
        // soon as the operation reports its outcome.
        if (backupInfo != null) exportAtMs = viewModel.exportTimestampMs()
    }

    LaunchedEffect(clearCacheState) {
        if (clearCacheState != null && !clearCacheState!!.startsWith("Очистка")) {
            kotlinx.coroutines.delay(4_000)
            viewModel.clearClearCacheState()
        }
    }

    LaunchedEffect(shipResult) {
        if (shipResult != null) {
            kotlinx.coroutines.delay(4_000)
            viewModel.clearShipResult()
        }
    }

    LaunchedEffect(reportResult) {
        val r = reportResult
        if (r != null) {
            // Close the dialog the moment we know the outcome; the inline
            // status text under the button still shows the result for 4s.
            if (showReportDialog) showReportDialog = false
            kotlinx.coroutines.delay(4_000)
            viewModel.clearReportResult()
        }
    }

    if (showReportDialog) {
        ReportComposeDialog(
            isSending = reportSending,
            onSend = { text, attachLog ->
                // Fire and forget — dialog stays up showing the spinner; the
                // LaunchedEffect(reportResult) above dismisses it when done.
                viewModel.sendReport(text, attachLog)
            },
            onDismiss = { if (!reportSending) showReportDialog = false }
        )
    }

    if (showRestoreConfirm) {
        AlertDialog(
            onDismissRequest = { showRestoreConfirm = false },
            containerColor = Layer,
            title = { Text("Восстановление из копии", color = White, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    text = "База данных будет перезаписана данными резервной копии" +
                        (if (exportAtMs > 0) " от ${formatExportDate(exportAtMs)}" else "") +
                        ". Действие нельзя отменить. Продолжить?",
                    color = Gray,
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showRestoreConfirm = false
                    viewModel.importBackup()
                }) {
                    Text("Восстановить", color = Pink)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestoreConfirm = false }) {
                    Text("Отмена", color = Gray)
                }
            }
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Layer,
        title = { Text("Настройки", color = White, fontWeight = FontWeight.Bold) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                // Root fallback toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Использовать root для обновления токена",
                            color = White,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "Когда auth.refreshToken не помог, читать токен из VK через su. Выключи, чтобы Magisk не спрашивал разрешения.",
                            color = Gray,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = useRoot,
                        onCheckedChange = { viewModel.setUseRootFallback(it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Blush,
                            checkedTrackColor = Pink.copy(alpha = 0.5f)
                        )
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // ── Configurable download throttle ─────────────────────────
                // Wider gap = lower CAPTCHA risk but slower bulk-cache; the
                // 1–30s clamp lives in AppSettings so a slider glitch can't
                // push the value into nonsense territory.
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(
                        text = "Задержка между загрузками",
                        color = White,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "Текущая: ${downloadDelayMs / 1000}s (плюс случайный jitter до 1.4s)",
                        color = Gray,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Slider(
                        value = (downloadDelayMs / 1000L).toFloat(),
                        onValueChange = { v -> viewModel.setDownloadDelaySeconds(v.toInt()) },
                        valueRange = 1f..30f,
                        steps = 28,
                        colors = SliderDefaults.colors(
                            thumbColor = Blush,
                            activeTrackColor = Pink,
                            inactiveTrackColor = Gray.copy(alpha = 0.3f)
                        )
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // ── Параллельные потоки загрузки ────────────────────────────
                // 1 = последовательно (безопасно для анти-бота VK). Больше =
                // быстрее массовое кэширование, но выше шанс поймать CAPTCHA.
                // Применяется при следующем старте очереди (возобновление /
                // новое добавление), чтобы размер пула был стабильным.
                val concurrency by viewModel.downloadConcurrency.collectAsStateWithLifecycle()
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(
                        text = "Потоки загрузки",
                        color = White,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = if (concurrency == 1) "Текущее: 1 (последовательно — безопасно)"
                               else "Текущее: $concurrency потока(ов) — быстрее, но выше риск CAPTCHA",
                        color = if (concurrency > 4) Pink else Gray,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Slider(
                        value = concurrency.toFloat(),
                        onValueChange = { v -> viewModel.setDownloadConcurrency(v.toInt()) },
                        // Apply to a running pool on release so the active thread
                        // count changes live without thrashing during the drag.
                        onValueChangeFinished = { viewModel.applyDownloadConcurrencyLive() },
                        valueRange = 1f..8f,
                        steps = 6,
                        colors = SliderDefaults.colors(
                            thumbColor = Blush,
                            activeTrackColor = Pink,
                            inactiveTrackColor = Gray.copy(alpha = 0.3f)
                        )
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // ── Расширенное хранилище (/sdcard/EMO) ──────────────────────
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Void)
                        .padding(vertical = 10.dp, horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Folder,
                        contentDescription = null,
                        tint = if (storageReady) Blush else Pink
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Расширенное хранилище",
                            color = White,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = if (storageReady) {
                                "Файлы хранятся в /sdcard/EMO/. Доступ есть."
                            } else {
                                "Нужно разрешить доступ ко всем файлам, чтобы кэш виделся в файловом менеджере."
                            },
                            color = Gray,
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (migrationStatus != null) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Миграция: $migrationStatus",
                                color = Blush,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        if (mp3ConversionStatus != null) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = mp3ConversionStatus!!,
                                color = Blush,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    if (!storageReady) {
                        // K-12: API 24–29 take the runtime READ/WRITE request;
                        // API 30+ open the "All files access" settings screen.
                        val storagePermLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                            androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
                        ) { viewModel.refreshStoragePermission() }
                        TextButton(onClick = {
                            if (viewModel.needsRuntimeStoragePermission) {
                                storagePermLauncher.launch(viewModel.legacyStoragePermissions)
                            } else {
                                // Returns an Intent — launch from the Compose context.
                                try {
                                    context.startActivity(viewModel.requestExternalStoragePermissionIntent())
                                } catch (_: Exception) { /* user cancelled / unsupported */ }
                            }
                        }) {
                            Text("Разрешить", color = Blush)
                        }
                    } else {
                        TextButton(onClick = { viewModel.refreshStoragePermission() }) {
                            Text("Обновить", color = Blush)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Logs section
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Void)
                        .padding(vertical = 10.dp, horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ReceiptLong,
                        contentDescription = null,
                        tint = Blush
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Логи приложения",
                            color = White,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "События, ошибки, refresh токена. Можно поделиться файлом.",
                            color = Gray,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    TextButton(onClick = onOpenLogs) {
                        Text("Открыть", color = Blush)
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // ── Резервная копия и перенос (K-24) ──────────────────────────
                // Экспорт медиатеки в /sdcard/EMO/.emo/export/v1-export.json:
                // только данные и несекретные настройки, без токенов VK.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Void)
                        .padding(vertical = 10.dp, horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.FileUpload,
                        contentDescription = null,
                        tint = Blush
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Резервная копия и перенос",
                            color = White,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "Медиатека, плейлисты и настройки сохраняются в /sdcard/EMO/.emo/export/v1-export.json. Токены VK в копию не включаются.",
                            color = Gray,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = if (exportAtMs > 0) "Копия от ${formatExportDate(exportAtMs)}" else "Копия не найдена",
                            color = if (exportAtMs > 0) Blush else Gray,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                Button(
                    onClick = { viewModel.exportBackup() },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Pink)
                ) {
                    Text("Экспортировать медиатеку")
                }

                Spacer(modifier = Modifier.height(6.dp))

                Button(
                    onClick = { showRestoreConfirm = true },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = exportAtMs > 0,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Void,
                        contentColor = Blush
                    )
                ) {
                    Text("Восстановить из копии")
                }

                if (backupInfo != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = backupInfo!!,
                        color = if (backupInfo!!.startsWith("Ошибка")) Pink else Blush,
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Remote reports section
                Text(
                    text = "Удалённые отчёты",
                    color = White,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(6.dp))

                // GDrive connection status line
                val bootstrapConfigured = BuildConfig.EMO_BOOTSTRAP_URL.isNotBlank()
                val statusText = when {
                    !bootstrapConfigured -> "GDrive: bootstrap не настроен"
                    lockState is LockState.ConnectionError -> "GDrive: ошибка соединения"
                    else -> "GDrive: подключён"
                }
                val statusColor = when {
                    !bootstrapConfigured -> Gray
                    lockState is LockState.ConnectionError -> Pink
                    else -> Blush
                }
                Text(
                    text = statusText,
                    color = statusColor,
                    style = MaterialTheme.typography.bodySmall
                )

                // Device ID display
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Это устройство: ${viewModel.deviceId}",
                    color = Gray,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Send report button
                Button(
                    onClick = { showReportDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = bootstrapConfigured,
                    colors = ButtonDefaults.buttonColors(containerColor = Pink)
                ) {
                    Text("Отправить отчёт")
                }

                if (reportResult != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = reportResult!!,
                        color = when {
                            reportResult!!.startsWith("Отправлено") -> Blush
                            reportResult!!.startsWith("В очереди") -> Gray
                            else -> Pink
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                if (pendingUploadCount > 0) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(Void)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "$pendingUploadCount отч${
                                when {
                                    pendingUploadCount % 10 == 1 && pendingUploadCount % 100 != 11 -> "ёт ожидает"
                                    pendingUploadCount % 10 in 2..4 && pendingUploadCount % 100 !in 12..14 -> "ёта ожидают"
                                    else -> "ётов ожидают"
                                }
                            } отправки",
                            color = Gray,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = { viewModel.retryPendingUploads() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text("Повторить сейчас", color = Blush, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Auto-ship toggle
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Авто-отправка ошибок",
                            color = White,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "При ошибке отправит лог на диск (не чаще раза в 30 сек).",
                            color = Gray,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = gdriveAutoShip,
                        onCheckedChange = { viewModel.setGdriveAutoShipEnabled(it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Blush,
                            checkedTrackColor = Pink.copy(alpha = 0.5f)
                        )
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Destructive: wipe SimpleCache + reset all isCached flags.
                // Used when legacy LRU eviction left half-cached tracks; user
                // gets a clean baseline and re-queues what they actually want.
                Text(
                    text = "Кэш",
                    color = White,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedButton(
                    onClick = { showClearCacheConfirm = true },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = clearCacheState?.startsWith("Очистка") != true,
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFFF6B6B).copy(alpha = 0.5f))
                ) {
                    Text("Очистить весь кэш", color = Color(0xFFFF6B6B))
                }
                if (clearCacheState != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = clearCacheState!!,
                        color = if (clearCacheState!!.startsWith("Очищено")) Blush else Gray,
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Mass re-cache: queues everything (library + liked + every
                // playlist) through the throttled DownloadManager. New tracks
                // are auto-migrated into clean .m4a in EMO/_audio as they
                // land. Gated behind a confirm dialog because we're talking
                // ~100GB on a typical library.
                Button(
                    onClick = { showCacheAllConfirm = true },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Pink)
                ) {
                    Text("Скачать всю библиотеку в EMO (~100GB)")
                }
                if (showCacheAllConfirm) {
                    AlertDialog(
                        onDismissRequest = { showCacheAllConfirm = false },
                        containerColor = Layer,
                        title = { Text("Скачать всю библиотеку?", color = White, fontWeight = FontWeight.Bold) },
                        text = {
                            Text(
                                "Будут перекачаны и переконвертированы в .m4a все 15k+ треков. Это займёт несколько часов и около 100GB трафика. Wi-Fi рекомендуется.",
                                color = Gray
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                showCacheAllConfirm = false
                                viewModel.cacheEverything()
                            }) { Text("Да", color = Blush) }
                        },
                        dismissButton = {
                            TextButton(onClick = { showCacheAllConfirm = false }) {
                                Text("Отмена", color = Gray)
                            }
                        }
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    text = "Аккаунт VK",
                    color = White,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedButton(
                    onClick = { showLogoutConfirm = true },
                    modifier = Modifier.fillMaxWidth(),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFFF6B6B).copy(alpha = 0.5f))
                ) {
                    Text("Выйти из аккаунта", color = Color(0xFFFF6B6B))
                }
                if (showLogoutConfirm) {
                    AlertDialog(
                        onDismissRequest = { showLogoutConfirm = false },
                        containerColor = Layer,
                        title = { Text("Выйти из аккаунта?", color = White, fontWeight = FontWeight.Bold) },
                        text = {
                            Text(
                                "Локально скачанные треки и понравившиеся останутся на устройстве.",
                                color = Gray
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                showLogoutConfirm = false
                                onLogout()
                            }) { Text("Выйти", color = Pink) }
                        },
                        dismissButton = {
                            TextButton(onClick = { showLogoutConfirm = false }) {
                                Text("Отмена", color = Gray)
                            }
                        }
                    )
                }
                Spacer(modifier = Modifier.height(14.dp))
                // Config hint
                Text(
                    text = "Конфиг и лок-режим управляются файлом `EMO/${viewModel.deviceId}/config.json` на твоём Drive.",
                    color = Gray,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(Void)
                        .padding(8.dp)
                )

                if (showClearCacheConfirm) {
                    AlertDialog(
                        onDismissRequest = { showClearCacheConfirm = false },
                        containerColor = Layer,
                        title = { Text("Очистить весь кэш?", color = White, fontWeight = FontWeight.Bold) },
                        text = {
                            Text(
                                "Все скачанные треки будут удалены с устройства и галочки кэша сброшены. " +
                                "Те что захочешь оставить — заново тапнешь ☁️.",
                                color = Gray
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                showClearCacheConfirm = false
                                viewModel.clearDownloadedCache()
                            }) { Text("Очистить", color = Color(0xFFFF6B6B)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { showClearCacheConfirm = false }) {
                                Text("Отмена", color = Gray)
                            }
                        }
                    )
                }

                if (shipResult != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = shipResult!!,
                        color = if (shipResult!!.startsWith("Лог")) Blush else Pink,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть", color = Blush) }
        }
    )
}

@Composable
fun CacheActionButton(
    isDownloading: Boolean,
    onCacheAll: () -> Unit,
    onCancel: () -> Unit,
    idleIcon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Default.CloudDownload,
    idleDescription: String = "Cache all"
) {
    if (isDownloading) {
        // Spinning indicator so the user SEES work in progress, with a Pause
        // glyph on top — tapping PAUSES (keeps the queue), it does NOT clear it.
        // (Clearing the queue is an explicit, confirmed action on the Downloads
        // screen.) Wrapped in IconButton(40dp) for the same footprint/centering
        // as the sibling header buttons.
        IconButton(
            onClick = onCancel,
            modifier = Modifier.size(40.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    modifier = Modifier.size(26.dp),
                    strokeWidth = 2.dp,
                    color = Blush
                )
                Icon(
                    imageVector = Icons.Default.Pause,
                    contentDescription = "Пауза",
                    tint = Blush,
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    } else {
        IconButton(
            onClick = onCacheAll,
            modifier = Modifier.size(40.dp)
        ) {
            Icon(
                imageVector = idleIcon,
                contentDescription = idleDescription,
                tint = Blush,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

/**
 * Self-contained download progress strip: collects [MusicViewModel.downloadProgress]
 * itself so the per-second ticks of an active queue invalidate ONLY this scope.
 * When the collect lived at screen level, every tick recomposed the whole
 * screen body — stacked on top of a fling that read as scroll jank in the
 * track lists. Renders exactly what the old inline block rendered (including
 * nothing when the queue is idle/done).
 */
@Composable
fun DownloadProgressSection(viewModel: MusicViewModel) {
    val downloadProgress by viewModel.downloadProgress.collectAsStateWithLifecycle()
    if (downloadProgress.totalQueued > 0 &&
        (downloadProgress.completed + downloadProgress.failed) < downloadProgress.totalQueued
    ) {
        DownloadProgressBar(
            completed = downloadProgress.completed,
            failed = downloadProgress.failed,
            total = downloadProgress.totalQueued,
            currentTitle = downloadProgress.current?.title
        )
    }
}

@Composable
fun DownloadProgressBar(
    completed: Int,
    failed: Int,
    total: Int,
    currentTitle: String?
) {
    val ratio = if (total > 0) (completed + failed).toFloat() / total.toFloat() else 0f
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Layer)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.CloudDownload,
                contentDescription = null,
                tint = Blush,
                modifier = Modifier.size(14.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = currentTitle?.let { "Загрузка: $it" } ?: "Подготовка...",
                style = MaterialTheme.typography.bodySmall,
                color = White,
                maxLines = 1,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "$completed/$total" + if (failed > 0) "  ⚠$failed" else "",
                style = MaterialTheme.typography.bodySmall,
                color = Gray
            )
        }
        Spacer(Modifier.height(6.dp))
        LinearProgressIndicator(
            progress = { ratio },
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp),
            color = Blush,
            trackColor = Gray.copy(alpha = 0.2f)
        )
    }
}
