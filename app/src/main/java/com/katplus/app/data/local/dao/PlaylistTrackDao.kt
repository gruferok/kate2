package com.katplus.app.data.local.dao

import androidx.room.*
import com.katplus.app.data.local.entity.PlaylistTrackEntity
import com.katplus.app.data.local.entity.TrackEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PlaylistTrackDao {
    @Query("SELECT * FROM playlist_tracks WHERE playlistId = :playlistId ORDER BY position ASC")
    fun getTracksForPlaylist(playlistId: String): Flow<List<PlaylistTrackEntity>>

    @Query("SELECT tracks.* FROM tracks INNER JOIN playlist_tracks ON tracks.id = playlist_tracks.trackId WHERE playlist_tracks.playlistId = :playlistId ORDER BY playlist_tracks.position ASC")
    suspend fun getTracksForPlaylistSync(playlistId: String): List<TrackEntity>

    /** Reactive variant — emits whenever tracks for this playlist change. */
    @Query("SELECT tracks.* FROM tracks INNER JOIN playlist_tracks ON tracks.id = playlist_tracks.trackId WHERE playlist_tracks.playlistId = :playlistId ORDER BY playlist_tracks.position ASC")
    fun getTracksForPlaylistFlow(playlistId: String): Flow<List<TrackEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(playlistTracks: List<PlaylistTrackEntity>)

    @Query("DELETE FROM playlist_tracks WHERE playlistId = :playlistId")
    suspend fun deleteTracksForPlaylist(playlistId: String)

    @Query("DELETE FROM playlist_tracks")
    suspend fun deleteAll()

    /** @return rows actually deleted — lets callers keep counters honest. */
    @Query("DELETE FROM playlist_tracks WHERE playlistId = :playlistId AND trackId = :trackId")
    suspend fun deleteTrackFromPlaylist(playlistId: String, trackId: String): Int

    /**
     * Membership check against the junction table itself. The JOIN-based
     * [getTracksForPlaylistSync] misses rows whose `tracks` entry was scrubbed,
     * which would let a re-add double-bump the playlist counter.
     */
    @Query("SELECT COUNT(*) FROM playlist_tracks WHERE playlistId = :playlistId AND trackId = :trackId")
    suspend fun containsTrack(playlistId: String, trackId: String): Int

    @Query("UPDATE playlist_tracks SET position = :position WHERE playlistId = :playlistId AND trackId = :trackId")
    suspend fun updatePosition(playlistId: String, trackId: String, position: Int)

    /**
     * Bulk-rewrite the order of tracks inside a single playlist. Caller passes
     * the full ordered list of track ids; we assign position=index per row.
     * Transactional so a partial write can't leave the playlist half-reordered.
     */
    @Transaction
    suspend fun reorderInPlaylist(playlistId: String, newOrder: List<String>) {
        newOrder.forEachIndexed { idx, trackId -> updatePosition(playlistId, trackId, idx) }
    }

    /**
     * Atomically replace a playlist's junction rows (delete-then-insert) in one
     * transaction so a kill between the two can't leave the playlist empty.
     */
    @Transaction
    suspend fun replaceTracksForPlaylist(playlistId: String, rows: List<PlaylistTrackEntity>) {
        deleteTracksForPlaylist(playlistId)
        insertAll(rows)
    }

    /** Audit Bug #6 fix: drop playlist-track rows whose trackId is a URL. */
    @Query("DELETE FROM playlist_tracks WHERE trackId LIKE 'http%'")
    suspend fun removeUrlIdRows(): Int
}
