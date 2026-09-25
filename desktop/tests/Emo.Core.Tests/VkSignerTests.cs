using Emo.Core.Util;
using Emo.Core.Vk;

namespace Emo.Core.Tests;

/// <summary>
/// Expected values were computed independently with Python:
///   hashlib.md5(("/method/&lt;m&gt;?" + "&amp;".join(f"{k}={p[k]}" for k in sorted(p)) + secret).encode()).hexdigest()
/// </summary>
public class VkSignerTests
{
    private const string Secret = "hHbZxrka2uZ6jB1inYsH";

    [Fact]
    public void Sign_matches_python_hashlib_for_audio_get()
    {
        var p = new Dictionary<string, string>
        {
            ["owner_id"] = "-12345",
            ["count"] = "200",
            ["offset"] = "0",
            ["access_token"] = "tok_ABC",
            ["v"] = "5.131",
            ["lang"] = "ru",
            ["https"] = "1",
            ["device_id"] = "0123456789abcdef|d41d8cd98f00b204e9800998ecf8427e",
            ["client_id"] = "2274003"
        };
        Assert.Equal("d8f2110785f42b3d7848fa200c169f95", VkSigner.Sign("audio.get", p, Secret));
    }

    [Fact]
    public void Sign_uses_raw_utf8_values_not_url_encoding()
    {
        var p = new Dictionary<string, string>
        {
            ["q"] = "Земфира искала",
            ["count"] = "100",
            ["offset"] = "0",
            ["auto_complete"] = "1"
        };
        Assert.Equal("eaf8b5bc1966850c162c1d20fe79b180", VkSigner.Sign("audio.search", p, Secret));
    }

    [Fact]
    public void Sign_matches_refreshTokens_param_set()
    {
        var p = new Dictionary<string, string>
        {
            ["active_index"] = "0",
            ["client_id"] = "2274003",
            ["client_secret"] = Secret,
            ["device_id"] = "dev|id",
            ["exchange_tokens"] = "EXCH",
            ["https"] = "1",
            ["lang"] = "ru",
            ["scope"] = "all",
            ["v"] = "5.131"
        };
        Assert.Equal("057c374bd794ccdf3daa22c41f49c20c", VkSigner.Sign("auth.refreshTokens", p, Secret));
    }

    [Fact]
    public void Sign_sorts_keys_ordinally_like_java_treemap()
    {
        // Python sorted(): A, _x, a_b, ab, b — uppercase before '_' before lowercase.
        var p = new Dictionary<string, string> { ["b"] = "2", ["A"] = "1", ["_x"] = "3", ["a_b"] = "4", ["ab"] = "5" };
        Assert.Equal("1085f6223f4a8b1bf16a2acd13eb0f5c", VkSigner.Sign("x.y", p, Secret));
    }

    [Fact]
    public void Md5Hex_is_lowercase_hex()
    {
        Assert.Equal("d41d8cd98f00b204e9800998ecf8427e", Hashing.Md5Hex(""));
    }

    [Fact]
    public void Api_client_adds_required_params_and_signs_them()
    {
        var device = new DeviceProfile("0123456789abcdef|d41d8cd98f00b204e9800998ecf8427e", "UA");
        var api = new VkApiClient(new HttpClient(), new InMemorySessionStore(), device, NullLog.Instance);
        var signed = api.BuildSignedParams("audio.get",
            new Dictionary<string, string> { ["owner_id"] = "-12345", ["count"] = "200", ["offset"] = "0" }, "tok_ABC");
        Assert.Equal("5.131", signed["v"]);
        Assert.Equal("ru", signed["lang"]);
        Assert.Equal("1", signed["https"]);
        Assert.Equal("2274003", signed["client_id"]);
        Assert.Equal(device.DeviceId, signed["device_id"]);
        Assert.Equal("tok_ABC", signed["access_token"]);
        // Same inputs as the first test → the same independently computed sig.
        Assert.Equal("d8f2110785f42b3d7848fa200c169f95", signed["sig"]);
    }

    [Fact]
    public void Api_client_keeps_explicit_catalog_version()
    {
        var api = new VkApiClient(new HttpClient(), new InMemorySessionStore(), new DeviceProfile("d", "u"), NullLog.Instance);
        var signed = api.BuildSignedParams("catalog.getSection", new Dictionary<string, string> { ["v"] = "5.199" }, null);
        Assert.Equal("5.199", signed["v"]);
        Assert.False(signed.ContainsKey("access_token"));
    }

    [Fact]
    public void Device_profile_has_official_shape()
    {
        var d = DeviceProfile.CreateNew();
        var parts = d.DeviceId.Split('|');
        Assert.Equal(2, parts.Length);
        Assert.Equal(16, parts[0].Length);
        Assert.Equal(32, parts[1].Length);
        Assert.StartsWith("VKAndroidApp/8.174.1-51488 (Android", d.UserAgent);
        Assert.NotEqual(d.DeviceId, DeviceProfile.CreateNew().DeviceId);
    }
}
