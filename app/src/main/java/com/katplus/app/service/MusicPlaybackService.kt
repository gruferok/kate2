package com.katplus.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.ForwardingPlayer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.katplus.app.data.cache.MusicCacheManager
import com.katplus.app.data.cache.NetworkAvailability
import com.katplus.app.data.eq.EqualizerEngine
import com.vkontakte.music.R
import dagger.hilt.android.AndroidEntryPoint
import androidx.media3.common.MediaItem
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@UnstableApi
@AndroidEntryPoint
class MusicPlaybackService : MediaSessionService() {

    @Inject
    lateinit var equalizerEngine: EqualizerEngine

    @Inject
    lateinit var networkAvailability: NetworkAvailability

    @Inject
    lateinit var headlessQueue: HeadlessQueueController

    private var mediaSession: MediaSession? = null
    private var player: ExoPlayer? = null
    @Volatile private var retryCount = 0
    @Volatile private var lastRetryAtMs = 0L
    private val maxRetries = 3
    private val retryThrottleMs = 1500L
    /** Retry deferred because an error landed inside the throttle window (main thread only). */
    private var pendingRetry: Job? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val playbackListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG, "Player error: ${error.message} code=${error.errorCode}")
            handlePlaybackError(error)
        }

        // Reset retry counter only on a TRACK CHANGE — not on every
        // isPlaying=true. The latter fires during the buffer-then-fail cycle
        // of an offline seek, which would reset retryCount mid-loop and
        // produce unbounded retries (audit finding #1). New track = fresh
        // budget; same track = keep the counter.
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            retryCount = 0
            // A deferred retry belongs to the previous item; firing it on the
            // new one would double-prepare alongside the new item's own handling.
            pendingRetry?.cancel()
            pendingRetry = null
            applyWakeModeFor(mediaItem)
            Log.d(TAG, "track changed → retryCount reset")
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                Log.d(TAG, "Playback started successfully")
            }
        }

        // After the task is swiped the VM (and its advanceQueue listener) is
        // gone, but this service lives on. The headless controller advances
        // the queue from the persisted snapshot; it self-guards against the
        // VM being alive so end-of-track never skips twice.
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                headlessQueue.onTrackEnded()
            }
            // Fallback for a re-prepare of the same item (no transition fires):
            // make sure the lock matches the source actually being buffered.
            if (playbackState == Player.STATE_BUFFERING) {
                applyWakeModeFor(player?.currentMediaItem)
            }
        }

        // ExoPlayer regenerates the audio session on output device changes
        // (BT connect/disconnect, sample-rate switch). Re-attach the engine
        // so the EQ keeps shaping the new track.
        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            Log.d(TAG, "audioSessionId changed -> $audioSessionId, re-attaching EQ")
            equalizerEngine.attach(audioSessionId)
        }
    }

    /**
     * WAKE_MODE_NETWORK also holds a high-perf Wi-Fi lock, which is pure battery
     * drain for downloaded / imported files that never touch the network.
     * Local sources only need the CPU wake lock (WAKE_MODE_LOCAL). Streams keep
     * NETWORK — see the builder comment in onCreate for why that matters.
     */
    private fun applyWakeModeFor(mediaItem: MediaItem?) {
        val p = player ?: return
        val uri = mediaItem?.localConfiguration?.uri
        val scheme = uri?.scheme?.lowercase()
        val isLocal = uri != null &&
            (scheme == "file" || scheme == "content" || scheme == null && uri.path?.startsWith("/") == true)
        p.setWakeMode(if (isLocal) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()

        // ExoPlayer with Media3 transparent disk cache (separate from
        // user-initiated DownloadManager files; this one captures everything
        // the user listens to so a re-listen is offline-safe even without
        // explicit "cache this" tap).
        val cacheDataSourceFactory = MusicCacheManager.createCacheDataSourceFactory(this)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        // Pre-allocate an audio session id and pin ExoPlayer to it. ExoPlayer
        // would otherwise lazy-allocate on first prepare(), so reading
        // exoPlayer.audioSessionId at construction time returns
        // AUDIO_SESSION_ID_UNSET (0) — and our EQ would silently bail out.
        val audioManager = getSystemService(AudioManager::class.java)
        val sessionId = audioManager?.generateAudioSessionId() ?: AudioManager.AUDIO_SESSION_ID_GENERATE

        val exoPlayer = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(cacheDataSourceFactory))
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            // Pause on headphone unplug / BT disconnect — the user expects
            // music to NOT keep blasting through the phone speaker.
            .setHandleAudioBecomingNoisy(true)
            // WAKE_MODE_NETWORK: keep CPU AND Wi-Fi alive while playing. Without
            // this, the device sleeps mid-stream, the buffer underruns, playback
            // pauses, and the foreground service eventually gets killed by the
            // system — which is exactly the "app self-closes after hours" bug.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        exoPlayer.setAudioSessionId(sessionId)
        exoPlayer.addListener(playbackListener)
        player = exoPlayer
        // An item set before the listener was attached never produces a
        // transition callback; align the wake mode with it now.
        applyWakeModeFor(exoPlayer.currentMediaItem)
        // Hand the raw player to the headless queue controller so BT/shade
        // commands keep working after the task (and the VM) is gone.
        headlessQueue.attach(exoPlayer)

        // Wrap the player so MediaSession (notification + Bluetooth AVRCP)
        // always reports next/prev as available — and reports the next/previous
        // items as PRESENT. ExoPlayer's own command set marks them unavailable
        // when there's only one MediaItem (our case — queue lives in the VM,
        // not in the player), so the shade hides the next button. Forwarding
        // the command bit alone isn't enough: DefaultMediaNotificationProvider
        // in Media3 1.2.1 also short-circuits when hasNext/hasPreviousMediaItem
        // returns false, so we override those too. The MediaSession.Callback
        // below intercepts taps and routes to our real queue.
        val sessionPlayer = object : ForwardingPlayer(exoPlayer) {
            override fun getAvailableCommands(): Player.Commands {
                return Player.Commands.Builder()
                    .addAll(super.getAvailableCommands())
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()
            }
            override fun isCommandAvailable(command: Int): Boolean {
                return when (command) {
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
                    else -> super.isCommandAvailable(command)
                }
            }
            override fun hasNextMediaItem(): Boolean = true
            override fun hasPreviousMediaItem(): Boolean = true
        }

        // Attach the EQ engine to the freshly-allocated session. The listener
        // above will re-attach if ExoPlayer ever swaps the session out.
        equalizerEngine.attach(sessionId)

        // Tapping the notification body (anywhere outside the play/pause/next
        // buttons) opens MainActivity. CLEAR_TOP/SINGLE_TOP keeps a single
        // instance instead of stacking activities on every tap.
        val openAppIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val sessionActivity = openAppIntent?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        // Intercept Bluetooth AVRCP / Android Auto skip-track commands so they
        // route through our queue logic instead of ExoPlayer's native
        // seekToNext/Previous (which are no-ops — the player only holds the
        // current item; the real queue lives in MusicViewModel).
        val sessionCallback = object : MediaSession.Callback {
            // Tell the controller (notification provider in particular) which
            // custom session commands we accept, so it doesn't strip our
            // repeat button from the layout.
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                val sessionCommands = MediaSession.ConnectionResult
                    .DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                    .add(SessionCommand(ACTION_CYCLE_REPEAT, Bundle.EMPTY))
                    .build()
                return MediaSession.ConnectionResult.accept(
                    sessionCommands,
                    MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
                )
            }

            override fun onPlayerCommandRequest(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                playerCommand: Int
            ): Int {
                return when (playerCommand) {
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> {
                        MediaCommandBus.emit(MediaCommandBus.Command.Next)
                        // Reject so ExoPlayer doesn't no-op the command — the
                        // VM will handle the real next-track logic.
                        SessionResult.RESULT_INFO_SKIPPED
                    }
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> {
                        MediaCommandBus.emit(MediaCommandBus.Command.Previous)
                        SessionResult.RESULT_INFO_SKIPPED
                    }
                    else -> super.onPlayerCommandRequest(session, controller, playerCommand)
                }
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                if (customCommand.customAction == ACTION_CYCLE_REPEAT) {
                    MediaCommandBus.emit(MediaCommandBus.Command.CycleRepeat)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                return super.onCustomCommand(session, controller, customCommand, args)
            }
        }

        mediaSession = MediaSession.Builder(this, sessionPlayer)
            .setCallback(sessionCallback)
            // Coil-backed artwork: hits the same stable-keyed disk cache as the
            // in-app covers, so the shade shows artwork offline too. Wrapped in
            // CacheBitmapLoader so repeated notification rebuilds for the same
            // uri reuse the last bitmap instead of re-decoding.
            .setBitmapLoader(androidx.media3.session.CacheBitmapLoader(CoilBitmapLoader(this)))
            .apply { if (sessionActivity != null) setSessionActivity(sessionActivity) }
            .build()
            .also { session ->
                // Watch the VM-published repeat state and re-publish the layout
                // whenever it changes so the icon in the shade reflects current
                // mode. No explicit seed call here — StateFlow.collect always
                // emits its current value to the subscriber immediately, so the
                // first emission below seeds the layout. (Audit fix #7: dropping
                // the extra seed avoids the double-setCustomLayout race on start.)
                serviceScope.launch {
                    MediaCommandBus.repeatState.collect { mode ->
                        session.setCustomLayout(buildRepeatLayout(mode))
                    }
                }
            }

        // Foreground notification: required on Android 12+ for the service to
        // survive when the app is backgrounded. DefaultMediaNotificationProvider
        // handles channel creation, action buttons, and posting/updating.
        //
        // We wrap it in OngoingMediaNotificationProvider which forces
        // setOngoing(true) on every posted notification. On Android 13+ media
        // notifications are swipe-dismissable by default; some OEMs (Xiaomi,
        // Huawei) treat a user-swipe as a hard kill on the owning service,
        // which manifests as the app silently disappearing from the lock
        // screen. Marking the notification ongoing blocks the swipe gesture
        // while we still have a media item loaded. (Audit fix #6.)
        val baseProvider = DefaultMediaNotificationProvider.Builder(this)
            .setChannelId(NOTIFICATION_CHANNEL_ID)
            .setChannelName(R.string.playback_channel_name)
            .setNotificationId(NOTIFICATION_ID)
            .build()
        setMediaNotificationProvider(OngoingMediaNotificationProvider(baseProvider))

        Log.d(TAG, "Service created — ExoPlayer + Media3 cache + notification provider ready")
    }

    /**
     * Audit fix #5: force the service to stay in the foreground whenever a
     * media item is loaded, even when paused. Media3's default behaviour is to
     * "demote" out of the foreground on pause, which on Android 14+ starts a
     * ~30s timer to kill the foreground-service token and (frequently) the
     * whole process. Users pausing music for hours come back to a dead app.
     * By OR-ing in `hasMedia`, we keep the service pinned for as long as a
     * track is loaded; `onTaskRemoved` is still responsible for the clean-slate
     * shutdown.
     */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        val hasMedia = (player?.mediaItemCount ?: 0) > 0
        super.onUpdateNotification(session, startInForegroundRequired || hasMedia)
    }

    /**
     * Wraps [DefaultMediaNotificationProvider] so every posted notification is
     * marked `ongoing = true`. See [onCreate] for the rationale (audit fix #6).
     *
     * We deliberately avoid `Notification.Builder.recoverBuilder` here:
     * on MIUI/EMUI it has been observed to drop `MediaStyle.setShowActionsInCompactView`
     * during the rebuild, which hides the notification action buttons entirely.
     * Instead we mutate the `flags` field directly — FLAG_ONGOING_EVENT has
     * the same effect as `setOngoing(true)` but preserves the style metadata
     * the framework attached to the original Notification. (Round-2 audit fix #8.)
     */
    private inner class OngoingMediaNotificationProvider(
        private val delegate: MediaNotification.Provider
    ) : MediaNotification.Provider {

        override fun createNotification(
            mediaSession: MediaSession,
            customLayout: ImmutableList<CommandButton>,
            actionFactory: MediaNotification.ActionFactory,
            onNotificationChangedCallback: MediaNotification.Provider.Callback
        ): MediaNotification {
            val original = delegate.createNotification(
                mediaSession, customLayout, actionFactory, onNotificationChangedCallback
            )
            // Direct flag mutation — recoverBuilder loses MediaStyle.setShowActionsInCompactView
            // on MIUI/EMUI (would hide notification action buttons entirely).
            original.notification.flags =
                original.notification.flags or android.app.Notification.FLAG_ONGOING_EVENT
            return original
        }

        override fun handleCustomCommand(
            session: MediaSession,
            action: String,
            extras: Bundle
        ): Boolean = delegate.handleCustomCommand(session, action, extras)
    }

    private fun buildRepeatLayout(repeatMode: Int): ImmutableList<CommandButton> {
        val iconRes = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> R.drawable.ic_notif_repeat_one
            Player.REPEAT_MODE_ALL -> R.drawable.ic_notif_repeat_all
            else -> R.drawable.ic_notif_repeat_off
        }
        val label = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> "Repeat one"
            Player.REPEAT_MODE_ALL -> "Repeat all"
            else -> "Repeat off"
        }
        // Media3 1.2.1 CommandButton.Builder defaults isEnabled=false; without
        // .setEnabled(true) DefaultMediaNotificationProvider silently strips
        // the button from the shade. (Audit fix #1.)
        //
        // We intentionally do NOT pin the repeat button into the compact view
        // (COMMAND_KEY_COMPACT_VIEW_INDEX). The compact strip has only 3 slots
        // and is already occupied by prev / play-pause / next; pinning repeat
        // at index 0 would evict the prev button on the lockscreen. Repeat is
        // less frequently toggled than prev, so we let it live in the expanded
        // view where there's room. (Round-2 audit fix #7.)
        val button = CommandButton.Builder()
            .setDisplayName(label)
            .setIconResId(iconRes)
            .setSessionCommand(SessionCommand(ACTION_CYCLE_REPEAT, Bundle.EMPTY))
            .setEnabled(true)
            .build()
        return ImmutableList.of(button)
    }

    /**
     * Retry only on errors that have a chance of resolving on retry — typically
     * transient I/O. Codec / source / unsupported errors loop forever otherwise.
     */
    private fun handlePlaybackError(error: PlaybackException) {
        val p = player ?: return

        // Network-connect failures (codes 2001/2002) are NOT retried. Retrying
        // calls prepare() which re-issues the exact same HTTP request and
        // fails the exact same way — burning ~3 sec per attempt spamming
        // Player.Listener callbacks. NetworkAvailability often reports
        // online=true even when the actual route is broken (VALIDATED flag
        // is sticky), so we can't rely on that flag to gate retries.
        // Genuinely transient network blips: user can re-tap the track.
        val networkConnectFailure = error.errorCode in setOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        )
        if (networkConnectFailure) {
            Log.w(TAG, "Network connect failure (code=${error.errorCode}) → pausing (no retry)")
            // Audit fix #8: pause() instead of stop(). stop() puts the player
            // into STATE_IDLE which causes MediaSessionService to demote the
            // foreground service (and the system kills us ~30s later on
            // Android 14+). pause() keeps the mediaItem loaded so the
            // notification remains the foreground attractor; the user can
            // re-tap from the shade to resume.
            p.pause()
            PlaybackErrorManager.notifyError(
                if (networkAvailability.isOnline())
                    "Соединение оборвалось — нажми трек ещё раз"
                else
                    "Нет сети — этот участок трека не закэширован"
            )
            return
        }

        val transient = when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> true
            else -> false
        }

        val now = System.currentTimeMillis()
        val sinceLast = now - lastRetryAtMs
        if (transient && retryCount < maxRetries && sinceLast >= retryThrottleMs) {
            retryCount++
            lastRetryAtMs = now
            Log.w(TAG, "Retry attempt $retryCount/$maxRetries (transient)")
            p.prepare()
            p.play()
        } else if (transient && retryCount < maxRetries) {
            // Throttle window — don't retry immediately (it would just hit the
            // same failure path), but DEFER rather than drop: dropping left the
            // player parked in its error state with retries unused and no
            // message. At most one pending retry; a newer error while it
            // waits is covered by it.
            if (pendingRetry?.isActive == true) return
            val remaining = retryThrottleMs - sinceLast
            Log.w(TAG, "Retry throttled (only ${sinceLast}ms since last) → retrying in ${remaining}ms")
            pendingRetry = serviceScope.launch {
                delay(remaining)
                val cur = player ?: return@launch
                // Skip if something already recovered/replaced the item (user
                // re-tapped, skipped, or the error cleared) or the budget ran out.
                if (cur.playerError == null || retryCount >= maxRetries) return@launch
                retryCount++
                lastRetryAtMs = System.currentTimeMillis()
                Log.w(TAG, "Retry attempt $retryCount/$maxRetries (transient, deferred)")
                cur.prepare()
                cur.play()
            }
        } else {
            Log.e(TAG, "Non-recoverable error or retries exhausted; stopping and clearing item")
            // Round-2 audit fix #11: for genuinely non-recoverable errors (codec
            // failure, 404, retries exhausted) we MUST wipe the broken MediaItem.
            // pause() would leave it loaded and tap-play in the shade would just
            // re-prepare the same broken item → identical error → snackbar spam.
            // stop() + clearMediaItems() makes tap-play a no-op. Service may be
            // demoted as a result (mediaItemCount becomes 0 so onUpdateNotification
            // no longer pins foreground); that's acceptable — there is nothing
            // useful to keep alive when there's no playable item.
            // Note: the network-connect branch above intentionally still uses
            // pause() (no clearMediaItems) because the user expects the track
            // to be "remembered" and resumable from the shade.
            p.stop()
            p.clearMediaItems()
            val msg = if (transient)
                "Ошибка сети после $maxRetries попыток"
            else
                "Не удалось воспроизвести трек: ${error.errorCodeName}"
            PlaybackErrorManager.notifyError(msg)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(NOTIFICATION_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.playback_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Управление воспроизведением EMO"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    override fun onGetSession(controller: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = player
        // Keep the service alive whenever there's a media item loaded — even
        // when paused — so the user can resume from the notification or from
        // Bluetooth controls hours later without re-launching the app. Only
        // shut down if nothing is loaded at all (clean slate). The previous
        // `!playWhenReady` check was killing the service during long pauses
        // and was a contributor to the "app self-closes after hours" bug.
        if (p == null || p.mediaItemCount == 0) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        headlessQueue.detach()
        serviceScope.cancel()
        equalizerEngine.release()
        player?.removeListener(playbackListener)
        player?.release()
        mediaSession?.release()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MusicPlaybackService"
        private const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_CHANNEL_ID = "emo_playback"
        const val ACTION_CYCLE_REPEAT = "com.katplus.app.ACTION_CYCLE_REPEAT"
    }
}
