using Emo.Core.Util;

namespace Emo.Core.Tests;

/// <summary>
/// K-13b: before anything reaches %LOCALAPPDATA%\EMO\logs\emo.log, FileLog
/// scrubs every message and exception text through Redactor.Scrub. The
/// checklist: access_token, exchange_token, refresh_token, client_secret,
/// sig, vk1.a.*, Bearer — in key=value form, in JSON form, and standalone.
/// </summary>
public class RedactorTests
{
    [Theory]
    [InlineData("access_token=secret123&v=5.131", "access_token=***&v=5.131")]
    [InlineData("exchange_token=ex_123&x=1", "exchange_token=***&x=1")]
    [InlineData("refresh_token=rt_live&x=1", "refresh_token=***&x=1")]
    [InlineData("client_secret=hHbZxrka2uZ6jB1inYsH&v=1", "client_secret=***&v=1")]
    [InlineData("sig=0123456789abcdef", "sig=***")]
    [InlineData("password=p@ss&captcha_key=abc", "password=***&captcha_key=***")]
    [InlineData("error_code=5 stays", "error_code=5 stays")]
    public void Scrub_masks_key_value_parameters(string input, string expected)
        => Assert.Equal(expected, Redactor.Scrub(input));

    [Theory]
    [InlineData("{\"access_token\": \"abc\"}", "{\"access_token\":\"***\"}")]
    [InlineData("{\"refresh_token\":\"rt\"}", "{\"refresh_token\":\"***\"}")]
    [InlineData("{\"client_secret\": \"s\"}", "{\"client_secret\":\"***\"}")]
    [InlineData("{\"webview_refresh_token\": \"wv\"}", "{\"webview_refresh_token\":\"***\"}")]
    public void Scrub_masks_json_fields(string input, string expected)
        => Assert.Equal(expected, Redactor.Scrub(input));

    [Fact]
    public void Scrub_masks_standalone_vk1_a_tokens()
    {
        var scrubbed = Redactor.Scrub("url=https://vk.com/audio?act=token vk1.a.abcDEF123-_xYZ leaked");
        Assert.DoesNotContain("abcDEF123", scrubbed);
        Assert.Contains("vk1.a.***", scrubbed);
    }

    [Fact]
    public void Scrub_masks_bearer_headers()
    {
        var scrubbed = Redactor.Scrub("Authorization: Bearer eyJhbGciOi.abc_def-123 rest");
        Assert.DoesNotContain("eyJhbGciOi", scrubbed);
        Assert.Contains("Bearer ***", scrubbed);
    }

    [Fact]
    public void Scrub_handles_null_empty_and_plain_text()
    {
        Assert.Equal("", Redactor.Scrub(null));
        Assert.Equal("", Redactor.Scrub(""));
        Assert.Equal("обычный текст без секретов", Redactor.Scrub("обычный текст без секретов"));
    }

    [Fact]
    public void Scrub_masks_multiple_secrets_in_one_line()
    {
        var scrubbed = Redactor.Scrub("retry access_token=t1&sig=s1 failed: refresh_token=rt9");
        Assert.DoesNotContain("t1", scrubbed.Replace("access_token=***", "").Replace("refresh_token=***", ""));
        Assert.Contains("access_token=***", scrubbed);
        Assert.Contains("sig=***", scrubbed);
        Assert.Contains("refresh_token=***", scrubbed);
    }
}
