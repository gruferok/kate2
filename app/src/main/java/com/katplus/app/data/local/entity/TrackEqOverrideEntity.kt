package com.katplus.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Per-track equalizer override. When the player starts playing a track id
 * present in this table, [bandsJson] takes precedence over the active
 * global profile. Seeded from the active profile on creation (not zeroed),
 * so the user customises a copy rather than starting flat.
 */
@Entity(tableName = "track_eq_overrides")
data class TrackEqOverrideEntity(
    @PrimaryKey val trackId: String,
    val bandsJson: String,
    val updatedAt: Long
)
