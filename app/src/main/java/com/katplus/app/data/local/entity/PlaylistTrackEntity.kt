package com.katplus.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index

/**
 * Composite PK is (playlistId, trackId). The composite index can satisfy
 * lookups by playlistId (the leading column), but joins on `trackId` —
 * `tracks INNER JOIN playlist_tracks ON tracks.id = playlist_tracks.trackId`
 * — would have to scan the whole table. The explicit index on `trackId`
 * lets the query planner pick the right side automatically.
 */
@Entity(
    tableName = "playlist_tracks",
    primaryKeys = ["playlistId", "trackId"],
    indices = [Index("trackId")]
)
data class PlaylistTrackEntity(
    val playlistId: String,
    val trackId: String,
    val position: Int
)
