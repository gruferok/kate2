package com.katplus.app.data.local.entity

import androidx.room.Entity

/**
 * Marks a track as belonging to the current user's VK library, with a position
 * for stable ordering. Decoupled from [TrackEntity] so that library membership
 * can be rewritten in one transaction without touching cache state.
 */
@Entity(tableName = "library_tracks", primaryKeys = ["trackId"])
data class LibraryTrackEntity(
    val trackId: String,
    val position: Int
)
