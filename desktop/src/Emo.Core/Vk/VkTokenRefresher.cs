using System.IO.Compression;
using System.Net.Http.Headers;
using System.Numerics;
using System.Security.Cryptography;
using System.Text.Json;
using Emo.Core.Util;

namespace Emo.Core.Vk;

/// <summary>
/// Silent token refresh — port of VkAuthRefreshClient.kt. Everything here is
/// plain HTTP, so both mobile paths carry over to the desktop unchanged:
///
///  1. PRIMARY: auth.refreshTokens (plural) with the exchange_token captured at
///     login — the official app's own flow, no Google services involved.
///  2. FALLBACK: Android checkin → GCM register3 (`com.vkontakte.android`) for
///     VK's sender id → auth.refreshToken (singular) with the receipt. Only
///     viable while the old token is younger than ~3h45m.
///
/// When both fail the caller routes the user to the login screen.
/// </summary>
public sealed class VkTokenRefresher : ITokenRefresher
{
    private const string Tag = "VkAuthRefresh";

    // VK's GCM sender id for com.vkontakte.android.
    private const string VkGcmSender = "54740537194";
    private const string GcmUserAgent = "Android-GCM/1.5 (generic_x86 KK)";
    private const string AppIdAlphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ_-";

    /// <summary>Google invalidates idle receipts after weeks; 14 days is a safe upper bound.</summary>
    private static readonly TimeSpan ReceiptTtl = TimeSpan.FromDays(14);

    /// <summary>
    /// VK refuses auth.refreshToken past roughly 1h beyond the 3h token life;
    /// 3h45m leaves room for clock skew.
    /// </summary>
    internal static readonly TimeSpan TokenRefreshWindow = TimeSpan.FromMinutes(3 * 60 + 45);

    // Exactly what vodka2 sends (generic x86 emulator fingerprint); Google
    // answers with an AID/securityToken pair regardless of the claimed device.
    private const string CheckinRequestHex =
        "10001a2a312d3932396130646361306565653535353133323830313731613835383564613764636433373030663822e3010abf010a4567656e657269635f7838362f676f6f676c655f73646b5f7838362f67656e657269635f7838363a342e342e322f4b4b2f333037393138333a656e672f746573742d6b657973120672616e6368751a0b67656e657269635f7838362a07756e6b6e6f776e320e616e64726f69642d676f6f676c654085b586064a0b67656e657269635f78383650135a19416e64726f69642053444b206275696c7420666f72207838366207756e6b6e6f776e6a0e676f6f676c655f73646b5f7838367000100032063331303236303a06333130323630420b6d6f62696c653a4c54453a48003205656e5f555338f0b4dfa6b99ab8838e01520f3335383234303035313131313131305a006210416d65726963612f4e65775f596f726b70037a1c37315136526e3244445a6c317a50445661616545484974642b59673da00100b00100";

    private readonly HttpClient _http;
    private readonly ISessionStore _session;
    private readonly DeviceProfile _device;
    private readonly ILog _log;
    private readonly SemaphoreSlim _gate = new(1, 1);

    public VkTokenRefresher(HttpClient http, ISessionStore session, DeviceProfile device, ILog log)
    {
        _http = http;
        _session = session;
        _device = device;
        _log = log;
    }

    /// <summary>Per-path verdict, aggregated into <see cref="RefreshResult"/> by <see cref="RefreshAsync"/>.</summary>
    private enum PathResult
    {
        /// <summary>New token stored.</summary>
        Ok,
        /// <summary>VK (or the window rules) explicitly refused.</summary>
        VkRejected,
        /// <summary>Transport trouble: no authoritative answer from VK/Google.</summary>
        NetworkFailed
    }

    public async Task<RefreshResult> RefreshAsync(CancellationToken ct)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            // Any transport failure in the chain outranks refusals: without a
            // full network answer the session is NOT provably dead, so the
            // caller must keep the user logged in and retry later.
            var sawNetwork = false;

            var s = _session.Current;
            if (!string.IsNullOrEmpty(s.ExchangeToken))
            {
                var viaExchange = await RefreshViaExchangeAsync(s.ExchangeToken, s.AccessToken, ct).ConfigureAwait(false);
                if (viaExchange == PathResult.Ok) return RefreshResult.Success;
                if (viaExchange == PathResult.NetworkFailed) sawNetwork = true;
                // Logout or a new login landed mid-request: don't run Google
                // checkins for (and write receipts into) a session that's gone.
                if (Superseded(s.AccessToken))
                    return _session.Current.HasToken ? RefreshResult.Success : RefreshResult.AuthRejected;
                _log.W(Tag, "auth.refreshTokens failed, falling back to GCM receipt");
            }

