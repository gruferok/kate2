package com.katplus.app.data.local.dao

import androidx.room.*
import com.katplus.app.data.local.entity.SyncPlaylistEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncPlaylistDao {
    @Query("SELECT * FROM sync_playlists WHERE playlistId = :playlistId")
    suspend fun getSyncPlaylist(playlistId: String): SyncPlaylistEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(syncPlaylist: SyncPlaylistEntity)

    @Update
    suspend fun update(syncPlaylist: SyncPlaylistEntity)

    @Query("SELECT * FROM sync_playlists WHERE isAutoSyncEnabled = 1")
    fun getAutoSyncEnabledPlaylists(): Flow<List<SyncPlaylistEntity>>
}
