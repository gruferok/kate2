using System.Net;
using Emo.Core.Models;
using Emo.Core.Util;
using Emo.Core.Vk;

namespace Emo.Core.Tests;

public class VkApiClientTests
{
    private static readonly DeviceProfile Device = new("abcdef0123456789|00000000000000000000000000000000", "VKAndroidApp/test");

    private sealed class FakeRefresher(ISessionStore session, RefreshResult outcome) : ITokenRefresher
    {
        public int Calls;
        public Task<RefreshResult> RefreshAsync(CancellationToken ct)
        {
            Calls++;
            if (outcome == RefreshResult.Success) session.Update(s => s.AccessToken = "fresh");
            return Task.FromResult(outcome);
        }
    }

    private static (VkApiClient Api, FakeHandler Handler, InMemorySessionStore Session) Make(Func<HttpRequestMessage, Dictionary<string, string>, HttpResponseMessage> respond)
    {
        var session = new InMemorySessionStore();
        session.Update(s => { s.AccessToken = "old"; s.UserId = "1"; });
        var handler = new FakeHandler((req, body) => respond(req, FakeHandler.ParseForm(body)));
        var api = new VkApiClient(new HttpClient(handler), session, Device, NullLog.Instance) { Delay = NoDelay.Instance };
        return (api, handler, session);
    }

    [Fact]
    public async Task Posts_signed_form_and_keeps_token_out_of_url()
    {
        var (api, handler, _) = Make((_, _) => FakeHandler.Json("{\"response\":{\"count\":0,\"items\":[]}}"));
        await api.CallAsync("audio.get", new Dictionary<string, string> { ["owner_id"] = "1" });
        var (req, body) = Assert.Single(handler.Requests);
        Assert.Equal(HttpMethod.Post, req.Method);
        Assert.Equal("https://api.vk.com/method/audio.get", req.RequestUri!.ToString());
        Assert.DoesNotContain("old", req.RequestUri.Query);
        var form = FakeHandler.ParseForm(body);
        Assert.Equal("old", form["access_token"]);
        Assert.Equal(32, form["sig"].Length);
        Assert.Equal("new", req.Headers.GetValues("X-VK-Android-Client").Single());
        Assert.Equal(Device.UserAgent, req.Headers.UserAgent.ToString());
        // Recompute the signature from what was actually sent.
        var sent = form.Where(kv => kv.Key != "sig").ToDictionary(kv => kv.Key, kv => kv.Value);
        Assert.Equal(VkSigner.Sign("audio.get", sent, VkConstants.ClientSecret), form["sig"]);
    }

    [Fact]
    public async Task Token_invalid_triggers_refresh_then_retries_with_new_token()
    {
        var tokens = new List<string>();
        var (api, _, session) = Make((_, form) =>
        {
            tokens.Add(form["access_token"]);
            return form["access_token"] == "old"
                ? FakeHandler.Json("{\"error\":{\"error_code\":5,\"error_msg\":\"User authorization failed\"}}")
                : FakeHandler.Json("{\"response\":1}");
        });
        var refresher = new FakeRefresher(session, RefreshResult.Success);
        api.Refresher = refresher;
        var r = await api.CallAsync("audio.add", new Dictionary<string, string>());
        Assert.Equal(1, r.GetInt32());
        Assert.Equal(new[] { "old", "fresh" }, tokens);
        Assert.Equal(1, refresher.Calls);
    }

    [Fact]
    public async Task Failed_refresh_raises_auth_required()
    {
        var (api, _, session) = Make((_, _) => FakeHandler.Json("{\"error\":{\"error_code\":5,\"error_msg\":\"x\"}}"));
        api.Refresher = new FakeRefresher(session, RefreshResult.AuthRejected);
        var raised = 0;
        api.AuthRequired += () => raised++;
        await Assert.ThrowsAsync<VkAuthRequiredException>(() => api.CallAsync("users.get", new Dictionary<string, string>()));
        Assert.Equal(1, raised);
        Assert.Null(await api.TryCallAsync("users.get", new Dictionary<string, string>()));
    }

