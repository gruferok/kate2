package com.katplus.app

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.common.util.UnstableApi
import androidx.work.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.katplus.app.data.cache.CacheJanitor
import com.katplus.app.data.cache.CacheRecovery
import com.katplus.app.data.cache.DownloadManager
import com.katplus.app.data.gdrive.GDriveAuth
import com.katplus.app.data.gdrive.RemoteConfigPoller
import com.katplus.app.data.log.AppLogger
import com.katplus.app.data.log.RemoteLogShipper
import com.katplus.app.data.log.UploadWorker
import com.katplus.app.data.session.AppSettings
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

@UnstableApi
@HiltAndroidApp
class App : Application(), Configuration.Provider, ImageLoaderFactory {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var downloadManager: DownloadManager

    @Inject
    lateinit var cacheJanitor: CacheJanitor

    @Inject
    lateinit var cacheRecovery: CacheRecovery

    @Inject
    lateinit var logger: AppLogger

    @Inject
    lateinit var remoteLogShipper: RemoteLogShipper

    @Inject
    lateinit var uploadWorker: UploadWorker

    @Inject
    lateinit var appSettings: AppSettings

    @Inject
    lateinit var gDriveAuth: GDriveAuth

    @Inject
    lateinit var remoteConfigPoller: RemoteConfigPoller

    @Inject
    lateinit var externalStorage: com.katplus.app.data.storage.ExternalStorageManager

    @Inject
    lateinit var storageMigration: com.katplus.app.data.storage.StorageMigration

    @Inject
    lateinit var musicRepository: com.katplus.app.data.repository.MusicRepository

    @Inject
    lateinit var networkAvailability: com.katplus.app.data.cache.NetworkAvailability

