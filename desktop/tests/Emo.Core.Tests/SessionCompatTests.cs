using System.Text;
using System.Text.Json;
using Emo.Core.Storage;
using Emo.Core.Util;
using Emo.Core.Vk;

namespace Emo.Core.Tests;

/// <summary>
/// "Old session file + new build" regressions: a session.json written by an
/// older revision (different field casing, snake_case, string/number swaps,
/// second-based timestamps, wrapped or partial shape, legacy device identity)
/// must load as the SAME live session. A strict deserializer silently dropped
/// every unrecognized field, the file "loaded" as a blank session, and the
/// user was thrown to the login screen with a session that was still valid.
/// </summary>
public class SessionCompatTests
{
    private static byte[] Utf8(string s) => Encoding.UTF8.GetBytes(s);
    private static byte[] Utf8Bom(string s) => new byte[] { 0xEF, 0xBB, 0xBF }.Concat(Utf8(s)).ToArray();
    private static byte[] Utf16LeBom(string s) => new byte[] { 0xFF, 0xFE }.Concat(Encoding.Unicode.GetBytes(s)).ToArray();

    [Fact]
    public void Current_pascal_case_format_round_trips()
    {
        var data = new SessionData
        {
            AccessToken = "tok",
            UserId = "5",
            TokenCreatedAtMs = 1731234567890,
            ExchangeToken = "ex1",
            GcmAid = "111",
            GcmSecurityToken = "222",
            GcmReceipt = "rc",
            GcmReceiptCreatedAtMs = 1731234567000,
            UserName = "Alice"
        };
        var bytes = JsonSerializer.SerializeToUtf8Bytes(data, EmoJsonContext.Default.SessionData);
        var result = SessionCompat.Read(bytes);
        Assert.NotNull(result);
        Assert.Equal("tok", result.Data.AccessToken);
        Assert.Equal("5", result.Data.UserId);
        Assert.Equal(1731234567890, result.Data.TokenCreatedAtMs);
        Assert.Equal("ex1", result.Data.ExchangeToken);
        Assert.Equal("111", result.Data.GcmAid);
        Assert.Equal("222", result.Data.GcmSecurityToken);
        Assert.Equal("rc", result.Data.GcmReceipt);
        Assert.Equal(1731234567000, result.Data.GcmReceiptCreatedAtMs);
        Assert.Equal("Alice", result.Data.UserName);
        Assert.Null(result.LegacyDeviceId);
    }

