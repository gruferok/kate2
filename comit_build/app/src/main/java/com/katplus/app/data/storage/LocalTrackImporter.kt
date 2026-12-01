package com.katplus.app.data.storage

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.media3.common.util.UnstableApi
import com.katplus.app.data.local.dao.LibraryTrackDao
import com.katplus.app.data.local.dao.PlaylistDao
import com.katplus.app.data.local.dao.PlaylistTrackDao
import com.katplus.app.data.local.dao.TrackDao
import com.katplus.app.data.local.entity.LibraryTrackEntity
import com.katplus.app.data.local.entity.PlaylistTrackEntity
import com.katplus.app.data.local.entity.TrackEntity
import com.katplus.app.data.log.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Imports user-picked local audio files (via SAF) into the EMO audio pool
 * and adds them to the user's Library as `local:<uuid>` tracks. The local-
 * prefix lets VK-API code paths short-circuit cleanly: a track id beginning
 * with "local:" never touches audio.add / audio.delete.
 */
@UnstableApi
@Singleton
class LocalTrackImporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val esm: ExternalStorageManager,
    private val trackDao: TrackDao,
    private val libraryTrackDao: LibraryTrackDao,
    private val playlistTrackDao: PlaylistTrackDao,
    private val playlistDao: PlaylistDao,
    private val appLogger: AppLogger
) {

    /**
     * Import [uris] one by one. Returns the number successfully imported.
     * Partial failures (e.g. one corrupt file) don't abort the batch.
     *
     * When [targetPlaylistId] is non-null, each successfully imported track is
     * also appended to that playlist (Room-only — local tracks never round-trip
     * to VK). [targetPlaylistName], when present, drives the EMO/Playlists/<name>/
     * symlink slot too.
     */
    suspend fun importBatch(
        uris: List<Uri>,
        targetPlaylistId: String? = null,
        targetPlaylistName: String? = null
    ): Int = withContext(Dispatchers.IO) {
        if (!esm.hasPermission()) {
            appLogger.w(TAG, "importBatch: no storage permission")
            return@withContext 0
        }
        if (!esm.ensureLayout()) {
            appLogger.w(TAG, "importBatch: layout setup failed")
            return@withContext 0
        }
        var ok = 0
        // Iterate in REVERSE so the first-picked URI is imported LAST, which
        // (because importOne prepends to the library) leaves it at position 0.
        // End result: a batch of 5 picks shows up at the top with the picker
        // order preserved (first-picked = topmost).
        for (uri in uris.asReversed()) {
            try {
                if (importOne(uri, targetPlaylistId, targetPlaylistName)) ok++
            } catch (e: Exception) {
                appLogger.w(TAG, "importBatch: failed for $uri: ${e.message}", e)
            }
        }
        appLogger.i(TAG, "importBatch: $ok/${uris.size} imported (playlist=$targetPlaylistId)")
        ok
    }

    private suspend fun importOne(
        uri: Uri,
        targetPlaylistId: String? = null,
        targetPlaylistName: String? = null
    ): Boolean {
        val resolver = context.contentResolver
        // Pull a friendly filename and size from the SAF cursor (if available).
        var displayName: String? = null
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) displayName = c.getString(0)
            }
        }
        val originalName = displayName ?: uri.lastPathSegment ?: "imported"
        val extFromName = File(originalName).extension.ifBlank {
            // Derive from mime-type when filename has none.
            when (resolver.getType(uri)) {
                "audio/mpeg", "audio/mp3" -> "mp3"
                "audio/mp4", "audio/x-m4a", "audio/m4a" -> "m4a"
                "audio/ogg" -> "ogg"
                "audio/flac" -> "flac"
                "audio/wav", "audio/x-wav" -> "wav"
                else -> "mp3"
            }
        }
        val uuid = UUID.randomUUID().toString()
        val trackId = "local:$uuid"
        // Write to staging first; the real home file name needs the metadata
        // (title/artist) we read below, so we can't name it yet.
        val stagingFile = File(esm.stagingDir, "${trackId.replace(':', '_')}.$extFromName")
        runCatching { stagingFile.parentFile?.mkdirs() }

        try {
            resolver.openInputStream(uri).use { input ->
                if (input == null) {
                    appLogger.w(TAG, "importOne: openInputStream returned null for $uri")
                    return false
                }
                stagingFile.outputStream().use { out -> input.copyTo(out) }
            }
        } catch (e: Exception) {
            appLogger.w(TAG, "importOne: copy failed for $uri", e)
            runCatching { stagingFile.delete() }
            return false
        }
        if (stagingFile.length() == 0L) {
            stagingFile.delete()
            return false
        }

        // Extract metadata + embedded cover art.
        val retriever = MediaMetadataRetriever()
        var title: String? = null
        var artist: String? = null
        var durationMs: Long = 0L
        var coverPath: String = ""
        try {
            retriever.setDataSource(stagingFile.absolutePath)
            title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val cover = retriever.embeddedPicture
            if (cover != null && cover.isNotEmpty()) {
                // Covers live in _covers/ (not the audio tree) so the named-layout
                // migration's pool cleanup never deletes them.
                val coverFile = File(esm.coversDir, "${trackId.replace(':', '_')}_cover.jpg")
                runCatching { esm.coversDir.mkdirs(); coverFile.writeBytes(cover) }
                if (coverFile.exists()) coverPath = "file://${coverFile.absolutePath}"
            }
        } catch (e: Exception) {
            appLogger.w(TAG, "importOne: metadata extraction failed for $uri", e)
        } finally {
            runCatching { retriever.release() }
        }

        val finalTitle = title?.takeIf { it.isNotBlank() }
            ?: File(originalName).nameWithoutExtension.ifBlank { "Импорт" }
        val finalArtist = artist?.takeIf { it.isNotBlank() } ?: "Локальные файлы"

        // Place the real file under its name in the My Music home folder, on a
        // FREE name. "Artist - Title.ext" may already be another track's home
        // (a VK download, an earlier import): renameTo replaces it and the old
        // copyTo(overwrite = true) did too, destroying those bytes — and a later
        // "remove" of this import would then delete the shared file.
        runCatching { esm.myMusicDir.mkdirs() }
        val homeName = LibraryLayout.freeFileName(
            LibraryLayout.baseName(finalArtist, finalTitle), extFromName
        ) { name -> File(esm.myMusicDir, name).let { it.exists() || isSymlink(it) } }
        val destFile = File(esm.myMusicDir, homeName)
        var placed = stagingFile.renameTo(destFile)
        if (!placed) {
            placed = try {
                stagingFile.copyTo(destFile, overwrite = false)
                true
            } catch (e: FileAlreadyExistsException) {
                // Someone else's file took the name since we picked it — it is
                // not ours, so never touch it.
                false
            } catch (e: Exception) {
                appLogger.w(TAG, "importOne: copy into My Music failed for $uri", e)
                runCatching { destFile.delete() } // our own partial copy
                false
            }
            if (placed) runCatching { stagingFile.delete() }
        }
        if (!placed || !destFile.isFile || destFile.length() == 0L) {
            // No Room row yet, so nothing points at a missing file. Drop our
            // temp artifacts; the user's original stays in the SAF source.
            appLogger.w(TAG, "importOne: could not place '$homeName' in My Music for $uri")
            runCatching { stagingFile.delete() }
            if (coverPath.isNotEmpty()) runCatching { File(coverPath.removePrefix("file://")).delete() }
            return false
        }
        val streamUrl = "file://${destFile.absolutePath}"

        val entity = TrackEntity(
            id = trackId,
            title = finalTitle,
            artist = finalArtist,
            duration = durationMs,
            coverUrl = coverPath,
            streamUrl = streamUrl,
            isCached = true,
            localFilePath = destFile.absolutePath
        )
        trackDao.insertTrack(entity)
        // Insert at the TOP of the library: shift every existing row down by
        // one, then place the new track at position 0. UX-wise, a freshly
        // imported file should be the first thing the user sees in Library.
        // In a batch import, callers iterate URIs in reverse so the first-
        // picked file ends up topmost (see importBatch).
        libraryTrackDao.shiftAllPositionsBy(1)
        libraryTrackDao.insertAll(
            listOf(LibraryTrackEntity(trackId = trackId, position = 0))
        )
        // The real file already lives in My Music — no self-link needed.
        // Optional: if the caller is importing INTO a specific playlist, mirror
        // into the playlist_tracks table and drop a per-playlist link. We
        // compute the next position from the current set size rather than
        // depending on a DB-level auto-increment.
        if (targetPlaylistId != null) {
            // Re-importing the same file yields the same trackId; the REPLACE
            // insert is a no-op for membership then, so only bump the visible
            // counter when the junction row is genuinely new.
            if (playlistTrackDao.containsTrack(targetPlaylistId, trackId) == 0) {
                val currentPlaylistTracks = playlistTrackDao.getTracksForPlaylistSync(targetPlaylistId)
                playlistTrackDao.insertAll(
                    listOf(
                        PlaylistTrackEntity(
                            playlistId = targetPlaylistId,
                            trackId = trackId,
                            position = currentPlaylistTracks.size
                        )
                    )
                )
                playlistDao.adjustTrackCount(targetPlaylistId, +1)
            }
            if (targetPlaylistName != null) {
                // homeName is the collision-free name actually used on disk.
                esm.linkOrFallback(destFile, esm.playlistDir(targetPlaylistName), homeName)
            }
        }
        appLogger.i(TAG, "importOne: $trackId added as '$finalArtist - $finalTitle' (playlist=$targetPlaylistId)")
        return true
    }

    // runCatching also absorbs NoClassDefFoundError: java.nio.file is API 26+, minSdk is 24.
    private fun isSymlink(f: File): Boolean =
        runCatching { java.nio.file.Files.isSymbolicLink(f.toPath()) }.getOrDefault(false)

    private companion object {
        const val TAG = "LocalTrackImporter"
    }
}
