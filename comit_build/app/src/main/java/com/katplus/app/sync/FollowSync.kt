package com.katplus.app.sync

/**
 * "Слушать вместе" follower logic (docs section 6.9), kept pure so the drift
 * decision is unit-testable. One instance per follow session.
 */
class FollowSync(
    private val driftThresholdMs: Long = 250L,
    private val seekCooldownMs: Long = 1_500L,
    private val leadAdaptWindowMs: Long = 5_000L,
    initialSeekLeadMs: Long = 100L,
    private val maxSeekLeadMs: Long = 1_500L,
    /** First retry of a failed switch to the same track; doubles per failure (10/20/40 s). */
    private val switchRetryBaseMs: Long = 10_000L,
    /** Consecutive failed switches after which follow mode gives up. */
    private val maxSwitchFailures: Int = 3,
    /** A pause this close to the track's end is our own end-of-queue stop, not the user's. */
    private val trackEndGraceMs: Long = 3_000L
) {
    data class Leader(
        val track: TrackDto?,
        val localTrack: Boolean,
        val playing: Boolean,
        val positionMs: Long,
        val atMs: Long,
        /** Leader's audio output latency (docs 6.5 `outLatencyMs`). */
        val outLatencyMs: Long = 0L
    )

    data class Local(
        val trackId: String?,
        /** Player.isPlaying: actually producing audio. */
        val playing: Boolean,
        val loading: Boolean,
        val positionMs: Long,
        /** Player.playWhenReady: the play/pause intent, unaffected by buffering. */
        val playWhenReady: Boolean = playing,
        val durationMs: Long = 0L,
        /** Our own audio output latency. */
        val outLatencyMs: Long = 0L
    )

    enum class Stop {
        /** [maxSwitchFailures] loads of the leader's track failed in a row. */
        SWITCH_FAILED,
        /** Paused locally by something other than us (unplug, focus loss, notification). */
        LOCAL_PAUSE
    }

    data class Decision(
        /** Load this track (then play/pause per [setPlaying]) starting at [seekTo]. */
        val switchTrack: TrackDto? = null,
        val setPlaying: Boolean? = null,
        val seekTo: Long? = null,
        val localTrackBlocked: Boolean = false,
        /** Leave follow mode; nothing else in this decision applies. */
        val stop: Stop? = null
    ) {
        val isNoop: Boolean
            get() = switchTrack == null && setPlaying == null && seekTo == null && !localTrackBlocked && stop == null
    }

    var seekLeadMs: Long = initialSeekLeadMs
        private set
    private var lastSeekAtMs: Long = Long.MIN_VALUE / 2
    /** One lead correction per seek; later heartbeats must not double-count the same error. */
    private var leadAdaptPending = false

    // Track switch retry bookkeeping. A failed load leaves `loading` false and
    // our track unchanged, which used to re-trigger the switch on the very
    // next evaluation — a hot loop of stream-URL fetches.
    private var lastSwitchId: String? = null
    private var lastSwitchAtMs: Long = Long.MIN_VALUE / 2
    private var switchPending = false
    private var switchFailures = 0

    /**
     * The play/pause state we last applied for the leader. Play/pause is
     * edge-triggered on the leader's value: re-applying it on every evaluation
     * would undo pauses the user made through the notification or that the
     * system made (headphones unplugged) within one heartbeat.
     */
    private var appliedPlaying: Boolean? = null
    private var lastPlayWhenReady: Boolean? = null
    // Last sample taken while we were audibly playing — tells a natural
    // end-of-track stop apart from a user pause after the VM rewound to 0.
    private var playSampleTrackId: String? = null
    private var playSamplePosMs: Long = 0L
    private var playSampleAtMs: Long = 0L
    /** Our copy ended a moment before the leader's; wait for its next move. */
    private var heldAtTrackEnd = false

    fun expectedPosition(leader: Leader, localNowMs: Long, offsetMs: Long): Long {
        val leaderNow = localNowMs + offsetMs
        val raw = leader.positionMs + if (leader.playing) (leaderNow - leader.atMs) else 0L
        val dur = leader.track?.durationMs?.takeIf { it > 0 } ?: Long.MAX_VALUE
        return raw.coerceIn(0L, dur)
    }

    /**
     * Player position we should be at so the SOUND lines up: output latency
     * delays what is heard behind the player position, so the device with the
     * slower output has to run ahead by the difference.
     */
    fun targetPosition(leader: Leader, local: Local, localNowMs: Long, offsetMs: Long): Long {
        val dur = leader.track?.durationMs?.takeIf { it > 0 } ?: Long.MAX_VALUE
        val delta = local.outLatencyMs.coerceAtLeast(0L) - leader.outLatencyMs.coerceAtLeast(0L)
        return (expectedPosition(leader, localNowMs, offsetMs) + delta).coerceIn(0L, dur)
    }

    fun decide(leader: Leader, local: Local, localNowMs: Long, offsetMs: Long): Decision {
        if (pausedExternally(local, localNowMs)) return Decision(stop = Stop.LOCAL_PAUSE)
        val track = leader.track
        if (track == null) return Decision(setPlaying = playEdge(false, local))
        // A local: or otherwise non-VK id can't be resolved here — same as a
        // local track, never something to hand to playTrack.
        if (leader.localTrack || !SyncProtocol.isRemotePlayableId(track.id)) {
            return Decision(setPlaying = playEdge(false, local), localTrackBlocked = true)
        }
        val target = targetPosition(leader, local, localNowMs, offsetMs)
        if (local.trackId != track.id) return switchTo(track, leader.playing, target, local, localNowMs)

        // On the leader's track: whatever switch was pending has landed.
        switchPending = false
        switchFailures = 0
        if (local.loading) return Decision()
        if (heldAtTrackEnd) {
            val dur = durationOf(leader, local)
            // Still at the end on the leader too: its next track (switch path)
            // or a repeat-one restart is about to arrive.
            if (leader.playing && dur > 0 && target >= dur - trackEndGraceMs) return Decision()
            heldAtTrackEnd = false
            appliedPlaying = null
        }

        val setPlaying = playEdge(leader.playing, local)
        if (!leader.playing) {
            val seek = if (kotlin.math.abs(local.positionMs - target) > driftThresholdMs) target else null
            if (seek != null) lastSeekAtMs = localNowMs
            return Decision(setPlaying = setPlaying, seekTo = seek)
        }
        if (localNowMs - lastSeekAtMs < seekCooldownMs || !local.playing) {
            return Decision(setPlaying = setPlaying)
        }
        val drift = local.positionMs - target
        if (leadAdaptPending && localNowMs - lastSeekAtMs <= leadAdaptWindowMs) {
            // This measurement reflects how well our last seek's lead matched
            // the real seek/buffer latency — learn from it.
            seekLeadMs = (seekLeadMs - drift).coerceIn(0L, maxSeekLeadMs)
        }
        leadAdaptPending = false
        if (kotlin.math.abs(drift) > driftThresholdMs) {
            lastSeekAtMs = localNowMs
            leadAdaptPending = true
            return Decision(setPlaying = setPlaying, seekTo = target + seekLeadMs)
        }
        return Decision(setPlaying = setPlaying)
    }

    private fun switchTo(track: TrackDto, leaderPlaying: Boolean, target: Long, local: Local, nowMs: Long): Decision {
        if (lastSwitchId == track.id) {
            // Guard against re-issuing the switch every heartbeat while our
            // own load is still resolving the stream URL.
            if (local.loading) return Decision()
            if (switchPending) {
                // The load finished without landing on the track: it failed.
                switchPending = false
                switchFailures++
                if (switchFailures >= maxSwitchFailures) return Decision(stop = Stop.SWITCH_FAILED)
            }
            if (nowMs - lastSwitchAtMs < retryDelayMs()) return Decision()
        }
        lastSwitchId = track.id
        lastSwitchAtMs = nowMs
        switchPending = true
        heldAtTrackEnd = false
        lastSeekAtMs = nowMs
        leadAdaptPending = leaderPlaying
        appliedPlaying = leaderPlaying
        val start = if (leaderPlaying) target + seekLeadMs else target
        return Decision(switchTrack = track, setPlaying = leaderPlaying, seekTo = start)
    }

    /** Minimum gap between two switches to the same track id. */
    private fun retryDelayMs(): Long {
        val shift = (switchFailures - 1).coerceIn(0, 2)
        return switchRetryBaseMs shl shift
    }

    /** Returns a play/pause only when the leader's desired value changed since we last applied one. */
    private fun playEdge(desired: Boolean, local: Local): Boolean? {
        if (appliedPlaying == desired) return null
        appliedPlaying = desired
        return if (local.playWhenReady == desired) null else desired
    }

    /**
     * True when our playWhenReady dropped although we last asked for play —
     * someone else paused us. Natural end of the (single-track) follow queue
     * also pauses us; that one is recognised by our last playing sample
     * having reached the end and is not reported.
     */
    private fun pausedExternally(local: Local, nowMs: Long): Boolean {
        val wasPlayWhenReady = lastPlayWhenReady
        lastPlayWhenReady = local.playWhenReady
        if (local.playing && !local.loading) {
            playSampleTrackId = local.trackId
            playSamplePosMs = local.positionMs
            playSampleAtMs = nowMs
        }
        if (wasPlayWhenReady != true || local.playWhenReady || appliedPlaying == false) return false
        val dur = local.durationMs
        // Unknown length: can't tell an end from a pause. Keep following but
        // don't re-play either — the leader's next change will move us.
        if (dur <= 0L) return false
        val reachedEnd = playSampleTrackId == local.trackId &&
            playSamplePosMs + (nowMs - playSampleAtMs) >= dur - trackEndGraceMs
        if (reachedEnd) {
            heldAtTrackEnd = true
            return false
        }
        return true
    }

    private fun durationOf(leader: Leader, local: Local): Long =
        leader.track?.durationMs?.takeIf { it > 0 } ?: local.durationMs
}
