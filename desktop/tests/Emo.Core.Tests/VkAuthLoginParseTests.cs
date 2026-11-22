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
}
