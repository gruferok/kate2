package com.katplus.app.data.cache

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.Downloader
import com.katplus.app.data.local.dao.DownloadQueueDao
import com.katplus.app.data.local.dao.TrackDao
import com.katplus.app.data.local.entity.DownloadQueueEntity
import com.katplus.app.data.local.entity.DownloadStatus
import com.katplus.app.data.remote.model.TrackObject
import com.katplus.app.data.repository.MusicRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.pow

// ─── Progress data class ──────────────────────────────────────────────────────

data class DownloadProgress(
    val totalQueued: Int,
    val completed: Int,
    val failed: Int,
    val current: TrackObject? = null
)

// ─── DownloadManager ─────────────────────────────────────────────────────────

/**
 * Sequential, throttled download queue that caches VK audio tracks to local storage.
 *
 * Concurrency = 1 (one download at a time) to minimise CAPTCHA risk.
 * Inter-download delay = [MIN_GAP_MS]..[MIN_GAP_MS + JITTER_RANGE_MS] randomised.
 *
 * HLS NOTE: VK's `audio.getById` returns signed MP3 URLs in most cases.
 * If the URL ends with `.m3u8` this implementation stores only the manifest URL
 * in `localFilePath` and marks the track as "cached" so the player can still
 * resolve it via the original URL on next play.  Full segment download of HLS
 * playlists is a known limitation documented in the project README.
 */
