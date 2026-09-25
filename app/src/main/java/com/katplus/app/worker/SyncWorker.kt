package com.katplus.app.worker

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.katplus.app.data.local.AppDatabase
import com.katplus.app.data.local.entity.DownloadQueueEntity
import com.katplus.app.data.local.entity.DownloadStatus
import com.katplus.app.data.repository.MusicRepository
import com.katplus.app.data.remote.model.TrackObject
import java.security.MessageDigest
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first

@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val database: AppDatabase,
    private val repository: MusicRepository
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val syncDao = database.syncPlaylistDao()
        val queueDao = database.downloadQueueDao()
        val autoSyncPlaylists = syncDao.getAutoSyncEnabledPlaylists().first()

        autoSyncPlaylists.forEach { syncPlaylist ->
            try {
                val remoteTracks = repository.getPlaylistTracksById(syncPlaylist.playlistId)
                val checksum = calculateChecksum(remoteTracks)
                if (checksum != syncPlaylist.trackChecksum) {
                    val localTracks = repository.getLocalTracksForPlaylist(syncPlaylist.playlistId)
                    val newTracks = remoteTracks.filter { remote ->
                        remote.id != null && remote.streamUrl != null &&
                        localTracks.none { local -> local.id == remote.id }
                    }
                    val downloads = newTracks.map { track ->
                        DownloadQueueEntity(
                            trackId = track.id!!,
                            url = track.streamUrl!!,
                            status = DownloadStatus.QUEUED,
                            playlistId = syncPlaylist.playlistId
                        )
                    }
                    queueDao.insertAll(downloads)
                    syncDao.update(syncPlaylist.copy(
                        trackChecksum = checksum,
                        lastSyncTimestamp = System.currentTimeMillis()
                    ))
                }
            } catch (e: Exception) {
                Log.e("SyncWorker", "Error syncing playlist ${syncPlaylist.playlistId}", e)
                return if (e is java.io.IOException) Result.retry() else Result.failure()
            }
        }

        return Result.success()
    }

    private fun calculateChecksum(tracks: List<TrackObject>): String {
        val input = tracks.joinToString(separator = ",") { it.id ?: "" }
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(input.toByteArray(Charsets.UTF_8))
        return hashBytes.joinToString("") { "%02x".format(it) }
    }
}
