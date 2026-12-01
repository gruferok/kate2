# Resilient Log/Report Shipping Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make report and log shipping survive network drops, server hiccups, and process death by queuing uploads in Room and draining them with exponential backoff.

**Architecture:** A new `pending_upload` Room table acts as a durable queue. `RemoteLogShipper` enqueues rows instead of calling Drive directly. A singleton `UploadWorker` drains the queue on a background coroutine scope, retrying with exponential backoff and resuming automatically when the network returns.

**Tech Stack:** Room (version 10 with explicit migration), Kotlin coroutines + StateFlow, Hilt DI, Compose UI, existing `GDriveClient`/`GDriveAuth`/`NetworkAvailability`.

---

## File Map

**New files:**
- `app/src/main/java/com/katplus/app/data/local/entity/PendingUploadEntity.kt` — Room entity for `pending_upload` table
- `app/src/main/java/com/katplus/app/data/local/dao/PendingUploadDao.kt` — DAO for CRUD + batch queries
- `app/src/main/java/com/katplus/app/data/log/UploadWorker.kt` — Singleton queue-drain coroutine with backoff and network-resume

**Modified files:**
- `app/src/main/java/com/katplus/app/data/local/AppDatabase.kt` — add entity, bump to v10, add `MIGRATION_9_10`, expose `pendingUploadDao()`
- `app/src/main/java/com/katplus/app/di/AppModule.kt` — add `MIGRATION_9_10` to builder, provide `PendingUploadDao`
- `app/src/main/java/com/katplus/app/data/log/RemoteLogShipper.kt` — enqueue to DB instead of direct Drive call; add `flushNow()`
- `app/src/main/java/com/katplus/app/App.kt` — inject `UploadWorker`, call `kick()` at startup, replace debounce-then-ship with debounce-then-enqueue
- `app/src/main/java/com/katplus/app/ui/music/MusicViewModel.kt` — update `sendReport`, add `pendingUploadCount` StateFlow
- `app/src/main/java/com/katplus/app/ui/music/screens/LibraryScreen.kt` — add queue-status row + "Повторить сейчас" button in `SettingsDialog`

---

## Task 1: PendingUploadEntity

**Files:**
- Create: `app/src/main/java/com/katplus/app/data/local/entity/PendingUploadEntity.kt`

- [ ] **Step 1: Create the entity file**

```kotlin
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
```

- [ ] **Step 2: Commit**

```bash
git add app/src/main/java/com/katplus/app/data/local/entity/PendingUploadEntity.kt
git commit -m "feat: add PendingUploadEntity for durable upload queue"
```

---

## Task 2: PendingUploadDao

**Files:**
- Create: `app/src/main/java/com/katplus/app/data/local/dao/PendingUploadDao.kt`

- [ ] **Step 1: Create the DAO file**

```kotlin
package com.katplus.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.katplus.app.data.local.entity.PendingUploadEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PendingUploadDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: PendingUploadEntity): Long

    /** Returns all rows whose next attempt time is due, oldest first, in batches. */
    @Query(
        "SELECT * FROM pending_upload WHERE nextAttemptAt <= :nowMs " +
        "ORDER BY createdAt ASC LIMIT :limit"
    )
    suspend fun getDueBatch(nowMs: Long, limit: Int): List<PendingUploadEntity>

    @Query("DELETE FROM pending_upload WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query(
        "UPDATE pending_upload SET attemptCount = :attemptCount, " +
        "lastAttemptAt = :lastAttemptAt, nextAttemptAt = :nextAttemptAt, " +
        "lastError = :lastError WHERE id = :id"
    )
    suspend fun updateAttempt(
        id: Long,
        attemptCount: Int,
        lastAttemptAt: Long,
        nextAttemptAt: Long,
        lastError: String?
    )

    @Query("SELECT COUNT(*) FROM pending_upload")
    fun observeCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM pending_upload")
    suspend fun countSync(): Int
}
```

- [ ] **Step 2: Commit**

