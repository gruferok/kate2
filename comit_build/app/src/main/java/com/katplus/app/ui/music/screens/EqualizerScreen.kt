package com.katplus.app.ui.music.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.katplus.app.data.eq.EqBand
import com.katplus.app.data.local.entity.EqProfileEntity
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.theme.Blush
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.Layer
import com.katplus.app.ui.theme.Pink
import com.katplus.app.ui.theme.Surface
import com.katplus.app.ui.theme.Void
import com.katplus.app.ui.theme.White
import kotlinx.coroutines.launch

/**
 * Parametric EQ editor. Two distinct modes determined by [trackId]:
 *  - null  → editing the active global profile (or a chosen one).
 *  - != null → editing a per-track override; seeded from active profile if
 *    none exists yet, full-reset button restores all-zero (= flat).
 */
@Composable
fun EqualizerScreen(
    viewModel: MusicViewModel,
    trackId: String?,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val masterEnabled by viewModel.eqRepository.masterEnabled.collectAsStateWithLifecycle()
    // Remembered: each observe*() call builds a fresh Room flow, and a new
    // instance on every recomposition (every band-drag step) restarted the
    // collection and re-ran the query.
    val profilesFlow = remember(viewModel) { viewModel.eqRepository.observeProfiles() }
    val activeProfileFlow = remember(viewModel) { viewModel.eqRepository.observeActiveProfile() }
    val profiles by profilesFlow.collectAsStateWithLifecycle(emptyList())
    val activeProfile by activeProfileFlow.collectAsStateWithLifecycle(null)

    var bands by remember { mutableStateOf<List<EqBand>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var dirty by remember { mutableStateOf(false) }
    var showProfilePicker by remember { mutableStateOf(false) }
    var showCreate by remember { mutableStateOf(false) }
    var editFreqIndex by remember { mutableStateOf<Int?>(null) }

    // Seed bands from the override (per-track) or the active profile (global).
    // The old `if (loaded && !dirty) return` guard was inverted: the first run
    // saw activeProfile == null (Room flow not emitted yet) and showed
    // DEFAULT_BANDS, then the real emission and every later profile switch
    // were skipped — so the editor kept stale bands under the new profile's
    // name and the check button wrote them into that profile.
    LaunchedEffect(trackId, activeProfile?.id) {
        if (trackId != null) {
            // Per-track override: seed once. A global profile switch must not
            // reset an override the user is editing.
            if (loaded) return@LaunchedEffect
            bands = viewModel.eqRepository.seedOverrideFor(trackId)
        } else {
            // Global: always mirror the active profile. Read it from the DB
            // rather than the flow value, which is still null on the first run.
            val active = viewModel.eqRepository.getActiveProfile()
            bands = active?.bandsJson?.let {
                runCatching { com.google.gson.Gson().fromJson(it, Array<EqBand>::class.java).toList() }
                    .getOrNull()
            } ?: EqBand.DEFAULT_BANDS
            dirty = false
        }
        loaded = true
    }

    // Live preview: any change to bands flows to the engine immediately.
    LaunchedEffect(bands) {
        if (loaded) viewModel.eqRepository.previewLive(bands)
    }

    Column(modifier = Modifier.fillMaxSize().background(Void)) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, top = 12.dp, end = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = White)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (trackId == null) "Эквалайзер" else "EQ для трека",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = White
                )
                Text(
                    text = if (trackId == null) (activeProfile?.name ?: "Профиль не выбран")
                    else "персональная настройка",
                    style = MaterialTheme.typography.bodySmall,
                    color = Gray
                )
            }
            // Save (per-track only — global edits autosave on change for live feel)
            IconButton(onClick = {
                scope.launch {
                    if (trackId != null) {
                        viewModel.eqRepository.saveOverride(trackId, bands)
                    } else if (activeProfile != null) {
                        viewModel.eqRepository.updateProfileBands(activeProfile!!.id, bands)
                    }
                    dirty = false
                }
            }) {
                Icon(Icons.Default.Check, "Save", tint = if (dirty) Blush else Gray)
            }
        }

        // Master toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Layer)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Эквалайзер включён", color = White, style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = if (masterEnabled) "Применяется ко всем трекам" else "Полностью отключён — звук без обработки",
                    color = Gray,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(
                checked = masterEnabled,
                onCheckedChange = { viewModel.eqRepository.setMasterEnabled(it) },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Blush,
                    checkedTrackColor = Pink.copy(alpha = 0.5f)
                )
            )
        }

        // Profile selector (only for global editing)
        if (trackId == null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = { showProfilePicker = true },
                    border = androidx.compose.foundation.BorderStroke(1.dp, Pink.copy(alpha = 0.4f)),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(activeProfile?.name ?: "Выбрать профиль", color = White)
                }
                Spacer(Modifier.width(8.dp))
                IconButton(onClick = { showCreate = true }) {
                    Icon(Icons.Default.Add, "New profile", tint = Blush)
                }
            }
        }

        // The actual EQ
        Column(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp)) {
            // Curve preview
            EqCurvePreview(
                bands = bands,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(120.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Layer)
                    .padding(8.dp)
            )
            Spacer(Modifier.height(12.dp))
            // Sliders (one column per band, scrollable horizontally)
            LazyRow(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(bands.size) { idx ->
                    BandSlider(
                        band = bands[idx],
                        onGainChanged = { newGain ->
                            bands = bands.toMutableList().also { it[idx] = it[idx].copy(gainDb = newGain) }
                            dirty = true
                        },
                        onFreqClick = { editFreqIndex = idx },
                        onRemove = if (bands.size > 1) {
                            { bands = bands.toMutableList().also { it.removeAt(idx) }; dirty = true }
                        } else null
                    )
                }
                item {
                    AddBandButton(onClick = {
                        // Insert at the end with a frequency between the last band and 20 kHz
                        val last = bands.lastOrNull()
                        val newFreq = if (last == null) 1000f
                        else (last.freqHz + 20_000f) / 2f
                        bands = bands + EqBand(newFreq.coerceAtMost(20_000f), 0f)
                        dirty = true
                    })
                }
            }
        }

        // Action row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    bands = bands.map { it.copy(gainDb = 0f) }
                    dirty = true
                },
                modifier = Modifier.weight(1f),
                border = androidx.compose.foundation.BorderStroke(1.dp, Gray)
            ) {
                Icon(Icons.Default.RestartAlt, null, tint = Gray, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Сбросить (flat)", color = Gray, style = MaterialTheme.typography.bodySmall)
            }
            if (trackId != null) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            viewModel.eqRepository.clearOverride(trackId)
                            onBack()
                        }
                    },
                    modifier = Modifier.weight(1f),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFFF6B6B).copy(alpha = 0.4f))
                ) {
                    Icon(Icons.Default.Delete, null, tint = Color(0xFFFF6B6B), modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Удалить override", color = Color(0xFFFF6B6B), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    if (showProfilePicker) {
        ProfilePickerDialog(
            profiles = profiles,
            activeId = activeProfile?.id,
            onPick = { id ->
                scope.launch {
                    viewModel.eqRepository.setActiveProfile(id)
                    showProfilePicker = false
                }
            },
            onDelete = { id ->
                scope.launch { viewModel.eqRepository.deleteProfile(id) }
            },
            onDismiss = { showProfilePicker = false }
        )
    }
    if (showCreate) {
        CreateProfileDialog(
            onCreate = { name ->
                scope.launch {
                    val seed = bands.ifEmpty { EqBand.DEFAULT_BANDS }
                    val created = viewModel.eqRepository.createProfile(name, seed)
                    viewModel.eqRepository.setActiveProfile(created.id)
                    showCreate = false
                }
            },
            onDismiss = { showCreate = false }
        )
    }
    editFreqIndex?.let { idx ->
        FrequencyEditDialog(
            current = bands[idx].freqHz,
            onConfirm = { newFreq ->
                bands = bands.toMutableList().also { it[idx] = it[idx].copy(freqHz = newFreq) }
                    .sortedBy { it.freqHz }
                dirty = true
                editFreqIndex = null
            },
            onDismiss = { editFreqIndex = null }
        )
    }
}

