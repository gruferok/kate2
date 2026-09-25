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
 *                EMO/<deviceId>/info.json  (written by RemoteConfigPoller)
 *
 * ship() and shipReport() enqueue a row into pending_upload and return
 * Result.success immediately. UploadWorker drains the queue asynchronously
 * with exponential backoff and auto-resumes on network-back.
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
                    // runCatching swallows OOM silently; on large logs the
                    // user would see an empty "лог" section with no clue why.
                    // Surface the failure inline so a report at least shows
                    // which class crashed reading the log.
                    append(runCatching { logFile.readText() }
                        .getOrElse { e -> "(не удалось прочитать лог: ${e.javaClass.simpleName}: ${e.message})" })
                }
            }
        }
        val redacted = UploadWorker.redact(rawContent)
        val content = UploadWorker.trimPayload(redacted)
        val fileName = "report_${isoFmt.get()!!.format(Date())}.txt"
        enqueueRow(UploadKind.REPORT, fileName, content)
    }

    /**
     * Runs a synchronous drain pass. Returns the count of rows successfully uploaded.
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
