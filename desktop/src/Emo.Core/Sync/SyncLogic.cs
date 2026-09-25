using System.Globalization;
using Emo.Core.Models;

namespace Emo.Core.Sync;

/// <summary>Small pure helpers shared by the service and the tests.</summary>
public static class SyncLogic
{
    /// <summary>Wire numbering is 0 off, 1 all, 2 one — our enum is Off=0, One=1, All=2.</summary>
    public static int RepeatToWire(RepeatMode m) => m switch
    {
        RepeatMode.All => 1,
        RepeatMode.One => 2,
        _ => 0
    };

    public static RepeatMode RepeatFromWire(int v) => v switch
    {
        1 => RepeatMode.All,
        2 => RepeatMode.One,
        _ => RepeatMode.Off
    };

    /// <summary>6.5: a remote device's position at my local <paramref name="localNow"/>.</summary>
    public static long RemotePosition(StateMsg s, long localNow, long offsetMs)
    {
        var pos = s.PositionMs + (s.Playing ? localNow + offsetMs - s.AtMs : 0);
        var dur = s.Track?.DurationMs ?? 0;
        return dur > 0 ? Math.Clamp(pos, 0, dur) : Math.Max(0, pos);
    }

    /// <summary>6.7 start position on the receiver: a live queue has kept playing since <c>atMs</c>.</summary>
    public static long PlayQueueStart(PlayQueueMsg m, TrackDto track, long localNow, long offsetMs)
    {
        var pos = m.PositionMs + (m.Live ? localNow + offsetMs - m.AtMs : 0);
        return track.DurationMs > 0 ? Math.Clamp(pos, 0, track.DurationMs) : Math.Max(0, pos);
    }

    /// <summary>
    /// Receiver side of 6.7: drop <c>local:</c>/invalid ids and fix up the index
    /// (it follows its track; if that one was dropped, the next surviving one).
    /// Null when nothing playable remains.
    /// </summary>
    public static (List<TrackDto> Tracks, int Index)? SanitizeQueue(IReadOnlyList<TrackDto>? tracks, int index)
    {
        if (tracks == null || tracks.Count == 0) return null;
        var kept = new List<TrackDto>(tracks.Count);
        var newIndex = -1;
        for (var i = 0; i < tracks.Count; i++)
        {
            var t = tracks[i];
            if (t == null || !t.IsPlayable) continue;
            if (newIndex < 0 && i >= index) newIndex = kept.Count;
            kept.Add(t);
        }
        if (kept.Count == 0) return null;
        if (newIndex < 0) newIndex = kept.Count - 1;
        return (kept, newIndex);
    }

    /// <summary>
    /// Sender side of 6.7: a window of at most <paramref name="maxItems"/> around
    /// <paramref name="current"/>, up to <paramref name="maxBefore"/> before it and
    /// the rest after (spec wording, taken literally: "before" never exceeds the cap).
    /// </summary>
    public static (int Start, int Count) QueueWindow(int total, int current, int maxItems = SyncProtocol.MaxQueueTracks,
        int maxBefore = SyncProtocol.MaxQueueBefore)
    {
        if (total <= 0 || maxItems <= 0) return (0, 0);
        current = Math.Clamp(current, 0, total - 1);
        if (total <= maxItems) return (0, total);
        var before = Math.Min(Math.Min(maxBefore, current), maxItems - 1);
        var after = Math.Min(total - current - 1, maxItems - 1 - before);
        return (current - before, before + 1 + after);
    }

    /// <summary>
    /// Builds a <c>play_queue</c> that fits one line: shrinks the window until
    /// <paramref name="measure"/> (the UTF-8 length of the final signed line)
    /// is within the cap. Local tracks are filtered out first.
    /// </summary>
    public static PlayQueueMsg? BuildPlayQueue(IReadOnlyList<Track> queue, int current, long positionMs, long atMs, bool live, string reason,
        string? id, Func<PlayQueueMsg, int> measure, int limit = SyncProtocol.MaxLineBytes)
    {
        if (current < 0 || current >= queue.Count || !queue[current].IsVkTrack) return null;
        // Map the current slot into the local-free list.
        var dtos = new List<TrackDto>(queue.Count);
        var cur = -1;
        for (var i = 0; i < queue.Count; i++)
        {
            if (!queue[i].IsVkTrack) continue;
            if (i == current) cur = dtos.Count;
            dtos.Add(TrackDto.From(queue[i]));
        }
        var maxItems = SyncProtocol.MaxQueueTracks;
        while (maxItems >= 1)
        {
            var maxBefore = Math.Min(SyncProtocol.MaxQueueBefore, maxItems / 3);
            var (start, count) = QueueWindow(dtos.Count, cur, maxItems, maxBefore);
            var msg = new PlayQueueMsg
            {
                Id = id,
                Reason = reason,
                Tracks = dtos.GetRange(start, count),
                Index = cur - start,
                PositionMs = Math.Max(0, positionMs),
                AtMs = atMs,
                Live = live
            };
            if (measure(msg) <= limit) return msg;
            maxItems = maxItems == 1 ? 0 : Math.Max(1, maxItems * 3 / 4);
        }
        return null;
    }

    /// <summary>3.2: of two ready connections to one peer, keep the one whose client id is ordinally smaller.</summary>
    public static bool KeepFirst(string clientIdA, string clientIdB) => string.CompareOrdinal(clientIdA, clientIdB) <= 0;

    /// <summary>Manual target "host[:port]" (default port 47802). IPv6 literals go in brackets.</summary>
    public static bool TryParseHostPort(string? input, out string host, out int port)
    {
        host = "";
        port = SyncProtocol.TcpPort;
        var s = (input ?? "").Trim();
        if (s.Length == 0) return false;
        if (s.StartsWith('['))
        {
            var close = s.IndexOf(']');
            if (close < 0) return false;
            host = s[1..close];
            var rest = s[(close + 1)..];
            if (rest.Length == 0) return host.Length > 0;
            if (!rest.StartsWith(':')) return false;
            return int.TryParse(rest[1..], NumberStyles.None, CultureInfo.InvariantCulture, out port) && port is > 0 and < 65536 && host.Length > 0;
        }
        var colon = s.LastIndexOf(':');
        if (colon >= 0 && s.IndexOf(':') == colon)
        {
            host = s[..colon];
            if (!int.TryParse(s[(colon + 1)..], NumberStyles.None, CultureInfo.InvariantCulture, out port) || port is <= 0 or >= 65536) return false;
        }
        else
        {
            host = s;
        }
        return host.Length > 0 && !host.Any(char.IsWhiteSpace);
    }

    public static string TrimName(string? name)
    {
        var n = (name ?? "").Trim();
        if (n.Length == 0) return "Устройство";
        return n.Length > SyncProtocol.MaxNameLength ? n[..SyncProtocol.MaxNameLength] : n;
    }
}
