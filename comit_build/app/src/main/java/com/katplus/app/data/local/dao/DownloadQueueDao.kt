package com.katplus.app.data.local.dao

import androidx.room.*
import com.katplus.app.data.local.entity.DownloadQueueEntity
import com.katplus.app.data.local.entity.DownloadStatus
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadQueueDao {
    @Query("SELECT * FROM download_queue ORDER BY priority DESC")
    fun getAllDownloads(): Flow<List<DownloadQueueEntity>>

    /** Track IDs in QUEUED or DOWNLOADING state (for the per-track UI indicator). */
    @Query("SELECT trackId FROM download_queue WHERE status IN ('QUEUED','DOWNLOADING')")
    fun observeActiveTrackIds(): Flow<List<String>>

    @Query("SELECT * FROM download_queue WHERE trackId = :trackId")
    suspend fun getDownloadById(trackId: String): DownloadQueueEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(download: DownloadQueueEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(downloads: List<DownloadQueueEntity>)

    @Update
    suspend fun update(download: DownloadQueueEntity)

    @Query("UPDATE download_queue SET status = :status WHERE trackId = :trackId")
    suspend fun updateStatus(trackId: String, status: DownloadStatus)

    @Query("DELETE FROM download_queue WHERE trackId = :trackId")
    suspend fun deleteById(trackId: String)

    @Query("DELETE FROM download_queue WHERE status = 'COMPLETED'")
    suspend fun clearCompleted()

    /** Drop all FAILED rows ("убрать все ошибки"). */
    @Query("DELETE FROM download_queue WHERE status = 'FAILED'")
    suspend fun clearFailed()

    /** Re-queue every FAILED row from scratch ("перезапустить все ошибки"). Returns count requeued. */
    @Query(
        "UPDATE download_queue SET status='QUEUED', retryCount=0, nextAttemptAt=NULL, " +
        "errorMessage=NULL WHERE status='FAILED'"
    )
    suspend fun requeueAllFailed(): Int

    /** Count of FAILED rows — drives visibility of the error-action buttons. */
    @Query("SELECT COUNT(*) FROM download_queue WHERE status = 'FAILED'")
    suspend fun countFailed(): Int

    /** Returns all rows that are ready to process right now (QUEUED and nextAttemptAt is null or past). */
    @Query(
        "SELECT * FROM download_queue WHERE status = 'QUEUED' " +
        "AND (nextAttemptAt IS NULL OR nextAttemptAt <= :nowMs) " +
        "ORDER BY priority DESC, createdAt ASC"
    )
    suspend fun getPendingDownloads(nowMs: Long): List<DownloadQueueEntity>

    /**
     * Single next-ready row (LIMIT 1). Used by parallel workers to CLAIM one
     * row at a time under a mutex without loading the whole pending list per
     * claim. The caller must immediately mark it DOWNLOADING (still inside the
     * claim lock) so the next worker's query skips it.
     */
    @Query(
        "SELECT * FROM download_queue WHERE status = 'QUEUED' " +
        "AND (nextAttemptAt IS NULL OR nextAttemptAt <= :nowMs) " +
        "ORDER BY priority DESC, createdAt ASC LIMIT 1"
    )
    suspend fun getNextPending(nowMs: Long): DownloadQueueEntity?

    /** Count of rows currently DOWNLOADING — used to know when the queue is truly idle. */
    @Query("SELECT COUNT(*) FROM download_queue WHERE status = 'DOWNLOADING'")
    suspend fun countDownloading(): Int

    /**
     * Soonest future retry time among QUEUED rows still in their backoff window.
     * Lets the processor sleep until a row becomes ready instead of dying when
     * everything is temporarily backed off. Null when no future-dated QUEUED row.
     */
    @Query(
        "SELECT MIN(nextAttemptAt) FROM download_queue " +
        "WHERE status = 'QUEUED' AND nextAttemptAt IS NOT NULL AND nextAttemptAt > :nowMs"
    )
    suspend fun getNextQueuedAttemptAt(nowMs: Long): Long?

    /** Delete all rows whose status is QUEUED or DOWNLOADING (used by cancelAll). */
    @Query("DELETE FROM download_queue WHERE status IN ('QUEUED','DOWNLOADING')")
    suspend fun clearPendingAndInFlight()

    /** Wipe the entire queue history — used by clearAllCache. */
    @Query("DELETE FROM download_queue")
    suspend fun deleteAll()

    /**
     * Rows left in DOWNLOADING state indicate the app was killed mid-download.
     * Reset them to QUEUED so the processor picks them up on next start instead
     * of leaving them stuck forever (getPendingDownloads only selects QUEUED).
     */
    @Query("UPDATE download_queue SET status = 'QUEUED' WHERE status = 'DOWNLOADING'")
    suspend fun resetStuckDownloading()

    /** Count of rows by status — used for progress reporting. */
    @Query("SELECT COUNT(*) FROM download_queue WHERE status = :status")
    suspend fun countByStatus(status: DownloadStatus): Int

    /** Total rows ever inserted (any status) — used for totalQueued in progress. */
    @Query("SELECT COUNT(*) FROM download_queue")
    suspend fun countAll(): Int

    data class StatusCount(val status: DownloadStatus, val count: Int)

    /**
     * Single-query aggregate of all status buckets — replaces three separate
     * COUNT calls per progress refresh. With a 200-track bulk download this
     * cuts ~600 round-trips down to ~200.
     */
    @Query("SELECT status, COUNT(*) AS count FROM download_queue GROUP BY status")
    suspend fun countsByStatus(): List<StatusCount>
}
