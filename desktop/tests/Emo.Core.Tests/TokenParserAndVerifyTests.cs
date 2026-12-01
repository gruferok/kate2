using Emo.Core.Util;
using Emo.Core.Vk;

namespace Emo.Core.Tests;

public class TokenParserAndVerifyTests
{
    private static readonly DeviceProfile Device = new("abcdef0123456789|00000000000000000000000000000000", "VKAndroidApp/test");

    [Theory]
    [InlineData("  vk1.a.tok123  ", "vk1.a.tok123", null)]
    [InlineData("Bearer vk1.a.tok123", "vk1.a.tok123", null)]
    [InlineData("\"vk1.a.tok123\"", "vk1.a.tok123", null)]
    [InlineData("https://oauth.vk.com/blank.html#access_token=vk1.a.oauth&expires_in=86400&user_id=777", "vk1.a.oauth", "777")]
    [InlineData("https://oauth.vk.com/blank.html?access_token=vk1.a.q&user_id=0", "vk1.a.q", null)]
    public void TokenParser_extracts_normalized_token_and_user_id(string raw, string expectedToken, string? expectedUserId)
    {
        var parsed = TokenParser.Parse(raw);
        Assert.Equal(expectedToken, parsed.AccessToken);
        Assert.Equal(expectedUserId, parsed.UserId);
    }

    [Fact]
    public async Task VerifyTokenAsync_accepts_oauth_url_and_clears_stale_rotator_and_gcm()
    {
        var session = new InMemorySessionStore();
        session.Update(s =>
        {
            s.AccessToken = "stale_tok";
            s.UserId = "42";
            s.ExchangeToken = "stale_ex";
            s.GcmAid = "aid_old";
            s.GcmSecurityToken = "sec_old";
            s.GcmReceipt = "rc_old";
            s.GcmReceiptCreatedAtMs = 12345;
            s.UserName = "Old Name";
        });

        string? sentToken = null;
        var handler = new FakeHandler((req, body) =>
        {
            var form = FakeHandler.ParseForm(body);
            sentToken = form["access_token"];
            return FakeHandler.Json("{\"response\":[{\"id\":99,\"first_name\":\"New\",\"last_name\":\"User\"}]}");
        });

        var auth = new VkAuthClient(new HttpClient(handler), session, Device, NullLog.Instance);
        var outcome = await auth.VerifyTokenAsync("https://oauth.vk.com/blank.html#access_token=vk1.a.fresh&user_id=99");

        var ok = Assert.IsType<LoginOutcome.Success>(outcome);
        Assert.Equal("vk1.a.fresh", sentToken);
        Assert.Equal("vk1.a.fresh", ok.Token);
        Assert.Equal(99, ok.UserId);
        Assert.Equal("vk1.a.fresh", session.Current.AccessToken);
        Assert.Equal("99", session.Current.UserId);
        Assert.Null(session.Current.ExchangeToken);
        Assert.Null(session.Current.GcmAid);
        Assert.Null(session.Current.GcmSecurityToken);
        Assert.Null(session.Current.GcmReceipt);
        Assert.Equal(0, session.Current.GcmReceiptCreatedAtMs);
        Assert.Equal("New User", session.Current.UserName);
    }

    [Fact]
    public async Task Refresher_keeps_cached_gcm_receipt_on_transient_network_failure()
    {
        var session = new InMemorySessionStore();
        session.Update(s =>
        {
            s.AccessToken = "old_tok";
            s.UserId = "5";
            s.TokenCreatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            s.GcmAid = "aid_keep";
            s.GcmSecurityToken = "sec_keep";
            s.GcmReceipt = "rc_keep";
            s.GcmReceiptCreatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        });

        var handler = new FakeHandler((_, _) => throw new HttpRequestException("offline"));
        var refresher = new VkTokenRefresher(new HttpClient(handler), session, Device, NullLog.Instance);
        var result = await refresher.RefreshAsync(CancellationToken.None);

        Assert.Equal(RefreshResult.TransientFailure, result);
        Assert.Equal("aid_keep", session.Current.GcmAid);
        Assert.Equal("sec_keep", session.Current.GcmSecurityToken);
        Assert.Equal("rc_keep", session.Current.GcmReceipt);
    }
}