    [Fact]
    public async Task Transient_errors_are_retried_but_vk_errors_are_not()
    {
        var calls = 0;
        var (api, _, _) = Make((_, _) =>
        {
            calls++;
            return calls switch
            {
                1 => new HttpResponseMessage(HttpStatusCode.BadGateway),
                2 => FakeHandler.Json("{\"error\":{\"error_code\":6,\"error_msg\":\"Too many requests per second\"}}"),
                _ => FakeHandler.Json("{\"response\":[]}")
            };
        });
        await api.CallAsync("audio.get", new Dictionary<string, string>());
        Assert.Equal(3, calls);

        var denied = 0;
        var (api2, _, _) = Make((_, _) => { denied++; return FakeHandler.Json("{\"error\":{\"error_code\":15,\"error_msg\":\"Access denied\"}}"); });
        var ex = await Assert.ThrowsAsync<VkApiException>(() => api2.CallAsync("audio.getPlaylists", new Dictionary<string, string>()));
        Assert.Equal(15, ex.Code);
        Assert.Equal(1, denied);
    }

    [Fact]
    public async Task Captcha_is_solved_interactively_and_replayed()
    {
        var (api, _, _) = Make((_, form) => form.ContainsKey("captcha_key")
            ? FakeHandler.Json("{\"response\":{\"count\":0,\"items\":[]}}")
            : FakeHandler.Json("{\"error\":{\"error_code\":14,\"error_msg\":\"Captcha needed\",\"captcha_sid\":\"123\",\"captcha_img\":\"https://api.vk.com/captcha.php?sid=123\"}}"));
        string? shown = null;
        api.CaptchaSolver = (img, _) => { shown = img; return Task.FromResult<string?>("abc12"); };
        await api.CallAsync("audio.search", new Dictionary<string, string> { ["q"] = "x" });
        Assert.Equal("https://api.vk.com/captcha.php?sid=123", shown);
    }

    [Fact]
    public async Task Music_service_maps_add_already_present_to_success_and_skips_non_vk_ids()
    {
        var (api, handler, session) = Make((_, _) => FakeHandler.Json("{\"error\":{\"error_code\":15,\"error_msg\":\"already\"}}"));
        var svc = new VkMusicService(api, session, NullLog.Instance);
        Assert.True(await svc.AddToMyMusicAsync(new Track("-5_7", "t", "a", 1, null, "u")));
        var form = FakeHandler.ParseForm(handler.Requests.Single().Body);
        Assert.Equal(("-5", "7"), (form["owner_id"], form["audio_id"]));
        Assert.False(await svc.AddToMyMusicAsync(new Track("local:x", "t", "a", 1, null, "u")));
        Assert.Single(handler.Requests);
    }

    [Fact]
    public async Task Search_uses_catalog_then_section_for_vk_order()
    {
        var methods = new List<string>();
        var (api, _, session) = Make((req, form) =>
        {
            var m = req.RequestUri!.AbsolutePath.Split('/').Last();
            methods.Add(m);
            return m switch
            {
                "catalog.getAudioSearch" => FakeHandler.Json("""
                    {"response":{"catalog":{"default_section":"s","sections":[{"id":"s","blocks":[
                      {"layout":{"name":"header","title":"Треки"},"buttons":[{"section_id":"more1"}]},
                      {"audios_ids":["1_1"]},
                      {"artists_ids":["ar"]}]}]},
                     "audios":[{"id":1,"owner_id":1,"artist":"A","title":"Preview","url":"u"}],
                     "artists":[{"id":"ar","name":"Artist"}]}}
                    """),
                "catalog.getSection" => FakeHandler.Json("""
                    {"response":{"section":{"id":"more1","next_from":"p2","blocks":[{"audios_ids":["1_1","1_2","1_3"]}]},
                     "audios":[{"id":1,"owner_id":1,"url":"u"},{"id":2,"owner_id":1,"url":"u"},{"id":3,"owner_id":1,"url":""}]}}
                    """),
                _ => FakeHandler.Json("{\"response\":{\"count\":0,\"items\":[]}}")
            };
        });
        var svc = new VkMusicService(api, session, NullLog.Instance);
        var bundle = await svc.SearchAllAsync("zemfira", TrackSearchSort.Vk, performerOnly: false);
        Assert.Equal(new[] { "catalog.getAudioSearch", "catalog.getSection" }, methods);
        // Region-blocked row dropped from search, as on mobile.
        Assert.Equal(new[] { "1_1", "1_2" }, bundle.Tracks.Tracks.Select(t => t.Id));
        Assert.Equal(new SearchCursor.Catalog("more1", "p2"), bundle.Tracks.Next);
        Assert.Equal("Artist", Assert.Single(bundle.Artists).Name);

        methods.Clear();
        var popular = await svc.SearchAllAsync("zemfira", TrackSearchSort.Popular, performerOnly: true);
        Assert.Equal(new[] { "catalog.getAudioSearch", "audio.search" }, methods);
        Assert.Empty(popular.Tracks.Tracks);
    }

