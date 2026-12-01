using System.Text.Json;
using Emo.Core.Models;

namespace Emo.Core.Vk;

/// <summary>A single page request; returns the `response` element or null on failure.</summary>
public delegate Task<JsonElement?> PageRequest(IReadOnlyDictionary<string, string> parameters, CancellationToken ct);

/// <summary>
/// Result of a paged audio.get sweep. <c>Complete</c> is false when
/// a page failed midway or the hard cap cut the list: such a result is NOT
/// authoritative — callers must merge it into what they have, never replace,
/// or the unfetched tail silently disappears (and is saved that way).
/// </summary>
public sealed record AudioFetch(List<Track> Items, bool Complete)
{
    /// <summary>
    /// What a caller should show and save: the fresh list as-is when the sweep
    /// was complete; otherwise the fresh items first, then every existing item
    /// the sweep didn't return (by id — VK playlists may legally repeat a track,
    /// so repeats inside either list are kept).
    /// </summary>
    public List<Track> MergedWith(IEnumerable<Track> existing)
    {
        if (Complete) return Items;
        var fresh = Items.Select(t => t.Id).ToHashSet();
        var merged = new List<Track>(Items);
        merged.AddRange(existing.Where(t => !fresh.Contains(t.Id)));
        return merged;
    }
}

/// <summary>
/// The paged sweeps behind "Моя музыка" and "Плейлисты", split out of the
/// service so the offset rules can be tested against a fake VK that clamps
/// pages the way the real one does.
/// </summary>
public static class VkPaging
{
    /// <summary>Pause between pages so a big sweep doesn't look like a burst to VK's anti-bot.</summary>
    public static readonly TimeSpan PageGap = TimeSpan.FromMilliseconds(120);

    /// <summary>
    /// Fetches an audio.get list across ALL pages. The offset advances by what
    /// VK RETURNED, never by the page size (see <see cref="PageCursor"/>).
    /// Returns null ONLY when the FIRST page fails so callers keep their cached
    /// set; a later failure returns what we have flagged Complete = false — a
    /// partial refresh beats wiping the list, as long as it is merged.
    /// </summary>
    public static async Task<AudioFetch?> FetchAudioAsync(
        PageRequest request,
        IReadOnlyDictionary<string, string> baseParams,
        CancellationToken ct,
        int pageSize = 200,
        int hardCap = 10_000,
        Func<TimeSpan, CancellationToken, Task>? delay = null)
    {
        delay ??= Task.Delay;
        var all = new List<Track>();
        var consumed = 0;
        int? total = null;
        var firstPage = true;
        while (true)
        {
            var p = new Dictionary<string, string>(baseParams)
            {
                ["count"] = pageSize.ToString(),
                ["offset"] = consumed.ToString()
            };
            var response = await request(p, ct).ConfigureAwait(false);
            if (response == null) return firstPage ? null : new AudioFetch(all, Complete: false);
            firstPage = false;
            var items = VkCatalogParser.Items(response);
            total ??= VkCatalogParser.Total(response);
            foreach (var item in items)
                if (VkCatalogParser.Track(item) is { } t) all.Add(t);
            consumed += items.Count;
            // Duplicates are legal inside a VK playlist, so every returned item
            // counts as progress — an empty page is the stop signal.
            if (!PageCursor.ShouldContinue(consumed, items.Count, items.Count, pageSize, total, hardCap)) break;
            await delay(PageGap, ct).ConfigureAwait(false);
        }
        return new AudioFetch(all, PageCursor.SweepComplete(consumed, total, hardCap));
    }

    /// <summary>
    /// Fetches audio.getPlaylists across ALL pages. The official client bounds
    /// `count` at 200 for this endpoint; we page at 100, the size this call has
    /// always used. Playlists can't legitimately repeat, so a page of pure
    /// repeats means the server ignored our offset — PageCursor stops there.
    /// Returns null only when the FIRST page fails.
    /// </summary>
    public static async Task<PlaylistFetch?> FetchPlaylistsAsync(
        PageRequest request,
        IReadOnlyDictionary<string, string> baseParams,
        Func<JsonElement, Playlist?> map,
        CancellationToken ct,
        int pageSize = 100,
        int hardCap = 2_000,
        Func<TimeSpan, CancellationToken, Task>? delay = null)
    {
        delay ??= Task.Delay;
        var all = new List<Playlist>();
        var seen = new HashSet<string>();
        var consumed = 0;
        int? total = null;
        while (true)
        {
            var p = new Dictionary<string, string>(baseParams)
            {
                ["count"] = pageSize.ToString(),
                ["offset"] = consumed.ToString()
            };
            var response = await request(p, ct).ConfigureAwait(false);
            if (response == null) return seen.Count == 0 ? null : new PlaylistFetch(all, Complete: false);
            var items = VkCatalogParser.Items(response);
            total ??= VkCatalogParser.Total(response);
            var added = 0;
            foreach (var item in items)
            {
                // Identity is the listed (owner, id), before any original-resolution.
                var key = $"{item.Long("owner_id")}_{item.Long("id")}";
                if (!seen.Add(key)) continue;
                added++;
                if (map(item) is { } pl) all.Add(pl);
            }
            consumed += items.Count;
            if (!PageCursor.ShouldContinue(consumed, items.Count, added, pageSize, total, hardCap)) break;
            await delay(PageGap, ct).ConfigureAwait(false);
        }
        var complete = total == null || seen.Count >= total;
        return new PlaylistFetch(all, complete);
    }
}
