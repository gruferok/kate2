package com.katplus.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.katplus.app.data.local.entity.EqProfileEntity
import com.katplus.app.data.local.entity.TrackEqOverrideEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface EqProfileDao {

    @Query("SELECT * FROM eq_profiles ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<EqProfileEntity>>

    @Query("SELECT * FROM eq_profiles ORDER BY updatedAt DESC")
    suspend fun getAll(): List<EqProfileEntity>

    @Query("SELECT * FROM eq_profiles WHERE isActive = 1 LIMIT 1")
    suspend fun getActive(): EqProfileEntity?

    @Query("SELECT * FROM eq_profiles WHERE isActive = 1 LIMIT 1")
    fun observeActive(): Flow<EqProfileEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: EqProfileEntity)

    @Update
    suspend fun update(profile: EqProfileEntity)

    @Query("DELETE FROM eq_profiles WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE eq_profiles SET isActive = 0")
    suspend fun clearActive()

    @Query("UPDATE eq_profiles SET isActive = 1 WHERE id = :id")
    suspend fun markActive(id: String)

    /** Atomically demote everyone else and promote [id]. */
    @Transaction
    suspend fun setActive(id: String) {
        clearActive()
        markActive(id)
    }

    // ── Per-track overrides ───────────────────────────────────────────────

    @Query("SELECT * FROM track_eq_overrides WHERE trackId = :trackId LIMIT 1")
    suspend fun getOverride(trackId: String): TrackEqOverrideEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOverride(override: TrackEqOverrideEntity)

    @Query("DELETE FROM track_eq_overrides WHERE trackId = :trackId")
    suspend fun deleteOverride(trackId: String)

    @Query("DELETE FROM track_eq_overrides")
    suspend fun deleteAllOverrides()
}
