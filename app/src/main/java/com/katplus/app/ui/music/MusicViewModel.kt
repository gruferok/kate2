@file:OptIn(kotlinx.coroutines.FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.katplus.app.ui.music

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.*
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.core.content.ContextCompat
import com.google.common.util.concurrent.ListenableFuture
import com.katplus.app.data.cache.DownloadManager
import com.katplus.app.data.cache.DownloadProgress
import com.katplus.app.data.remote.model.Friend
import com.katplus.app.data.repository.FollowPlaylistResult
import com.katplus.app.data.repository.FriendPlaylistsResult
import com.katplus.app.data.eq.EqRepository
import com.katplus.app.data.eq.EqualizerEngine
import com.katplus.app.data.gdrive.DeviceIdProvider
import com.katplus.app.data.gdrive.LockState
import com.katplus.app.data.gdrive.RemoteConfigPoller
import com.katplus.app.data.local.dao.DownloadQueueDao
import com.katplus.app.data.local.dao.TrackDao
import com.katplus.app.data.local.entity.DownloadQueueEntity
import com.katplus.app.data.local.entity.DownloadStatus
import com.katplus.app.data.log.AppLogger
import com.katplus.app.data.log.RemoteLogShipper
import com.katplus.app.data.repository.MusicRepository
import com.katplus.app.data.repository.Playlist
import com.katplus.app.data.repository.SearchCursor
import com.katplus.app.data.repository.TrackPage
import com.katplus.app.data.repository.TrackSearchSort
import com.katplus.app.data.remote.model.TrackObject
import com.katplus.app.data.session.AppSettings
import com.katplus.app.data.session.TokenInputParser
import com.katplus.app.data.session.PlaybackStateStore
import com.katplus.app.data.session.UserSession
import com.katplus.app.data.session.VkAuthLoginClient
import com.katplus.app.data.session.VkTokenRefresher
import com.katplus.app.data.session.VkUserAgentProvider
import com.katplus.app.service.MusicPlaybackService
import com.katplus.app.service.PlaybackErrorManager
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import android.util.Log
@Composable
fun sharedMusicViewModel(): MusicViewModel {
    val ctx = LocalContext.current
    // Walk up ContextWrapper chain to find a ComponentActivity. Throws a
    // descriptive error in @Preview / non-activity contexts instead of CCE.
    val activity = generateSequence(ctx) { (it as? android.content.ContextWrapper)?.baseContext }
        .filterIsInstance<ComponentActivity>()
        .firstOrNull()
        ?: error("sharedMusicViewModel must be called from a ComponentActivity-hosted Composable (not in @Preview).")
    return hiltViewModel(activity)
}

sealed class TokenVerificationResult {
    object Idle : TokenVerificationResult()
    object Loading : TokenVerificationResult()
    object Success : TokenVerificationResult()
    data class Failure(val message: String) : TokenVerificationResult()
}

@HiltViewModel
class MusicViewModel @Inject constructor(
    private val repository: MusicRepository,
    @ApplicationContext private val context: Context,
    private val downloadManager: DownloadManager,
    private val trackDao: TrackDao,
    private val downloadQueueDao: DownloadQueueDao,
    private val tokenRefresher: VkTokenRefresher,
    private val userSession: UserSession,
    private val playbackStateStore: PlaybackStateStore,
    private val appSettings: AppSettings,
    val logger: AppLogger,
    private val authLoginClient: VkAuthLoginClient,
    private val userAgentProvider: VkUserAgentProvider,
    val eqRepository: EqRepository,
    private val equalizerEngine: EqualizerEngine,
    val remoteLogShipper: RemoteLogShipper,
    private val remoteConfigPoller: RemoteConfigPoller,
    private val deviceIdProvider: DeviceIdProvider,
    private val uploadWorker: com.katplus.app.data.log.UploadWorker,
    private val pendingUploadDao: com.katplus.app.data.local.dao.PendingUploadDao,
    private val externalStorage: com.katplus.app.data.storage.ExternalStorageManager,
    private val networkAvailability: com.katplus.app.data.cache.NetworkAvailability,
    private val storageMigration: com.katplus.app.data.storage.StorageMigration,
    private val localTrackImporter: com.katplus.app.data.storage.LocalTrackImporter,
    private val libraryExport: com.katplus.app.data.backup.LibraryExportManager,
    private val searchHistoryDao: com.katplus.app.data.local.dao.SearchHistoryDao,
    /** LAN sync with the desktop app; the Devices screen talks to it directly. */
    val lanSync: com.katplus.app.sync.LanSyncManager
) : ViewModel() {

    /** Exposed so the captcha image fetch can mirror the auth client's UA. */
    val vkUserAgent: String get() = userAgentProvider.userAgent()

    init {
        // First-launch: seed the default 10-band flat profile so the EQ
        // screen has something to render and the resolver can find an
        // active row. Idempotent — does nothing if a profile already exists.
        viewModelScope.launch {
            try {
                eqRepository.ensureDefaultProfile()
            } catch (e: Exception) {
                logger.w("MusicViewModel", "ensureDefaultProfile failed", e)
            }
        }
        // Bluetooth AVRCP / Android Auto next/prev commands → our queue logic.
        // The Service rejects the native ExoPlayer command (it would no-op
        // since the player only holds the current item) and posts to this bus.
        // While this VM is alive it is the sole command handler; registering
        // makes HeadlessQueueController stand down (it takes over after the
        // task is swiped and this VM is cleared — see onCleared).
        com.katplus.app.service.MediaCommandBus.onVmCreated()
        viewModelScope.launch {
            com.katplus.app.service.MediaCommandBus.commands.collect { cmd ->
                when (cmd) {
                    com.katplus.app.service.MediaCommandBus.Command.Next -> nextTrack()
                    com.katplus.app.service.MediaCommandBus.Command.Previous -> previousTrack()
                    com.katplus.app.service.MediaCommandBus.Command.CycleRepeat -> cycleRepeat()
                }
            }
        }
        // NB: the launch that observes _repeatMode lives in a second init block
        // below — Kotlin initialises properties in declaration order, so any
        // reference to _repeatMode from THIS init block would NPE (the field is
        // still the JVM null default until line ~257 runs).

        // Auto-detect tracks that were "cached" by virtue of the heal restore
        // but never actually downloaded to disk, and queue them for download.
        // Guarded by SharedPreferences so this fires exactly once per device.
        // Delayed 3 sec so initial UI render isn't competing with the snapshot.
        viewModelScope.launch {
            kotlinx.coroutines.delay(3_000)
            autoQueueIncompleteOnce()
        }
        viewModelScope.launch {
            tryAutoImportOnStartup()
        }
    }

    /**
     * Apply whatever EQ resolves for this track to the live engine.
     * Per-track override wins over the active profile; no override + no
     * active profile → flat. Called from every code path that switches the
     * playing track.
     */
    private fun applyEqFor(trackId: String?) {
        // playTrack and onMediaItemTransition both call this for the same
        // switch, and a quick skip fires it again; without cancelling, a slow
        // Room resolve for the OLD track could land last and apply its curve
        // over the new one.
        eqJob?.cancel()
        eqJob = viewModelScope.launch {
            try {
                val snapshot = eqRepository.resolveFor(trackId)
                equalizerEngine.apply(snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w("MusicViewModel", "EQ apply failed for $trackId", e)
            }
        }
    }

    private var eqJob: Job? = null

    /** Exposed for the settings dialog. */
    val useRootFallback: StateFlow<Boolean> = appSettings.useRootFallback

    fun setUseRootFallback(enabled: Boolean) = appSettings.setUseRootFallback(enabled)

    /** Configurable inter-download delay (ms). Settings UI surfaces this as a 1–30s slider. */
    val downloadDelayMs: StateFlow<Long> = appSettings.downloadDelayMs

    /** Settings UI passes whole seconds; we widen to ms for the underlying flow. */
    fun setDownloadDelaySeconds(seconds: Int) = appSettings.setDownloadDelayMs(seconds * 1_000L)

    /** Parallel download workers (1–8). Default 1 = safest for VK anti-bot. */
    val downloadConcurrency: StateFlow<Int> = appSettings.downloadConcurrency

    /** Updates the setting only (cheap) — called continuously while dragging the slider. */
    fun setDownloadConcurrency(value: Int) = appSettings.setDownloadConcurrency(value)

    /**
     * Applies the chosen worker count to a running download pool immediately
     * (restart with the new size, queue preserved). Call on slider RELEASE
     * (onValueChangeFinished) so a drag doesn't thrash-restart the pool.
     */
    fun applyDownloadConcurrencyLive() {
        viewModelScope.launch { downloadManager.applyConcurrencyChange() }
    }

    /** Resume-downloads-on-startup toggle, surfaced in Settings. */
    val resumeDownloadsOnStartup: StateFlow<Boolean> = appSettings.resumeDownloadsOnStartup

    fun setResumeDownloadsOnStartup(enabled: Boolean) = appSettings.setResumeDownloadsOnStartup(enabled)

    // ── Google Drive / Remote config ──────────────────────────────────────────

    val gdriveAutoShipEnabled: StateFlow<Boolean> = appSettings.gdriveAutoShipEnabled

    fun setGdriveAutoShipEnabled(enabled: Boolean) = appSettings.setGdriveAutoShipEnabled(enabled)

    val lockState: StateFlow<LockState> = remoteConfigPoller.lockState

    fun pollNow() = remoteConfigPoller.pollNow()

    val deviceId: String get() = deviceIdProvider.deviceId

    private val _reportSending = MutableStateFlow(false)
    val reportSending: StateFlow<Boolean> = _reportSending.asStateFlow()

    private val _reportResult = MutableStateFlow<String?>(null)
    val reportResult: StateFlow<String?> = _reportResult.asStateFlow()

    fun clearReportResult() { _reportResult.value = null }

    val pendingUploadCount: StateFlow<Int> =
        pendingUploadDao.observeCount()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = 0
            )

    fun retryPendingUploads() {
        viewModelScope.launch {
            uploadWorker.kick()
        }
    }

    fun sendReport(text: String, attachLog: Boolean) {
        viewModelScope.launch {
            _reportSending.value = true
            val enqueueResult = remoteLogShipper.shipReport(text, attachLog)
            if (enqueueResult.isFailure) {
                _reportResult.value = "Ошибка: ${enqueueResult.exceptionOrNull()?.message}"
                _reportSending.value = false
                return@launch
            }
            // Optimistic: show queued immediately, then upgrade to "sent" if flush succeeds.
            _reportResult.value = "В очереди — отправится автоматически"
            _reportSending.value = false
            val flushResult = remoteLogShipper.flushNow()
            if (flushResult.isSuccess && (flushResult.getOrNull() ?: 0) > 0) {
                _reportResult.value = "Отправлено"
            }
        }
    }

    private val _clearCacheState = MutableStateFlow<String?>(null)
    val clearCacheState: StateFlow<String?> = _clearCacheState.asStateFlow()

    fun clearClearCacheState() { _clearCacheState.value = null }

    // ── External storage (/sdcard/EMO) ────────────────────────────────────────

    /** True once MANAGE_EXTERNAL_STORAGE is granted (re-checked on every read). */
    private val _externalStorageReady = MutableStateFlow(externalStorage.hasPermission())
    val externalStorageReady: StateFlow<Boolean> = _externalStorageReady.asStateFlow()

    /**
     * Raised when the user starts caching WITHOUT "All files access"
     * (MANAGE_EXTERNAL_STORAGE). Without it ensureLayout() never runs, so the
     * visible /sdcard/EMO/ folder is never created and tracks land in the
     * invisible internal app cache (wiped by "clear cache"). The Library screen
     * observes this and shows a dialog offering to grant the permission.
     */
    private val _storagePermissionPrompt = MutableStateFlow(false)
    val storagePermissionPrompt: StateFlow<Boolean> = _storagePermissionPrompt.asStateFlow()
    fun dismissStoragePermissionPrompt() { _storagePermissionPrompt.value = false }

    /**
     * Re-checks permission and, if missing, raises the prompt + a one-line
     * warning. Returns true when storage is ready. Callers still proceed to
     * enqueue (download falls back to internal cache and is promoted to EMO once
     * permission is granted), but the user is told why no folder appeared.
     */
    private fun checkStorageForCaching(): Boolean {
        val ready = externalStorage.hasPermission()
        _externalStorageReady.value = ready
        if (!ready) {
            _storagePermissionPrompt.value = true
            _infoMessage.value =
                "Нет доступа к файлам — папка EMO не создаётся, треки идут во внутренний кэш"
        }
        return ready
    }

    private val _migrationStatus = MutableStateFlow<String?>(null)
    val migrationStatus: StateFlow<String?> = _migrationStatus.asStateFlow()

    /** Re-checks the permission flag (call from onResume after returning from Settings). */
    fun refreshStoragePermission() {
        val granted = externalStorage.hasPermission()
        _externalStorageReady.value = granted
        if (granted) {
            externalStorage.ensureLayout()
            // Kick off migration the moment we have permission. Safe to call
            // repeatedly: StorageMigration is idempotent via SharedPreferences flag.
            viewModelScope.launch {
                _migrationStatus.value = "Миграция..."
                val outcome = storageMigration.migrateOnce()
                _migrationStatus.value = outcome
            }
        }
    }

    fun clearMigrationStatus() { _migrationStatus.value = null }

    /**
     * Progress of the one-shot "convert everything saved to MP3" pass. Owned by
     * [StorageMigration] because the pass is kicked off from Application scope
     * and outlives any ViewModel; the VM only forwards it to the UI.
     */
    val mp3ConversionStatus: StateFlow<String?> = storageMigration.mp3ConversionStatus

    fun requestExternalStoragePermissionIntent() = externalStorage.requestPermissionIntent()

    /** K-12: API 24–29 must take the runtime-permission path, not the All-files settings screen. */
    val needsRuntimeStoragePermission: Boolean get() = externalStorage.needsRuntimePermissionRequest

    /** Legacy READ/WRITE pair to request at runtime on API 24–29. */
    val legacyStoragePermissions: Array<String> get() = externalStorage.legacyPermissions

    // ── Local audio import ───────────────────────────────────────────────────

    private val _localImportStatus = MutableStateFlow<String?>(null)
    val localImportStatus: StateFlow<String?> = _localImportStatus.asStateFlow()

    fun clearLocalImportStatus() { _localImportStatus.value = null }

    /**
     * Import a batch of local audio files picked via SAF. The picker hands us
     * content:// URIs which we resolve, copy into _audio/, extract metadata
     * from, and register as local:<uuid> tracks in the user's library.
     */
    fun importLocalTracks(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _localImportStatus.value = "Импорт ${uris.size}..."
            _infoMessage.value = "Импорт ${uris.size} файл(ов)..."
            val imported = try {
                localTrackImporter.importBatch(uris)
            } catch (e: Exception) {
                logger.e("MusicViewModel", "importLocalTracks failed", e)
                _localImportStatus.value = "Ошибка импорта: ${e.localizedMessage}"
                _infoMessage.value = "Ошибка импорта: ${e.localizedMessage}"
                return@launch
            }
            val msg = "Импортировано $imported из ${uris.size}"
            _localImportStatus.value = msg
            _infoMessage.value = msg
        }
    }

    /**
     * Same SAF import as [importLocalTracks], but attaches each imported track
     * to the given playlist (Room-only — local tracks never round-trip to VK)
     * AND drops a symlink/m3u8 entry into the playlist's EMO subdirectory.
     */
    fun importLocalTracksToPlaylist(uris: List<android.net.Uri>, playlist: Playlist) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _localImportStatus.value = "Импорт ${uris.size} → '${playlist.name}'..."
            _infoMessage.value = "Импорт ${uris.size} файл(ов) в '${playlist.name}'..."
            val imported = try {
                localTrackImporter.importBatch(
                    uris,
                    targetPlaylistId = playlist.id,
                    targetPlaylistName = playlist.name
                )
            } catch (e: Exception) {
                logger.e("MusicViewModel", "importLocalTracksToPlaylist failed", e)
                _localImportStatus.value = "Ошибка импорта: ${e.localizedMessage}"
                _infoMessage.value = "Ошибка импорта: ${e.localizedMessage}"
                return@launch
            }
            val msg = "Импортировано $imported из ${uris.size} → '${playlist.name}'"
            _localImportStatus.value = msg
            _infoMessage.value = msg
        }
    }

    /**
     * Wipes the entire downloaded-music cache and re-sets all `isCached`
     * flags. After this the UI shows nothing as cached and the user can
     * re-queue what they actually want — useful when legacy LRU eviction
     * left half-cached tracks lying around.
     */
    fun clearDownloadedCache() {
        viewModelScope.launch {
            _clearCacheState.value = "Очистка..."
            try {
                val reset = downloadManager.clearAllCache()
                _clearCacheState.value = "Очищено: $reset треков сброшено"
            } catch (e: Exception) {
                _clearCacheState.value = "Ошибка: ${e.message}"
            }
        }
    }

    private val _shipResult = MutableStateFlow<String?>(null)
    val shipResult: StateFlow<String?> = _shipResult.asStateFlow()

    fun clearShipResult() { _shipResult.value = null }

    fun shipLogs() {
        viewModelScope.launch {
            _shipResult.value = null
            val result = remoteLogShipper.ship()
            _shipResult.value = if (result.isSuccess) {
                "Лог отправлен в Google Drive"
            } else {
                "Ошибка: ${result.exceptionOrNull()?.message ?: "неизвестная ошибка"}"
            }
        }
    }

    private var mediaController: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var playerListener: Player.Listener? = null
    /** The lambda this VM installed as RemoteConfigPoller.onPausePlayback. */
    private var pausePlaybackHook: (() -> Unit)? = null
    /** Tracks the latest playTrack coroutine so a second tap cancels the first. */
    private var playJob: Job? = null
    private val _currentTrack = MutableStateFlow<TrackObject?>(null)
    val currentTrack: StateFlow<TrackObject?> = _currentTrack.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _shuffleEnabled = MutableStateFlow(false)
    val shuffleEnabled: StateFlow<Boolean> = _shuffleEnabled.asStateFlow()

    /** 0 = off, 1 = all, 2 = one */
    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF)
    val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    /** K-17: drops the echo of our own force-OFF write (see onRepeatModeChanged). */
    private val repeatMirror = com.katplus.app.ui.music.RepeatMirror()

    init {
        // Keep the playback Service aware of repeat-mode changes so it can swap
        // the icon (off/all/one) on the notification shade button. Lives in a
        // SECOND init block (the first one is above class-body) because
        // _repeatMode is declared down here — accessing it from the upper init
        // block crashes with NPE since Kotlin initialises properties in
        // declaration order.
        viewModelScope.launch {
            _repeatMode.collect { mode ->
                com.katplus.app.service.MediaCommandBus.publishRepeatState(mode)
            }
        }
    }

    private val _playbackProgress = MutableStateFlow(0L)
    val playbackProgress: StateFlow<Long> = _playbackProgress.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    /** Non-error notifications (queue add, etc). Surface via the same snackbar host as errorMessage. */
    private val _infoMessage = MutableStateFlow<String?>(null)
    val infoMessage: StateFlow<String?> = _infoMessage.asStateFlow()

    fun clearInfoMessage() {
        _infoMessage.value = null
    }

    private val _tokenVerificationResult = MutableStateFlow<TokenVerificationResult>(TokenVerificationResult.Idle)
    val tokenVerificationResult: StateFlow<TokenVerificationResult> = _tokenVerificationResult.asStateFlow()

    /**
     * Drives the phone+password login UI. The state machine matches what VK
     * actually sends back: idle → submitting → (needSms | needCaptcha | error
     * | success), and the user can answer SMS / captcha challenges in place
     * without going back to the password screen.
     */
    sealed class LoginUiState {
        object Idle : LoginUiState()
        object Submitting : LoginUiState()
        data class NeedSms(val phoneMask: String?, val validationType: String?) : LoginUiState()
        data class NeedCaptcha(val captchaImg: String, val sid: String) : LoginUiState()
        data class NeedBrowserAuth(val redirectUri: String, val message: String) : LoginUiState()
        data class Error(val message: String) : LoginUiState()
        object Success : LoginUiState()
    }

    private val _loginUiState = MutableStateFlow<LoginUiState>(LoginUiState.Idle)
    val loginUiState: StateFlow<LoginUiState> = _loginUiState.asStateFlow()

    val authRequired: SharedFlow<Unit> = userSession.authRequired

    /** Cached credentials so we can replay on captcha/SMS retry. Cleared on Success/Error reset. */
    private var pendingUsername: String = ""
    private var pendingPassword: String = ""
    private var pendingCaptchaSid: String? = null
    private var pendingCaptchaKey: String = ""
    private var pendingSmsCode: String = ""
    private var pendingValidationSid: String? = null
    private var logoutJob: Job? = null

    private suspend fun tryAutoImportOnStartup() {
        if (!userSession.getToken().isNullOrBlank() || appSettings.isExplicitlyLoggedOut()) return
        val imported = runCatching { tokenRefresher.tryAutoImportLegacySession() }.getOrNull() ?: return
        appSettings.setExplicitlyLoggedOut(false)
        repository.resetAuthState()
        _tokenVerificationResult.value = TokenVerificationResult.Idle
        _loginUiState.value = LoginUiState.Success
        loadLibrary()
    }

    fun loginWithPassword(username: String, password: String) {
        if (_loginUiState.value == LoginUiState.Submitting ||
            _tokenVerificationResult.value == TokenVerificationResult.Loading
        ) return
        if (username.isBlank() || password.isBlank()) {
            _loginUiState.value = LoginUiState.Error("Заполни телефон и пароль")
            return
        }
        pendingUsername = username
        pendingPassword = password
        pendingCaptchaSid = null
        pendingCaptchaKey = ""
        pendingSmsCode = ""
        pendingValidationSid = null
        viewModelScope.launch {
            _loginUiState.value = LoginUiState.Submitting
            val outcome = authLoginClient.login(username, password)
            applyOutcome(outcome)
        }
    }

    /** Called when the user typed the SMS (or 2FA app) code we asked for. */
    fun submitSmsCode(code: String) {
        if (_loginUiState.value == LoginUiState.Submitting) return
        if (code.isBlank()) {
            _loginUiState.value = LoginUiState.Error("Введи код")
            return
        }
        pendingSmsCode = code.trim()
        viewModelScope.launch {
            _loginUiState.value = LoginUiState.Submitting
            val sid = pendingCaptchaSid
            val outcome = if (sid != null && pendingCaptchaKey.isNotBlank()) {
                authLoginClient.loginWithCaptcha(
                    username = pendingUsername,
                    password = pendingPassword,
                    captchaSid = sid,
                    captchaKey = pendingCaptchaKey,
                    smsCode = pendingSmsCode,
                    validationSid = pendingValidationSid
                )
            } else {
                authLoginClient.loginWithSmsCode(
                    username = pendingUsername,
                    password = pendingPassword,
                    code = pendingSmsCode,
                    validationSid = pendingValidationSid
                )
            }
            applyOutcome(outcome)
        }
    }

    /** Called when the user typed what's in the captcha image. */
    fun submitCaptcha(text: String) {
        if (_loginUiState.value == LoginUiState.Submitting) return
        val sid = pendingCaptchaSid ?: return
        if (text.isBlank()) {
            _loginUiState.value = LoginUiState.Error("Введи текст с картинки")
            return
        }
        pendingCaptchaKey = text.trim()
        viewModelScope.launch {
            _loginUiState.value = LoginUiState.Submitting
            val outcome = authLoginClient.loginWithCaptcha(
                username = pendingUsername,
                password = pendingPassword,
                captchaSid = sid,
                captchaKey = pendingCaptchaKey,
                smsCode = pendingSmsCode.ifBlank { null },
                validationSid = pendingValidationSid
            )
            applyOutcome(outcome)
        }
    }

    fun openBrowserAuth(
        redirectUri: String = VkAuthLoginClient.BROWSER_AUTHORIZE_URL,
        message: String = ""
    ) {
        if (_loginUiState.value == LoginUiState.Submitting) return
        _loginUiState.value = LoginUiState.NeedBrowserAuth(redirectUri, message)
    }

    fun dismissBrowserAuth(errorMessage: String? = null) {
        val current = _loginUiState.value
        val fallbackMsg = errorMessage?.takeIf { it.isNotBlank() }
            ?: (current as? LoginUiState.NeedBrowserAuth)?.message?.takeIf { it.isNotBlank() }
        resetLoginState()
        if (fallbackMsg != null) {
            _loginUiState.value = LoginUiState.Error(fallbackMsg)
        }
    }

    fun completeWebAuth(rawUrlOrToken: String) {
        if (_loginUiState.value == LoginUiState.Submitting ||
            _tokenVerificationResult.value == TokenVerificationResult.Loading
        ) return
        val parsed = TokenInputParser.parse(rawUrlOrToken)
        if (parsed.accessToken.isBlank()) {
            dismissBrowserAuth("Не удалось получить токен от VK")
            return
        }
        viewModelScope.launch {
            _loginUiState.value = LoginUiState.Submitting
            try {
                val ownerId = repository.verifyToken(parsed.accessToken)
                if (ownerId != null) {
                    appSettings.setExplicitlyLoggedOut(false)
                    userSession.setTokens(
                        accessToken = parsed.accessToken,
                        userId = ownerId,
                        exchangeToken = parsed.exchangeToken,
                        replaceSession = true
                    )
                    repository.resetAuthState()
                    _tokenVerificationResult.value = TokenVerificationResult.Idle
                    pendingUsername = ""
                    pendingPassword = ""
                    pendingCaptchaSid = null
                    pendingCaptchaKey = ""
                    pendingSmsCode = ""
                    pendingValidationSid = null
                    _loginUiState.value = LoginUiState.Success
                } else {
                    _loginUiState.value = LoginUiState.Error("VK вернул недействительный токен")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _loginUiState.value = LoginUiState.Error(e.localizedMessage ?: "Ошибка при проверке токена")
            }
        }
    }

    fun resetLoginState() {
        _loginUiState.value = LoginUiState.Idle
        pendingUsername = ""
        pendingPassword = ""
        pendingCaptchaSid = null
        pendingCaptchaKey = ""
        pendingSmsCode = ""
        pendingValidationSid = null
    }

    fun clearTokenVerificationResult() {
        _tokenVerificationResult.value = TokenVerificationResult.Idle
    }

    fun onSessionExpired() {
        resetLoginState()
        _tokenVerificationResult.value = TokenVerificationResult.Idle
    }

    fun logout() {
        playJob?.cancel()
        libraryRefreshJob?.cancel()
        searchJob?.cancel()
        searchMoreJob?.cancel()
        artistsTabJob?.cancel()
        playlistsTabJob?.cancel()
        discoveryJobs.values.forEach { it.cancel() }
        discoveryJobs.clear()
        discoveryCursors.clear()
        manageProgressJob(false)
        runCatching { mediaController?.stop() }
        _currentTrack.value = null
        _isPlaying.value = false
        _playbackProgress.value = 0L
        clearQueue()
        _searchQuery.value = ""
        _searchState.value = SearchUiState()
        artistsTabLoadedFor = null
        playlistsTabLoadedFor = null
        _artistPages.value = emptyMap()
        _discoveryLists.value = emptyMap()
        _savingPlaylistKeys.value = emptySet()
        appSettings.setExplicitlyLoggedOut(true)
        resetLoginState()
        _tokenVerificationResult.value = TokenVerificationResult.Idle
        userSession.clear()
        logoutJob = viewModelScope.launch {
            runCatching { repository.clearAccountState() }
                .onFailure { logger.w("MusicViewModel", "clearAccountState failed", it) }
        }
    }

    private fun applyOutcome(outcome: VkAuthLoginClient.LoginOutcome) {
        if (outcome is VkAuthLoginClient.LoginOutcome.Success) {
            appSettings.setExplicitlyLoggedOut(false)
            viewModelScope.launch { repository.resetAuthState() }
            _tokenVerificationResult.value = TokenVerificationResult.Idle
        }
        _loginUiState.value = when (outcome) {
            is VkAuthLoginClient.LoginOutcome.Success -> {
                pendingUsername = ""
                pendingPassword = ""
                pendingCaptchaSid = null
                pendingCaptchaKey = ""
                pendingSmsCode = ""
                pendingValidationSid = null
                LoginUiState.Success
            }
            is VkAuthLoginClient.LoginOutcome.NeedSms -> {
                pendingCaptchaSid = null
                pendingCaptchaKey = ""
                pendingValidationSid = outcome.validationSid.takeIf { it.isNotBlank() }
                LoginUiState.NeedSms(outcome.phoneMask, outcome.validationType)
            }
            is VkAuthLoginClient.LoginOutcome.NeedCaptcha -> {
                pendingCaptchaSid = outcome.captchaSid
                pendingCaptchaKey = ""
                LoginUiState.NeedCaptcha(outcome.captchaImg, outcome.captchaSid)
            }
            is VkAuthLoginClient.LoginOutcome.NeedBrowserAuth -> {
                LoginUiState.NeedBrowserAuth(outcome.redirectUri, outcome.message)
            }
            is VkAuthLoginClient.LoginOutcome.WrongCredentials -> LoginUiState.Error(outcome.message)
            is VkAuthLoginClient.LoginOutcome.Blocked -> LoginUiState.Error(outcome.message)
            is VkAuthLoginClient.LoginOutcome.IoFailure -> LoginUiState.Error("Сеть недоступна: ${outcome.message}")
        }
    }

    fun clearErrorMessage() {
        _errorMessage.value = null
    }

    /**
     * Pulls a fresh token directly from the official VK app's prefs (root).
     * On success: persists into [UserSession] and emits [TokenVerificationResult.Success].
     * On failure: emits [TokenVerificationResult.Failure] with the reason.
     */
    fun importTokenFromVkApp() {
        if (_tokenVerificationResult.value == TokenVerificationResult.Loading) return
        viewModelScope.launch {
            _tokenVerificationResult.value = TokenVerificationResult.Loading
            val result = tokenRefresher.refreshFromOfficialApp(forceVkLaunch = true)
            if (result.isSuccess) {
                appSettings.setExplicitlyLoggedOut(false)
                repository.resetAuthState()
                resetLoginState()
                _tokenVerificationResult.value = TokenVerificationResult.Success
            } else {
                _tokenVerificationResult.value = TokenVerificationResult.Failure(
                    result.exceptionOrNull()?.localizedMessage ?: "Не удалось импортировать токен"
                )
            }
        }
    }

    fun verifyToken(rawInput: String) {
        if (_tokenVerificationResult.value == TokenVerificationResult.Loading) return
        val parsed = TokenInputParser.parse(rawInput)
        if (parsed.accessToken.isBlank()) {
            _tokenVerificationResult.value = TokenVerificationResult.Failure("Вставьте access_token или ссылку oauth.vk.com/blank.html#...")
            return
        }
        viewModelScope.launch {
            _tokenVerificationResult.value = TokenVerificationResult.Loading
            try {
                val ownerId = repository.verifyToken(parsed.accessToken)
                if (ownerId != null) {
                    appSettings.setExplicitlyLoggedOut(false)
                    userSession.setTokens(
                        accessToken = parsed.accessToken,
                        userId = ownerId,
                        exchangeToken = parsed.exchangeToken,
                        replaceSession = true
                    )
                    repository.resetAuthState()
                    resetLoginState()
                    _tokenVerificationResult.value = TokenVerificationResult.Success
                } else {
                    _tokenVerificationResult.value = TokenVerificationResult.Failure("Токен недействителен")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _tokenVerificationResult.value = TokenVerificationResult.Failure(e.localizedMessage ?: "Ошибка при проверке токена")
            }
        }
    }

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    // Declared ahead of the init block that starts the debounced search
    // collector (see the property-order note in CLAUDE.md).
    private val _searchState = MutableStateFlow(SearchUiState())
    /** Everything the Search screen renders: tab, ordering, and each tab's results. */
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()
    private var searchJob: Job? = null
    private var searchMoreJob: Job? = null
    // One job per tab: with a shared job, opening Playlists while the Artists
    // search ran cancelled it and left Artists unloaded for that query.
    private var artistsTabJob: Job? = null
    private var playlistsTabJob: Job? = null
    /** Query for which the artists / playlists tab already ran its dedicated search. */
    private var artistsTabLoadedFor: String? = null
    private var playlistsTabLoadedFor: String? = null

    private val _artistPages = MutableStateFlow<Map<String, ArtistUiState>>(emptyMap())
    /** Artist pages by artist id; only the last few are kept (see [putBounded]). */
    val artistPages: StateFlow<Map<String, ArtistUiState>> = _artistPages.asStateFlow()

    private val _discoveryLists = MutableStateFlow<Map<String, DiscoveryListState>>(emptyMap())
    /** Similar / remote playlist / "show all" lists by key (see the open* functions). */
    val discoveryLists: StateFlow<Map<String, DiscoveryListState>> = _discoveryLists.asStateFlow()
    /** Paging position per discovery list; kept out of the UI state because it's opaque. */
    private val discoveryCursors = HashMap<String, Any>()
    private val discoveryJobs = HashMap<String, Job>()

    private val _savingPlaylistKeys = MutableStateFlow<Set<String>>(emptySet())
    /**
     * [remotePlaylistKey]s whose "Сохранить плейлист" is in flight or already
     * succeeded this session; the screen disables the button for them. A
     * failed save drops its key so the user can try again. Success keeps it:
     * follow/copy isn't idempotent (a second copy duplicates the tracks).
     */
    val savingPlaylistKeys: StateFlow<Set<String>> = _savingPlaylistKeys.asStateFlow()

    /**
     * Library is Room-backed: emits the cached set immediately on subscription
     * (works offline) and updates whenever a network refresh writes new rows.
     */
    val libraryTracks: StateFlow<List<TrackObject>> =
        repository.observeLibrary()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptyList()
            )

    /**
     * Room-backed Flow of cached playlists. Emits the latest persisted snapshot
     * immediately on subscription so the Playlists tab is never blank on cold
     * start, even when offline or the access_token is dead. Network refresh
     * (loadPlaylists) writes through Room and the UI auto-updates.
     */
    val playlists: StateFlow<List<Playlist>> =
        repository.observePlaylists()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptyList()
            )

    /**
     * Currently-selected playlist drives the [playlistTracks] flow. Setting this
     * to a non-null id automatically wires up the Room flow for that playlist.
     */
    private val _selectedPlaylistId = MutableStateFlow<String?>(null)
    val playlistTracks: StateFlow<List<TrackObject>> =
        _selectedPlaylistId
            .flatMapLatest { id ->
                if (id == null) flowOf(emptyList())
                else repository.observePlaylistTracks(id)
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptyList()
            )

    /** In-flight library refresh; see the guard in [loadLibrary]. */
    private var libraryRefreshJob: Job? = null

    fun loadLibrary() {
        // Coalesce: every tap on an "unavailable" row and every pull-to-refresh
        // lands here, and each call is a full paged audio.get sweep. A refresh
        // already in flight will deliver the same rows through the Room flow.
        if (libraryRefreshJob?.isActive == true) return
        libraryRefreshJob = viewModelScope.launch {
            logoutJob?.join()
            _isLoading.value = true
            try {
                // Network refresh — the Flow above will pick up the new rows.
                // We swallow false (network down) silently because Room still
                // emits whatever's cached and the UI degrades to that.
                repository.refreshLibrary()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _errorMessage.value = "Не удалось загрузить медиатеку: ${e.localizedMessage}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun loadPlaylists() {
        viewModelScope.launch {
            logoutJob?.join()
            _isLoading.value = true
            try {
                // Network refresh writes to Room; the observePlaylists() Flow
                // above re-emits and drives the UI. We don't need to assign here.
                repository.getPlaylists()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _errorMessage.value = "Не удалось загрузить плейлисты: ${e.localizedMessage}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * K-24: export the media library + non-secret settings to
     * `/sdcard/EMO/.emo/export/v1-export.json`. No tokens ever leave the
     * private storage (see BackupSpec); the file is deliberately plain JSON
     * — never Android-Keystore-encrypted — so v2 can read it after the
     * reinstall. Feedback via [_infoMessage].
     */
    fun exportBackup() {
        viewModelScope.launch {
            _infoMessage.value = "Экспорт медиатеки..."
            libraryExport.exportBackup()
                .onSuccess { pkg ->
                    val rows = pkg.tables.sumOf { it.rows.size }
                    _infoMessage.value =
                        "Резервная копия сохранена: ${libraryExport.exportFile.absolutePath} (${rows} записей)"
                }
                .onFailure { e ->
                    _infoMessage.value = "Ошибка экспорта: ${e.localizedMessage ?: "неизвестная ошибка"}"
                }
        }
    }

    /**
     * K-24: restore from `/sdcard/EMO/.emo/export/v1-export.json`. The UI
     * confirms with the user FIRST (it overwrites the database). Room-backed
     * Flows re-emit after the swap, so the library/playlist tabs update by
     * themselves; the manager also runs cache reconciliation and link rebuild.
     */
    fun importBackup() {
        viewModelScope.launch {
            _infoMessage.value = "Восстановление из копии..."
            libraryExport.importBackup()
                .onSuccess { report ->
                    _infoMessage.value =
                        "Восстановлено: ${report.rowsRestored} записей, ${report.prefsRestored} групп настроек"
                }
                .onFailure { e ->
                    _infoMessage.value = "Ошибка восстановления: ${e.localizedMessage ?: "неизвестная ошибка"}"
                }
        }
    }

    /** Epoch-ms of the existing export file (0 = none), for the settings UI. */
    fun exportTimestampMs(): Long = libraryExport.existingExportAtMs()

    /**
     * VK personalised recommendations. The list isn't persisted in Room — it's
     * fetched fresh on demand because VK rotates these picks server-side
     * throughout the day (so caching would defeat the "updated periodically"
     * UX the user expects).
     */
    private val _recommendationTracks = MutableStateFlow<List<TrackObject>>(emptyList())
    val recommendationTracks: StateFlow<List<TrackObject>> = _recommendationTracks.asStateFlow()

    fun loadRecommendations() {
        viewModelScope.launch {
            _isLoading.value = true
            try {
                val fetched = repository.getRecommendations()
                if (fetched.isNotEmpty()) _recommendationTracks.value = fetched
                else if (_recommendationTracks.value.isEmpty()) {
                    _errorMessage.value = "Рекомендации недоступны"
                }
            } catch (e: Exception) {
                _errorMessage.value = "Не удалось загрузить рекомендации: ${e.localizedMessage}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun clearRecommendations() {
        _recommendationTracks.value = emptyList()
    }

    fun loadPlaylistTracks(playlist: Playlist) {
        _selectedPlaylistId.value = playlist.id
        viewModelScope.launch {
            _isLoading.value = true
            try {
                repository.refreshPlaylistTracks(playlist)
            } catch (e: Exception) {
                _errorMessage.value = "Не удалось загрузить треки плейлиста: ${e.localizedMessage}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun clearPlaylistTracks() {
        _selectedPlaylistId.value = null
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    // ── Search history / suggestions ──────────────────────────────────────────

    /**
     * Terms previously typed into [scope]'s field that contain [prefix],
     * most-frequently-used first. An empty [prefix] returns the scope's top
     * terms, so focusing an empty field still offers something.
     *
     * Suspend rather than a StateFlow: there are four independent search
     * fields, each with its own live query, and a flow per field would mean
     * four subscriptions the VM has to keep in sync with UI that may not even
     * be composed. The caller reads this from a LaunchedEffect keyed on its
     * own query.
     */
    suspend fun searchSuggestions(scope: String, prefix: String, limit: Int = 6): List<String> =
        try {
            searchHistoryDao.suggest(scope, prefix.trim().lowercase(), limit).map { it.term }
        } catch (e: Exception) {
            logger.w("MusicViewModel", "searchSuggestions failed for $scope", e)
            emptyList()
        }

    /**
     * Count one use of [term] in [scope]. Called when a search is actually
     * committed — IME action, suggestion tap, or the field closing with text in
     * it — never on every keystroke, or the history would fill with the
     * prefixes of every word the user has ever typed.
     */
    fun recordSearchTerm(scope: String, term: String) {
        val trimmed = term.trim()
        if (trimmed.isBlank()) return
        viewModelScope.launch {
            runCatching { searchHistoryDao.record(scope, trimmed) }
                .onFailure { logger.w("MusicViewModel", "recordSearchTerm failed for $scope", it) }
        }
    }

    /** Drop one remembered term (the × on a suggestion row). */
    fun forgetSearchTerm(scope: String, term: String) {
        viewModelScope.launch {
            runCatching { searchHistoryDao.forget(scope, term.trim().lowercase()) }
                .onFailure { logger.w("MusicViewModel", "forgetSearchTerm failed for $scope", it) }
        }
    }

    // ── Play queue ────────────────────────────────────────────────────────────
    // ExoPlayer is fed one MediaItem at a time (stream URLs must be resolved
    // per-track via VK API), so we maintain the queue ourselves and advance
    // manually when a track ends. Exposed as a StateFlow so the queue UI can
    // observe it; mutations are still confined to the main viewModelScope.
    private val _playQueue = MutableStateFlow<List<TrackObject>>(emptyList())
    val playQueue: StateFlow<List<TrackObject>> = _playQueue.asStateFlow()
    private val _queueIndex = MutableStateFlow(-1)
    val currentQueueIndex: StateFlow<Int> = _queueIndex.asStateFlow()
    private val playQueueList: List<TrackObject> get() = _playQueue.value

    // Per-slot stable identity for the queue. The same track id can occupy
    // several slots (user adds it twice), so the reorderable queue list can't
    // key by id or by index (index changes on every drop, breaking the drag
    // gesture). These ids run parallel to _playQueue and are mutated in lockstep
    // with it. Monotonic counter — never reused within a process.
    private val slotIdGen = java.util.concurrent.atomic.AtomicLong(0L)
    private val _playQueueSlotIds = MutableStateFlow<List<Long>>(emptyList())
    val playQueueSlotIds: StateFlow<List<Long>> = _playQueueSlotIds.asStateFlow()
    private fun freshSlotIds(n: Int): List<Long> = List(n) { slotIdGen.getAndIncrement() }

    /** Replace the whole queue and regenerate its slot ids in one shot. */
    private fun setQueueTracks(tracks: List<TrackObject>) {
        _playQueue.value = tracks
        _playQueueSlotIds.value = freshSlotIds(tracks.size)
    }
    private var queueIndex: Int
        get() = _queueIndex.value
        set(value) { _queueIndex.value = value }

    /**
     * Insert a track to play NEXT — right after the currently-playing track,
     * before the rest of the queue (not appended to the end). The current
     * track keeps its slot (insertion happens after it) so playback isn't
     * disrupted. If the queue is empty, the added track becomes index 0 —
     * unless a track is still loaded, which then becomes slot 0 ahead of it.
     *
     * Multiple rapid adds insert each at current+1, so the most-recently-added
     * plays first (LIFO "play next"). The currently-playing track's pointer is
     * unchanged because we insert AFTER it.
     */
    fun addToQueue(track: TrackObject) {
        val current = _playQueue.value
        if (current.isEmpty()) {
            val playing = _currentTrack.value
            if (playing != null) {
                // Queue was cleared while a track is still loaded. Keep that
                // track as slot 0 (current) so the added one really plays
                // NEXT — making the added track slot 0 marked it as "current",
                // so advanceQueue hit end-of-queue and it never played.
                setQueueTracks(listOf(playing, track))
                _queueIndex.value = 0
                _infoMessage.value = "Играет следующим: ${track.title ?: ""}"
            } else {
                setQueueTracks(listOf(track))
                _queueIndex.value = 0
                _infoMessage.value = "Добавлено в очередь: ${track.title ?: ""}"
            }
            persistPlaybackState()
            return
        }
        // Insert right after the current track. coerceIn guards a -1 index
        // (nothing playing yet) and an out-of-range index.
        val insertPos = (queueIndex + 1).coerceIn(0, current.size)
        _playQueue.value = current.toMutableList().also { it.add(insertPos, track) }
        _playQueueSlotIds.value = _playQueueSlotIds.value.toMutableList().also {
            it.add(insertPos.coerceIn(0, it.size), slotIdGen.getAndIncrement())
        }
        // queueIndex (the playing track) is unchanged — we inserted after it.
        _infoMessage.value = "Играет следующим: ${track.title ?: ""}"
        persistPlaybackState()
    }

    fun clearQueue() {
        _playQueue.value = emptyList()
        _playQueueSlotIds.value = emptyList()
        _queueIndex.value = -1
        persistPlaybackState()
    }

    fun removeFromQueue(index: Int) {
        val current = _playQueue.value
        if (index !in current.indices) return
        // Removing the currently-playing track collapses the index back by 1 so
        // the next track shifts into "now playing" slot. Removing items above
        // the current index keeps the playing track stable.
        val removingPlaying = index == queueIndex
        val newList = current.toMutableList().also { it.removeAt(index) }
        _playQueue.value = newList
        // Keep slot ids aligned with the track list (same index removed).
        _playQueueSlotIds.value = _playQueueSlotIds.value.toMutableList().also {
            if (index in it.indices) it.removeAt(index)
        }
        _queueIndex.value = when {
            newList.isEmpty() -> -1
            index < queueIndex -> (queueIndex - 1).coerceAtLeast(0)
            index == queueIndex -> queueIndex.coerceAtMost(newList.size - 1)
            else -> queueIndex
        }
        if (removingPlaying) {
            // K-15: the playing slot was deleted — the audio must follow the
            // queue instead of finishing a track the user just removed. The
            // next track shifted into this slot: start it like a skip; with an
            // empty queue stop so the notification doesn't show a deleted track.
            if (newList.isEmpty()) {
                mediaController?.stop()
                _currentTrack.value = null
                _isPlaying.value = false
                _playbackProgress.value = 0L
            } else {
                playTrack(newList[_queueIndex.value], targetIndex = _queueIndex.value)
            }
        }
        persistPlaybackState()
    }

    /**
     * Drag-reorder for the play queue. Moves the item at [fromIndex] to
     * [toIndex] while keeping the currently-playing track's pointer stable
     * (we resolve the new index AFTER the mutation by id, so playback isn't
     * disrupted even when the user moves the playing track itself).
     */
    fun reorderQueue(fromIndex: Int, toIndex: Int) {
        val current = _playQueue.value.toMutableList()
        if (fromIndex !in current.indices || toIndex !in current.indices || fromIndex == toIndex) return
        val slots = _playQueueSlotIds.value.toMutableList()
        // Capture the SLOT id of "now playing" before we mutate. Resolving by
        // track id would jump the pointer to a duplicate's first occurrence;
        // the slot id is unique per position so the pointer follows the exact
        // playing row even when the queue contains duplicates.
        val playingSlot = slots.getOrNull(queueIndex)
        val moved = current.removeAt(fromIndex)
        current.add(toIndex, moved)
        _playQueue.value = current
        if (fromIndex in slots.indices && toIndex in slots.indices) {
            val movedSlot = slots.removeAt(fromIndex)
            slots.add(toIndex, movedSlot)
            _playQueueSlotIds.value = slots
        }
        if (playingSlot != null) {
            val newIdx = _playQueueSlotIds.value.indexOfFirst { it == playingSlot }
            if (newIdx >= 0) queueIndex = newIdx
        }
        persistPlaybackState()
    }

    /**
     * Drag-reorder for the liked-tracks list. Mutates the local Room order
     * via [MusicRepository.reorderLiked]; the Flow re-emits and the UI updates.
     */
    fun reorderLiked(fromIndex: Int, toIndex: Int) {
        val current = savedTracks.value.toMutableList()
        if (fromIndex !in current.indices || toIndex !in current.indices || fromIndex == toIndex) return
        val moved = current.removeAt(fromIndex)
        current.add(toIndex, moved)
        val ids = current.mapNotNull { it.id }
        viewModelScope.launch {
            try {
                repository.reorderLiked(ids)
            } catch (e: Exception) {
                logger.w("MusicViewModel", "reorderLiked failed", e)
                _errorMessage.value = "Не удалось переупорядочить: ${e.localizedMessage}"
            }
        }
    }

    /**
     * Drag-reorder for the library. Writes positions locally first (instant
     * UI feedback) then mirrors to VK in the background via audio.reorder.
     */
    fun reorderLibrary(fromIndex: Int, toIndex: Int) {
        val current = libraryTracks.value.toMutableList()
        if (fromIndex !in current.indices || toIndex !in current.indices || fromIndex == toIndex) return
        val moved = current.removeAt(fromIndex)
        current.add(toIndex, moved)
        val ids = current.mapNotNull { it.id }
        viewModelScope.launch {
            try {
                repository.reorderLibrary(ids, movedTrackId = moved.id)
            } catch (e: Exception) {
                logger.w("MusicViewModel", "reorderLibrary failed", e)
                _errorMessage.value = "Не удалось переупорядочить: ${e.localizedMessage}"
            }
        }
    }

    /**
     * Drag-reorder for a playlist's tracks. Local-only — VK doesn't expose
     * an "audio.reorderInPlaylist" RPC in the API surface we use, so this
     * survives reboots but doesn't propagate to vk.com.
     */
    fun reorderPlaylistTracks(playlistId: String, fromIndex: Int, toIndex: Int) {
        val current = playlistTracks.value.toMutableList()
        if (fromIndex !in current.indices || toIndex !in current.indices || fromIndex == toIndex) return
        val moved = current.removeAt(fromIndex)
        current.add(toIndex, moved)
        val ids = current.mapNotNull { it.id }
        viewModelScope.launch {
            try {
                repository.reorderPlaylistTracks(playlistId, ids)
            } catch (e: Exception) {
                logger.w("MusicViewModel", "reorderPlaylistTracks failed", e)
                _errorMessage.value = "Не удалось переупорядочить: ${e.localizedMessage}"
            }
        }
    }

    /** Jump to a specific position in the user-built queue and start playing. */
    fun playFromQueue(index: Int) {
        val q = _playQueue.value
        if (index !in q.indices) return
        // Pass the exact slot — the queue may contain the same id twice, so
        // resolving by id (indexOfFirst) would jump to the wrong occurrence.
        playTrack(q[index], queue = q, targetIndex = index)
    }

    /**
     * @param targetIndex when non-null, the exact queue slot to make current.
     *   Required for next/previous/jump because the queue can hold the same
     *   track id more than once; resolving by id would collapse every
     *   duplicate onto its first occurrence (breaks highlight + next/prev math).
     */
    fun playTrack(
        track: TrackObject,
        queue: List<TrackObject>? = null,
        targetIndex: Int? = null,
        // LAN handoff / follow mode start mid-track and may start paused.
        startPositionMs: Long = 0L,
        playWhenReady: Boolean = true
    ) {
        // Cancel any in-flight play coroutine — guarantees the most recent tap wins
        // and prevents a stale stream-URL fetch from overwriting the current track.
        playJob?.cancel()
        playJob = viewModelScope.launch {
            val trackId = track.id
            if (trackId == null) {
                _errorMessage.value = "Ошибка: у трека отсутствует ID"
                return@launch
            }

            // Update queue context. Mutation is confined to this main-dispatched
            // coroutine, so playQueueList/queueIndex stay coherent without locks.
            // K-16: slot resolution lives in QueueIndexResolver (pure + tested):
            // an explicit targetIndex always wins over id-resolution, so
            // duplicate ids in the queue never collapse onto the first
            // occurrence (wrong highlight / next-prev math).
            when {
                queue != null -> {
                    // New queue context from a screen — fresh slot ids.
                    setQueueTracks(queue)
                    // Prefer the explicit slot; fall back to id-resolution only
                    // for taps coming from a non-queue list (Library/Liked/etc).
                    queueIndex = QueueIndexResolver.resolve(
                        newQueueIds = queue.map { it.id },
                        currentQueueIds = emptyList(),
                        trackId = trackId,
                        targetIndex = targetIndex
                    ) ?: 0
                }
                playQueueList.isEmpty() -> {
                    setQueueTracks(listOf(track))
                    queueIndex = 0
                }
                else -> {
                    // Explicit slot into the current queue (next/prev/jump), or
                    // id-resolution for taps from non-queue lists; a track not
                    // in the queue keeps the current pointer.
                    QueueIndexResolver.resolve(
                        newQueueIds = null,
                        currentQueueIds = playQueueList.map { it.id },
                        trackId = trackId,
                        targetIndex = targetIndex
                    )?.let { queueIndex = it }
                }
            }

            _isLoading.value = true
            // NOTE: do NOT set _currentTrack here. Committing the new track's
            // metadata/cover before setMediaItem caused "new art/title over the
            // still-playing previous audio" if resolution was slow or failed.
            // _isLoading already gives immediate UI feedback; _currentTrack is
            // committed right before setMediaItem below.
            try {
                // Prefer a fully-cached local file. Otherwise, prefer the
                // streamUrl we already have on disk (recorded by the last
                // refreshLibrary) — VK signs HLS master URLs with their own
                // expiry that is independent of the access_token, so this URL
                // often works even when the token has expired and we can't
                // call audio.getById. Only fall back to a fresh
                // (token-gated) audio.getById if we have no usable on-disk URL.
                val cachedEntity = trackDao.getTrackById(trackId)
                val cachedFile = cachedEntity?.localFilePath
                // Resolve the on-disk file ONLY from the row's recorded path, and
                // require it to be a real, non-trivial file. The old "probe any
                // _audio/<id>.<ext> with size>0" rule played half-downloaded .ts
                // and broken remux files — the root of the "битый трек / играет
                // предыдущий" reports. No path or invalid file → treat as not
                // cached and resolve a fresh stream URL.
                val onDiskFile: java.io.File? = cachedFile
                    ?.takeIf { it.isNotBlank() && !it.startsWith("http") && !it.startsWith("cache://") }
                    ?.let { java.io.File(it.removePrefix("file://")) }
                    ?.takeIf { it.exists() && it.length() >= 16 * 1024L }

                val playbackUri = when {
                    onDiskFile != null -> "file://${onDiskFile.absolutePath}"
                    else -> {
                        // No usable on-disk file. If offline, don't feed ExoPlayer
                        // an HTTP URL — it'd stall in STATE_BUFFERING forever.
                        if (!networkAvailability.isOnline()) {
                            _errorMessage.value = "Нет сети — этот трек не закэширован"
                            _isLoading.value = false
                            return@launch
                        }
                        // If the row CLAIMED cached but the file is gone/broken,
                        // fix the lie and re-queue a download in the background.
                        if (cachedEntity?.isCached == true) {
                            runCatching { trackDao.markUncached(trackId) }
                            launch {
                                runCatching {
                                    downloadManager.enqueueTrack(track)
                                    downloadManager.startProcessing()
                                }
                            }
                        }
                        try {
                            repository.getStreamUrl(trackId)
                        } catch (e: CancellationException) {
                            // A newer tap cancelled this job mid-resolve. Do NOT
                            // fall through to the stored-URL fallback here: the
                            // rest of this coroutine would keep running (no more
                            // suspension points) and its setMediaItem would
                            // overwrite the track the user just switched to.
                            throw e
                        } catch (e: Exception) {
                            logger.w("MusicViewModel", "playTrack: getStreamUrl failed, using stored URL", e)
                            cachedEntity?.streamUrl?.takeIf { it.isNotBlank() }
                                ?: track.streamUrl
                                ?: throw e
                        }
                    }
                }
                val updatedTrack = track.copy(streamUrl = playbackUri)

                val metadata = MediaMetadata.Builder()
                    .setTitle(updatedTrack.title ?: "Unknown Track")
                    .setArtist(updatedTrack.artist ?: "Unknown Artist")
                    .also { b ->
                        artworkUriFor(updatedTrack)?.let { b.setArtworkUri(it) }
                    }
                    .build()

                val isHls = playbackUri.contains(".m3u8", ignoreCase = true)
                val mediaItem = MediaItem.Builder()
                    .setMediaId(updatedTrack.id!!)
                    .setUri(playbackUri)
                    // Custom cache key only for progressive: HLS segments are
                    // already cached by their own (stable) URLs by Media3, and
                    // the HLS path forbids a master-level custom key. For
                    // progressive (mp3) the URL itself rotates per signed call
                    // so we need a stable key on the MediaItem for cache hits.
                    .also { b ->
                        if (!isHls) b.setCustomCacheKey(updatedTrack.id)
                        if (isHls) b.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                    }
                    .setMediaMetadata(metadata)
                    .build()

                _currentTrack.value = updatedTrack

                mediaController?.let {
                    it.setMediaItem(mediaItem, startPositionMs.coerceAtLeast(0L))
                    it.prepare()
                    if (playWhenReady) it.play() else it.pause()
                }
                // EQ resolves per-track override → active profile → flat.
                // Applied right before / during prepare so the very first
                // audio frames already pass through the right curve.
                applyEqFor(updatedTrack.id)
                persistPlaybackState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Stop the previous item so a failed switch never leaves stale
                // audio playing under the new track's metadata.
                runCatching { mediaController?.stop() }
                _errorMessage.value = "Ошибка воспроизведения: ${e.localizedMessage}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * Snapshot what's currently playing so the next process can pick up where
     * we left off. Cheap (one async SharedPreferences write) so we call it on
     * every track change and every queue mutation.
     */
    private fun persistPlaybackState() {
        val track = _currentTrack.value
        val trackId = track?.id ?: ""
        // K-18: a queue without a loaded track must survive too (queue built,
        // nothing playing — the old `?: return` dropped it on restart).
        if (trackId.isEmpty() && _playQueue.value.isEmpty()) return
        val mc = mediaController
        // K-18: record a position only when it belongs to THIS track — a
        // foreign media item's position is not our progress.
        val positionMs =
            if (mc != null && trackId.isNotEmpty() && mc.currentMediaItem?.mediaId == trackId) {
                mc.currentPosition
            } else {
                0L
            }
        playbackStateStore.save(
            PlaybackStateStore.Snapshot(
                trackId = trackId,
                positionMs = positionMs,
                queueTrackIds = _playQueue.value.mapNotNull { it.id },
                queueIndex = _queueIndex.value,
                repeatMode = _repeatMode.value,
                shuffleEnabled = _shuffleEnabled.value
            )
        )
    }

    private enum class AdvanceReason { MANUAL_NEXT, AUTO_END }

    /**
     * Picks the next track. Called from [Player.Listener.onPlaybackStateChanged]
     * which fires on the player's internal thread, so we dispatch back to
     * viewModelScope (Main) to keep [playQueueList]/[queueIndex] mutations
     * confined to a single thread.
     */
    private fun advanceQueue(reason: AdvanceReason) {
        viewModelScope.launch {
            val mc = mediaController ?: return@launch
            if (playQueueList.isEmpty() || queueIndex < 0) return@launch

            // Repeat state comes from _repeatMode (our flow), NOT mc.repeatMode
            // — the player is always kept at REPEAT_MODE_OFF so it ends the
            // current track and lets us decide what to do next. See [cycleRepeat].
            val rm = _repeatMode.value

            if (reason == AdvanceReason.AUTO_END && rm == Player.REPEAT_MODE_ONE) {
                playTrack(playQueueList[queueIndex], targetIndex = queueIndex)
                return@launch
            }

            val nextIndex = when {
                mc.shuffleModeEnabled && playQueueList.size > 1 -> {
                    // K-38 / HeadlessQueueLogic.nextIndex parity: bounded
                    // rejection sampling — at most `size` attempts, then a
                    // deterministic non-current slot.
                    var n = queueIndex
                    for (i in 0 until playQueueList.size) {
                        n = playQueueList.indices.random()
                        if (n != queueIndex) break
                    }
                    if (n == queueIndex) (queueIndex + 1) % playQueueList.size else n
                }
                queueIndex + 1 < playQueueList.size -> queueIndex + 1
                rm == Player.REPEAT_MODE_ALL -> 0
                // Single-track queue with repeat=ONE on MANUAL_NEXT: user
                // explicitly tapped next, so honour ONE by restarting.
                rm == Player.REPEAT_MODE_ONE && playQueueList.size == 1 -> 0
                else -> -1
            }
            if (nextIndex < 0) {
                // End of queue with repeat=OFF.
                when (reason) {
                    AdvanceReason.AUTO_END -> {
                        // Player is parked in STATE_ENDED — pause + rewind so the
                        // notification doesn't show "playing" of a frozen track
                        // and the user can tap play to start the queue over.
                        mc.seekTo(0)
                        mc.pause()
                    }
                    AdvanceReason.MANUAL_NEXT -> {
                        _infoMessage.value = "Конец очереди"
                    }
                }
                return@launch
            }
            playTrack(playQueueList[nextIndex], targetIndex = nextIndex)
        }
    }

    fun saveTrack(track: TrackObject) {
        viewModelScope.launch {
            try {
                repository.saveTrack(track)
            } catch (e: Exception) {
                _errorMessage.value = "Ошибка сохранения: ${e.localizedMessage}"
            }
        }
    }

    fun unlikeTrack(track: TrackObject) {
        val trackId = track.id ?: return
        viewModelScope.launch {
            try {
                repository.deleteTrack(trackId)
            } catch (e: Exception) {
                _errorMessage.value = "Ошибка удаления: ${e.localizedMessage}"
            }
        }
    }

    /** All locally-liked tracks (DB-backed via repository.getSavedTracks). */
    val savedTracks: StateFlow<List<TrackObject>> =
        repository.getSavedTracks()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptyList()
            )

    /** Set of track IDs the user has liked, for quick membership checks in lists. */
    val savedTrackIds: StateFlow<Set<String>> =
        savedTracks
            .map { tracks -> tracks.mapNotNull { it.id }.toSet() }
            .flowOn(Dispatchers.Default)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptySet()
            )

    fun toggleLike(track: TrackObject) {
        val id = track.id ?: return
        if (savedTrackIds.value.contains(id)) {
            unlikeTrack(track)
        } else {
            saveTrack(track)
        }
    }

    // ── Offline cache API ─────────────────────────────────────────────────────

    /**
     * Exposes download progress: total queued, completed, failed, and the track
     * currently being downloaded. Backed by [DownloadManager.progressFlow].
     */
    val downloadProgress: StateFlow<DownloadProgress> =
        downloadManager.progressFlow
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = DownloadProgress(0, 0, 0)
            )

    /**
     * All tracks currently marked cached, as full objects — backs the
     * "Кэш" browser (offline audio list + live search). Mapping runs off Main
     * because this re-fires on every `tracks` write (each finished download).
     */
    val cachedTracks: StateFlow<List<TrackObject>> =
        trackDao.getCachedTracks()
            .map { list -> list.map { it.toTrackObjectPublic() } }
            .flowOn(Dispatchers.Default)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptyList()
            )

    /**
     * Set of track IDs that are fully cached on disk. UI can use this to show
     * a "cached" indicator on track cards.
     */
    val cachedTrackIds: StateFlow<Set<String>> =
        trackDao.getCachedTrackIdsFlow()
            .map { ids -> ids.toSet() }
            // Set-building runs off Main: this flow re-fires on EVERY `tracks`
            // write (each finished download, every metadata upsert), and doing
            // the mapping on the UI thread was a steady source of dropped
            // frames while scrolling with an active download queue.
            .flowOn(Dispatchers.Default)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptySet()
            )

    /**
     * Set of track IDs that are currently queued or actively downloading. Used
     * by [TrackCard] to show the per-track "downloading" state (sync icon)
     * separately from the "cached" state (cloud-done icon).
     */
    val downloadingTrackIds: StateFlow<Set<String>> =
        downloadManager.queuedTrackIdsFlow
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptySet()
            )

    /**
     * Toggle cache state for a single track:
     *  - if currently cached → drop the cached file and clear the flag
     *  - otherwise → enqueue for download (deduped against the queue + DB)
     *
     * The user invokes this via the cloud icon on each [TrackCard]; it is
     * intentionally independent of the heart icon (like).
     */
    fun toggleCache(track: TrackObject) {
        val id = track.id ?: return
        // Local files are always "cached" by definition — there's nothing to
        // download from VK, and clearing the flag would orphan the user's
        // imported audio.
        if (id.startsWith("local:")) {
            _infoMessage.value = "Локальный файл, кэш не требуется"
            return
        }
        viewModelScope.launch {
            if (cachedTrackIds.value.contains(id)) {
                repository.removeFromCache(id)
            } else {
                checkStorageForCaching()
                downloadManager.enqueueTrack(track)
                downloadManager.startProcessing()
            }
        }
    }

    /** Queue a single track for offline caching and start the download processor. */
    fun cacheTrack(track: TrackObject) {
        viewModelScope.launch {
            downloadManager.enqueueTrack(track)
            downloadManager.startProcessing()
        }
    }

    /** Queue the entire user library for offline caching and start the download processor. */
    fun cacheLibrary() {
        checkStorageForCaching()
        viewModelScope.launch {
            downloadManager.enqueueLibrary()
            downloadManager.startProcessing()
        }
    }

    /**
     * Bulk-cache an explicit track list (e.g. all Liked). Runs the storage
     * permission check ONCE up front (not per-track, so the warning/dialog
     * doesn't fire N times) — closes the gap where the Liked "download all"
     * button routed through per-track cacheTrack and skipped the check.
     */
    fun cacheTracks(tracks: List<TrackObject>) {
        if (tracks.isEmpty()) return
        checkStorageForCaching()
        viewModelScope.launch {
            tracks.forEach { downloadManager.enqueueTrack(it) }
            downloadManager.startProcessing()
        }
    }

    /**
     * Resume an EXISTING pending download queue without enqueuing anything new.
     * This is the top header button's job — a multi-playlist queue that didn't
     * finish in one session is already persisted in Room; this just wakes the
     * processor. Idempotent (startProcessing returns early if already running).
     * Surfaces a hint when there's nothing to resume so the tap gives feedback.
     */
    fun resumeDownloads() {
        viewModelScope.launch {
            val queued = downloadManager.pendingQueueCount()
            if (queued <= 0) {
                _infoMessage.value = "Очередь загрузки пуста"
                return@launch
            }
            downloadManager.startProcessing()
            _infoMessage.value = "Возобновляю загрузку: $queued в очереди"
        }
    }

    /** Queue all tracks in a playlist for offline caching and start the download processor. */
    fun cachePlaylist(playlist: Playlist) {
        checkStorageForCaching()
        viewModelScope.launch {
            downloadManager.enqueuePlaylist(playlist.id)
            downloadManager.startProcessing()
        }
    }

    /**
     * Mass re-cache everything in the user's library + liked + every cached
     * playlist that isn't already on-disk in EMO/_audio. Queues every track
     * through the existing throttled DownloadManager. The auto-migrate hook
     * in DownloadManager.markTrackCached then converts each track into a
     * clean `.m4a` as it lands. Idempotent: tracks already on disk with a
     * non-http localFilePath are skipped by enqueueTrack's own dedup.
     */
    /**
     * One-shot auto-detect: any track that is flagged `isCached=true` but
     * whose `localFilePath` still points at an http(s) URL (= bytes weren't
     * fully captured in SimpleCache, so v8 migration couldn't remux them) is
     * automatically re-queued through the existing DownloadManager. As each
     * one completes, DownloadManager calls migrateOneTrack which produces
     * the .m4a in /sdcard/EMO/_audio/. Guarded by SharedPreferences so the
     * one-shot doesn't fire on every cold start.
     */
    fun autoQueueIncompleteOnce() {
        viewModelScope.launch {
            val prefs = context.getSharedPreferences("auto_recache", Context.MODE_PRIVATE)
            // v2 — v1 happened to scoop up ~15k pseudo-tracks that CacheRecovery
            // inserted with HLS segment URLs as their id (every SimpleCache key
            // got a TrackEntity). Now we filter those out, and proactively scrub
            // them from the DB so they stop polluting future scans.
            if (prefs.getBoolean("auto_recache_v4_done", false)) return@launch
            // Note: url-id garbage rows in tracks AND their junction-table
            // orphans are scrubbed by `StorageMigration.repairCorruptionOnce`
            // at App.onCreate. autoQueueIncompleteOnce no longer needs to
            // own that cleanup — keeping it here would race with repair if
            // both run on the same cold start.
            val incomplete = try {
                trackDao.getCachedTracksSync().filter { t ->
                    val lp = t.localFilePath
                    !t.id.startsWith("local:") &&
                    !t.id.startsWith("http") &&
                    (lp.isNullOrBlank() || lp.startsWith("http") || lp.startsWith("cache://"))
                }
            } catch (e: Exception) {
                logger.w("MusicViewModel", "autoQueueIncompleteOnce: snapshot failed", e); emptyList()
            }
            if (incomplete.isEmpty()) {
                prefs.edit().putBoolean("auto_recache_v4_done", true).apply()
                return@launch
            }
            logger.i("MusicViewModel", "autoQueueIncompleteOnce: queuing ${incomplete.size} incomplete tracks")
            // Convert TrackEntity → TrackObject for enqueueTrack. The DAO row
            // already has every field we need to drive a download.
            for (t in incomplete) {
                val obj = com.katplus.app.data.remote.model.TrackObject(
                    id = t.id,
                    title = t.title,
                    artist = t.artist,
                    duration = t.duration,
                    coverUrl = t.coverUrl,
                    streamUrl = t.streamUrl
                )
                downloadManager.enqueueTrack(obj)
            }
            downloadManager.startProcessing()
            _infoMessage.value = "Авто-очередь: ${incomplete.size} треков на скачивание"
            prefs.edit().putBoolean("auto_recache_v4_done", true).apply()
        }
    }

    fun cacheEverything() {
        checkStorageForCaching()
        viewModelScope.launch {
            val library = try { repository.getCachedLibrary() } catch (e: Exception) {
                logger.w("MusicViewModel", "cacheEverything: library snapshot failed", e); emptyList()
            }
            val liked = try { repository.getSavedTracks().first() } catch (e: Exception) {
                logger.w("MusicViewModel", "cacheEverything: liked snapshot failed", e); emptyList()
            }
            val playlistList = try { repository.getCachedPlaylists() } catch (e: Exception) {
                logger.w("MusicViewModel", "cacheEverything: playlists snapshot failed", e); emptyList()
            }
            val seen = HashSet<String>(library.size + liked.size + 256)
            for (t in library) {
                val id = t.id ?: continue
                if (seen.add(id)) downloadManager.enqueueTrack(t)
            }
            for (t in liked) {
                val id = t.id ?: continue
                if (seen.add(id)) downloadManager.enqueueTrack(t)
            }
            for (p in playlistList) {
                val tracks = try { repository.getPlaylistTracksById(p.id) } catch (e: Exception) {
                    logger.w("MusicViewModel", "cacheEverything: tracks for '${p.name}' failed", e); emptyList()
                }
                for (t in tracks) {
                    val id = t.id ?: continue
                    if (seen.add(id)) downloadManager.enqueueTrack(t)
                }
            }
            downloadManager.startProcessing()
            _infoMessage.value = "В очереди: ${seen.size} трек(ов)"
        }
    }

    /**
     * Bulk-cache: queue all tracks across multiple playlists in one shot. The
     * download processor only runs concurrency=1 internally, so even if the
     * user picks 30 playlists this just lengthens the queue — it does not blow
     * up VK's rate limit. Each enqueuePlaylist call ensures playlist tracks
     * are loaded (uses the cached set if present).
     */
    fun cachePlaylists(playlists: List<Playlist>) {
        if (playlists.isEmpty()) return
        checkStorageForCaching()
        viewModelScope.launch {
            playlists.forEach { downloadManager.enqueuePlaylist(it.id) }
            downloadManager.startProcessing()
            _infoMessage.value = "В очередь поставлено ${playlists.size} плейлист(ов)"
        }
    }

    /**
     * Delete one or more playlists via VK `audio.deletePlaylist`. For followed
     * playlists this unsubscribes (deletes the user's own follower-copy).
     * Refreshes the local list on success so the UI reflects the new state.
     */
    fun deletePlaylists(playlists: List<Playlist>) {
        if (playlists.isEmpty()) return
        viewModelScope.launch {
            var deleted = 0
            for (p in playlists) {
                val ok = try {
                    repository.deletePlaylist(p.ownerId, p.id)
                } catch (e: Exception) {
                    logger.w("MusicViewModel", "deletePlaylist failed for ${p.id}", e)
                    false
                }
                if (ok) deleted++
            }
            // Re-fetch from VK so any rows we couldn't delete locally come
            // back, and successfully-deleted ones stay gone.
            runCatching { repository.getPlaylists() }
            _infoMessage.value = when {
                deleted == playlists.size -> "Удалено ${deleted} плейлист(ов)"
                deleted > 0 -> "Удалено ${deleted} из ${playlists.size}; остальные не получилось"
                else -> "Не удалось удалить плейлисты"
            }
        }
    }

    /**
     * Create an empty playlist on VK and show it in the Playlists tab.
     *
     * The repository already writes the new row into the local cache, so the
     * list updates from the Room flow before the follow-up getPlaylists sweep
     * lands. That refresh is still fired so the row picks up VK's own
     * position/cover once the server has settled.
     */
    fun createPlaylist(name: String) {
        val title = name.trim()
        if (title.isBlank()) return
        viewModelScope.launch {
            val created = try {
                repository.createPlaylist(title)
            } catch (e: Exception) {
                logger.w("MusicViewModel", "createPlaylist failed for \"$title\"", e)
                null
            }
            if (created == null) {
                _errorMessage.value = "Не удалось создать плейлист"
                return@launch
            }
            _infoMessage.value = "Плейлист создан: ${created.name}"
            runCatching { repository.getPlaylists() }
        }
    }

    /** Cancel all pending and in-flight downloads and clear the download queue. */
    fun cancelDownloads() {
        viewModelScope.launch {
            downloadManager.cancelAll()
        }
    }

    /** Reactive "download pool is running" flag — drives the pause/resume toggle. */
    val downloadProcessing: StateFlow<Boolean> = downloadManager.isProcessingFlow

    /** Pause downloads but KEEP the queue (rows stay; resume continues them). */
    fun pauseDownloads() {
        viewModelScope.launch {
            downloadManager.pauseDownloads()
            _infoMessage.value = "Загрузка на паузе"
        }
    }

    /** Clear the ENTIRE download queue (pending + in-flight). Does not delete cached files. */
    fun clearDownloadQueue() {
        viewModelScope.launch {
            downloadManager.cancelAll()
            _infoMessage.value = "Очередь загрузок очищена"
        }
    }

    // ── DownloadsScreen state ────────────────────────────────────────────────
    // Full queue snapshot for the dedicated DownloadsScreen. Different shape
    // from [downloadProgress] (counters only) and [downloadingTrackIds]
    // (per-track badge in TrackCard); this one carries the full row metadata
    // so the screen can render status, retryCount, errorMessage etc.
    val downloadQueueItems: StateFlow<List<DownloadQueueEntity>> =
        downloadQueueDao.getAllDownloads()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptyList()
            )

    /**
     * Artwork Uri for the lock-screen / notification metadata. Prefers a
     * user-set custom cover (an absolute file path → file:// Uri so Media3's
     * notification loader can read it) and falls back to the VK cover URL.
     */
    private fun artworkUriFor(track: TrackObject): android.net.Uri? {
        track.customCoverPath?.takeIf { it.isNotBlank() }?.let { path ->
            return android.net.Uri.fromFile(java.io.File(path))
        }
        // Remote covers carry the track id in the fragment so the session's
        // CoilBitmapLoader can hit the stable "vkart:<id>" disk entry — that's
        // what keeps the notification artwork working offline after VK
        // rotates the signed URL.
        return track.coverUrl?.takeIf { it.isNotBlank() }?.let {
            com.katplus.app.data.cache.CoverCacheKey.tagArtworkUri(android.net.Uri.parse(it), track.id)
        }
    }

    /** TrackEntity → TrackObject for VM-side flows (cached list, lookups). */
    private fun com.katplus.app.data.local.entity.TrackEntity.toTrackObjectPublic() = TrackObject(
        id = id,
        title = title,
        artist = artist,
        duration = duration,
        coverUrl = coverUrl,
        streamUrl = streamUrl,
        customCoverPath = customCoverPath
    )

    /** Resolve trackId → cached TrackEntity for screen-side title/artist lookup. */
    suspend fun lookupTrack(trackId: String): TrackObject? {
        val entity = trackDao.getTrackById(trackId) ?: return null
        return TrackObject(
            id = entity.id,
            title = entity.title,
            artist = entity.artist,
            duration = entity.duration,
            coverUrl = entity.coverUrl,
            streamUrl = entity.streamUrl,
            customCoverPath = entity.customCoverPath
        )
    }

    /**
     * Reset a FAILED row back to QUEUED + retryCount=0 and kick the processor.
     * The "Повторить" button in DownloadsScreen calls this — gives the user
     * an explicit override for the auto-backoff logic in DownloadManager.
     */
    fun retryFailedDownload(trackId: String) {
        viewModelScope.launch {
            val entity = downloadQueueDao.getDownloadById(trackId) ?: return@launch
            downloadQueueDao.update(
                entity.copy(
                    status = DownloadStatus.QUEUED,
                    nextAttemptAt = null,
                    retryCount = 0,
                    errorMessage = null
                )
            )
            downloadManager.startProcessing()
        }
    }

    /** Drop all COMPLETED rows from the queue so the screen list stays focused on actionable items. */
    fun clearCompletedDownloads() {
        viewModelScope.launch {
            downloadQueueDao.clearCompleted()
        }
    }

    /** "Убрать все ошибки" — delete every FAILED row from the queue. */
    fun clearFailedDownloads() {
        viewModelScope.launch {
            downloadQueueDao.clearFailed()
            downloadManager.refreshProgressNow()
            _infoMessage.value = "Ошибки убраны из очереди"
        }
    }

    /** "Перезапустить все ошибки" — re-queue every FAILED row and resume processing. */
    fun retryAllFailedDownloads() {
        viewModelScope.launch {
            val n = downloadQueueDao.requeueAllFailed()
            downloadManager.refreshProgressNow()
            if (n > 0) {
                downloadManager.startProcessing()
                _infoMessage.value = "Перезапущено ошибок: $n"
            } else {
                _infoMessage.value = "Нет ошибок для перезапуска"
            }
        }
    }

    init {
        setupMediaController()
        viewModelScope.launch {
            PlaybackErrorManager.errorFlow.collect { message ->
                _errorMessage.value = message
            }
        }
        // Warm playlist covers into Coil's disk cache under stable identity
        // keys whenever the Room-backed list changes, so the playlists tab
        // shows artwork offline even if it was never opened while online.
        // distinctUntilChanged keeps this from re-enqueueing on unrelated
        // emissions; a disk-cache hit skips the network entirely.
        viewModelScope.launch {
            repository.observePlaylists()
                .map { pls ->
                    pls.mapNotNull { p ->
                        p.coverUrl?.takeIf { it.startsWith("http", ignoreCase = true) }
                            ?.let { p.id to it }
                    }
                }
                .distinctUntilChanged()
                .collect { covers ->
                    covers.forEach { (id, url) ->
                        coil.Coil.imageLoader(context).enqueue(
                            coil.request.ImageRequest.Builder(context)
                                .data(url)
                                .size(288)
                                .diskCacheKey(com.katplus.app.data.cache.CoverCacheKey.playlist(id))
                                .memoryCachePolicy(coil.request.CachePolicy.DISABLED)
                                .build()
                        )
                    }
                }
        }
        viewModelScope.launch {
            _searchQuery
                .map { it.trim() }
                .debounce(300)
                .distinctUntilChanged()
                .collect { query -> startSearch(query) }
        }
    }

    // ── Search: tabs, ordering, paging ────────────────────────────────────────

    /**
     * (Re)runs the search for [query] with the current tab/sort settings.
     * Every in-flight search request is cancelled first: a slow response for
     * an earlier keystroke must never land on top of the newer query's results
     * (the old sequential collector could make the user wait for — and briefly
     * see — each stale query in turn).
     */
    private fun startSearch(query: String) {
        searchJob?.cancel()
        searchMoreJob?.cancel()
        artistsTabJob?.cancel()
        playlistsTabJob?.cancel()
        artistsTabLoadedFor = null
        playlistsTabLoadedFor = null
        val base = _searchState.value
        if (query.isBlank()) {
            _searchState.value = SearchUiState(tab = base.tab, sort = base.sort, performerOnly = base.performerOnly)
            return
        }
        _searchState.value = SearchUiState(
            query = query,
            tab = base.tab,
            sort = base.sort,
            performerOnly = base.performerOnly,
            tracksLoading = true
        )
        searchJob = viewModelScope.launch {
            try {
                val bundle = repository.searchAll(query, base.sort, base.performerOnly)
                // A superseded search must not write: blocking OkHttp calls
                // don't observe cancel(), so check once the answer is back.
                ensureActive()
                val tracks = bundle.tracks.tracks.distinctBy { it.id }
                _searchState.update {
                    it.copy(
                        tracks = tracks,
                        tracksCursor = bundle.tracks.next,
                        tracksLoading = false,
                        tracksFailed = bundle.tracks.failed && tracks.isEmpty(),
                        // Merge, catalog order first: the dedicated tab search
                        // may already have landed while this page was loading.
                        artists = (bundle.artists + it.artists).distinctBy { a -> a.id },
                        playlists = (bundle.playlists + it.playlists).distinctBy { p -> "${p.ownerId}_${p.id}" }
                    )
                }
                ensureSearchTabLoaded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w("MusicViewModel", "search failed for \"$query\"", e)
                _searchState.update { it.copy(tracksLoading = false, tracksFailed = true) }
            }
        }
    }

    fun setSearchTab(tab: SearchTab) {
        if (_searchState.value.tab == tab) return
        _searchState.update { it.copy(tab = tab) }
        ensureSearchTabLoaded()
    }

    /** Changing the ordering only re-fetches tracks; artists/playlists don't depend on it. */
    fun setSearchSort(sort: TrackSearchSort) {
        if (_searchState.value.sort == sort) return
        _searchState.update { it.copy(sort = sort) }
        reloadSearchTracks()
    }

    fun setSearchPerformerOnly(enabled: Boolean) {
        if (_searchState.value.performerOnly == enabled) return
        _searchState.update { it.copy(performerOnly = enabled) }
        reloadSearchTracks()
    }

    /** Search tracks BY an artist name (fallback when a track has no VK artist card). */
    fun searchByArtistName(name: String) {
        val q = name.trim()
        if (q.isEmpty()) return
        _searchState.update { it.copy(tab = SearchTab.TRACKS, performerOnly = true) }
        if (_searchQuery.value.trim() == q) {
            // Same text: the debounced collector won't fire again, so the new
            // performer-only flag has to be applied here.
            startSearch(q)
        } else {
            _searchQuery.value = q
        }
    }

    /**
     * "Повторить" after the FIRST page of a search failed. Re-setting the same
     * query or sort can't do it: both are deduplicated (distinctUntilChanged /
     * the equality early-returns above), so the retry needs its own entry.
     */
    fun retrySearch() {
        val s = _searchState.value
        if (s.query.isBlank() || s.tracksLoading) return
        startSearch(s.query)
    }

    private fun reloadSearchTracks() {
        val s = _searchState.value
        if (s.query.isBlank()) return
        searchJob?.cancel()
        searchMoreJob?.cancel()
        // tracksLoadingMore reset too: the load-more job cancelled above would
        // otherwise leave it stuck true and block paging of the new list.
        _searchState.update {
            it.copy(tracks = emptyList(), tracksCursor = null, tracksLoading = true,
                tracksLoadingMore = false, tracksFailed = false)
        }
        searchJob = viewModelScope.launch {
            try {
                val page = if (s.sort == TrackSearchSort.VK && !s.performerOnly) {
                    repository.searchAll(s.query, s.sort, s.performerOnly).tracks
                } else {
                    repository.searchTracksMore(s.query, s.sort, s.performerOnly, SearchCursor.Offset(0))
                }
                ensureActive()
                val tracks = page.tracks.distinctBy { it.id }
                _searchState.update {
                    it.copy(
                        tracks = tracks,
                        tracksCursor = page.next,
                        tracksLoading = false,
                        tracksFailed = page.failed && tracks.isEmpty()
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w("MusicViewModel", "search reload failed", e)
                _searchState.update { it.copy(tracksLoading = false, tracksFailed = true) }
            }
        }
    }

    /**
     * Next page of track results. Called by the list when it nears its end and
     * by the "Ещё" retry button. Pages that only repeat tracks already shown
     * (catalog order and audio.search overlap) are skipped transparently, up
     * to a few in a row, so the list doesn't look finished while more exists.
     */
    fun loadMoreSearchTracks() {
        val s = _searchState.value
        val cursor = s.tracksCursor ?: return
        if (s.tracksLoading || s.tracksLoadingMore || searchMoreJob?.isActive == true) return
        _searchState.update { it.copy(tracksLoadingMore = true, tracksFailed = false) }
        searchMoreJob = viewModelScope.launch {
            var next: SearchCursor? = cursor
            var failed = false
            val seen = s.tracks.mapNotNullTo(HashSet()) { it.id }
            val added = mutableListOf<TrackObject>()
            try {
                var attempts = 0
                while (next != null && added.isEmpty() && attempts < 4) {
                    attempts++
                    val page = repository.searchTracksMore(s.query, s.sort, s.performerOnly, next)
                    ensureActive()
                    if (page.failed) {
                        failed = true
                        // Adopt the cursor the repository hands back: a failed
                        // catalog page answers with the audio.search cursor so
                        // "Повторить" doesn't retry a dead catalog cursor forever.
                        next = page.next ?: next
                        break
                    }
                    page.tracks.filterTo(added) { it.id != null && seen.add(it.id) }
                    next = page.next
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w("MusicViewModel", "search load-more failed", e)
                failed = true
            }
            _searchState.update {
                if (it.query != s.query) it
                else it.copy(
                    tracks = it.tracks + added,
                    tracksCursor = next,
                    tracksLoadingMore = false,
                    tracksFailed = failed
                )
            }
        }
    }

    /**
     * The catalog search only surfaces a handful of artists/playlists. The
     * first time the user opens one of those tabs for a query, run the
     * dedicated search for that kind and merge it in (catalog order first).
     * Lazy on purpose: most searches never leave the Tracks tab.
     */
    private fun ensureSearchTabLoaded() {
        val s = _searchState.value
        if (s.query.isBlank()) return
        when (s.tab) {
            SearchTab.TRACKS -> return
            SearchTab.ARTISTS -> if (artistsTabLoadedFor != s.query) loadArtistsTab(s.query)
            SearchTab.PLAYLISTS -> if (playlistsTabLoadedFor != s.query) loadPlaylistsTab(s.query)
        }
    }

    // The two tab loaders are deliberately separate (own job, own flags):
    // each touches only its own tab's state, so neither can cancel the other
    // or reset its spinner. Only startSearch cancels them, for a new query.

    private fun loadArtistsTab(query: String) {
        artistsTabLoadedFor = query
        artistsTabJob?.cancel()
        _searchState.update { it.copy(artistsLoading = true, artistsFailed = false) }
        artistsTabJob = viewModelScope.launch {
            val found = try {
                repository.searchArtists(query).also { ensureActive() }
            } catch (e: CancellationException) {
                // Superseded. A re-run of the SAME query may already own the
                // flags (its job replaced ours); only the owner may reset them.
                if (artistsTabJob === coroutineContext[Job]) {
                    if (artistsTabLoadedFor == query) artistsTabLoadedFor = null
                    _searchState.update { if (it.query == query) it.copy(artistsLoading = false) else it }
                }
                throw e
            } catch (e: Exception) {
                logger.w("MusicViewModel", "artist search failed for \"$query\"", e)
                null
            }
            // Null = the request failed, not "no artists": drop the loaded
            // mark so re-opening the tab (or "Повторить") runs it again.
            if (found == null && artistsTabLoadedFor == query) artistsTabLoadedFor = null
            _searchState.update {
                if (it.query != query) it
                else it.copy(
                    artists = found?.let { f -> (it.artists + f).distinctBy { a -> a.id } } ?: it.artists,
                    artistsLoading = false,
                    artistsFailed = found == null
                )
            }
        }
    }

    private fun loadPlaylistsTab(query: String) {
        playlistsTabLoadedFor = query
        playlistsTabJob?.cancel()
        _searchState.update { it.copy(playlistsLoading = true, playlistsFailed = false) }
        playlistsTabJob = viewModelScope.launch {
            val found = try {
                repository.searchPlaylists(query).also { ensureActive() }
            } catch (e: CancellationException) {
                // See loadArtistsTab.
                if (playlistsTabJob === coroutineContext[Job]) {
                    if (playlistsTabLoadedFor == query) playlistsTabLoadedFor = null
                    _searchState.update { if (it.query == query) it.copy(playlistsLoading = false) else it }
                }
                throw e
            } catch (e: Exception) {
                logger.w("MusicViewModel", "playlist search failed for \"$query\"", e)
                null
            }
            if (found == null && playlistsTabLoadedFor == query) playlistsTabLoadedFor = null
            _searchState.update {
                if (it.query != query) it
                else it.copy(
                    playlists = found?.let { f ->
                        (it.playlists + f).distinctBy { p -> "${p.ownerId}_${p.id}" }
                    } ?: it.playlists,
                    playlistsLoading = false,
                    playlistsFailed = found == null
                )
            }
        }
    }

    // ── Artist page ───────────────────────────────────────────────────────────

    /**
     * Loads (or reuses) the page for [artistId]. [name] is shown while loading
     * — it comes from the navigation argument, so the header isn't blank.
     * Safe to call on every composition of the screen: it's a no-op while a
     * load is running or once a page is held, unless [force].
     */
    fun loadArtist(artistId: String, name: String? = null, force: Boolean = false) {
        val existing = _artistPages.value[artistId]
        if (!force && existing != null && (existing.loading || existing.page != null)) return
        _artistPages.update {
            it.putBounded(artistId, ArtistUiState(name = name ?: existing?.name, loading = true))
        }
        viewModelScope.launch {
            val page = try {
                repository.getArtistPage(artistId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w("MusicViewModel", "loadArtist $artistId failed", e)
                null
            }
            _artistPages.update { map ->
                val prev = map[artistId]
                map.putBounded(
                    artistId,
                    ArtistUiState(
                        name = page?.artist?.name?.takeIf { it.isNotBlank() } ?: prev?.name,
                        loading = false,
                        page = page,
                        error = if (page == null) "Не удалось загрузить исполнителя" else null
                    )
                )
            }
        }
    }

    /** VK artists credited on [track]; empty → caller falls back to [searchByArtistName]. */
    suspend fun resolveTrackArtists(track: TrackObject): List<com.katplus.app.data.repository.VkArtist> =
        try {
            repository.getTrackArtists(track)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w("MusicViewModel", "resolveTrackArtists failed", e)
            emptyList()
        }

    // ── Discovery lists: similar, remote playlist, "show all" ─────────────────
    // Keys are stable per source so a screen re-entered from the back stack
    // (or recreated after process death from its route arguments) finds or
    // rebuilds the same list.

    fun similarKey(trackId: String) = "similar:$trackId"
    fun remotePlaylistKey(ownerId: String, playlistId: String) = "playlist:${ownerId}_$playlistId"
    fun sectionKey(sectionId: String) = "section:$sectionId"
    fun artistTracksKey(artistId: String) = "artist_tracks:$artistId"

    fun ensureSimilar(trackId: String) {
        val key = similarKey(trackId)
        if (!beginDiscovery(key, "Похожие треки")) return
        discoveryJobs[key] = viewModelScope.launch {
            val track = runCatching { repository.getTrackById(trackId) }.getOrNull()
                ?: TrackObject(trackId, null, null, null, null, null)
            val subtitle = listOfNotNull(track.artist, track.title).joinToString(" — ").ifBlank { null }
            // `?: it`, not a fresh state: an evicted entry must stay gone (see finishDiscovery).
            _discoveryLists.update { m -> m[key]?.let { m.putBounded(key, it.copy(subtitle = subtitle)) } ?: m }
            val tracks = try {
                repository.getSimilarTracks(track)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w("MusicViewModel", "getSimilarTracks failed", e)
                null
            }
            // The repository reports a failed request as an empty list, so an
            // empty answer stays retryable instead of being cached as final.
            finishDiscovery(key, tracks = tracks.orEmpty(), failed = tracks.isNullOrEmpty(),
                emptyText = "", failedText = "Похожие треки не найдены или нет сети")
        }
    }

    fun ensureRemotePlaylist(playlist: Playlist) {
        val key = remotePlaylistKey(playlist.ownerId, playlist.id)
        if (!beginDiscovery(key, playlist.name, subtitle = playlist.subtitle, savable = playlist)) return
        discoveryJobs[key] = viewModelScope.launch {
            val owner = playlist.ownerId.toLongOrNull()
            val tracks = try {
                if (owner == null) null
                else repository.getFriendPlaylistTracks(owner, playlist.id, playlist.accessKey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w("MusicViewModel", "remote playlist ${playlist.id} failed", e)
                null
            }
            finishDiscovery(key, tracks = tracks.orEmpty(), failed = tracks.isNullOrEmpty(),
                emptyText = "", failedText = "Плейлист пуст, недоступен или нет сети")
        }
    }

    fun ensureCatalogSection(sectionId: String, title: String) {
        val key = sectionKey(sectionId)
        if (!beginDiscovery(key, title)) return
        discoveryJobs[key] = viewModelScope.launch { loadCatalogSectionPage(key, sectionId, null) }
    }

    fun ensureArtistTracks(artistId: String, artistName: String) {
        val key = artistTracksKey(artistId)
        if (!beginDiscovery(key, "Все треки", subtitle = artistName.ifBlank { null })) return
        discoveryJobs[key] = viewModelScope.launch { loadArtistTracksPage(key, artistId, 0) }
    }

    fun loadMoreDiscovery(key: String) {
        val state = _discoveryLists.value[key] ?: return
        val cursor = discoveryCursors[key] ?: return
        if (state.loading || state.loadingMore || discoveryJobs[key]?.isActive == true) return
        _discoveryLists.update { it.putBounded(key, state.copy(loadingMore = true, failed = false)) }
        discoveryJobs[key] = viewModelScope.launch {
            when {
                key.startsWith("section:") && cursor is String ->
                    loadCatalogSectionPage(key, key.removePrefix("section:"), cursor)
                key.startsWith("artist_tracks:") && cursor is Int ->
                    loadArtistTracksPage(key, key.removePrefix("artist_tracks:"), cursor)
                else -> _discoveryLists.update { m -> m[key]?.let { m.putBounded(key, it.copy(loadingMore = false)) } ?: m }
            }
        }
    }

    /** Pull-to-retry for a list whose first load failed. */
    fun retryDiscovery(key: String) {
        val state = _discoveryLists.value[key] ?: return
        if (state.loading || discoveryJobs[key]?.isActive == true) return
        _discoveryLists.update { it - key }
        discoveryCursors.remove(key)
        when {
            key.startsWith("similar:") -> ensureSimilar(key.removePrefix("similar:"))
            key.startsWith("section:") -> ensureCatalogSection(key.removePrefix("section:"), state.title)
            key.startsWith("artist_tracks:") -> ensureArtistTracks(key.removePrefix("artist_tracks:"), state.subtitle.orEmpty())
            key.startsWith("playlist:") -> state.savable?.let { ensureRemotePlaylist(it) }
        }
    }

    /**
     * Save a catalog/search playlist into the user's VK playlists
     * (`audio.followPlaylist`, falling back to copying tracks into My Music —
     * same path as the friends' playlists screen).
     */
    fun saveDiscoveredPlaylist(playlist: Playlist, tracks: List<TrackObject>) {
        val owner = playlist.ownerId.toLongOrNull() ?: return
        val saveKey = remotePlaylistKey(playlist.ownerId, playlist.id)
        // The button disables only on the next frame; a fast double tap must
        // not start a second follow/copy.
        if (saveKey in _savingPlaylistKeys.value) return
        _savingPlaylistKeys.update { it + saveKey }
        viewModelScope.launch {
            val outcome = try {
                repository.followOrCopyPlaylist(owner, playlist.id, playlist.accessKey, tracks)
            } catch (e: CancellationException) {
                _savingPlaylistKeys.update { it - saveKey }
                throw e
            } catch (e: Exception) {
                logger.e("MusicViewModel", "saveDiscoveredPlaylist failed", e)
                FollowPlaylistResult.Failed
            }
            // Re-arm only when nothing was saved; after a (partial) success a
            // second tap would duplicate what already landed.
            val nothingSaved = outcome is FollowPlaylistResult.Failed ||
                (outcome is FollowPlaylistResult.CopiedTracks && outcome.added == 0)
            if (nothingSaved) _savingPlaylistKeys.update { it - saveKey }
            _infoMessage.value = when (outcome) {
                is FollowPlaylistResult.Followed -> "Плейлист сохранён: ${playlist.name}"
                is FollowPlaylistResult.CopiedTracks -> "Добавлено ${outcome.added} из ${outcome.total} треков"
                is FollowPlaylistResult.Failed -> "Не удалось сохранить плейлист"
            }
            runCatching {
                when (outcome) {
                    is FollowPlaylistResult.Followed -> repository.getPlaylists()
                    is FollowPlaylistResult.CopiedTracks -> repository.refreshLibrary()
                    else -> Unit
                }
            }
        }
    }

    /**
     * Registers a list as loading. False when it is already held or loading
     * (nothing to do). A failed entry is restarted only while it is empty: a
     * failed load-MORE leaves the pages already shown plus a resumable cursor
     * (the footer's "Повторить"), and re-entering the screen must not wipe them.
     */
    private fun beginDiscovery(
        key: String,
        title: String,
        subtitle: String? = null,
        savable: Playlist? = null
    ): Boolean {
        val existing = _discoveryLists.value[key]
        if (existing != null) {
            val hasContent = existing.tracks.isNotEmpty() || existing.playlists.isNotEmpty() ||
                existing.artists.isNotEmpty()
            if (existing.loading || !existing.failed || hasContent) return false
        }
        discoveryCursors.remove(key)
        _discoveryLists.update {
            it.putBounded(key, DiscoveryListState(title = title, subtitle = subtitle, savable = savable, loading = true))
        }
        return true
    }

    private suspend fun finishDiscovery(
        key: String,
        tracks: List<TrackObject> = emptyList(),
        playlists: List<Playlist> = emptyList(),
        artists: List<com.katplus.app.data.repository.VkArtist> = emptyList(),
        failed: Boolean,
        emptyText: String,
        cursor: Any? = null,
        append: Boolean = false,
        /** Shown instead of the generic network message when [failed] and empty. */
        failedText: String? = null
    ) {
        // A job cancelled by eviction (see putBounded) may still get here when
        // its blocking request returns; it must not write.
        currentCoroutineContext().ensureActive()
        // Evicted entries stay gone (no cursor either): re-inserting a partial
        // list would present it as complete. Its screen's ensure* call
        // rebuilds it from scratch when revisited.
        if (!_discoveryLists.value.containsKey(key)) return
        if (cursor != null) discoveryCursors[key] = cursor else discoveryCursors.remove(key)
        _discoveryLists.update { map ->
            val prev = map[key] ?: return@update map
            val merged = if (append) prev.copy(
                tracks = (prev.tracks + tracks).distinctBy { it.id },
                playlists = (prev.playlists + playlists).distinctBy { "${it.ownerId}_${it.id}" },
                artists = (prev.artists + artists).distinctBy { it.id }
            ) else prev.copy(
                tracks = tracks.distinctBy { it.id },
                playlists = playlists.distinctBy { "${it.ownerId}_${it.id}" },
                artists = artists.distinctBy { it.id }
            )
            val empty = merged.tracks.isEmpty() && merged.playlists.isEmpty() && merged.artists.isEmpty()
            map.putBounded(
                key,
                merged.copy(
                    loading = false,
                    loadingMore = false,
                    failed = failed,
                    canLoadMore = cursor != null,
                    message = when {
                        !empty -> null
                        failed -> failedText ?: "Не удалось загрузить — проверьте сеть"
                        else -> emptyText
                    }
                )
            )
        }
    }

    private suspend fun loadCatalogSectionPage(key: String, sectionId: String, startFrom: String?) {
        val page = try {
            repository.getCatalogSection(sectionId, startFrom)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w("MusicViewModel", "catalog section $sectionId failed", e)
            null
        }
        if (page == null) {
            // Keep the old cursor so the retry button resumes where it broke.
            finishDiscovery(key, failed = true, emptyText = "", cursor = startFrom, append = true)
            return
        }
        finishDiscovery(
            key,
            tracks = page.blocks.flatMap { it.tracks },
            playlists = page.blocks.flatMap { it.playlists },
            artists = page.blocks.flatMap { it.artists },
            failed = false,
            emptyText = "Пусто",
            cursor = page.nextFrom,
            append = startFrom != null
        )
    }

    private suspend fun loadArtistTracksPage(key: String, artistId: String, offset: Int) {
        val page = try {
            repository.getArtistTracks(artistId, offset)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w("MusicViewModel", "artist tracks $artistId failed", e)
            TrackPage(emptyList(), SearchCursor.Offset(offset), failed = true)
        }
        finishDiscovery(
            key,
            tracks = page.tracks,
            failed = page.failed,
            emptyText = "У исполнителя нет доступных треков",
            cursor = (page.next as? SearchCursor.Offset)?.offset,
            append = offset > 0
        )
    }

    /**
     * Insert-or-replace keeping only the [DISCOVERY_CACHE_SIZE] most recently
     * written entries: every artist page / list holds full track lists, and a
     * long browsing session would otherwise pin all of them in memory.
     * Evicted entries simply reload if their screen is revisited.
     */
    private fun <V> Map<String, V>.putBounded(key: String, value: V): Map<String, V> {
        val out = LinkedHashMap<String, V>(this)
        out.remove(key)
        out[key] = value
        while (out.size > DISCOVERY_CACHE_SIZE) {
            val eldest = out.keys.first()
            out.remove(eldest)
            discoveryCursors.remove(eldest)
            // Stop its load as well: left running it would finish into a map
            // that no longer holds it (finishDiscovery then drops the result).
            discoveryJobs.remove(eldest)?.cancel()
        }
        return out
    }

    private fun setupMediaController() {
        val sessionToken = SessionToken(context, ComponentName(context, MusicPlaybackService::class.java))
        val future = MediaController.Builder(context, sessionToken).buildAsync()
        controllerFuture = future

        future.addListener({
            // If the VM was cleared while the future was pending, release the
            // resolved controller immediately instead of leaking it.
            if (controllerFuture !== future) {
                runCatching { future.get().release() }
                return@addListener
            }
            try {
                mediaController = future.get()
                // Kept so onCleared can detach exactly this hook: the poller is a
                // singleton and would otherwise pin this cleared VM (and call
                // into its released controller) forever.
                val hook: () -> Unit = { mediaController?.pause() }
                pausePlaybackHook = hook
                remoteConfigPoller.onPausePlayback = hook
                observePlayerState()
                restoreLastPlaybackState()
            } catch (e: Exception) {
                Log.e("MusicViewModel", "Failed to connect to MediaController", e)
                _errorMessage.value = "Ошибка подключения к плееру: ${e.localizedMessage}"
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /**
     * On cold start, after the MediaController is connected, rebuild the last
     * playback context: queue, current track, and seek position. We prepare
     * the MediaItem but deliberately do NOT call play() — the user explicitly
     * resumes by tapping the play button. This avoids surprising the user with
     * audio the moment they open the app.
     */
    private fun restoreLastPlaybackState() {
        // The restore below is slow (one sequential Room read per queue id). A
        // track the user taps meanwhile — or a playTrack still resolving its
        // stream URL when the controller connected — loads its own item, and
        // restoring on top of it would swap their pick for last session's
        // track. A playTrack that already FINISHED before the controller
        // existed never reached the player, so it does not count: restore then
        // recovers it from the snapshot it persisted.
        val playJobAtStart = playJob
        val superseded = { playJob !== playJobAtStart || playJobAtStart?.isActive == true }
        viewModelScope.launch {
            val snap = playbackStateStore.load() ?: return@launch

            // Restore repeat/shuffle so a user who left the app with repeat=ALL
            // doesn't lose it on cold start. Done before the first suspension
            // so it still applies when the track/queue restore below is skipped.
            // The player is intentionally NOT told about repeatMode — we own
            // that flow; the player stays OFF.
            _repeatMode.value = snap.repeatMode
            _shuffleEnabled.value = snap.shuffleEnabled
            mediaController?.shuffleModeEnabled = snap.shuffleEnabled

            // Restore queue from track IDs. Skip IDs that are no longer in the
            // local DB (e.g. removed from library) — the queue degrades
            // gracefully rather than failing wholesale. K-18: the queue is
            // restored even when there is no current track to resume.
            val queueTracks = repository.getTracksByIds(snap.queueTrackIds)
            if (superseded()) return@launch
            if (queueTracks.isNotEmpty()) {
                setQueueTracks(queueTracks)
                _queueIndex.value = snap.queueIndex.coerceIn(0, queueTracks.size - 1)
            }

            if (snap.trackId.isBlank()) return@launch
            val track = repository.getTrackById(snap.trackId) ?: return@launch

            // If the service already has a live item (task was swiped and
            // HeadlessQueueController kept playing, or the user paused from the
            // shade, or the Activity was recreated), adopt it instead of
            // re-preparing: setMediaItem here would audibly cut a running track,
            // and for a paused one would swap the loaded item for a stale stored
            // stream URL at a stale position. The headless controller keeps the
            // snapshot's queueIndex/trackId current on every skip, so the queue
            // restored above already matches. IDLE (nothing loaded / error) and
            // ENDED keep the prepareTrackPaused recovery below.
            val mc = mediaController
            if (mc != null && mc.currentMediaItem != null &&
                mc.playbackState != Player.STATE_IDLE && mc.playbackState != Player.STATE_ENDED
            ) {
                val liveId = mc.currentMediaItem?.mediaId
                val liveTrack = liveId?.let { repository.getTrackById(it) } ?: track
                if (superseded()) return@launch
                _currentTrack.value = liveTrack
                // Listener callbacks don't replay the current state on attach —
                // seed isPlaying, position and the progress ticker by hand.
                _isPlaying.value = mc.isPlaying
                _playbackProgress.value = mc.currentPosition
                if (mc.isPlaying) manageProgressJob(true)
                return@launch
            }

            prepareTrackPaused(track, snap.positionMs, superseded)
        }
    }

    private suspend fun prepareTrackPaused(
        track: TrackObject,
        positionMs: Long,
        isSuperseded: () -> Boolean = { false }
    ) {
        val trackId = track.id ?: return
        val mc = mediaController ?: return
        val cachedEntity = trackDao.getTrackById(trackId)
        val cachedFile = cachedEntity?.localFilePath
        val storedStreamUrl = cachedEntity?.streamUrl?.takeIf { it.isNotBlank() }
            ?: track.streamUrl?.takeIf { it.isNotBlank() }
        val onDiskFile = cachedFile
            ?.takeIf { it.isNotBlank() && !it.startsWith("http") && !it.startsWith("cache://") }
            ?.let { java.io.File(it.removePrefix("file://")) }
            ?.takeIf { it.exists() && it.length() >= 16 * 1024L }
        val playbackUri = when {
            onDiskFile != null -> "file://${onDiskFile.absolutePath}"
            storedStreamUrl != null -> storedStreamUrl
            else -> return // No usable source — bail; user can re-tap to refetch.
        }
        val isHls = playbackUri.contains(".m3u8", ignoreCase = true)
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title ?: "Unknown Track")
            .setArtist(track.artist ?: "Unknown Artist")
            .also { b ->
                artworkUriFor(track)?.let { b.setArtworkUri(it) }
            }
            .build()
        val mediaItem = MediaItem.Builder()
            .setMediaId(trackId)
            .setUri(playbackUri)
            .also { b ->
                if (!isHls) b.setCustomCacheKey(trackId)
                if (isHls) b.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
            }
            .setMediaMetadata(metadata)
            .build()

        // The Room lookup above suspends; a track the user tapped meanwhile wins.
        if (isSuperseded()) return
        _currentTrack.value = track
        // Paused → no progress ticker; seed the bar with the restored position.
        _playbackProgress.value = positionMs
        mc.setMediaItem(mediaItem, positionMs)
        mc.prepare()
        // Intentionally NOT calling mc.play() — restored state should be paused.
    }

    private fun observePlayerState() {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _isPlaying.value = isPlaying
                manageProgressJob(isPlaying)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    advanceQueue(AdvanceReason.AUTO_END)
                }
            }

            override fun onShuffleModeEnabledChanged(enabled: Boolean) {
                _shuffleEnabled.value = enabled
                // HeadlessQueueController reads shuffle from the snapshot after
                // a task swipe; an unpersisted change would be lost there.
                persistPlaybackState()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                // The 1s ticker only runs while playing; without this a seek
                // while paused (slider, BT, shade) leaves the bar at the old spot.
                _playbackProgress.value = newPosition.positionMs
                // Followers align on the leader's seeks right away instead of
                // waiting for the next 2 s heartbeat.
                if (reason == Player.DISCONTINUITY_REASON_SEEK) lanSync.onLocalStateChanged("seek")
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                // K-17 / Invariants 1–2: external controllers (BT head unit,
                // Android Auto) set the player's repeat mode. ALWAYS mirror the
                // external value into _repeatMode (so an external OFF shows OFF
                // on our side), then force the player back to OFF — our
                // advanceQueue relies on STATE_ENDED, which never fires if
                // ExoPlayer loops a single MediaItem. The forced write echoes
                // one more onRepeatModeChanged(OFF); RepeatMirror recognises
                // that echo and drops it so it can't clobber the value we just
                // mirrored (the old bug: external ALL was overwritten to OFF).
                val decision = repeatMirror.onPlayerRepeatChanged(repeatMode)
                decision.mirrorValue?.let { _repeatMode.value = it }
                if (decision.forcePlayerOff) {
                    mediaController?.repeatMode = Player.REPEAT_MODE_OFF
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val trackId = mediaItem?.mediaId
                if (trackId == null) {
                    _currentTrack.value = null
                    return
                }
                // Re-evaluate the EQ on every track transition (next/prev,
                // queue advance, MediaSession control). The per-track
                // override may differ from the previous track's curve.
                applyEqFor(trackId)
                // If current track already matches (we set it from playTrack), keep its duration/cover.
                if (_currentTrack.value?.id == trackId) {
                    Log.d("MusicViewModel", "Track changed to: $trackId (kept)")
                    return
                }
                viewModelScope.launch {
                    val track = repository.getTrackById(trackId)
                    if (track != null) {
                        _currentTrack.value = track
                    } else {
                        val metadata = mediaItem.mediaMetadata
                        _currentTrack.value = TrackObject(
                            id = trackId,
                            title = metadata.title?.toString() ?: "Unknown Track",
                            artist = metadata.artist?.toString() ?: "Unknown Artist",
                            duration = mediaController?.duration?.takeIf { it > 0 } ?: 0L,
                            // artworkUri may carry the "#emoid=" tag meant only
                            // for the session BitmapLoader — strip before using
                            // it as a plain cover URL.
                            coverUrl = metadata.artworkUri?.toString()
                                ?.let { com.katplus.app.data.cache.CoverCacheKey.stripTag(it) } ?: "",
                            streamUrl = ""
                        )
                    }
                    Log.d("MusicViewModel", "Track changed to: $trackId")
                }
            }
        }
        playerListener = listener
        mediaController?.addListener(listener)
    }

    private fun manageProgressJob(isPlaying: Boolean) {
        if (isPlaying) {
            if (progressJob == null || progressJob?.isActive == false) {
                progressJob = viewModelScope.launch {
                    var tick = 0
                    while (isActive) {
                        // Every progress collector is lifecycle-aware, so with the
                        // screen off / app backgrounded nobody reads this flow and a
                        // 1 s wakeup is pure battery cost. Park until a UI subscribes,
                        // then fall through to refresh the position immediately. The
                        // park times out every 5 s only to keep the crash-safe
                        // position persist on its existing cadence.
                        if (_playbackProgress.subscriptionCount.value == 0) {
                            val resumed = withTimeoutOrNull(5000) {
                                _playbackProgress.subscriptionCount.first { it > 0 }
                            }
                            if (resumed == null) {
                                playbackStateStore.savePosition(mediaController?.currentPosition ?: 0L)
                                continue
                            }
                        }
                        val pos = mediaController?.currentPosition ?: 0L
                        _playbackProgress.value = pos
                        // Persist position every ~5s so a process kill loses at
                        // most a few seconds of progress on restart.
                        if (tick % 5 == 0) playbackStateStore.savePosition(pos)
                        tick++
                        delay(1000)
                    }
                }
            }
        } else {
            progressJob?.cancel()
            progressJob = null
            // Pause is a natural checkpoint: persist now in case the user
            // closes the app while paused.
            persistPlaybackState()
        }
    }

    @Volatile private var progressJob: Job? = null

    fun toggleShuffle() {
        Log.d("MusicViewModel", "toggleShuffle called, mc=${mediaController != null}")
        val mc = mediaController ?: return
        val newVal = !mc.shuffleModeEnabled
        mc.shuffleModeEnabled = newVal
        _shuffleEnabled.value = newVal
        // HeadlessQueueController reads shuffle from the snapshot after a task
        // swipe; persist now so it doesn't act on the old value.
        persistPlaybackState()
        Log.d("MusicViewModel", "shuffle=$newVal")
    }

    fun cycleRepeat() {
        // We manage repeat ourselves via advanceQueue — Player only ever holds
        // a single MediaItem (our queue lives in _playQueue), so setting
        // Player.repeatMode = ALL would loop just that one track instead of
        // cycling the queue. Track repeat state separately and keep the
        // player at REPEAT_MODE_OFF so it fires STATE_ENDED at track end and
        // we get to advance.
        val next = when (_repeatMode.value) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        _repeatMode.value = next
        // Intentionally do NOT touch mediaController.repeatMode here:
        // the player is force-kept at OFF inside onRepeatModeChanged, and writing
        // OFF synchronously fires that listener which would race against the
        // line above (perceived as "repeat toggle does nothing on first tap").
        // HeadlessQueueController reads repeat from the snapshot after a task
        // swipe; persist now so it doesn't act on the old mode.
        persistPlaybackState()
        Log.d("MusicViewModel", "repeatMode=$next (player always OFF)")
    }

    fun togglePlayPause() {
        // In "Слушать вместе" the leader owns transport; its state drives us.
        if (lanSync.forwardIfFollowing(com.katplus.app.sync.CmdMsg.TOGGLE)) return
        togglePlayPauseLocal()
    }

    private fun togglePlayPauseLocal() {
        mediaController?.let {
            if (it.isPlaying) {
                it.pause()
            } else {
                it.play()
            }
        }
    }

    fun seekTo(position: Long) {
        if (lanSync.forwardIfFollowing(com.katplus.app.sync.CmdMsg.SEEK, position)) return
        mediaController?.seekTo(position)
    }

    fun nextTrack() {
        if (lanSync.forwardIfFollowing(com.katplus.app.sync.CmdMsg.NEXT)) return
        nextTrackLocal()
    }

    private fun nextTrackLocal() {
        // Always route through advanceQueue when we own the queue — even at
        // size=1 the user may want repeat=ONE/ALL to restart the current track.
        // Empty queue: there is nothing to advance to. Never fall back to
        // mediaController.seekToNext() — the service turns COMMAND_SEEK_TO_NEXT
        // into MediaCommandBus.Next, which this VM collects straight back into
        // nextTrack(): an endless command loop.
        if (playQueueList.isEmpty()) return
        advanceQueue(AdvanceReason.MANUAL_NEXT)
    }

    fun previousTrack() {
        if (lanSync.forwardIfFollowing(com.katplus.app.sync.CmdMsg.PREV)) return
        previousTrackLocal()
    }

    private fun previousTrackLocal() {
        val mc = mediaController ?: return
        // First press after 3s into the track: restart current; else go back.
        if (mc.currentPosition > 3000L) {
            mc.seekTo(0)
            return
        }
        val targetIdx = when {
            queueIndex > 0 -> queueIndex - 1
            // At the head of the queue with repeat=ALL, wrap to the tail so
            // back-button in a BT/AA controller mirrors a real playlist UI.
            _repeatMode.value == Player.REPEAT_MODE_ALL && playQueueList.size > 1 ->
                playQueueList.size - 1
            else -> {
                mc.seekTo(0)
                return
            }
        }
        playTrack(playQueueList[targetIdx], targetIndex = targetIdx)
    }

    /** Set of track IDs currently in the user's VK library (Room-backed, for hide-button logic). */
    val libraryTrackIds: StateFlow<Set<String>> =
        libraryTracks
            .map { tracks -> tracks.mapNotNull { it.id }.toSet() }
            .flowOn(Dispatchers.Default)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptySet()
            )

    /**
     * Add a track to the user's VK music library (audio.add).
     * Shows a snackbar on success or failure via [_infoMessage].
     */
    fun addToMyMusic(track: TrackObject) {
        viewModelScope.launch {
            val ok = try {
                repository.addToMyMusic(track)
            } catch (e: Exception) {
                false
            }
            _infoMessage.value = if (ok) {
                // Refresh library so libraryTrackIds picks up the new track and
                // the LibraryAdd icon hides on its TrackCard — without this the
                // user can keep tapping it (VK silently accepts as already-added).
                runCatching { repository.refreshLibrary() }
                "Добавлено в мою музыку: ${track.title ?: ""}"
            } else {
                "Не удалось добавить в мою музыку"
            }
        }
    }

    fun removeFromMyMusic(track: TrackObject) {
        viewModelScope.launch {
            val ok = try {
                repository.removeFromMyMusic(track)
            } catch (e: Exception) {
                false
            }
            _infoMessage.value = if (ok) {
                "Удалено из моей музыки: ${track.title ?: ""}"
            } else {
                "Не удалось удалить из моей музыки"
            }
        }
    }

    fun removeFromMyMusicBulk(tracks: List<TrackObject>) {
        if (tracks.isEmpty()) return
        viewModelScope.launch {
            var done = 0
            for (t in tracks) {
                val ok = try {
                    repository.removeFromMyMusic(t)
                } catch (e: Exception) {
                    false
                }
                if (ok) done++
            }
            _infoMessage.value = when {
                done == tracks.size -> "Удалено $done треков"
                done > 0 -> "Удалено $done из ${tracks.size}; остальные не получилось"
                else -> "Не удалось удалить треки"
            }
        }
    }

    // ── Add to playlist ──────────────────────────────────────────────────────

    private val _addToPlaylistStatus = MutableStateFlow<String?>(null)
    val addToPlaylistStatus: StateFlow<String?> = _addToPlaylistStatus.asStateFlow()

    fun clearAddToPlaylistStatus() { _addToPlaylistStatus.value = null }

    /**
     * Add a single track to one of the user's own playlists. Uses
     * `audio.add_to_playlist` for VK tracks and Room-only mirror for local
     * (id starts with "local:") ones. Result surfaces via [_addToPlaylistStatus]
     * which screens watch and auto-clear after a short delay.
     */
    fun addTrackToPlaylist(track: TrackObject, playlist: Playlist) {
        viewModelScope.launch {
            val ok = try {
                repository.addTrackToPlaylist(track, playlist)
            } catch (e: Exception) {
                logger.w("MusicViewModel", "addTrackToPlaylist failed", e)
                false
            }
            _addToPlaylistStatus.value = if (ok) "Добавлено в '${playlist.name}'" else "Не удалось добавить"
        }
    }

    /** Resolves the current VK user id from [UserSession]. Null while logged out. */
    val currentUserId: String? get() = userSession.getUserId()

    /** Observable user id so UI (e.g. "is this my playlist") recomputes on login change. */
    val currentUserIdFlow: StateFlow<String?> = userSession.userIdFlow

    fun removeTrackFromPlaylist(track: TrackObject, playlist: Playlist) {
        viewModelScope.launch {
            val ok = try {
                repository.removeTrackFromPlaylist(track, playlist)
            } catch (e: Exception) {
                logger.w("MusicViewModel", "removeTrackFromPlaylist failed", e)
                false
            }
            _addToPlaylistStatus.value = if (ok) "Удалено из '${playlist.name}'" else "Не удалось удалить"
        }
    }

    /**
     * Sets a user-picked image as the track's cover (copied to EMO/_covers).
     * On success the track Flows re-emit with the new customCoverPath so every
     * row showing this track updates. Surfaces a hint via [_infoMessage].
     */
    fun setCustomCover(track: TrackObject, source: android.net.Uri) {
        val trackId = track.id ?: return
        // Custom covers live under /sdcard/EMO/_covers — without storage access
        // saveCustomCover would silently no-op. Give a clear, actionable
        // message instead of a generic failure (K-12: the grant path differs
        // by API level — runtime dialog on 24–29, All-files on 30+).
        if (!externalStorage.hasPermission()) {
            _infoMessage.value = "Нужен доступ к хранилищу — разрешите доступ, чтобы сохранить обложку"
            return
        }
        viewModelScope.launch {
            val ok = try {
                repository.setCustomCover(track, source)
            } catch (e: Exception) {
                logger.w("MusicViewModel", "setCustomCover failed", e)
                false
            }
            if (ok) applyCoverChangeLocally(trackId)
            _infoMessage.value = if (ok) "Обложка обновлена" else "Не удалось задать обложку"
        }
    }

    /**
     * Destructive "reset to original" for a foreign playlist: re-pulls from VK
     * and replaces the local copy ONLY if VK returns tracks. Surfaces the
     * outcome so the user isn't told "reset done" when VK was offline.
     */
    fun resetForeignPlaylist(playlist: Playlist) {
        viewModelScope.launch {
            _isLoading.value = true
            val result = try {
                repository.resetForeignPlaylistFromVk(playlist)
            } catch (e: Exception) {
                logger.w("MusicViewModel", "resetForeignPlaylist failed", e)
                com.katplus.app.data.repository.PlaylistResetResult.Failure
            } finally {
                _isLoading.value = false
            }
            _infoMessage.value = when (result) {
                is com.katplus.app.data.repository.PlaylistResetResult.Ok ->
                    "Плейлист сброшен (${result.count} треков)"
                com.katplus.app.data.repository.PlaylistResetResult.EmptyFromVk ->
                    "VK не вернул треков — локальная копия не изменена"
                com.katplus.app.data.repository.PlaylistResetResult.Failure ->
                    "Не удалось сбросить — VK не отвечает"
            }
        }
    }

    /** Reverts a track's cover to the standard VK one (or logo if none). */
    fun clearCustomCover(track: TrackObject) {
        val trackId = track.id ?: return
        viewModelScope.launch {
            val ok = try {
                repository.clearCustomCover(track)
            } catch (e: Exception) {
                logger.w("MusicViewModel", "clearCustomCover failed", e)
                false
            }
            if (ok) applyCoverChangeLocally(trackId)
            _infoMessage.value = if (ok) "Обложка сброшена" else "Не удалось сбросить обложку"
        }
    }

    /**
     * After a cover change, push the fresh customCoverPath (read back from Room)
     * into the in-memory [_currentTrack] and [_playQueue] so the player, mini
     * player, hero art and notification update immediately — these flows are
     * fed from playTrack snapshots, not a live Room observation, so they don't
     * refresh on their own. Library/Liked/Playlist lists ARE Room-backed and
     * update via their own flows.
     */
    private suspend fun applyCoverChangeLocally(trackId: String) {
        val newPath = try {
            trackDao.getTrackById(trackId)?.customCoverPath
        } catch (e: Exception) {
            logger.w("MusicViewModel", "applyCoverChangeLocally: lookup failed", e)
            return
        }
        _currentTrack.value?.let { cur ->
            if (cur.id == trackId) {
                val patched = cur.copy(customCoverPath = newPath)
                _currentTrack.value = patched
                refreshNotificationArtwork(patched)
            }
        }
        if (_playQueue.value.any { it.id == trackId }) {
            // map preserves size/order, so the parallel slot-id list stays valid.
            _playQueue.value = _playQueue.value.map {
                if (it.id == trackId) it.copy(customCoverPath = newPath) else it
            }
        }
    }

    /** Rebuild the current MediaItem's artwork so the lock-screen / notification updates. */
    private fun refreshNotificationArtwork(track: TrackObject) {
        val mc = mediaController ?: return
        val cur = mc.currentMediaItem ?: return
        if (cur.mediaId != track.id) return
        val newMeta = cur.mediaMetadata.buildUpon()
            .setArtworkUri(artworkUriFor(track))
            .build()
        // replaceMediaItem with the same URI keeps playback position/state.
        runCatching {
            mc.replaceMediaItem(
                mc.currentMediaItemIndex,
                cur.buildUpon().setMediaMetadata(newMeta).build()
            )
        }
    }

    // ── Friends' Playlists ────────────────────────────────────────────────────

    private val _friends = MutableStateFlow<List<Friend>>(emptyList())
    val friends: StateFlow<List<Friend>> = _friends.asStateFlow()

    private val _friendsLoading = MutableStateFlow(false)
    val friendsLoading: StateFlow<Boolean> = _friendsLoading.asStateFlow()

    private val _friendsError = MutableStateFlow<String?>(null)
    val friendsError: StateFlow<String?> = _friendsError.asStateFlow()

    fun clearFriendsError() { _friendsError.value = null }

    fun loadFriends() {
        viewModelScope.launch {
            _friendsLoading.value = true
            _friendsError.value = null
            try {
                val result = repository.getFriends(count = 300)
                _friends.value = result
                if (result.isEmpty()) _friendsError.value = "У тебя нет друзей в VK"
            } catch (e: Exception) {
                _friendsError.value = "Не удалось загрузить список друзей"
                logger.e("MusicViewModel", "loadFriends failed", e)
            } finally {
                _friendsLoading.value = false
            }
        }
    }

    private val _friendPlaylists = MutableStateFlow<List<Playlist>>(emptyList())
    val friendPlaylists: StateFlow<List<Playlist>> = _friendPlaylists.asStateFlow()

    private val _friendPlaylistsLoading = MutableStateFlow(false)
    val friendPlaylistsLoading: StateFlow<Boolean> = _friendPlaylistsLoading.asStateFlow()

    private val _friendPlaylistsError = MutableStateFlow<String?>(null)
    val friendPlaylistsError: StateFlow<String?> = _friendPlaylistsError.asStateFlow()

    fun clearFriendPlaylistsError() { _friendPlaylistsError.value = null }

    fun loadFriendPlaylists(friendId: Long) {
        viewModelScope.launch {
            _friendPlaylistsLoading.value = true
            _friendPlaylistsError.value = null
            _friendPlaylists.value = emptyList()
            try {
                when (val result = repository.getFriendPlaylists(friendId)) {
                    is FriendPlaylistsResult.Ok -> _friendPlaylists.value = result.playlists
                    is FriendPlaylistsResult.PrivacyDenied -> _friendPlaylistsError.value = "Аудиозаписи скрыты"
                    is FriendPlaylistsResult.NetworkError -> _friendPlaylistsError.value = "Не удалось загрузить плейлисты"
                }
            } catch (e: Exception) {
                _friendPlaylistsError.value = "Не удалось загрузить плейлисты"
                logger.e("MusicViewModel", "loadFriendPlaylists failed for friend $friendId", e)
            } finally {
                _friendPlaylistsLoading.value = false
            }
        }
    }

    private val _friendPlaylistTracks = MutableStateFlow<List<TrackObject>>(emptyList())
    val friendPlaylistTracks: StateFlow<List<TrackObject>> = _friendPlaylistTracks.asStateFlow()

    private val _friendPlaylistTracksLoading = MutableStateFlow(false)
    val friendPlaylistTracksLoading: StateFlow<Boolean> = _friendPlaylistTracksLoading.asStateFlow()

    fun loadFriendPlaylistTracks(ownerId: Long, playlistId: String, accessKey: String?) {
        viewModelScope.launch {
            _friendPlaylistTracksLoading.value = true
            _friendPlaylistTracks.value = emptyList()
            try {
                _friendPlaylistTracks.value = repository.getFriendPlaylistTracks(ownerId, playlistId, accessKey)
            } catch (e: Exception) {
                _errorMessage.value = "Не удалось загрузить треки"
                logger.e("MusicViewModel", "loadFriendPlaylistTracks failed", e)
            } finally {
                _friendPlaylistTracksLoading.value = false
            }
        }
    }

    fun clearFriendPlaylistTracks() {
        _friendPlaylistTracks.value = emptyList()
    }

    private val _followPlaylistResult = MutableStateFlow<String?>(null)
    val followPlaylistResult: StateFlow<String?> = _followPlaylistResult.asStateFlow()

    fun clearFollowPlaylistResult() { _followPlaylistResult.value = null }

    fun followOrCopyFriendPlaylist(
        ownerId: Long,
        playlistId: String,
        accessKey: String?,
        tracks: List<TrackObject>
    ) {
        viewModelScope.launch {
            _isLoading.value = true
            try {
                val outcome = repository.followOrCopyPlaylist(ownerId, playlistId, accessKey, tracks)
                when (outcome) {
                    is FollowPlaylistResult.Followed -> {
                        _followPlaylistResult.value = "Плейлист сохранён"
                        // Refresh own playlists so the followed one appears.
                        repository.getPlaylists()
                    }
                    is FollowPlaylistResult.CopiedTracks -> {
                        _followPlaylistResult.value = "Добавлено ${outcome.added} из ${outcome.total} треков"
                        repository.refreshLibrary()
                    }
                    is FollowPlaylistResult.Failed -> {
                        _followPlaylistResult.value = "Не удалось сохранить плейлист"
                    }
                }
            } catch (e: Exception) {
                _followPlaylistResult.value = "Ошибка: ${e.localizedMessage}"
                logger.e("MusicViewModel", "followOrCopyFriendPlaylist failed", e)
            } finally {
                _isLoading.value = false
            }
        }
    }

    // ── LAN sync bridge ───────────────────────────────────────────────────────
    // Declared after every property it reads (see the _repeatMode init-order
    // note above). Remote commands use the *Local variants so a follower
    // executing the leader's wishes never forwards them back to the leader.
    private val syncBridge = object : com.katplus.app.sync.SyncPlayerBridge {
        override fun snapshot(): com.katplus.app.sync.LocalPlayback {
            val mc = mediaController
            return com.katplus.app.sync.LocalPlayback(
                track = _currentTrack.value,
                playing = mc?.isPlaying == true,
                loading = _isLoading.value || mc?.playbackState == Player.STATE_BUFFERING,
                positionMs = mc?.currentPosition ?: _playbackProgress.value,
                sampledAtMs = com.katplus.app.sync.SyncClock.now(),
                queue = _playQueue.value,
                queueIndex = _queueIndex.value,
                repeat = _repeatMode.value,
                shuffle = _shuffleEnabled.value,
                playWhenReady = mc?.playWhenReady == true
            )
        }
        override fun play() { mediaController?.play() }
        override fun pause() { mediaController?.pause() }
        override fun togglePlayPause() = togglePlayPauseLocal()
        override fun next() = nextTrackLocal()
        override fun previous() = previousTrackLocal()
        override fun seekTo(positionMs: Long) { mediaController?.seekTo(positionMs) }
        override fun playQueue(tracks: List<TrackObject>, index: Int, startPositionMs: Long, playWhenReady: Boolean) {
            if (tracks.isEmpty()) return
            val i = index.coerceIn(0, tracks.size - 1)
            playTrack(tracks[i], queue = tracks, targetIndex = i, startPositionMs = startPositionMs, playWhenReady = playWhenReady)
        }
    }

    init {
        lanSync.attachPlayer(syncBridge)
        viewModelScope.launch {
            combine(_currentTrack, _isPlaying, _isLoading, _queueIndex, _playQueue) { t, p, l, qi, q ->
                listOf(t?.id, p, l, qi, q.size)
            }
                .distinctUntilChanged()
                // Coalesce the burst a single track switch produces (loading,
                // track, playing) into one state push.
                .debounce(150)
                .collect { lanSync.onLocalStateChanged("change") }
        }
        viewModelScope.launch {
            lanSync.messages.collect { _infoMessage.value = it }
        }
    }

    override fun onCleared() {
        super.onCleared()
        lanSync.detachPlayer(syncBridge)
        // Hand transport commands over to HeadlessQueueController: the service
        // (and playback) outlives this VM when the task is swiped away. The bus
        // counts live VMs, so a newer VM that is already up keeps ownership.
        com.katplus.app.service.MediaCommandBus.onVmCleared()
        // Detach our pause hook from the singleton poller — but only if it is
        // still ours; a newer VM may already have installed its own.
        pausePlaybackHook?.let { hook ->
            if (remoteConfigPoller.onPausePlayback === hook) remoteConfigPoller.onPausePlayback = null
        }
        pausePlaybackHook = null
        playJob?.cancel()
        libraryRefreshJob?.cancel()
        progressJob?.cancel()
        // Detach listener BEFORE release to avoid late callbacks racing teardown.
        playerListener?.let { mediaController?.removeListener(it) }
        playerListener = null
        // releaseFuture handles both pending (cancel) and resolved (release) states.
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        mediaController = null
    }
}
