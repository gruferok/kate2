namespace Emo.Core.Sync;

/// <summary>
/// "Слушать вместе" follower algorithm (section 6.9), pure so the drift
/// decision is unit-testable. One instance per follow session. Mirrors the
/// Android FollowSync so both followers converge the same way.
/// </summary>
public sealed class FollowSync
{
    public sealed record Leader(TrackDto? Track, bool LocalTrack, bool Playing, long PositionMs, long AtMs)
    {
        public static Leader From(StateMsg s) => new(s.Track, s.LocalTrack, s.Playing, s.PositionMs, s.AtMs);
    }

    public sealed record Local(string? TrackId, bool Playing, bool Loading, long PositionMs);

    public sealed record Decision(TrackDto? SwitchTrack = null, bool? SetPlaying = null, long? SeekTo = null, bool LocalTrackBlocked = false)
    {
        public bool IsNoop => SwitchTrack == null && SetPlaying == null && SeekTo == null && !LocalTrackBlocked;
    }

    public const long DriftThresholdMs = 250;
    public const long SeekCooldownMs = 1_500;
    public const long LeadAdaptWindowMs = 5_000;
    public const long MaxSeekLeadMs = 1_500;

    private long _lastSeekAt = long.MinValue / 2;
    private string? _lastSwitchId;

    /// <summary>One lead correction per seek; later heartbeats must not double-count the same error.</summary>
    private bool _leadAdaptPending;

    public FollowSync(long initialSeekLeadMs = 100) => SeekLeadMs = initialSeekLeadMs;

    /// <summary>Compensates the follower's seek/buffer latency; adapted from observed drift.</summary>
    public long SeekLeadMs { get; private set; }

    public static long ExpectedPosition(Leader leader, long localNowMs, long offsetMs)
    {
        var leaderNow = localNowMs + offsetMs;
        var raw = leader.PositionMs + (leader.Playing ? leaderNow - leader.AtMs : 0);
        var dur = leader.Track?.DurationMs is > 0 and var d ? d : long.MaxValue;
        return Math.Clamp(raw, 0, dur);
    }

    public Decision Decide(Leader leader, Local local, long localNowMs, long offsetMs)
    {
        var track = leader.Track;
        if (leader.LocalTrack)
            return new Decision(SetPlaying: local.Playing ? false : null, LocalTrackBlocked: true);
        if (track == null || string.IsNullOrWhiteSpace(track.Id))
            return local.Playing ? new Decision(SetPlaying: false) : new Decision();

        var expected = ExpectedPosition(leader, localNowMs, offsetMs);
        if (local.TrackId != track.Id)
        {
            // Don't re-issue the switch every heartbeat while our own load is
            // still resolving the stream URL.
            if (_lastSwitchId == track.Id && local.Loading) return new Decision();
            _lastSwitchId = track.Id;
            _lastSeekAt = localNowMs;
            _leadAdaptPending = leader.Playing;
            var start = leader.Playing ? expected + SeekLeadMs : expected;
            return new Decision(SwitchTrack: track, SetPlaying: leader.Playing, SeekTo: start);
        }
        if (local.Loading) return new Decision();

        bool? setPlaying = local.Playing != leader.Playing ? leader.Playing : null;
        if (!leader.Playing)
        {
            long? seek = Math.Abs(local.PositionMs - leader.PositionMs) > DriftThresholdMs ? leader.PositionMs : null;
            if (seek != null) _lastSeekAt = localNowMs;
            return new Decision(SetPlaying: setPlaying, SeekTo: seek);
        }
        if (localNowMs - _lastSeekAt < SeekCooldownMs || !local.Playing)
            return new Decision(SetPlaying: setPlaying);

        var drift = local.PositionMs - expected;
        if (_leadAdaptPending && localNowMs - _lastSeekAt <= LeadAdaptWindowMs)
        {
            // This measurement shows how well the last seek's lead matched the
            // real seek/buffer latency — learn from it.
            SeekLeadMs = Math.Clamp(SeekLeadMs - drift, 0, MaxSeekLeadMs);
        }
        _leadAdaptPending = false;
        if (Math.Abs(drift) > DriftThresholdMs)
        {
            _lastSeekAt = localNowMs;
            _leadAdaptPending = true;
            return new Decision(SetPlaying: setPlaying, SeekTo: expected + SeekLeadMs);
        }
        return new Decision(SetPlaying: setPlaying);
    }
}
