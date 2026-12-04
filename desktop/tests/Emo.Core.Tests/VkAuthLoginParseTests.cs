using Emo.Core.Storage;
using Emo.Core.Util;
using Emo.Core.Vk;

namespace Emo.Core.Tests;

/// <summary>
/// The login flow's session writes must follow the same decision table as
/// Android's SessionTokens.setTokens (see SessionTokensTest.kt):
///  - an unknown user id (absent / 0) is "unknown", NOT a change of account:
///    the stored exchange rotator and id survive;
///  - a non-blank incoming rotator always wins;
///  - only a login for a DIFFERENT, known user id drops the old rotator.
/// The previous implementation wiped the rotator whenever the id was unknown
/// and poisoned a good UserId with "0" — the K-05 mirror that ended in
/// "user must re-auth" for a session that was still alive.
/// </summary>
public class VkAuthLoginParseTests
{
    private static readonly DeviceProfile Device = new("abcdef0123456789|00000000000000000000000000000000", "VKAndroidApp/test");

    private static (VkAuthClient Auth, InMemorySessionStore Session) Make(string storedUser = "5", string storedExchange = "ex1")
    {
        var session = new InMemorySessionStore();
        session.Update(s =>
        {
            s.AccessToken = "old";
            s.UserId = storedUser;
            s.ExchangeToken = storedExchange;
            s.TokenCreatedAtMs = 1;
            s.GcmAid = "111";
            s.GcmSecurityToken = "222";
            s.GcmReceipt = "rc";
            s.GcmReceiptCreatedAtMs = 2;
            s.UserName = "Alice";
        });
        var auth = new VkAuthClient(new HttpClient(new FakeHandler((_, _) => FakeHandler.Json("{}"))), session, Device, NullLog.Instance);
        return (auth, session);
    }

    [Theory]
    [InlineData(@"{""access_token"":""fresh""}")] // no user_id at all
    [InlineData(@"{""access_token"":""fresh"",""user_id"":0}")] // explicitly unknown
    [InlineData(@"{""access_token"":""fresh"",""user_id"":""0""}")]
    public void Unknown_user_id_keeps_the_stored_rotator(string body)
    {
        var (auth, session) = Make();
        Assert.IsType<LoginOutcome.Success>(auth.ParseResponse(body));
        Assert.Equal("fresh", session.Current.AccessToken);
        Assert.Equal("ex1", session.Current.ExchangeToken); // rotator survives
        // The id stays "unknown" — Android's setTokens writes the incoming id
        // as-is, so neither a poisoned "0" nor a stale value may remain.
        Assert.Null(session.Current.UserId);
        // Same account: the legacy GCM material and display name survive too.
        Assert.Equal("111", session.Current.GcmAid);
        Assert.Equal("Alice", session.Current.UserName);
    }

    [Fact]
    public void Same_account_login_merges_and_rotates()
    {
        var (auth, session) = Make();
        Assert.IsType<LoginOutcome.Success>(auth.ParseResponse(
            @"{""access_token"":""fresh"",""user_id"":5,""exchange_token"":""ex2""}"));
        Assert.Equal("ex2", session.Current.ExchangeToken); // rotated: the new one wins
        Assert.Equal("5", session.Current.UserId);
    }

    [Fact]
    public void Same_account_login_without_rotation_keeps_the_old_rotator()
    {
        var (auth, session) = Make();
        Assert.IsType<LoginOutcome.Success>(auth.ParseResponse(
            @"{""access_token"":""fresh"",""user_id"":5}"));
        Assert.Equal("ex1", session.Current.ExchangeToken);
    }

    [Fact]
    public void Different_known_account_drops_the_old_material()
    {
        var (auth, session) = Make();
        Assert.IsType<LoginOutcome.Success>(auth.ParseResponse(
            @"{""access_token"":""fresh"",""user_id"":7}"));
        Assert.Null(session.Current.ExchangeToken); // the old account's rotator must not survive
        Assert.Equal("7", session.Current.UserId);
        Assert.Null(session.Current.GcmAid);
        Assert.Null(session.Current.UserName);
    }

    [Fact]
    public void Different_account_with_a_new_rotator_stores_the_new_one()
    {
        var (auth, session) = Make();
        Assert.IsType<LoginOutcome.Success>(auth.ParseResponse(
            @"{""access_token"":""fresh"",""user_id"":7,""exchange_token"":""ex9""}"));
        Assert.Equal("ex9", session.Current.ExchangeToken);
    }

