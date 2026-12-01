package com.katplus.app.ui.music.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.katplus.app.sync.CmdMsg
import com.katplus.app.sync.LinkState
import com.katplus.app.sync.PairedDeviceStore
import com.katplus.app.sync.PairingUi
import com.katplus.app.sync.SyncClock
import com.katplus.app.sync.SyncCrypto
import com.katplus.app.sync.SyncPeer
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.components.TrackCover
import com.katplus.app.ui.music.formatTime
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.theme.Blush
import com.katplus.app.ui.theme.Border
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.GreenLive
import com.katplus.app.ui.theme.Layer
import com.katplus.app.ui.theme.Pink
import com.katplus.app.ui.theme.Surface
import com.katplus.app.ui.theme.Void
import com.katplus.app.ui.theme.White
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * LAN sync hub: devices on the same Wi-Fi, PIN pairing, and per-device
 * now-playing with remote control, handoff and "Слушать вместе".
 * The pairing dialogs live in MainScreen, not here: the PC can start pairing
 * while the phone shows any screen.
 */
@Composable
fun DevicesScreen(
    onBack: () -> Unit,
    viewModel: MusicViewModel = sharedMusicViewModel()
) {
    val sync = viewModel.lanSync
    val peers by sync.peers.collectAsStateWithLifecycle()
    var showManual by remember { mutableStateOf(false) }
    var confirmUnpair by remember { mutableStateOf<SyncPeer?>(null) }

    // Remote positions are extrapolated locally; a coarse tick is enough for a label.
    var now by remember { mutableLongStateOf(SyncClock.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            now = SyncClock.now()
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
                .padding(start = 8.dp, top = 12.dp, end = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад", tint = White)
            }
            Text(
                text = "Устройства",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = White,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { showManual = true }) {
                Icon(Icons.Default.Add, contentDescription = null, tint = Blush, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("По IP", color = Blush)
            }
        }
        Text(
            text = "Телефон и ПК должны быть в одной Wi-Fi сети. Это устройство: ${sync.myName}",
            color = Gray,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
        val followers = peers.count { it.followsMe }
        if (followers > 0) {
            Text(
                text = "Ведёте: $followers",
                color = Pink,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
            )
        }
        OutputLatencyRow(
            trimMs = sync.latencyTrimMs.collectAsStateWithLifecycle().value,
            // Cached in the manager; re-read every few seconds so a Bluetooth
            // headset connecting shows up without reopening the screen.
            autoMs = remember(now / 5_000) { sync.autoLatencyMs() },
            onTrim = { sync.setLatencyTrim(it) }
        )
        HorizontalDivider(color = Border)

        if (peers.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Pink, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Ищем устройства…\nОткройте EMO на ПК или подключитесь по IP.",
                        color = Gray,
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(peers, key = { it.deviceId }) { peer ->
                    PeerCard(
                        peer = peer,
                        now = now,
                        onPair = { sync.startPairing(peer.deviceId) },
                        onUnpair = { confirmUnpair = peer },
                        onCmd = { action, pos -> sync.sendCommand(peer.deviceId, action, pos) },
                        onContinueHere = { sync.continueHere(peer.deviceId) },
                        onSendThere = { sync.sendThere(peer.deviceId) },
                        onFollow = { sync.setFollow(peer.deviceId, true) },
                        onLead = { sync.setLead(peer.deviceId, true) },
                        onStopSync = {
                            if (peer.iFollow) sync.setFollow(peer.deviceId, false)
                            if (peer.followsMe) sync.setLead(peer.deviceId, false)
                        }
                    )
                }
            }
        }
    }

    if (showManual) {
        ManualConnectDialog(
            onConnect = { input ->
                showManual = false
                sync.connectManual(input)
            },
            onDismiss = { showManual = false }
        )
    }

    confirmUnpair?.let { peer ->
        AlertDialog(
            onDismissRequest = { confirmUnpair = null },
            containerColor = Layer,
            title = { Text("Забыть устройство?", color = White, fontWeight = FontWeight.Bold) },
            text = { Text("«${peer.name}» больше не сможет управлять воспроизведением, пока вы не сопряжёте его заново.", color = Gray) },
            confirmButton = {
                TextButton(onClick = { sync.unpair(peer.deviceId); confirmUnpair = null }) { Text("Забыть", color = Pink) }
            },
            dismissButton = { TextButton(onClick = { confirmUnpair = null }) { Text("Отмена", color = Gray) } }
        )
    }
}

/**
 * "Задержка звука": user trim added to the automatic output-latency estimate
 * and sent to peers as `outLatencyMs`, so "Слушать вместе" lines up the
 * SOUND, not just player positions. Committed on release, not per drag step,
 * so peers get one state push instead of dozens.
 */
@Composable
private fun OutputLatencyRow(trimMs: Int, autoMs: Int, onTrim: (Int) -> Unit) {
    var drag by remember { mutableStateOf<Float?>(null) }
    val shown = drag?.roundToInt() ?: trimMs
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Задержка звука", color = White, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(
                text = buildString {
                    append(if (shown > 0) "+$shown мс" else "$shown мс")
                    if (autoMs > 0) append(" · Bluetooth +$autoMs")
                },
                color = Gray,
                style = MaterialTheme.typography.bodySmall
            )
        }
        Slider(
            value = drag ?: trimMs.toFloat(),
            onValueChange = { drag = it },
            onValueChangeFinished = {
                drag?.let { onTrim(it.roundToInt()) }
                drag = null
            },
            valueRange = PairedDeviceStore.LATENCY_TRIM_MIN_MS.toFloat()..PairedDeviceStore.LATENCY_TRIM_MAX_MS.toFloat(),
            // 10 ms steps; ticks hidden, 80 of them would just be noise.
            steps = (PairedDeviceStore.LATENCY_TRIM_MAX_MS - PairedDeviceStore.LATENCY_TRIM_MIN_MS) / 10 - 1,
            colors = SliderDefaults.colors(
                thumbColor = Blush,
                activeTrackColor = Pink,
                inactiveTrackColor = Border,
                activeTickColor = Color.Transparent,
                inactiveTickColor = Color.Transparent
            )
        )
        Text(
            "Если звук на этом устройстве отстаёт — увеличьте",
            color = Gray,
            style = MaterialTheme.typography.bodySmall
        )
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun PeerCard(
    peer: SyncPeer,
    now: Long,
    onPair: () -> Unit,
    onUnpair: () -> Unit,
    onCmd: (String, Long?) -> Unit,
    onContinueHere: () -> Unit,
    onSendThere: () -> Unit,
    onFollow: () -> Unit,
    onLead: () -> Unit,
    onStopSync: () -> Unit
) {
    val ready = peer.link == LinkState.READY
    val syncing = peer.iFollow || peer.followsMe
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Surface)
            .border(1.dp, if (syncing) Pink else Border, RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = if (peer.platform == "android") Icons.Default.PhoneAndroid else Icons.Default.Computer,
                contentDescription = null,
                tint = if (ready) Blush else Gray,
                modifier = Modifier.size(28.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(peer.name, color = White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(statusText(peer), color = if (ready) GreenLive else Gray, style = MaterialTheme.typography.bodySmall)
            }
            if (peer.paired) {
                TextButton(onClick = onUnpair) { Text("Забыть", color = Gray, fontSize = 12.sp) }
            } else if (peer.link != LinkState.OFFLINE) {
                Button(
                    onClick = onPair,
                    colors = ButtonDefaults.buttonColors(containerColor = Pink, contentColor = White),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) { Text("Сопрячь") }
            }
        }

        if (ready) {
            Spacer(Modifier.height(10.dp))
            NowPlayingBlock(peer, now, onCmd)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = onContinueHere,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text("Продолжить здесь", color = Blush, fontSize = 13.sp, maxLines = 1) }
                OutlinedButton(
                    onClick = onSendThere,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Text(
                        if (peer.platform == "android") "Отправить туда" else "Отправить на ПК",
                        color = Blush, fontSize = 13.sp, maxLines = 1
                    )
                }
            }
            // "Слушать вместе": the user picks the direction. Следовать = we
            // mirror that device; Вести = that device mirrors us (any number
            // of devices may follow one leader).
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Слушать вместе", color = White, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        when {
                            peer.iFollow -> "Вы следуете"
                            peer.followsMe -> "Вы ведёте"
                            else -> "Кто ведёт?"
                        },
                        color = if (syncing) Pink else Gray,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (syncing) {
                    TextButton(onClick = onStopSync) { Text("Стоп", color = Pink, fontSize = 13.sp) }
                } else {
                    OutlinedButton(
                        onClick = onFollow,
                        contentPadding = PaddingValues(horizontal = 12.dp)
                    ) { Text("Следовать", color = Blush, fontSize = 13.sp, maxLines = 1) }
                    Spacer(Modifier.width(6.dp))
                    OutlinedButton(
                        onClick = onLead,
                        contentPadding = PaddingValues(horizontal = 12.dp)
                    ) { Text("Вести", color = Blush, fontSize = 13.sp, maxLines = 1) }
                }
            }
        }
    }
}

