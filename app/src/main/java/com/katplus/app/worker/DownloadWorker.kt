package com.katplus.app.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.katplus.app.data.local.AppDatabase
import com.katplus.app.data.local.entity.DownloadStatus
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

@HiltWorker
class DownloadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val database: AppDatabase,
    private val okHttpClient: OkHttpClient
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val dao = database.downloadQueueDao()
        val queue = dao.getAllDownloads().first()

        queue.forEach { download ->
            if (download.status == DownloadStatus.QUEUED) {
                try {
                    dao.updateStatus(download.trackId, DownloadStatus.DOWNLOADING)

                    val request = Request.Builder()
                        .url(download.url)
                        .build()

                    okHttpClient.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) throw IOException("Unexpected code $response")
                        val body = response.body ?: throw IOException("Response body is null")
                        val dir = applicationContext.getExternalFilesDir(null) ?: applicationContext.filesDir
                        val file = File(dir, "${download.trackId}.mp3")

                        body.byteStream().use { inputStream ->
                            file.outputStream().use { outputStream ->
                                inputStream.copyTo(outputStream)
                            }
                        }

                        dao.updateStatus(download.trackId, DownloadStatus.COMPLETED)
                    }
                } catch (e: Exception) {
                    dao.updateStatus(download.trackId, DownloadStatus.FAILED)
                }
            }
        }
        Result.success()
    }
}