    [Fact]
    public void Unknown_stored_id_treats_the_login_as_the_same_account()
    {
        // An old file may have lost its UserId entirely — that must not
        // destroy the rotator of the account the token belongs to.
        var (auth, session) = Make(storedUser: null!);
        Assert.IsType<LoginOutcome.Success>(auth.ParseResponse(
            @"{""access_token"":""fresh"",""user_id"":5}"));
        Assert.Equal("ex1", session.Current.ExchangeToken);
        Assert.Equal("5", session.Current.UserId); // the unknown id is filled in
    }

    private static string FakeJwtWithExp(long expSec)
    {
        static string B64Url(string s) =>
            Convert.ToBase64String(System.Text.Encoding.UTF8.GetBytes(s))
                .TrimEnd('=').Replace('+', '-').Replace('/', '_');
        var h = B64Url("{\"alg\":\"none\"}");
        var p = B64Url($"{{\"exp\":{expSec}}}");
        return $"{h}.{p}.sig";
    }

    [Fact]
    public async Task Official_multistep_without_password_flow_completes_login()
    {
        var anonym = FakeJwtWithExp(DateTimeOffset.UtcNow.ToUnixTimeSeconds() + 3600);
        var seenHeaders = new List<(string Path, string? ClientHeader, string? UA, Dictionary<string, string> Form)>();

        var handler = new FakeHandler((req, body) =>
        {
            var path = req.RequestUri!.AbsolutePath;
            var form = FakeHandler.ParseForm(body);
            var clientHdr = req.Headers.TryGetValues("X-VK-Android-Client", out var hv) ? hv.FirstOrDefault() : null;
            var ua = req.Headers.TryGetValues("User-Agent", out var uv) ? uv.FirstOrDefault() : null;
            seenHeaders.Add((path, clientHdr, ua, form));

            return path switch
            {
                "/oauth/get_anonym_token" => FakeHandler.Json($"{{\"token\":\"{anonym}\"}}"),
                "/method/auth.validateAccount" => FakeHandler.Json("{\"response\":{\"next_step\":\"verification_methods\",\"sid\":\"vk-sid-1\"}}"),
                "/method/ecosystem.getVerificationMethods" => FakeHandler.Json("{\"response\":{\"methods\":[{\"name\":\"push\"},{\"name\":\"sms\",\"info\":\"+7 *** 12\"}]}}"),
                "/method/ecosystem.sendOtpPush" => FakeHandler.Json("{\"response\":{\"info\":\"Push sent\"}}"),
                "/method/ecosystem.checkOtp" => FakeHandler.Json("{\"response\":{\"can_skip_password\":true,\"sid\":\"vk-sid-2\"}}"),
                "/token" => FakeHandler.Json("{\"access_token\":\"vk1.a.official\",\"user_id\":555,\"expires_in\":86400,\"exchange_token\":\"ex_new\"}"),
                _ => throw new InvalidOperationException("Unexpected path: " + path)
            };
        });

        var session = new InMemorySessionStore();
        var auth = new VkAuthClient(new HttpClient(handler), session, Device, NullLog.Instance);

        var step1 = await auth.LoginAsync("+79990001122", "");
        var needCode = Assert.IsType<LoginOutcome.NeedCode>(step1);
        Assert.Equal("push", needCode.ValidationType);
        Assert.True(needCode.CanSwitchToSms);

        var step2 = await auth.LoginWithCodeAsync("+79990001122", "", "123456");
        var ok = Assert.IsType<LoginOutcome.Success>(step2);
        Assert.Equal("vk1.a.official", ok.Token);
        Assert.Equal(555, ok.UserId);
        Assert.Equal("ex_new", session.Current.ExchangeToken);

        Assert.All(seenHeaders, x =>
        {
            Assert.Equal("new", x.ClientHeader);
            Assert.Equal(Device.UserAgent, x.UA);
            Assert.Equal(VkConstants.ClientId, x.Form["client_id"]);
        });
        var oauthReq = seenHeaders.Last();
        Assert.Equal("/token", oauthReq.Path);
        Assert.Equal("without_password", oauthReq.Form["grant_type"]);
        Assert.Equal("vk-sid-2", oauthReq.Form["sid"]);
        Assert.Equal(anonym, oauthReq.Form["anonymous_token"]);
    }

