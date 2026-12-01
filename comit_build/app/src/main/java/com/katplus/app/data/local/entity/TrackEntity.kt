package com.katplus.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * `isCached` is indexed: it's the hottest WHERE column in the app (the cached
 * list/flow, the janitor, recovery, reconcile and every migration pass filter on
 * it — ~9 full scans per cold start otherwise). The table also grows unbounded
 * with search results (`upsertAllFromNetwork` persists every hit), so a scan
 * costs far more than the cached subset would suggest.
 */
@Entity(
    tableName = "tracks",
    indices = [Index(value = ["isCached"])]
)
data class TrackEntity(
    @PrimaryKey val id: String,
    val title: String,
    val artist: String,
    val duration: Long,
    val coverUrl: String,
    val streamUrl: String,
    val isCached: Boolean = false,
    val localFilePath: String? = null,
    // Absolute path to a user-set cover under EMO/_covers/<id>.jpg. When set it
    // overrides coverUrl in the UI. Null = use the VK-provided coverUrl.
    val customCoverPath: String? = null
)