    @Inject
    lateinit var lanSync: com.katplus.app.sync.LanSyncManager

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val debounceLock = Any()
    private var debounceJob: Job? = null
    private val autoShipExcludedTags = setOf(
        "RemoteLogShipper", "GDriveAuth", "GDriveClient", "RemoteConfigPoller", "UploadWorker"
    )

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        // Persist uncaught exceptions to the on-device log file so the user can
        // share them with us after a crash. The previous handler is invoked
        // afterwards so the OS still tears down the process / shows ANR dialog.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                logger.e("UncaughtException", "thread=${thread.name}", throwable)
            } catch (_: Throwable) { /* never let logging mask a crash */ }
            previous?.uncaughtException(thread, throwable)
        }
        // Wire up auto-ship: on each error log, debounce 30s and ship if enabled.
        // Exclude the shipping subsystem itself from triggering — otherwise a
        // failing ship() logs a W, which re-fires onError, which schedules
        // another ship, which fails again. Tag-based filter keeps this loop
        // closed without disabling logging from those modules.
        logger.onError = { tag, _, _ ->
            if (tag !in autoShipExcludedTags) {
                synchronized(debounceLock) {
                    debounceJob?.cancel()
                    debounceJob = appScope.launch {
                        delay(30_000L)
                        if (appSettings.gdriveAutoShipEnabled.value) {
                            remoteLogShipper.ship()
                        }
                    }
                }
            }
        }

        logger.i("App", "GDrive isConfigured=${gDriveAuth.isConfigured} url_blank=${com.vkontakte.music.BuildConfig.EMO_BOOTSTRAP_URL.isBlank()}")
        // Bootstrap fetch at cold start so the first poll has credentials ready.
        // Wrapped in runCatching because an expired/revoked refresh token
        // surfaces as `InvalidGrantException`. Without the catch the exception
        // escapes the coroutine, hits the default uncaught handler, and kills
        // the process at startup — turning a remote-config failure into a hard
        // app-crash loop. We log and continue: GDrive features just won't work
        // until the user re-bootstraps, the rest of the app is unaffected.
        if (gDriveAuth.isConfigured) {
            appScope.launch {
                try {
                    val tok = gDriveAuth.ensureAccessToken(forceBootstrap = false)
                    logger.i("App", "ensureAccessToken result: ${if (tok == null) "null" else "ok len=${tok.length}"}")
                } catch (e: Throwable) {
                    logger.w("App", "ensureAccessToken failed (non-fatal): ${e.message}")
                }
            }
        }

        // Foreground/background lifecycle — drives the 60s config poll AND
        // retries the storage migration on every foreground transition. The
        // latter is required because the migration needs MANAGE_EXTERNAL_STORAGE,
        // which on Android 11+ the user grants in a separate Settings screen.
        // Without an onStart retry, an upgrade-on-top-of-old-version would
        // never auto-migrate: the user opens the new app, has no permission
        // yet → ensureLayout() fails → migrateOnce() is skipped; later the
        // user grants the permission in Settings and returns, but nothing
        // re-triggers the migration. Hooking it to onStart fixes this — the
        // migration is idempotent (guarded by the migration_v1_done flag), so
        // re-running on every resume is free once done.
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                logger.i("App", "lifecycle onStart → poller.start() + migration retry")
                remoteConfigPoller.start()
                // LAN sync beacons/listener only while visible (battery); an
                // active follow/remote session keeps the sockets up past onStop.
                lanSync.setForeground(true)
                tryStorageMigration()
                // Replay any playlist add/remove made while offline. Foreground
                // is the moment connectivity is most likely back; cheap no-op
                // when the queue is empty.
                appScope.launch {
                    runCatching { musicRepository.flushPendingPlaylistOps() }
                        .onFailure { logger.w("App", "flushPendingPlaylistOps failed", it) }
                }
            }
            override fun onStop(owner: LifecycleOwner) {
                logger.i("App", "lifecycle onStop → poller.stop()")
                remoteConfigPoller.stop()
                lanSync.setForeground(false)
            }
        })

        // Drain any pending upload rows that survived a previous process death.
        uploadWorker.kick()

        // Replay queued playlist ops the moment connectivity RETURNS, not just
        // on the next foreground transition — the user who adds a track in the
        // subway expects it on VK as soon as the phone finds a network, even
        // if the app stayed open the whole time. flushPendingPlaylistOps() has
        // its own in-flight guard, so overlapping with the onStart trigger is
        // harmless.
        appScope.launch {
            var wasOnline = networkAvailability.isOnline()
            networkAvailability.online.collect { online ->
                if (online && !wasOnline) {
                    runCatching { musicRepository.flushPendingPlaylistOps() }
                        .onFailure { logger.w("App", "flushPendingPlaylistOps (network regain) failed", it) }
                }
                wasOnline = online
            }
        }

        // K-28: recovery, janitor and the migration chain below run STRICTLY
        // in order inside ONE coroutine. Previously each had its own scope
        // launch and raced on cold start (the janitor's sweeps could run
        // against a DB recovery was still filling). The join() points are the
        // order the comments below always claimed.

        // One-shot HEAL for the v1 migration bug that called markUncached()
        // on every HLS track (those couldn't be moved into _audio/ in-place,
        // but their bytes are still resident in SimpleCache and play fine).
        // The heal walks SimpleCache keys and restores isCached for any track
        // whose row currently says false. Guarded by SharedPreferences so it
        // runs once. Does NOT need MANAGE_EXTERNAL_STORAGE — it only touches
        // the internal SimpleCache and Room. Must run BEFORE migrateOnce so
        // restored tracks are visible to the rebuildCategoryLinks() pass.
        //
        // Chain order matters (audit findings #2, #3):
        //  1. heal v2 — aggressive isCached restore; idempotent guard, no-op after first run
        //  2. migrateHls — for every restored row, try to pull HLS bytes out of
        //     SimpleCache into a single .ts in _audio/. Updates localFilePath.
        //  3. validate — anything still pointing at http with zero cached
        //     bytes loses the flag (this is what rolls back the over-restore
        //     from step 1). Running it AFTER step 2 lets file-on-disk tracks
        //     keep their flag via the existence branch.
        //  4. ensureLayout + migrate v1 — original cache-to-pool routine
        //     (covers progressive mp3 entries that aren't HLS).
        // All four routines + their shared rebuildCategoryLinks() run in the
        // SAME launch so they can't race each other (audit finding #3). We
        // also flip migrationAttemptInFlight=true up front so MainActivity's
        // onStart observer (which fires moments after onCreate returns)
        // can't kick off a second parallel migration. The finally block
        // below clears the flag.
        migrationAttemptInFlight = true
        appScope.launch {
            // K-28 order: recovery BEFORE janitor (recovery claims cache files
            // whose Room rows were lost; a parallel janitor sweep must not run
            // against that half-written state), both BEFORE the migrations.
            // Recover any downloaded MP3s whose Room rows were lost — happens
            // after a destructive migration or an OS clear-data slip.
            cacheRecovery.runOnce().join()
            // One-shot maintenance on every cold start: resets stuck download
            // rows, clears stale isCached rows, purges COMPLETED queue history.
            cacheJanitor.runOnce().join()
            // STAGE 0 — repair the v2-heal + auto-recache damage FIRST. After
            // this runs once, phantom `isCached=true` rows pointing at stale
            // http URLs are reset, and url-id orphan rows are scrubbed from
            // library_tracks / liked_tracks / playlist_tracks. Subsequent
            // migration steps then operate on a clean DB.
            runCatching { storageMigration.repairCorruptionOnce() }
                .onFailure { logger.w("App", "repairCorruptionOnce failed", it) }
            runCatching { storageMigration.healMistakenlyUncachedOnce() }
                .onFailure { logger.w("App", "healMistakenlyUncachedOnce failed", it) }
            runCatching { storageMigration.migrateHlsOnce() }
                .onFailure { logger.w("App", "migrateHlsOnce failed", it) }
            runCatching { storageMigration.validateCachedFlagsOnce() }
                .onFailure { logger.w("App", "validateCachedFlagsOnce failed", it) }
            // Reconciliation against the filesystem: re-links rows that have
            // a matching `_audio/<id>.<ext>` file but stale http localFilePath,
            // and clears `isCached` for rows whose file isn't there. Runs on
            // every cold start because new phantom rows can appear any time
            // (e.g. a download whose async migrateOneTrack didn't promote
            // localFilePath fast enough).
            // One-shot rescue for `.m4a` files that secretly contain MP3
            // payloads (old remux bug). MUST run BEFORE reconcileCacheWithDisk
            // so the rewrite (.m4a → .mp3) is the version that ends up linked
            // into Room.
            runCatching { storageMigration.rescueMislabeledMp3Once() }
                .onFailure { logger.w("App", "rescueMislabeledMp3Once failed", it) }
            runCatching { storageMigration.reconcileCacheWithDisk() }
                .onFailure { logger.w("App", "reconcileCacheWithDisk failed", it) }
            // Convert the legacy numbered _audio/ pool + .m3u8 pointers into the
            // named home/link layout (real "Artist - Title.ext" files in Russian
            // category folders). Runs once, re-validates existing cached tracks,
            // and deletes the old pool only after the new tree is verified.
            runCatching { storageMigration.migrateToNamedLayoutOnce() }
                .onSuccess { logger.i("App", "named layout: $it") }
                .onFailure { logger.w("App", "migrateToNamedLayoutOnce failed", it) }
            // Recover tracks the named-layout migration wrongly demoted: their
            // HLS bytes are still in SimpleCache, so we re-home them from cache
            // (no network) and restore isCached. Runs once (guarded flag).
            runCatching { storageMigration.recacheFromCacheOnce() }
                .onSuccess { logger.i("App", "named recache: $it") }
                .onFailure { logger.w("App", "recacheFromCacheOnce failed", it) }
            // Inline the old tryStorageMigration() call here so it can't race
            // migrateHlsOnce's rebuildCategoryLinks() on the same dirs.
            try {
                if (externalStorage.ensureLayout()) {
                    val status = runCatching { storageMigration.migrateOnce() }
                        .onFailure { logger.w("App", "storageMigration failed", it) }
                        .getOrNull()
                    if (status != null) logger.i("App", "storageMigration: $status")
                } else {
                    logger.i("App", "storageMigration: skipping — no MANAGE_EXTERNAL_STORAGE yet")
                }
                // LAST in the chain, and deliberately so: it re-encodes real audio
                // and is by far the slowest pass. Everything above must have
                // finished settling localFilePath first, or we would convert files
                // that are about to be moved. Resumable — a partial sweep just
                // continues on the next launch — so a long library is fine.
                runCatching { storageMigration.convertLibraryToMp3Once() }
                    .onSuccess { logger.i("App", "mp3 conversion: $it") }
                    .onFailure { logger.w("App", "convertLibraryToMp3Once failed", it) }
            } finally {
                migrationAttemptInFlight = false
            }
        }
    }

    /**
     * Idempotent storage migration trigger used by the lifecycle observer. The
     * inFlight guard prevents two concurrent runs from racing on
     * rebuildCategoryLinks(). On cold start the same logic is inlined in
     * onCreate() so the chain is serialised with heal/validate/migrateHls.
     */
    @Volatile private var migrationAttemptInFlight = false
    private fun tryStorageMigration() {
        if (migrationAttemptInFlight) return
        migrationAttemptInFlight = true
        appScope.launch {
            try {
                if (externalStorage.ensureLayout()) {
                    val status = runCatching { storageMigration.migrateOnce() }
                        .onFailure { logger.w("App", "storageMigration failed", it) }
                        .getOrNull()
                    if (status != null) {
                        logger.i("App", "storageMigration: $status")
                    }
                    // Also retry HLS migration — covers the case where the
                    // user just granted MANAGE_EXTERNAL_STORAGE on return from
                    // Settings. Both routines are idempotent.
                    runCatching { storageMigration.migrateHlsOnce() }
                        .onFailure { logger.w("App", "migrateHlsOnce failed", it) }
                    // And the named-layout migration, so a late permission grant
                    // still converts the tree. Idempotent (guarded flag).
                    runCatching { storageMigration.migrateToNamedLayoutOnce() }
                        .onFailure { logger.w("App", "migrateToNamedLayoutOnce failed", it) }
                    // Recovery for wrongly-demoted SimpleCache tracks (guarded).
                    runCatching { storageMigration.recacheFromCacheOnce() }
                        .onFailure { logger.w("App", "recacheFromCacheOnce failed", it) }
                } else {
                    logger.i("App", "storageMigration: skipping — no MANAGE_EXTERNAL_STORAGE yet")
                }
            } finally {
                migrationAttemptInFlight = false
            }
        }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_image_cache"))
                    .maxSizeBytes(100L * 1024 * 1024)
                    .build()
            }
            .crossfade(true)
            .build()
    }

    // NOTE: onTerminate() is only called on emulators by the Android framework,
    // never on real devices — this is a known Android limitation.  It is still
    // the correct hook for orderly resource cleanup in tests and emulator runs.
    override fun onTerminate() {
        downloadManager.dispose()
        super.onTerminate()
    }
}
