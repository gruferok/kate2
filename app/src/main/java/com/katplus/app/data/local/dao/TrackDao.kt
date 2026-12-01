package com.katplus.app.data.local.dao

import androidx.room.*
import com.katplus.app.data.local.entity.TrackEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface TrackDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTrack(track: TrackEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTracks(tracks: List<TrackEntity>)

    /**
     * Insert a track only if it doesn't exist yet. Used by [upsertFromNetwork]
     * to avoid wiping out cache state on existing rows.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(track: TrackEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllIfAbsent(tracks: List<TrackEntity>)

    /**
     * Refresh only the network-derived metadata for an existing row. Critically
     * leaves [TrackEntity.isCached] and [TrackEntity.localFilePath] untouched so
     * a network refresh does NOT invalidate already-downloaded files.
     */
    @Query(
        "UPDATE tracks SET title = :title, artist = :artist, duration = :duration, " +
        "coverUrl = :coverUrl, streamUrl = :streamUrl WHERE id = :id"
    )
    suspend fun updateNetworkFields(
        id: String,
        title: String,
        artist: String,
        duration: Long,
        coverUrl: String,
        streamUrl: String
    )

    /**
     * Upsert a track from a network response without disturbing offline cache state.
     * - Inserts if absent (new tracks get isCached=false, localFilePath=null).
     * - Updates only network fields if present (preserves existing cache fields).
     */
    @Transaction
    suspend fun upsertFromNetwork(track: TrackEntity) {
        insertIfAbsent(track)
        updateNetworkFields(
            id = track.id,
            title = track.title,
            artist = track.artist,
            duration = track.duration,
            coverUrl = track.coverUrl,
            streamUrl = track.streamUrl
        )
    }

    @Transaction
    suspend fun upsertAllFromNetwork(tracks: List<TrackEntity>) {
        insertAllIfAbsent(tracks)
        for (t in tracks) {
            updateNetworkFields(t.id, t.title, t.artist, t.duration, t.coverUrl, t.streamUrl)
        }
    }

    @Update
    suspend fun updateTrack(track: TrackEntity)

    @Query("SELECT * FROM tracks WHERE id = :id")
    suspend fun getTrackById(id: String): TrackEntity?

    @Query("SELECT * FROM tracks WHERE id IN (:ids)")
    suspend fun getTracksByIdsRaw(ids: List<String>): List<TrackEntity>

    @Transaction
    suspend fun getTracksByIds(ids: List<String>): List<TrackEntity> {
        if (ids.isEmpty()) return emptyList()
        val distinct = ids.distinct()
        if (distinct.size <= 500) return getTracksByIdsRaw(distinct)
        return distinct.chunked(500).flatMap { getTracksByIdsRaw(it) }
    }

    @Query("SELECT * FROM tracks")
    fun getAllTracks(): Flow<List<TrackEntity>>

    @Query("DELETE FROM tracks WHERE id = :id")
    suspend fun deleteTrackById(id: String)

    @Query("SELECT * FROM tracks WHERE isCached = 1")
    fun getCachedTracks(): Flow<List<TrackEntity>>

    /**
     * Id-only variant for the UI's "cached" badge set. The full-entity flow
     * above materializes every column for thousands of rows on each `tracks`
     * write (downloads completing, metadata refreshes) — pure waste when the
     * subscriber only builds a Set<String> of ids.
     */
    @Query("SELECT id FROM tracks WHERE isCached = 1")
    fun getCachedTrackIdsFlow(): Flow<List<String>>

    @Query("SELECT * FROM tracks WHERE isCached = 1")
    suspend fun getCachedTracksSync(): List<TrackEntity>

    /**
     * Used by the post-migration heal pass: any track that has a non-empty
     * streamUrl but is currently flagged uncached is a candidate for
     * restoration, since the broken v1 migration set isCached=false +
     * localFilePath=NULL on every HLS track even though the bytes were
     * still resident in SimpleCache.
     */
    @Query("SELECT * FROM tracks WHERE isCached = 0 AND streamUrl != ''")
    suspend fun getUncachedWithStreamUrlSync(): List<TrackEntity>

    /**
     * Uncached tracks that the user actually keeps (library / liked / any
     * playlist) and that still have a streamable url. Used by the named-layout
     * recovery pass to re-materialise tracks whose isCached flag the migration
     * stripped: their HLS segments usually still sit in SimpleCache, so the
     * recovery re-builds a named file from cache with no network traffic. We
     * scope to collection members (not every uncached row) so the recovery
     * never silently mass-downloads thousands of never-saved search results.
     */
    @Query(
        """
        SELECT * FROM tracks
        WHERE isCached = 0 AND id NOT LIKE 'local:%' AND streamUrl LIKE 'http%'
          AND id IN (
            SELECT trackId FROM library_tracks
            UNION SELECT trackId FROM liked_tracks
            UNION SELECT trackId FROM playlist_tracks
          )
        """
    )
    suspend fun getUncachedCollectionMembers(): List<TrackEntity>

    @Query("UPDATE tracks SET isCached = 0, localFilePath = NULL WHERE id = :id")
    suspend fun markUncached(id: String)

    /** Sets (or clears, when [path] is null) a track's custom cover path. */
    @Query("UPDATE tracks SET customCoverPath = :path WHERE id = :id")
    suspend fun setCustomCover(id: String, path: String?)

    /**
     * Blanks a track's streamUrl when VK has no playable url for it. Makes the
     * UI badge it "Недоступно" and lets a future enqueueTrack blank-skip it
     * instead of re-queueing → fail every time the user mass-caches.
     */
    @Query("UPDATE tracks SET streamUrl = '' WHERE id = :id")
    suspend fun clearStreamUrl(id: String)

    /** Bulk lookup used to overlay locally-stored custom covers onto network results. */
    @Query("SELECT id, customCoverPath FROM tracks WHERE id IN (:ids) AND customCoverPath IS NOT NULL")
    suspend fun getCustomCoversByIdsRaw(ids: List<String>): List<TrackCoverRow>

    @Transaction
    suspend fun getCustomCoversByIds(ids: List<String>): List<TrackCoverRow> {
        if (ids.isEmpty()) return emptyList()
        val distinct = ids.distinct()
        if (distinct.size <= 500) return getCustomCoversByIdsRaw(distinct)
        return distinct.chunked(500).flatMap { getCustomCoversByIdsRaw(it) }
    }

    /**
     * Removes pseudo-track rows whose id is actually a URL (created by
     * CacheRecovery seeding every SimpleCache key — including per-segment
     * HLS URLs — as a TrackEntity). Real track ids are `<owner>_<audio>`
     * digits; nothing valid starts with `http`. Used by the v2 auto-recache
     * to scrub the DB before scanning.
     */
    @Query("DELETE FROM tracks WHERE id LIKE 'http%'")
    suspend fun deleteUrlIdRows(): Int

    /**
     * Audit Bug #3 repair: the heal-v2 pass 2 wrote `isCached=1` +
     * `localFilePath=<http manifest URL>` for thousands of tracks the user
     * never actually downloaded. Those URLs are signed-and-expired now, so
     * `playTrack` happily passes them to ExoPlayer which fails after 1-2 sec.
     * This one-shot UPDATE resets the phantom flags: any cached row whose
     * `localFilePath` is still an http(s) URL gets dropped back to
     * un-cached, leaving only rows whose path points at an on-disk file.
     */
    @Query("UPDATE tracks SET isCached = 0, localFilePath = NULL WHERE isCached = 1 AND localFilePath LIKE 'http%' AND id NOT LIKE 'local:%'")
    suspend fun resetPhantomCacheFlags(): Int

    /**
     * "Clear all cache" flag reset. This only un-points rows; it deletes
     * nothing. DownloadManager.clearAllCache must delete the VK files these
     * rows point at BEFORE calling it, or the bytes are orphaned under
     * /sdcard/EMO and a re-download lands beside them as "(2)".
     *
     * `local:` imports are excluded: their bytes are the user's own imported
     * file, which clear-cache never deletes, so they are still there. Nulling
     * localFilePath would drop them out of the EMO tree rebuild and make
     * "remove" forget to delete the file, orphaning it.
     */
    @Query("UPDATE tracks SET isCached = 0, localFilePath = NULL WHERE isCached = 1 AND id NOT LIKE 'local:%'")
    suspend fun markAllUncached(): Int

    /**
     * Total row count. CacheRecovery's "is the DB wiped?" signal — a cached-row
     * count can't tell a wipe apart from a user who simply has no downloads.
     */
    @Query("SELECT COUNT(*) FROM tracks")
    suspend fun countAll(): Int
}

/** Projection row for [TrackDao.getCustomCoversByIds]. */
data class TrackCoverRow(
    val id: String,
    val customCoverPath: String?
)
