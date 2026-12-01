package com.katplus.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Cached snapshot of a playlist entity from `audio.getPlaylists`. Lets the
 * Playlists tab render instantly after a cold start without any network or
 * valid token; tracks live in [PlaylistTrackEntity] keyed by playlistId so
 * navigating into a cached playlist also works offline.
 */
@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey val id: String,
    val name: String,
    val ownerId: String,
    val accessKey: String?,
    val coverUrl: String?,
    val trackCount: Int,
    /** ms-epoch at which this row was last refreshed from the network. */
    val updatedAt: Long,
    /** Sort key — lower goes first. Mirrors VK's playlist order. */
    val position: Int
)
