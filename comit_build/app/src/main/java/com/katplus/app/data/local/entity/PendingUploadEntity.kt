package com.katplus.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class UploadKind { LOG, REPORT }

@Entity(
    tableName = "pending_upload",
    indices = [Index(value = ["nextAttemptAt"]), Index(value = ["createdAt"])]
)
data class PendingUploadEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: UploadKind,
    val fileName: String,
    val content: String,
    val createdAt: Long = System.currentTimeMillis(),
    val attemptCount: Int = 0,
    val lastAttemptAt: Long = 0,
    val nextAttemptAt: Long = 0,
    val lastError: String? = null
)
