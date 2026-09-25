package com.katplus.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

enum class DownloadStatus {
    QUEUED, DOWNLOADING, COMPLETED, FAILED
}

@Entity(
    tableName = "download_queue",
    indices = [
        androidx.room.Index(value = ["status"]),
        androidx.room.Index(value = ["status", "nextAttemptAt"])
    ]
)
data class DownloadQueueEntity(
    @PrimaryKey val trackId: String,
    val url: String,
    val status: DownloadStatus,
    val priority: Int = 0,
    val playlistId: String? = null,
    val retryCount: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val lastAttemptAt: Long? = null,
    val nextAttemptAt: Long? = null,
    val errorMessage: String? = null
)
