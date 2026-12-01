package com.katplus.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.katplus.app.data.local.entity.PlaylistEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PlaylistDao {

    @Query("SELECT * FROM playlists ORDER BY position ASC, updatedAt DESC")
    fun observeAll(): Flow<List<PlaylistEntity>>

    @Query("SELECT * FROM playlists ORDER BY position ASC, updatedAt DESC")
    suspend fun getAll(): List<PlaylistEntity>

    @Query("SELECT * FROM playlists WHERE id = :id")
    suspend fun getById(id: String): PlaylistEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(playlists: List<PlaylistEntity>)

    /**
     * Replace the whole table with the freshest server snapshot. Used after a
     * successful audio.getPlaylists call so the local cache mirrors what the
     * user actually has now (and old/deleted playlists disappear).
     */
    @androidx.room.Transaction
    suspend fun replaceAll(playlists: List<PlaylistEntity>) {
        deleteAll()
        upsertAll(playlists)
    }

    @Query("DELETE FROM playlists")
    suspend fun deleteAll()

    /**
     * Nudge the cached VK counter after a LOCAL add/remove so the list shows
     * the real number immediately, offline included. The next successful
     * audio.getPlaylists snapshot overwrites it with the server value (which
     * converges once the pending-op queue is flushed).
     */
    @Query("UPDATE playlists SET trackCount = MAX(0, trackCount + :delta) WHERE id = :id")
    suspend fun adjustTrackCount(id: String, delta: Int)

    /**
     * Pin the counter to an exact value. Used after a full reset of a foreign
     * playlist's local copy: the delta-based adjust above can't recover from
     * however many local removals preceded the reset, but at that moment we
     * know the true size — it's the row set we just wrote.
     */
    @Query("UPDATE playlists SET trackCount = :count WHERE id = :id")
    suspend fun setTrackCount(id: String, count: Int)

    @Query("DELETE FROM playlists WHERE id IN (:ids)")
    suspend fun deleteByIdsRaw(ids: List<String>)

    @androidx.room.Transaction
    suspend fun deleteByIds(ids: List<String>) {
        if (ids.isEmpty()) return
        val distinct = ids.distinct()
        if (distinct.size <= 500) {
            deleteByIdsRaw(distinct)
            return
        }
        for (chunk in distinct.chunked(500)) {
            deleteByIdsRaw(chunk)
        }
    }
}
