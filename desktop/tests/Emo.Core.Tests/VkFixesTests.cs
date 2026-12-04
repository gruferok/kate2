using System.Net;
using System.Text.Json;
using Emo.Core.Models;
using Emo.Core.Util;
using Emo.Core.Vk;

namespace Emo.Core.Tests;

/// <summary>Regression tests for the audited VK-layer defects (paging completeness, timeouts, refresh races, retries, login).</summary>
public class VkFixesTests
{
    private static readonly DeviceProfile Device = new("abcdef0123456789|00000000000000000000000000000000", "VKAndroidApp/test");

    private static (VkApiClient Api, FakeHandler Handler, InMemorySessionStore Session) MakeApi(
        Func<HttpRequestMessage, Dictionary<string, string>, HttpResponseMessage> respond)
    {
        var session = new InMemorySessionStore();
        session.Update(s => { s.AccessToken = "old"; s.UserId = "1"; });
        var handler = new FakeHandler((req, body) => respond(req, FakeHandler.ParseForm(body)));
        var api = new VkApiClient(new HttpClient(handler), session, Device, NullLog.Instance) { Delay = NoDelay.Instance };
        return (api, handler, session);
    }

    private static Track T(string id) => new(id, "t" + id, "a", 1, null, "u");

    private static string AudioItem(int id) =>
        $"{{\"id\":{id},\"owner_id\":1,\"artist\":\"A\",\"title\":\"T{id}\",\"duration\":1,\"url\":\"u\"}}";

    /// <summary>audio.get that clamps each page to <paramref name="clamp"/> and reports <paramref name="total"/>.</summary>
    private static PageRequest FakeAudioGet(int total, int clamp) => (p, _) =>
    {
        var offset = int.Parse(p["offset"]);
        var n = Math.Max(0, Math.Min(Math.Min(int.Parse(p["count"]), clamp), total - offset));
        var items = string.Join(',', Enumerable.Range(offset, n).Select(AudioItem));
        return Task.FromResult<JsonElement?>(J.Response($"{{\"response\":{{\"count\":{total},\"items\":[{items}]}}}}"));
    };

    // ── 1. Audio sweep completeness ─────────────────────────────────────────

    [Theory]
    [InlineData(150, null, 200, true)]   // stopped below the cap: VK's own end signal
    [InlineData(200, 450, 200, false)]   // cap cut the list short
    [InlineData(200, null, 200, false)]  // cap hit, no total to prove nothing lay beyond
    [InlineData(200, 200, 200, true)]    // cap reached exactly at the total
    public void Sweep_complete_rules(int consumed, int? total, int cap, bool expected) =>
        Assert.Equal(expected, PageCursor.SweepComplete(consumed, total, cap));

    [Fact]
    public async Task Audio_sweep_capped_below_total_is_incomplete()
    {
        var fetch = await VkPaging.FetchAudioAsync(FakeAudioGet(total: 450, clamp: 100), new Dictionary<string, string>(),
            default, pageSize: 100, hardCap: 200, delay: NoDelay.Instance);
        Assert.Equal(200, fetch!.Items.Count);
        Assert.False(fetch.Complete);
    }

    [Fact]
    public async Task Audio_sweep_that_reaches_total_is_complete()
    {
        var fetch = await VkPaging.FetchAudioAsync(FakeAudioGet(total: 130, clamp: 100), new Dictionary<string, string>(),
            default, pageSize: 100, delay: NoDelay.Instance);
        Assert.Equal(130, fetch!.Items.Count);
        Assert.True(fetch.Complete);
    }

    [Fact]
    public void Incomplete_fetch_merges_fresh_first_and_keeps_the_unfetched_tail()
    {
        var existing = new[] { T("1_1"), T("1_2"), T("1_3"), T("1_4") };
        var partial = new AudioFetch(new List<Track> { T("1_9"), T("1_2") }, Complete: false);
        Assert.Equal(new[] { "1_9", "1_2", "1_1", "1_3", "1_4" }, partial.MergedWith(existing).Select(t => t.Id));

        // A complete sweep is authoritative: removals upstream really disappear.
        var complete = new AudioFetch(new List<Track> { T("1_9") }, Complete: true);
        Assert.Same(complete.Items, complete.MergedWith(existing));
    }

