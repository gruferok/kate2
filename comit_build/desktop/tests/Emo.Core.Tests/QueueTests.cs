using Emo.Core.Models;
using Emo.Core.Playback;

namespace Emo.Core.Tests;

/// <summary>Same cases as the mobile HeadlessQueueLogicTest — the two must never disagree.</summary>
public class QueueLogicTests
{
    [Fact] public void AutoEnd_repeatOne_replays_current() => Assert.Equal(2, QueueLogic.NextIndex(5, 2, RepeatMode.One, false, manual: false));
    [Fact] public void ManualNext_repeatOne_breaks_out_of_loop() => Assert.Equal(3, QueueLogic.NextIndex(5, 2, RepeatMode.One, false, manual: true));
    [Fact] public void Advances_within_bounds() => Assert.Equal(1, QueueLogic.NextIndex(3, 0, RepeatMode.Off, false, manual: false));
    [Fact] public void End_of_queue_repeatAll_wraps_to_head() => Assert.Equal(0, QueueLogic.NextIndex(3, 2, RepeatMode.All, false, manual: false));

    [Fact]
    public void End_of_queue_repeatOff_parks()
    {
        Assert.Equal(-1, QueueLogic.NextIndex(3, 2, RepeatMode.Off, false, manual: false));
        Assert.Equal(-1, QueueLogic.NextIndex(3, 2, RepeatMode.Off, false, manual: true));
    }

    [Fact] public void ManualNext_single_track_repeatOne_restarts() => Assert.Equal(0, QueueLogic.NextIndex(1, 0, RepeatMode.One, false, manual: true));
    [Fact] public void AutoEnd_single_track_repeatOff_parks() => Assert.Equal(-1, QueueLogic.NextIndex(1, 0, RepeatMode.Off, false, manual: false));

    [Fact]
    public void Shuffle_never_picks_current()
    {
        var calls = 0;
        var idx = QueueLogic.NextIndex(4, 1, RepeatMode.Off, shuffle: true, manual: true, randomBelow: _ => calls++ == 0 ? 1 : 3);
        Assert.Equal(3, idx);
        Assert.Equal(2, calls);
    }

    [Fact]
    public void Shuffle_all_picks_skippable_bounded_to_queue_size()
    {
        // K-38: every draw yields the excluded current slot ("queue of all
        // unavailable tracks"). The loop must stop after exactly `size` attempts
        // and fall back to the deterministic next slot — never spin forever.
        var calls = 0;
        var idx = QueueLogic.NextIndex(4, 1, RepeatMode.Off, shuffle: true, manual: true, randomBelow: _ => { calls++; return 1; });
        Assert.Equal(2, idx); // (1 + 1) % 4
        Assert.Equal(4, calls);
    }

    [Fact] public void Empty_queue_parks() => Assert.Equal(-1, QueueLogic.NextIndex(0, 0, RepeatMode.All, false, manual: true));
    [Fact] public void Previous_mid_queue_steps_back() => Assert.Equal(1, QueueLogic.PreviousIndex(3, 2, RepeatMode.Off));
    [Fact] public void Previous_at_head_repeatAll_wraps_to_tail() => Assert.Equal(2, QueueLogic.PreviousIndex(3, 0, RepeatMode.All));
    [Fact] public void Previous_at_head_repeatOff_restarts() => Assert.Equal(-1, QueueLogic.PreviousIndex(3, 0, RepeatMode.Off));

    [Fact]
    public void Repeat_cycles_off_all_one()
    {
        Assert.Equal(RepeatMode.All, QueueLogic.Cycle(RepeatMode.Off));
        Assert.Equal(RepeatMode.One, QueueLogic.Cycle(RepeatMode.All));
        Assert.Equal(RepeatMode.Off, QueueLogic.Cycle(RepeatMode.One));
    }
}

public class PlayQueueTests
{
    private static Track T(string id) => new(id, "t" + id, "a", 100, null, "u");

    [Fact]
    public void InsertNext_is_lifo_after_current_and_keeps_pointer()
    {
        var q = new PlayQueue();
        q.Set(new[] { T("1_1"), T("1_2"), T("1_3") }, 0);
        q.InsertNext(T("9_1"));
        q.InsertNext(T("9_2"));
        Assert.Equal(new[] { "1_1", "9_2", "9_1", "1_2", "1_3" }, q.Tracks.Select(t => t.Id));
        Assert.Equal(0, q.Index);
    }

    [Fact]
    public void InsertNext_into_empty_queue_becomes_current()
    {
        var q = new PlayQueue();
        q.InsertNext(T("1_1"));
        Assert.Equal(0, q.Index);
        Assert.Equal("1_1", q.Current!.Id);
    }

    [Fact]
    public void RemoveAt_adjusts_pointer_like_mobile()
    {
        var q = new PlayQueue();
        q.Set(new[] { T("1_1"), T("1_2"), T("1_3"), T("1_4") }, 2);
        q.RemoveAt(0); // above current → shift back
        Assert.Equal(1, q.Index);
        Assert.Equal("1_3", q.Current!.Id);
        q.RemoveAt(1); // the current → next shifts in
        Assert.Equal(1, q.Index);
        Assert.Equal("1_4", q.Current!.Id);
        q.RemoveAt(1); // current was last → clamp
        Assert.Equal(0, q.Index);
        q.RemoveAt(0);
        Assert.Equal(-1, q.Index);
    }

    [Fact]
    public void RemoveAt_of_playing_slot_exposes_successor_for_the_caller()
    {
        // K-15 contract: after deleting the playing slot, Current is exactly
        // the track the caller must start playing (audio follows the queue);
        // deleting the only slot leaves no Current so the caller stops.
        var q = new PlayQueue();
        q.Set(new[] { T("1_1"), T("1_2") }, 0);
        q.RemoveAt(0);
        Assert.Equal("1_2", q.Current!.Id);
        Assert.Equal(0, q.Index);
        q.RemoveAt(0);
        Assert.Null(q.Current);
        Assert.Equal(-1, q.Index);
    }

    [Fact]
    public void Move_keeps_pointer_on_its_slot_even_with_duplicates()
    {
        var q = new PlayQueue();
        // Same track twice; the SECOND copy is playing.
        q.Set(new[] { T("1_1"), T("1_2"), T("1_1") }, 2);
        var playingSlot = q.SlotIds[2];
        q.Move(2, 0);
        Assert.Equal(0, q.Index);
        Assert.Equal(playingSlot, q.SlotIds[q.Index]);
        q.Move(1, 2);
        Assert.Equal(0, q.Index);
        Assert.Equal(playingSlot, q.SlotIds[q.Index]);
    }

    [Fact]
    public void Slot_ids_are_never_reused()
    {
        var q = new PlayQueue();
        q.Set(new[] { T("1_1"), T("1_2") }, 0);
        var first = q.SlotIds.ToArray();
        q.Set(new[] { T("1_1"), T("1_2") }, 0);
        Assert.Empty(first.Intersect(q.SlotIds));
    }
}