            if (string.IsNullOrEmpty(s.AccessToken)) return RefreshResult.AuthRejected;

            // Pre-flight: past the window VK rejects auth.refreshToken anyway,
            // so don't burn a Google checkin round-trip. Deterministic refusal.
            if (s.TokenCreatedAtMs > 0)
            {
                var age = TimeSpan.FromMilliseconds(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - s.TokenCreatedAtMs);
                if (age > TokenRefreshWindow)
                {
                    _log.W(Tag, $"token age {(int)age.TotalMinutes}m exceeds refresh window — skipping receipt refresh");
                    return sawNetwork ? RefreshResult.TransientFailure : RefreshResult.AuthRejected;
                }
            }

            var first = await RefreshViaReceiptAsync(s.AccessToken, forceFreshReceipt: false, ct).ConfigureAwait(false);
            if (first == PathResult.Ok) return RefreshResult.Success;
            if (Superseded(s.AccessToken))
                return _session.Current.HasToken ? RefreshResult.Success : RefreshResult.AuthRejected;
            if (first == PathResult.NetworkFailed)
            {
                // Transient transport trouble: preserve the cached GCM aid/receipt.
                return RefreshResult.TransientFailure;
            }
            // VK rejected the cached receipt: clear and reissue once.
            _log.W(Tag, "first receipt refresh rejected; reissuing receipt");
            ClearReceipt();
            var second = await RefreshViaReceiptAsync(s.AccessToken, forceFreshReceipt: true, ct).ConfigureAwait(false);
            if (second == PathResult.Ok) return RefreshResult.Success;
            if (second == PathResult.NetworkFailed) sawNetwork = true;
            if (Superseded(s.AccessToken) && _session.Current.HasToken) return RefreshResult.Success;

