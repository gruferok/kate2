package com.katplus.app.service

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import com.katplus.app.data.cache.NetworkAvailability
import com.katplus.app.data.eq.EqRepository
import com.katplus.app.data.eq.EqualizerEngine
import com.katplus.app.data.local.dao.TrackDao
import com.katplus.app.data.log.AppLogger
import com.katplus.app.data.repository.MusicRepository
import com.katplus.app.data.session.PlaybackStateStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Pure next/previous-index selection for the headless queue. Mirrors
 * [com.katplus.app.ui.music.MusicViewModel.advanceQueue] / previousTrack
 * exactly — if the two ever disagree, skipping from the shade behaves
 * differently depending on whether the app UI happens to be open. Extracted
 * as an object so the rules are unit-testable without Android/player mocks.
 */
object HeadlessQueueLogic {

    /**
     * @param manual true for an explicit Next tap, false for end-of-track.
     * @return the index to play next, or -1 to park (end of queue, repeat off).
     */
    fun nextIndex(
        size: Int,
        current: Int,
        repeatMode: Int,
        shuffle: Boolean,
        manual: Boolean,
        randomIndex: (IntRange) -> Int = { it.random() }
    ): Int {
        if (size <= 0) return -1
        // Auto-end with repeat=ONE replays the same slot; a manual Next
        // deliberately breaks out of the loop (same rule as the VM).
        if (!manual && repeatMode == Player.REPEAT_MODE_ONE) return current
        return when {
            shuffle && size > 1 -> {
                var n: Int
                do { n = randomIndex(0 until size) } while (n == current)
                n
            }
            current + 1 < size -> current + 1
            repeatMode == Player.REPEAT_MODE_ALL -> 0
            repeatMode == Player.REPEAT_MODE_ONE && size == 1 -> 0
            else -> -1
        }
    }

    /** @return the index to jump back to, or -1 for "just restart current". */
    fun previousIndex(size: Int, current: Int, repeatMode: Int): Int = when {
        current > 0 -> current - 1
        repeatMode == Player.REPEAT_MODE_ALL && size > 1 -> size - 1
        else -> -1
    }
}

/**
 * Keeps transport commands (BT AVRCP / notification shade) and end-of-track
 * queue advancement working after the task is swiped from recents.
 *
 * The real play queue lives in MusicViewModel; its [MediaCommandBus] collector
 * runs in viewModelScope and dies with the Activity. [MusicPlaybackService]
 * deliberately survives the swipe while a MediaItem is loaded (see
 * onTaskRemoved) — so without this class the notification stays up but
 * next/prev/repeat silently do nothing and playback stops at the end of the
 * current track.
 *
 * This singleton steps in ONLY while [MediaCommandBus.vmHandlesCommands] is
 * false. It reads the queue from the [PlaybackStateStore] snapshot (which the
 * VM persists on every queue mutation) and writes the snapshot back after
 * every skip — the VM's restoreLastPlaybackState reads the same snapshot on
 * its next creation, so control hands back and forth without desync.
 */
