package com.katplus.app.ui.music.screens

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.katplus.app.data.log.AppLogger
import com.katplus.app.data.log.RemoteLogShipper
import com.katplus.app.ui.theme.Blush
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.Pink
import com.katplus.app.ui.theme.Surface
import com.katplus.app.ui.theme.Void
import com.katplus.app.ui.theme.White
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen log viewer. Reads the file via [AppLogger.snapshot] and refreshes
 * whenever [AppLogger.changeTick] emits — that way new lines flow in if the
 * user keeps the screen open during a problem reproduction.
 */
@Composable
fun LogViewerScreen(
    logger: AppLogger,
    shipper: RemoteLogShipper,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val tick by logger.changeTick.collectAsStateWithLifecycle()
    // The log file can be ~1 MiB and changeTick fires on every appended line;
    // reading it inside composition blocked the UI thread on each tick. Load it
    // off-main instead. null = first read still in flight (so the "empty log"
    // placeholder doesn't flash before the real content arrives).
    var loadedContent by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(tick) {
        loadedContent = withContext(Dispatchers.IO) { logger.snapshot() }
    }
    val content = loadedContent ?: ""
    val lineCount = remember(content) { content.lines().size }
    val scrollState = rememberScrollState()
    var showClearConfirm by remember { mutableStateOf(false) }
    var shipStatus by remember { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(shipStatus) {
        if (shipStatus != null) {
            kotlinx.coroutines.delay(3_000)
            shipStatus = null
        }
    }

    LaunchedEffect(content) {
        // Keep the latest log line visible.
        scrollState.animateScrollTo(scrollState.maxValue)
    }

    Column(modifier = Modifier.fillMaxSize().background(Void)) {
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
                text = "Логи",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = White,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = {
                // Force a snapshot refresh by bumping the tick.
                logger.i("LogViewer", "user refreshed view")
            }) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = Pink)
            }
            IconButton(onClick = {
                val file = logger.shareableFile()
                if (file.exists() && file.length() > 0) {
                    val uri = FileProvider.getUriForFile(
                        context,
                        context.packageName + ".fileprovider",
                        file
                    )
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(send, "Поделиться логом"))
                }
            }) {
                Icon(Icons.Default.Share, contentDescription = "Share", tint = Pink)
            }
            IconButton(onClick = {
                coroutineScope.launch {
                    val result = shipper.ship()
                    shipStatus = if (result.isSuccess) {
                        "Отправлено в Google Drive"
                    } else {
                        "Ошибка: ${result.exceptionOrNull()?.message ?: "неизвестная ошибка"}"
                    }
                }
            }) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send to Google Drive", tint = Blush)
            }
            IconButton(onClick = { showClearConfirm = true }) {
                Icon(Icons.Default.DeleteSweep, contentDescription = "Clear", tint = Gray)
            }
        }

        if (shipStatus != null) {
            Text(
                text = shipStatus!!,
                color = if (shipStatus!!.startsWith("Отправлено")) Blush else Pink,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            )
        }

        if (loadedContent == null) {
            // First snapshot still loading — keep the body empty.
            Spacer(modifier = Modifier.weight(1f))
        } else if (content.isBlank()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text("Пока ничего не записано", color = Gray)
            }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Surface)
                    .verticalScroll(scrollState)
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Text(
                    text = content,
                    color = White,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 14.sp
                )
            }
            Text(
                text = "$lineCount строк · ${content.length / 1024} KB",
                style = MaterialTheme.typography.bodySmall,
                color = Gray,
                modifier = Modifier.padding(8.dp)
            )
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = com.katplus.app.ui.theme.Layer,
            title = { Text("Очистить лог?", color = White, fontWeight = FontWeight.Bold) },
            text = { Text("Все записанные события будут удалены. Это нельзя отменить.", color = Gray) },
            confirmButton = {
                TextButton(onClick = {
                    logger.clear()
                    showClearConfirm = false
                }) { Text("Очистить", color = Blush) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("Отмена", color = Gray) }
            }
        )
    }
}