    [Fact]
    public async Task Audio_search_sends_sort_and_performer_only()
    {
        Dictionary<string, string>? sent = null;
        var (api, _, session) = Make((req, form) =>
        {
            if (req.RequestUri!.AbsolutePath.EndsWith("audio.search")) sent = form;
            return FakeHandler.Json("{\"response\":{\"count\":150,\"items\":[{\"id\":1,\"owner_id\":1,\"url\":\"u\"}]}}");
        });
        var svc = new VkMusicService(api, session, NullLog.Instance);
        var page = await svc.SearchTracksMoreAsync("x", TrackSearchSort.Duration, true, new SearchCursor.Offset(100));
        Assert.Equal("1", sent!["sort"]);
        Assert.Equal("1", sent["performer_only"]);
        Assert.Equal("100", sent["offset"]);
        // Advanced by the one item VK returned, not by the page size.
        Assert.Equal(new SearchCursor.Offset(101), page.Next);
    }
}

public class VkAuthClientTests
{
    private static (VkAuthClient Auth, InMemorySessionStore Session) Make()
    {
        var session = new InMemorySessionStore();
        return (new VkAuthClient(new HttpClient(), session, new DeviceProfile("dev", "ua"), NullLog.Instance), session);
    }

    [Fact]
    public void Success_stores_token_and_exchange_token()
    {
        var (auth, session) = Make();
        var r = auth.ParseResponse("{\"access_token\":\"vk1.a.tok\",\"user_id\":777,\"expires_in\":0,\"webview_refresh_token\":\"wrt\"}");
        var ok = Assert.IsType<LoginOutcome.Success>(r);
        Assert.Equal(777, ok.UserId);
        Assert.Equal("vk1.a.tok", session.Current.AccessToken);
        Assert.Equal("777", session.Current.UserId);
        Assert.Equal("wrt", session.Current.ExchangeToken);
        Assert.True(session.Current.TokenCreatedAtMs > 0);
    }

    [Theory]
    [InlineData(null, "old-exchange")]
    [InlineData("", "old-exchange")]
    [InlineData("   ", "old-exchange")]
    [InlineData("new-exchange", "new-exchange")]
    public void Same_account_login_preserves_or_rotates_exchange(string? incoming, string expected)
    {
        var (auth, session) = Make();
        session.Update(s => { s.UserId = "777"; s.ExchangeToken = "old-exchange"; });
        var field = incoming == null ? "" : ",\"exchange_token\":\"" + incoming + "\"";
        Assert.IsType<LoginOutcome.Success>(auth.ParseResponse("{\"access_token\":\"new\",\"user_id\":777" + field + "}"));
        Assert.Equal(expected, session.Current.ExchangeToken);
    }

    [Theory]
    [InlineData(778)]
    [InlineData(0)]
    public void Different_or_unknown_account_does_not_inherit_exchange(long userId)
    {
        var (auth, session) = Make();
        session.Update(s => { s.UserId = "777"; s.ExchangeToken = "old-exchange"; });
        Assert.IsType<LoginOutcome.Success>(auth.ParseResponse($"{{\"access_token\":\"new\",\"user_id\":{userId}}}"));
        Assert.Null(session.Current.ExchangeToken);
    }

    [Fact]
    public void Two_factor_and_captcha_and_bad_password()
    {
        var (auth, _) = Make();
        var code = Assert.IsType<LoginOutcome.NeedCode>(auth.ParseResponse(
            "{\"error\":\"need_validation\",\"validation_type\":\"2fa_sms\",\"validation_sid\":\"vs\",\"phone_mask\":\"+7 *** ** 12\"}"));
        Assert.Equal(("vs", "+7 *** ** 12", "2fa_sms"), (code.ValidationSid, code.PhoneMask, code.ValidationType));

        var cap = Assert.IsType<LoginOutcome.NeedCaptcha>(auth.ParseResponse(
            "{\"error\":\"need_captcha\",\"captcha_sid\":\"999\",\"captcha_img\":\"https://api.vk.com/captcha.php?sid=999\"}"));
        Assert.Equal("999", cap.CaptchaSid);

        Assert.IsType<LoginOutcome.WrongCredentials>(auth.ParseResponse(
            "{\"error\":\"invalid_client\",\"error_type\":\"username_or_password_is_incorrect\",\"error_description\":\"Username or password is incorrect\"}"));
        Assert.IsType<LoginOutcome.Blocked>(auth.ParseResponse("{\"error\":\"invalid_client\",\"error_description\":\"banned\"}"));
        Assert.IsType<LoginOutcome.IoFailure>(auth.ParseResponse("<html>"));
    }

