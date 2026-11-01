package com.katplus.app.data.cache

import android.content.Context
import androidx.media3.common.util.UnstableApi
import com.katplus.app.data.local.dao.TrackDao
import com.katplus.app.data.storage.CacheStitch
import com.katplus.app.data.local.entity.TrackEntity
import com.katplus.app.data.log.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Rescues downloaded music when the Room metadata is gone but the bytes are
 * still in [SimpleCache]. This happens after a destructive DB migration, a
 * "Clear data" tap that missed the cache dir, or a crash during a schema
 * change.
 *
 * Strategy: ask the SimpleCache for every key it knows about. Each key is the
 * VK track id we used as `customCacheKey`. For every such id without a row in
 * `tracks`, insert a placeholder with `isCached=true` and a stub title — the
 * UI will surface them in the Library tab as "Track <id>" until the next
 * successful `audio.getById` call backfills real metadata.
 *
 * Idempotent: skips ids that already exist (so it's safe to re-run on every
 * cold start). Cheap: a few hundred Room inserts on first launch, zero on
 * subsequent launches.
 */
@UnstableApi
@Singleton
class CacheRecovery @Inject constructor(
    @ApplicationContext private val context: Context,
    private val trackDao: TrackDao,
    private val libraryTrackDao: com.katplus.app.data.local.dao.LibraryTrackDao,
    private val appLogger: AppLogger
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun runOnce() {
        scope.launch {
            try {
                // Skip the scan entirely once Room has been populated successfully.
                // The flag survives across cold starts, so subsequent launches
                // pay zero cost; we only re-run if the user clears app data
                // (or after a destructive migration that wipes the DB).
                //
                // "Wiped" is judged by the TOTAL row count, not the cached count:
                // a user with zero downloads (e.g. right after "clear all cache")
                // has cached=0 too, and re-running then flipped every streamed
                // track with >=256 KB left in SimpleCache to isCached=true via
                // the re-arm branch below. A wiped DB has no rows at all.
                val flagPrefs = context.getSharedPreferences("cache_recovery", Context.MODE_PRIVATE)
                val alreadyRan = flagPrefs.getBoolean(KEY_DONE, false)
                if (alreadyRan && trackDao.countAll() > 0) {
                    return@launch
                }

                val cache = MusicCacheManager.getCache(context)
                val keys = cache.keys
                if (keys.isEmpty()) {
                    appLogger.i(TAG, "no cache keys to recover")
                    flagPrefs.edit().putBoolean(KEY_DONE, true).apply()
                    return@launch
                }

                var inserted = 0
                var librarySeeded = 0
                val rowsToAdd = mutableListOf<com.katplus.app.data.local.entity.LibraryTrackEntity>()
                val knownLibrary = libraryTrackDao.getLibrarySync().map { it.id }.toSet()
                val seedLibrary = knownLibrary.isEmpty()

                for ((index, key) in keys.withIndex()) {
                    // Audit Bug #11 fix: Media3 stores HLS segments in
                    // SimpleCache keyed by their per-segment URL. Treating
                    // each URL as a track id pollutes the DB and (worse)
                    // when those rows are later library-seeded below, they
                    // become un-joinable orphans after the next URL-id
                    // cleanup. Only honor keys that LOOK like a VK track id:
                    // `<digits-or-minus><digits>_<digits>` (owner_id_audio_id).
                    if (!VK_TRACK_ID_PATTERN.matches(key)) continue
                    val cachedSpans = cache.getCachedSpans(key)
                    // K-50 (same class as K-09a): the sum of span lengths says
                    // nothing about whether the spans are contiguous. A download
                    // interrupted after 20% and resumed at 60% has plenty of
                    // bytes and a hole in the middle; marking that row
                    // isCached=true is a permanent lie — it survives restarts and
                    // fails the moment the user goes offline.
                    val fill = CacheStitch.plan(
                        cachedSpans.map { CacheStitch.Span(it.position, it.length, it.file?.length()) }
                    )
                    val totalBytes = fill.totalBytes
                    if (!fill.complete) {
                        appLogger.w(TAG, "skipping key=$key: spans not contiguous (${fill.describe()})")
                        continue
                    }
                    if (totalBytes < MIN_RECOVERY_BYTES) {
                        // Incomplete download (< MIN_RECOVERY_BYTES). Setting isCached=true
                        // on a partial download would show a "cached" indicator that fails
                        // on offline playback. Skip and let the user re-queue.
                        appLogger.w(TAG, "skipping key=$key: only ${totalBytes}B in cache (need >=${MIN_RECOVERY_BYTES}B)")
                        continue
                    }
                    val existing = trackDao.getTrackById(key)
                    if (existing == null) {
                        trackDao.insertTrack(
                            TrackEntity(
                                id = key,
                                title = "Track $key",
                                artist = "Recovered offline",
                                duration = 0L,
                                coverUrl = "",
                                streamUrl = "",
                                isCached = true,
                                localFilePath = "cache://$key"
                            )
                        )
                        inserted++
                    } else if (!existing.isCached) {
                        // Row exists but lost its cache flag — re-arm it so
                        // playback uses the local bytes instead of re-fetching.
                        // Reachable only on the very first pass (flag unset):
                        // after a real wipe there are no rows to re-arm, and the
                        // guard above keeps later launches from ever getting here.
                        trackDao.updateTrack(existing.copy(isCached = true))
                    }
                    // If the user's library is currently empty (typical after
                    // destructive migration), seed it with what we recovered so
                    // the Library tab is not blank. Snapshot the emptiness once
                    // up-front, otherwise the first inserted row would flip the
                    // condition and the rest would be skipped.
                    if (seedLibrary) {
                        rowsToAdd.add(
                            com.katplus.app.data.local.entity.LibraryTrackEntity(
                                trackId = key,
                                position = index
                            )
                        )
                        librarySeeded++
                    }
                }

                if (rowsToAdd.isNotEmpty()) {
                    libraryTrackDao.insertAll(rowsToAdd)
                }

                flagPrefs.edit().putBoolean(KEY_DONE, true).apply()
                appLogger.i(TAG, "recovery: keys=${keys.size} inserted=$inserted librarySeeded=$librarySeeded")
            } catch (e: Exception) {
                appLogger.e(TAG, "recovery failed", e)
            }
        }
    }

    private companion object {
        const val TAG = "CacheRecovery"
        const val KEY_DONE = "recovery_v1_done"

        // Minimum bytes in SimpleCache before we treat a key as a complete
        // track. 256 KB is well below any real audio file but well above the
        // residue a killed download leaves in a single HLS segment.
        const val MIN_RECOVERY_BYTES = 256 * 1024L

        // VK audio ids are `<owner>_<audio>` — both signed integers. Owner
        // can be negative (group ids start with `-`). Matches against the
        // SimpleCache key string so we don't treat HLS segment URLs as if
        // they were tracks.
        val VK_TRACK_ID_PATTERN = Regex("^-?\\d+_\\d+$")
    }
}
