package com.katplus.app.data.log

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.locks.ReentrantReadWriteLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * On-device logger that writes user-visible app events to a rolling text file
 * inside the app's private files dir. The file is capped at [MAX_FILE_BYTES];
 * once it grows past that, the oldest half is dropped.
 *
 * Goals:
 *  - Survive app restart so the user can collect crash/error context for us.
 *  - Never block the UI: writes go through a [Channel] consumed on a single
 *    background coroutine.
 *  - Keep token strings out of the log — call sites are expected to redact
 *    sensitive fields before passing them in.
 */
@Singleton
class AppLogger @Inject constructor(
    @ApplicationContext context: Context
) {
    private val logFile: File = File(context.filesDir, LOG_FILENAME)
    /**
     * SimpleDateFormat is not thread-safe. We log from many threads (UI, IO,
     * coroutine workers), so a single shared instance can corrupt internal
     * state under contention. ThreadLocal is the cheapest correct fix.
     */
    private val timestampFmt = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = Channel<String>(capacity = Channel.UNLIMITED)
    private val _changeTick = MutableStateFlow(0L)
    /**
     * Reader/writer lock around the log file: snapshot/clear take the read
     * (or write) lock, drain takes the write lock. This way the UI thread
     * is never pinned while drain is busy doing append IO, and concurrent
     * snapshot+drain don't tear the file.
     */
    private val fileLock = ReentrantReadWriteLock()

    /** Increments whenever the log file is appended/cleared so UI can refresh. */
    val changeTick: StateFlow<Long> = _changeTick.asStateFlow()

    /**
     * Optional hook called after every error-level log entry. Set from App.kt
     * to avoid a circular dependency between AppLogger and OkHttp/AppSettings.
     * The lambda receives (tag, message, throwable?); never log the arguments
     * inside the lambda itself to prevent infinite recursion.
     */
    var onError: ((tag: String, message: String, t: Throwable?) -> Unit)? = null

    init {
        scope.launch { drain() }
        // Marker so we can spot fresh sessions in the log file later.
        i(TAG_INIT, "logger started; file=${logFile.absolutePath}")
    }

    fun d(tag: String, message: String) = enqueue("D", tag, message, null)
    fun i(tag: String, message: String) = enqueue("I", tag, message, null)
    fun w(tag: String, message: String, t: Throwable? = null) = enqueue("W", tag, message, t)
    fun e(tag: String, message: String, t: Throwable? = null) = enqueue("E", tag, message, t)

    /** Snapshot of the log file as a single string. Safe to call from the UI thread. */
    fun snapshot(): String = fileLock.read {
        if (!logFile.exists()) "" else logFile.readText()
    }

    fun clear() {
        fileLock.write {
            logFile.delete()
        }
        _changeTick.value = System.currentTimeMillis()
        i(TAG_INIT, "log cleared by user")
    }

    fun shareableFile(): File = logFile

    private fun enqueue(level: String, tag: String, message: String, t: Throwable?) {
        // K-13: redact HERE, not only at upload time. Until this existed the log
        // file itself carried tokens (`access_token=`, `sig=`, refresh tokens,
        // cookies) and the only filter was UploadWorker's two regexes, applied
        // after the file had already been written and handed to share intents.
        // Call sites may still redact; this is the backstop that makes a
        // forgotten call site harmless.
        val safeMessage = LogRedaction.redact(message)
        // Always mirror to logcat too — easier to diagnose during dev.
        when (level) {
            "D" -> Log.d(tag, safeMessage)
            "I" -> Log.i(tag, safeMessage)
            "W" -> Log.w(tag, safeMessage, t)
            "E" -> Log.e(tag, safeMessage, t)
        }
        val line = buildString {
            append(timestampFmt.get()!!.format(Date()))
            append(' ').append(level)
            append(' ').append(tag).append(": ")
            append(safeMessage)
            if (t != null) {
                append('\n')
                val sw = StringWriter()
                t.printStackTrace(PrintWriter(sw))
                // Exception messages embed URLs just as often as log calls do
                // ("unexpected url: …?access_token=…"), so the trace goes
                // through the same filter.
                append(LogRedaction.redact(sw.toString().trimEnd()))
            }
            append('\n')
        }
        // trySend is non-blocking; the channel is unlimited so it should never fail.
        pending.trySend(line)
        // Fire onError on both E and W. Most of the genuinely-interesting
        // events in this app (HTTP failures, token refresh failures, download
        // failures) are written at W level, not E. Firing only on E meant
        // auto-ship rarely triggered in practice. The 30s debounce in App.kt
        // collapses a flurry of consecutive failures into a single upload.
        if (level == "E" || level == "W") {
            try {
                onError?.invoke(tag, safeMessage, t)
            } catch (_: Throwable) { /* never let the hook crash the logger */ }
        }
    }

    private suspend fun drain() {
        for (line in pending) {
            try {
                fileLock.write {
                    logFile.parentFile?.mkdirs()
                    logFile.appendText(line)
                    if (logFile.length() > MAX_FILE_BYTES) {
                        truncateHead()
                    }
                }
                _changeTick.value = System.currentTimeMillis()
            } catch (e: Exception) {
                // Last-ditch: at least don't crash because logging crashed.
                Log.e("AppLogger", "drain failed", e)
            }
        }
    }

    /**
     * Drop the oldest half of the file. Called only when the cap is exceeded;
     * cheap because the cap is small (1 MiB) and this happens rarely.
     */
    private fun truncateHead() {
        val len = logFile.length()
        if (len <= MAX_FILE_BYTES / 2) return
        val keep = MAX_FILE_BYTES / 2
        RandomAccessFile(logFile, "rw").use { raf ->
            val start = len - keep
            raf.seek(start)
            // Skip to the next newline so we don't leave a half line at the top.
            var skip = 0
            while (skip < 256) {
                val b = raf.read()
                if (b == -1 || b == '\n'.code) break
                skip++
            }
            val tailStart = start + skip + 1
            val tail = ByteArray((len - tailStart).coerceAtLeast(0).toInt())
            raf.seek(tailStart)
            raf.readFully(tail)
            raf.setLength(0)
            raf.seek(0)
            raf.write("--- log truncated at ${timestampFmt.get()!!.format(Date())} ---\n".toByteArray())
            raf.write(tail)
        }
    }

    companion object {
        private const val LOG_FILENAME = "app_log.txt"
        private const val TAG_INIT = "AppLogger"

        /** ~1 MiB — large enough to capture multi-day usage, small enough to share. */
        private const val MAX_FILE_BYTES = 1_048_576L
    }
}
