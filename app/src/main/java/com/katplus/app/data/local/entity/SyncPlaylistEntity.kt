package com.katplus.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "sync_playlists")
data class SyncPlaylistEntity(
    @PrimaryKey val playlistId: String,
    val name: String,
    val lastSyncTimestamp: Long,
    val isAutoSyncEnabled: Boolean,
    val trackChecksum: String
)
