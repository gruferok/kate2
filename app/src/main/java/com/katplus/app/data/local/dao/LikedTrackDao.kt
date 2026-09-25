package com.katplus.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.katplus.app.data.local.entity.LikedTrackEntity
import com.katplus.app.data.local.entity.TrackEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface LikedTrackDao {
    /**
     * Order: user-curated `position` first, with `addedAt DESC` as a tiebreaker
     * so freshly-liked tracks (with the same starting position) land on top.
     * Drag-reorder writes `position` per row through [reorderAll]; legacy rows
     * with position=0 still sort by addedAt as before.
     */
    @Query(
        "SELECT tracks.* FROM tracks " +
        "INNER JOIN liked_tracks ON tracks.id = liked_tracks.trackId " +
        "ORDER BY liked_tracks.position ASC, liked_tracks.addedAt DESC"
    )
    fun observeLiked(): Flow<List<TrackEntity>>

    @Query("SELECT trackId FROM liked_tracks ORDER BY position ASC, addedAt DESC")
    fun observeLikedIds(): Flow<List<String>>

    @Query("SELECT EXISTS(SELECT 1 FROM liked_tracks WHERE trackId = :trackId)")
    suspend fun isLiked(trackId: String): Boolean

    /**
     * One-shot snapshot of every liked id. Used by the category-tree rebuild to
     * resolve membership from a Set instead of running one [isLiked] query per
     * track (N+1), and to avoid calling a suspend DAO from a non-suspend local
     * helper — which silently compiled to a null-Continuation call that always
     * threw (swallowed by runCatching) and made every track look un-liked.
     */
    @Query("SELECT trackId FROM liked_tracks")
    suspend fun getAllLikedIdsSync(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: LikedTrackEntity)

    @Query("DELETE FROM liked_tracks WHERE trackId = :trackId")
    suspend fun remove(trackId: String)

    @Query("SELECT MAX(position) FROM liked_tracks")
    suspend fun maxPosition(): Int?

    /**
     * Lowest `position` currently in use. A new like is written at `min - 1` so
     * it lands at the TOP of the list — the user expects the track they just
     * hearted to be the first thing they see — without renumbering every other
     * row. `position` is a plain INTEGER with no unsigned constraint, so going
     * negative is fine and the `ORDER BY position ASC` in [observeLiked] keeps
     * working unchanged.
     */
    @Query("SELECT MIN(position) FROM liked_tracks")
    suspend fun minPosition(): Int?

    @Query("UPDATE liked_tracks SET position = :position WHERE trackId = :trackId")
    suspend fun updatePosition(trackId: String, position: Int)

    /**
     * Bulk-rewrite the order of liked tracks. Caller passes the full ordered
     * list of track ids; we assign position=index per row. Wrapped in a
     * transaction so a partial write can't leave the table half-reordered.
     */
    @Transaction
    suspend fun reorderAll(newOrder: List<String>) {
        newOrder.forEachIndexed { idx, trackId -> updatePosition(trackId, idx) }
    }

    /** Audit Bug #6 fix: drop liked rows whose trackId is actually a URL. */
    @Query("DELETE FROM liked_tracks WHERE trackId LIKE 'http%'")
    suspend fun removeUrlIdRows(): Int
}
