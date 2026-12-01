package com.katplus.app.data.local.entity

import androidx.room.Entity

/**
 * Membership row: a like is just "this track id is in my liked set, with an
 * order and a timestamp." The track's metadata still lives in [TrackEntity];
 * unliking does NOT delete the metadata row, so cached files survive an
 * accidental tap on the heart and can still be replayed offline.
 */
@Entity(tableName = "liked_tracks", primaryKeys = ["trackId"])
data class LikedTrackEntity(
    val trackId: String,
    val position: Int,
    val addedAt: Long = System.currentTimeMillis()
)
