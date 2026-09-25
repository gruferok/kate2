package com.katplus.app.data.log

import com.katplus.app.data.cache.NetworkAvailability
import com.katplus.app.data.gdrive.DeviceIdProvider
import com.katplus.app.data.gdrive.GDriveAuth
import com.katplus.app.data.gdrive.GDriveClient
import com.katplus.app.data.local.dao.PendingUploadDao
import com.katplus.app.data.local.entity.PendingUploadEntity
import com.katplus.app.data.local.entity.UploadKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class UploadWorker @Inject constructor(
    private val pendingUploadDao: PendingUploadDao,
    private val gDriveAuth: GDriveAuth,
    private val gDriveClient: GDriveClient,
    private val deviceIdProvider: DeviceIdProvider,
    private val networkAvailability: NetworkAvailability,
    private val logger: AppLogger
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drainMutex = Mutex()
    private var drainJob: Job? = null

    companion object {
        private const val TAG = "UploadWorker"
        private const val BATCH_SIZE = 20
        private const val MAX_ATTEMPTS = 8
        private const val MAX_PAYLOAD_BYTES = 1_048_576 // 1 MB
        private const val TRUNCATE_MARKER = "\n--- truncated ---\n"

        private val VK_TOKEN_REGEX = Regex("""vk1\.a\.[A-Za-z0-9_\-]+""")
        private val ACCESS_TOKEN_REGEX = Regex("""access_token=[^&\s]+""")

        /** Exponential backoff schedule in milliseconds: 1m, 2m, 5m, 10m, 30m, 1h, 6h, 24h */
        private val BACKOFF_MS = longArrayOf(
            60_000L,
            120_000L,
            300_000L,
            600_000L,
            1_800_000L,
            3_600_000L,
            21_600_000L,
            86_400_000L
        )

        fun backoffForAttempt(attemptCount: Int): Long =
            BACKOFF_MS.getOrElse(attemptCount) { BACKOFF_MS.last() }

        fun redact(text: String): String {
            var r = VK_TOKEN_REGEX.replace(text, "vk1.a.[REDACTED]")
            r = ACCESS_TOKEN_REGEX.replace(r, "access_token=[REDACTED]")
            return r
        }

        fun trimPayload(content: String): String {
            val bytes = content.toByteArray(Charsets.UTF_8)
            if (bytes.size <= MAX_PAYLOAD_BYTES) return content
            // Keep the tail (most recent log lines); prepend truncation marker.
            val trimmed = String(bytes, bytes.size - MAX_PAYLOAD_BYTES, MAX_PAYLOAD_BYTES, Charsets.UTF_8)
            return TRUNCATE_MARKER + trimmed
        }
    }

    init {
        // Auto-resume: when network flips false → true, kick the drain.
        scope.launch {
            networkAvailability.online
                // StateFlow already collapses identical consecutive values via
                // operator fusion, so distinctUntilChanged() is a no-op here
                // (the Kotlin compiler upgrades the deprecation to an error).
                .drop(1) // skip the initial emission; we kick explicitly at App startup
                .collect { isOnline ->
                    if (isOnline) {
                        logger.i(TAG, "Network back online — kicking upload queue")
                        kick()
                    }
                }
        }
    }

    /** Idempotent: schedules a drain pass; ignored if one is already running. */
    fun kick() {
        if (drainJob?.isActive == true) return
        drainJob = scope.launch {
            drainOnce()
        }
    }

    /**
     * Pulls one batch of due rows and attempts upload for each.
     * Bails the entire pass immediately if the device is offline.
     * Only one pass runs at a time (Mutex).
     */
    suspend fun drainOnce() = drainMutex.withLock {
        if (!gDriveAuth.isConfigured) return@withLock
        if (!networkAvailability.isOnline()) return@withLock

        val now = System.currentTimeMillis()
        val batch = pendingUploadDao.getDueBatch(nowMs = now, limit = BATCH_SIZE)
        for (row in batch) {
            if (!networkAvailability.isOnline()) break
            processRow(row)
        }
    }

    private suspend fun processRow(row: PendingUploadEntity) {
        // Defense-in-depth: re-redact at upload time in case stored content
        // had a token that slipped through an earlier redact pass.
        val safeContent = redact(row.content)

        val uploadResult: Result<Unit> = runCatching {
            val result: Result<Unit>? = gDriveAuth.withAccessToken { token ->
                val deviceId = deviceIdProvider.deviceId
                val deviceFolderId = gDriveClient.ensureDeviceFolderTree(token, deviceId)
                    ?: return@withAccessToken Result.failure(
                        IllegalStateException("Не удалось создать папку на Drive")
                    )
                val subFolder = when (row.kind) {
                    UploadKind.LOG -> "logs"
                    UploadKind.REPORT -> "reports"
                }
                val folderId = gDriveClient.findOrCreateFolder(token, subFolder, deviceFolderId)
                    ?: run {
                        // The device folder id is memoized in GDriveClient; if it
                        // went stale (trashed / other account), re-walk next time.
                        gDriveClient.invalidateDeviceFolder()
                        return@withAccessToken Result.failure(
                            IllegalStateException("Не удалось найти папку $subFolder")
                        )
                    }
                gDriveClient.uploadTextFile(token, row.fileName, safeContent, folderId).map { }
                    .onFailure { gDriveClient.invalidateDeviceFolder() }
            }
            result ?: Result.failure(IllegalStateException("GDrive не авторизован"))
        }.getOrElse { e -> Result.failure(e) }

        if (uploadResult.isSuccess) {
            pendingUploadDao.deleteById(row.id)
            logger.i(TAG, "Uploaded ${row.kind} ${row.fileName} (attempt ${row.attemptCount + 1})")
            return
        }

        val error = uploadResult.exceptionOrNull()
        val newAttemptCount = row.attemptCount + 1
        val now = System.currentTimeMillis()

        // Dead-letter: non-recoverable 4xx (not 401) or too many attempts.
        val isDead = when {
            newAttemptCount >= MAX_ATTEMPTS -> true
            error is GDriveClient.HttpException && error.code in 400..499 && error.code != 401 -> true
            else -> false
        }

        if (isDead) {
            logger.e(TAG, "Dead-lettering ${row.kind} ${row.fileName} after $newAttemptCount attempts: ${error?.message}")
            pendingUploadDao.deleteById(row.id)
            return
        }

        val nextAttemptAt = now + backoffForAttempt(row.attemptCount)
        pendingUploadDao.updateAttempt(
            id = row.id,
            attemptCount = newAttemptCount,
            lastAttemptAt = now,
            nextAttemptAt = nextAttemptAt,
            lastError = error?.message?.take(500)
        )
        logger.w(TAG, "Upload failed for ${row.fileName} (attempt $newAttemptCount): ${error?.message}")
    }

    /**
     * Runs a synchronous drain pass and returns the count of rows successfully uploaded.
     * Called from the "Повторить сейчас" manual button path.
     */
    suspend fun flushNow(): Result<Int> = runCatching {
        drainMutex.withLock {
            if (!gDriveAuth.isConfigured) return@withLock 0
            if (!networkAvailability.isOnline()) return@withLock 0
            val now = System.currentTimeMillis()
            val batch = pendingUploadDao.getDueBatch(nowMs = now, limit = BATCH_SIZE)
            var successCount = 0
            for (row in batch) {
                val beforeCount = pendingUploadDao.countSync()
                processRow(row)
                val afterCount = pendingUploadDao.countSync()
                if (afterCount < beforeCount) successCount++
            }
            successCount
        }
    }
}
