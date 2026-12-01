package com.katplus.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.katplus.app.data.local.entity.LibraryTrackEntity
import com.katplus.app.data.local.entity.TrackEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface LibraryTrackDao {
    @Query(
        "SELECT tracks.* FROM tracks " +
        "INNER JOIN library_tracks ON tracks.id = library_tracks.trackId " +
        "ORDER BY library_tracks.position ASC"
    )
    fun observeLibrary(): Flow<List<TrackEntity>>

    @Query(
        "SELECT tracks.* FROM tracks " +
        "INNER JOIN library_tracks ON tracks.id = library_tracks.trackId " +
        "ORDER BY library_tracks.position ASC"
    )
    suspend fun getLibrarySync(): List<TrackEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<LibraryTrackEntity>)

    @Query("DELETE FROM library_tracks")
    suspend fun clear()

    @Query("DELETE FROM library_tracks WHERE trackId NOT LIKE 'local:%'")
    suspend fun clearVkTracks()

    @Query("DELETE FROM library_tracks WHERE trackId = :trackId")
    suspend fun removeById(trackId: String)

    /**
     * Atomically replaces the library set: clears all rows then inserts the new
     * ordering. Used after a successful network refresh.
     */
    @Transaction
    suspend fun replaceLibrary(rows: List<LibraryTrackEntity>) {
        clear()
        insertAll(rows)
    }

    /** Junction ids in library order (no JOIN, so rows without metadata count too). */
    @Query("SELECT trackId FROM library_tracks ORDER BY position ASC")
    suspend fun getLibraryIdsSync(): List<String>

    /**
     * Rewrite the library from a VK snapshot WITHOUT dropping `local:` imports
     * (they live only here, VK never returns them) and, when [vkComplete] is
     * false, without dropping anything at all — see [LibraryMerge.merge].
     * Reading the current ids inside the same transaction means an import that
     * commits concurrently can't be lost between the read and the rewrite.
     */
    @Transaction
    suspend fun mergeLibraryFromVk(vkIds: List<String>, vkComplete: Boolean) {
        val merged = com.katplus.app.data.repository.LibraryMerge.merge(getLibraryIdsSync(), vkIds, vkComplete)
        clear()
        insertAll(merged.mapIndexed { idx, id -> LibraryTrackEntity(trackId = id, position = idx) })
    }

    @Query("UPDATE library_tracks SET position = :position WHERE trackId = :trackId")
    suspend fun updatePosition(trackId: String, position: Int)

    /**
     * Shifts every existing position by [amount] (positive = pushes everyone
     * down). Used by [LocalTrackImporter] to insert freshly-imported tracks at
     * the TOP of the library while preserving the relative order of existing
     * rows.
     */
    @Query("UPDATE library_tracks SET position = position + :amount")
    suspend fun shiftAllPositionsBy(amount: Int)

    /**
     * Audit Bug #6 + #11 fix: remove `library_tracks` rows whose `trackId`
     * is a URL (these were inserted by CacheRecovery when it seeded library
     * with SimpleCache keys — HLS segment URLs got promoted to "tracks").
     * After `deleteUrlIdRows` on the tracks table, these are orphan FK
     * references that drop tracks from the UI via INNER JOIN.
     */
    @Query("DELETE FROM library_tracks WHERE trackId LIKE 'http%'")
    suspend fun removeUrlIdRows(): Int

    /**
     * Bulk-rewrite the order of the library. Caller passes the full ordered
     * list of track ids; we assign position=index per row. Transactional so
     * a partial write can't leave the table half-reordered. VK API mirror
     * (audio.reorder) is performed separately by the repository.
     */
    @Transaction
    suspend fun reorderAll(newOrder: List<String>) {
        newOrder.forEachIndexed { idx, trackId -> updatePosition(trackId, idx) }
    }
}
