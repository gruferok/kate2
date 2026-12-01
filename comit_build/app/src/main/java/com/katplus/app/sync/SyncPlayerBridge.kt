package com.katplus.app.sync

import com.katplus.app.data.remote.model.TrackObject

/** Local playback as seen by the sync layer, sampled on the main thread. */
data class LocalPlayback(
    val track: TrackObject?,
    val playing: Boolean,
    val loading: Boolean,
    val positionMs: Long,
    /** [SyncClock.now] at the moment [positionMs] was read. */
    val sampledAtMs: Long,
    val queue: List<TrackObject>,
    val queueIndex: Int,
    val repeat: Int,
    val shuffle: Boolean,
    /**
     * Player.playWhenReady — the play/pause intent. Unlike [playing] it stays
     * true while buffering or at STATE_ENDED, so follow mode can tell a real
     * pause (headphones unplugged, focus loss, notification) from a stall.
     */
    val playWhenReady: Boolean = playing
)

/**
 * Implemented by MusicViewModel (the queue owner). All methods are called on
 * the main thread. The operations must NOT be re-forwarded to a follow leader
 * — they are what the leader/remote asked for.
 */
interface SyncPlayerBridge {
    fun snapshot(): LocalPlayback
    fun play()
    fun pause()
    fun togglePlayPause()
    fun next()
    fun previous()
    fun seekTo(positionMs: Long)
    fun playQueue(tracks: List<TrackObject>, index: Int, startPositionMs: Long, playWhenReady: Boolean = true)
}

/**
 * Epoch-anchored clock that never jumps: wall time is read once, then advanced
 * by elapsedRealtime (which keeps counting in deep sleep). Frame timestamps
 * and state atMs use it so an NTP correction mid-session can't fake drift.
 */
object SyncClock {
    private val anchor: Long = System.currentTimeMillis() - elapsed()

    private fun elapsed(): Long = try {
        android.os.SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        System.nanoTime() / 1_000_000L
    }

    fun now(): Long = anchor + elapsed()
}
