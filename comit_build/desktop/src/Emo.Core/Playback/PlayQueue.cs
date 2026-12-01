using Emo.Core.Models;

namespace Emo.Core.Playback;

/// <summary>
/// Next/previous slot selection. Mirrors MusicViewModel.advanceQueue /
/// previousTrack (and the unit-tested HeadlessQueueLogic) exactly, so the
/// desktop skips like the phone does.
/// </summary>
public static class QueueLogic
{
    /// <param name="manual">true for an explicit Next press, false for end-of-track.</param>
    /// <returns>the slot to play next, or -1 to park (end of queue, repeat off).</returns>
    public static int NextIndex(int size, int current, RepeatMode repeat, bool shuffle, bool manual, Func<int, int>? randomBelow = null)
    {
        if (size <= 0) return -1;
        // Auto-end with repeat=ONE replays the slot; a manual Next deliberately
        // breaks out of the loop.
        if (!manual && repeat == RepeatMode.One) return current;
        if (shuffle && size > 1)
        {
            // K-38: bounded rejection sampling — at most `size` attempts, then a
            // deterministic non-current slot (a source that keeps yielding the
            // current "unavailable" slot can no longer spin forever).
            int n = current;
            for (int i = 0; i < size; i++)
            {
                n = (randomBelow ??= Random.Shared.Next)(size);
                if (n != current) return n;
            }
            return (current + 1) % size;
        }
        if (current + 1 < size) return current + 1;
        if (repeat == RepeatMode.All) return 0;
        // Single-track queue with repeat=ONE on a manual Next: honour ONE by restarting.
        if (repeat == RepeatMode.One && size == 1) return 0;
        return -1;
    }

    /// <returns>the slot to jump back to, or -1 for "just restart the current track".</returns>
    public static int PreviousIndex(int size, int current, RepeatMode repeat)
    {
        if (current > 0) return current - 1;
        // At the head with repeat=ALL, wrap to the tail like a real playlist UI.
        if (repeat == RepeatMode.All && size > 1) return size - 1;
        return -1;
    }

    /// <summary>Previous restarts the current track once it has played this long.</summary>
    public static readonly TimeSpan RestartThreshold = TimeSpan.FromSeconds(3);

    public static RepeatMode Cycle(RepeatMode m) => m switch
    {
        RepeatMode.Off => RepeatMode.All,
        RepeatMode.All => RepeatMode.One,
        _ => RepeatMode.Off
    };
}

/// <summary>
/// The play queue. The player only ever holds ONE item; the real queue lives
/// here (same split as the mobile VM, where Player stays REPEAT_MODE_OFF and
/// the queue decides what comes next).
///
/// Every slot carries a stable, never-reused id so the same track queued twice
/// is still two distinct rows — resolving the playing slot by track id would
/// jump the pointer to a duplicate's first occurrence.
/// </summary>
public sealed class PlayQueue
{
    private readonly List<Track> _tracks = new();
    private readonly List<long> _slots = new();
    private long _nextSlot;

    public IReadOnlyList<Track> Tracks => _tracks;
    public IReadOnlyList<long> SlotIds => _slots;
    public int Count => _tracks.Count;

    /// <summary>Playing slot, -1 when nothing is selected.</summary>
    public int Index { get; set; } = -1;

    public Track? Current => Index >= 0 && Index < _tracks.Count ? _tracks[Index] : null;

    public event Action? Changed;

    /// <summary>Replace the whole queue (a new list context from a screen); fresh slot ids.</summary>
    public void Set(IEnumerable<Track> tracks, int index)
    {
        _tracks.Clear();
        _slots.Clear();
        foreach (var t in tracks)
        {
            _tracks.Add(t);
            _slots.Add(_nextSlot++);
        }
        Index = _tracks.Count == 0 ? -1 : Math.Clamp(index, 0, _tracks.Count - 1);
        Changed?.Invoke();
    }

    /// <summary>
    /// "Play next": insert right after the playing slot. Repeated adds each land
    /// at current+1, so the most recent add plays first (LIFO), and the playing
    /// pointer never moves. Empty queue → the track becomes slot 0 AND current,
    /// so a caller whose player is still playing something (queue cleared
    /// mid-track) must Set([playing, track], 0) instead, or the added track
    /// is treated as already playing and never gets its turn.
    /// </summary>
    public void InsertNext(Track track)
    {
        if (_tracks.Count == 0)
        {
            _tracks.Add(track);
            _slots.Add(_nextSlot++);
            Index = 0;
            Changed?.Invoke();
            return;
        }
        var pos = Math.Clamp(Index + 1, 0, _tracks.Count);
        _tracks.Insert(pos, track);
        _slots.Insert(pos, _nextSlot++);
        Changed?.Invoke();
    }

    public void Append(Track track)
    {
        _tracks.Add(track);
        _slots.Add(_nextSlot++);
        if (Index < 0) Index = 0;
        Changed?.Invoke();
    }

    /// <summary>
    /// Removing the playing slot keeps the index (the next track shifts into
    /// it); removing above it shifts the pointer back by one. K-15: when the
    /// playing slot is removed, <see cref="Current"/> becomes the SUCCESSOR —
    /// the caller must start it (or stop when the queue empties) so the audio
    /// follows the queue instead of finishing a deleted track.
    /// </summary>
    public void RemoveAt(int index)
    {
        if (index < 0 || index >= _tracks.Count) return;
        _tracks.RemoveAt(index);
        _slots.RemoveAt(index);
        if (_tracks.Count == 0) Index = -1;
        else if (index < Index) Index = Math.Max(0, Index - 1);
        else if (index == Index) Index = Math.Min(Index, _tracks.Count - 1);
        Changed?.Invoke();
    }

    /// <summary>Drag-reorder; the playing pointer follows its SLOT, not its track id.</summary>
    public void Move(int from, int to)
    {
        if (from < 0 || from >= _tracks.Count || to < 0 || to >= _tracks.Count || from == to) return;
        long? playingSlot = Index >= 0 && Index < _slots.Count ? _slots[Index] : null;
        var t = _tracks[from];
        var s = _slots[from];
        _tracks.RemoveAt(from);
        _slots.RemoveAt(from);
        _tracks.Insert(to, t);
        _slots.Insert(to, s);
        if (playingSlot is { } ps)
        {
            var ni = _slots.IndexOf(ps);
            if (ni >= 0) Index = ni;
        }
        Changed?.Invoke();
    }

    public void Clear()
    {
        _tracks.Clear();
        _slots.Clear();
        Index = -1;
        Changed?.Invoke();
    }
}
