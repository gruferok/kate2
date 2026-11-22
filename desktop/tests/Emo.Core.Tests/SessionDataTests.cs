using Emo.Core.Vk;

namespace Emo.Core.Tests;

/// <summary>
/// Session validity is "has an access token", full stop: old profiles may hold
/// no UserId/ExchangeToken yet (the id is resolved later via users.get), and a
/// whitespace-only value is not a token either. Nothing may gate login state on
/// UserId or ExchangeToken.
/// </summary>
public class SessionDataTests
{
    [Theory]
    [InlineData("tok")]
    [InlineData("vk1.a.abc")]
    public void NonEmptyAccessTokenIsASession(string token)
    {
        var s = new SessionData { AccessToken = token };
        Assert.True(s.HasToken);
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData(" ")]
    [InlineData("\t")]
    public void MissingOrWhitespaceTokenIsNotASession(string? token)
    {
        var s = new SessionData { AccessToken = token };
        Assert.False(s.HasToken);
    }

    [Fact]
    public void SessionWithOnlyAccessTokenIsValid()
    {
        // The "old profile" shape: token present, UserId/ExchangeToken absent.
        var s = new SessionData { AccessToken = "tok" };
        Assert.True(s.HasToken);
        Assert.Null(s.UserId);
        Assert.Null(s.ExchangeToken);
    }
}