@Composable
private fun NowPlayingBlock(peer: SyncPeer, now: Long, onCmd: (String, Long?) -> Unit) {
    val np = peer.nowPlaying
    val track = np?.track
    Row(verticalAlignment = Alignment.CenterVertically) {
        TrackCover(
            coverUrl = track?.coverUrl,
            coverId = track?.id?.takeIf { it.isNotBlank() },
            modifier = Modifier.size(52.dp)
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                track?.title ?: "Ничего не играет",
                color = White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                when {
                    np?.localTrack == true -> "${track?.artist.orEmpty()} · локальный трек"
                    else -> track?.artist.orEmpty()
                },
                color = Gray,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall
            )
            if (np != null && track != null) {
                val dur = track.durationMs ?: 0L
                val pos = np.positionAt(now)
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(
                    progress = { if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f },
                    color = Blush,
                    trackColor = Border,
                    modifier = Modifier.fillMaxWidth().height(3.dp)
                )
                Text(
                    "${formatTime(pos)} / ${formatTime(dur)}",
                    color = Gray,
                    fontSize = 11.sp
                )
            }
        }
    }
    Row(
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        IconButton(onClick = { onCmd(CmdMsg.PREV, null) }) {
            Icon(Icons.Default.SkipPrevious, contentDescription = "Предыдущий", tint = White)
        }
        IconButton(onClick = { onCmd(CmdMsg.TOGGLE, null) }) {
            Icon(
                if (np?.playing == true) Icons.Default.Pause else Icons.Default.PlayArrow,
                contentDescription = if (np?.playing == true) "Пауза" else "Играть",
                tint = Blush,
                modifier = Modifier.size(34.dp)
            )
        }
        IconButton(onClick = { onCmd(CmdMsg.NEXT, null) }) {
            Icon(Icons.Default.SkipNext, contentDescription = "Следующий", tint = White)
        }
    }
}