@Composable
private fun BandSlider(
    band: EqBand,
    onGainChanged: (Float) -> Unit,
    onFreqClick: () -> Unit,
    onRemove: (() -> Unit)?
) {
    val totalRange = (EqBand.MAX_GAIN_DB - EqBand.MIN_GAIN_DB)
    // The drag detector below is keyed on Unit so it survives gain updates
    // (keying it on band.gainDb restarted — and so cancelled — the gesture on
    // every step, stopping the drag after one move). It reads the latest
    // callback through this updated-state holder instead.
    val currentOnGainChanged by rememberUpdatedState(onGainChanged)
    Column(
        modifier = Modifier
            .width(56.dp)
            .fillMaxHeight()
            .clip(RoundedCornerShape(10.dp))
            .background(Surface)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "%+.1f".format(band.gainDb),
            color = if (band.gainDb > 0) Pink else if (band.gainDb < 0) Blush else Gray,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace
        )
        Spacer(Modifier.height(6.dp))
        // Vertical drag track. Fill grows from the centre line in the
        // direction of the gain — positive rises up in Pink, negative
        // sinks down in Blush. No separate thumb because the fill edge
        // already shows where the value sits.
        Box(
            modifier = Modifier
                .weight(1f)
                .width(28.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Layer)
                .pointerInput(Unit) {
                    detectVerticalDragGestures { change, _ ->
                        val rel = (size.height - change.position.y) / size.height
                        val newGain = (rel * totalRange) + EqBand.MIN_GAIN_DB
                        currentOnGainChanged(newGain.coerceIn(EqBand.MIN_GAIN_DB, EqBand.MAX_GAIN_DB))
                    }
                }
        ) {
            val absFrac = (kotlin.math.abs(band.gainDb) / EqBand.MAX_GAIN_DB).coerceIn(0f, 1f)
            // Fill grows FROM the centre line TO the touch point. Use a
            // half-height wrapper anchored to the correct side, then anchor
            // the actual fill bar to the centre line and let it extend
            // outward by absFrac of the wrapper.
            if (band.gainDb > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.5f)
                        .align(Alignment.TopCenter),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(absFrac)
                            .background(Pink.copy(alpha = 0.7f))
                    )
                }
            } else if (band.gainDb < 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.5f)
                        .align(Alignment.BottomCenter),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(absFrac)
                            .background(Blush.copy(alpha = 0.5f))
                    )
                }
            }
            // Centre tick (0 dB)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .align(Alignment.Center)
                    .background(Gray.copy(alpha = 0.4f))
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = formatFreq(band.freqHz),
            color = White,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.clickable { onFreqClick() }
        )
        if (onRemove != null) {
            Text(
                text = "×",
                color = Gray,
                fontSize = 16.sp,
                modifier = Modifier.clickable { onRemove() }
            )
        }
    }
}

