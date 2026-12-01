using System.Globalization;
using System.Text;
using System.Text.Json;
using Emo.Core.Vk;

namespace Emo.Core.Storage;

/// <summary>
/// What a tolerant read of an old session file recovered. The legacy extras
/// carry the device identity older builds kept INSIDE the session blob: the
/// stored token is bound to that (device_id, user_agent) pair — VK answers
/// error 5 for any other — so the host seeds its settings from them.
/// </summary>
public sealed record SessionReadResult(SessionData Data, string? LegacyDeviceId, string? LegacyUserAgent);

/// <summary>
/// Tolerant reader for session.json payloads written by older builds.
///
/// The current writer emits PascalCase JSON (System.Text.Json source-gen, no
/// naming policy), but earlier revisions and hand-recovered files show up as
/// camelCase, snake_case, numbers-as-strings, second-based timestamps and an
/// extra device identity. A strict deserializer silently drops every
/// unrecognized field — the file "loads" as a blank session and the user is
/// thrown to the login screen with a session file that is still alive. This
/// reader matches field names case-insensitively with separator-insensitive
/// aliases, coerces string/number interchangeably, and normalizes timestamps
/// to milliseconds. It never invents values: anything it cannot recognize is
/// simply left at its default.
/// </summary>
public static class SessionCompat
{
    /// <summary>
    /// Parses <paramref name="raw"/> (UTF-8, optionally with a UTF-8/UTF-16
    /// BOM). Returns null only when the bytes are not a JSON object at all;
    /// a parseable object with no recognized fields is a valid empty session.
    /// </summary>
    public static SessionReadResult? Read(byte[] raw)
    {
        var text = Decode(raw);
        if (text == null) return null;
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(text);
        }
        catch (JsonException)
        {
            return null;
        }
        using (doc)
        {
            return doc.RootElement.ValueKind == JsonValueKind.Object ? ParseRoot(doc.RootElement) : null;
        }
    }

    private static string? Decode(byte[] raw)
    {
        if (raw.Length >= 3 && raw[0] == 0xEF && raw[1] == 0xBB && raw[2] == 0xBF)
            return Encoding.UTF8.GetString(raw, 3, raw.Length - 3);
        if (raw.Length >= 2 && raw[0] == 0xFF && raw[1] == 0xFE)
            return Encoding.Unicode.GetString(raw, 2, raw.Length - 2); // UTF-16 LE
        if (raw.Length >= 2 && raw[0] == 0xFE && raw[1] == 0xFF)
            return Encoding.BigEndianUnicode.GetString(raw, 2, raw.Length - 2); // UTF-16 BE
        return new UTF8Encoding(encoderShouldEmitUTF8Identifier: false, throwOnInvalidBytes: false)
            .GetString(raw);
    }

    private static SessionReadResult ParseRoot(JsonElement root)
    {
        var data = new SessionData();
        string? deviceId = null, userAgent = null;

        // The current flat shape first; older tools wrapped the same fields
        // in a "session"/"tokens"/"state" object. The wrapper is consulted for
        // fields the root does not carry.
        Scan(root, data, ref deviceId, ref userAgent);
        if (data.AccessToken == null && data.ExchangeToken == null && data.GcmReceipt == null)
        {
            foreach (var wrapper in new[] { "session", "tokens", "state" })
            {
                if (TryGetProp(root, out var inner, wrapper) && inner.ValueKind == JsonValueKind.Object)
                    Scan(inner, data, ref deviceId, ref userAgent);
            }
        }
        return new SessionReadResult(data, deviceId, userAgent);
    }

    private static void Scan(JsonElement obj, SessionData data, ref string? deviceId, ref string? userAgent)
    {
        data.AccessToken ??= Str(obj, "accesstoken", "token");
        if (data.UserId == null) data.UserId = NormalizeUserId(Str(obj, "userid", "uid"));
        if (data.TokenCreatedAtMs == 0) data.TokenCreatedAtMs = Ms(obj, "tokencreatedatms", "tokencreatedat", "createdatms", "createdat", "issuedat");
        data.ExchangeToken ??= Str(obj, "exchangetoken", "vkexchangetoken", "webviewrefreshtoken", "refreshtoken");
        data.GcmAid ??= Str(obj, "gcmaid", "aid");
        data.GcmSecurityToken ??= Str(obj, "gcmsecuritytoken", "securitytoken");
        data.GcmReceipt ??= Str(obj, "gcmreceipt", "receipt");
        if (data.GcmReceiptCreatedAtMs == 0)
            data.GcmReceiptCreatedAtMs = Ms(obj, "gcmreceiptcreatedatms", "gcmreceiptcreatedat", "receiptcreatedatms", "receiptcreatedat");
        data.UserName ??= Str(obj, "username", "name", "displayname");
        deviceId ??= Str(obj, "deviceid", "device");
        userAgent ??= Str(obj, "useragent", "ua");
    }

    /// <summary>
    /// First property whose name matches an alias under the legacy spelling
    /// rules (case-insensitive; '_' and '-' are insignificant, so one alias
    /// covers both snake_case and camelCase). Accepts a string or a number.
    /// </summary>
    private static string? Str(JsonElement obj, params string[] aliases)
    {
        if (!TryGetProp(obj, out var e, aliases)) return null;
        return e.ValueKind switch
        {
            JsonValueKind.String => e.GetString()?.Trim() is { Length: > 0 } s ? s : null,
            JsonValueKind.Number => e.GetRawText(),
            _ => null
        };
    }

    private static string? NormalizeUserId(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return null;
        var trimmed = raw.Trim();
        if (long.TryParse(trimmed, NumberStyles.Integer, CultureInfo.InvariantCulture, out var id))
            return id > 0 ? id.ToString(CultureInfo.InvariantCulture) : null;
        return trimmed;
    }

    /// <summary>
    /// A timestamp in milliseconds. Values below 1e11 cannot be milliseconds
    /// (1973-03-03) but are plausible as seconds — older files used seconds.
    /// </summary>
    private static long Ms(JsonElement obj, params string[] aliases)
    {
        if (!TryGetProp(obj, out var e, aliases)) return 0;
        long v = 0;
        if (e.ValueKind == JsonValueKind.Number) e.TryGetInt64(out v);
        else if (e.ValueKind == JsonValueKind.String) long.TryParse(e.GetString(), NumberStyles.Integer, CultureInfo.InvariantCulture, out v);
        if (v <= 0) return 0;
        return v < 100_000_000_000L ? v * 1000 : v;
    }

    private static bool TryGetProp(JsonElement obj, out JsonElement value, params string[] aliases)
    {
        foreach (var prop in obj.EnumerateObject())
        {
            var name = Normalize(prop.Name);
            foreach (var alias in aliases)
            {
                if (name == alias)
                {
                    value = prop.Value;
                    return true;
                }
            }
        }
        value = default;
        return false;
    }

    private static string Normalize(string name)
    {
        var sb = new StringBuilder(name.Length);
        foreach (var c in name)
        {
            if (c == '_' || c == '-' || c == ' ') continue;
            sb.Append(char.ToLowerInvariant(c));
        }
        return sb.ToString();
    }
}