```bash
git add app/src/main/java/com/katplus/app/data/local/dao/PendingUploadDao.kt
git commit -m "feat: add PendingUploadDao for queue CRUD"
```

---

## Task 3: AppDatabase migration to v10

**Files:**
- Modify: `app/src/main/java/com/katplus/app/data/local/AppDatabase.kt`

- [ ] **Step 1: Add import, entity, DAO abstract method, and MIGRATION_9_10**

Replace the entire file with the updated version. Add `PendingUploadEntity` and `PendingUploadDao` imports, add the entity to the `@Database` annotation, bump version to 10, add `abstract fun pendingUploadDao(): PendingUploadDao`, and add `MIGRATION_9_10` in the companion object.

In `AppDatabase.kt`:

1. Add to imports:
```kotlin
import com.katplus.app.data.local.dao.PendingUploadDao
import com.katplus.app.data.local.entity.PendingUploadEntity
```

2. In the `@Database` entities list, add `PendingUploadEntity::class` and change `version = 9` to `version = 10`.

3. Add the abstract DAO method after `abstract fun eqProfileDao(): EqProfileDao`:
```kotlin
abstract fun pendingUploadDao(): PendingUploadDao
```

4. In the `companion object`, add after `MIGRATION_8_9`:
```kotlin
/** v9 → v10: durable upload queue for log/report shipping with retry. */
val MIGRATION_9_10: Migration = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `pending_upload` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`kind` TEXT NOT NULL, " +
                "`fileName` TEXT NOT NULL, " +
                "`content` TEXT NOT NULL, " +
                "`createdAt` INTEGER NOT NULL, " +
                "`attemptCount` INTEGER NOT NULL DEFAULT 0, " +
                "`lastAttemptAt` INTEGER NOT NULL DEFAULT 0, " +
                "`nextAttemptAt` INTEGER NOT NULL DEFAULT 0, " +
                "`lastError` TEXT" +
                ")"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_pending_upload_nextAttemptAt` " +
                "ON `pending_upload`(`nextAttemptAt`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_pending_upload_createdAt` " +
                "ON `pending_upload`(`createdAt`)"
        )
    }
}
```

- [ ] **Step 2: Commit**

```bash
git add app/src/main/java/com/katplus/app/data/local/AppDatabase.kt
git commit -m "feat: bump AppDatabase to v10, add pending_upload table migration"
```

---

## Task 4: Update AppModule to wire v10

**Files:**
- Modify: `app/src/main/java/com/katplus/app/di/AppModule.kt`

- [ ] **Step 1: Add MIGRATION_9_10 and PendingUploadDao provider**

In the `provideDatabase` function, add `AppDatabase.MIGRATION_9_10` to the `.addMigrations(...)` call:

```kotlin
.addMigrations(
    AppDatabase.MIGRATION_6_7,
    AppDatabase.MIGRATION_7_8,
    AppDatabase.MIGRATION_8_9,
    AppDatabase.MIGRATION_9_10   // ← add this line
)
```

Add a new `@Provides` function after the existing `provideEqProfileDao`:

```kotlin
@Provides
@Singleton
fun providePendingUploadDao(db: AppDatabase): com.katplus.app.data.local.dao.PendingUploadDao {
    return db.pendingUploadDao()
}
```

- [ ] **Step 2: Commit**

```bash
git add app/src/main/java/com/katplus/app/di/AppModule.kt
git commit -m "feat: wire MIGRATION_9_10 and PendingUploadDao into DI"
```

---

## Task 5: UploadWorker — singleton queue-drain coroutine

**Files:**
- Create: `app/src/main/java/com/katplus/app/data/log/UploadWorker.kt`

- [ ] **Step 1: Create UploadWorker.kt**

```kotlin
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
            // Trim to last MAX_PAYLOAD_BYTES bytes (keep tail — most recent log lines)
            val trimmed = String(bytes, bytes.size - MAX_PAYLOAD_BYTES, MAX_PAYLOAD_BYTES, Charsets.UTF_8)
            return TRUNCATE_MARKER + trimmed
        }
    }

    init {
        // Auto-resume: when network flips false→true, kick the drain.
        scope.launch {
            networkAvailability.online
                .distinctUntilChanged()
                .drop(1) // skip the initial emission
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
        // Defense-in-depth: re-redact at upload time in case stored content had
        // a token that slipped through an earlier redact pass.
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
                    ?: return@withAccessToken Result.failure(
                        IllegalStateException("Не удалось найти папку $subFolder")
                    )
                gDriveClient.uploadTextFile(token, row.fileName, safeContent, folderId).map { }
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

        // Dead-letter: 4xx (non-401 GDriveClient.HttpException) or too many attempts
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
     * Runs a synchronous drain pass and returns the number of rows successfully uploaded.
     * Used by "Send now" manual button.
     */
    suspend fun flushNow(): Result<Int> = runCatching {
        drainMutex.withLock {
            if (!gDriveAuth.isConfigured) return@withLock 0
            if (!networkAvailability.isOnline()) return@withLock 0
            val now = System.currentTimeMillis()
            val batch = pendingUploadDao.getDueBatch(nowMs = now, limit = BATCH_SIZE)
            var successCount = 0
            for (row in batch) {
                val before = pendingUploadDao.countSync()
                processRow(row)
                val after = pendingUploadDao.countSync()
                if (after < before) successCount++
            }
            successCount
        }
    }
}
```

- [ ] **Step 2: Commit**

```bash
git add app/src/main/java/com/katplus/app/data/log/UploadWorker.kt
git commit -m "feat: add UploadWorker with backoff, dead-letter, and network-resume"
```

---

## Task 6: Refactor RemoteLogShipper to enqueue instead of direct Drive call

**Files:**
- Modify: `app/src/main/java/com/katplus/app/data/log/RemoteLogShipper.kt`

- [ ] **Step 1: Rewrite RemoteLogShipper.kt**

Replace the entire file content:

```kotlin
package com.katplus.app.data.log

import com.katplus.app.data.gdrive.DeviceIdProvider
import com.katplus.app.data.gdrive.GDriveAuth
import com.katplus.app.data.local.dao.PendingUploadDao
import com.katplus.app.data.local.entity.PendingUploadEntity
import com.katplus.app.data.local.entity.UploadKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Ships log content and user reports to Google Drive via a durable queue.
 *
 * Folder layout: EMO/<deviceId>/logs/err_<ISO>.txt  (auto-ship on error)
 *                EMO/<deviceId>/reports/report_<ISO>.txt  (manual report)
 *
 * ship() and shipReport() enqueue a row into pending_upload; UploadWorker
 * drains the queue asynchronously with exponential backoff and network-resume.
 * Secrets are redacted BEFORE storing so the DB never holds raw tokens.
 */
@Singleton
class RemoteLogShipper @Inject constructor(
    private val gDriveAuth: GDriveAuth,
    private val deviceIdProvider: DeviceIdProvider,
    private val appLogger: AppLogger,
    private val pendingUploadDao: PendingUploadDao,
    private val uploadWorker: UploadWorker
) {
    private val isoFmt = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
    }

    /**
     * Enqueues the current on-device log file as a LOG entry.
     * Returns Result.success immediately; UploadWorker handles actual upload.
     */
    suspend fun ship(): Result<Unit> = withContext(Dispatchers.IO) {
        if (!gDriveAuth.isConfigured) return@withContext Result.failure(
            IllegalStateException("Bootstrap URL не настроен")
        )
        val logFile = appLogger.shareableFile()
        if (!logFile.exists() || logFile.length() == 0L) return@withContext Result.failure(
            IllegalStateException("Лог-файл пуст или не существует")
        )
        val rawText = try {
            logFile.readText()
        } catch (e: Exception) {
            appLogger.e(TAG, "Failed to read log file", e)
            return@withContext Result.failure(e)
        }
        val redacted = UploadWorker.redact(rawText)
        val content = UploadWorker.trimPayload(redacted)
        val fileName = "err_${isoFmt.get()!!.format(Date())}.txt"
        enqueueRow(UploadKind.LOG, fileName, content)
    }

    /**
     * Enqueues a manual text report as a REPORT entry.
     * If [attachLog] is true, appends the redacted log below a separator.
     * Returns Result.success immediately; UploadWorker handles actual upload.
     */
    suspend fun shipReport(text: String, attachLog: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        if (!gDriveAuth.isConfigured) return@withContext Result.failure(
            IllegalStateException("Bootstrap URL не настроен")
        )
        val rawContent = buildString {
            append(text)
            if (attachLog) {
                val logFile = appLogger.shareableFile()
                if (logFile.exists() && logFile.length() > 0) {
                    append("\n\n--- лог ---\n")
                    append(runCatching { logFile.readText() }.getOrDefault(""))
                }
            }
        }
        val redacted = UploadWorker.redact(rawContent)
        val content = UploadWorker.trimPayload(redacted)
        val fileName = "report_${isoFmt.get()!!.format(Date())}.txt"
        enqueueRow(UploadKind.REPORT, fileName, content)
    }

    /**
     * Runs a synchronous drain pass. Returns the count of rows uploaded.
     * Called from the "Повторить сейчас" / "Send now" button.
     */
    suspend fun flushNow(): Result<Int> = uploadWorker.flushNow()

    private suspend fun enqueueRow(kind: UploadKind, fileName: String, content: String): Result<Unit> {
        return runCatching {
            pendingUploadDao.insert(
                PendingUploadEntity(
                    kind = kind,
                    fileName = fileName,
                    content = content
                )
            )
            uploadWorker.kick()
        }.map { }
    }

    companion object {
        private const val TAG = "RemoteLogShipper"
    }
}
```

- [ ] **Step 2: Commit**

```bash
git add app/src/main/java/com/katplus/app/data/log/RemoteLogShipper.kt
git commit -m "refactor: RemoteLogShipper enqueues to DB instead of direct Drive call"
```

---

## Task 7: Update App.kt — inject UploadWorker, kick at startup, route debounce through queue

**Files:**
- Modify: `app/src/main/java/com/katplus/app/App.kt`

- [ ] **Step 1: Add UploadWorker injection field**

After the existing `@Inject lateinit var remoteLogShipper: RemoteLogShipper` line, add:

```kotlin
@Inject
lateinit var uploadWorker: UploadWorker
```

- [ ] **Step 2: Replace the debounce-then-ship block in onCreate**

Find the existing `logger.onError` block (lines ~90–99):

```kotlin
logger.onError = { tag, _, _ ->
    if (tag !in autoShipExcludedTags) {
        debounceJob?.cancel()
        debounceJob = appScope.launch {
            delay(30_000L)
            if (appSettings.gdriveAutoShipEnabled.value) {
                remoteLogShipper.ship()
            }
        }
    }
}
```

Replace it with:

```kotlin
logger.onError = { tag, _, _ ->
    if (tag !in autoShipExcludedTags) {
        debounceJob?.cancel()
        debounceJob = appScope.launch {
            delay(30_000L)
            if (appSettings.gdriveAutoShipEnabled.value) {
                // Enqueue then kick — ship() now returns immediately.
                remoteLogShipper.ship()
            }
        }
    }
}
```

- [ ] **Step 3: Kick UploadWorker at cold-start to drain any rows left from a previous session**

After the existing `remoteConfigPoller.start()` / lifecycle observer block and before `cacheRecovery.runOnce()`, add:

```kotlin
// Drain any pending upload rows that survived a previous process death.
uploadWorker.kick()
```

- [ ] **Step 4: Add UploadWorker to the autoShipExcludedTags set**

Find:
```kotlin
private val autoShipExcludedTags = setOf(
    "RemoteLogShipper", "GDriveAuth", "GDriveClient", "RemoteConfigPoller"
)
```

Replace with:
```kotlin
private val autoShipExcludedTags = setOf(
    "RemoteLogShipper", "GDriveAuth", "GDriveClient", "RemoteConfigPoller", "UploadWorker"
)
```

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/katplus/app/App.kt
git commit -m "feat: inject UploadWorker in App, kick at startup, route auto-ship through queue"
```

