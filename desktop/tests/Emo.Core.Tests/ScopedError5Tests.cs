using Emo.Core.Util;
using Emo.Core.Vk;

namespace Emo.Core.Tests;

/// <summary>
/// Priority-0 regressions ("old version logs in, the new one kicks to the
/// login screen"): VK answers error 5 PER METHOD. A token alive for users.get /
/// audio.get must not lose its session because one specific method answered
/// error 5 and the silent refresh had nowhere to go (old sessions have no
/// exchange rotator and may be past the receipt window). The right to route to
/// the login screen is earned only by a token that a BASE method also rejects.
/// The session file on disk is never touched by any of this (Logout only).
/// </summary>
public class ScopedError5Tests
{
    private static readonly DeviceProfile Device = new("abcdef0123456789|00000000000000000000000000000000", "VKAndroidApp/test");

    private const string Error5 = "{\"error\":{\"error_code\":5,\"error_msg\":\"User authorization failed\"}}";
    private const string OkResponse = "{\"response\":1}";

    private sealed class FixedRefresher(RefreshResult outcome) : ITokenRefresher
    {
        public int Calls;
        public Task<RefreshResult> RefreshAsync(CancellationToken ct)
        {
            Interlocked.Increment(ref Calls);
            return Task.FromResult(outcome);
        }
    }

    private static (VkApiClient Api, InMemorySessionStore Session) Make(Func<HttpRequestMessage, string?, HttpResponseMessage> respond, ITokenRefresher refresher)
    {
        var session = new InMemorySessionStore();
        session.Update(s => { s.AccessToken = "old"; s.UserId = "5"; s.ExchangeToken = "ex1"; s.TokenCreatedAtMs = 1; });
        var api = new VkApiClient(new HttpClient(new FakeHandler(respond)), session, Device, NullLog.Instance) { Delay = NoDelay.Instance };
        api.Refresher = refresher;
        return (api, session);
    }

    private static bool IsMethod(HttpRequestMessage req, string method) =>
        req.RequestUri!.AbsolutePath.EndsWith("/" + method, StringComparison.Ordinal);

    [Fact]
    public async Task Method_scoped_error5_with_unrefreshable_session_does_not_kick()
    {
        // users.get works with the same token; only catalog.getAudio answers
        // error 5 (no access for this token kind). The refresh has nowhere to
        // go (AuthRejected, e.g. old session without a rotator).
        var (api, session) = Make(
            (req, _) => IsMethod(req, "users.get")
                ? FakeHandler.Json(OkResponse)
                : FakeHandler.Json(Error5),
            new FixedRefresher(RefreshResult.AuthRejected));
        var authRequired = 0;
        api.AuthRequired += () => Interlocked.Increment(ref authRequired);

        // The broken method surfaces its error 5...
        var ex = await Assert.ThrowsAsync<VkTokenInvalidException>(
            () => api.CallAsync("catalog.getAudio", new Dictionary<string, string>()));
        Assert.Equal(5, ex.Code);
        // ...but the user is NOT sent to the login screen and keeps the session.
        Assert.Equal(0, authRequired);
        Assert.True(session.Current.HasToken);
        Assert.Equal("ex1", session.Current.ExchangeToken);
    }

    [Fact]
    public async Task Method_scoped_error5_after_a_successful_refresh_does_not_kick()
    {
        // The refresh rotates the token, the method keeps answering error 5
        // (it rejects the token kind, not the freshness) — still method-scoped.
        var session = new InMemorySessionStore();
        session.Update(s => { s.AccessToken = "old"; s.UserId = "5"; s.ExchangeToken = "ex1"; s.TokenCreatedAtMs = 1; });
        var refresher = new RotatingRefresher(session);
        var api = new VkApiClient(new HttpClient(new FakeHandler(
            (req, _) => IsMethod(req, "users.get")
                ? FakeHandler.Json(OkResponse)
                : FakeHandler.Json(Error5))), session, Device, NullLog.Instance) { Delay = NoDelay.Instance };
        api.Refresher = refresher;
        var authRequired = 0;
        api.AuthRequired += () => Interlocked.Increment(ref authRequired);

        await Assert.ThrowsAsync<VkTokenInvalidException>(
            () => api.CallAsync("catalog.getSections", new Dictionary<string, string>()));
        Assert.Equal(0, authRequired);
        Assert.Equal("fresh", session.Current.AccessToken); // the rotation survived
        Assert.Equal(1, refresher.Calls);
    }

