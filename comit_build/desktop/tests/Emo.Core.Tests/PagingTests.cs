using System.Text;
using System.Text.Json;
using Emo.Core.Vk;

namespace Emo.Core.Tests;

/// <summary>Port of PageCursorTest.kt — regression tests for both truncation bugs.</summary>
public class PageCursorTests
{
    private static bool Cont(int consumed, int received, int? added = null, int pageSize = 100, int? total = null, int hardCap = 2_000) =>
        PageCursor.ShouldContinue(consumed, received, added ?? received, pageSize, total, hardCap);

    [Fact] public void Full_page_with_more_remaining_keeps_going() => Assert.True(Cont(100, 100, total: 250));

    [Fact]
    public void Short_page_keeps_going_while_total_says_more() =>
        // VK clamped to 100 while we asked for 200: the old rule dropped everything after page 1.
        Assert.True(Cont(100, 100, pageSize: 200, total: 250));

    [Fact] public void Stops_once_total_reached() => Assert.False(Cont(250, 50, total: 250));
    [Fact] public void Stops_when_total_overshot() => Assert.False(Cont(260, 60, total: 250));
    [Fact] public void Without_total_short_page_is_the_end() => Assert.False(Cont(40, 40));
    [Fact] public void Without_total_full_page_keeps_going() => Assert.True(Cont(100, 100));
    [Fact] public void Empty_page_stops_even_when_total_claims_more() => Assert.False(Cont(180, 0, total: 250));
    [Fact] public void Page_of_pure_duplicates_stops() => Assert.False(Cont(200, 100, added: 0, total: 250));
    [Fact] public void Hard_cap_wins_over_total() => Assert.False(Cont(2_000, 100, total: 10_000, hardCap: 2_000));
    [Fact] public void Single_page_list_stops() => Assert.False(Cont(7, 7, total: 7));
}

public class VkPagingTests
{
    private static string AudioItem(int owner, int id, string? url = "https://x/a.mp3") =>
        $"{{\"id\":{id},\"owner_id\":{owner},\"artist\":\"A{id}\",\"title\":\"T{id}\",\"duration\":180{(url == null ? "" : $",\"url\":\"{url}\"")}}}";

    /// <summary>
    /// A fake audio.get that behaves like VK: clamps `count` to <paramref name="clamp"/>
    /// and reports the real total.
    /// </summary>
    private static (PageRequest Request, List<int> Offsets) FakeAudioGet(int total, int clamp, int? failAtOffset = null)
    {
        var offsets = new List<int>();
        PageRequest req = (p, _) =>
        {
            var offset = int.Parse(p["offset"]);
            var count = Math.Min(int.Parse(p["count"]), clamp);
            offsets.Add(offset);
            if (failAtOffset == offset) return Task.FromResult<JsonElement?>(null);
            var sb = new StringBuilder("{\"response\":{\"count\":").Append(total).Append(",\"items\":[");
            var n = Math.Max(0, Math.Min(count, total - offset));
            for (var i = 0; i < n; i++)
            {
                if (i > 0) sb.Append(',');
                // Every 10th track is region-blocked (no url) — must be kept.
                sb.Append(AudioItem(1, offset + i, (offset + i) % 10 == 0 ? null : "https://x/a.mp3"));
            }
            sb.Append("]}}");
            return Task.FromResult<JsonElement?>(J.Response(sb.ToString()));
        };
        return (req, offsets);
    }

    [Fact]
    public async Task Fetches_everything_when_vk_clamps_pages()
    {
        var (req, offsets) = FakeAudioGet(total: 450, clamp: 100);
        var fetch = await VkPaging.FetchAudioAsync(req, new Dictionary<string, string> { ["owner_id"] = "1" }, default, pageSize: 200, delay: NoDelay.Instance);
        Assert.NotNull(fetch);
        Assert.True(fetch!.Complete);
        var all = fetch.Items;
        Assert.Equal(450, all!.Count);
        // Offset advanced by RECEIVED count, never by the requested 200.
        Assert.Equal(new[] { 0, 100, 200, 300, 400 }, offsets);
        Assert.Equal(all.Select(t => t.Id).Distinct().Count(), all.Count);
        Assert.Contains(all, t => t.IsUnavailable);
    }

    [Fact]
    public async Task First_page_failure_returns_null_so_cache_is_kept()
    {
        var (req, _) = FakeAudioGet(total: 450, clamp: 200, failAtOffset: 0);
        Assert.Null(await VkPaging.FetchAudioAsync(req, new Dictionary<string, string>(), default, delay: NoDelay.Instance));
    }

    [Fact]
    public async Task Later_page_failure_returns_partial_list()
    {
        var (req, _) = FakeAudioGet(total: 450, clamp: 200, failAtOffset: 200);
        var fetch = await VkPaging.FetchAudioAsync(req, new Dictionary<string, string>(), default, delay: NoDelay.Instance);
        Assert.Equal(200, fetch!.Items.Count);
        Assert.False(fetch.Complete);
    }

    [Fact]
    public async Task Playlist_sweep_stops_when_server_ignores_offset()
    {
        var calls = 0;
        PageRequest req = (_, _) =>
        {
            calls++;
            // Always the same page regardless of offset, with a total claiming more.
            var json = "{\"response\":{\"count\":500,\"items\":[" +
                       string.Join(',', Enumerable.Range(1, 100).Select(i => $"{{\"id\":{i},\"owner_id\":5,\"title\":\"P{i}\"}}")) +
                       "]}}";
            return Task.FromResult<JsonElement?>(J.Response(json));
        };
        var fetch = await VkPaging.FetchPlaylistsAsync(req, new Dictionary<string, string>(), VkCatalogParser.OwnPlaylist, default, delay: NoDelay.Instance);
        Assert.Equal(2, calls);
        Assert.Equal(100, fetch!.Items.Count);
        Assert.False(fetch.Complete);
    }

    [Fact]
    public async Task Playlist_sweep_complete_when_total_reached()
    {
        PageRequest req = (p, _) =>
        {
            var offset = int.Parse(p["offset"]);
            var n = Math.Min(100, 130 - offset);
            var json = "{\"response\":{\"count\":130,\"items\":[" +
                       string.Join(',', Enumerable.Range(offset, n).Select(i => $"{{\"id\":{i},\"owner_id\":5,\"title\":\"P{i}\"}}")) +
                       "]}}";
            return Task.FromResult<JsonElement?>(J.Response(json));
        };
        var fetch = await VkPaging.FetchPlaylistsAsync(req, new Dictionary<string, string>(), VkCatalogParser.OwnPlaylist, default, delay: NoDelay.Instance);
        Assert.Equal(130, fetch!.Items.Count);
        Assert.True(fetch.Complete);
    }
}