---

## Task 8: Update MusicViewModel — sendReport and pendingUploadCount

**Files:**
- Modify: `app/src/main/java/com/katplus/app/ui/music/MusicViewModel.kt` (lines ~140–180 only)

**IMPORTANT:** Per project constraints, only touch the `sendReport`-related methods and add `pendingUploadCount`. Do not touch any other part of MusicViewModel.

- [ ] **Step 1: Add UploadWorker to the constructor**

In the `@HiltViewModel class MusicViewModel @Inject constructor(...)` parameter list, add after `val remoteLogShipper: RemoteLogShipper`:

```kotlin
private val uploadWorker: com.katplus.app.data.log.UploadWorker,
```

- [ ] **Step 2: Add `pendingUploadDao` to the constructor**

Add after `uploadWorker`:

```kotlin
private val pendingUploadDao: com.katplus.app.data.local.dao.PendingUploadDao,
```

- [ ] **Step 3: Replace the sendReport function**

Find the existing `sendReport` function (around line 148–155):

```kotlin
fun sendReport(text: String, attachLog: Boolean) {
    viewModelScope.launch {
        _reportSending.value = true
        val result = remoteLogShipper.shipReport(text, attachLog)
        _reportResult.value = if (result.isSuccess) "Отчёт отправлен" else "Ошибка: ${result.exceptionOrNull()?.message}"
        _reportSending.value = false
    }
}
```

