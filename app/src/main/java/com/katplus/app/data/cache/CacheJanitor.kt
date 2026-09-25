package com.katplus.app.data.cache

import android.content.Context
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.katplus.app.data.local.dao.DownloadQueueDao
import com.katplus.app.data.local.dao.TrackDao
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One-shot startup maintenance:
 *  - Reset any DOWNLOADING rows to QUEUED (they were left mid-flight by a
 *    process kill; getPendingDownloads only selects QUEUED so they'd be stuck
 *    permanently without this reset).
 *  - Drop COMPLETED rows from the download queue.
 *  - Verify that every `isCached=true` TrackEntity still has its data in
 *    SimpleCache (for HLS/progressive downloads) or on disk (legacy flat files).
 *    Clear the flag for any rows whose data is absent or incomplete.
 *  - Remove orphan files in `audio_cache/` whose track row was deleted.
 *
 * Runs on a single worker thread so a slow disk doesn't block app startup.
 */
@UnstableApi
@Singleton
class CacheJanitor @Inject constructor(
    @ApplicationContext private val context: Context,
    private val trackDao: TrackDao,
    private val downloadQueueDao: DownloadQueueDao
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun runOnce() {
        scope.launch {
            try {
                // Rows stuck in DOWNLOADING mean the process was killed mid-download.
                // Reset them now so the processor picks them up on the next startProcessing().
                downloadQueueDao.resetStuckDownloading()
                Log.d(TAG, "Reset any stuck DOWNLOADING rows to QUEUED")

                downloadQueueDao.clearCompleted()

                // The isCached flag is the source of truth — DownloadManager
                // only sets it after a successful download with byte-count check.
                // Janitor doesn't second-guess HLS entries (segment URLs vs track.id
                // keying makes a clean cross-check impossible without tracking the
                // manifest's segment list). We only validate flat-file paths.
                val cached = trackDao.getCachedTracksSync()
                val knownPaths = mutableSetOf<String>()
                for (track in cached) {
                    val path = track.localFilePath ?: continue
                    if (path.startsWith("http") || path.startsWith("cache://")) {
                        knownPaths += path
                        continue
                    }
                    val file = File(path)
                    if (!file.exists() || file.length() == 0L) {
                        Log.w(TAG, "Cached file missing for ${track.id}, clearing flag")
                        trackDao.markUncached(track.id)
                    } else {
                        knownPaths += file.absolutePath
                    }
                }

                // Orphan sweep: any file in audio_cache/ not referenced by a row.
                val cacheDir = File(context.filesDir, AUDIO_CACHE_DIR)
                if (cacheDir.isDirectory) {
                    val files = cacheDir.listFiles().orEmpty()
                    for (f in files) {
                        if (f.absolutePath !in knownPaths && f.name.endsWith(".bin")) {
                            val deleted = f.delete()
                            if (deleted) Log.d(TAG, "Removed orphan: ${f.name}")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "runOnce failed", e)
            }
        }
    }

    companion object {
        private const val TAG = "CacheJanitor"
        private const val AUDIO_CACHE_DIR = "audio_cache"
    }
}