@Composable
private fun AddBandButton(onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .width(56.dp)
            .fillMaxHeight()
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, Pink.copy(alpha = 0.3f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Default.Add, "Add band", tint = Pink, modifier = Modifier.size(24.dp))
            Text("полоса", color = Pink, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun EqCurvePreview(bands: List<EqBand>, modifier: Modifier) {
    androidx.compose.foundation.Canvas(modifier = modifier) {
        if (bands.isEmpty()) return@Canvas
        val centerY = size.height / 2f
        val totalRange = (EqBand.MAX_GAIN_DB - EqBand.MIN_GAIN_DB)
        // Centre line
        drawLine(
            color = Gray.copy(alpha = 0.3f),
            start = Offset(0f, centerY),
            end = Offset(size.width, centerY),
            strokeWidth = 1f
        )
        // Smooth-ish curve through band points: project freq to log scale
        val sorted = bands.sortedBy { it.freqHz }
        val minF = 20f
        val maxF = 20_000f
        fun xOf(freq: Float): Float {
            val l = kotlin.math.log10(freq / minF) / kotlin.math.log10(maxF / minF)
            return l * size.width
        }
        fun yOf(gain: Float): Float =
            centerY - ((gain / (totalRange / 2f)) * centerY)

        val path = androidx.compose.ui.graphics.Path()
        sorted.forEachIndexed { i, b ->
            val x = xOf(b.freqHz)
            val y = yOf(b.gainDb)
            if (i == 0) path.moveTo(0f, y) // pad left edge
            path.lineTo(x, y)
            if (i == sorted.lastIndex) path.lineTo(size.width, y)
        }
        drawPath(
            path = path,
            color = Pink,
            style = Stroke(width = 2.5f)
        )
        // Dots
        for (b in sorted) {
            drawCircle(
                color = Blush,
                radius = 4f,
                center = Offset(xOf(b.freqHz), yOf(b.gainDb))
            )
        }
    }
}

@Composable
private fun ProfilePickerDialog(
    profiles: List<EqProfileEntity>,
    activeId: String?,
    onPick: (String) -> Unit,
    onDelete: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Layer,
        title = { Text("Профили", color = White, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                profiles.forEach { p ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(p.id) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (p.id == activeId) Pink else Gray.copy(alpha = 0.4f))
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(p.name, color = White, modifier = Modifier.weight(1f))
                        if (profiles.size > 1) {
                            IconButton(onClick = { onDelete(p.id) }, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.Delete, null, tint = Gray, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть", color = Blush) } }
    )
}

@Composable
private fun CreateProfileDialog(onCreate: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Layer,
        title = { Text("Новый профиль", color = White, fontWeight = FontWeight.Bold) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Название") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.isNotBlank()) onCreate(name) },
                enabled = name.isNotBlank()
            ) { Text("Создать", color = Blush) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена", color = Gray) } }
    )
}

@Composable
private fun FrequencyEditDialog(
    current: Float,
    onConfirm: (Float) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember { mutableStateOf(current.toInt().toString()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Layer,
        title = { Text("Частота полосы", color = White, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text("От 20 до 20000 Hz", color = Gray, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter { c -> c.isDigit() } },
                    label = { Text("Hz") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val v = text.toFloatOrNull()?.coerceIn(20f, 20_000f)
                if (v != null) onConfirm(v)
            }) { Text("OK", color = Blush) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена", color = Gray) } }
    )
}

private fun formatFreq(hz: Float): String =
    if (hz >= 1000f) {
        val k = hz / 1000f
        if (k == k.toInt().toFloat()) "${k.toInt()}k" else "%.1fk".format(k)
    } else hz.toInt().toString()