@Singleton
class HeadlessQueueController @Inject constructor(
    private val playbackStateStore: PlaybackStateStore,
    private val trackDao: TrackDao,
    private val repository: MusicRepository,
    private val networkAvailability: NetworkAvailability,
    private val eqRepository: EqRepository,
    private val equalizerEngine: EqualizerEngine,
    private val logger: AppLogger
) {
    // Main.immediate: all Player access must stay on the main thread; the
    // suspend points (Room, getStreamUrl) resume back onto Main.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The service's ExoPlayer. Set in Service.onCreate, cleared in onDestroy. */
    @Volatile
    private var player: Player? = null

    private var playJob: Job? = null

    init {
        scope.launch {
            MediaCommandBus.commands.collect { cmd ->
                if (MediaCommandBus.vmHandlesCommands) return@collect
                when (cmd) {
                    MediaCommandBus.Command.Next -> advance(manual = true)
                    MediaCommandBus.Command.Previous -> previous()
                    MediaCommandBus.Command.CycleRepeat -> cycleRepeat()
                }
            }
        }
    }

    fun attach(player: Player) {
        this.player = player
    }

    fun detach() {
        playJob?.cancel()
        player = null
    }

    /**
     * Called by the service's Player.Listener on STATE_ENDED. While the VM is
     * alive its own MediaController listener drives advanceQueue — we must
     * stand down or the track would skip twice.
     */
    fun onTrackEnded() {
        if (MediaCommandBus.vmHandlesCommands) return
        advance(manual = false)
    }

    private fun advance(manual: Boolean) {
        // Latest command wins — same "cancel the in-flight play" rule as the
        // VM's playJob, so a tap flurry from a head unit doesn't interleave
        // stale stream-URL fetches.
        playJob?.cancel()
        playJob = scope.launch {
            val p = player ?: return@launch
            val snap = playbackStateStore.load() ?: return@launch
            val size = snap.queueTrackIds.size
            if (size == 0) return@launch
            val current = snap.queueIndex.coerceIn(0, size - 1)
            val next = HeadlessQueueLogic.nextIndex(
                size, current, snap.repeatMode, snap.shuffleEnabled, manual
            )
            if (next < 0) {
                if (!manual) {
                    // End of queue, repeat off: park paused at 0 so the
                    // notification stays resumable (mirrors the VM's AUTO_END).
                    p.seekTo(0)
                    p.pause()
                }
                return@launch
            }
            playAt(p, snap, next)
        }
    }

    private fun previous() {
        playJob?.cancel()
        playJob = scope.launch {
            val p = player ?: return@launch
            // First press >3s into the track restarts it (VM parity).
            if (p.currentPosition > 3_000L) {
                p.seekTo(0)
                return@launch
            }
            val snap = playbackStateStore.load() ?: return@launch
            val size = snap.queueTrackIds.size
            if (size == 0) return@launch
            val current = snap.queueIndex.coerceIn(0, size - 1)
            val prev = HeadlessQueueLogic.previousIndex(size, current, snap.repeatMode)
            if (prev < 0) {
                p.seekTo(0)
                return@launch
            }
            playAt(p, snap, prev)
        }
    }

    private fun cycleRepeat() {
        scope.launch {
            val snap = playbackStateStore.load() ?: return@launch
            val next = when (snap.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            playbackStateStore.save(snap.copy(repeatMode = next))
            // Updates the notification's repeat icon; the VM re-reads the
            // snapshot's repeatMode on its next restore, so the cycle sticks.
            MediaCommandBus.publishRepeatState(next)
            logger.i(TAG, "cycleRepeat (headless): repeatMode=$next")
        }
    }

    private suspend fun playAt(p: Player, snap: PlaybackStateStore.Snapshot, index: Int) {
        val trackId = snap.queueTrackIds[index]
        val entity = trackDao.getTrackById(trackId)
        if (entity == null) {
            logger.w(TAG, "playAt: $trackId not in DB, parking")
            return
        }

        // Same on-disk validation as the VM's playTrack: only the row's
        // recorded path, must be a real non-trivial file — never probe.
        val onDiskFile = entity.localFilePath
            ?.takeIf { it.isNotBlank() && !it.startsWith("http") && !it.startsWith("cache://") }
            ?.let { java.io.File(it.removePrefix("file://")) }
            ?.takeIf { it.exists() && it.length() >= 16 * 1024L }

        val playbackUri = when {
            onDiskFile != null -> "file://${onDiskFile.absolutePath}"
            // Local imports have no VK id — without their file there is
            // nothing to stream; never let a local: id near the API.
            trackId.startsWith("local:") -> {
                logger.w(TAG, "playAt: local track $trackId has no on-disk file, parking")
                park(p)
                return
            }
            !networkAvailability.isOnline() -> {
                logger.w(TAG, "playAt: offline and $trackId not cached, parking")
                park(p)
                return
            }
            else -> try {
                // Always fetch fresh — VK signs stream URLs with ~30 min expiry.
                repository.getStreamUrl(trackId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(TAG, "playAt: getStreamUrl failed for $trackId, trying stored URL", e)
                entity.streamUrl.takeIf { it.isNotBlank() } ?: run {
                    park(p)
                    return
                }
            }
        }

        // Same artwork rules as the VM's artworkUriFor: custom file cover wins;
        // remote covers carry the id-tag so the session's CoilBitmapLoader can
        // hit the stable disk entry offline.
        val artworkUri = entity.customCoverPath?.takeIf { it.isNotBlank() }
            ?.let { android.net.Uri.fromFile(java.io.File(it)) }
            ?: entity.coverUrl.takeIf { it.isNotBlank() }?.let {
                com.katplus.app.data.cache.CoverCacheKey.tagArtworkUri(android.net.Uri.parse(it), trackId)
            }

        val metadata = MediaMetadata.Builder()
            .setTitle(entity.title)
            .setArtist(entity.artist)
            .also { b -> artworkUri?.let { b.setArtworkUri(it) } }
            .build()

        val isHls = playbackUri.contains(".m3u8", ignoreCase = true)
        val mediaItem = MediaItem.Builder()
            .setMediaId(trackId)
            .setUri(playbackUri)
            // Same cache-key rules as the VM: stable key for progressive so the
            // rotating signed URL still hits SimpleCache; HLS forbids a
            // master-level custom key and needs the mime hint.
            .also { b ->
                if (!isHls) b.setCustomCacheKey(trackId)
                if (isHls) b.setMimeType(MimeTypes.APPLICATION_M3U8)
            }
            .setMediaMetadata(metadata)
            .build()

        // The Room lookup and getStreamUrl above suspend; if the app was
        // reopened meanwhile the new VM already owns the player — loading our
        // item now would cut whatever it just started.
        if (vmTookOver("playAt")) return

        p.setMediaItem(mediaItem)
        p.prepare()
        p.play()

        // Persist so the next VM instance restores exactly where we are.
        // Re-load instead of reusing `snap`: a headless cycleRepeat may have
        // saved a new repeat mode while we were suspended, and copying the
        // stale snapshot would silently revert it. Saved before the EQ
        // suspension so the check above and this write stay one uninterrupted
        // step on the main thread.
        playbackStateStore.save(
            (playbackStateStore.load() ?: snap).copy(trackId = trackId, positionMs = 0L, queueIndex = index)
        )

        // Per-track override → active profile → flat, same as the VM path.
        runCatching { equalizerEngine.apply(eqRepository.resolveFor(trackId)) }

        logger.i(TAG, "playAt (headless): index=$index id=$trackId source=${if (onDiskFile != null) "disk" else "stream"}")
    }

    private fun park(p: Player) {
        // Every park call site runs after a suspension; never pause a player
        // the (re)opened VM is now driving.
        if (vmTookOver("park")) return
        p.seekTo(0)
        p.pause()
    }

    private fun vmTookOver(where: String): Boolean {
        if (!MediaCommandBus.vmHandlesCommands) return false
        logger.i(TAG, "$where: VM took over while headless work was in flight, standing down")
        return true
    }

    private companion object {
        const val TAG = "HeadlessQueue"
    }
}