            return sawNetwork ? RefreshResult.TransientFailure : RefreshResult.AuthRejected;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception e)
        {
            _log.E(Tag, $"refresh failed: {e.GetType().Name}");
            // An exception at this level is transport-level almost by
            // definition; never a proof that the session is dead.
            return RefreshResult.TransientFailure;
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>
    /// True when logout or a fresh login replaced the session this refresh
    /// started from. A new login then counts as success (callers retry with its
    /// token); a logout doesn't.
    /// </summary>
    private bool Superseded(string? tokenUsed) => _session.Current.AccessToken != tokenUsed;

    /// <summary>
    /// Stores a refreshed token only if the session still holds the one this
    /// refresh started from. The check runs inside Update (under the store's
    /// lock): an unconditional write would resurrect a session the user logged
    /// out of mid-refresh, or overwrite a newer login with the old account.
    /// </summary>
    private bool TryStoreRefreshed(string? tokenUsed, Action<SessionData> apply)
    {
        var applied = false;
        _session.Update(s =>
        {
            if (s.AccessToken != tokenUsed) return;
            apply(s);
            applied = true;
        });
        if (!applied) _log.W(Tag, "session changed during refresh; result discarded");
        return applied;
    }

    private async Task<PathResult> RefreshViaExchangeAsync(string exchangeToken, string? tokenUsed, CancellationToken ct)
    {
        var p = new Dictionary<string, string>
        {
            ["active_index"] = "0",
            ["client_id"] = VkConstants.ClientId,
            ["client_secret"] = VkConstants.ClientSecret,
            ["device_id"] = _device.DeviceId,
            ["exchange_tokens"] = exchangeToken,
            ["https"] = "1",
            ["lang"] = "ru",
            ["scope"] = "all",
            ["v"] = VkConstants.ApiVersion
        };
        p["sig"] = VkSigner.Sign("auth.refreshTokens", p, VkConstants.ClientSecret);
        using var req = new HttpRequestMessage(HttpMethod.Post, VkConstants.ApiBase + "auth.refreshTokens")
        {
            Content = new FormUrlEncodedContent(p)
        };
        req.Headers.TryAddWithoutValidation("User-Agent", _device.UserAgent);
        req.Headers.TryAddWithoutValidation("X-VK-Android-Client", "new");
        req.Headers.TryAddWithoutValidation("X-Get-Processing-Time", "1");
        try
        {
            using var resp = await _http.SendAsync(req, ct).ConfigureAwait(false);
            if ((int)resp.StatusCode >= 500 || (int)resp.StatusCode == 408 || (int)resp.StatusCode == 429)
                return PathResult.NetworkFailed;
            var body = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            if (string.IsNullOrWhiteSpace(body)) return PathResult.NetworkFailed;
            using var doc = JsonDocument.Parse(body);
            var root = doc.RootElement;
            if (root.TryGetProperty("error", out var err))
            {
                var code = err.TryGetProperty("error_code", out var c) ? c.ToString() : "?";
                _log.W(Tag, $"auth.refreshTokens error code={code}");
                return PathResult.VkRejected;
            }
            // { "response": { "success": [{ "user_id", "access_token", "exchange_token" }], "errors": [] } }
            if (!root.TryGetProperty("response", out var r) ||
                !r.TryGetProperty("success", out var success) ||
                success.ValueKind != JsonValueKind.Array || success.GetArrayLength() == 0)
                return PathResult.VkRejected;
            var first = success[0];
            var access = first.TryGetProperty("access_token", out var a) && a.ValueKind == JsonValueKind.String ? a.GetString() : null;
            var exchange = first.TryGetProperty("exchange_token", out var x) && x.ValueKind == JsonValueKind.String ? x.GetString() : null;
            var userId = first.TryGetProperty("user_id", out var u) && u.TryGetInt64(out var uid) ? uid : 0;
            if (string.IsNullOrEmpty(access))
            {
                _log.W(Tag, "auth.refreshTokens: no access_token in response");
                return PathResult.VkRejected;
            }
            var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            if (!TryStoreRefreshed(tokenUsed, s =>
                {
                    s.AccessToken = access;
                    if (userId > 0) s.UserId = userId.ToString();
                    s.TokenCreatedAtMs = now;
                    if (!string.IsNullOrWhiteSpace(exchange)) s.ExchangeToken = exchange;
                }))
                return PathResult.VkRejected; // store discarded (superseded) — caller re-reads the session
            _log.I(Tag, $"auth.refreshTokens ok rotatedExchange={exchange != null}");
            return PathResult.Ok;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"auth.refreshTokens network failure {e.GetType().Name}");
            return PathResult.NetworkFailed;
        }
    }

    private async Task<PathResult> RefreshViaReceiptAsync(string oldToken, bool forceFreshReceipt, CancellationToken ct)
    {
        var receipt = await EnsureReceiptAsync(forceFreshReceipt, ct).ConfigureAwait(false);
        // No receipt = the Google checkin/register3 dance failed — transport,
        // not an authorization verdict.
        if (receipt == null) return PathResult.NetworkFailed;

        // POST, not GET: keeps the token out of the URL line.
        var form = new FormUrlEncodedContent(new Dictionary<string, string>
        {
            ["access_token"] = oldToken,
            ["receipt"] = receipt,
            ["device_id"] = _device.DeviceId,
            ["client_id"] = VkConstants.ClientId,
            ["v"] = VkConstants.ApiVersion
        });
        using var req = new HttpRequestMessage(HttpMethod.Post, VkConstants.ApiBase + "auth.refreshToken") { Content = form };
        req.Headers.TryAddWithoutValidation("User-Agent", _device.UserAgent);
        req.Headers.TryAddWithoutValidation("X-VK-Android-Client", "new");
        req.Headers.TryAddWithoutValidation("X-Get-Processing-Time", "1");
        try
        {
            using var resp = await _http.SendAsync(req, ct).ConfigureAwait(false);
            if ((int)resp.StatusCode >= 500 || (int)resp.StatusCode == 408 || (int)resp.StatusCode == 429)
                return PathResult.NetworkFailed;
            var body = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            if (string.IsNullOrWhiteSpace(body)) return PathResult.NetworkFailed;
            using var doc = JsonDocument.Parse(body);
            if (doc.RootElement.TryGetProperty("error", out var err))
            {
                var code = err.TryGetProperty("error_code", out var c) ? c.ToString() : "?";
                _log.W(Tag, $"auth.refreshToken error code={code}");
                return PathResult.VkRejected;
            }
            var token = doc.RootElement.TryGetProperty("response", out var r) && r.TryGetProperty("token", out var t) &&
                        t.ValueKind == JsonValueKind.String ? t.GetString() : null;
            if (string.IsNullOrEmpty(token) || token == oldToken) return PathResult.VkRejected;
            var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            if (!TryStoreRefreshed(oldToken, s =>
                {
                    s.AccessToken = token;
                    s.TokenCreatedAtMs = now;
                }))
                return PathResult.VkRejected; // store discarded (superseded) — caller re-reads the session
            _log.I(Tag, $"receipt refresh ok (forceFreshReceipt={forceFreshReceipt})");
            return PathResult.Ok;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"auth.refreshToken network failure {e.GetType().Name}");
            return PathResult.NetworkFailed;
        }
    }

    private void ClearReceipt() => _session.Update(s =>
    {
        s.GcmAid = null;
        s.GcmSecurityToken = null;
        s.GcmReceipt = null;
        s.GcmReceiptCreatedAtMs = 0;
    });

    private async Task<string?> EnsureReceiptAsync(bool forceFresh, CancellationToken ct)
    {
        var s = _session.Current;
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (!forceFresh && !string.IsNullOrEmpty(s.GcmReceipt) && s.GcmReceiptCreatedAtMs > 0 &&
            TimeSpan.FromMilliseconds(nowMs - s.GcmReceiptCreatedAtMs) <= ReceiptTtl)
            return s.GcmReceipt;

        // Drop the stale receipt first so a checkin failure can't leave us
        // reusing it indefinitely.
        _session.Update(x => { x.GcmReceipt = null; x.GcmReceiptCreatedAtMs = 0; });

        string aid, secToken;
        s = _session.Current;
        if (!string.IsNullOrEmpty(s.GcmAid) && !string.IsNullOrEmpty(s.GcmSecurityToken))
        {
            aid = s.GcmAid;
            secToken = s.GcmSecurityToken;
        }
        else
        {
            var checkin = await CheckinAsync(ct).ConfigureAwait(false);
            if (checkin == null)
            {
                _log.W(Tag, "Google checkin failed");
                return null;
            }
            (aid, secToken) = checkin.Value;
            _session.Update(x => { x.GcmAid = aid; x.GcmSecurityToken = secToken; });
        }

        var receipt = await GcmRegisterAsync(aid, secToken, ct).ConfigureAwait(false);
        if (receipt == null) return null;
        _session.Update(x => { x.GcmReceipt = receipt; x.GcmReceiptCreatedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(); });
        _log.I(Tag, $"receipt reissued (len={receipt.Length})");
        return receipt;
    }

    private async Task<(string Aid, string SecurityToken)?> CheckinAsync(CancellationToken ct)
    {
        var payload = Hashing.HexToBytes(CheckinRequestHex);
        using var ms = new MemoryStream();
        using (var gz = new GZipStream(ms, CompressionLevel.Optimal, leaveOpen: true)) gz.Write(payload);
        var content = new ByteArrayContent(ms.ToArray());
        content.Headers.ContentType = new MediaTypeHeaderValue("application/x-protobuffer");
        content.Headers.ContentEncoding.Add("gzip");
        using var req = new HttpRequestMessage(HttpMethod.Post, "https://android.clients.google.com/checkin") { Content = content };
        req.Headers.TryAddWithoutValidation("User-Agent", GcmUserAgent);
        try
        {
            using var resp = await _http.SendAsync(req, ct).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode)
            {
                _log.W(Tag, $"checkin HTTP {(int)resp.StatusCode}");
                return null;
            }
            var bytes = await resp.Content.ReadAsByteArrayAsync(ct).ConfigureAwait(false);
            return ParseCheckinResponse(bytes);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"checkin failed: {e.GetType().Name}");
            return null;
        }
    }

    private async Task<string?> GcmRegisterAsync(string aid, string securityToken, CancellationToken ct)
    {
        var appId = RandomString(11);
        var form = new FormUrlEncodedContent(new List<KeyValuePair<string, string>>
        {
            new("X-scope", "GCM"),
            new("X-osv", "34"),
            new("X-subtype", VkGcmSender),
            new("X-app_ver", "51488"),
            new("X-kid", "|ID|1|"),
            new("X-appid", appId),
            new("X-gmsv", "200313005"),
            new("X-cliv", "iid-12211000"),
            new("X-app_ver_name", "8.174.1"),
            new("X-X-kid", "|ID|1|"),
            new("X-subscription", VkGcmSender),
            new("X-X-subscription", VkGcmSender),
            new("X-X-subtype", VkGcmSender),
            new("app", "com.vkontakte.android"),
            new("sender", VkGcmSender),
            new("device", aid),
            new("cert", "48761eef50ee53afc4cc9c5f10e6bde7f8f5b80f"),
            new("app_ver", "51488"),
            new("info", "U_ojcf1ahbQaUO6eTSP7b7WomakK_hY"),
            new("gcm_ver", "200313005"),
            new("plat", "0"),
            new("target_ver", "34")
        });
        using var req = new HttpRequestMessage(HttpMethod.Post, "https://android.clients.google.com/c2dm/register3") { Content = form };
        req.Headers.TryAddWithoutValidation("Authorization", $"AidLogin {aid}:{securityToken}");
        req.Headers.TryAddWithoutValidation("User-Agent", GcmUserAgent);
        try
        {
            using var resp = await _http.SendAsync(req, ct).ConfigureAwait(false);
            var body = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            return ParseRegisterResponse(body, _log);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"register3 failed: {e.GetType().Name}");
            return null;
        }
    }

    internal static string? ParseRegisterResponse(string? body, ILog log)
    {
        if (string.IsNullOrEmpty(body)) return null;
        if (body.StartsWith("Error=", StringComparison.Ordinal))
        {
            // Only the error code — a misclassified success body would leak the receipt.
            var code = body["Error=".Length..].Split(';')[0];
            log.W(Tag, $"register3 error: {(code.Length > 40 ? code[..40] : code)}");
            return null;
        }
        // vodka2 splits on '|ID|1|:'; newer answers are 'token=<receipt>'.
        var idx = body.IndexOf("|ID|1|:", StringComparison.Ordinal);
        if (idx >= 0) return body[(idx + "|ID|1|:".Length)..].Trim();
        if (body.StartsWith("token=", StringComparison.Ordinal)) return body["token=".Length..].Trim();
        return null;
    }

    /// <summary>
    /// Walks the protobuf answer looking for fixed64 fields 7 (AID) and 8
    /// (securityToken). Both are unsigned 64-bit and routinely exceed
    /// long.MaxValue, so they are kept as decimal strings end-to-end.
    /// </summary>
    internal static (string Aid, string SecurityToken)? ParseCheckinResponse(byte[] data)
    {
        var pos = 0;
        string? aid = null, token = null;
        while (pos < data.Length)
        {
            if (!TryReadVarint(data, ref pos, out var tag)) return null;
            var wire = (int)(tag & 7);
            var field = (int)(tag >> 3);
            switch (wire)
            {
                case 0:
                    if (!TryReadVarint(data, ref pos, out _)) return null;
                    break;
                case 1:
                    if (pos + 8 > data.Length) return null;
                    var value = System.Buffers.Binary.BinaryPrimitives.ReadUInt64LittleEndian(data.AsSpan(pos, 8));
                    pos += 8;
                    if (field == 7) aid = new BigInteger(value).ToString();
                    else if (field == 8) token = new BigInteger(value).ToString();
                    if (aid != null && token != null) return (aid, token);
                    break;
                case 2:
                    if (!TryReadVarint(data, ref pos, out var len)) return null;
                    // Guard before trusting the length: a garbage one cast to
                    // int could be negative and move pos BACKWARD, looping
                    // forever over the same bytes.
                    if (len > (ulong)(data.Length - pos)) return null;
                    pos += (int)len;
                    break;
                case 5:
                    if (data.Length - pos < 4) return null;
                    pos += 4;
                    break;
                default:
                    return null;
            }
        }
        return aid != null && token != null ? (aid, token) : null;
    }

    private static bool TryReadVarint(byte[] data, ref int pos, out ulong value)
    {
        value = 0;
        var shift = 0;
        while (pos < data.Length)
        {
            var b = data[pos++];
            value |= (ulong)(b & 0x7F) << shift;
            if ((b & 0x80) == 0) return true;
            shift += 7;
            if (shift > 63) return false;
        }
        return false;
    }

    private static string RandomString(int length)
    {
        Span<char> chars = stackalloc char[length];
        for (var i = 0; i < length; i++) chars[i] = AppIdAlphabet[RandomNumberGenerator.GetInt32(AppIdAlphabet.Length)];
        return new string(chars);
    }
}
