package com.katplus.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.katplus.app.data.local.entity.PendingPlaylistOpEntity

@Dao
interface PendingPlaylistOpDao {
    @Insert
    suspend fun insert(op: PendingPlaylistOpEntity): Long

    /** Oldest-first so replays preserve the order the user made them. */
    @Query("SELECT * FROM pending_playlist_ops ORDER BY createdAt ASC, id ASC")
    suspend fun getAll(): List<PendingPlaylistOpEntity>

    @Query("SELECT COUNT(*) FROM pending_playlist_ops")
    suspend fun count(): Int

    @Query("DELETE FROM pending_playlist_ops WHERE id = :id")
    suspend fun deleteById(id: Long)

    /**
     * Collapse an opposing pending op for the same (track, playlist). E.g. if
     * the user removes a track offline and then re-adds it before any flush,
     * the pending REMOVE is meaningless and must not later undo the add.
     */
    @Query("DELETE FROM pending_playlist_ops WHERE trackId = :trackId AND playlistId = :playlistId AND op = :op")
    suspend fun deleteMatching(trackId: String, playlistId: String, op: String)

    @Query("DELETE FROM pending_playlist_ops")
    suspend fun deleteAll()
}
