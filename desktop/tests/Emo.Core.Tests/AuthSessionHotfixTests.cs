using System.Net;
using Emo.Core.Storage;
using Emo.Core.Util;
using Emo.Core.Vk;

namespace Emo.Core.Tests;

/// <summary>
/// Hotfix regression suite: start with an old expired access_token and a live
/// exchange_token, fire parallel requests that all die with error 5 → exactly
/// one silent refresh round → the exchange material survives → the user stays
/// logged in. A network failure during refresh must NOT route to the login
/// screen; only a real authorization refusal may.
/// </summary>
public class AuthSessionHotfixTests
{
    private static readonly DeviceProfile Device = new("abcdef0123456789|00000000000000000000000000000000", "VKAndroidApp/test");

    private const string Error5 = "{\"error\":{\"error_code\":5,\"error_msg\":\"User authorization failed\"}}";
    private const string OkResponse = "{\"response\":1}";
    // auth.refreshTokens that returns a fresh access token but does NOT rotate
    // the exchange token (VK omits the field on some refreshes).
    private const string RefreshNoRotation =
        "{\"response\":{\"success\":[{\"user_id\":5,\"access_token\":\"fresh\"}],\"errors\":[]}}";
    // ...and one that rotates it.
    private const string RefreshWithRotation =
        "{\"response\":{\"success\":[{\"user_id\":5,\"access_token\":\"fresh\",\"exchange_token\":\"ex2\"}],\"errors\":[]}}";

    private static (VkApiClient Api, FakeHandler Handler, InMemorySessionStore Session) MakeBurst()
    {
        var session = new InMemorySessionStore();
        session.Update(s => { s.AccessToken = "old"; s.ExchangeToken = "ex1"; s.UserId = "5"; s.TokenCreatedAtMs = 1; });
        var handler = new FakeHandler((_, body) =>
        {
            var form = FakeHandler.ParseForm(body);
            return form["access_token"] == "old"
                ? FakeHandler.Json(Error5)
                : FakeHandler.Json(OkResponse);
        });
        var api = new VkApiClient(new HttpClient(handler), session, Device, NullLog.Instance) { Delay = NoDelay.Instance };
        return (api, handler, session);
    }

    // Hold every stale request until all five have reached the transport.
    // Otherwise synchronous fake responses can make Task.WhenAll run serially.
    private sealed class BurstHandler : HttpMessageHandler
    {
        private readonly TaskCompletionSource<bool> _allOldRequests = new(TaskCreationOptions.RunContinuationsAsynchronously);
        private int _oldRequests;
        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
        {
            var body = await request.Content!.ReadAsStringAsync(ct);
            var token = FakeHandler.ParseForm(body)["access_token"];
            if (token == "old")
            {
                if (Interlocked.Increment(ref _oldRequests) == 5) _allOldRequests.TrySetResult(true);
                await _allOldRequests.Task.WaitAsync(TimeSpan.FromSeconds(10), ct);
                return FakeHandler.Json(Error5);
            }
            return FakeHandler.Json(OkResponse);
        }
    }

    private static int RefreshCalls(FakeHandler handler) =>
        handler.Requests.Count(r => r.Request.RequestUri!.AbsolutePath.EndsWith("auth.refreshTokens"));

    [Theory]
    [InlineData("{\"response\":{\"success\":[{\"user_id\":5,\"access_token\":\"fresh\",\"exchange_token\":\"   \"}],\"errors\":[]}}", "ex1")]
    [InlineData(RefreshNoRotation, "ex1")]  // no rotation → the rotator must survive
    [InlineData(RefreshWithRotation, "ex2")] // rotation → the new rotator must be stored
    public async Task Parallel_error5_burst_single_flight_refresh_keeps_user_logged_in(string refreshJson, string expectedExchange)
    {
        var session = new InMemorySessionStore();
        session.Update(s => { s.AccessToken = "old"; s.ExchangeToken = "ex1"; s.UserId = "5"; s.TokenCreatedAtMs = 1; });
        var api = new VkApiClient(new HttpClient(new BurstHandler()), session, Device, NullLog.Instance) { Delay = NoDelay.Instance };
        var refreshHandler = new FakeHandler((_, _) => FakeHandler.Json(refreshJson));
        var refresher = new VkTokenRefresher(new HttpClient(refreshHandler), session, Device, NullLog.Instance);
        api.Refresher = refresher;

        var authRequired = 0;
        api.AuthRequired += () => Interlocked.Increment(ref authRequired);

        // Five startup-style parallel calls, all carrying the dead token.
        var results = await Task.WhenAll(Enumerable.Range(0, 5).Select(_ =>
            api.CallAsync("audio.get", new Dictionary<string, string>())));

        Assert.All(results, r => Assert.Equal(1, r.GetInt32()));
        // Single-flight: exactly one auth.refreshTokens round for the burst.
        Assert.Equal(1, RefreshCalls(refreshHandler));
        // Exchange material survived (kept or rotated, never wiped):
        Assert.Equal(expectedExchange, session.Current.ExchangeToken);
        // And the user is still in the account:
        Assert.Equal("fresh", session.Current.AccessToken);
        Assert.Equal("5", session.Current.UserId);
        Assert.Equal(0, authRequired);
    }

