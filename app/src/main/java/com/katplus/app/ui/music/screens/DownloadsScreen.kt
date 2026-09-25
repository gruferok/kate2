package com.katplus.app.ui.music.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Downloading
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.katplus.app.data.local.entity.DownloadQueueEntity
import com.katplus.app.data.local.entity.DownloadStatus
import com.katplus.app.data.remote.model.TrackObject
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.theme.Blush
import com.katplus.app.ui.theme.Border
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.Layer
import com.katplus.app.ui.theme.Pink
import com.katplus.app.ui.theme.Void
import com.katplus.app.ui.theme.White

/**
 * Full view over the download queue. Lives alongside the per-screen
 * [DownloadProgressBar] (which only shows headline counters) — this is where
 * the user comes when they want to see what's pending, what failed and
 * trigger an explicit retry on permanently-failed rows.
 */
@Composable
fun DownloadsScreen(
    onBack: () -> Unit,
    viewModel: MusicViewModel = sharedMusicViewModel()
) {
    val items by viewModel.downloadQueueItems.collectAsStateWithLifecycle()
    val isRunning by viewModel.downloadProcessing.collectAsStateWithLifecycle()
    var showClearConfirm by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Void)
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
                    contentDescription = "Back",
                    tint = White
                )
            }
            Text(
                text = "Загрузки",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = White,
                modifier = Modifier.weight(1f)
            )
            val hasPending = items.any {
                it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.DOWNLOADING
            }
            // Pool running → show Pause; otherwise (paused with pending rows) →
            // show Resume. All download management lives here on the Downloads
            // screen now (removed from the tab headers).
            if (hasPending) {
                if (isRunning) {
                    IconButton(onClick = { viewModel.pauseDownloads() }) {
                        Icon(Icons.Default.Pause, contentDescription = "Пауза", tint = Blush)
                    }
                } else {
                    IconButton(onClick = { viewModel.resumeDownloads() }) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Возобновить", tint = Blush)
                    }
                }
                IconButton(onClick = { showClearConfirm = true }) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = "Очистить очередь", tint = Color(0xFFFF6B6B))
                }
            }
        }

        // Secondary action row for completed / error bulk actions.
        val hasCompleted = items.any { it.status == DownloadStatus.COMPLETED }
        val hasFailed = items.any { it.status == DownloadStatus.FAILED }
        if (hasCompleted || hasFailed) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (hasFailed) {
                    TextButton(onClick = { viewModel.retryAllFailedDownloads() }) {
                        Icon(Icons.Default.Replay, contentDescription = null, tint = Blush, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Перезапустить ошибки", color = Blush, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { viewModel.clearFailedDownloads() }) {
                        Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = Color(0xFFFF6B6B), modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Убрать ошибки", color = Color(0xFFFF6B6B), style = MaterialTheme.typography.bodySmall)
                    }
                }
                Spacer(Modifier.weight(1f))
                if (hasCompleted) {
                    TextButton(onClick = { viewModel.clearCompletedDownloads() }) {
                        Text("Очистить готовые", color = Gray, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        if (showClearConfirm) {
            AlertDialog(
                onDismissRequest = { showClearConfirm = false },
                containerColor = Layer,
                title = { Text("Очистить очередь?", color = White, fontWeight = FontWeight.Bold) },
                text = {
                    Text(
                        "Все ожидающие и текущие загрузки будут удалены из очереди. Уже скачанные файлы останутся.",
                        color = Gray
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.clearDownloadQueue()
                        showClearConfirm = false
                    }) { Text("Очистить", color = Color(0xFFFF6B6B)) }
                },
                dismissButton = {
                    TextButton(onClick = { showClearConfirm = false }) {
                        Text("Отмена", color = Gray)
                    }
                }
            )
        }

        if (items.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.CloudDownload,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = Gray
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "Очередь загрузок пуста",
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
                items(items, key = { it.trackId }) { entity ->
                    DownloadRow(
                        entity = entity,
                        viewModel = viewModel,
                        onRetry = { viewModel.retryFailedDownload(entity.trackId) }
                    )
                    HorizontalDivider(color = Border)
                }
            }
        }
    }
}

@Composable
private fun DownloadRow(
    entity: DownloadQueueEntity,
    viewModel: MusicViewModel,
    onRetry: () -> Unit
) {
    // Resolve title/artist lazily per-row. Suspend lookup against TrackDao so
    // we don't push a giant joined query down to Room — DownloadsScreen is
    // a low-volume view and the per-row hit is cheap. Re-runs whenever the
    // trackId changes (i.e. each row is independent).
    var track by remember(entity.trackId) { mutableStateOf<TrackObject?>(null) }
    LaunchedEffect(entity.trackId) {
        track = viewModel.lookupTrack(entity.trackId)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StatusIndicator(entity.status)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track?.title ?: entity.trackId,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = White,
                maxLines = 1
            )
            Text(
                text = track?.artist ?: "—",
                style = MaterialTheme.typography.bodySmall,
                color = Gray,
                maxLines = 1
            )
            val statusLine = buildStatusLine(entity)
            if (statusLine.isNotEmpty()) {
                Text(
                    text = statusLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = Gray,
                    maxLines = 1
                )
            }
            if (entity.status == DownloadStatus.FAILED && !entity.errorMessage.isNullOrBlank()) {
                Text(
                    text = entity.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFFF6B6B),
                    maxLines = 2
                )
            }
        }
        if (entity.status == DownloadStatus.FAILED) {
            TextButton(onClick = onRetry) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = null,
                        tint = Blush,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("Повторить", color = Blush)
                }
            }
        }
    }
}

@Composable
private fun StatusIndicator(status: DownloadStatus) {
    when (status) {
        DownloadStatus.DOWNLOADING -> {
            // Spinner ties the row visually to the actively-downloading state
            // — distinct from the static QUEUED hourglass icon.
            Box(
                modifier = Modifier.size(32.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    color = Pink,
                    strokeWidth = 2.dp
                )
            }
        }
        else -> {
            val (icon: ImageVector, tint: Color) = when (status) {
                DownloadStatus.QUEUED -> Icons.Default.HourglassEmpty to Gray
                DownloadStatus.COMPLETED -> Icons.Default.CheckCircle to Blush
                DownloadStatus.FAILED -> Icons.Default.ErrorOutline to Color(0xFFFF6B6B)
                DownloadStatus.DOWNLOADING -> Icons.Default.Downloading to Pink // unreachable
            }
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .background(Layer, shape = androidx.compose.foundation.shape.CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = status.name,
                    tint = tint,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

private fun buildStatusLine(entity: DownloadQueueEntity): String {
    val parts = mutableListOf<String>()
    parts += when (entity.status) {
        DownloadStatus.QUEUED -> "В очереди"
        DownloadStatus.DOWNLOADING -> "Скачивается"
        DownloadStatus.COMPLETED -> "Готово"
        DownloadStatus.FAILED -> "Ошибка"
    }
    if (entity.retryCount > 0) {
        parts += "попыток: ${entity.retryCount}"
    }
    return parts.joinToString(" · ")
}