    [Fact]
    public void Base_params_carry_official_client_and_device()
    {
        var (auth, _) = Make();
        var p = auth.BuildBaseParams(" user@mail.ru ", "pw");
        Assert.Equal("password", p["grant_type"]);
        Assert.Equal(VkConstants.ClientId, p["client_id"]);
        Assert.Equal("user@mail.ru", p["username"]);
        Assert.Equal("1", p["2fa_supported"]);
        Assert.Equal("dev", p["device_id"]);
    }
}

public class VkTokenRefresherTests
{
    [Fact]
    public void Checkin_response_yields_unsigned_fixed64_fields()
    {
        // field 1 varint(5), field 2 bytes("hi"), field 7 fixed64 = 2^64-1, field 8 fixed64 = 1
        var data = new List<byte> { 0x08, 0x05, 0x12, 0x02, (byte)'h', (byte)'i', 0x39 };
        data.AddRange(Enumerable.Repeat((byte)0xFF, 8));
        data.Add(0x41);
        data.AddRange(new byte[] { 1, 0, 0, 0, 0, 0, 0, 0 });
        var r = VkTokenRefresher.ParseCheckinResponse(data.ToArray());
        Assert.Equal(("18446744073709551615", "1"), r);
        Assert.Null(VkTokenRefresher.ParseCheckinResponse(new byte[] { 0x39, 1, 2 }));
    }

    [Theory]
    [InlineData("token=abc:DEF", "abc:DEF")]
    [InlineData("foo|ID|1|:RECEIPT", "RECEIPT")]
    [InlineData("Error=PHONE_REGISTRATION_ERROR", null)]
    [InlineData("", null)]
    public void Register_response_forms(string body, string? expected) =>
        Assert.Equal(expected, VkTokenRefresher.ParseRegisterResponse(body, NullLog.Instance));

    [Fact]
    public async Task Exchange_token_refresh_rotates_both_tokens()
    {
        var session = new InMemorySessionStore();
        session.Update(s => { s.AccessToken = "old"; s.ExchangeToken = "ex1"; s.UserId = "5"; });
        Dictionary<string, string>? form = null;
        var handler = new FakeHandler((req, body) =>
        {
            form = FakeHandler.ParseForm(body);
            return FakeHandler.Json("{\"response\":{\"success\":[{\"user_id\":5,\"access_token\":\"new\",\"exchange_token\":\"ex2\"}],\"errors\":[]}}");
        });
        var refresher = new VkTokenRefresher(new HttpClient(handler), session, new DeviceProfile("dev", "ua"), NullLog.Instance);
        Assert.Equal(RefreshResult.Success, await refresher.RefreshAsync(default));
        Assert.Equal("new", session.Current.AccessToken);
        Assert.Equal("ex2", session.Current.ExchangeToken);
        Assert.Equal("ex1", form!["exchange_tokens"]);
        var unsigned = form.Where(kv => kv.Key != "sig").ToDictionary(kv => kv.Key, kv => kv.Value);
        Assert.Equal(VkSigner.Sign("auth.refreshTokens", unsigned, VkConstants.ClientSecret), form["sig"]);
    }

    [Fact]
    public async Task Old_token_without_exchange_is_not_refreshed_via_receipt()
    {
        var session = new InMemorySessionStore();
        session.Update(s =>
        {
            s.AccessToken = "old";
            s.TokenCreatedAtMs = DateTimeOffset.UtcNow.AddHours(-5).ToUnixTimeMilliseconds();
        });
        var handler = new FakeHandler((_, _) => throw new InvalidOperationException("no network call expected"));
        var refresher = new VkTokenRefresher(new HttpClient(handler), session, new DeviceProfile("dev", "ua"), NullLog.Instance);
        Assert.Equal(RefreshResult.AuthRejected, await refresher.RefreshAsync(default));
        Assert.Empty(handler.Requests);
    }
}