private fun statusText(peer: SyncPeer): String = when (peer.link) {
    LinkState.READY -> buildString {
        append("Подключено")
        peer.rttMs?.let { append(" · ${it} мс") }
    }
    LinkState.CONNECTED -> if (peer.paired) "Подключение…" else "Не сопряжено"
    LinkState.CONNECTING -> "Подключение…"
    LinkState.DISCOVERED -> if (peer.paired) "В сети" else "В сети · не сопряжено"
    LinkState.OFFLINE -> "Не в сети"
}

@Composable
private fun ManualConnectDialog(onConnect: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Layer,
        title = { Text("Подключиться по IP", color = White, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text("Адрес ПК в локальной сети, например 192.168.1.10 (порт 47802 по умолчанию).", color = Gray, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.trim() },
                    singleLine = true,
                    placeholder = { Text("192.168.1.10:47802", color = Gray) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = White, unfocusedTextColor = White,
                        focusedBorderColor = Blush, unfocusedBorderColor = Border, cursorColor = Blush
                    )
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConnect(text) }, enabled = text.isNotBlank()) { Text("Подключиться", color = Blush) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена", color = Gray) } }
    )
}

/** Hosted by MainScreen so a pairing started from the other device shows on any screen. */
@Composable
fun PairingDialogs(
    state: PairingUi,
    onSubmitPin: (String) -> Unit,
    onCancel: () -> Unit,
    onDismissResult: () -> Unit
) {
    when (state) {
        PairingUi.Idle -> Unit
        is PairingUi.Working -> AlertDialog(
            onDismissRequest = {},
            containerColor = Layer,
            title = { Text("Сопряжение", color = White, fontWeight = FontWeight.Bold) },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(color = Pink, strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(12.dp))
                    Text(state.text, color = Gray)
                }
            },
            confirmButton = { TextButton(onClick = onCancel) { Text("Отмена", color = Gray) } }
        )
        is PairingUi.ShowPin -> AlertDialog(
            onDismissRequest = {},
            containerColor = Layer,
            title = { Text("Сопряжение", color = White, fontWeight = FontWeight.Bold) },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    Text("Введите этот код на устройстве «${state.peerName}»", color = Gray, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(16.dp))
                    Text(
                        SyncCrypto.formatPairCode(state.code),
                        color = Blush,
                        fontSize = 40.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 4.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("Код действует 5 минут", color = Gray, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = onCancel) { Text("Отмена", color = Gray) } }
        )
        is PairingUi.EnterPin -> {
            var pin by remember(state) { mutableStateOf("") }
            // 8-char code, typed as XXXX-XXXX (dash/space optional, any case):
            // letters of the alphabet + '-' + ' ', auto-uppercased, max 9 chars.
            val codeValid = SyncCrypto.normalizePairCode(pin) != null
            AlertDialog(
                onDismissRequest = {},
                containerColor = Layer,
                title = { Text("Сопряжение", color = White, fontWeight = FontWeight.Bold) },
                text = {
                    Column {
                        Text("Введите 8-значный код (XXXX-XXXX), показанный на «${state.peerName}»", color = Gray)
                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(
                            value = pin,
                            onValueChange = { v ->
                                pin = v.filter { it.isLetterOrDigit() || it == '-' || it == ' ' }
                                    .take(9).uppercase(java.util.Locale.ROOT)
                            },
                            singleLine = true,
                            placeholder = { Text("XXXX-XXXX", color = Gray) },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Ascii,
                                capitalization = KeyboardCapitalization.Characters
                            ),
                            textStyle = MaterialTheme.typography.headlineSmall.copy(letterSpacing = 4.sp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = White, unfocusedTextColor = White,
                                focusedBorderColor = Blush, unfocusedBorderColor = Border, cursorColor = Blush
                            )
                        )
                        state.error?.let {
                            Spacer(Modifier.height(6.dp))
                            Text(it, color = Pink, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { onSubmitPin(pin) }, enabled = codeValid) { Text("Сопрячь", color = Blush) }
                },
                dismissButton = { TextButton(onClick = onCancel) { Text("Отмена", color = Gray) } }
            )
        }
        is PairingUi.Done -> AlertDialog(
            onDismissRequest = onDismissResult,
            containerColor = Layer,
            title = { Text("Готово", color = White, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text("«${state.peerName}» сопряжено.", color = Gray)
                    if (state.fingerprint.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        // K-27: short-auth-string — the same six digits must be
                        // on both devices; a mismatch means a spoofed beacon.
                        Text(
                            state.fingerprint.chunked(3).joinToString(" "),
                            color = Pink,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Сверьте эти цифры с кодом на другом устройстве — они должны совпадать.",
                            color = Gray,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDismissResult) { Text("OK", color = Blush) } }
        )
        is PairingUi.Failed -> AlertDialog(
            onDismissRequest = onDismissResult,
            containerColor = Layer,
            title = { Text("Не удалось сопрячь", color = White, fontWeight = FontWeight.Bold) },
            text = { Text(state.message, color = Gray) },
            confirmButton = { TextButton(onClick = onDismissResult) { Text("OK", color = Blush) } }
        )
    }
}