    [Theory]
    [InlineData(503)]
    [InlineData(429)]
    public async Task Refresh_server_error_is_transient_even_with_json_body(int status)
    {
        var session = new InMemorySessionStore();
        session.Update(s => { s.AccessToken = "old"; s.ExchangeToken = "ex1"; s.TokenCreatedAtMs = 1; });
        var handler = new FakeHandler((_, _) => new HttpResponseMessage((HttpStatusCode)status)
        {
            Content = new StringContent("{\"error\":{\"error_code\":5}}")
        });
        var refresher = new VkTokenRefresher(new HttpClient(handler), session, Device, NullLog.Instance);
        Assert.Equal(RefreshResult.TransientFailure, await refresher.RefreshAsync(default));
        Assert.Equal("ex1", session.Current.ExchangeToken);
    }

    [Fact]
    public async Task Transient_refresh_failure_keeps_session_and_does_not_kick_to_login()
    {
        var (api, _, session) = MakeBurst();
        // The refresh chain itself throws a transport error (e.g. timeout).
        var refresher = new ThrowingRefresher();
        api.Refresher = refresher;
        var authRequired = 0;
        api.AuthRequired += () => Interlocked.Increment(ref authRequired);

        // The call fails like a network error...
        await Assert.ThrowsAsync<IOException>(() => api.CallAsync("audio.get", new Dictionary<string, string>()));
        // ...but the user is NOT sent to the login screen and keeps the session.
        Assert.Equal(0, authRequired);
        Assert.True(session.Current.HasToken);
        Assert.Equal("ex1", session.Current.ExchangeToken);
        // TryCallAsync semantics: cached snapshot, no crash.
        Assert.Null(await api.TryCallAsync("playlists.get", new Dictionary<string, string>()));
        Assert.Equal(0, authRequired);
    }

    [Fact]
    public async Task Fatal_refresh_rejection_is_the_only_path_to_login()
    {
        var (api, _, session) = MakeBurst();
        api.Refresher = new FixedRefresher(RefreshResult.AuthRejected);
        var authRequired = 0;
        api.AuthRequired += () => Interlocked.Increment(ref authRequired);

        await Assert.ThrowsAsync<VkAuthRequiredException>(() => api.CallAsync("audio.get", new Dictionary<string, string>()));
        Assert.Equal(1, authRequired);
        // The session data itself is untouched — only the UI routes to login.
        Assert.True(session.Current.HasToken);
        Assert.Equal("ex1", session.Current.ExchangeToken);
    }

    [Fact]
    public void Form_body_travels_in_signed_sorted_order()
    {
        var session = new InMemorySessionStore();
        session.Update(s => { s.AccessToken = "tok"; s.UserId = "5"; });
        var handler = new FakeHandler((_, _) => FakeHandler.Json(OkResponse));
        var api = new VkApiClient(new HttpClient(handler), session, Device, NullLog.Instance);
        api.CallAsync("audio.get", new Dictionary<string, string> { ["owner_id"] = "1", ["count"] = "5" }).GetAwaiter().GetResult();

        var body = Assert.Single(handler.Requests).Body!;
        var keys = body.Split('&').Select(p => Uri.UnescapeDataString(p[..p.IndexOf('=')])).ToList();
        // Body order == the sorted order the sig was computed over.
        var sorted = keys.OrderBy(k => k, StringComparer.Ordinal).ToList();
        Assert.Equal(sorted, keys);
        // The signature verifies against what actually travelled.
        var form = FakeHandler.ParseForm(body);
        var unsigned = form.Where(kv => kv.Key != "sig").ToDictionary(kv => kv.Key, kv => kv.Value);
        Assert.Equal(VkSigner.Sign("audio.get", unsigned, VkConstants.ClientSecret), form["sig"]);
    }

    [Fact]
    public void Session_file_roundtrip_keeps_exchange_token()
    {
        // "Old valid session file": a blob written by a previous run must come
        // back with its exchange rotator intact — losing it demotes every later
        // refresh to the FCM-receipt path and ends at the login screen.
        var dir = Path.Combine(Path.GetTempPath(), "emo-session-test-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        try
        {
            var path = Path.Combine(dir, "session.bin");
            var store = new ProtectedSessionStore(path, new PassThroughProtector(), NullLog.Instance);
            store.Update(s => { s.AccessToken = "tok"; s.UserId = "5"; s.ExchangeToken = "ex1"; s.TokenCreatedAtMs = 42; });

            var reloaded = new ProtectedSessionStore(path, new PassThroughProtector(), NullLog.Instance);
            Assert.Equal("tok", reloaded.Current.AccessToken);
            Assert.Equal("5", reloaded.Current.UserId);
            Assert.Equal("ex1", reloaded.Current.ExchangeToken);
            Assert.Equal(42000, reloaded.Current.TokenCreatedAtMs);
        }
        finally
        {
            try { Directory.Delete(dir, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
        }
    }

    private sealed class FixedRefresher(RefreshResult outcome) : ITokenRefresher
    {
        public Task<RefreshResult> RefreshAsync(CancellationToken ct) => Task.FromResult(outcome);
    }

    private sealed class ThrowingRefresher : ITokenRefresher
    {
        public Task<RefreshResult> RefreshAsync(CancellationToken ct) =>
            throw new HttpRequestException("connection reset by peer");
    }
}
