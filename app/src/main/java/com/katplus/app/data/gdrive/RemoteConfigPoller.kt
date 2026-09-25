package com.katplus.app.data.gdrive

import com.katplus.app.data.cache.NetworkAvailability
import com.katplus.app.data.log.AppLogger
import com.katplus.app.data.session.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

sealed class LockState {
    object Unlocked : LockState()
    data class Locked(val message: String?) : LockState()
    object ConnectionError : LockState()
}

/**
 * Polls EMO/<deviceId>/config.json on Drive every 60 seconds while the app is foregrounded.
 *
 * State machine per loop iteration:
 *   - offline → LockState stays Unlocked, sleep 60s
 *   - online, fetch fails → LockState unchanged, sleep 60s
 *   - online, fetch succeeds → apply lockApp field; push info.json best-effort
 *
 * ExoPlayer is paused via [onPausePlayback] whenever transitioning into Locked.
 * The overlay disappears the moment connectivity is lost (Unlocked while offline).
 */
@Singleton
class RemoteConfigPoller @Inject constructor(
    private val gDriveAuth: GDriveAuth,
    private val gDriveClient: GDriveClient,
    private val deviceIdProvider: DeviceIdProvider,
    private val networkAvailability: NetworkAvailability,
    private val okHttpClient: OkHttpClient,
    private val notificationDispatcher: RemoteNotificationDispatcher,
    private val appSettings: AppSettings,
    private val logger: AppLogger
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null

    private val _lockState = MutableStateFlow<LockState>(LockState.Unlocked)
    val lockState: StateFlow<LockState> = _lockState.asStateFlow()

    /** Set from MusicViewModel once MediaController is available. */
    var onPausePlayback: (() -> Unit)? = null

    /** Called from App.kt via ProcessLifecycleObserver when app comes to foreground. */
    fun start() {
        if (!gDriveAuth.isConfigured) return
        if (pollJob?.isActive == true) return
        pollJob = scope.launch { pollLoop() }
    }

    /** Called from App.kt via ProcessLifecycleObserver when app goes to background. */
    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    /** Forces an immediate poll cycle (called from the LockOverlay "check now" button). */
    fun pollNow() {
        if (!gDriveAuth.isConfigured) return
        scope.launch { runOnePollCycle() }
    }

    private suspend fun pollLoop() {
        while (true) {
            try {
                runOnePollCycle()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                // Anything that escapes runOnePollCycle (OOM, StackOverflow
                // from a huge config, linkage error in a Drive lib update)
                // would otherwise kill the coroutine and freeze _lockState
                // in its last value — including a permanent Locked state.
                logger.w(TAG, "pollLoop tick threw ${t.javaClass.simpleName}: ${t.message}")
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    private suspend fun runOnePollCycle() {
        if (!networkAvailability.isOnline()) {
            _lockState.value = LockState.Unlocked
            return
        }

        try {
            val config = fetchConfig() ?: return

            val shouldLock = config.optBoolean("lockApp", false)
            val message = config.optString("lockMessage").takeIf { it.isNotBlank() }

            val wasLocked = _lockState.value is LockState.Locked
            val newState = if (shouldLock) LockState.Locked(message) else LockState.Unlocked
            _lockState.value = newState

            if (!wasLocked && newState is LockState.Locked) {
                withContext(Dispatchers.Main) {
                    onPausePlayback?.invoke()
                }
            }

            // Surface a remote `notification` string as a system notification.
            // Dedupe against the last shown so the same text doesn't re-emit
            // every 60s; user must edit the field to fire again.
            val notification = config.optString("notification").takeIf { it.isNotBlank() }
            if (notification != null && notification != appSettings.lastShownNotification()) {
                withContext(Dispatchers.Main) {
                    notificationDispatcher.show(notification)
                }
                appSettings.setLastShownNotification(notification)
            } else if (notification == null && appSettings.lastShownNotification().isNotEmpty()) {
                // Field was cleared on Drive — reset dedup so re-typing the same
                // text later will re-fire.
                appSettings.setLastShownNotification("")
            }

            pushInfo()
        } catch (e: Exception) {
            logger.w(TAG, "Poll cycle error: ${e.message}")
        }
    }

    private suspend fun fetchConfig(): JSONObject? {
        return gDriveAuth.withAccessToken { token ->
            val deviceId = deviceIdProvider.deviceId
            val deviceFolderId = gDriveClient.ensureDeviceFolderTree(token, deviceId)
                ?: return@withAccessToken null

            val existingConfigId = gDriveClient.findFile(token, "config.json", deviceFolderId)
            if (existingConfigId == null) {
                // A missing config.json is also what a trashed/deleted device
                // folder looks like — drop the memoized folder id so the next
                // cycle re-walks the tree instead of polling a dead folder.
                gDriveClient.invalidateDeviceFolder()
                // First time this device polls: seed a default config.json so
                // the user has a file to edit on Drive without writing from
                // scratch. Idempotent per-install via the prefs flag.
                if (!appSettings.isDefaultConfigSeeded()) {
                    val seeded = gDriveClient.uploadTextFile(
                        token, "config.json", DEFAULT_CONFIG_JSON, deviceFolderId
                    )
                    if (seeded.isSuccess) {
                        appSettings.markDefaultConfigSeeded()
                        logger.i(TAG, "Seeded default config.json for device $deviceId")
                    }
                }
                return@withAccessToken null
            }

            val content = gDriveClient.downloadTextFile(token, existingConfigId)
                ?: run {
                    gDriveClient.invalidateDeviceFolder()
                    return@withAccessToken null
                }

            // Strip UTF-8 BOM (Windows Notepad / many text editors prepend
            // it when saving as UTF-8 — org.json.JSONObject blows up on it).
            val sanitized = content.trimStart('﻿').trim()
            runCatching { JSONObject(sanitized) }
                .onFailure { logger.w(TAG, "config.json parse failed: ${it.message}") }
                .getOrNull()
        }
    }

    private suspend fun pushInfo() {
        try {
            gDriveAuth.withAccessToken { token ->
                val deviceId = deviceIdProvider.deviceId
                val deviceFolderId = gDriveClient.ensureDeviceFolderTree(token, deviceId)
                    ?: return@withAccessToken

                val infoJson = buildInfoJson(deviceId)
                val existingId = gDriveClient.findFile(token, "info.json", deviceFolderId)

                if (existingId != null) {
                    patchFile(token, existingId, infoJson)
                } else {
                    val uploaded = gDriveClient.uploadTextFile(token, "info.json", infoJson, deviceFolderId)
                    // Stale memoized folder is one cause; re-walk next time.
                    if (uploaded.isFailure) gDriveClient.invalidateDeviceFolder()
                }
            }
        } catch (_: Exception) {
            // best-effort — info push failures are not actionable
        }
    }

    private fun buildInfoJson(deviceId: String): String {
        val uptimeSec = android.os.SystemClock.elapsedRealtime() / 1000L
        return JSONObject().apply {
            put("device_id", deviceId)
            put("last_poll_iso", gDriveClient.nowIso())
            put("app_uptime_sec", uptimeSec)
        }.toString()
    }

    private suspend fun patchFile(accessToken: String, fileId: String, content: String) {
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("https://www.googleapis.com/upload/drive/v3/files/$fileId?uploadType=media")
                .addHeader("Authorization", "Bearer $accessToken")
                .patch(content.toByteArray(Charsets.UTF_8)
                    .toRequestBody("text/plain; charset=utf-8".toMediaType()))
                .build()
            try {
                okHttpClient.newCall(request).execute().use { /* best effort */ }
            } catch (_: Exception) { /* best effort */ }
        }
    }

    companion object {
        private const val TAG = "RemoteConfigPoller"
        private const val POLL_INTERVAL_MS = 60_000L
        private const val DEFAULT_CONFIG_JSON =
            "{\n  \"lockApp\": false,\n  \"lockMessage\": \"\",\n  \"notification\": \"\"\n}\n"
    }
}
