package com.katplus.app.data.session

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-level user preferences that aren't tied to a specific session/track.
 * Backed by a small SharedPreferences file, exposed as Flows so UI toggles
 * propagate immediately to the rest of the app.
 */
@Singleton
class AppSettings @Inject constructor(
    @ApplicationContext context: Context
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)

    /**
     * When true, [VkTokenRefresher] is allowed to read the official VK app's
     * shared_prefs via `su -mm` to recover an expired token. When false, only
     * the in-app `auth.refreshToken` path is tried; if that also fails, the
     * user has to re-authenticate manually. Off by user request stops the
     * Magisk SU prompt from appearing.
     */
    private val _useRootFallback = MutableStateFlow(prefs.getBoolean(KEY_ROOT, true))
    val useRootFallback: StateFlow<Boolean> = _useRootFallback.asStateFlow()

    fun setUseRootFallback(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ROOT, enabled).apply()
        _useRootFallback.value = enabled
    }

    // ── Auto-ship toggle ──────────────────────────────────────────────────────

    private val _gdriveAutoShipEnabled = MutableStateFlow(prefs.getBoolean(KEY_GDRIVE_AUTO_SHIP, false))
    val gdriveAutoShipEnabled: StateFlow<Boolean> = _gdriveAutoShipEnabled.asStateFlow()

    fun setGdriveAutoShipEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GDRIVE_AUTO_SHIP, enabled).apply()
        _gdriveAutoShipEnabled.value = enabled
    }

    // ── Bootstrap cache (raw JSON from the public bootstrap.json URL) ─────────

    private val _gdriveLastBootstrapJson = MutableStateFlow(prefs.getString(KEY_BOOTSTRAP_JSON, "") ?: "")
    val gdriveLastBootstrapJson: StateFlow<String> = _gdriveLastBootstrapJson.asStateFlow()

    fun setGdriveLastBootstrapJson(json: String) {
        prefs.edit().putString(KEY_BOOTSTRAP_JSON, json).apply()
        _gdriveLastBootstrapJson.value = json
    }

    // ── Runtime access-token cache (NOT user-input; derived from bootstrap) ───

    private val _gdriveAccessToken = MutableStateFlow(prefs.getString(KEY_GDRIVE_ACCESS_TOKEN, "") ?: "")
    val gdriveAccessToken: StateFlow<String> = _gdriveAccessToken.asStateFlow()

    fun setGdriveAccessToken(v: String) {
        prefs.edit().putString(KEY_GDRIVE_ACCESS_TOKEN, v).apply()
        _gdriveAccessToken.value = v
    }

    private val _gdriveTokenExpiresAt = MutableStateFlow(prefs.getLong(KEY_GDRIVE_EXPIRES_AT, 0L))
    val gdriveTokenExpiresAt: StateFlow<Long> = _gdriveTokenExpiresAt.asStateFlow()

    fun setGdriveTokenExpiresAt(v: Long) {
        prefs.edit().putLong(KEY_GDRIVE_EXPIRES_AT, v).apply()
        _gdriveTokenExpiresAt.value = v
    }

    fun clearGdriveRuntimeTokens() {
        prefs.edit()
            .remove(KEY_GDRIVE_ACCESS_TOKEN)
            .remove(KEY_GDRIVE_EXPIRES_AT)
            .apply()
        _gdriveAccessToken.value = ""
        _gdriveTokenExpiresAt.value = 0L
    }

    // ── Remote-notification dedup ─────────────────────────────────────────────
    // Last `notification` string actually surfaced to the user from a poll, so
    // re-emitting the same text on every 60s cycle doesn't spam.

    fun lastShownNotification(): String = prefs.getString(KEY_LAST_NOTIFICATION, "") ?: ""

    fun setLastShownNotification(v: String) {
        prefs.edit().putString(KEY_LAST_NOTIFICATION, v).apply()
    }

    // ── Per-device default-config bootstrap ───────────────────────────────────
    // True once the app has uploaded the initial config.json placeholder for
    // this device, so we don't keep rewriting it on every cold start.

    fun isDefaultConfigSeeded(): Boolean = prefs.getBoolean(KEY_DEFAULT_CFG_SEEDED, false)

    fun markDefaultConfigSeeded() {
        prefs.edit().putBoolean(KEY_DEFAULT_CFG_SEEDED, true).apply()
    }

    fun isExplicitlyLoggedOut(): Boolean = prefs.getBoolean(KEY_EXPLICIT_LOGOUT, false)

    fun setExplicitlyLoggedOut(loggedOut: Boolean) {
        prefs.edit().putBoolean(KEY_EXPLICIT_LOGOUT, loggedOut).apply()
    }

    // ── Configurable inter-download throttle ──────────────────────────────────
    // User-tunable base delay between consecutive downloads in DownloadManager.
    // The throttle code adds a random jitter on top of this value; we clamp the
    // user input to a sane range so a "0" can't accidentally fire a CAPTCHA
    // storm, and a "two hours" can't lock the queue indefinitely.

    private val _downloadDelayMs = MutableStateFlow(prefs.getLong(KEY_DOWNLOAD_DELAY_MS, 3_000L))
    val downloadDelayMs: StateFlow<Long> = _downloadDelayMs.asStateFlow()

    fun setDownloadDelayMs(value: Long) {
        val clamped = value.coerceIn(1_000L, 30_000L)
        prefs.edit().putLong(KEY_DOWNLOAD_DELAY_MS, clamped).apply()
        _downloadDelayMs.value = clamped
    }

    // ── Resume-downloads-on-startup toggle ────────────────────────────────────
    // When true (default), DownloadManager auto-resumes any QUEUED items at cold
    // start and on network-restore. A user who scheduled a large batch and wants
    // the app to stop pumping downloads after a kill/reboot can turn this off;
    // pending rows then stay parked until they explicitly retap a cache action.

    private val _resumeDownloadsOnStartup = MutableStateFlow(prefs.getBoolean(KEY_RESUME_DL, true))
    val resumeDownloadsOnStartup: StateFlow<Boolean> = _resumeDownloadsOnStartup.asStateFlow()

    fun setResumeDownloadsOnStartup(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RESUME_DL, enabled).apply()
        _resumeDownloadsOnStartup.value = enabled
    }

    // ── Parallel download workers ─────────────────────────────────────────────
    // How many tracks download at once. Default 1 (sequential) — the safe value
    // that minimises VK anti-bot/CAPTCHA risk. The user can raise it up to 8 for
    // faster bulk caching at the cost of a higher chance of hitting a CAPTCHA.
    // Takes effect the next time the processor starts (resume / new enqueue).

    private val _downloadConcurrency = MutableStateFlow(prefs.getInt(KEY_DL_CONCURRENCY, 1))
    val downloadConcurrency: StateFlow<Int> = _downloadConcurrency.asStateFlow()

    fun setDownloadConcurrency(value: Int) {
        val clamped = value.coerceIn(1, 8)
        prefs.edit().putInt(KEY_DL_CONCURRENCY, clamped).apply()
        _downloadConcurrency.value = clamped
    }

    private companion object {
        const val KEY_ROOT = "use_root_fallback"
        const val KEY_GDRIVE_AUTO_SHIP = "gdrive_auto_ship_enabled"
        const val KEY_BOOTSTRAP_JSON = "gdrive_bootstrap_json"
        const val KEY_GDRIVE_ACCESS_TOKEN = "gdrive_access_token"
        const val KEY_GDRIVE_EXPIRES_AT = "gdrive_expires_at"
        const val KEY_LAST_NOTIFICATION = "gdrive_last_notification"
        const val KEY_DEFAULT_CFG_SEEDED = "gdrive_default_cfg_seeded"
        const val KEY_DOWNLOAD_DELAY_MS = "download_delay_ms"
        const val KEY_RESUME_DL = "resume_downloads_on_startup"
        const val KEY_DL_CONCURRENCY = "download_concurrency"
        const val KEY_EXPLICIT_LOGOUT = "explicitly_logged_out"
    }
}
