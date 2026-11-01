package com.katplus.app.data.storage

import android.content.Context
import androidx.media3.common.util.UnstableApi
import com.katplus.app.data.cache.MusicCacheManager
import com.katplus.app.data.local.dao.LibraryTrackDao
import com.katplus.app.data.local.dao.LikedTrackDao
import com.katplus.app.data.local.dao.PlaylistDao
import com.katplus.app.data.local.dao.PlaylistTrackDao
import com.katplus.app.data.local.dao.TrackDao
import com.katplus.app.data.log.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One-shot migration that pulls everything from internal SimpleCache into
 * `/sdcard/EMO/_audio/` and rebuilds the visible category trees (My Music,
 * Liked, Playlists) as symlinks (or .m3u8 fallback) into the audio pool.
 *
 * Idempotent: persists `migration_v1_done=true` in SharedPreferences after
 * a successful run. Subsequent calls return immediately.
 *
 * Strategy per cached track:
 *  1. Walk SimpleCache spans for the customCacheKey (== trackId).
 *  2. Concatenate spans into one blob and write to `_audio/<trackId>.<ext>`.
 *     Extension defaults to `mp3` if no inference is possible. For HLS
 *     downloads the per-segment cache keys don't match the trackId, so we
 *     skip them — falling back to `isCached=false` so the user re-downloads.
 *  3. Update TrackEntity.localFilePath to the absolute path, leave
 *     isCached=true.
 *  4. Create symlinks in My Music / Liked / per-playlist for every category
 *     this track belongs to.
 */
