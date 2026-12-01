package com.katplus.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.katplus.app.data.local.entity.PendingUploadEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PendingUploadDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: PendingUploadEntity): Long

    /** Returns all rows whose next attempt time is due, oldest first, in batches. */
    @Query(
        "SELECT * FROM pending_upload WHERE nextAttemptAt <= :nowMs " +
        "ORDER BY createdAt ASC LIMIT :limit"
    )
    suspend fun getDueBatch(nowMs: Long, limit: Int): List<PendingUploadEntity>

    @Query("DELETE FROM pending_upload WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query(
        "UPDATE pending_upload SET attemptCount = :attemptCount, " +
        "lastAttemptAt = :lastAttemptAt, nextAttemptAt = :nextAttemptAt, " +
        "lastError = :lastError WHERE id = :id"
    )
    suspend fun updateAttempt(
        id: Long,
        attemptCount: Int,
        lastAttemptAt: Long,
        nextAttemptAt: Long,
        lastError: String?
    )

    @Query("SELECT COUNT(*) FROM pending_upload")
    fun observeCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM pending_upload")
    suspend fun countSync(): Int
}
