package com.katplus.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A playlist mutation (add / remove a track) that was applied locally but has
 * NOT yet been confirmed by VK — typically because the device was offline when
 * the user made the change. A background flush replays these against VK when
 * connectivity returns; on success (or a definitive VK rejection) the row is
 * dropped. The local Room state is always the source of truth for the UI; this
 * table only exists to eventually reconcile it with the server.
 */
@Entity(tableName = "pending_playlist_ops")
data class PendingPlaylistOpEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** [OP_ADD] or [OP_REMOVE]. */
    val op: String,
    val trackId: String,
    val playlistId: String,
    val ownerId: String,
    val createdAt: Long
) {
    companion object {
        const val OP_ADD = "add"
        const val OP_REMOVE = "remove"
    }
}