@UnstableApi
@Singleton
class StorageMigration @Inject constructor(
    @ApplicationContext private val context: Context,
    private val esm: ExternalStorageManager,
    private val trackDao: TrackDao,
    private val libraryTrackDao: LibraryTrackDao,
    private val likedTrackDao: LikedTrackDao,
    private val playlistDao: PlaylistDao,
    private val playlistTrackDao: PlaylistTrackDao,
    private val appLogger: AppLogger,
    private val okHttpClient: okhttp3.OkHttpClient,
    private val mp3Transcoder: Mp3Transcoder
) {

    /**
     * Live progress of [convertLibraryToMp3Once], for the settings screen.
     * Null while nothing is converting.
     */
    private val _mp3ConversionStatus = MutableStateFlow<String?>(null)
    val mp3ConversionStatus: StateFlow<String?> = _mp3ConversionStatus.asStateFlow()

    /**
     * FIX-01 / R1 (reviews `5_V11`, `4_V13`, `2_V14`): one writer per track in
     * the pool. `portHlsTrack` and `movePoolFile` stage into
     * `<id>.<ext>.part`, i.e. a DETERMINISTIC name per track, and they are
     * reachable from two flows that do not share the download claim-lock
     * (`recacheFromCacheOnce` / `migrateHlsOnce` / the download worker). Two
     * concurrent writers would truncate each other's `O_TRUNC` stream and the
     * second `rename` would publish a splice of both. Keyed by trackId, so
     * different tracks still port in parallel.
     *
     * Entries are never removed: the map is bounded by the number of distinct
     * tracks touched in a session, and a `Mutex` per track is 32 bytes.
     */
    private val portLocks =
        java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    private fun portMutex(trackId: String): kotlinx.coroutines.sync.Mutex =
        portLocks.computeIfAbsent(trackId) { kotlinx.coroutines.sync.Mutex() }

    /**
     * Serialises all writes into the EMO category trees (My Music / Liked /
     * Playlists). [rebuildCategoryLinks] does deleteRecursively + mkdirs while
     * [linkSingleTrackEverywhere] (fired per-download from DownloadManager's own
     * scope) writes links — without this lock a just-created link could be wiped
     * by a concurrent rebuild, leaving "holes" in the category folders until the
     * next cold start.
     */
    private val categoryLinkMutex = Mutex()

    /**
     * Guards the "recover the tree if the user wiped /sdcard/EMO" rebuild so it
     * runs at most ONCE per process. [migrateOnce] is called from App.onCreate
     * AND from ProcessLifecycleOwner.onStart, so an unguarded rebuild fired on
     * every foreground transition — and on FUSE (/sdcard) symlinks/hard links
     * are rejected, so relinking falls back to COPYING each audio file. That
     * turned every app-resume into multi-GB of disk I/O on a large library.
     */
    @Volatile private var categoryRebuildDoneThisProcess = false

    /** Prevents the onCreate chain and the onStart retry from running the
     *  named-layout recovery concurrently on a fresh device's first launch. */
    private val recacheInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * One-shot rescue for `.m4a` files that contain MP3 frames inside their
     * `mdat` (a bug in older `remuxTsToM4a`: VK occasionally serves HLS
     * streams whose audio track is MP3 rather than AAC; the old remux
     * blindly forced output mime to `audio/mp4a-latm`, producing files
     * where MediaMuxer wrote an AAC-flavored `moov` around raw MP3 bytes).
     * ExoPlayer's MP4 extractor reads the AAC config, tries to decode MP3
     * bytes as AAC, gets garbage and bails out after ~2 sec.
     *
     * Strategy: scan every .m4a in `_audio/`, peek inside `mdat`, and if the audio
     * starts with the MP3 sync word (0xFFFB / 0xFFFA), copy the mdat
     * payload out to `<id>.mp3` and update the matching Room row's
     * `localFilePath`. The original `.m4a` is then deleted.
     *
     * Guarded by [KEY_M4A_TO_MP3_DONE] so it runs at most once per device.
     */
    suspend fun rescueMislabeledMp3Once() = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_M4A_TO_MP3_DONE, false)) return@withContext
        if (!esm.hasPermission()) return@withContext
        val pool = esm.audioPoolDir
        if (!pool.exists()) {
            prefs.edit().putBoolean(KEY_M4A_TO_MP3_DONE, true).apply()
            return@withContext
        }
        val m4aFiles = pool.listFiles { f -> f.extension.equals("m4a", ignoreCase = true) }
            .orEmpty()
        if (m4aFiles.isEmpty()) {
            prefs.edit().putBoolean(KEY_M4A_TO_MP3_DONE, true).apply()
            return@withContext
        }
        appLogger.i(TAG, "rescueMislabeledMp3Once: scanning ${m4aFiles.size} .m4a files")
        var converted = 0
        var skipped = 0
        for (m4a in m4aFiles) {
            try {
                val mdatRange = locateMdat(m4a)
                if (mdatRange == null) { skipped++; continue }
                val (mdatStart, mdatEnd) = mdatRange
                val payloadLen = (mdatEnd - mdatStart).coerceAtLeast(0L)
                if (payloadLen < 1024L) { skipped++; continue }
                // Peek first 4 bytes of mdat payload.
                val firstBytes = ByteArray(4)
                java.io.RandomAccessFile(m4a, "r").use { raf ->
                    raf.seek(mdatStart)
                    raf.readFully(firstBytes)
                }
                val isMp3 = (firstBytes[0].toInt() and 0xFF) == 0xFF &&
                    ((firstBytes[1].toInt() and 0xE0) == 0xE0) &&
                    // Layer bits: 01 (Layer III) or 10 (Layer II)
                    ((firstBytes[1].toInt() and 0x06) == 0x02 || (firstBytes[1].toInt() and 0x06) == 0x04)
                if (!isMp3) { skipped++; continue }
                // Extract mdat payload → .mp3.
                val trackId = m4a.nameWithoutExtension
                val mp3File = File(pool, "$trackId.mp3")
                // K-06 class: write the extracted payload to `.part` and publish
                // it with a rename. Opening <id>.mp3 directly would truncate an
                // already-valid MP3 for the same track before the new payload is
                // known to be complete. `.part` is filtered out by every scanner
                // that walks the pool (`exts` lookup), so it is never mistaken
                // for a finished file.
                // `.extract.part` (not `.mp3.part`): movePoolFile stages the
                // same track's `<id>.mp3.part` in the same directory, and the two
                // passes are not serialised by the port mutex — a shared name
                // would let one truncate the other's bytes.
                val mp3Part = File(pool, "$trackId.mp3.extract.part")
                runCatching { if (mp3Part.exists()) mp3Part.delete() }
                java.io.RandomAccessFile(m4a, "r").use { src ->
                    src.seek(mdatStart)
                    mp3Part.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var remaining = payloadLen
                        while (remaining > 0) {
                            val toRead = minOf(buf.size.toLong(), remaining).toInt()
                            val n = src.read(buf, 0, toRead)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                }
                // K-07: the copy loop above stops on a short read (`n <= 0`), and
                // the old code deleted the source regardless — so an unreadable
                // or truncated .m4a was destroyed while the .mp3 it left behind
                // was incomplete. Verify the extracted payload first; on a short
                // read keep the original and discard the partial output.
                if (mp3Part.length() < payloadLen) {
                    runCatching { mp3Part.delete() }
                    throw java.io.IOException(
                        "short mdat read: ${mp3Part.length()} of $payloadLen bytes"
                    )
                }
                // Best-effort only — see [syncBestEffort]; the payload length
                // was already verified above, and that is what gates the publish.
                syncBestEffort(mp3Part)
                if (!mp3Part.renameTo(mp3File)) {
                    runCatching { mp3Part.delete() }
                    throw java.io.IOException("could not publish ${mp3Part.name} -> ${mp3File.name}")
                }
                // Promote in Room: update row's localFilePath if track id matches.
                // K-07: this used to swallow every failure and delete the source
                // anyway, leaving a row that pointed at a file we then deleted.
                // A failed update must abort the conversion, not the file.
                // B3 / R4 / FIX-03: `true` must mean "the row now points at the
                // new file", not "no exception was thrown". The previous shape
                // returned `true` when `entity == null` — and the code then went
                // on to `m4a.delete()`. That is reachable: `trackId` is the
                // SANITISED file name (`local_<uuid>.m4a` for a `local:<uuid>`
                // row), so an imported track whose payload looks like MP3 would
                // have its only copy deleted while the row keeps pointing at it.
                val reassigned = runCatching {
                    val entity = trackDao.getTrackById(trackId)
                    val promoted = entity != null && entity.localFilePath == m4a.absolutePath
                    if (promoted) {
                        trackDao.updateTrack(entity!!.copy(localFilePath = mp3File.absolutePath))
                    }
                    promoted
                }.getOrElse { e ->
                    appLogger.w(TAG, "rescueMislabeledMp3Once: ${m4a.name} Room update failed: ${e.message}")
                    false
                }
                // K-07 refinement: on a failed Room update the published `.mp3`
                // is KEPT, and the `.m4a` is kept too. The payload was verified
                // complete before the rename, so the only thing a delete could
                // achieve here is the old data-loss class in a new place —
                // `mp3File` may have replaced an already-good MP3, and the row
                // still points at the `.m4a`, which this run must not touch.
                if (!reassigned) {
                    appLogger.w(
                        TAG,
                        "rescueMislabeledMp3Once: ${m4a.name} has no row pointing at it " +
                            "(or the row moved) — keeping both files"
                    )
                    throw java.io.IOException("no row points at ${m4a.name}")
                }
                m4a.delete()
                converted++
            } catch (e: Exception) {
                appLogger.w(TAG, "rescueMislabeledMp3Once: ${m4a.name} failed: ${e.message}")
                skipped++
            }
        }
        prefs.edit().putBoolean(KEY_M4A_TO_MP3_DONE, true).apply()
        appLogger.i(TAG, "rescueMislabeledMp3Once: converted=$converted skipped=$skipped")
    }

    /**
     * Walks MP4 atom structure to find the byte range of `mdat` data
     * (payload, NOT including the header). Supports 32-bit and 64-bit
     * extended size headers. Returns (payloadStart, payloadEnd) or null.
     */
    private fun locateMdat(file: File): Pair<Long, Long>? {
        java.io.RandomAccessFile(file, "r").use { raf ->
            val fileSize = raf.length()
            var pos = 0L
            while (pos + 8 <= fileSize) {
                raf.seek(pos)
                val sizeHi = (raf.readInt().toLong()) and 0xFFFFFFFFL
                val typeBytes = ByteArray(4)
                raf.readFully(typeBytes)
                val type = String(typeBytes, Charsets.ISO_8859_1)
                val (boxSize, headerLen) = when (sizeHi) {
                    1L -> {
                        val ext = raf.readLong()
                        ext to 16L
                    }
                    0L -> (fileSize - pos) to 8L  // box extends to EOF
                    else -> sizeHi to 8L
                }
                if (type == "mdat") {
                    val payloadStart = pos + headerLen
                    val declaredEnd = pos + boxSize
                    // FIX-02 (review `5_V11`): clamping the declared end to
                    // `fileSize` made a TRUNCATED file look complete — the
                    // extraction then copied the surviving prefix, `length()`
                    // matched the (clamped) payload length, and the caller
                    // deleted the source. A box that claims more bytes than the
                    // file holds is a damaged file: report "no mdat" so the
                    // caller skips it and keeps everything.
                    if (declaredEnd > fileSize) {
                        appLogger.w(
                            TAG,
                            "locateMdat: ${file.name} mdat truncated " +
                                "(declared end $declaredEnd, file $fileSize)"
                        )
                        return null
                    }
                    return Pair(payloadStart, declaredEnd)
                }
                pos += boxSize
                if (boxSize <= 0) break
            }
        }
        return null
    }

    /**
     * R3 (`4_V13`) / FIX-01 (`5_V11`) — BEST-EFFORT durability barrier.
     *
     * "Write, rename, done" is not atomic on flash: the rename can reach the
     * directory before the data reaches the device, and a power loss then leaves
     * a published file with the right NAME and the wrong LENGTH that every
     * `length() > 0` check in this codebase accepts.
     *
     * DECISION, recorded here and in `1_V14` §7 (not hidden in a comment that
     * promises more than the code does): **a failed fsync does not abort the
     * publish**. Android's emulated `/sdcard` is a FUSE mount and can reject
     * `fsync` depending on volume and driver; making the call fatal would turn
     * "durability is best effort" into "caching does not work on this device",
     * which is worse than the defect. What actually gates a publish is the
     * content check around it (every segment concatenated, payload length
     * matched, `validatePlayable` at the end) — fsync only narrows the
     * power-loss window. A rejection is logged so device test `#18` can show
     * which volumes reject it.
     */
    private fun syncBestEffort(f: File): Boolean =
        runCatching { java.io.RandomAccessFile(f, "rw").use { it.fd.sync() } }
            .onFailure { appLogger.w(TAG, "fsync not available for ${f.name}: ${it.message}") }
            .isSuccess

    /**
     * R2 / rule 34: delete `*.part` / `*.swap` scratch files older than
     * [TEMP_MAX_AGE_MS] from every directory this class stages into — the audio
     * pool, `.staging`, and the home category folders (where
     * [placeDownloadedTrack] stages `candidate.part`).
     *
     * Age, not existence, is the criterion: a live port writes its `.part` for
     * seconds, so anything older than six hours cannot belong to a running
     * operation — and because writers are also serialised per track by
     * [portMutex], the sweeper can never race a writer of the same track even in
     * the pathological "port hung for six hours" case (the mutex is not held by
     * the sweeper, so the worst outcome is a failed rename and a clean abort).
     */
    private fun sweepStaleTempFiles() {
        val cutoff = System.currentTimeMillis() - TEMP_MAX_AGE_MS
        var swept = 0
        val dirs = buildList {
            add(esm.audioPoolDir)
            add(esm.stagingDir)
            add(esm.myMusicDir)
            add(esm.likedDir)
            add(esm.playlistsDir)
            addAll(esm.playlistsDir.listFiles()?.filter { it.isDirectory }.orEmpty())
        }
        dirs.forEach { dir ->
            dir.listFiles().orEmpty().forEach { f ->
                val isTemp = f.name.endsWith(".part", ignoreCase = true) ||
                    f.name.endsWith(".swap", ignoreCase = true)
                if (isTemp && f.isFile && f.lastModified() in 1..cutoff) {
                    if (runCatching { f.delete() }.getOrDefault(false)) swept++
                }
            }
        }
        if (swept > 0) appLogger.i(TAG, "sweepStaleTempFiles: removed $swept stale temp file(s)")
    }

    /**
     * Idempotent reconciliation: walk every track marked `isCached=true` and
     * verify that an on-disk file actually backs the claim. For each row:
     *  - If `localFilePath` already points at a non-http file that exists,
     *    leave it alone.
     *  - Else, probe `EMO/_audio/<id>.<ext>` for each common audio extension.
     *    If found, REWRITE `localFilePath` to that real file (no more
     *    stale-URL playback path).
     *  - Else, `markUncached`. The cache icon then disappears and the UI
     *    matches reality.
     *
     * Cheap: only walks isCached rows. Runs every cold start — no SharedPrefs
     * guard, because download/migration can produce new phantom rows at any
     * time and we want the next launch to clean them up.
     */
    suspend fun reconcileCacheWithDisk() = withContext(Dispatchers.IO) {
        if (!esm.hasPermission()) return@withContext
        // R2 (`4_V13`) / 3.1 (`2_V14`) / rule 34: every temporary file this
        // class creates (`*.part`, `*.swap`) is owned by THIS sweeper. Run it on
        // the cold-start pass: a killed port otherwise leaves 3–9 MB per track
        // invisible to the UI and to every scanner (they filter temp files out
        // by design), which is exactly the state that makes K-06 worse.
        sweepStaleTempFiles()
        val pool = esm.audioPoolDir
        if (!pool.exists()) return@withContext
        val exts = AUDIO_EXTS
        val cached = trackDao.getCachedTracksSync()
        var fixed = 0
        var dropped = 0
        for (t in cached) {
            if (t.id.startsWith("local:")) continue
            val lp = t.localFilePath
            // Already pointing at a real on-disk file → done.
            if (!lp.isNullOrBlank() && !lp.startsWith("http") && !lp.startsWith("cache://")) {
                val f = File(lp)
                if (f.exists() && f.length() > 0) continue
            }
            // Probe canonical file by id convention.
            val safeId = t.id.replace('/', '_').replace(':', '_')
            val onDisk = exts
                .map { ext -> File(pool, "$safeId.$ext") }
                .firstOrNull { it.exists() && it.length() > 0 }
            if (onDisk != null) {
                trackDao.updateTrack(t.copy(localFilePath = onDisk.absolutePath))
                fixed++
            } else if (!lp.isNullOrBlank() && (lp.startsWith("http") || lp.startsWith("cache://"))) {
                // CRITICAL: HLS (and progressive-without-permission) tracks
                // legitimately store localFilePath = the http manifest URL while
                // their bytes live in Media3 SimpleCache, keyed by SEGMENT URL —
                // NOT in _audio/. The on-disk probe above cannot see those bytes,
                // so calling markUncached here wrongly drops a fully-cached HLS
                // track on EVERY cold start (the user's "треки пропадают и надо
                // перекачивать" bug). Mirror CacheJanitor's http/cache:// skip:
                // keep the flag. playTrack re-resolves a fresh stream URL and
                // plays from SimpleCache; a genuine phantom is handled by
                // repair/validate, not by un-caching real downloads here.
                // (Left as-is, no counter — neither fixed nor dropped.)
                Unit
            } else {
                trackDao.markUncached(t.id)
                dropped++
            }
        }

        // FORWARD scan (file -> row): the loop above only visits isCached=1
        // rows, so a track whose bytes ARE on disk in _audio/ but whose row was
        // wrongly flipped to isCached=0 (e.g. an older validate/janitor run with
        // since-changed semantics, or a stale internal-path localFilePath) would
        // stay badged "не скачано" forever with no recovery path. Walk the pool
        // files and re-cache any matching row. Self-healing — runs every cold
        // start, so it also repairs damage left by previous app versions.
        val vkIdPattern = Regex("^-?\\d+_\\d+$")
        var recovered = 0
        for (f in pool.listFiles().orEmpty()) {
            if (!f.isFile || f.length() <= 0L) continue
            // Only finished audio files — never a ".part" temp from an in-flight
            // progressive download (its basename also matches the id pattern but
            // it's incomplete; treating it as cached would play a partial file).
            if (f.extension.lowercase() !in exts) continue
            // Filename is "<id>.<ext>"; for VK tracks the basename IS the id
            // (owner_audio has no / : \ to sanitise). Only accept real VK ids so
            // stray files can't resurrect garbage rows. Local: tracks are
            // handled elsewhere and won't match this pattern.
            val baseId = f.nameWithoutExtension
            if (!vkIdPattern.matches(baseId)) continue
            val row = trackDao.getTrackById(baseId) ?: continue
            val alreadyLinked = row.isCached && row.localFilePath == f.absolutePath
            if (alreadyLinked) continue
            // K-06: this loop used to compare PATH IDENTITY only, so a row that
            // already pointed at a good <id>.m4a could be re-pointed at a
            // leftover <id>.ts from a killed port — whichever file `listFiles()`
            // happened to return last. Never downgrade a live file to a
            // lower-priority container: `exts` is ordered best-first, so a
            // numeric rank does the comparison, and a file that is not in the
            // list (a user-visible "Artist - Title.m4a" outside the pool) counts
            // as best.
            val current = row.localFilePath
            if (row.isCached && !current.isNullOrBlank() &&
                !current.startsWith("http") && !current.startsWith("cache://")
            ) {
                // 3_V12 п.1: `localFilePath` in this tree really does carry a
                // `file://` prefix in places (four writers strip it with
                // `removePrefix("file://")` before touching the path). Without
                // normalising here `File("file:///…")` never exists, the guard
                // below is skipped, and the row can be downgraded to a leftover
                // `.ts` — exactly the K-06 case this block exists to prevent.
                val currentFile = File(current.removePrefix("file://"))
                if (currentFile.exists() && currentFile.length() >= MIN_BYTES) {
                    val currentRank = AUDIO_EXTS.indexOf(currentFile.extension.lowercase())
                    val candidateRank = AUDIO_EXTS.indexOf(f.extension.lowercase())
                    val currentIsBetter = currentRank < 0 || (candidateRank >= 0 && currentRank <= candidateRank)
                    if (currentIsBetter) {
                        // R5: a good RANK is not a good FILE. Before we refuse
                        // to heal the row, make sure the file we are protecting
                        // is playable at all; a truncated `.m4a` (rank 0) would
                        // otherwise be protected forever against a re-linked
                        // `.ts` (rank 2).
                        if (validatePlayable(currentFile)) continue
                    }
                }
            }
            trackDao.updateTrack(row.copy(isCached = true, localFilePath = f.absolutePath))
            recovered++
        }

        if (fixed > 0 || dropped > 0 || recovered > 0) {
            appLogger.i(TAG, "reconcileCacheWithDisk: re-linked=$fixed, uncached=$dropped, recovered=$recovered")
        }
    }

    /**
     * Audit Bug #3 + Bug #6 cleanup: one-shot DB repair after the broken
     * heal-v2 + autoQueueIncomplete pipeline. Does three things:
     *   a) `tracks.localFilePath LIKE 'http%' AND isCached=1` → reset to
     *      `isCached=0, localFilePath=NULL`. These rows lied to playTrack
     *      which then fed stale signed URLs to ExoPlayer (1-2 sec stop bug).
     *   b) Drop orphan `library_tracks` / `liked_tracks` / `playlist_tracks`
     *      whose `trackId` no longer has a matching `tracks` row (created
     *      when `deleteUrlIdRows` removed url-id rows that those tables
     *      were referencing — INNER JOIN'd them out of the UI).
     *   c) Same for `tracks` rows whose `id LIKE 'http%'` (urls that
     *      CacheRecovery treated as tracks). Idempotent.
     * Guarded by [KEY_REPAIR_V1_DONE]. Cheap to leave in place after run.
     */
    suspend fun repairCorruptionOnce() = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_REPAIR_V1_DONE, false)) return@withContext
        appLogger.i(TAG, "repairCorruptionOnce: starting")
        var urlIdRowsDeleted = 0
        var orphanLibrary = 0
        var orphanLiked = 0
        var orphanPlaylist = 0
        try {
            // NOTE: we deliberately NO LONGER call resetPhantomCacheFlags() here.
            // It blindly un-cached every row with an http localFilePath — but
            // valid HLS (and progressive-without-permission) tracks legitimately
            // store the http manifest URL while their bytes live in SimpleCache.
            // On a fresh upgrade this one-shot pass mass-uncached real downloads
            // ("все треки пропали и надо перекачивать"). The phantom-playback bug
            // it was meant to fix no longer applies: playTrack always resolves a
            // FRESH stream URL (never the stale stored one), so a byte-less
            // phantom simply plays online instead of stopping after 2s. The
            // url-id junction cleanup below is the part that is still needed.
            urlIdRowsDeleted = trackDao.deleteUrlIdRows()
            orphanLibrary = libraryTrackDao.removeUrlIdRows()
            orphanLiked = likedTrackDao.removeUrlIdRows()
            orphanPlaylist = playlistTrackDao.removeUrlIdRows()
        } catch (e: Exception) {
            appLogger.w(TAG, "repairCorruptionOnce: failed", e)
        }
        prefs.edit().putBoolean(KEY_REPAIR_V1_DONE, true).apply()
        appLogger.i(TAG, "repairCorruptionOnce: urlIdRowsDeleted=$urlIdRowsDeleted orphanLibrary=$orphanLibrary orphanLiked=$orphanLiked orphanPlaylist=$orphanPlaylist")
    }

    /**
     * One-shot HEAL routine for damage done by an earlier broken migration
     * that called markUncached() on every HLS track. Walks the DB looking for
     * tracks marked isCached=false whose bytes are still resident in
     * SimpleCache — restores their isCached flag so they appear in the cached
     * set again. Guarded by [KEY_HEAL_DONE] in SharedPreferences so it runs
     * exactly once across cold starts.
     */
    suspend fun healMistakenlyUncachedOnce() = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Bumped to v2 — the v1 pass only handled progressive (.mp3) tracks
        // where trackId == cache key. The v2 aggressive pass also restores
        // HLS rows by trusting the streamUrl. We re-run for users who already
        // hit the v1 heal but still saw most of their library as uncached.
        if (prefs.getBoolean(KEY_HEAL_V2_DONE, false)) return@withContext
        appLogger.i(TAG, "healMistakenlyUncachedOnce: starting")
        val cache = MusicCacheManager.getCache(context)
        var restored = 0

        // PASS 1 — precise: walk SimpleCache keys, restore tracks whose id
        // matches a cache key with usable bytes. Covers progressive (.mp3)
        // downloads where customCacheKey = trackId.
        val cacheKeys = cache.keys
        for (key in cacheKeys) {
            try {
                val spans = cache.getCachedSpans(key)
                val totalBytes = spans.sumOf { it.length }
                if (totalBytes < MIN_BYTES) continue
                val existing = trackDao.getTrackById(key) ?: continue
                if (!existing.isCached) {
                    trackDao.updateTrack(existing.copy(isCached = true, localFilePath = "cache://$key"))
                    restored++
                }
            } catch (e: Exception) {
                appLogger.w(TAG, "heal pass1: key=$key failed: ${e.message}")
            }
        }

        // PASS 2 — aggressive: HLS tracks use segment URLs as cache keys
        // (NOT the trackId), so pass 1 misses them entirely. Pass 1 only
        // restores a handful while the broken v1 migration just nuked
        // potentially thousands of HLS rows. For any remaining uncached
        // track that still has a streamUrl, restore the cache flag with
        // localFilePath=streamUrl. ExoPlayer's CacheDataSource will resolve
        // segments from SimpleCache by URL — if the segments happen to be
        // gone (e.g. user explicitly removed via cloud-icon long ago and
        // the row was just reset by the broken migration) playback falls
        // back to the network, exactly as if the user had never cached it.
        // Worst case: a few tracks show as "cached" but stream when tapped.
        // Best case: the user's whole library is back. This is the right
        // trade-off — the alternative is forcing the user to re-download
        // ~15 GB.
        // Audit Bug #3 fix: pass 2 USED to write the http streamUrl into
        // localFilePath, which made every metadata-only track look "cached"
        // and caused playTrack to feed a stale signed URL to ExoPlayer
        // (1-2 sec then failure). We no longer do that. Pass 2 is a no-op
        // now; pass 1 above still restores tracks whose data really IS in
        // SimpleCache under their trackId key.
        val uncachedUnused = trackDao.getUncachedWithStreamUrlSync().size
        if (uncachedUnused > 0) {
            appLogger.i(TAG, "healMistakenlyUncachedOnce: pass2 skipped ($uncachedUnused candidates) — would have written stale http URLs")
        }

        prefs.edit()
            .putBoolean(KEY_HEAL_DONE, true)
            .putBoolean(KEY_HEAL_V2_DONE, true)
            .apply()
        appLogger.i(TAG, "healMistakenlyUncachedOnce: restored isCached on $restored tracks")
    }

    /**
     * Run the migration once, persisting a "done" flag on success.
     * Returns a short user-facing status string (Russian) for UI display.
     */
    suspend fun migrateOnce(): String = withContext(Dispatchers.IO) {
        if (!esm.hasPermission()) {
            return@withContext "Нет разрешения на внешнюю память"
        }
        if (!esm.ensureLayout()) {
            return@withContext "Не удалось создать структуру папок"
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_DONE, false)) {
            appLogger.i(TAG, "migrateOnce: already completed previously, skipping")
            // Re-build the category trees in case the user wiped /sdcard/EMO —
            // but ONCE PER PROCESS, not on every call (see the field's docs:
            // this used to fire on every foreground transition and copy the
            // whole library on FUSE).
            if (!categoryRebuildDoneThisProcess) {
                categoryRebuildDoneThisProcess = true
                rebuildCategoryLinks()
            }
            return@withContext "Уже выполнено"
        }

        appLogger.i(TAG, "migrateOnce: starting")
        val cached = trackDao.getCachedTracksSync()
        var ported = 0
        var skipped = 0

        for (track in cached) {
            try {
                val poolFile = movePoolFile(track.id, track.localFilePath)
                if (poolFile != null) {
                    trackDao.updateTrack(track.copy(localFilePath = poolFile.absolutePath, isCached = true))
                    ported++
                } else {
                    // Couldn't extract a single-file copy (HLS segments are not
                    // remuxable in place). Bytes still live in SimpleCache —
                    // ExoPlayer's CacheDataSource will continue to play them
                    // offline. So we DO NOT touch isCached / localFilePath
                    // here — that would falsely mark thousands of working
                    // tracks as uncached and force the user to re-download
                    // their whole library.
                    skipped++
                }
            } catch (e: Exception) {
                // Same logic: failure to MOVE doesn't mean the data is gone.
                // Keep isCached=true so the SimpleCache fallback path keeps
                // serving the track. Worst case the user re-downloads later;
                // best case (the data really is intact) playback just works.
                appLogger.w(TAG, "migrateOnce: track ${track.id} move failed: ${e.message}", e)
                skipped++
            }
        }

        rebuildCategoryLinks()

        prefs.edit().putBoolean(KEY_DONE, true).apply()
        val msg = "Перенесено: $ported, пропущено: $skipped"
        appLogger.i(TAG, "migrateOnce: done — $msg")
        msg
    }

    /**
     * (Re-)builds symlinks under My Music / Liked / Playlists for every
     * currently-cached track. Safe to call after the user wipes the EMO/
     * folder externally and re-grants permission.
     */
    /**
     * Source of truth for the visible library tree. For every cached track:
     * place the one real file at its home (Моя музыка > Лайки > первый
     * плейлист), then link it (marked) into every other category it is in.
     * Names are collision-resolved per folder. Safe to re-run any time.
     */
    suspend fun rebuildCategoryTree() = withContext(Dispatchers.IO) {
      categoryLinkMutex.withLock {
        if (!esm.hasPermission()) return@withLock
        esm.ensureLayout()

        val cached = trackDao.getCachedTracksSync().filter { t ->
            if (!t.id.startsWith("local:")) true
            else { val lp = t.localFilePath; !lp.isNullOrBlank() && File(lp).exists() }
        }
        if (cached.isEmpty()) {
            // Still clear stale links if the library emptied.
            (listOf(esm.myMusicDir, esm.likedDir) + (esm.playlistsDir.listFiles()?.filter { it.isDirectory } ?: emptyList())).forEach { dir ->
                dir.listFiles()?.forEach { f -> if (isSymlink(f) || f.name.startsWith("↗ ")) runCatching { f.delete() } }
            }
            return@withLock
        }

        // Membership snapshots (one query each, not per-track).
        val libIds = runCatching { libraryTrackDao.getLibrarySync().map { it.id }.toHashSet() }.getOrDefault(hashSetOf())
        val playlists = runCatching { playlistDao.getAll() }.getOrDefault(emptyList())
        val playlistMembers: Map<String, List<String>> = playlists.associate { p ->
            p.id to runCatching { playlistTrackDao.getTracksForPlaylistSync(p.id).map { it.id } }.getOrDefault(emptyList())
        }
        val playlistNameById = playlists.associate { it.id to it.name }
        // Snapshot liked ids ONCE. The previous `fun isLiked(id) = runCatching {
        // likedTrackDao.isLiked(id) }` was a NON-suspend local fun calling a
        // suspend DAO: it compiled to a call with a null Continuation, threw at
        // runtime, and runCatching swallowed it into `false` — so every track
        // looked un-liked, the Liked folder was wiped each rebuild and never
        // refilled, and liked-only tracks were skipped entirely. A Set lookup
        // also removes the per-track N+1 query.
        val likedIds = runCatching { likedTrackDao.getAllLikedIdsSync().toHashSet() }
            .getOrDefault(hashSetOf())
        fun isLiked(id: String) = likedIds.contains(id)

        // 1) Decide home + ensure the real file is there.
        data class Placed(
            val track: com.katplus.app.data.local.entity.TrackEntity,
            val homeDir: File,
            val homeCat: LibraryLayout.Category
        )
        val placed = ArrayList<Placed>()
        for (t in cached) {
            val inLib = libIds.contains(t.id)
            val liked = isLiked(t.id)
            val memberPlaylists = playlistMembers.filterValues { it.contains(t.id) }.keys
            val inAnyPlaylist = memberPlaylists.isNotEmpty()
            val homeCat = LibraryLayout.homeCategory(inLib, liked, inAnyPlaylist) ?: continue
            val homePlaylistName = if (homeCat == LibraryLayout.Category.PLAYLIST)
                memberPlaylists.map { (playlistNameById[it] ?: "") to it }.minByOrNull { it.first + it.second }?.first
            else null
            placed.add(Placed(t, esm.categoryDir(homeCat, homePlaylistName), homeCat))
        }

        // Resolve home-folder name collisions, then move bytes into final homes.
        val homeFinalName = resolvePerFolder(placed.map { Triple(it.homeDir, it.track, inferExt(it.track)) })
        val homeFileById = HashMap<String, File>()
        for (p in placed) {
            val finalName = homeFinalName[p.track.id + "@" + p.homeDir.absolutePath]
                ?: "${LibraryLayout.baseName(p.track.artist, p.track.title)}.${inferExt(p.track)}"
            val home = ensureRealFileAtHome(p.track, p.homeDir, finalName)
            if (home == null) { trackDao.markUncached(p.track.id); continue }
            if (home.absolutePath != p.track.localFilePath) {
                trackDao.updateTrack(p.track.copy(localFilePath = home.absolutePath, isCached = true))
            }
            homeFileById[p.track.id] = home
        }

        // 2) Wipe stale link entries (symlinks + ↗ marked) everywhere, keep real files.
        (listOf(esm.myMusicDir, esm.likedDir) + (esm.playlistsDir.listFiles()?.filter { it.isDirectory } ?: emptyList())).forEach { dir ->
            dir.listFiles()?.forEach { f -> if (isSymlink(f) || f.name.startsWith("↗ ")) runCatching { f.delete() } }
        }

        // 3) Create marked links into every NON-home category, collision-resolved per folder.
        data class LinkReq(val dir: File, val track: com.katplus.app.data.local.entity.TrackEntity, val real: File)
        val linkReqs = ArrayList<LinkReq>()
        for (p in placed) {
            val real = homeFileById[p.track.id] ?: continue
            val inLib = libIds.contains(p.track.id)
            val liked = isLiked(p.track.id)
            if (inLib && p.homeCat != LibraryLayout.Category.LIBRARY) linkReqs.add(LinkReq(esm.myMusicDir, p.track, real))
            if (liked && p.homeCat != LibraryLayout.Category.LIKED) linkReqs.add(LinkReq(esm.likedDir, p.track, real))
            for ((plId, ids) in playlistMembers) if (ids.contains(p.track.id)) {
                val pdir = esm.playlistDir(playlistNameById[plId] ?: continue)
                val isHome = pdir.absolutePath == real.parentFile?.absolutePath
                if (!isHome) linkReqs.add(LinkReq(pdir, p.track, real))
            }
        }
        val linkFinalName = resolvePerFolder(linkReqs.map { Triple(it.dir, it.track, it.real.extension.ifBlank { "m4a" }) })
        for (lr in linkReqs) {
            val name = linkFinalName[lr.track.id + "@" + lr.dir.absolutePath]
                ?: "${LibraryLayout.baseName(lr.track.artist, lr.track.title)}.${lr.real.extension.ifBlank { "m4a" }}"
            esm.linkOrFallback(lr.real, lr.dir, name)
        }
      }
    }

    /** Backwards-compatible alias — callers still reference rebuildCategoryLinks(). */
    suspend fun rebuildCategoryLinks() = rebuildCategoryTree()

    /**
     * One-shot: convert the old numbered _audio/ pool + .m3u8 pointer tree into
     * the named home/link layout. Re-validates every cached track; broken or
     * HLS-only-in-cache rows are reset to uncached. Old _audio/ and .m3u8 files
     * are removed only AFTER the new tree is verified. Guarded by
     * KEY_NAMED_LAYOUT_DONE.
     */
    suspend fun migrateToNamedLayoutOnce(): String = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NAMED_LAYOUT_DONE, false)) return@withContext "already done"
        if (!esm.hasPermission() || !esm.ensureLayout()) return@withContext "skipped — no permission"
        appLogger.i(TAG, "migrateToNamedLayoutOnce: starting")

        // 1) Validate every cached track's bytes; demote the broken ones so the
        //    rebuild does not try to home a corrupt file.
        var demoted = 0
        for (t in trackDao.getCachedTracksSync()) {
            if (t.id.startsWith("local:")) continue
            val lp = t.localFilePath
            val onDisk = if (!lp.isNullOrBlank() && !lp.startsWith("http") && !lp.startsWith("cache://"))
                File(lp.removePrefix("file://")).takeIf { it.exists() } else null
            // Fall back to the numbered pool file if the row points at http.
            val poolFile = onDisk ?: run {
                val safeId = t.id.replace('/', '_').replace(':', '_')
                AUDIO_EXTS
                    .map { File(esm.audioPoolDir, "$safeId.$it") }.firstOrNull { it.exists() }
            }
            if (poolFile == null || !validatePlayable(poolFile)) {
                trackDao.markUncached(t.id)
                demoted++
            } else if (onDisk == null) {
                // Point the row at the pool file so rebuild can home it.
                trackDao.updateTrack(t.copy(localFilePath = poolFile.absolutePath, isCached = true))
            }
        }

        // 2) Build the new named tree from the surviving cached rows.
        rebuildCategoryTree()

        // 3) Verify: every still-cached track must now have a real home file.
        var ok = 0; var bad = 0
        for (t in trackDao.getCachedTracksSync()) {
            if (t.id.startsWith("local:")) { ok++; continue }
            val lp = t.localFilePath
            val good = !lp.isNullOrBlank() && !lp.startsWith("http") &&
                File(lp.removePrefix("file://")).let { it.exists() && it.length() > 0 }
            if (good) ok++ else { trackDao.markUncached(t.id); bad++ }
        }

        // 4) Only now remove old artifacts: pool files that are provably duplicated in
        //    the named tree, any .m3u8 in the (new) Russian category dirs, and the WHOLE
        //    legacy English category tree (My Music / Liked / Playlists) — those only
        //    ever held .m3u8/symlink pointers into the pool.
        //
        //    K-08: the pool used to be deleted wholesale. The rebuild homes only tracks
        //    that belong to a collection (LibraryLayout.homeCategory returns null for a
        //    cached track in no library/liked/playlist), so such a track's pool file is
        //    its ONLY copy — deleting it left the row isCached=1 pointing at nothing.
        //    PoolSweep decides per file, and is unit-tested; see that file for the rules.
        var swept = 0
        var keptPool = 0
        runCatching {
            val poolDir = esm.audioPoolDir
            val files = poolDir.listFiles()?.filter { it.isFile }.orEmpty()
            val pool = files.map { PoolSweep.PoolFile(it.name, it.length()) }
            val homedRows = trackDao.getCachedTracksSync().mapNotNull { t ->
                val lp = t.localFilePath
                if (lp.isNullOrBlank() || lp.startsWith("http") || lp.startsWith("cache://")) {
                    null
                } else {
                    val f = File(lp.removePrefix("file://"))
                    if (!f.exists()) null else PoolSweep.HomedFile(t.id, f.absolutePath, f.length())
                }
            }
            val plan = PoolSweep.plan(pool, homedRows, poolDir.absolutePath)
            for (name in plan.deletable) {
                if (runCatching { File(poolDir, name).delete() }.getOrDefault(false)) swept++
            }
            keptPool = plan.keep.size
            if (keptPool > 0) {
                appLogger.w(
                    TAG,
                    "migrateToNamedLayoutOnce: kept $keptPool pool file(s) — live=${plan.keepLive.size} " +
                        "different=${plan.keepDifferent.size} orphan=${plan.keepOrphan.size}"
                )
            }
            (listOf(esm.myMusicDir, esm.likedDir) + (esm.playlistsDir.listFiles()?.toList() ?: emptyList())).forEach { dir ->
                if (dir.isDirectory) dir.listFiles { f -> f.extension.equals("m3u8", true) }?.forEach { runCatching { it.delete() } }
            }
            cleanupLegacyEnglishDirs()
        }

        prefs.edit().putBoolean(KEY_NAMED_LAYOUT_DONE, true).apply()
        val msg = "homed=$ok demoted=$demoted unverified=$bad swept=$swept keptPool=$keptPool"
        appLogger.i(TAG, "migrateToNamedLayoutOnce: done — $msg")
        msg
    }

    /**
     * Recovery for the named-layout migration's over-eager demotion. That pass
     * marked isCached=false for every cached track that lacked a file in the
     * `_audio` pool — but a large class of tracks were HLS, cached ONLY inside
     * Media3 SimpleCache (segments keyed by URL, not trackId). Their decrypted
     * segments are still resident, so we can rebuild a named file straight from
     * cache with ZERO network traffic.
     *
     * For each uncached collection member we port the HLS segments from cache
     * (cacheOnly = true → never downloads), then home it via the normal
     * [placeDownloadedTrack] path (validate + named file + category links +
     * isCached=true). Tracks whose manifest/segments are NOT fully cached are
     * skipped untouched — they re-cache for real the next time the user plays
     * or downloads them.
     *
     * The per-track port work (read + concat + remux) naturally spaces out the
     * one-DB-write-per-success, so this does not reproduce the migration's
     * tight markUncached burst that caused the library list to thrash.
     * Guarded by [KEY_NAMED_RECACHE_DONE]; idempotent (recovered rows are now
     * isCached=1 and drop out of the candidate query on re-run).
     */
    suspend fun recacheFromCacheOnce(): String = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NAMED_RECACHE_DONE, false)) return@withContext "already done"
        if (!esm.hasPermission() || !esm.ensureLayout()) return@withContext "skipped — no permission"
        // On a fresh device the onCreate chain and the onStart retry can both
        // reach here before the done-flag is set — they would race on the same
        // _audio/<id> staging files. A single in-flight pass is enough.
        if (!recacheInFlight.compareAndSet(false, true)) return@withContext "already running"
        try {
            appLogger.i(TAG, "recacheFromCacheOnce: starting")
            // Sweep the legacy English pointer tree too, in case the named-layout
            // migration ran on an older build that didn't clean it up.
            runCatching { cleanupLegacyEnglishDirs() }

            val cache = MusicCacheManager.getCache(context)
            val targets = runCatching { trackDao.getUncachedCollectionMembers() }.getOrDefault(emptyList())
            var recached = 0
            var skipped = 0
            for (t in targets) {
                val manifest = t.streamUrl
                if (manifest.isNullOrBlank() || !manifest.startsWith("http")) { skipped++; continue }
                // K-06: never port over a file that is already on disk. This row
                // says isCached=0, but the pool file outlives the flag (and the
                // heal above deliberately keeps such files). Porting rewrote it
                // in place; re-linking the row is what the caller wants anyway.
                val live = audioPoolProbe(t.id, requirePlayable = true)
                if (live != null) {
                    // R5/FIX-06: re-linking is only a fix if the file is actually
                    // playable — `requirePlayable` above settles that. R6/3.4:
                    // also re-create the category links, otherwise the track is
                    // "cached" but missing from Моя музыка/Избранное/плейлисты
                    // until the next full rebuild.
                    runCatching {
                        val relinked = t.copy(localFilePath = live.absolutePath, isCached = true)
                        trackDao.updateTrack(relinked)
                        linkSingleTrackEverywhere(relinked)
                    }
                    skipped++
                    continue
                }
                val ported = runCatching { portHlsTrack(t.id, manifest, cache, cacheOnly = true) }.getOrNull()
                if (ported == null) { skipped++; kotlinx.coroutines.yield(); continue }
                val placed = runCatching { placeDownloadedTrack(t.id, ported) }.getOrDefault(false)
                if (placed) recached++ else { skipped++; runCatching { ported.delete() } }
                // Yield between tracks so a long recovery never starves the UI.
                kotlinx.coroutines.yield()
            }
            prefs.edit().putBoolean(KEY_NAMED_RECACHE_DONE, true).apply()
            val msg = "recached=$recached skipped=$skipped of ${targets.size}"
            appLogger.i(TAG, "recacheFromCacheOnce: done — $msg")
            msg
        } finally {
            recacheInFlight.set(false)
        }
    }

    /**
     * Delete the legacy English category tree (`EMO/My Music`, `EMO/Liked`,
     * `EMO/Playlists`). Those folders predate the rename to Russian names and
     * only ever held `.m3u8` pointers / symlinks into the numbered `_audio`
     * pool — there are no real audio bytes there. We delete only pointer-shaped
     * entries (`.m3u8`, symlinks, `↗ `-marked) plus emptied subdirs, and keep
     * (with a warning) anything unexpected so we can never nuke real user data.
     */
    private fun cleanupLegacyEnglishDirs() {
        listOf("My Music", "Liked", "Playlists").forEach { name ->
            val root = File(esm.rootDir, name)
            if (!root.isDirectory) return@forEach
            root.walkBottomUp().forEach { f ->
                when {
                    f.absolutePath == root.absolutePath -> { /* removed last, below */ }
                    f.isDirectory -> if (f.listFiles()?.isEmpty() != false) runCatching { f.delete() }
                    f.extension.equals("m3u8", true) || isSymlink(f) || f.name.startsWith("↗ ") ->
                        runCatching { f.delete() }
                    else -> appLogger.w(TAG, "cleanupLegacyEnglishDirs: keeping unexpected file ${f.absolutePath}")
                }
            }
            if (root.listFiles()?.isEmpty() == true) runCatching { root.delete() }
        }
    }

    /** A file is playable if a metadata reader can open it and report duration > 0. */
    fun validatePlayable(file: File): Boolean {
        if (!file.exists() || file.length() < MIN_BYTES) return false
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val dur = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            dur > 0L
        } catch (e: Exception) {
            appLogger.w(TAG, "validatePlayable: ${file.name} unreadable: ${e.message}")
            false
        } finally {
            runCatching { mmr.release() }
        }
    }

    /**
     * Move a freshly-staged real file into the track's home folder under its
     * named filename, validate it, set isCached, and link it (marked) into the
     * other categories. On invalid file: delete staged, markUncached, false.
     *
     * Incremental (O(1) per track) — does NOT full-rebuild the tree, so mass
     * caching a large library stays linear. The periodic rebuildCategoryTree
     * normalises collision suffixes deterministically afterwards.
     *
     * [demoteOnFailure] = false for callers whose track ALREADY has a good home
     * file (the MP3 converter): a rejected replacement must leave the row
     * pointing at that original. markUncached there nulls localFilePath and
     * orphans the original on disk — the same failure class as invariant 9.
     */
    suspend fun placeDownloadedTrack(
        trackId: String,
        stagedFile: File,
        demoteOnFailure: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
        // No metadata row → we have bytes but no artist/title to name the file
        // with, so placement can't proceed. This used to be a silent `return
        // false` that the caller reported as "failed validation", sending a
        // perfectly good download through 5 retries. Enqueue now upserts the
        // row up front (see DownloadManager.enqueueTrack); if we still land
        // here, say so and keep the staged file for the next attempt instead of
        // pretending the audio was bad.
        val track = trackDao.getTrackById(trackId) ?: run {
            appLogger.w(TAG, "placeDownloadedTrack: no `tracks` row for $trackId — cannot name the file; staged copy kept at ${stagedFile.name}")
            return@withContext false
        }
        if (!validatePlayable(stagedFile)) {
            runCatching { stagedFile.delete() }
            if (demoteOnFailure) trackDao.markUncached(trackId)
            return@withContext false
        }
        val stagedLength = stagedFile.length()
        // Decide this track's home category from current membership.
        val inLib = runCatching { libraryTrackDao.getLibrarySync().any { it.id == trackId } }.getOrDefault(false)
        val liked = runCatching { likedTrackDao.isLiked(trackId) }.getOrDefault(false)
        val memberPlaylists = runCatching {
            playlistDao.getAll().filter { p -> playlistTrackDao.getTracksForPlaylistSync(p.id).any { it.id == trackId } }
        }.getOrDefault(emptyList())
        val homeCat = LibraryLayout.homeCategory(inLib, liked, memberPlaylists.isNotEmpty())
            ?: LibraryLayout.Category.LIBRARY
        val homePlaylistName = if (homeCat == LibraryLayout.Category.PLAYLIST)
            memberPlaylists.map { (it.name) to it.id }.minByOrNull { it.first + it.second }?.first
        else null
        val ext = stagedFile.extension.ifBlank { "m4a" }
        val base = LibraryLayout.baseName(track.artist, track.title)
        val homeDir = esm.categoryDir(homeCat, homePlaylistName)
        runCatching { homeDir.mkdirs() }

        val home = categoryLinkMutex.withLock {
            // Find a free slot — never clobber a DIFFERENT track's identically
            // named file. Reuse our own existing home path if it already points
            // here. resolveNames in the periodic rebuild fixes ordering later.
            var candidate = File(homeDir, "$base.$ext")
            var n = 2
            while (candidate.exists() && candidate.absolutePath != track.localFilePath?.removePrefix("file://")) {
                candidate = File(homeDir, "$base ($n).$ext"); n++
            }
            // B2 (`2_V14`): `candidate` can be this track's OWN current home
            // file (the loop above stops exactly on that condition), and the
            // old code deleted it before knowing whether the replacement would
            // land — a kill or a full disk then left the track with no file at
            // all. rename(2) replaces the destination atomically, so there is
            // nothing to delete first; the copy fallback stages into
            // `candidate.part` and publishes it with a rename.
            if (!stagedFile.renameTo(candidate)) {
                val candidatePart = File(candidate.parentFile, "${candidate.name}.part")
                runCatching { if (candidatePart.exists()) candidatePart.delete() }
                val copied = runCatching {
                    stagedFile.copyTo(candidatePart, overwrite = true)
                    syncBestEffort(candidatePart)
                    candidatePart.renameTo(candidate)
                }.getOrDefault(false)
                if (copied) {
                    runCatching { stagedFile.delete() }
                } else {
                    runCatching { candidatePart.delete() }
                    if (candidate.absolutePath != track.localFilePath?.removePrefix("file://")) {
                        runCatching { candidate.delete() }
                    }
                }
            }
            candidate
        }
        if (!home.exists() || home.length() != stagedLength) {
            if (demoteOnFailure) trackDao.markUncached(trackId)
            return@withContext false
        }
        trackDao.updateTrack(track.copy(localFilePath = home.absolutePath, isCached = true))
        linkSingleTrackEverywhere(track.copy(localFilePath = home.absolutePath))
        true
    }

    /**
     * K-06 / B1 / FIX-06: the single answer to "is there a usable file for this
     * track in the pool right now?".
     *
     * Two thresholds used to disagree with everything else in the app: this
     * probe said "live" for ANY non-empty file (one byte passed), playback
     * refuses anything under 16 KB, and [validatePlayable] — the only check that
     * looks inside the container — wants [MIN_BYTES] (64 KB) and a real
     * duration. A one-byte `.ts` left by an older build therefore counted as a
     * finished download: the download path copied it into `.staging` instead of
     * re-porting the fresh segments, `placeDownloadedTrack` rejected it, and the
     * track could never be downloaded again (5 retries, then FAILED, forever).
     *
     * Now: the size floor is the same [MIN_BYTES] the rest of the file uses, and
     * callers that are about to CLAIM "cached" pass [requirePlayable] to also
     * run [validatePlayable]. `.part`/`.swap` are never considered — they are
     * unfinished by definition.
     */
    private fun audioPoolProbe(trackId: String, requirePlayable: Boolean = false): File? =
        AUDIO_EXTS
            .map { esm.audioFile(trackId, it) }
            .firstOrNull {
                it.exists() && it.length() >= MIN_BYTES &&
                    (!requirePlayable || validatePlayable(it))
            }

    /**
     * Produce a single decodable file for [trackId] at [dest] (a staging path).
     *
     * If the pool already holds a live file, that file is COPIED to [dest] — the
     * home copy is left untouched, because it may be the one the player has open.
     * Otherwise the HLS port runs into the pool (atomically, via `.part`) and the
     * result is copied out. The staging write itself is atomic (`dest.part` then
     * rename), so a kill can never leave a half-written file under the final name.
     *
     * Returns true on success. (K-06: the previous implementation "moved" the pool
     * file into [dest] and re-ported over the pool file, which emptied the home
     * directory and truncated a live track.)
     */
    suspend fun portHlsToFile(trackId: String, manifestUrl: String, dest: File, cacheOnly: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        // K-06: if the pool already holds a usable file for this track, stage a
        // copy of it instead of re-porting. The old code always called
        // portHlsTrack, which writes into the pool — i.e. over the very file
        // that is playing — even though this function's contract is "produce a
        // staged file, never clobber a live home file".
        //
        // B1 (review 2_V14): the pool shortcut is only sound for the CACHE-ONLY
        // path. On the download path (`cacheOnly == false`) the caller has just
        // fetched fresh segments, and preferring whatever sits in the pool turns
        // one bad file into a self-perpetuating failure: the staged copy fails
        // `validatePlayable`, the track is retried 5 times and never recovers,
        // because the poison file is what keeps being copied. Re-port instead —
        // publication is atomic now, so a re-port cannot hurt the live file.
        val live = if (cacheOnly) audioPoolProbe(trackId, requirePlayable = true) else null
        val source = live ?: (
            portHlsTrack(trackId, manifestUrl, MusicCacheManager.getCache(context), cacheOnly)
                ?: return@withContext false
            )
        return@withContext try {
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, "${dest.name}.part")
            runCatching { if (tmp.exists()) tmp.delete() }
            source.copyTo(tmp, overwrite = true)
            syncBestEffort(tmp)
            if (!tmp.renameTo(dest)) {
                runCatching { tmp.delete() }
                appLogger.w(TAG, "portHlsToFile: $trackId could not publish ${tmp.name} -> ${dest.name}")
                return@withContext false
            }
            dest.exists() && dest.length() > 0
        } catch (e: Exception) {
            appLogger.w(TAG, "portHlsToFile: $trackId move failed: ${e.message}")
            false
        }
    }

    /**
     * Convert every already-saved track that is NOT MP3 into MP3, in place.
     *
     * Runs after the named-layout migration, so `localFilePath` already points
     * at a real home file. Per track:
     *   1. sniff the container — anything already MPEG audio is left alone
     *      (re-encoding lossy to lossy loses quality for nothing),
     *   2. transcode into `.staging`,
     *   3. hand the result to [placeDownloadedTrack], which validates it, names
     *      it, writes Room and re-links it into every category,
     *   4. only THEN delete the old file and its stale category links.
     *
     * Deleting last is what makes the pass safe to interrupt: a kill at any
     * point leaves either the old playable file or the new one, never neither.
     *
     * The done-flag is written only after a full sweep, so a partially
     * converted library simply resumes on the next launch — already-converted
     * tracks fall out at step 1.
     *
     * Guarded by [KEY_MP3_CONVERT_DONE].
     */
    suspend fun convertLibraryToMp3Once(): String = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_MP3_CONVERT_DONE, false)) return@withContext "already done"
        if (!esm.hasPermission()) return@withContext "no storage permission"
        if (!Mp3Encoder.isAvailable()) {
            // No usable encoder on this ABI. Don't set the flag — a later build
            // or a reinstall that ships the right .so should still get a pass.
            appLogger.w(TAG, "convertLibraryToMp3Once: libemo_mp3 unavailable — skipping")
            return@withContext "mp3 encoder unavailable"
        }

        // K-10: which tracks already failed, and how often. Without this the pass only
        // ever wrote its done-flag on a perfect run, so a single permanently broken file
        // meant a full decode+encode attempt on every cold start, forever.
        val previousFailures = Mp3Retry.decode(prefs.getString(KEY_MP3_FAILURES, null))
        val all = trackDao.getCachedTracksSync().filter { t ->
            val lp = t.localFilePath
            // `local:` tracks are the user's OWN imported files. Some are
            // lossless; re-encoding those to MP3 would throw away quality they
            // deliberately brought in, and it isn't undoable. Only VK
            // downloads — which are lossy already — get converted.
            !t.id.startsWith("local:") &&
                !lp.isNullOrBlank() && !lp.startsWith("http") && !lp.startsWith("cache://") &&
                File(lp).let { it.exists() && it.length() > 0 } &&
                !lp.endsWith(".mp3", ignoreCase = true)
        }
        var exhausted = 0
        val candidates = all.filter { t ->
            val attempt = Mp3Retry.shouldAttempt(t.id, previousFailures)
            if (!attempt) exhausted++
            attempt
        }
        if (candidates.isEmpty()) {
            prefs.edit().putBoolean(KEY_MP3_CONVERT_DONE, true).apply()
            if (exhausted > 0) {
                appLogger.w(TAG, "convertLibraryToMp3Once: $exhausted track(s) gave up after ${Mp3Retry.MAX_ATTEMPTS} attempts")
            }
            return@withContext "nothing to convert"
        }
        appLogger.i(TAG, "convertLibraryToMp3Once: ${candidates.size} track(s) to convert, $exhausted given up")

        var converted = 0
        var renamed = 0
        var failed = 0
        val failedIds = ArrayList<String>()
        val succeededIds = ArrayList<String>()
        for ((index, track) in candidates.withIndex()) {
            _mp3ConversionStatus.value = "Конвертация в MP3: ${index + 1}/${candidates.size}"
            val old = File(track.localFilePath ?: continue)
            if (!old.exists()) { failed++; failedIds.add(track.id); continue }
            try {
                // Already MP3 behind the wrong extension — the payload is fine,
                // only the name lies. Re-placing it under a .mp3 name is enough.
                val alreadyMp3 = mp3Transcoder.isAlreadyMp3(old)
                val stagedName = "${track.id.replace('/', '_').replace(':', '_')}.mp3"
                val staged = File(esm.stagingDir, stagedName)
                runCatching { staged.parentFile?.mkdirs() }
                runCatching { if (staged.exists()) staged.delete() }

                val produced = if (alreadyMp3) {
                    // Copy, not move: placeDownloadedTrack may reject the file,
                    // and the original must survive that.
                    runCatching { old.copyTo(staged, overwrite = true) }.isSuccess
                } else {
                    mp3Transcoder.transcode(
                        source = old,
                        dest = staged,
                        tags = Mp3Encoder.Tags(title = track.title, artist = track.artist)
                    )
                }
                if (!produced) {
                    appLogger.w(TAG, "convertLibraryToMp3Once: ${track.id} conversion failed — original kept")
                    failed++
                    failedIds.add(track.id)
                    continue
                }

                val oldPath = old.absolutePath
                val oldLength = old.length()
                // demoteOnFailure = false: the original is still the track's
                // valid home; a rejected mp3 must not un-cache (and orphan) it.
                if (!placeDownloadedTrack(track.id, staged, demoteOnFailure = false)) {
                    appLogger.w(TAG, "convertLibraryToMp3Once: ${track.id} placement rejected the mp3 — original kept")
                    runCatching { staged.delete() }
                    failed++
                    failedIds.add(track.id)
                    continue
                }
                // Placement succeeded and Room now points at the .mp3. Safe to
                // drop the old container and the links that still name it.
                val newPath = trackDao.getTrackById(track.id)?.localFilePath
                if (newPath != null && newPath != oldPath) {
                    runCatching { File(oldPath).delete() }
                    deleteStaleCategoryLinks(File(oldPath), oldLength)
                }
                if (alreadyMp3) renamed++ else converted++
                succeededIds.add(track.id)
            } catch (e: Exception) {
                appLogger.w(TAG, "convertLibraryToMp3Once: ${track.id} failed: ${e.message}")
                failed++
                failedIds.add(track.id)
            }
        }
        _mp3ConversionStatus.value = null
        // K-10: retry the stragglers, but a bounded number of times. The flag is written
        // when nothing failed, or when every remaining failure has exhausted its
        // attempts — otherwise one unreadable file pinned the whole pass (and its UI
        // status line) to every cold start.
        val failures = Mp3Retry.forgetSucceeded(
            Mp3Retry.recordFailures(previousFailures, failedIds),
            succeededIds
        )
        runCatching {
            prefs.edit().putString(KEY_MP3_FAILURES, Mp3Retry.encode(failures)).apply()
        }
        val done = failed == 0 || Mp3Retry.canClaimDone(failedIds, failures)
        if (done) prefs.edit().putBoolean(KEY_MP3_CONVERT_DONE, true).apply()
        if (!done) {
            appLogger.w(
                TAG,
                "convertLibraryToMp3Once: will retry ${failedIds.size} track(s) next launch " +
                    "(attempt ${failedIds.maxOfOrNull { failures[it] ?: 0 } ?: 0}/${Mp3Retry.MAX_ATTEMPTS})"
            )
        }
        val summary = "converted=$converted renamed=$renamed failed=$failed done=$done"
        appLogger.i(TAG, "convertLibraryToMp3Once: $summary")
        summary
    }

    /**
     * Remove links that still carry a pre-conversion filename from every
     * category folder. The real file has already moved to its `.mp3` home and
     * been re-linked; these are the leftovers pointing at the deleted original.
     *
     * Deletes ONLY link-shaped entries, exactly what linkOrFallback creates for
     * that name — never a plain file at the clean name: two tracks can share
     * "Artist - Title.ext", and in another category folder that name may be a
     * DIFFERENT track's real home file. Per folder:
     *  - `<name>`   only if it is a symlink that dangles or targets [oldFile]
     *    (checked via isSymlink, since exists() is false for a dangling link);
     *  - `↗ <name>` (hard link / copy fallback) if it is a symlink as above, or
     *    a regular file of the old file's size — a marked entry is never a
     *    home, and the size check keeps a same-named OTHER track's link;
     *  - `<name>.m3u8`, the pointer file older builds wrote on link-hostile FUSE.
     */
    private suspend fun deleteStaleCategoryLinks(oldFile: File, oldLength: Long) {
        val oldName = oldFile.name
        categoryLinkMutex.withLock {
            val dirs = buildList {
                add(esm.myMusicDir)
                add(esm.likedDir)
                runCatching { playlistDao.getAll().forEach { add(esm.playlistDir(it.name)) } }
            }
            for (dir in dirs) {
                runCatching {
                    val clean = File(dir, oldName)
                    if (isStaleSymlink(clean, oldFile)) clean.delete()
                    val marked = File(dir, LibraryLayout.markedName(oldName))
                    if (isSymlink(marked)) {
                        if (isStaleSymlink(marked, oldFile)) marked.delete()
                    } else if (marked.isFile && marked.length() == oldLength) {
                        marked.delete()
                    }
                    File(dir, "$oldName.m3u8").takeIf { it.isFile }?.delete()
                }
            }
        }
    }

    /** A symlink whose target is gone, or is [oldFile] itself. False for anything that isn't a symlink. */
    private fun isStaleSymlink(f: File, oldFile: File): Boolean {
        if (!isSymlink(f)) return false
        if (!f.exists()) return true // exists() follows the link: dangling
        return runCatching { f.canonicalPath == oldFile.canonicalPath }.getOrDefault(false)
    }

    /** Pick a playable extension for a track from its current on-disk file/path. */
    private fun inferExt(t: com.katplus.app.data.local.entity.TrackEntity): String {
        t.localFilePath?.takeIf { it.isNotBlank() && !it.startsWith("http") }?.let {
            val e = File(it).extension; if (e.isNotBlank()) return e
        }
        return "m4a"
    }

    /**
     * Resolve collision-free names for a batch of (folder, track, ext). Returns
     * a map keyed by "id@folderAbsolutePath" so the same track in two folders
     * gets independent resolution.
     */
    private fun resolvePerFolder(
        reqs: List<Triple<File, com.katplus.app.data.local.entity.TrackEntity, String>>
    ): Map<String, String> {
        val out = HashMap<String, String>()
        reqs.groupBy { it.first.absolutePath }.forEach { (dirPath, group) ->
            val items = group.map { (_, t, ext) -> LibraryLayout.Item(t.id, LibraryLayout.baseName(t.artist, t.title), ext) }
            val resolved = LibraryLayout.resolveNames(items)
            group.forEach { (_, t, _) -> out[t.id + "@" + dirPath] = resolved[t.id] ?: "" }
        }
        return out
    }

    /**
     * Move a track's bytes into the EMO audio pool. Returns the destination
     * file on success (or if it already exists), or null when we couldn't
     * extract a usable single-file copy (HLS without remux support).
     */
    private suspend fun movePoolFile(
        trackId: String,
        currentLocalPath: String?
    ): File? = portMutex(trackId).withLock {
        movePoolFileLocked(trackId, currentLocalPath)
    }

    private suspend fun movePoolFileLocked(
        trackId: String,
        currentLocalPath: String?
    ): File? = withContext(Dispatchers.IO) {
        // CASE A: the row already points to a file on disk (legacy progressive
        // download path or a previous migration). Move/copy it into the pool.
        if (!currentLocalPath.isNullOrBlank() &&
            !currentLocalPath.startsWith("http") &&
            !currentLocalPath.startsWith("cache://")
        ) {
            val source = File(currentLocalPath)
            if (source.exists() && source.length() > 0) {
                // If it's already in the pool, just return.
                if (source.parentFile?.absolutePath == esm.audioPoolDir.absolutePath) {
                    return@withContext source
                }
                val ext = source.extension.ifBlank { "mp3" }
                val dest = esm.audioFile(trackId, ext)
                if (!dest.exists()) {
                    // K-06 class: `copyTo(dest)` writes the FINAL name; a full
                    // disk or a kill leaves a partial `<id>.<ext>` that every
                    // length check accepts. Stage and publish by rename.
                    val destPart = File(dest.parentFile, "${dest.name}.part")
                    runCatching { if (destPart.exists()) destPart.delete() }
                    val copied = runCatching {
                        source.copyTo(destPart, overwrite = true)
                        syncBestEffort(destPart)
                        destPart.length() == source.length() && destPart.renameTo(dest)
                    }.getOrDefault(false)
                    if (!copied) {
                        runCatching { destPart.delete() }
                        appLogger.w(TAG, "movePoolFile: copy failed for $trackId — source left in place")
                        return@withContext null
                    }
                }
                return@withContext dest
            }
        }

        // CASE B: bytes live inside SimpleCache keyed by trackId (progressive
        // downloads use customCacheKey=trackId). Stitch the spans together.
        val cache = MusicCacheManager.getCache(context)
        val spans = cache.getCachedSpans(trackId).sortedBy { it.position }
        if (spans.isEmpty()) return@withContext null
        // K-09a: only a contiguous, file-backed, fully written span list may be
        // concatenated. Sorting and summing was not enough: a hole between two
        // spans produces a byte stream that is wrong from the hole onwards while
        // the size still looks plausible, and a truncated span file yields a
        // short result. The old code published that result and immediately
        // called removeSpan() — deleting the only remaining copy of the bytes.
        val fill = CacheStitch.plan(spans.map { CacheStitch.Span(it.position, it.length, it.file?.length()) })
        if (!fill.complete) {
            appLogger.w(
                TAG,
                "movePoolFile: spans for $trackId are not stitchable (${fill.describe()}) — cache left untouched"
            )
            return@withContext null
        }
        val totalBytes = fill.totalBytes
        if (totalBytes < MIN_BYTES) {
            appLogger.w(TAG, "movePoolFile: too few bytes for $trackId ($totalBytes), skipping")
            return@withContext null
        }
        // Heuristic extension — progressive downloads from VK are .mp3 unless
        // we have a hint otherwise. Storing the wrong extension only affects
        // filename appearance; ExoPlayer's DefaultExtractorsFactory sniffs the
        // container from the bytes themselves.
        val ext = if (currentLocalPath?.contains(".m4a", ignoreCase = true) == true) "m4a" else "mp3"
        val dest = esm.audioFile(trackId, ext)
        if (dest.exists() && dest.length() == totalBytes) {
            return@withContext dest
        }
        runCatching { dest.parentFile?.mkdirs() }
        // B2 (review 2_V14): this branch used to open `dest` — the FINAL pool
        // path — for writing. `<id>.mp3` is a live file for a row that already
        // says isCached=1, so O_TRUNC emptied it before the first span was read,
        // and the catch deleted it as well. Same anti-pattern as K-06, one
        // screen below the code that fixes it: stitch into `.part`, fsync, then
        // rename over the final name.
        val destPart = File(dest.parentFile, "${dest.name}.part")
        runCatching { if (destPart.exists()) destPart.delete() }
        try {
            var written = 0L
            java.io.FileOutputStream(destPart).use { fos ->
                val out = java.io.BufferedOutputStream(fos, 64 * 1024)
                for (span in spans) {
                    // `?: continue` (pre-K-09) silently dropped a hole's worth of
                    // bytes and still published the file. Bail out instead — the
                    // catch keeps the spans, so nothing is lost.
                    val file = span.file ?: error("span at ${span.position} lost its file")
                    written += file.inputStream().use { it.copyTo(out) }
                }
                out.flush()
            }
            // Validate the artifact itself: ENOSPC can cut a copy short without
            // throwing, and this method's failure mode must never be "publish a
            // truncated track".
            syncBestEffort(destPart)
            val published = destPart.length()
            if (!CacheStitch.accepts(fill, published) || written != fill.totalBytes) {
                error("stitched $written bytes, published $published, expected ${fill.totalBytes}")
            }
            if (!destPart.renameTo(dest)) error("could not publish ${destPart.name}")
            // Drop bytes from SimpleCache only now that the copy is on disk and
            // verified. Before K-09a this ran before any length check.
            spans.forEach { runCatching { cache.removeSpan(it) } }
            dest
        } catch (e: Exception) {
            appLogger.w(TAG, "movePoolFile: write failed for $trackId — cache left untouched", e)
            runCatching { destPart.delete() }
            null
        }
    }

    /**
     * Ensure the track's single real file sits at homeDir/fileName. The byte
     * source may currently be: the named home file already (no-op), the row's
     * localFilePath, the old numbered pool file, or a link/copy already in a
     * category folder. We pick the first existing real (non-symlink) file and
     * atomically rename it into place. Returns the home File, or null if no
     * real bytes exist anywhere (caller should markUncached).
     */
    private suspend fun ensureRealFileAtHome(
        track: com.katplus.app.data.local.entity.TrackEntity,
        homeDir: File,
        fileName: String
    ): File? = withContext(Dispatchers.IO) {
        if (!homeDir.exists()) homeDir.mkdirs()
        val home = File(homeDir, fileName)
        if (home.exists() && home.length() > 0) return@withContext home

        val candidates = buildList {
            track.localFilePath
                ?.takeIf { it.isNotBlank() && !it.startsWith("http") && !it.startsWith("cache://") }
                ?.let { add(File(it.removePrefix("file://"))) }
            val safeId = track.id.replace('/', '_').replace(':', '_').replace('\\', '_')
            AUDIO_EXTS
                .forEach { add(File(esm.audioPoolDir, "$safeId.$it")) }
        }
        val source = candidates.firstOrNull { it.exists() && it.length() > 0 && !isSymlink(it) }
            ?: return@withContext null
        return@withContext if (source.absolutePath == home.absolutePath) {
            home
        } else if (source.renameTo(home)) {
            home
        } else {
            // K-06 class: copy into the FINAL home name and then delete the
            // source. A short copy left a truncated home and the `length() > 0`
            // check below accepted it — after which the source was deleted and
            // the bytes existed nowhere in full. Stage, verify the length, then
            // publish with a rename; the source is only removed after that.
            val homePart = File(home.parentFile, "${home.name}.part")
            runCatching { if (homePart.exists()) homePart.delete() }
            val copied = runCatching {
                source.copyTo(homePart, overwrite = true)
                syncBestEffort(homePart)
                homePart.length() == source.length() && homePart.renameTo(home)
            }.getOrDefault(false)
            if (copied) {
                runCatching { source.delete() }
                home
            } else {
                runCatching { homePart.delete() }
                appLogger.w(TAG, "ensureRealFileAtHome: copy failed for ${track.id} — source kept")
                null
            }
        }
    }

    private fun isSymlink(f: File): Boolean =
        runCatching { java.nio.file.Files.isSymbolicLink(f.toPath()) }.getOrDefault(false)

    /**
     * Re-validate every isCached=true track against actual SimpleCache content.
     * The v2 aggressive heal set the flag on every track with a streamUrl,
     * including those the user never explicitly downloaded — so the UI now
     * shows hundreds of tracks as "cached" while tapping them offline falls
     * through to network. This routine reverses the over-restore: any track
     * whose streamUrl AND trackId both return zero cached bytes loses its
     * cache flag. Runs once, guarded by KEY_VALIDATE_DONE.
     */
    suspend fun validateCachedFlagsOnce() = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_VALIDATE_DONE, false)) return@withContext
        appLogger.i(TAG, "validateCachedFlagsOnce: starting")
        val cache = MusicCacheManager.getCache(context)
        val tracks = trackDao.getCachedTracksSync()
        var kept = 0
        var dropped = 0
        for (t in tracks) {
            // Local imports always keep the flag — the file is on /sdcard/EMO/
            // directly and SimpleCache has nothing to say about it.
            if (t.id.startsWith("local:")) { kept++; continue }
            // File-path on disk: trust the file existence check.
            val lp = t.localFilePath
            if (!lp.isNullOrBlank() && !lp.startsWith("http") && !lp.startsWith("cache://")) {
                val f = File(lp)
                if (f.exists() && f.length() > 0) { kept++; continue }
            }
            // For HLS / progressive: any cached bytes under streamUrl OR trackId
            // counts as evidence the user once downloaded this track. The old
            // MIN_BYTES=64KB threshold was wrong for HLS — the streamUrl key
            // there is the *manifest* (1–10KB), so legit HLS tracks would fall
            // below the cutoff and lose the flag. We drop only when BOTH keys
            // return strictly zero bytes; presence of cached manifest is
            // enough signal.
            val urlBytes = if (!t.streamUrl.isNullOrBlank())
                runCatching { cache.getCachedSpans(t.streamUrl).sumOf { it.length } }.getOrDefault(0L)
            else 0L
            val idBytes = runCatching { cache.getCachedSpans(t.id).sumOf { it.length } }.getOrDefault(0L)
            if (urlBytes > 0L || idBytes > 0L) {
                kept++
            } else {
                trackDao.markUncached(t.id)
                dropped++
            }
        }
        prefs.edit().putBoolean(KEY_VALIDATE_DONE, true).apply()
        appLogger.i(TAG, "validateCachedFlagsOnce: kept=$kept dropped=$dropped")
    }

    /**
     * Second-pass HLS migration: for tracks whose bytes live in SimpleCache as
     * segments keyed by segment URL (NOT trackId), pull the manifest out of
     * cache, parse segment URIs, then concatenate every cached segment into a
     * single `_audio/<trackId>.ts` file. ExoPlayer's TS extractor plays the
     * concatenated stream from FileDataSource without re-encoding.
     * Idempotent — once a track has a non-http localFilePath it is skipped.
     */
    suspend fun migrateHlsOnce() = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_HLS_DONE_V9, false)) return@withContext
        if (!esm.hasPermission() || !esm.ensureLayout()) {
            appLogger.i(TAG, "migrateHlsOnce: skipping — no MANAGE_EXTERNAL_STORAGE")
            return@withContext
        }
        appLogger.i(TAG, "migrateHlsOnce: starting (v9 — port missing-file HLS tracks only)")
        val cache = MusicCacheManager.getCache(context)

        // NOTE: there is intentionally NO destructive ".ts → .m4a upgrade" pass
        // here. An on-disk <id>.ts plays fine in ExoPlayer, and the only way to
        // "upgrade" it is to re-run portHlsTrack — which writes to the SAME
        // <id>.ts path (esm.audioFile(id, "ts")), truncating the live file at
        // outputStream() BEFORE it knows whether the re-port will succeed. With
        // a cached manifest but an expired/rotated segment, the port aborts and
        // deletes the file it was writing — destroying the already-playable copy
        // (a "скачалось и пропало" data-loss window). The cosmetic format gain
        // isn't worth that risk, so we leave existing files untouched and only
        // port tracks that have NO usable on-disk file (no live file to clobber).

        val tracks = trackDao.getCachedTracksSync()
        var ported = 0
        var skipped = 0
        for (t in tracks) {
            try {
                if (t.id.startsWith("local:")) { skipped++; continue }
                val lp = t.localFilePath
                // Already migrated → has on-disk path (post-cleanup only matters for local: tracks)
                if (!lp.isNullOrBlank() && !lp.startsWith("http") && !lp.startsWith("cache://")) {
                    val f = File(lp)
                    if (f.exists() && f.length() > 0) { skipped++; continue }
                }
                // The lp-based skip above misses a row that's out of sync:
                // isCached=1 with localFilePath=<http manifest> while a real file
                // physically exists at the canonical path (can happen if a prior
                // session committed the cached flag before migrateOneTrack updated
                // the path). portHlsTrack would then OPEN <id>.ts and truncate
                // that live file before it knows the port outcome. Probe the
                // on-disk convention first (mirrors reconcileCacheWithDisk) and
                // re-link instead of porting over a working file.
                val onDisk = AUDIO_EXTS
                    .map { esm.audioFile(t.id, it) }
                    .firstOrNull { it.exists() && it.length() > 0 }
                if (onDisk != null) {
                    trackDao.updateTrack(t.copy(localFilePath = onDisk.absolutePath, isCached = true))
                    skipped++; continue
                }
                val streamUrl = t.streamUrl
                // HLS only — portHlsTrack expects an .m3u8 manifest. Progressive
                // tracks with a missing file are re-fetched by DownloadManager,
                // not ported here (portHlsTrack would just return null for them).
                if (streamUrl.isNullOrBlank() || !streamUrl.contains(".m3u8", ignoreCase = true)) { skipped++; continue }
                val portedFile = portHlsTrack(t.id, streamUrl, cache)
                if (portedFile != null) {
                    trackDao.updateTrack(t.copy(localFilePath = portedFile.absolutePath, isCached = true))
                    ported++
                } else {
                    skipped++
                }
            } catch (e: Exception) {
                appLogger.w(TAG, "migrateHlsOnce: ${t.id} failed: ${e.message}")
                skipped++
            }
        }
        rebuildCategoryLinks()
        prefs.edit().putBoolean(KEY_HLS_DONE_V9, true).apply()
        appLogger.i(TAG, "migrateHlsOnce: ported=$ported skipped=$skipped")
    }

    /**
     * Per-track migrate hook called by [DownloadManager] right after a track
     * lands in SimpleCache. Mirrors [migrateHlsOnce] but for a single trackId:
     * concats segments, remuxes TS→m4a, updates the Room row's localFilePath,
     * and creates the per-category links (My Music / Liked / playlists) the
     * track belongs to. Idempotent — bails early if the row already points at
     * a usable .m4a on disk.
     *
     * Unlike [rebuildCategoryLinks] this does NOT scan every playlist or every
     * track — that would O(N×P) when mass-migrating thousands of tracks. We
     * touch only the categories the JUST-DOWNLOADED track is in.
     */
    suspend fun migrateOneTrack(trackId: String) = withContext(Dispatchers.IO) {
        if (!esm.hasPermission() || !esm.ensureLayout()) return@withContext
        val track = trackDao.getTrackById(trackId) ?: return@withContext
        if (track.id.startsWith("local:")) return@withContext
        val lp = track.localFilePath

        // Audit Bug #1 fix: previously this only treated a track as
        // "already migrated" when the extension was literally `.m4a`. But
        // progressive (MP3) downloads end with `.mp3` and the file is
        // already in /sdcard/EMO/_audio/<id>.mp3 directly written by
        // DownloadManager. The old code fell through, tried portHlsTrack
        // on a non-HLS URL, got null back, then markUncached'd the row —
        // immediately orphaning the freshly-downloaded file. We now bail
        // out for ANY on-disk file, regardless of extension. Also: do NOT
        // call markUncached from this hook anymore — if HLS remux fails
        // the row's existing state is the right state.
        if (!lp.isNullOrBlank() && !lp.startsWith("http") && !lp.startsWith("cache://")) {
            val f = File(lp)
            if (f.exists() && f.length() > 0) {
                // Still want to refresh symlinks/m3u8 in case categories changed
                // (e.g. user added to a new playlist between cold starts). Cheap.
                linkSingleTrackEverywhere(track)
                return@withContext
            }
        }

        val streamUrl = track.streamUrl
        if (streamUrl.isBlank() || !streamUrl.startsWith("http")) return@withContext

        // Only attempt the HLS remux path for tracks that genuinely use an
        // m3u8 manifest. Progressive .mp3 downloads were handled by
        // DownloadManager directly into _audio/ and shouldn't end up here.
        if (!streamUrl.contains(".m3u8", ignoreCase = true)) return@withContext

        // Defense-in-depth (mirrors the migrateHlsOnce probe): if the row's
        // localFilePath still says http but a real file already exists at the
        // canonical on-disk path, re-link instead of porting — portHlsTrack
        // would otherwise open <id>.ts and truncate that live file before it
        // knows the port outcome. Re-port-over-a-live-file is the recurring
        // data-loss window; never reach portHlsTrack while a file exists.
        val onDisk = AUDIO_EXTS
            .map { esm.audioFile(track.id, it) }
            .firstOrNull { it.exists() && it.length() > 0 }
        if (onDisk != null) {
            trackDao.updateTrack(track.copy(localFilePath = onDisk.absolutePath, isCached = true))
            linkSingleTrackEverywhere(track.copy(localFilePath = onDisk.absolutePath))
            return@withContext
        }

        val cache = MusicCacheManager.getCache(context)
        val ported = portHlsTrack(track.id, streamUrl, cache)
        if (ported == null) {
            // HLS port to _audio/ failed. This is COMMON and NOT proof the track
            // is broken: Media3's HlsDownloader sometimes reports completion
            // before every segment is flushed into SimpleCache, so portHlsTrack
            // can momentarily not find a segment right after a download. The
            // bytes are still in SimpleCache (or re-fetchable), and playTrack
            // resolves a fresh stream URL and plays fine.
            //
            // We must NOT markUncached here: doing so reset freshly-downloaded
            // HLS tracks to "не скачано" and forced the user to re-download them
            // (the reported bug). Leave isCached=true with the http localFilePath
            // — the per-track migrateOneTrack will retry on the next play/cache,
            // and reconcileCacheWithDisk no longer un-caches http rows either.
            appLogger.w(TAG, "migrateOneTrack: $trackId HLS port not ready yet, keeping cached (will retry; localFilePath=$lp)")
            return@withContext
        }
        trackDao.updateTrack(track.copy(localFilePath = ported.absolutePath, isCached = true))
        // Link only into the categories this single track is in — much cheaper
        // than rebuildCategoryLinks when the user mass-caches.
        linkSingleTrackEverywhere(track.copy(localFilePath = ported.absolutePath))
        appLogger.i(TAG, "migrateOneTrack: $trackId → ${ported.absolutePath}")
    }

    private suspend fun linkSingleTrackEverywhere(t: com.katplus.app.data.local.entity.TrackEntity) {
        val localPath = t.localFilePath ?: return
        val source = File(localPath)
        if (!source.exists()) return
        // Same lock as rebuildCategoryTree so this per-download link write is
        // never clobbered by a concurrent full rebuild. Full collision
        // resolution is rebuildCategoryTree's job; this is the fast incremental
        // path that links the just-placed real file into its categories. We do
        // NOT link the home folder onto itself (the real file already lives
        // there) — skip whichever category dir equals the file's own parent.
        categoryLinkMutex.withLock {
            val base = LibraryLayout.baseName(t.artist, t.title)
            val ext = source.extension.ifBlank { "m4a" }
            val name = "$base.$ext"
            val homeParent = source.parentFile?.absolutePath
            fun linkInto(dir: File) {
                if (dir.absolutePath != homeParent) esm.linkOrFallback(source, dir, name)
            }
            runCatching {
                if (libraryTrackDao.getLibrarySync().any { it.id == t.id }) linkInto(esm.myMusicDir)
            }
            runCatching {
                if (likedTrackDao.isLiked(t.id)) linkInto(esm.likedDir)
            }
            runCatching {
                for (p in playlistDao.getAll()) {
                    if (playlistTrackDao.getTracksForPlaylistSync(p.id).any { it.id == t.id })
                        linkInto(esm.playlistDir(p.name))
                }
            }
        }
    }

    /**
     * Pulls cached HLS manifest bytes, parses segment URIs from it (handles
     * both relative and absolute), concatenates every cached segment into
     * `_audio/<trackId>.ts`. Returns the file on success, or null if the
     * manifest isn't cached or no segments are.
     */
    private suspend fun portHlsTrack(trackId: String, manifestUrl: String, cache: androidx.media3.datasource.cache.Cache, cacheOnly: Boolean = false): File? =
        portMutex(trackId).withLock {
            portHlsTrackLocked(trackId, manifestUrl, cache, cacheOnly)
        }

    private suspend fun portHlsTrackLocked(trackId: String, manifestUrl: String, cache: androidx.media3.datasource.cache.Cache, cacheOnly: Boolean): File? = withContext(Dispatchers.IO) {
        val resolved = resolveMediaPlaylist(cache, manifestUrl, depth = 0) ?: return@withContext null
        val (mediaUrl, manifestText) = resolved
        val baseUri = java.net.URI(mediaUrl)

        // Parse AES-128 encryption metadata (if any). VK normally serves AES-128
        // encrypted HLS for full tracks — the key is a 16-byte file at a separate
        // URI and IV is usually derived from the media sequence number. We
        // decrypt on the fly while concatenating.
        val encInfo = parseEncryption(manifestText, baseUri)

        // SAMPLE-AES would require per-NAL-unit unwrapping inside the TS muxing
        // layer (we'd need to demux audio frames first). Out of scope.
        if (manifestText.contains("#EXT-X-KEY:METHOD=SAMPLE-AES", ignoreCase = false)) {
            appLogger.w(TAG, "portHlsTrack: $trackId SAMPLE-AES encrypted, aborting")
            return@withContext null
        }
        // fMP4 needs an init segment prepended and we don't currently handle
        // segment-style MP4 reassembly — abort cleanly so we don't write garbage.
        if (manifestText.contains("#EXT-X-MAP:", ignoreCase = false)) {
            appLogger.w(TAG, "portHlsTrack: $trackId fMP4 with init segment, aborting")
            return@withContext null
        }
        // Any unrecognised METHOD= we haven't parsed → bail. parseEncryption
        // only matches AES-128, so an unknown method that isn't SAMPLE-AES
        // would slip through as encInfo=null with garbled output.
        if (encInfo == null && manifestText.contains("#EXT-X-KEY:METHOD=", ignoreCase = false) &&
            !manifestText.contains("#EXT-X-KEY:METHOD=NONE", ignoreCase = false)) {
            appLogger.w(TAG, "portHlsTrack: $trackId unrecognised EXT-X-KEY, aborting")
            return@withContext null
        }

        // Fetch the 16-byte AES key once up front (try SimpleCache first since
        // ExoPlayer caches key files too, fall back to OkHttp).
        val keyBytes = if (encInfo != null) {
            val (keyUri, explicitIv, msnStart) = encInfo
            appLogger.i(TAG, "portHlsTrack: $trackId AES-128 keyUri=$keyUri explicitIv=${explicitIv != null} msnStart=$msnStart")
            fetchKey(cache, keyUri, cacheOnly)
                ?: run {
                    appLogger.w(TAG, "portHlsTrack: $trackId key fetch failed, aborting")
                    return@withContext null
                }
        } else null

        // Parse segment URIs from the MEDIA playlist (not master). m3u8 lines
        // starting with '#' are directives; non-comment non-blank lines are
        // segment paths, relative to the media playlist's own URL.
        val segments = manifestText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                if (line.startsWith("http")) line
                else baseUri.resolve(line).toString()
            }
            .toList()
        if (segments.isEmpty()) return@withContext null

        // Concatenate cached segments (decrypting each if needed). If ANY
        // segment isn't cached, abort — a half-track would just produce
        // playback errors. We write to a .ts intermediate, then remux to
        // .m4a (stream copy, no re-encode) so the final on-disk format is
        // a clean MP4 container that every Android player understands and
        // that file-managers can identify by extension.
        val tsDest = esm.audioFile(trackId, "ts")
        // K-06: write into a `.part` sibling and publish it with a rename. The
        // old code opened <id>.ts for writing directly, which TRUNCATES the
        // live file before a single byte of the replacement exists — a kill, a
        // missing segment or a decrypt failure then left a 0-byte/half file
        // where a playable track used to be, and every later check
        // (`length() > 0`, forward-scan, validatePlayable) accepted it.
        val tsPart = File(tsDest.parentFile, "${tsDest.name}.part")
        // Defense-in-depth: ensure the pool dir exists right before writing so a
        // missing _audio/ (OEM FUSE quirk / deleted between ensureLayout and now)
        // can't throw FileNotFoundException and fail the port.
        runCatching { tsDest.parentFile?.mkdirs() }
        runCatching { if (tsPart.exists()) tsPart.delete() }
        try {
            java.io.FileOutputStream(tsPart).use { fos ->
                val out = java.io.BufferedOutputStream(fos, 64 * 1024)
                for ((idx, segUrl) in segments.withIndex()) {
                    // Try cache first; fall back to network if the segment isn't
                    // resident. Media3's HlsDownloader sometimes reports the
                    // download as completed before every segment is actually
                    // written into SimpleCache (race between completion event
                    // and final span flush), and a fresh re-cache leaves us
                    // here with manifest cached but segments missing. Pulling
                    // a single ~250KB TS chunk over HTTP is cheap and recovers
                    // the track without forcing the user to re-trigger the
                    // whole download flow.
                    val rawBytes = readCacheKeyBytes(cache, segUrl)
                        ?: (if (cacheOnly) null else fetchSegmentBytes(segUrl))
                        ?: run {
                            runCatching { tsPart.delete() }
                            val why = if (cacheOnly) "cache-only" else "cache+network"
                            appLogger.w(TAG, "portHlsTrack: $trackId missing segment $idx ($why), aborting")
                            return@withContext null
                        }
                    // DECRYPTION DETECTION — empirical finding from diagnostic
                    // logs on real VK cache (track 257842187_456239643, seg1):
                    //
                    //   size=165816 prefix=8 first32=47 40 00 11 00 00 b0 0d ...
                    //   last32=ff ff ff ff ... ff
                    //
                    // The first byte is 0x47 — the MPEG-TS sync marker. The
                    // trailer is 0xff null-packet padding. The bytes are
                    // PLAINTEXT despite the manifest declaring AES-128. This
                    // is because ExoPlayer's Aes128DataSource decrypts each
                    // segment transparently BEFORE the CacheDataSource ever
                    // sees it — the cache layer only stores plaintext.
                    //
                    // The "8 extra bytes" (raw % 16 == 8) are NOT a framing
                    // prefix to strip — they're just how 188-byte TS packets
                    // line up modulo 16 (188 % 16 == 12, so N packets give
                    // N×12 mod 16 of slop; for 882 packets that's 10584 mod
                    // 16 = 8). Decrypting them as ciphertext would yield
                    // garbage because they aren't ciphertext at all.
                    //
                    // So: only decrypt when the segment does NOT start with
                    // the TS sync byte. Real ciphertext is statistically
                    // random and the chance of byte 0 == 0x47 is ~1/256, so
                    // this discriminator is reliable. Fallback to decrypt
                    // remains available for any future cache state where
                    // ExoPlayer stored the raw bytes (e.g. if a 3rd-party
                    // cache extension bypassed Aes128DataSource).
                    val bytes = if (encInfo != null && keyBytes != null && rawBytes.isNotEmpty() && rawBytes[0] != 0x47.toByte()) {
                        val iv = encInfo.second ?: sequenceToIv(encInfo.third + idx)
                        try {
                            decryptCbc(keyBytes, iv, rawBytes, padded = true)
                        } catch (e: Exception) {
                            try {
                                decryptCbc(keyBytes, iv, rawBytes, padded = false)
                            } catch (e2: Exception) {
                                runCatching { tsPart.delete() }
                                appLogger.w(TAG, "portHlsTrack: $trackId decrypt failed at seg $idx (size=${rawBytes.size}, mod16=${rawBytes.size % 16}): pkcs=${e.message} nopad=${e2.message}")
                                return@withContext null
                            }
                        }
                    } else rawBytes
                    out.write(bytes)
                }
                out.flush()
            }
            // R3 (`4_V13`): flush to storage before publishing — best effort,
            // see [syncBestEffort] for why a rejection is logged and not fatal.
            syncBestEffort(tsPart)
        } catch (e: Exception) {
            runCatching { tsPart.delete() }
            appLogger.w(TAG, "portHlsTrack: $trackId write failed: ${e.message}")
            return@withContext null
        }

        // Publish atomically. rename(2) REPLACES the destination, so the live
        // <id>.ts is swapped in one step and never observed half-written.
        if (!tsPart.renameTo(tsDest)) {
            appLogger.w(TAG, "portHlsTrack: $trackId could not publish ${tsPart.name} -> ${tsDest.name}")
            runCatching { tsPart.delete() }
            return@withContext null
        }

        // Remux the concatenated TS into an .m4a (AAC stream copy inside an
        // MP4 container). If remux succeeds we drop the .ts intermediate and
        // return the .m4a path. If it fails (codec we can't mux, malformed
        // sample, etc.) we keep the .ts as a fallback — half-broken playback
        // beats no playback, and the cleanup pass on a future v8 can revisit.
        val m4aDest = esm.audioFile(trackId, "m4a")
        // K-06, same anti-pattern as above: the previous code deleted the live
        // .m4a BEFORE knowing whether the remux would succeed, so a failed
        // remux destroyed a perfectly playable file. Remux into `.part`, publish
        // by rename, and leave the old .m4a untouched on every failure path.
        val m4aPart = File(m4aDest.parentFile, "${m4aDest.name}.part")
        runCatching { if (m4aPart.exists()) m4aPart.delete() }
        val remuxed = remuxTsToM4a(tsDest, m4aPart) && m4aPart.length() > 0L
        if (remuxed) syncBestEffort(m4aPart)
        if (remuxed && m4aPart.renameTo(m4aDest)) {
            runCatching { tsDest.delete() }
            return@withContext m4aDest
        }
        runCatching { if (m4aPart.exists()) m4aPart.delete() }
        if (remuxed) {
            appLogger.w(TAG, "portHlsTrack: $trackId could not publish ${m4aPart.name} -> ${m4aDest.name}")
        } else {
            appLogger.w(TAG, "portHlsTrack: $trackId remux→m4a failed, keeping .ts fallback")
        }
        tsDest
    }

    /**
     * Remux a concatenated MPEG-TS file containing AAC audio into a clean
     * MP4 (.m4a) container — stream copy only, no re-encoding. Returns true
     * on success. Failure modes (missing audio track, unsupported codec,
     * malformed samples) are logged and surfaced as `false` so the caller
     * can fall back to the .ts file.
     *
     * Robustness notes:
     *  - MediaExtractor on a TS file often returns a MediaFormat that lacks
     *    `csd-0` (the AAC AudioSpecificConfig). MediaMuxer's `addTrack`
     *    then fails with "Failed to add the track to the muxer". We
     *    synthesize a 2-byte AAC-LC AudioSpecificConfig from KEY_AAC_PROFILE
     *    / KEY_SAMPLE_RATE / KEY_CHANNEL_COUNT and attach it as csd-0 before
     *    handing the format to the muxer.
     *  - Some TS streams contain ADTS frames; MediaExtractor strips the
     *    7-byte ADTS header for us when returning samples, so the muxer
     *    sees raw AAC frames which is what MP4 wants.
     */
    private fun remuxTsToM4a(tsFile: File, outFile: File): Boolean {
        var wroteAllSamples = false
        var ok = false
        val extractor = android.media.MediaExtractor()
        var muxer: android.media.MediaMuxer? = null
        try {
            extractor.setDataSource(tsFile.absolutePath)
            // Find the first audio track (AAC for VK's HLS streams).
            var audioTrackIdx = -1
            var audioFormat: android.media.MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIdx < 0 || audioFormat == null) {
                appLogger.w(TAG, "remuxTsToM4a: no audio track in ${tsFile.name}")
                return false
            }
            // Bail when the source isn't AAC — we forced output mime to
            // audio/mp4a-latm below; remuxing an MP3 stream into an
            // AAC-flavored MP4 produces files that ExoPlayer plays for ~2
            // sec then gives up (it decodes raw MP3 bytes as garbage AAC).
            // The caller (`portHlsTrack`) gracefully falls back to keeping
            // the .ts intermediate, which ExoPlayer can play via its TS
            // extractor.
            val srcMime = audioFormat.getString(android.media.MediaFormat.KEY_MIME).orEmpty()
            if (!srcMime.contains("mp4a", ignoreCase = true) &&
                !srcMime.contains("aac", ignoreCase = true)) {
                appLogger.w(TAG, "remuxTsToM4a: ${tsFile.name} non-AAC source mime=$srcMime, skipping remux")
                return false
            }
            extractor.selectTrack(audioTrackIdx)

            // Ensure csd-0 is present. Without it MediaMuxer rejects the
            // track. AAC AudioSpecificConfig is 2 bytes for AAC-LC:
            //   5 bits profile (object type, 1-based), 4 bits sample rate
            //   index, 4 bits channel config, 1 bit frame length flag (0),
            //   1 bit depends-on-core (0), 1 bit extension (0).
            // Always build a clean MediaFormat from scratch. Reusing the
            // extractor's format directly fails — TS-extracted formats carry
            // ADTS / mime-type / leftover keys that MediaMuxer rejects with
            // "Failed to add the track to the muxer". A freshly-minted MP4
            // AAC-LC format with explicit mime/profile + synthesized csd-0
            // works in every test on this device.
            val sampleRate = if (audioFormat.containsKey(android.media.MediaFormat.KEY_SAMPLE_RATE))
                audioFormat.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE) else 44100
            val channelCount = if (audioFormat.containsKey(android.media.MediaFormat.KEY_CHANNEL_COUNT))
                audioFormat.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT) else 2
            val profile = if (audioFormat.containsKey(android.media.MediaFormat.KEY_AAC_PROFILE))
                audioFormat.getInteger(android.media.MediaFormat.KEY_AAC_PROFILE)
            else android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC
            val csd = if (audioFormat.containsKey("csd-0")) {
                val src = audioFormat.getByteBuffer("csd-0")!!
                val arr = ByteArray(src.remaining())
                src.duplicate().get(arr)
                arr
            } else {
                buildAacAudioSpecificConfig(profile, sampleRate, channelCount)
            }
            val outFormat = android.media.MediaFormat.createAudioFormat(
                "audio/mp4a-latm", sampleRate, channelCount
            ).apply {
                setInteger(android.media.MediaFormat.KEY_AAC_PROFILE, profile)
                setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csd))
                // ZUI/Lenovo MediaMuxer (and others) reject AAC tracks that
                // lack KEY_MAX_INPUT_SIZE or KEY_BIT_RATE — these fields
                // aren't strictly mandatory by AOSP spec but several OEM
                // muxer impls treat their absence as a hard "Failed to add
                // the track" error. Audit Bug #9: 64 KB was too tight for
                // 320 kbps AAC and HE-AAC SBR frames — muxer silently
                // dropped oversize samples, producing .m4a that played for
                // ~5 sec then EOF. 256 KB is well above the worst-case
                // AAC frame size and matches what stock encoders publish.
                setInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE, 256 * 1024)
                setInteger(android.media.MediaFormat.KEY_BIT_RATE, 128_000)
                if (audioFormat.containsKey(android.media.MediaFormat.KEY_DURATION)) {
                    setLong(android.media.MediaFormat.KEY_DURATION,
                        audioFormat.getLong(android.media.MediaFormat.KEY_DURATION))
                }
            }
            appLogger.i(TAG, "remuxTsToM4a: clean format ${tsFile.name} sr=$sampleRate ch=$channelCount profile=$profile csd=${csd.size}b")

            muxer = android.media.MediaMuxer(
                outFile.absolutePath,
                android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            val muxerTrack = muxer.addTrack(outFormat)
            muxer.start()

            val buffer = java.nio.ByteBuffer.allocate(1 * 1024 * 1024)
            val info = android.media.MediaCodec.BufferInfo()
            var lastPts = -1L
            while (true) {
                buffer.clear()
                val sz = extractor.readSampleData(buffer, 0)
                if (sz < 0) break
                var pts = extractor.sampleTime
                // MP4 requires strictly-increasing PTS. Concatenated TS
                // segments occasionally repeat or rewind the timestamp at
                // segment boundaries; nudge forward by 1µs to keep the
                // muxer happy without affecting audible playback.
                if (pts <= lastPts) pts = lastPts + 1
                lastPts = pts
                info.offset = 0
                info.size = sz
                info.presentationTimeUs = pts
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(muxerTrack, buffer, info)
                extractor.advance()
            }
            wroteAllSamples = true
        } catch (e: Exception) {
            appLogger.w(TAG, "remuxTsToM4a failed for ${tsFile.name}: ${e.message}")
        } finally {
            // FIX-04 (`5_V11`): success means "the muxer FINISHED the file", and
            // `stop()` is where MediaMuxer writes the moov box. The old code set
            // `ok = true` before `stop()` and swallowed its exception, so a
            // half-finalised MP4 (right name, no moov, `length() > 0`) could
            // replace a good `.m4a` and then have the `.ts` fallback deleted.
            // A throwing `stop()` now means "the remux did not complete".
            ok = wroteAllSamples && runCatching { muxer?.stop(); true }.getOrDefault(false)
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
        if (!ok) {
            runCatching { if (outFile.exists()) outFile.delete() }
        }
        return ok
    }

    /**
     * Builds the 2-byte AAC AudioSpecificConfig (MPEG-4 Part 3 §1.6.2.1) that
     * MP4 needs as `csd-0`. Format (big-endian, 16 bits):
     *   AAAAA BBBB CCCC D E F
     * where A=object type (5 bits, 1-based), B=sample rate index (4 bits),
     * C=channel config (4 bits), D=frame length flag (0 here = 1024-sample
     * frame), E=depends-on-core (0), F=extension (0).
     */
    private fun buildAacAudioSpecificConfig(aacProfileOneBased: Int, sampleRate: Int, channelCount: Int): ByteArray {
        val srTable = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350
        )
        var sampleRateIndex = srTable.indexOf(sampleRate)
        if (sampleRateIndex < 0) sampleRateIndex = 4   // 44100 fallback
        // MediaFormat's KEY_AAC_PROFILE follows MediaCodecInfo's 1-based
        // codes (AACObjectLC=2). AudioSpecificConfig uses the same numbering.
        val objectType = if (aacProfileOneBased in 1..31) aacProfileOneBased else 2
        val channelConfig = channelCount.coerceIn(0, 7)
        val b0 = ((objectType and 0x1F) shl 3) or ((sampleRateIndex ushr 1) and 0x07)
        val b1 = ((sampleRateIndex and 0x01) shl 7) or ((channelConfig and 0x0F) shl 3)
        return byteArrayOf(b0.toByte(), b1.toByte())
    }

    /**
     * Parses an AES-128 `#EXT-X-KEY` line from a media playlist plus the
     * starting media sequence number. Returns Triple(absoluteKeyUri,
     * explicitIvOrNull, mediaSequenceStart) or null when the manifest is not
     * AES-128 encrypted (NONE, missing, or another method like SAMPLE-AES).
     */
    private fun parseEncryption(manifestText: String, baseUri: java.net.URI): Triple<String, ByteArray?, Long>? {
        val keyLineRegex = Regex("""#EXT-X-KEY:METHOD=AES-128([^\r\n]*)""")
        val match = keyLineRegex.find(manifestText) ?: return null
        val attrs = match.groupValues[1]
        val uriRegex = Regex("""URI="([^"]+)"""")
        val keyUri = uriRegex.find(attrs)?.groupValues?.get(1) ?: return null
        val keyUriAbsolute = if (keyUri.startsWith("http")) keyUri
                             else baseUri.resolve(keyUri).toString()
        val ivRegex = Regex("""IV=(?:0x|0X)?([0-9a-fA-F]+)""")
        val ivMatch = ivRegex.find(attrs)
        val explicitIv = ivMatch?.let {
            val hex = it.groupValues[1]
            // Per spec IV is always 128 bits = 32 hex chars. Pad if short
            // (some encoders emit unpadded hex).
            runCatching { hexToBytes(hex.padStart(32, '0')) }.getOrNull()
        }
        val msnRegex = Regex("""#EXT-X-MEDIA-SEQUENCE:(\d+)""")
        val msnStart = msnRegex.find(manifestText)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return Triple(keyUriAbsolute, explicitIv, msnStart)
    }

    /**
     * AES-128-CBC decrypt with switchable padding. The HLS spec says PKCS#7
     * but in practice the segment can be exact-block-length and use NoPadding.
     * We try PKCS#5 (== PKCS#7 here) first, fall back to NoPadding.
     */
    private fun decryptCbc(key: ByteArray, iv: ByteArray, ciphertext: ByteArray, padded: Boolean): ByteArray {
        val transform = if (padded) "AES/CBC/PKCS5Padding" else "AES/CBC/NoPadding"
        val cipher = javax.crypto.Cipher.getInstance(transform)
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key, "AES"),
            javax.crypto.spec.IvParameterSpec(iv)
        )
        return cipher.doFinal(ciphertext)
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length == 32) { "expected 16-byte (32 hex char) IV, got ${hex.length}" }
        return ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    /**
     * Builds a 16-byte big-endian IV from a media sequence number, per the HLS
     * spec when no explicit IV is present in the EXT-X-KEY line. The sequence
     * number occupies the last 8 bytes; the upper 8 are zero.
     */
    private fun sequenceToIv(sequenceNumber: Long): ByteArray {
        val iv = ByteArray(16)
        for (i in 0..7) {
            iv[15 - i] = ((sequenceNumber shr (i * 8)) and 0xFF).toByte()
        }
        return iv
    }

    /**
     * Fetches the 16-byte AES key referenced by an EXT-X-KEY URI. Prefers
     * SimpleCache (ExoPlayer caches key files alongside segments) and falls
     * back to a direct HTTPS GET when the cache miss. Returns null on any
     * failure — caller treats that as "abort this track".
     */
    private suspend fun fetchKey(
        cache: androidx.media3.datasource.cache.Cache,
        keyUri: String,
        cacheOnly: Boolean = false
    ): ByteArray? = withContext(Dispatchers.IO) {
        val cached = readCacheKeyBytes(cache, keyUri)
        if (cached != null && cached.size == 16) return@withContext cached
        if (cacheOnly) return@withContext null
        try {
            val req = okhttp3.Request.Builder().url(keyUri).build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    appLogger.w(TAG, "fetchKey: HTTP ${resp.code} for $keyUri")
                    return@withContext null
                }
                val bytes = resp.body?.bytes() ?: return@withContext null
                if (bytes.size != 16) {
                    appLogger.w(TAG, "fetchKey: expected 16 bytes, got ${bytes.size}")
                    return@withContext null
                }
                bytes
            }
        } catch (e: Exception) {
            appLogger.w(TAG, "fetchKey: network failed for $keyUri: ${e.message}")
            null
        }
    }

    /**
     * Returns the (mediaPlaylistUrl, mediaPlaylistText) pair. If `url` already
     * points at a media playlist, returns it directly. If it's a master
     * playlist (contains `#EXT-X-STREAM-INF`), recursively follows the first
     * variant whose bytes happen to be in cache. Bounded recursion (depth=2).
     */
    private fun resolveMediaPlaylist(
        cache: androidx.media3.datasource.cache.Cache,
        url: String,
        depth: Int
    ): Pair<String, String>? {
        if (depth > 2) return null
        val bytes = readCacheKeyBytes(cache, url) ?: return null
        val text = bytes.toString(Charsets.UTF_8)
        if (!text.contains("#EXTM3U")) return null
        if (!text.contains("#EXT-X-STREAM-INF")) {
            // Already a media playlist
            return url to text
        }
        // Master playlist — find the first variant URI and recurse
        val base = java.net.URI(url)
        val lines = text.lines()
        for (i in lines.indices) {
            if (lines[i].startsWith("#EXT-X-STREAM-INF")) {
                // Next non-comment non-blank line is the variant URI
                for (j in i + 1 until lines.size) {
                    val candidate = lines[j].trim()
                    if (candidate.isNotEmpty() && !candidate.startsWith("#")) {
                        val nested = if (candidate.startsWith("http")) candidate
                                     else base.resolve(candidate).toString()
                        val resolved = resolveMediaPlaylist(cache, nested, depth + 1)
                        if (resolved != null) return resolved
                        break  // try the next STREAM-INF block
                    }
                }
            }
        }
        return null
    }

    /**
     * Network fallback for HLS segments that aren't (or aren't fully) in
     * SimpleCache. Used by portHlsTrack when Media3 reports the download as
     * complete but a specific segment is missing from the cache view. Returns
     * null on any non-2xx response (typically 404 for VK URLs that have
     * actually expired CDN-side) so the caller can abort gracefully.
     */
    private fun fetchSegmentBytes(url: String): ByteArray? {
        return try {
            // Audit Bug #10 fix: explicitly request identity (no gzip)
            // encoding. OkHttp's BridgeInterceptor auto-decompresses when
            // it added Accept-Encoding itself, but when WE pass a request
            // through, some CDNs gzip-encode anyway and we'd write the
            // compressed bytes verbatim — concatenated they become
            // unparseable garbage and the .m4a remux output stops after
            // the first valid frame.
            val req = okhttp3.Request.Builder()
                .url(url)
                .header("Accept-Encoding", "identity")
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    appLogger.w(TAG, "fetchSegmentBytes: HTTP ${resp.code} for $url")
                    return null
                }
                val bytes = resp.body?.bytes()
                // Sanity gate: TS segments are typically ≥1 KB. A response
                // smaller than this is almost always a CDN error page that
                // came back with HTTP 200 (VK does this on rate-limit).
                if (bytes == null || bytes.size < 1024) {
                    appLogger.w(TAG, "fetchSegmentBytes: response too small (${bytes?.size}B), treating as failure")
                    return null
                }
                // First-byte check: real MPEG-TS starts with 0x47 sync.
                // Anything else (HTML error, JSON envelope, etc.) is invalid.
                if (bytes[0] != 0x47.toByte()) {
                    appLogger.w(TAG, "fetchSegmentBytes: not a TS segment (first byte=${"%02x".format(bytes[0])}), treating as failure")
                    return null
                }
                bytes
            }
        } catch (e: Exception) {
            appLogger.w(TAG, "fetchSegmentBytes: network error: ${e.message}")
            null
        }
    }

    private fun readCacheKeyBytes(cache: androidx.media3.datasource.cache.Cache, key: String): ByteArray? {
        val spans = cache.getCachedSpans(key).sortedBy { it.position }
        if (spans.isEmpty()) return null
        // K-09b: same continuity rule as movePoolFile. A truncated segment used
        // to come back as a short-but-non-null ByteArray, so callers treated a
        // half-downloaded HLS segment (or a partial .ts playlist chunk) as a
        // valid one and wrote it into the ported track.
        val fill = CacheStitch.plan(spans.map { CacheStitch.Span(it.position, it.length, it.file?.length()) })
        if (!fill.complete) {
            appLogger.w(TAG, "readCacheKeyBytes: $key is not stitchable (${fill.describe()})")
            return null
        }
        if (fill.totalBytes > 200L * 1024 * 1024) return null  // 200MB sanity cap
        val out = java.io.ByteArrayOutputStream(fill.totalBytes.toInt())
        var written = 0L
        for (span in spans) {
            val f = span.file ?: return null
            written += f.inputStream().use { it.copyTo(out) }
        }
        if (!CacheStitch.accepts(fill, written)) {
            appLogger.w(TAG, "readCacheKeyBytes: $key assembled $written of ${fill.totalBytes} bytes")
            return null
        }
        return out.toByteArray()
    }

    private companion object {
        const val TAG = "StorageMigration"
        const val PREFS = "storage_migration"
        const val KEY_DONE = "migration_v1_done"
        const val KEY_HEAL_DONE = "heal_v1_done"
        const val KEY_HEAL_V2_DONE = "heal_v2_done"
        // v2: semantics tightened — markUncached only when BOTH streamUrl and
        // trackId cache keys are zero bytes AND no on-disk file (was: a 64KB
        // threshold). Bumped so devices that ran v1 re-run the safer logic.
        const val KEY_VALIDATE_DONE = "validate_v2_done"
        const val KEY_HLS_DONE = "hls_migration_v1_done"
        const val KEY_HLS_DONE_V2 = "hls_migration_v2_done"
        const val KEY_HLS_DONE_V3 = "hls_migration_v3_done"
        const val KEY_HLS_DONE_V4 = "hls_migration_v4_done"
        const val KEY_HLS_DONE_V5 = "hls_migration_v5_done"
        const val KEY_HLS_DONE_V6 = "hls_migration_v6_done"
        const val KEY_HLS_DONE_V8 = "hls_migration_v8_done"
        const val KEY_HLS_DONE_V9 = "hls_migration_v9_done"
        const val KEY_REPAIR_V1_DONE = "repair_v1_done"
        const val KEY_M4A_TO_MP3_DONE = "m4a_to_mp3_rescue_v1_done"
        /** Whole-library re-encode to MP3. Bump the suffix if the rules change. */
        const val KEY_MP3_CONVERT_DONE = "mp3_convert_v1_done"
        /** K-10: per-track failure counters for the mp3 pass, see [Mp3Retry]. */
        const val KEY_MP3_FAILURES = "mp3_convert_v1_failures"
        const val KEY_NAMED_LAYOUT_DONE = "named_layout_v1_done"
        // Recovery for the named-layout migration that demoted SimpleCache-only
        // (HLS) tracks. Bump the suffix when the recovery semantics change so
        // existing devices re-run it.
        const val KEY_NAMED_RECACHE_DONE = "named_recache_v1_done"
        const val MIN_BYTES = 64 * 1024L

        /**
         * R6/FIX-06: THE audio-pool extension list, best container first. There
         * used to be six copies of it in this file with two different orders
         * (`.mp3` before `.ts` here, `.ts` before `.mp3` there), so "the pool
         * probe" meant two different things depending on the caller. Every
         * probe, resolver and rank now reads this one list.
         *
         * `m4a` first: a remuxed copy is the same audio in a container every
         * player understands, while a leftover `.ts` is what a killed port
         * leaves behind.
         */
        val AUDIO_EXTS = listOf("m4a", "mp3", "ts", "m4b", "ogg", "flac", "wav")

        /** Temp files (`*.part`, `*.swap`) older than this are swept at startup. */
        const val TEMP_MAX_AGE_MS = 6L * 60L * 60L * 1000L
    }
}