Replace with:

```kotlin
fun sendReport(text: String, attachLog: Boolean) {
    viewModelScope.launch {
        _reportSending.value = true
        val enqueueResult = remoteLogShipper.shipReport(text, attachLog)
        if (enqueueResult.isFailure) {
            _reportResult.value = "Ошибка: ${enqueueResult.exceptionOrNull()?.message}"
            _reportSending.value = false
            return@launch
        }
        // Optimistic: show queued immediately, then upgrade to "sent" if flush succeeds.
        _reportResult.value = "В очереди — отправится автоматически"
        _reportSending.value = false
        val flushResult = remoteLogShipper.flushNow()
        if (flushResult.isSuccess && (flushResult.getOrNull() ?: 0) > 0) {
            _reportResult.value = "Отправлено"
        }
    }
}
```

- [ ] **Step 4: Add pendingUploadCount StateFlow**

After the `clearReportResult()` function, add:

```kotlin
val pendingUploadCount: StateFlow<Int> =
    pendingUploadDao.observeCount()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = 0
        )

fun retryPendingUploads() {
    viewModelScope.launch {
        uploadWorker.kick()
    }
}
```

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/katplus/app/ui/music/MusicViewModel.kt
git commit -m "feat: add pendingUploadCount flow and queue-aware sendReport to MusicViewModel"
```

---

## Task 9: Update SettingsDialog in LibraryScreen.kt

**Files:**
- Modify: `app/src/main/java/com/katplus/app/ui/music/screens/LibraryScreen.kt`

- [ ] **Step 1: Collect pendingUploadCount in SettingsDialog**

In the `SettingsDialog` composable, after the existing `val shipResult by viewModel.shipResult.collectAsStateWithLifecycle()` line, add:

```kotlin
val pendingUploadCount by viewModel.pendingUploadCount.collectAsStateWithLifecycle()
```

- [ ] **Step 2: Update the reportResult color condition**

Find the existing reportResult text block:

```kotlin
if (reportResult != null) {
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        text = reportResult!!,
        color = if (reportResult!!.startsWith("Отчёт")) Blush else Pink,
        style = MaterialTheme.typography.bodySmall
    )
}
```

Replace with:

```kotlin
if (reportResult != null) {
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        text = reportResult!!,
        color = when {
            reportResult!!.startsWith("Отправлено") -> Blush
            reportResult!!.startsWith("В очереди") -> Gray
            else -> Pink
        },
        style = MaterialTheme.typography.bodySmall
    )
}
```

- [ ] **Step 3: Add queue-status row below the reportResult block**

Immediately after the reportResult block (and before `Spacer(modifier = Modifier.height(10.dp))` that precedes the auto-ship toggle), add:

```kotlin
if (pendingUploadCount > 0) {
    Spacer(modifier = Modifier.height(6.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(Void)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "$pendingUploadCount отч${
                when {
                    pendingUploadCount % 10 == 1 && pendingUploadCount % 100 != 11 -> "ёт ожидает"
                    pendingUploadCount % 10 in 2..4 && pendingUploadCount % 100 !in 12..14 -> "ёта ожидают"
                    else -> "ётов ожидают"
                }
            } отправки",
            color = Gray,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f)
        )
        TextButton(
            onClick = { viewModel.retryPendingUploads() },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
        ) {
            Text("Повторить сейчас", color = Blush, style = MaterialTheme.typography.bodySmall)
        }
    }
}
```

- [ ] **Step 4: Commit**

```bash
git add app/src/main/java/com/katplus/app/ui/music/screens/LibraryScreen.kt
git commit -m "feat: add pending-upload queue status row with retry button to SettingsDialog"
```

---

## Self-Review Checklist

### Spec coverage
- [x] §1 pending_upload table: Tasks 1–3 (entity, DAO, migration v10)
- [x] §2 RemoteLogShipper enqueues + flushNow: Task 6
- [x] §3 UploadWorker with kick/drainOnce/backoff/dead-letter/network-resume: Task 5
- [x] §4 UI feedback (queued/sent/error), pendingUploadCount, retry button: Tasks 8–9
- [x] §5 Robustness (redact at upload time, payload trim, SupervisorJob, batch 20): Task 5
- [x] §6 App.kt debounce routes through queue, kick at startup: Task 7

### Edge cases covered
- App killed mid-upload: row stays in DB, worker kicks on next cold start (Task 7 §3)
- Network drops mid-upload: IOException → updateAttempt with backoff (Task 5 processRow)
- GDrive 401: GDriveAuth handles internally via invalid_grant retry; if auth fails → backoff
- GDrive 5xx: falls into the backoff path (not a 4xx dead-letter condition)
- GDrive 4xx non-401: HttpException.code in 400..499 && != 401 → dead-letter immediately (Task 5)
- Multiple concurrent kicks: drainMutex guards drainOnce (Task 5)
- Process restart: uploadWorker.kick() in App.onCreate (Task 7)
- DB row too large: trimPayload caps at 1MB (Task 5)

### Type consistency
- `PendingUploadEntity.id: Long` used as `Long` consistently across DAO and UploadWorker
- `UploadKind` enum referenced consistently in entity, DAO, RemoteLogShipper, UploadWorker
- `flushNow()` returns `Result<Int>` in both UploadWorker and RemoteLogShipper (delegates)
- `pendingUploadDao.observeCount()` returns `Flow<Int>`, collected as `StateFlow<Int>` in VM

### Placeholder scan
- No TBD/TODO/fill-in patterns found.
- All code blocks are complete and self-contained.

---

## Backoff schedule (for reference in report)

| Attempt # | Delay   |
|-----------|---------|
| 1         | 1 min   |
| 2         | 2 min   |
| 3         | 5 min   |
| 4         | 10 min  |
| 5         | 30 min  |
| 6         | 1 hour  |
| 7         | 6 hours |
| 8+        | 24 hours (cap) |

Dead-letter at attempt 8 (MAX_ATTEMPTS) or immediately on 4xx non-401.
