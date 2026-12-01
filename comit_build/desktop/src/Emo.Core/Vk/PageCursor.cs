namespace Emo.Core.Vk;

/// <summary>
/// Loop control for VK's offset-paged list endpoints (audio.get,
/// audio.getPlaylists). Port of PageCursor.kt — both truncation bugs the
/// mobile client shipped lived exactly here:
///  - advancing the offset by the REQUESTED page size instead of the RECEIVED
///    count (VK clamps `count` per endpoint and drops filtered items);
///  - treating any short page as end-of-list.
/// The reported total is authoritative when VK sends it; a short page only
/// means end-of-list when it doesn't.
/// </summary>
public static class PageCursor
{
    /// <param name="consumed">items received so far == the offset for the NEXT request</param>
    /// <param name="received">items in the page just parsed (before de-duplication)</param>
    /// <param name="added">items that page contributed; 0 means the server ignores our offset</param>
    /// <param name="pageSize">the `count` we asked for</param>
    /// <param name="reportedTotal">VK's `count` envelope field, null when absent</param>
    /// <param name="hardCap">absolute ceiling on items, a runaway guard</param>
    public static bool ShouldContinue(int consumed, int received, int added, int pageSize, int? reportedTotal, int hardCap)
    {
        if (added <= 0) return false;
        if (consumed >= hardCap) return false;
        if (reportedTotal is { } total) return consumed < total;
        return received >= pageSize;
    }

    /// <summary>
    /// Whether a sweep that stopped on <see cref="ShouldContinue"/> (no page
    /// FAILED — that case is incomplete by definition) saw the whole list, i.e.
    /// whether the result may replace the cached one. Below the cap every stop
    /// is VK's own end signal (an empty page is trusted even when `count` claims
    /// more: VK's total includes deleted/hidden items it never hands out). Only
    /// the cap is our cut, and it is complete only if VK's total confirms
    /// nothing lay beyond it. Port of PageCursor.sweepComplete.
    /// </summary>
    public static bool SweepComplete(int consumed, int? reportedTotal, int hardCap)
    {
        if (consumed < hardCap) return true;
        return reportedTotal is { } total && consumed >= total;
    }
}
