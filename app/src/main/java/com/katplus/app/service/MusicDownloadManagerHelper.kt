package com.katplus.app.service

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import com.katplus.app.data.cache.MusicCacheManager
import java.util.concurrent.Executors

object MusicDownloadManagerHelper {
    @Volatile
    private var downloadManager: DownloadManager? = null

    fun getDownloadManager(context: Context): DownloadManager {
        return downloadManager ?: synchronized(this) {
            downloadManager ?: run {
                val cache = MusicCacheManager.getCache(context)
                val databaseProvider = MusicCacheManager.getDatabaseProvider(context)

                DownloadManager(
                    context,
                    databaseProvider,
                    cache,
                    DefaultHttpDataSource.Factory(),
                    Executors.newSingleThreadExecutor()
                ).also { downloadManager = it }
            }
        }
    }

    fun addDownload(context: Context, trackId: String, url: String) {
        val manager = getDownloadManager(context)
        val request = DownloadRequest.Builder(trackId, Uri.parse(url)).build()
        manager.addDownload(request)
    }

    fun removeDownload(context: Context, trackId: String) {
        val manager = getDownloadManager(context)
        manager.removeDownload(trackId)
    }
}