    // ── 2. Stalled body must time out ───────────────────────────────────────

    private sealed class StalledStream : Stream
    {
        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => false;
        public override long Length => throw new NotSupportedException();
        public override long Position { get => 0; set => throw new NotSupportedException(); }
        public override void Flush() { }
        public override int Read(byte[] buffer, int offset, int count) => throw new NotSupportedException();
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default)
        {
            await Task.Delay(Timeout.Infinite, ct);
            return 0;
        }

        public override Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken ct) =>
            ReadAsync(buffer.AsMemory(offset, count), ct).AsTask();
    }

    private static async Task<Exception> CompletesWithin(Task call)
    {
        // Guard so a regression fails the test instead of hanging the run.
        var winner = await Task.WhenAny(call, Task.Delay(TimeSpan.FromSeconds(10)));
        Assert.Same(call, winner);
        return await Assert.ThrowsAnyAsync<Exception>(() => call);
    }

    [Fact]
    public async Task Stalled_body_times_out_and_reads_are_retried()
    {
        var (api, handler, _) = MakeApi((_, _) => new HttpResponseMessage(HttpStatusCode.OK) { Content = new StreamContent(new StalledStream()) });
        api.RequestTimeout = TimeSpan.FromMilliseconds(50);
        var ex = await CompletesWithin(api.CallAsync("audio.get", new Dictionary<string, string>()));
        Assert.IsType<TimeoutException>(ex);
        Assert.Equal(3, handler.Requests.Count);
    }

    // ── 3. Refresh must not resurrect / clobber a replaced session ──────────

    private const string RefreshOk = "{\"response\":{\"success\":[{\"user_id\":5,\"access_token\":\"new\",\"exchange_token\":\"ex2\"}],\"errors\":[]}}";

    [Fact]
    public async Task Logout_during_refresh_is_not_undone()
    {
        var session = new InMemorySessionStore();
        session.Update(s => { s.AccessToken = "old"; s.ExchangeToken = "ex1"; s.UserId = "5"; });
        var handler = new FakeHandler((_, _) =>
        {
            session.Clear(); // the user logs out while auth.refreshTokens is in flight
            return FakeHandler.Json(RefreshOk);
        });
        var refresher = new VkTokenRefresher(new HttpClient(handler), session, Device, NullLog.Instance);
        Assert.Equal(RefreshResult.AuthRejected, await refresher.RefreshAsync(default));
        Assert.False(session.Current.HasToken);
        Assert.Null(session.Current.ExchangeToken);
        // No GCM fallback for a session that's gone.
        Assert.Single(handler.Requests);
    }

    [Fact]
    public async Task New_login_during_refresh_is_kept()
    {
        var session = new InMemorySessionStore();
        session.Update(s => { s.AccessToken = "old"; s.ExchangeToken = "ex1"; s.UserId = "5"; });
        var handler = new FakeHandler((_, _) =>
        {
            session.Update(s => { s.AccessToken = "other"; s.ExchangeToken = "exOther"; s.UserId = "9"; });
            return FakeHandler.Json(RefreshOk);
        });
        var refresher = new VkTokenRefresher(new HttpClient(handler), session, Device, NullLog.Instance);
        // Success: callers should simply retry with the new login's token.
        Assert.Equal(RefreshResult.Success, await refresher.RefreshAsync(default));
        Assert.Equal(("other", "exOther", "9"), (session.Current.AccessToken, session.Current.ExchangeToken, session.Current.UserId));
    }

    // ── 4. One failed refresh per dead token ────────────────────────────────

    private sealed class CountingRefresher(ISessionStore session, RefreshResult outcome) : ITokenRefresher
    {
        public int Calls;
        public Task<RefreshResult> RefreshAsync(CancellationToken ct)
        {
            Interlocked.Increment(ref Calls);
            if (outcome == RefreshResult.Success) session.Update(s => s.AccessToken = "fresh");
            return Task.FromResult(outcome);
        }
    }

    [Fact]
    public async Task Failed_refresh_is_not_rerun_for_the_same_dead_token()
    {
        var (api, _, session) = MakeApi((_, form) => form["access_token"] == "fresh"
            ? FakeHandler.Json("{\"response\":1}")
            : FakeHandler.Json("{\"error\":{\"error_code\":5,\"error_msg\":\"x\"}}"));
        var refresher = new CountingRefresher(session, RefreshResult.AuthRejected);
        api.Refresher = refresher;
        await Assert.ThrowsAsync<VkAuthRequiredException>(() => api.CallAsync("users.get", new Dictionary<string, string>()));
        await Assert.ThrowsAsync<VkAuthRequiredException>(() => api.CallAsync("audio.get", new Dictionary<string, string>()));
        Assert.Equal(1, refresher.Calls);

        // A different token (e.g. after re-login) gets its own attempt.
        session.Update(s => s.AccessToken = "relogin");
        await Assert.ThrowsAsync<VkAuthRequiredException>(() => api.CallAsync("audio.get", new Dictionary<string, string>()));
        Assert.Equal(2, refresher.Calls);
    }

    // ── 5. Login replaces the whole session ─────────────────────────────────

    [Fact]
    public void Login_without_exchange_token_drops_previous_accounts_refresh_material()
    {
        var session = new InMemorySessionStore();
        session.Update(s =>
        {
            s.AccessToken = "prev";
            s.UserId = "1";
            s.ExchangeToken = "prevEx";
            s.GcmAid = "aid";
            s.GcmSecurityToken = "sec";
            s.GcmReceipt = "rcpt";
            s.GcmReceiptCreatedAtMs = 123;
            s.UserName = "Прошлый Аккаунт";
        });
        var auth = new VkAuthClient(new HttpClient(), session, Device, NullLog.Instance);
        Assert.IsType<LoginOutcome.Success>(auth.ParseResponse("{\"access_token\":\"tok2\",\"user_id\":2,\"expires_in\":0}"));
        var s = session.Current;
        Assert.Equal(("tok2", "2"), (s.AccessToken, s.UserId));
        Assert.Null(s.ExchangeToken);
        Assert.Null(s.GcmAid);
        Assert.Null(s.GcmSecurityToken);
        Assert.Null(s.GcmReceipt);
        Assert.Equal(0, s.GcmReceiptCreatedAtMs);
        Assert.Null(s.UserName);
    }

    // ── 6. Writes are not replayed after they may have been applied ─────────

    [Fact]
    public async Task Write_is_not_retried_after_5xx()
    {
        var (api, handler, _) = MakeApi((_, _) => new HttpResponseMessage(HttpStatusCode.BadGateway));
        await Assert.ThrowsAnyAsync<IOException>(() => api.CallAsync("audio.createPlaylist", new Dictionary<string, string> { ["title"] = "x" }));
        Assert.Single(handler.Requests);
    }

    [Fact]
    public async Task Write_is_not_retried_after_timeout()
    {
        var (api, handler, _) = MakeApi((_, _) => new HttpResponseMessage(HttpStatusCode.OK) { Content = new StreamContent(new StalledStream()) });
        api.RequestTimeout = TimeSpan.FromMilliseconds(50);
        Assert.IsType<TimeoutException>(await CompletesWithin(api.CallAsync("audio.add", new Dictionary<string, string>())));
        Assert.Single(handler.Requests);
    }

    [Fact]
    public async Task Write_is_retried_on_connect_failure_and_error_6()
    {
        var calls = 0;
        var (api, handler, _) = MakeApi((_, _) =>
        {
            calls++;
            return calls switch
            {
                1 => throw new HttpRequestException(HttpRequestError.ConnectionError, "refused"),
                2 => FakeHandler.Json("{\"error\":{\"error_code\":6,\"error_msg\":\"Too many requests per second\"}}"),
                _ => FakeHandler.Json("{\"response\":1}")
            };
        });
        var r = await api.CallAsync("audio.add", new Dictionary<string, string>());
        Assert.Equal(1, r.GetInt32());
        Assert.Equal(3, handler.Requests.Count);
    }

    [Fact]
    public void Only_connection_phase_errors_count_as_never_sent()
    {
        Assert.True(VkApiClient.NeverReachedServer(new HttpRequestException(HttpRequestError.ConnectionError, "x")));
        Assert.True(VkApiClient.NeverReachedServer(new HttpRequestException(HttpRequestError.NameResolutionError, "x")));
        Assert.False(VkApiClient.NeverReachedServer(new HttpRequestException(HttpRequestError.ResponseEnded, "x")));
        Assert.False(VkApiClient.NeverReachedServer(new HttpRequestException("x")));
        Assert.False(VkApiClient.NeverReachedServer(new TimeoutException()));
    }

    // ── 7. friends.get is paged ─────────────────────────────────────────────

    [Fact]
    public async Task Friends_are_fetched_across_pages()
    {
        const int total = 1_200;
        var offsets = new List<int>();
        var (api, _, session) = MakeApi((_, form) =>
        {
            var offset = int.Parse(form["offset"]);
            offsets.Add(offset);
            // Clamp below the requested count: the offset must follow what came back.
            var n = Math.Max(0, Math.Min(Math.Min(int.Parse(form["count"]), 400), total - offset));
            var items = string.Join(',', Enumerable.Range(offset + 1, n)
                .Select(i => $"{{\"id\":{i},\"first_name\":\"F{i}\",\"last_name\":\"L\"}}"));
            return FakeHandler.Json($"{{\"response\":{{\"count\":{total},\"items\":[{items}]}}}}");
        });
        var svc = new VkMusicService(api, session, NullLog.Instance);
        var friends = await svc.GetFriendsAsync();
        Assert.Equal(total, friends!.Count);
        Assert.Equal(new[] { 0, 400, 800 }, offsets);
        Assert.Equal(total, friends.Select(f => f.Id).Distinct().Count());
    }

    [Fact]
    public async Task Friends_paging_stops_when_vk_ignores_offset()
    {
        var calls = 0;
        var (api, _, session) = MakeApi((_, _) =>
        {
            calls++;
            var items = string.Join(',', Enumerable.Range(1, 500).Select(i => $"{{\"id\":{i},\"first_name\":\"F\",\"last_name\":\"L\"}}"));
            return FakeHandler.Json($"{{\"response\":{{\"count\":5000,\"items\":[{items}]}}}}");
        });
        var svc = new VkMusicService(api, session, NullLog.Instance);
        var friends = await svc.GetFriendsAsync();
        Assert.Equal(500, friends!.Count);
        Assert.Equal(2, calls);
    }

    // ── 8. Wrong 2FA code is reported as such ───────────────────────────────

    [Theory]
    [InlineData("otp_format_is_incorrect", "Неверный или просроченный код подтверждения")]
    [InlineData("wrong_otp", "Неверный или просроченный код подтверждения")]
    [InlineData("code_is_incorrect", "Неверный или просроченный код подтверждения")]
    [InlineData("username_or_password_is_incorrect", "Неверный логин или пароль")]
    public void Login_error_types_map_to_the_right_message(string errorType, string expected)
    {
        var auth = new VkAuthClient(new HttpClient(), new InMemorySessionStore(), Device, NullLog.Instance);
        var r = Assert.IsType<LoginOutcome.WrongCredentials>(auth.ParseResponse(
            $"{{\"error\":\"invalid_request\",\"error_type\":\"{errorType}\",\"error_description\":\"x\"}}"));
        Assert.Equal(expected, r.Message);
    }
}