    [Fact]
    public async Task Web_captcha_on_validate_resumes_with_success_token_and_handles_required_password()
    {
        var anonym = FakeJwtWithExp(DateTimeOffset.UtcNow.ToUnixTimeSeconds() + 3600);
        var validateAttempts = 0;
        var seenOAuthForm = new Dictionary<string, string>();

        var handler = new FakeHandler((req, body) =>
        {
            var path = req.RequestUri!.AbsolutePath;
            var form = FakeHandler.ParseForm(body);
            if (path == "/oauth/get_anonym_token")
                return FakeHandler.Json($"{{\"token\":\"{anonym}\"}}");
            if (path == "/method/auth.validateAccount")
            {
                validateAttempts++;
                if (validateAttempts == 1)
                {
                    return FakeHandler.Json(
                        "{\"error\":{\"error_code\":14,\"captcha_sid\":\"cs1\",\"captcha_img\":\"https://api.vk.com/c.png\",\"redirect_uri\":\"https://id.vk.com/not_robot_captcha?foo=1\"}}");
                }
                Assert.Equal("pow_ok_token", form["success_token"]);
                return FakeHandler.Json("{\"response\":{\"next_step\":\"verification_methods\",\"sid\":\"sid-cap\"}}");
            }
            if (path == "/method/ecosystem.getVerificationMethods")
                return FakeHandler.Json("{\"response\":{\"methods\":[{\"name\":\"sms\"}]}}");
            if (path == "/method/ecosystem.sendOtpSms")
                return FakeHandler.Json("{\"response\":{\"phone_mask\":\"+7 *** ** 88\"}}");
            if (path == "/method/ecosystem.checkOtp")
                return FakeHandler.Json("{\"response\":{\"can_skip_password\":false,\"next_step\":\"password\",\"sid\":\"sid-pw\"}}");
            if (path == "/token")
            {
                foreach (var kv in form) seenOAuthForm[kv.Key] = kv.Value;
                return FakeHandler.Json("{\"access_token\":\"vk1.a.pw_ok\",\"user_id\":999,\"expires_in\":86400}");
            }
            throw new InvalidOperationException("Unexpected: " + path);
        });

        var auth = new VkAuthClient(new HttpClient(handler), new InMemorySessionStore(), Device, NullLog.Instance);

        var s1 = await auth.LoginAsync("+79990001122", "");
        var cap = Assert.IsType<LoginOutcome.NeedWebCaptcha>(s1);
        Assert.StartsWith("https://id.vk.com/not_robot_captcha", cap.RedirectUri);

        var s2 = await auth.SubmitWebCaptchaAsync("pow_ok_token");
        var code = Assert.IsType<LoginOutcome.NeedCode>(s2);
        Assert.Equal("sms", code.ValidationType);

        var s3 = await auth.LoginWithCodeAsync("+79990001122", "", "654321");
        Assert.IsType<LoginOutcome.NeedPassword>(s3);

        var s4 = await auth.SubmitPasswordStepAsync("secret123");
        var ok = Assert.IsType<LoginOutcome.Success>(s4);
        Assert.Equal("vk1.a.pw_ok", ok.Token);
        Assert.Equal("password", seenOAuthForm["grant_type"]);
        Assert.Equal("tg_flow", seenOAuthForm["flow_type"]);
        Assert.Equal("1", seenOAuthForm["vk_connect_auth"]);
        Assert.Equal("sid-pw", seenOAuthForm["sid"]);
        Assert.Equal("secret123", seenOAuthForm["password"]);
    }

    [Fact]
    public void Flood_control_and_web_captcha_parse_cleanly()
    {
        var (auth, _) = Make();
        var webCap = Assert.IsType<LoginOutcome.NeedWebCaptcha>(auth.ParseResponse(
            @"{""error"":""need_captcha"",""captcha_sid"":""12"",""captcha_img"":""img"",""redirect_uri"":""https://id.vk.com/not_robot_captcha?x=1""}"));
        Assert.Equal("https://id.vk.com/not_robot_captcha?x=1", webCap.RedirectUri);

        var flood = Assert.IsType<LoginOutcome.Blocked>(auth.ParseResponse(
            @"{""error"":{""error_code"":9,""error_msg"":""Flood control""}}"));
        Assert.Contains("Flood control", flood.Message);
    }

}