    [Theory]
    [InlineData("snake")]
    [InlineData("camel")]
    public void Legacy_field_name_shapes_are_recognized(string shape)
    {
        string json = shape == "snake"
            ? @"{""access_token"":""tok"",""user_id"":""5"",""token_created_at_ms"":1731234567890,
                ""exchange_token"":""ex1"",""gcm_aid"":""111"",""gcm_security_token"":""222"",
                ""gcm_receipt"":""rc"",""gcm_receipt_created_at_ms"":1731234567000,""user_name"":""Alice""}"
            : @"{""accessToken"":""tok"",""userId"":""5"",""tokenCreatedAtMs"":1731234567890,
                ""exchangeToken"":""ex1"",""gcmAid"":""111"",""gcmSecurityToken"":""222"",
                ""gcmReceipt"":""rc"",""gcmReceiptCreatedAtMs"":1731234567000,""userName"":""Alice""}";
        var result = SessionCompat.Read(Utf8(json));
        Assert.NotNull(result);
        Assert.Equal("tok", result.Data.AccessToken);
        Assert.Equal("5", result.Data.UserId);
        Assert.Equal(1731234567890, result.Data.TokenCreatedAtMs);
        Assert.Equal("ex1", result.Data.ExchangeToken);
        Assert.Equal("111", result.Data.GcmAid);
        Assert.Equal("222", result.Data.GcmSecurityToken);
        Assert.Equal("rc", result.Data.GcmReceipt);
        Assert.Equal(1731234567000, result.Data.GcmReceiptCreatedAtMs);
        Assert.Equal("Alice", result.Data.UserName);
    }

    [Fact]
    public void Field_names_match_case_insensitively()
    {
        var result = SessionCompat.Read(Utf8(@"{""ACCESS_TOKEN"":""tok"",""USERID"":""5"",""Exchange_Token"":""ex1""}"));
        Assert.NotNull(result);
        Assert.Equal("tok", result.Data.AccessToken);
        Assert.Equal("5", result.Data.UserId);
        Assert.Equal("ex1", result.Data.ExchangeToken);
    }

    [Fact]
    public void Numbers_and_strings_coerce_both_ways()
    {
        var result = SessionCompat.Read(Utf8(@"{""access_token"":12345,""user_id"":67890,""token_created_at_ms"":""1731234567890""}"));
        Assert.NotNull(result);
        Assert.Equal("12345", result.Data.AccessToken); // a numeric token is still the token
        Assert.Equal("67890", result.Data.UserId);
        Assert.Equal(1731234567890, result.Data.TokenCreatedAtMs);
    }

    [Theory]
    [InlineData(1731234567L, 1731234567000L)] // seconds → ms
    [InlineData(1731234567890L, 1731234567890L)] // already ms → untouched
    [InlineData(0, 0)] // unknown → untouched
    public void Timestamps_normalize_to_milliseconds(long raw, long expected)
    {
        var result = SessionCompat.Read(Utf8($@"{{""token_created_at_ms"":{raw}}}"));
        Assert.NotNull(result);
        Assert.Equal(expected, result.Data.TokenCreatedAtMs);
    }

    [Theory]
    [InlineData(@"{""webview_refresh_token"":""ex1""}", "ex1")]
    [InlineData(@"{""vk_exchange_token"":""ex2""}", "ex2")] // the Android prefs key name
    [InlineData(@"{""refresh_token"":""ex3""}", "ex3")]
    public void Exchange_rotator_survives_under_every_legacy_alias(string json, string expected)
    {
        var result = SessionCompat.Read(Utf8(json));
        Assert.NotNull(result);
        Assert.Equal(expected, result.Data.ExchangeToken);
    }

    [Fact]
    public void Zero_user_id_is_normalized_to_null_and_token_is_trimmed()
    {
        var result = SessionCompat.Read(Utf8(@"{""access_token"":""  tok_trim  "",""user_id"":""0""}"));
        Assert.NotNull(result);
        Assert.Equal("tok_trim", result.Data.AccessToken);
        Assert.Null(result.Data.UserId);
    }

    [Fact]
    public void Partial_session_keeps_the_rest_at_defaults()
    {
        var result = SessionCompat.Read(Utf8(@"{""access_token"":""tok""}"));
        Assert.NotNull(result);
        Assert.Equal("tok", result.Data.AccessToken);
        Assert.Null(result.Data.UserId);
        Assert.Null(result.Data.ExchangeToken);
        Assert.Equal(0, result.Data.TokenCreatedAtMs);
    }

    [Fact]
    public void Wrapped_session_object_is_found()
    {
        var result = SessionCompat.Read(Utf8(@"{""session"":{""access_token"":""tok"",""user_id"":""5""}}"));
        Assert.NotNull(result);
        Assert.Equal("tok", result.Data.AccessToken);
        Assert.Equal("5", result.Data.UserId);
    }

    [Fact]
    public void Legacy_device_identity_is_extracted_for_seeding()
    {
        var result = SessionCompat.Read(Utf8(
            @"{""access_token"":""tok"",""device_id"":""abcdef0123456789"",""user_agent"":""VKAndroidApp/5.131""}"));
        Assert.NotNull(result);
        Assert.Equal("abcdef0123456789", result.LegacyDeviceId);
        Assert.Equal("VKAndroidApp/5.131", result.LegacyUserAgent);
    }

    [Theory]
    [InlineData("utf8")]
    [InlineData("utf8bom")]
    [InlineData("utf16le")]
    public void All_plain_json_encodings_load(string encoding)
    {
        const string json = @"{""access_token"":""tok"",""user_id"":""5""}";
        var bytes = encoding switch
        {
            "utf8bom" => Utf8Bom(json),
            "utf16le" => Utf16LeBom(json),
            _ => Utf8(json)
        };
        var result = SessionCompat.Read(bytes);
        Assert.NotNull(result);
        Assert.Equal("tok", result.Data.AccessToken);
    }

    [Fact]
    public void Unreadable_payload_is_null_not_a_fake_session()
    {
        Assert.Null(SessionCompat.Read(Utf8("not json at all")));
        Assert.Null(SessionCompat.Read(Utf8("[1,2,3]"))); // a JSON array is not a session
        Assert.Null(SessionCompat.Read(Array.Empty<byte>()));
    }

    // ── ProtectedSessionStore end-to-end (file on disk, pass-through protector) ──

    private static string TempSessionPath()
    {
        var dir = Path.Combine(Path.GetTempPath(), "emo-tests-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        return Path.Combine(dir, "session.bin");
    }

    [Fact]
    public void Store_recovers_an_old_plain_json_file()
    {
        var path = TempSessionPath();
        try
        {
            File.WriteAllBytes(path, Utf8(
                @"{""access_token"":""tok"",""user_id"":""5"",""exchange_token"":""ex1"",""device_id"":""dev1"",""user_agent"":""UA""}"));
            var store = new ProtectedSessionStore(path, new PassThroughProtector(), NullLog.Instance);
            Assert.Equal("tok", store.Current.AccessToken);
            Assert.Equal("5", store.Current.UserId);
            Assert.Equal("ex1", store.Current.ExchangeToken);
            Assert.Equal("dev1", store.LegacyDeviceId);
            Assert.Equal("UA", store.LegacyUserAgent);
        }
        finally { Directory.Delete(Path.GetDirectoryName(path)!, recursive: true); }
    }

    [Fact]
    public void Store_keeps_an_unreadable_file_aside_and_starts_logged_out()
    {
        var path = TempSessionPath();
        try
        {
            File.WriteAllBytes(path, new byte[] { 0x00, 0x01, 0x02, 0xFF });
            var store = new ProtectedSessionStore(path, new PassThroughProtector(), NullLog.Instance);
            Assert.False(store.Current.HasToken);
            Assert.False(File.Exists(path));
            Assert.True(File.Exists(path + ".corrupt"));
        }
        finally { Directory.Delete(Path.GetDirectoryName(path)!, recursive: true); }
    }
}
