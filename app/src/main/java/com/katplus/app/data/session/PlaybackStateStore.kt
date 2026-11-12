package com.katplus.app.data.session

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists "what was last playing" so the player UI can come back to the same
 * track + position + queue after a process death or full app restart.
 *
 * Designed to be cheap to write — saved on every track change and every
 * play/pause transition, so we use SharedPreferences.apply() (async) and store
 * track IDs rather than serialized [TrackObject]s.
 */
@Singleton
class PlaybackStateStore @Inject constructor(
    @ApplicationContext context: Context
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("playback_state", Context.MODE_PRIVATE)

    data class Snapshot(
        /** Blank when the snapshot carries only a queue (K-18: nothing loaded). */
        val trackId: String,
        val positionMs: Long,
        val queueTrackIds: List<String>,
        val queueIndex: Int,
        /** Stored as androidx.media3.common.Player.REPEAT_MODE_* (0/1/2). */
        val repeatMode: Int = 0,
        val shuffleEnabled: Boolean = false
    )

    fun save(snapshot: Snapshot) {
        prefs.edit()
            .putString(KEY_TRACK_ID, snapshot.trackId)
            .putLong(KEY_POSITION, snapshot.positionMs)
            .putString(KEY_QUEUE, snapshot.queueTrackIds.joinToString(QUEUE_SEPARATOR))
            .putInt(KEY_QUEUE_INDEX, snapshot.queueIndex)
            .putInt(KEY_REPEAT_MODE, snapshot.repeatMode)
            .putBoolean(KEY_SHUFFLE_ENABLED, snapshot.shuffleEnabled)
            .apply()
    }

    /** Updates only the position; cheap to call on a 1s tick during playback. */
    fun savePosition(positionMs: Long) {
        prefs.edit().putLong(KEY_POSITION, positionMs).apply()
    }

    fun load(): Snapshot? {
        val trackId = prefs.getString(KEY_TRACK_ID, null) ?: return null
        val queue = prefs.getString(KEY_QUEUE, "")
            ?.split(QUEUE_SEPARATOR)
            ?.filter { it.isNotBlank() }
            ?: emptyList()
        // K-18: a queue with no current track is still worth restoring; only a
        // snapshot with neither track nor queue is empty.
        if (trackId.isBlank() && queue.isEmpty()) return null
        return Snapshot(
            trackId = trackId,
            positionMs = prefs.getLong(KEY_POSITION, 0L),
            queueTrackIds = queue,
            queueIndex = prefs.getInt(KEY_QUEUE_INDEX, 0),
            repeatMode = prefs.getInt(KEY_REPEAT_MODE, 0),
            shuffleEnabled = prefs.getBoolean(KEY_SHUFFLE_ENABLED, false)
        )
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val KEY_TRACK_ID = "last_track_id"
        const val KEY_POSITION = "last_position_ms"
        const val KEY_QUEUE = "last_queue_track_ids"
        const val KEY_QUEUE_INDEX = "last_queue_index"
        const val KEY_REPEAT_MODE = "last_repeat_mode"
        const val KEY_SHUFFLE_ENABLED = "last_shuffle_enabled"
        // Track IDs are "ownerId_audioId" — neither half can contain '|'.
        const val QUEUE_SEPARATOR = "|"
    }
}
