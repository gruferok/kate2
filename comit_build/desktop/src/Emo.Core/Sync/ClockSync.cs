using System.Diagnostics;

namespace Emo.Core.Sync;

/// <summary>
/// "ms since epoch that never jumps" (6.1): wall clock anchored once at
/// startup, advanced by a monotonic stopwatch, so an NTP correction or a
/// manual clock change can't make a follower seek wildly.
/// </summary>
public static class SyncClock
{
    private static readonly long Anchor = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    private static readonly Stopwatch Watch = Stopwatch.StartNew();

    public static long NowMs => Anchor + Watch.ElapsedMilliseconds;
}

/// <summary>
/// NTP-style offset estimate (peerClock - myClock) from ping/pong samples.
/// Keeps the last 8 samples and trusts the smallest-RTT one: queueing delay
/// only inflates RTT asymmetrically, so the fastest round trip carries the
/// least error.
/// </summary>
public sealed class ClockSync
{
    public readonly record struct Sample(long OffsetMs, long RttMs);

    private readonly int _window;
    private readonly long _maxRtt;
    private readonly Queue<Sample> _samples = new();
    private readonly object _gate = new();
    private long? _seed;

    public ClockSync(int window = 8, long maxRttMs = 1_000)
    {
        _window = window;
        _maxRtt = maxRttMs;
    }

    /// <summary>Before the first pong: offset = hello.ts - localReceiveTime.</summary>
    public void Seed(long offsetMs)
    {
        lock (_gate) _seed = offsetMs;
    }

    /// <returns>false when the sample is rejected (rtt &lt; 0 or &gt; 1000 ms).</returns>
    public bool AddSample(long t0, long t1, long t2, long t3)
    {
        var s = Compute(t0, t1, t2, t3);
        if (s.RttMs < 0 || s.RttMs > _maxRtt) return false;
        lock (_gate)
        {
            _samples.Enqueue(s);
            while (_samples.Count > _window) _samples.Dequeue();
        }
        return true;
    }

    public long OffsetMs
    {
        get
        {
            lock (_gate)
            {
                if (_samples.Count == 0) return _seed ?? 0;
                return Best().OffsetMs;
            }
        }
    }

    public long? RttMs
    {
        get
        {
            lock (_gate) return _samples.Count == 0 ? null : Best().RttMs;
        }
    }

    public bool HasSamples
    {
        get
        {
            lock (_gate) return _samples.Count > 0;
        }
    }

    private Sample Best()
    {
        var best = default(Sample);
        var first = true;
        foreach (var s in _samples)
        {
            if (first || s.RttMs < best.RttMs) best = s;
            first = false;
        }
        return best;
    }

    public static Sample Compute(long t0, long t1, long t2, long t3)
    {
        // Floor-halving the sum (not each term) — identical to Math.floorDiv on Android.
        var offset = FloorDiv2((t1 - t0) + (t2 - t3));
        var rtt = (t3 - t0) - (t2 - t1);
        return new Sample(offset, rtt);
    }

    private static long FloorDiv2(long v) => v >= 0 ? v / 2 : -((-v + 1) / 2);
}