    [Fact]
    public async Task Dead_token_still_kicks_when_the_base_method_fails_too()
    {
        var (api, session) = Make(
            (_, _) => FakeHandler.Json(Error5), // every method rejects it
            new FixedRefresher(RefreshResult.AuthRejected));
        var authRequired = 0;
        api.AuthRequired += () => Interlocked.Increment(ref authRequired);

        await Assert.ThrowsAsync<VkAuthRequiredException>(
            () => api.CallAsync("audio.get", new Dictionary<string, string>()));
        Assert.Equal(1, authRequired);
        // Still no session wipe: only explicit Logout clears the file.
        Assert.True(session.Current.HasToken);
    }

    [Fact]
    public async Task Liveness_probe_network_failure_keeps_the_session()
    {
        // The probe cannot reach VK at all: that is NOT proof the token died,
        // so no kick — the method's own error 5 surfaces instead.
        var (api, _) = Make(
            (req, _) => IsMethod(req, "users.get")
                ? throw new HttpRequestException("connection reset")
                : FakeHandler.Json(Error5),
            new FixedRefresher(RefreshResult.AuthRejected));
        var authRequired = 0;
        api.AuthRequired += () => Interlocked.Increment(ref authRequired);

        await Assert.ThrowsAsync<VkTokenInvalidException>(
            () => api.CallAsync("audio.get", new Dictionary<string, string>()));
        Assert.Equal(0, authRequired);
    }

    [Fact]
    public async Task TryCallAsync_on_a_broken_method_returns_null_without_kicking()
    {
        // Startup loaders (recommendations, catalog) use TryCallAsync: a
        // method-scoped error 5 there must degrade to "no data", not logout.
        var (api, _) = Make(
            (req, _) => IsMethod(req, "users.get")
                ? FakeHandler.Json(OkResponse)
                : FakeHandler.Json(Error5),
            new FixedRefresher(RefreshResult.AuthRejected));
        var authRequired = 0;
        api.AuthRequired += () => Interlocked.Increment(ref authRequired);

        Assert.Null(await api.TryCallAsync("catalog.getAudio", new Dictionary<string, string>()));
        Assert.Equal(0, authRequired);
    }

    [Fact]
    public async Task Concurrent_error5_with_dead_token_coalesces_liveness_probe_and_auth_required()
    {
        var usersGetCalls = 0;
        var (api, _) = Make(
            (req, _) =>
            {
                if (IsMethod(req, "users.get")) Interlocked.Increment(ref usersGetCalls);
                return FakeHandler.Json(Error5);
            },
            new FixedRefresher(RefreshResult.AuthRejected));
        var authRequired = 0;
        api.AuthRequired += () => Interlocked.Increment(ref authRequired);

        var tasks = Enumerable.Range(0, 6)
            .Select(_ => Assert.ThrowsAsync<VkAuthRequiredException>(
                () => api.CallAsync("audio.get", new Dictionary<string, string>())))
            .ToArray();
        await Task.WhenAll(tasks);

        Assert.Equal(1, usersGetCalls);
        Assert.Equal(1, authRequired);
    }

    private sealed class RotatingRefresher(InMemorySessionStore session) : ITokenRefresher
    {
        public int Calls;
        public Task<RefreshResult> RefreshAsync(CancellationToken ct)
        {
            Interlocked.Increment(ref Calls);
            session.Update(s => s.AccessToken = "fresh");
            return Task.FromResult(RefreshResult.Success);
        }
    }
}
