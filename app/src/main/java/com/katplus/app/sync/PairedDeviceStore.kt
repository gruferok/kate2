package com.katplus.app.sync

import android.content.Context
import android.os.Build
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

data class PairedDevice(val deviceId: String, val name: String, val platform: String?, val keyHex: String)

/**
 * Own sync identity + paired peers in private SharedPreferences. The key is
 * stored as plain hex: it only authenticates LAN playback commands (no VK
 * credentials ride on it), so Keystore wrapping was left as a follow-up.
 */
@Singleton
class PairedDeviceStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("lan_sync", Context.MODE_PRIVATE)
    private val listType = object : TypeToken<List<PairedDevice>>() {}.type

    /** Random per-install id — deliberately not ANDROID_ID, which would leak a stable hardware-ish id onto the LAN. */
    val deviceId: String = prefs.getString(KEY_DEVICE_ID, null) ?: SyncCrypto.randomHex(16).also {
        prefs.edit().putString(KEY_DEVICE_ID, it).apply()
    }

    val deviceName: String = run {
        val m = Build.MODEL ?: "Android"
        val manu = Build.MANUFACTURER ?: ""
        (if (m.startsWith(manu, ignoreCase = true)) m else "$manu $m").trim().take(64)
    }

    private val _paired = MutableStateFlow(load())
    val paired: StateFlow<List<PairedDevice>> = _paired.asStateFlow()

    private fun load(): List<PairedDevice> = try {
        prefs.getString(KEY_PAIRED, null)?.let { SyncProtocol.gson.fromJson<List<PairedDevice>>(it, listType) }
            ?.filter { it.deviceId.isNotBlank() && it.keyHex.length == 64 } ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }

    fun keyFor(deviceId: String): ByteArray? =
        _paired.value.firstOrNull { it.deviceId == deviceId }?.keyHex?.hexToBytes()

    fun isPaired(deviceId: String): Boolean = _paired.value.any { it.deviceId == deviceId }

    @Synchronized
    fun save(device: PairedDevice) {
        val next = _paired.value.filterNot { it.deviceId == device.deviceId } + device
        persist(next)
    }

    @Synchronized
    fun remove(deviceId: String) {
        persist(_paired.value.filterNot { it.deviceId == deviceId })
    }

    @Synchronized
    fun rename(deviceId: String, name: String) {
        val cur = _paired.value
        if (cur.none { it.deviceId == deviceId && it.name != name }) return
        persist(cur.map { if (it.deviceId == deviceId) it.copy(name = name) else it })
    }

    private fun persist(list: List<PairedDevice>) {
        _paired.value = list
        prefs.edit().putString(KEY_PAIRED, SyncProtocol.gson.toJson(list)).apply()
    }

    /**
     * User trim ("Задержка звука") added to the automatic output-latency
     * estimate. Per device, not per peer: it describes THIS device's speakers.
     */
    private val _latencyTrimMs = MutableStateFlow(
        prefs.getInt(KEY_LATENCY_TRIM, 0).coerceIn(LATENCY_TRIM_MIN_MS, LATENCY_TRIM_MAX_MS)
    )
    val latencyTrimMs: StateFlow<Int> = _latencyTrimMs.asStateFlow()

    fun setLatencyTrim(ms: Int) {
        val v = ms.coerceIn(LATENCY_TRIM_MIN_MS, LATENCY_TRIM_MAX_MS)
        if (_latencyTrimMs.value == v) return
        _latencyTrimMs.value = v
        prefs.edit().putInt(KEY_LATENCY_TRIM, v).apply()
    }

    companion object {
        const val LATENCY_TRIM_MIN_MS = -300
        const val LATENCY_TRIM_MAX_MS = 500
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_PAIRED = "paired_devices"
        private const val KEY_LATENCY_TRIM = "out_latency_trim_ms"
    }
}
