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
    private val maxSeekLeadMs: Long = 1_500L
) {
    data class Leader(
        val track: TrackDto?,
        val localTrack: Boolean,
        val playing: Boolean,
        val positionMs: Long,
        val atMs: Long
    )

    data class Local(
        val trackId: String?,
        val playing: Boolean,
        val loading: Boolean,
        val positionMs: Long
    )

    data class Decision(
        /** Load this track (then play/pause per [setPlaying]) starting at [seekTo]. */
        val switchTrack: TrackDto? = null,
        val setPlaying: Boolean? = null,
        val seekTo: Long? = null,
        val localTrackBlocked: Boolean = false
    ) {
        val isNoop: Boolean get() = switchTrack == null && setPlaying == null && seekTo == null && !localTrackBlocked
    }

    var seekLeadMs: Long = initialSeekLeadMs
        private set
    private var lastSeekAtMs: Long = Long.MIN_VALUE / 2
    private var lastSwitchId: String? = null
    /** One lead correction per seek; later heartbeats must not double-count the same error. */
    private var leadAdaptPending = false

    fun expectedPosition(leader: Leader, localNowMs: Long, offsetMs: Long): Long {
        val leaderNow = localNowMs + offsetMs
        val raw = leader.positionMs + if (leader.playing) (leaderNow - leader.atMs) else 0L
        val dur = leader.track?.durationMs?.takeIf { it > 0 } ?: Long.MAX_VALUE
        return raw.coerceIn(0L, dur)
    }

    fun decide(leader: Leader, local: Local, localNowMs: Long, offsetMs: Long): Decision {
        val track = leader.track
        if (leader.localTrack) {
            return Decision(setPlaying = if (local.playing) false else null, localTrackBlocked = true)
        }
        if (track == null || track.id.isBlank()) {
            return if (local.playing) Decision(setPlaying = false) else Decision()
        }
        val expected = expectedPosition(leader, localNowMs, offsetMs)
        if (local.trackId != track.id) {
            // Guard against re-issuing the switch every heartbeat while our
            // own load is still resolving the stream URL.
            if (lastSwitchId == track.id && local.loading) return Decision()
            lastSwitchId = track.id
            lastSeekAtMs = localNowMs
            leadAdaptPending = leader.playing
            val start = if (leader.playing) expected + seekLeadMs else expected
            return Decision(switchTrack = track, setPlaying = leader.playing, seekTo = start)
        }
        if (local.loading) return Decision()

        val setPlaying = if (local.playing != leader.playing) leader.playing else null
        if (!leader.playing) {
            val seek = if (kotlin.math.abs(local.positionMs - leader.positionMs) > driftThresholdMs) leader.positionMs else null
            if (seek != null) lastSeekAtMs = localNowMs
            return Decision(setPlaying = setPlaying, seekTo = seek)
        }
        if (localNowMs - lastSeekAtMs < seekCooldownMs || !local.playing) {
            return Decision(setPlaying = setPlaying)
        }
        val drift = local.positionMs - expected
        if (leadAdaptPending && localNowMs - lastSeekAtMs <= leadAdaptWindowMs) {
            // This measurement reflects how well our last seek's lead matched
            // the real seek/buffer latency — learn from it.
            seekLeadMs = (seekLeadMs - drift).coerceIn(0L, maxSeekLeadMs)
        }
        leadAdaptPending = false
        if (kotlin.math.abs(drift) > driftThresholdMs) {
            lastSeekAtMs = localNowMs
            leadAdaptPending = true
            return Decision(setPlaying = setPlaying, seekTo = expected + seekLeadMs)
        }
        return Decision(setPlaying = setPlaying)
    }
}