@UnstableApi
@Singleton
class DownloadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: MusicRepository,
    private val downloadQueueDao: DownloadQueueDao,
    private val trackDao: TrackDao,
    private val okHttpClient: OkHttpClient,
    private val networkAvailability: NetworkAvailability,
    private val appLogger: com.katplus.app.data.log.AppLogger,
    private val externalStorage: com.katplus.app.data.storage.ExternalStorageManager,
    private val likedTrackDao: com.katplus.app.data.local.dao.LikedTrackDao,
    private val libraryTrackDao: com.katplus.app.data.local.dao.LibraryTrackDao,
    private val playlistDao: com.katplus.app.data.local.dao.PlaylistDao,
    private val playlistTrackDao: com.katplus.app.data.local.dao.PlaylistTrackDao,
    private val storageMigration: com.katplus.app.data.storage.StorageMigration,
    private val appSettings: com.katplus.app.data.session.AppSettings,
    private val mp3Transcoder: com.katplus.app.data.storage.Mp3Transcoder
) {

    /**
     * Media3 downloader factory: writes HLS segments / progressive bytes into
     * the same SimpleCache that ExoPlayer reads at playback time, keyed by the
     * MediaItem's customCacheKey (track id). Built lazily so we don't open the
     * cache during DI graph init.
     */
    private val downloaderFactory by lazy {
        val cacheDataSourceFactory = MusicCacheManager.createCacheDataSourceFactory(context)
        // Single-thread executor — enforces our concurrency=1 invariant down at
        // the Media3 layer too, so Media3 doesn't fan out parallel segment fetches.
        DefaultDownloaderFactory(
            cacheDataSourceFactory,
            Executors.newSingleThreadExecutor()
        )
    }

    companion object {
        private const val TAG = "DownloadManager"

        /** Default minimum gap between consecutive downloads (ms). User-overridable via [AppSettings.downloadDelayMs]. */
        const val MIN_GAP_MS = 3_000L

        /** Maximum random jitter added on top of MIN_GAP_MS (ms). */
        const val JITTER_RANGE_MS = 1_400L   // results in 3 000 – 4 400 ms gap

        /** Minimum gap added per retry for jitter base (800 ms as stated in spec). */
        const val RETRY_JITTER_MS = 800L

        /** Maximum number of retry attempts before marking FAILED. */
        const val MAX_RETRIES = 5

        /** Minimum accepted file size (bytes) to consider a download valid. */
        const val MIN_FILE_SIZE_BYTES = 10 * 1024L  // 10 KB

        /** Cap on an embedded ID3 cover. Bigger than this is a decode artefact, not artwork. */
        private const val MAX_EMBEDDED_COVER_BYTES = 4L * 1024 * 1024
    }

    // ── Internal state ────────────────────────────────────────────────────────

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Parent job that owns all parallel worker coroutines. */
    @Volatile private var processorJob: Job? = null

    /**
     * True between [stopAllTransfers] and the next [startProcessing]. Closes the
     * race where a worker registers its downloader in the set AFTER
     * stopAllTransfers snapshotted (so it wasn't cancelled) but BEFORE
     * cancelAndJoin took effect: such a worker re-checks this flag right after
     * add() and self-cancels, instead of entering a blocking download() that
     * would stall cancelAndJoin for a whole track.
     */
    @Volatile private var stopping = false

    /**
     * In-flight OkHttp calls across ALL parallel workers. Each worker adds its
     * call when a progressive transfer starts and removes it when it settles.
     * [cancelAll]/[dispose]/[pauseDownloads] iterate and cancel every one.
     */
    private val activeCalls = java.util.Collections.synchronizedSet(mutableSetOf<Call>())

    /**
     * In-flight Media3 [Downloader]s across all workers. download() is a
     * blocking call inside withContext(IO) that does NOT honour coroutine
     * cancellation, so cancelling [processorJob] alone leaves it writing bytes
     * to SimpleCache — we must cancel() each one explicitly to stop the transfer.
     */
    private val activeDownloaders = java.util.Collections.synchronizedSet(mutableSetOf<Downloader>())

    /**
     * Serialises the "claim next QUEUED row + mark it DOWNLOADING" step so two
     * parallel workers never grab the same row. Only the cheap claim is locked;
     * the actual download runs outside the lock, fully in parallel.
     */
    private val claimMutex = Mutex()

    /**
     * How many rows are downloading right now. An idle worker checks this before
     * exiting: if >0, another worker might still requeue a failed row, so it
     * waits instead of letting the pool shrink prematurely.
     */
    private val activeDownloads = java.util.concurrent.atomic.AtomicInteger(0)

    private val _progressFlow = MutableStateFlow(DownloadProgress(0, 0, 0))
    val progressFlow: StateFlow<DownloadProgress> = _progressFlow.asStateFlow()

    /**
     * True while the worker pool is active. Reactive, reliable pause/resume
     * signal for the UI — unlike `progress.current` it doesn't flicker to false
     * during the inter-download throttle or between parallel workers.
     */
    private val _isProcessing = MutableStateFlow(false)
    val isProcessingFlow: StateFlow<Boolean> = _isProcessing.asStateFlow()

    /**
     * Track IDs currently QUEUED or DOWNLOADING. Drives the per-track sync icon
     * in [TrackCard] without forcing the UI to subscribe to the full queue.
     */
    val queuedTrackIdsFlow: Flow<Set<String>> =
        downloadQueueDao.observeActiveTrackIds().map { it.toSet() }.flowOn(Dispatchers.Default)

    init {
        // Resume any QUEUED items that survived a previous process death.
        // Without this kick, a user who scheduled hundreds of downloads, then
        // killed the app (or rebooted), would see the queue just sit in DB
        // forever — nothing else triggers startProcessing() at cold start.
        scope.launch {
            try {
                // Honour the user's "resume on startup" preference. Off means a
                // kill/reboot leaves the queue parked — no silent download storm
                // competing with the UI (the cause of the earlier scroll jank).
                if (!appSettings.resumeDownloadsOnStartup.value) {
                    appLogger.i(TAG, "init: auto-resume disabled by setting — queue parked")
                    return@launch
                }
                // Reset our own stuck DOWNLOADING rows before reading pending —
                // makes init self-sufficient instead of racing CacheJanitor's
                // resetStuckDownloading() (which runs on a separate scope; if it
                // lost the race, those rows would sit stuck until next cold start).
                runCatching { downloadQueueDao.resetStuckDownloading() }
                // Resume if there's ANY QUEUED row — NOT just rows "ready right
                // now". A multi-playlist queue often has every surviving row in a
                // retry-backoff window (future nextAttemptAt) at relaunch; the old
                // getPendingDownloads(now) check saw an empty ready-list and never
                // started, parking the queue forever. The processor's own
                // backoff-aware wait loop (processQueue) handles the timing.
                val queuedCount = downloadQueueDao.countByStatus(DownloadStatus.QUEUED)
                if (queuedCount > 0) {
                    appLogger.i(TAG, "init: $queuedCount queued downloads — resuming processor")
                    startProcessing()
                }
            } catch (e: Exception) {
                appLogger.w(TAG, "init: pending-resume check failed: ${e.message}")
            }
        }
        // Auto-resume the queue whenever the network comes back. We launch
        // startProcessing() unconditionally — it's idempotent, so no harm if
        // the queue is already running or empty. Still gated by the user's
        // resume preference so "off" really means off.
        scope.launch {
            networkAvailability.online
                .drop(1) // ignore the synchronous initial value
                .filter { it }
                .collect {
                    if (!appSettings.resumeDownloadsOnStartup.value) return@collect
                    appLogger.i(TAG, "network restored — kicking download processor")
                    startProcessing()
                }
        }
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Enqueue a single track. Skips silently if already cached or already in the queue.
     */
    suspend fun enqueueTrack(track: TrackObject) {
        val trackId = track.id ?: return
        // INVARIANT 3: local: tracks are already on disk (imported) and never
        // touch the VK download path. Skip outright so a local row whose file
        // was deleted externally can't get queued → getStreamUrl → FAIL.
        if (trackId.startsWith("local:")) return
        val existing = downloadQueueDao.getDownloadById(trackId)
        if (existing != null && existing.status != DownloadStatus.FAILED) {
            Log.d(TAG, "enqueueTrack: skip $trackId — already queued/downloading/completed")
            return
        }
        val entity = trackDao.getTrackById(trackId)
        if (entity?.isCached == true) {
            // Trust the cached flag ONLY if a real on-disk file backs it. The
            // heal-v2 routine set isCached=true on every track with a streamUrl
            // (to recover from a destructive earlier migration), so a lot of
            // rows now claim cached=true while pointing at an http manifest
            // URL. Allowing re-download for those is exactly what the
            // auto-recache flow needs — otherwise enqueueTrack early-returns
            // and the queue stays empty.
            val lp = entity.localFilePath
            val onDisk = !lp.isNullOrBlank() &&
                !lp.startsWith("http") &&
                !lp.startsWith("cache://") &&
                java.io.File(lp).exists() &&
                java.io.File(lp).length() > 0
            if (onDisk) {
                Log.d(TAG, "enqueueTrack: skip $trackId — already cached on disk")
                return
            }
            Log.d(TAG, "enqueueTrack: $trackId flagged cached but no on-disk file — allowing re-download")
        }
        // A BLANK (not just null) streamUrl means VK has no playable url for
        // this track — it's region-blocked / removed (shown as "Недоступно" in
        // the UI). Queueing it only churns the processor (refresh returns blank
        // → permanent fail). Skip up front; if the user clears the block (VPN
        // off + pull-to-refresh) the row gets a real url and can be re-queued.
        val url = track.streamUrl?.takeIf { it.isNotBlank() } ?: run {
            Log.d(TAG, "enqueueTrack: skip $trackId — no stream url (unavailable)")
            return
        }
        // Persist the metadata row BEFORE queueing. Downloads started from a
        // screen that never wrote to `tracks` (search results, a friend's
        // audio, a playlist opened straight from VK) used to leave the row
        // absent, and then placeDownloadedTrack — which starts with
        // `trackDao.getTrackById(trackId) ?: return false` — rejected a
        // perfectly good file. The bytes downloaded, validation "failed",
        // handleFailure retried up to MAX_RETRIES (re-downloading each time)
        // and the track ended FAILED with nothing saved. upsertFromNetwork
        // only touches network fields, so an existing row keeps its isCached
        // and localFilePath.
        runCatching {
            trackDao.upsertFromNetwork(
                com.katplus.app.data.local.entity.TrackEntity(
                    id = trackId,
                    title = track.title ?: "Unknown Title",
                    artist = track.artist ?: "Unknown Artist",
                    duration = track.duration ?: 0L,
                    coverUrl = track.coverUrl ?: "",
                    streamUrl = url
                )
            )
        }.onFailure { appLogger.w(TAG, "enqueueTrack: metadata upsert failed for $trackId: ${it.message}") }
        downloadQueueDao.insert(
            DownloadQueueEntity(
                trackId = trackId,
                url = url,
                status = DownloadStatus.QUEUED,
                createdAt = System.currentTimeMillis()
            )
        )
        refreshProgress()
        Log.d(TAG, "enqueueTrack: queued $trackId")
    }

    /**
     * Enqueue all not-yet-cached tracks from a playlist. Uses Room's snapshot
     * (already loaded by the UI) so this works offline-or-online uniformly.
     */
    suspend fun enqueuePlaylist(playlistId: String) {
        val tracks = try {
            repository.getPlaylistTracksById(playlistId)
        } catch (e: Exception) {
            Log.e(TAG, "enqueuePlaylist: failed to fetch playlist $playlistId", e)
            return
        }
        tracks.forEach { enqueueTrack(it) }
        Log.d(TAG, "enqueuePlaylist: enqueued ${tracks.size} tracks for playlist $playlistId")
    }

    /**
     * Enqueue all tracks from the user's library that are not yet cached.
     * Reads from Room (instant, offline-safe). The UI's normal refresh cycle
     * keeps the library set up to date — we don't trigger a fresh network
     * call here to avoid burning quota during a large batch download.
     */
    suspend fun enqueueLibrary() {
        val tracks = try {
            repository.getCachedLibrary()
        } catch (e: Exception) {
            Log.e(TAG, "enqueueLibrary: failed to read library from Room", e)
            return
        }
        tracks.forEach { enqueueTrack(it) }
        Log.d(TAG, "enqueueLibrary: enqueued ${tracks.size} tracks")
    }

    /**
     * Start the background download processor if not already running. Idempotent.
     *
     * Synchronously checks-and-sets [processorJob]: the previous version held
     * the lock inside an `scope.launch` block, so two concurrent
     * `startProcessing` calls could BOTH pass the check before either grabbed
     * the lock, leaking a second processor coroutine that drained the same
     * queue in lockstep.
     */
    fun startProcessing() {
        synchronized(this) {
            if (processorJob?.isActive == true) {
                Log.d(TAG, "startProcessing: already running")
                return
            }
            // Fresh start — clear the stopping flag so the new pool's transfers
            // aren't immediately self-cancelled by a leftover stop.
            stopping = false
            // Read the user's concurrency setting at start time (1..8).
            val workers = appSettings.downloadConcurrency.value.coerceIn(1, 8)
            processorJob = scope.launch {
                // coroutineScope so this parent job only completes once every
                // worker has drained — when all workers exit, the queue is done.
                coroutineScope {
                    repeat(workers) { idx -> launch { worker(idx) } }
                }
            }
            _isProcessing.value = true
            // Flip the flag false when the pool drains naturally (all workers
            // exited). cancel()/pause set it false explicitly too.
            processorJob?.invokeOnCompletion { _isProcessing.value = false }
            Log.d(TAG, "startProcessing: processor started with $workers worker(s)")
        }
        // Push the persisted-queue counts to the UI immediately so a resume at
        // cold start shows the progress bar without waiting for the first track.
        scope.launch { runCatching { refreshProgress() } }
    }

    /**
     * Apply a changed concurrency setting LIVE. If the processor is running,
     * restart the worker pool with the new worker count WITHOUT discarding the
     * queue: in-flight rows are reset to QUEUED and re-claimed by the new pool.
     * If nothing is running, this is a no-op — the next start picks up the new
     * value. Lets the Settings slider change the active thread count on the fly.
     */
    suspend fun applyConcurrencyChange() {
        if (processorJob?.isActive != true) return
        stopAllTransfers()
        // cancelAndJoin: wait for the OLD pool to fully wind down (incl. its
        // NonCancellable row resets) before resetting rows + launching the new
        // pool, so old and new workers can't both claim the same row.
        runCatching { processorJob?.cancelAndJoin() }
        processorJob = null
        runCatching { downloadQueueDao.resetStuckDownloading() }
        startProcessing()
        Log.d(TAG, "applyConcurrencyChange: pool restarted at ${appSettings.downloadConcurrency.value} worker(s)")
    }

    /** Number of rows still QUEUED (pending), regardless of backoff window. */
    suspend fun pendingQueueCount(): Int =
        downloadQueueDao.countByStatus(DownloadStatus.QUEUED)

    /**
     * Release all resources held by this manager: cancels the coroutine scope,
     * nulls the in-flight call, and purges the pending queue.
     *
     * NOTE: [onTerminate] is only invoked by the Android framework on emulators,
     * not on real devices.  That is a known Android limitation; the call is still
     * the correct hook for orderly cleanup in tests and emulator runs.
     */
    /** Cancel every in-flight OkHttp call and Media3 downloader across all workers. */
    private fun stopAllTransfers() {
        // Raise the stopping flag BEFORE the snapshot so any transfer that
        // registers a moment later self-cancels at its post-add re-check.
        stopping = true
        // Snapshot then cancel — cancelling triggers the workers' finally blocks
        // which mutate the sets, so we must not iterate them live.
        synchronized(activeCalls) { activeCalls.toList() }.forEach { runCatching { it.cancel() } }
        synchronized(activeDownloaders) { activeDownloaders.toList() }.forEach { runCatching { it.cancel() } }
        activeCalls.clear()
        activeDownloaders.clear()
    }

    fun dispose() {
        stopAllTransfers()
        scope.cancel()
        // Best-effort synchronous DB cleanup — scope is already cancelled so we
        // cannot use a coroutine here; callers should invoke cancelAll() before
        // dispose() when a coroutine context is available.
        Log.d(TAG, "dispose: scope cancelled")
    }

    /**
     * Cancel all in-flight transfers, stop every worker, and DELETE all
     * QUEUED/DOWNLOADING rows from the queue (full clear). Use [pauseDownloads]
     * to stop without discarding the queue.
     */
    suspend fun cancelAll() {
        // Cancel transfers FIRST so the blocking download()/copyTo loops unblock,
        // then cancelAndJoin the worker job so every worker fully winds down
        // (including its NonCancellable row-reset) BEFORE we wipe the queue —
        // otherwise a late reset could re-create a row we just deleted.
        stopAllTransfers()
        runCatching { processorJob?.cancelAndJoin() }
        processorJob = null
        downloadQueueDao.clearPendingAndInFlight()
        refreshProgress()
        Log.d(TAG, "cancelAll: cancelled + queue cleared")
    }

    /**
     * Pause downloads WITHOUT discarding the queue: stop all transfers and
     * workers, then reset any DOWNLOADING rows back to QUEUED so a later
     * [startProcessing] resumes them. The pending rows stay in the DB.
     */
    suspend fun pauseDownloads() {
        stopAllTransfers()
        // Join so workers finish winding down before we reset rows — prevents a
        // late NonCancellable reset from racing a subsequent resume.
        runCatching { processorJob?.cancelAndJoin() }
        processorJob = null
        // Rows mid-flight when we cut the workers are left DOWNLOADING; reset
        // them so resume picks them up (getPendingDownloads selects only QUEUED).
        downloadQueueDao.resetStuckDownloading()
        refreshProgress()
        Log.d(TAG, "pauseDownloads: paused, queue kept")
    }

    /** True if the processor is running. UI uses it to pick pause vs resume. */
    fun isProcessing(): Boolean = processorJob?.isActive == true

    /** Recompute the progress counters from the DB (after an external queue edit). */
    suspend fun refreshProgressNow() = refreshProgress()

    /**
     * Wipes the entire download cache: stops any in-flight transfer, clears
     * the queue, deletes SimpleCache bytes, deletes every downloaded VK file
     * on disk (the named home files under /sdcard/EMO and legacy app-private
     * copies) together with their category links, and resets every Room
     * `isCached=true` flag to `false` (so the UI matches reality). `local:`
     * imports are never touched. Returns the number of tracks whose flag was
     * reset.
     *
     * Intended use: legacy cleanup on devices where the old LRU evictor
     * silently evicted half the cached bytes — the user wants a known-clean
     * baseline before re-downloading the tracks they actually want.
     */
    suspend fun clearAllCache(): Int = withContext(Dispatchers.IO) {
        // 1. Stop the worker so nothing writes mid-wipe.
        cancelAll()
        // 2. Drop ALL download_queue rows (including COMPLETED history).
        downloadQueueDao.deleteAll()
        // 3. Erase SimpleCache content via the Cache API — do NOT call
        //    release()/deleteRecursively. The downloaderFactory and the
        //    ExoPlayer playback chain both cached references to the
        //    SimpleCache instance during their lazy init; releasing it leaves
        //    those references pointing at a `released=true` object, after
        //    which every subsequent op throws IllegalStateException from
        //    SimpleCache.checkState (visible in logs as IllegalStateException
        //    in SegmentDownloader → CacheDataSource.open). removeResource()
        //    on each key wipes the on-disk bytes while keeping the instance
        //    alive and usable.
        try {
            val cache = MusicCacheManager.getCache(context)
            // Snapshot keys to a list — removeResource mutates the underlying
            // collection. Iterating live keys triggers CME.
            val keys = cache.keys.toList()
            for (key in keys) {
                runCatching { cache.removeResource(key) }
            }
            appLogger.i(TAG, "clearAllCache: removed ${keys.size} cache resources (instance kept alive)")
        } catch (e: Exception) {
            appLogger.w(TAG, "clearAllCache: SimpleCache wipe failed", e)
        }
        // 4. Delete the downloaded VK files themselves. Finished downloads no
        //    longer live in SimpleCache: they are named files under
        //    /sdcard/EMO (or legacy app-private copies), so step 3 alone left
        //    them on disk. Un-pointing the rows without deleting them broke
        //    the dialog's promise, orphaned the bytes, and made a re-download
        //    land beside the old file as "Artist - Title (2)". Same path rule
        //    as removeFromCache: only real on-disk paths, never http/cache://.
        //    `local:` rows are the user's own imports and are skipped; a VK
        //    path that a `local:` row also points at is skipped too, so a
        //    shared file can never be deleted out from under an import.
        var deleted = 0
        var undeletable = 0
        runCatching {
            val cachedRows = trackDao.getCachedTracksSync()
            val localPaths = cachedRows.asSequence()
                .filter { it.id.startsWith("local:") }
                .mapNotNull { it.localFilePath?.removePrefix("file://") }
                .toHashSet()
            for (row in cachedRows) {
                if (row.id.startsWith("local:")) continue
                val lp = row.localFilePath
                if (lp.isNullOrBlank() || lp.startsWith("http") || lp.startsWith("cache://")) continue
                val path = lp.removePrefix("file://")
                if (path in localPaths) continue
                val f = File(path)
                if (!f.exists()) continue
                if (runCatching { f.delete() }.getOrDefault(false)) deleted++ else undeletable++
            }
        }.onFailure { appLogger.w(TAG, "clearAllCache: on-disk file sweep failed", it) }
        // 5. Reset every Room flag so the UI doesn't lie about state.
        val reset = trackDao.markAllUncached()
        // 6. Drop the category links of the files deleted in step 4. A full
        //    rebuild rather than per-name removeCategoryLink: link names can
        //    carry a collision suffix that a name match would miss, and the
        //    hard-link / copy fallbacks ("↗ " entries) keep the deleted bytes
        //    alive until they are removed too. The rebuild wipes every link
        //    and relinks only what is still cached (the `local:` imports),
        //    under the same mutex as the per-download link writes.
        try {
            storageMigration.rebuildCategoryTree()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            appLogger.w(TAG, "clearAllCache: category link cleanup failed", e)
        }
        appLogger.i(
            TAG,
            "clearAllCache: reset $reset isCached flags, deleted $deleted files " +
                "(undeletable=$undeletable), queue + SimpleCache wiped"
        )
        refreshProgress()
        reset
    }

    // ── Queue processor ───────────────────────────────────────────────────────

    /**
     * Atomically claim the next ready QUEUED row: under [claimMutex] pick the
     * single next-ready row and immediately flip it to DOWNLOADING so no other
     * worker can take it. Returns the claimed row (already marked DOWNLOADING),
     * or null when nothing is ready right now.
     */
    private suspend fun claimNext(nowMs: Long): DownloadQueueEntity? = claimMutex.withLock {
        val row = downloadQueueDao.getNextPending(nowMs) ?: return null
        val claimed = row.copy(status = DownloadStatus.DOWNLOADING, lastAttemptAt = nowMs)
        downloadQueueDao.update(claimed)
        claimed
    }

    /**
     * One parallel download worker. Claims and processes rows until the queue is
     * genuinely drained (no ready rows, no backoff rows, no other worker still
     * downloading). Multiple of these run concurrently — count is the user's
     * [AppSettings.downloadConcurrency] (1 = the old sequential behaviour).
     */
    private suspend fun worker(workerId: Int) {
        Log.d(TAG, "worker $workerId: started")
        while (currentCoroutineContext().isActive) {
            // Offline → wait for the network rather than burning retries.
            if (!networkAvailability.isOnline()) {
                appLogger.i(TAG, "worker $workerId: offline, waiting for network")
                networkAvailability.online.first { it }
            }
            val now = System.currentTimeMillis()
            val next = claimNext(now)
            if (next == null) {
                // Nothing ready. Maybe rows are in a retry-backoff window, or
                // another worker is mid-download and might requeue a failure.
                val soonest = downloadQueueDao.getNextQueuedAttemptAt(now)
                if (soonest != null) {
                    val wait = (soonest - now).coerceIn(1_000L, 60_000L)
                    delay(wait)
                    continue
                }
                if (activeDownloads.get() > 0) {
                    // A peer is still downloading — it could fail and requeue.
                    // Briefly wait before giving up so the row isn't stranded.
                    delay(500L)
                    continue
                }
                Log.d(TAG, "worker $workerId: queue drained, exiting")
                break
            }
            activeDownloads.incrementAndGet()
            try {
                processOne(next)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                appLogger.e(TAG, "worker $workerId: processOne crashed for ${next.trackId} — escalating", t)
                downloadQueueDao.update(
                    next.copy(
                        status = DownloadStatus.FAILED,
                        retryCount = next.retryCount + 1,
                        lastAttemptAt = System.currentTimeMillis(),
                        errorMessage = "processor crash: ${t.javaClass.simpleName}: ${t.message}"
                    )
                )
            } finally {
                activeDownloads.decrementAndGet()
            }
            // Per-worker throttle: randomised gap so VK's anti-bot heuristics
            // see varied timing. With N workers the aggregate rate is higher —
            // that's the CAPTCHA trade-off the user opts into by raising the
            // concurrency setting above 1.
            val gap = appSettings.downloadDelayMs.value
            delay(gap + (Math.random() * JITTER_RANGE_MS).toLong())
        }
        Log.d(TAG, "worker $workerId: finished")
    }

    private suspend fun processOne(queueEntry: DownloadQueueEntity) {
        val trackId = queueEntry.trackId
        appLogger.i(TAG, "download starting: $trackId attempt=${queueEntry.retryCount + 1}/$MAX_RETRIES")

        // Mark as DOWNLOADING
        downloadQueueDao.update(
            queueEntry.copy(
                status = DownloadStatus.DOWNLOADING,
                lastAttemptAt = System.currentTimeMillis()
            )
        )
        refreshProgress(currentTrackId = trackId)

        try {
            // Refresh stream URL (VK URLs expire after a short window)
            val freshUrl = try {
                repository.getStreamUrl(trackId)
            } catch (e: Exception) {
                appLogger.w(TAG, "getStreamUrl failed for $trackId, using queued url: ${e.message}")
                queueEntry.url
            }

            // Empty / non-http URL → VK has no playable url for this track
            // (removed, region-blocked, anti-bot rejected). Retrying can't fix
            // this — VK won't conjure a url on the next attempt — so throw the
            // PERMANENT marker. handleFailure marks it FAILED immediately
            // instead of burning 5 retries with up-to-32-min backoff, which is
            // what made the queue churn endlessly over unavailable tracks.
            if (freshUrl.isBlank() || !freshUrl.startsWith("http", ignoreCase = true)) {
                throw TrackUnavailableException(trackId)
            }

            val isHls = freshUrl.contains(".m3u8", ignoreCase = true)
            val useExternal = externalStorage.hasPermission() && externalStorage.ensureLayout()
            appLogger.i(TAG, "download in-progress: $trackId type=${if (isHls) "HLS" else "progressive"} external=$useExternal")

            if (!useExternal) {
                // No storage permission: keep the legacy SimpleCache path so
                // playback still works; honesty validation happens at play time.
                if (isHls) downloadHls(trackId, freshUrl) else downloadProgressive(trackId, freshUrl)
                val complete = if (isHls) true else withContext(Dispatchers.IO) {
                    // K-09c: a byte count alone accepted a mid-file island as a
                    // finished download — require complete spans from offset 0.
                    val (spans, known) = MusicCacheManager.getCache(context).spanSnapshot(trackId)
                    SpanValidator.totalBytes(spans) >= MIN_FILE_SIZE_BYTES &&
                        SpanValidator.isComplete(spans, known)
                }
                if (!isHls && !complete) {
                    throw IOException("Download incomplete for $trackId (missing spans in SimpleCache). Will retry.")
                }
                markTrackCached(trackId, localPath = freshUrl)
            } else {
                // External: produce ONE validated real file in .staging, then hand
                // to StorageMigration.placeDownloadedTrack (moves to home + links).
                val ext = if (isHls) "m4a" else if (freshUrl.contains(".m4a", ignoreCase = true)) "m4a" else "mp3"
                val staged = File(
                    externalStorage.stagingDir,
                    "${com.katplus.app.data.storage.LibraryLayout.safeSegment(trackId)}.$ext"
                )
                runCatching { staged.parentFile?.mkdirs() }
                runCatching { if (staged.exists()) staged.delete() }
                val ok = if (isHls) {
                    // Pull every segment + manifest into SimpleCache, then port to
                    // a single decodable .m4a in staging.
                    downloadHls(trackId, freshUrl)
                    storageMigration.portHlsToFile(trackId, freshUrl, staged)
                } else {
                    downloadProgressiveToStaging(trackId, freshUrl, staged)
                }
                if (!ok) throw IOException("Staging produced no file for $trackId")
                // Everything we keep on disk is MP3 (see ensureMp3). Conversion
                // happens in staging, before placement, so the home folder never
                // holds an intermediate.
                val finalFile = ensureMp3(trackId, staged)
                val placed = storageMigration.placeDownloadedTrack(trackId, finalFile)
                if (!placed) throw IOException("Track $trackId failed validation after download")
            }

            downloadQueueDao.update(
                queueEntry.copy(
                    status = DownloadStatus.COMPLETED,
                    lastAttemptAt = System.currentTimeMillis(),
                    nextAttemptAt = null,
                    errorMessage = null
                )
            )
            appLogger.i(TAG, "download completed: $trackId hls=$isHls")

            // Warm the cover into Coil's disk cache under the stable identity
            // key so a track downloaded for offline listening has artwork
            // offline too — even if its row was never scrolled while online.
            // Fire-and-forget: artwork must never affect the download result.
            runCatching {
                val coverUrl = trackDao.getTrackById(trackId)?.coverUrl
                if (!coverUrl.isNullOrBlank() && coverUrl.startsWith("http", ignoreCase = true)) {
                    coil.Coil.imageLoader(context).enqueue(
                        coil.request.ImageRequest.Builder(context)
                            .data(coverUrl)
                            .size(720)
                            .diskCacheKey(CoverCacheKey.track(trackId))
                            .memoryCachePolicy(coil.request.CachePolicy.DISABLED)
                            .build()
                    )
                }
            }

        } catch (e: CancellationException) {
            // User-cancelled or scope cancelled. cancelAll/pause already cancel
            // every active downloader/call across workers; here we just reset
            // THIS row to QUEUED so a re-start picks it up. Do NOT mark cached.
            // (pauseDownloads also resets DOWNLOADING→QUEUED in bulk; this keeps
            // the row correct even on a plain processorJob cancel.)
            appLogger.i(TAG, "download cancelled: $trackId — reset to QUEUED")
            // The coroutine is already cancelled, so a plain suspend DB call
            // would re-throw at its first suspension point — run the reset under
            // NonCancellable so the row doesn't get stranded as DOWNLOADING.
            withContext(NonCancellable) {
                runCatching { downloadQueueDao.update(queueEntry.copy(status = DownloadStatus.QUEUED)) }
            }
            throw e
        } catch (t: Throwable) {
            // Catch Throwable (not just Exception) so an OOM / linkage error /
            // bad-Media3-state error in one track doesn't crash the worker and
            // freeze the whole queue. Wrap as Exception for the existing
            // handleFailure contract.
            val asException = if (t is Exception) t else RuntimeException(t.message, t)
            handleFailure(queueEntry, asException)
        } finally {
            refreshProgress()
        }
    }

    /**
     * Return a staged file that is definitely MP3, converting if it isn't.
     *
     * HLS downloads arrive as AAC in an .m4a, progressive ones are usually
     * already MP3. A file that is MP3 already is never re-encoded — that would
     * be a second lossy generation for no gain — it is only renamed when the
     * container disagrees with the extension.
     *
     * A failed conversion returns the ORIGINAL file. A playable .m4a beats a
     * failed download: the user asked for MP3, not for the track to disappear
     * because one device's decoder choked.
     */
    private suspend fun ensureMp3(trackId: String, staged: File): File {
        if (mp3Transcoder.isAlreadyMp3(staged)) {
            if (staged.extension.equals("mp3", ignoreCase = true)) return staged
            // MP3 payload behind an .m4a name — rename, don't re-encode.
            val renamed = File(staged.parentFile, "${staged.nameWithoutExtension}.mp3")
            runCatching { if (renamed.exists()) renamed.delete() }
            return if (staged.renameTo(renamed)) {
                appLogger.i(TAG, "ensureMp3: $trackId was MP3 inside .${staged.extension} — renamed")
                renamed
            } else staged
        }
        val dest = File(staged.parentFile, "${staged.nameWithoutExtension}.mp3")
        val converted = mp3Transcoder.transcode(staged, dest, mp3TagsFor(trackId))
        if (!converted) {
            appLogger.w(TAG, "ensureMp3: conversion failed for $trackId — keeping ${staged.name}")
            return staged
        }
        runCatching { staged.delete() }
        return dest
    }

    /** ID3 tags for a converted file, so other players show it properly. */
    private suspend fun mp3TagsFor(trackId: String): com.katplus.app.data.storage.Mp3Encoder.Tags {
        val entity = runCatching { trackDao.getTrackById(trackId) }.getOrNull()
        return com.katplus.app.data.storage.Mp3Encoder.Tags(
            title = entity?.title,
            artist = entity?.artist,
            albumArt = coverBytesFor(trackId, entity?.customCoverPath)
        )
    }

    /**
     * Cover bytes to embed, if we can get them without a network call: a
     * user-set cover first, otherwise whatever the download already warmed into
     * Coil's disk cache under the track's stable key. Null is fine — a missing
     * cover must never fail a conversion.
     */
    private fun coverBytesFor(trackId: String, customCoverPath: String?): ByteArray? {
        customCoverPath?.takeIf { it.isNotBlank() }?.let { path ->
            runCatching { File(path).takeIf { it.exists() && it.length() > 0 }?.readBytes() }
                .getOrNull()?.let { return it }
        }
        return runCatching {
            val cache = coil.Coil.imageLoader(context).diskCache ?: return null
            cache.openSnapshot(CoverCacheKey.track(trackId))?.use { snapshot ->
                snapshot.data.toFile().takeIf { it.length() in 1..MAX_EMBEDDED_COVER_BYTES }?.readBytes()
            }
        }.getOrNull()
    }

    /**
     * Run [Downloader.download] on an IO thread but make it cancellable: the
     * Media3 downloader takes a [Downloader.ProgressListener] and runs
     * synchronously — we wrap it so coroutine cancellation maps to
     * [Downloader.cancel].
     */
    private suspend fun downloadHls(
        trackId: String,
        m3u8Url: String
    ) = withContext(Dispatchers.IO) {
        // NOTE: Media3 forbids customCacheKey for HLS/DASH download requests
        // (`IllegalArgumentException: customCacheKey must be null for type: 2`).
        // HLS caches each segment by the segment's own URL, which works for VK
        // because segment URLs are stable even when the master manifest URL
        // gets re-signed on each getStreamUrl call.
        val request = DownloadRequest.Builder(trackId, Uri.parse(m3u8Url))
            .setMimeType(MimeTypes.APPLICATION_M3U8)
            .build()
        val downloader = downloaderFactory.createDownloader(request)
        activeDownloaders.add(downloader)
        try {
            // Closes the late-registration window deterministically: if a stop
            // (pause/cancel/concurrency change) is in progress, this downloader
            // may have registered AFTER stopAllTransfers' snapshot, so cancel it
            // ourselves rather than entering a blocking download() that would
            // stall cancelAndJoin. ensureActive() additionally handles a plain
            // coroutine cancel that already propagated.
            if (stopping) { downloader.cancel(); throw CancellationException("stopping") }
            ensureActive()
            downloader.download(null /* progress listener */)
        } finally {
            activeDownloaders.remove(downloader)
        }
    }

    /**
     * Stream a progressive (mp3) download straight into /sdcard/EMO/_audio/.
     * Uses OkHttp so we keep our existing connection/retry policy and we can
     * tear down the request via the [activeCalls] registry when the user cancels.
     * Returns the destination file's absolute path on success, or throws.
     */
    private suspend fun downloadProgressiveToStaging(
        trackId: String,
        url: String,
        staged: File
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching { staged.parentFile?.mkdirs() }
        val tmp = File(staged.parentFile, "${staged.name}.part")
        runCatching { if (tmp.exists()) tmp.delete() }

        val request = Request.Builder().url(url).build()
        val call = okHttpClient.newCall(request)
        activeCalls.add(call)
        try {
            // Bail if a stop/cancel landed between claim and registration.
            if (stopping) { call.cancel(); throw CancellationException("stopping") }
            ensureActive()
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code} for $trackId")
                }
                val body = resp.body ?: throw IOException("Empty body for $trackId")
                tmp.outputStream().use { out ->
                    body.byteStream().use { it.copyTo(out) }
                }
            }
        } finally {
            // Remove from the active set whether we succeeded or threw, so
            // cancelAll/pause never act on a stale, already-finished call.
            activeCalls.remove(call)
        }
        if (tmp.length() < MIN_FILE_SIZE_BYTES) { runCatching { tmp.delete() }; return@withContext false }
        // Atomic rename within the staging dir so a process kill never leaves a
        // partial file under the final staging name that looks complete.
        if (!tmp.renameTo(staged)) {
            throw IOException("Atomic rename failed for $trackId staging (${tmp.name} -> ${staged.name})")
        }
        true
    }

    private suspend fun downloadProgressive(
        trackId: String,
        url: String
    ) = withContext(Dispatchers.IO) {
        // For progressive (mp3) the URL itself is signed and changes per call,
        // so we DO want a stable custom cache key — but only at the MediaItem
        // level for playback. The DownloadRequest builder accepts customCacheKey
        // for progressive type without issue.
        val request = DownloadRequest.Builder(trackId, Uri.parse(url))
            .setCustomCacheKey(trackId)
            .build()
        val downloader = downloaderFactory.createDownloader(request)
        activeDownloaders.add(downloader)
        try {
            if (stopping) { downloader.cancel(); throw CancellationException("stopping") }
            ensureActive()
            downloader.download(null)
        } finally {
            activeDownloaders.remove(downloader)
        }
    }

    /**
     * Mark a track as cached. We store the original URL as [localFilePath] so
     * MusicViewModel.playTrack can pass it back to ExoPlayer; the actual bytes
     * live in SimpleCache and are looked up by [customCacheKey] = trackId.
     *
     * Only called AFTER the byte-count verification in processOne confirms the
     * download is complete — never called on a partial write.
     */
    private suspend fun markTrackCached(trackId: String, localPath: String) {
        val trackEntity = trackDao.getTrackById(trackId) ?: run {
            appLogger.w(TAG, "markTrackCached: TrackEntity missing for $trackId — isCached not set")
            return
        }
        // Legacy SimpleCache path only (no MANAGE_EXTERNAL_STORAGE). The named
        // home-file placement is done explicitly by placeDownloadedTrack in the
        // external branch; here we just record the cache-backed URL.
        trackDao.updateTrack(trackEntity.copy(isCached = true, localFilePath = localPath))
        appLogger.i(TAG, "isCached=true committed for $trackId (legacy cache path)")
    }

    /**
     * Thrown when VK has no playable URL for a track (removed / region-blocked /
     * anti-bot). A permanent condition — [handleFailure] marks it FAILED with no
     * retries so the queue doesn't churn over it.
     */
    private class TrackUnavailableException(trackId: String) :
        IOException("Stream URL unavailable for $trackId (VK returned empty/invalid url)")

    private suspend fun handleFailure(queueEntry: DownloadQueueEntity, cause: Exception) {
        // K-35: the verdict comes from DownloadFailurePolicy (pure +
        // unit-tested); this function only maps it onto the queue row.
        // `stopping` is checked FIRST there: pauseDownloads()/
        // applyConcurrencyChange() abort in-flight transfers with ordinary
        // exceptions ("Canceled", "stream closed") BEFORE the worker sees its
        // CancellationException — in that window the failure is OUR OWN stop,
        // not the track's fault, and must not burn a retry attempt.
        val action = DownloadFailurePolicy.classify(
            stopping = stopping,
            trackUnavailable = cause is TrackUnavailableException,
            httpCode = extractHttpResponseCode(cause),
            online = networkAvailability.isOnline(),
            networkException = isNetworkException(cause)
        )
        when (action) {
            DownloadFailurePolicy.Action.REQUEUE_IMMEDIATE -> {
                appLogger.i(TAG, "download interrupted by pause/stop: ${queueEntry.trackId} — re-queued, attempt kept")
                runCatching {
                    downloadQueueDao.update(
                        queueEntry.copy(status = DownloadStatus.QUEUED, lastAttemptAt = System.currentTimeMillis())
                    )
                }
            }

            DownloadFailurePolicy.Action.FAIL_PERMANENT -> if (cause is TrackUnavailableException) {
                // Permanently unavailable (no VK url) — fail immediately, never retry.
                appLogger.w(TAG, "download FAILED permanently (unavailable): ${queueEntry.trackId}")
                downloadQueueDao.update(
                    queueEntry.copy(
                        status = DownloadStatus.FAILED,
                        retryCount = MAX_RETRIES,
                        lastAttemptAt = System.currentTimeMillis(),
                        errorMessage = "Трек недоступен (нет ссылки от VK)"
                    )
                )
                // Persist the unavailability so a mass re-cache doesn't resurrect
                // this row (FAILED→QUEUED→FAILED) until the next library refresh —
                // a blank streamUrl makes the next enqueueTrack skip it outright and
                // the UI badge it "Недоступно". A later pull-to-refresh restores a
                // real url if VK serves the track again (e.g. VPN toggled).
                runCatching { trackDao.clearStreamUrl(queueEntry.trackId) }
            } else {
                // HTTP 4xx — server responded with rejection (track removed,
                // geo-blocked, access denied). Retrying won't fix it. Fail
                // immediately so the loop doesn't churn forever.
                val httpCode = extractHttpResponseCode(cause)
                appLogger.e(TAG, "download FAILED permanently (HTTP $httpCode): ${queueEntry.trackId} — ${cause.message}")
                downloadQueueDao.update(
                    queueEntry.copy(
                        status = DownloadStatus.FAILED,
                        retryCount = queueEntry.retryCount + 1,
                        lastAttemptAt = System.currentTimeMillis(),
                        errorMessage = "HTTP $httpCode: ${cause.message}"
                    )
                )
            }

            // A failure caused by the device being offline is NOT the track's fault.
            // We don't burn one of its retry attempts — re-queue without bumping
            // retryCount so the song doesn't end up FAILED after a few tunnel
            // entrances during the user's commute. The processor loop will block
            // waiting for the network anyway.
            DownloadFailurePolicy.Action.REQUEUE_LATER -> {
                appLogger.w(TAG, "download paused (no network): ${queueEntry.trackId} — will resume when online")
                downloadQueueDao.update(
                    queueEntry.copy(
                        status = DownloadStatus.QUEUED,
                        lastAttemptAt = System.currentTimeMillis(),
                        nextAttemptAt = System.currentTimeMillis() + 5_000L,
                        errorMessage = "no network: ${cause.message}"
                    )
                )
            }

            DownloadFailurePolicy.Action.BURN_ATTEMPT -> {
                val newRetry = queueEntry.retryCount + 1
                appLogger.w(TAG, "download failed ${queueEntry.trackId} attempt=$newRetry: ${cause.message}", cause)
                if (newRetry < MAX_RETRIES) {
                    // Exponential backoff: 2^retry minutes, capped at 32 min
                    val backoffMs = (2.0.pow(newRetry.toDouble()) * 60 * 1000).toLong()
                        .coerceAtMost(32 * 60 * 1000L)
                    downloadQueueDao.update(
                        queueEntry.copy(
                            status = DownloadStatus.QUEUED,
                            retryCount = newRetry,
                            lastAttemptAt = System.currentTimeMillis(),
                            nextAttemptAt = System.currentTimeMillis() + backoffMs,
                            errorMessage = cause.message
                        )
                    )
                } else {
                    appLogger.e(TAG, "download permanently failed: ${queueEntry.trackId} after $newRetry attempts")
                    downloadQueueDao.update(
                        queueEntry.copy(
                            status = DownloadStatus.FAILED,
                            retryCount = newRetry,
                            lastAttemptAt = System.currentTimeMillis(),
                            errorMessage = cause.message
                        )
                    )
                }
            }
        }
    }

    /**
     * Walks the cause chain looking for Media3's `HttpDataSource$InvalidResponseCodeException`
     * (or anything else exposing a `responseCode` field). Returns the HTTP code
     * the server actually returned, or null if this was a non-HTTP failure
     * (DNS error, socket timeout, etc.).
     */
    private fun extractHttpResponseCode(cause: Throwable?): Int? {
        var t: Throwable? = cause
        var depth = 0
        while (t != null && depth < 8) {
            // Best-case: Media3's InvalidResponseCodeException has a public
            // `responseCode` field. Reflection avoids a hard import of the
            // @UnstableApi class.
            try {
                val f = t.javaClass.getField("responseCode")
                val code = f.getInt(t)
                if (code in 100..599) return code
            } catch (_: Throwable) { /* not that class */ }
            // Fallback: parse "Response code: 404" out of the message — Media3
            // formats it this way in older versions.
            val match = Regex("""response code:?\s*(\d{3})""", RegexOption.IGNORE_CASE)
                .find(t.message.orEmpty())
            if (match != null) return match.groupValues[1].toIntOrNull()
            t = t.cause
            depth++
        }
        return null
    }

    private fun isNetworkException(cause: Exception): Boolean {
        val msg = cause.message?.lowercase().orEmpty()
        // Our own byte-count verifier (processOne) throws IOException with
        // this prefix when Media3 returns from download() without writing
        // bytes. That's NOT a network outage — usually a server-side issue
        // or a 404 the downloader silently swallowed. Let it burn retry
        // attempts so it eventually FAILS instead of looping forever.
        if ("download incomplete" in msg) return false

        if (cause is IOException) {
            // Media3 wraps connection errors in HttpDataSourceException
            // (subclass of IOException). Real network outages have the
            // hostname/timeout phrases below; anything else is a server-side
            // issue and should go through the MAX_RETRIES path.
            return "unable to resolve host" in msg ||
                "timeout" in msg ||
                "no address associated" in msg ||
                "failed to connect" in msg ||
                "software caused connection abort" in msg ||
                "network is unreachable" in msg ||
                "connection reset" in msg
        }
        return false
    }

    // ── Progress helpers ──────────────────────────────────────────────────────

    private suspend fun refreshProgress(currentTrackId: String? = null) {
        // Single GROUP BY query instead of three COUNT round-trips. On a
        // bulk download this is ~3x cheaper per status update tick.
        val counts = downloadQueueDao.countsByStatus().associate { it.status to it.count }
        val total = counts.values.sum()
        val completed = counts[DownloadStatus.COMPLETED] ?: 0
        val failed = counts[DownloadStatus.FAILED] ?: 0
        val currentTrack = currentTrackId?.let { id ->
            trackDao.getTrackById(id)?.let { entity ->
                TrackObject(
                    id = entity.id,
                    title = entity.title,
                    artist = entity.artist,
                    duration = entity.duration,
                    coverUrl = entity.coverUrl,
                    streamUrl = entity.streamUrl
                )
            }
        }
        _progressFlow.value = DownloadProgress(
            totalQueued = total,
            completed = completed,
            failed = failed,
            current = currentTrack
        )
    }

}
