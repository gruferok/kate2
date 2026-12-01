using System.Globalization;
using System.Text.Json;
using Emo.Core.Util;

namespace Emo.Core.Vk;

/// <summary>What the login UI must do next.</summary>
public abstract record LoginOutcome
{
    public sealed record Success(string Token, long UserId, long ExpiresInSec) : LoginOutcome;
    public sealed record NeedCode(string ValidationSid, string? PhoneMask, string? ValidationType) : LoginOutcome;
    public sealed record NeedCaptcha(string CaptchaSid, string CaptchaImg) : LoginOutcome;
    public sealed record WrongCredentials(string Message) : LoginOutcome;
    public sealed record Blocked(string Message) : LoginOutcome;
    public sealed record IoFailure(string Message) : LoginOutcome;
}

/// <summary>
/// Username+password login against oauth.vk.com with the official client's
/// credentials — port of VkAuthLoginClient.kt.
///
/// Flow: POST /token grant_type=password → success, or need_validation (2FA:
/// retry with `code`), or need_captcha (retry with captcha_sid/captcha_key),
/// or invalid_request/invalid_client. Stateless: every retry carries the
/// credentials forward; the password is never kept once the call returns.
/// </summary>
public sealed class VkAuthClient
{
    private const string Tag = "VkAuthLogin";

    private readonly HttpClient _http;
    private readonly ISessionStore _session;
    private readonly DeviceProfile _device;
    private readonly ILog _log;

    public VkAuthClient(HttpClient http, ISessionStore session, DeviceProfile device, ILog log)
    {
        _http = http;
        _session = session;
        _device = device;
        _log = log;
    }

    public Task<LoginOutcome> LoginAsync(string username, string password, CancellationToken ct = default) =>
        RequestAsync(BuildBaseParams(username, password), ct);

    /// <summary>
    /// Validates a manually pasted access token (or OAuth redirect URL) via `users.get`
    /// and replaces the current session cleanly on success.
    /// </summary>
    public async Task<LoginOutcome> VerifyTokenAsync(string rawInput, CancellationToken ct = default)
    {
        var parsed = TokenParser.Parse(rawInput);
        if (string.IsNullOrWhiteSpace(parsed.AccessToken))
            return new LoginOutcome.WrongCredentials("Вставьте access_token или ссылку oauth.vk.com/blank.html#...");

        var p = new Dictionary<string, string>
        {
            ["access_token"] = parsed.AccessToken,
            ["v"] = VkConstants.ApiVersion,
            ["lang"] = "ru",
            ["https"] = "1",
            ["device_id"] = _device.DeviceId,
            ["client_id"] = VkConstants.ClientId
        };
        p["sig"] = VkSigner.Sign("users.get", p, VkConstants.ClientSecret);
        var sorted = new SortedDictionary<string, string>(p, StringComparer.Ordinal);

        using var req = new HttpRequestMessage(HttpMethod.Post, VkConstants.ApiBase + "users.get")
        {
            Content = new FormUrlEncodedContent(sorted)
        };
        req.Headers.TryAddWithoutValidation("User-Agent", _device.UserAgent);
        req.Headers.TryAddWithoutValidation("Accept", "application/json");
        req.Headers.TryAddWithoutValidation("X-VK-Android-Client", "new");
        req.Headers.TryAddWithoutValidation("X-Get-Processing-Time", "1");

        string body;
        int status;
        try
        {
            using var resp = await _http.SendAsync(req, ct).ConfigureAwait(false);
            status = (int)resp.StatusCode;
            body = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"verifyToken: network failure {e.GetType().Name}");
            return new LoginOutcome.IoFailure(Redactor.Scrub(e.Message));
        }

        if (string.IsNullOrWhiteSpace(body))
        {
            _log.W(Tag, $"verifyToken: empty body http={status}");
            return new LoginOutcome.IoFailure($"пустой ответ (HTTP {status})");
        }

        try
        {
            using var doc = JsonDocument.Parse(body);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
                return new LoginOutcome.IoFailure("VK ответил мусором");

            if (root.TryGetProperty("error", out var err) && err.ValueKind == JsonValueKind.Object)
            {
                var code = Long(err, "error_code") ?? 0;
                var msg = Str(err, "error_msg") ?? "";
                if (code == 5) return new LoginOutcome.WrongCredentials("Токен недействителен или устарел");
                return new LoginOutcome.Blocked(string.IsNullOrWhiteSpace(msg) ? $"Ошибка VK ({code})" : msg);
            }

            if (root.TryGetProperty("response", out var respEl) && respEl.ValueKind == JsonValueKind.Array && respEl.GetArrayLength() > 0)
            {
                var u = respEl[0];
                var userId = Long(u, "id") ?? 0;
                if (userId <= 0) return new LoginOutcome.WrongCredentials("Токен не вернул user_id");
                var firstName = Str(u, "first_name") ?? "";
                var lastName = Str(u, "last_name") ?? "";
                var fullName = $"{firstName} {lastName}".Trim();
                var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                _session.Update(s =>
                {
                    s.AccessToken = parsed.AccessToken;
                    s.UserId = userId.ToString(CultureInfo.InvariantCulture);
                    s.TokenCreatedAtMs = now;
                    s.ExchangeToken = null;
                    s.GcmAid = null;
                    s.GcmSecurityToken = null;
                    s.GcmReceipt = null;
                    s.GcmReceiptCreatedAtMs = 0;
                    s.UserName = fullName.Length > 0 ? fullName : null;
                });
                _log.I(Tag, $"verifyToken: ok userId={userId}");
                return new LoginOutcome.Success(parsed.AccessToken, userId, 0);
            }
            return new LoginOutcome.WrongCredentials("Токен недействителен");
        }
        catch (JsonException)
        {
            _log.W(Tag, "verifyToken: malformed JSON");
            return new LoginOutcome.IoFailure("VK ответил мусором");
        }
    }

    /// <summary>Retry after the user typed the 2FA SMS / authenticator code.</summary>
    public Task<LoginOutcome> LoginWithCodeAsync(string username, string password, string code, CancellationToken ct = default)
    {
        var p = BuildBaseParams(username, password);
        p["code"] = code.Trim();
        return RequestAsync(p, ct);
    }

    /// <summary>Retry after the user solved the captcha (optionally carrying the 2FA code forward).</summary>
    public Task<LoginOutcome> LoginWithCaptchaAsync(string username, string password, string captchaSid, string captchaKey,
        string? code = null, CancellationToken ct = default)
    {
        var p = BuildBaseParams(username, password);
        p["captcha_sid"] = captchaSid;
        p["captcha_key"] = captchaKey.Trim();
        if (!string.IsNullOrWhiteSpace(code)) p["code"] = code.Trim();
        return RequestAsync(p, ct);
    }

    internal Dictionary<string, string> BuildBaseParams(string username, string password) => new()
    {
        ["grant_type"] = "password",
        ["client_id"] = VkConstants.ClientId,
        ["client_secret"] = VkConstants.ClientSecret,
        ["username"] = username.Trim(),
        ["password"] = password,
        ["2fa_supported"] = "1",
        ["scope"] = "all",
        ["v"] = VkConstants.ApiVersion,
        // Must be the same device_id every later API call sends; a mismatch is
        // what got freshly-issued tokens killed on the mobile client.
        ["device_id"] = _device.DeviceId,
        ["libverify_support"] = "1",
        ["force_sms"] = "1",
        ["lang"] = "ru"
    };

    private async Task<LoginOutcome> RequestAsync(Dictionary<string, string> p, CancellationToken ct)
    {
        // POST body keeps the password out of the URL — proxies and access logs
        // only ever see the path.
        using var req = new HttpRequestMessage(HttpMethod.Post, VkConstants.OAuthTokenUrl)
        {
            Content = new FormUrlEncodedContent(p)
        };
        req.Headers.TryAddWithoutValidation("User-Agent", _device.UserAgent);
        // The official app's global interceptor adds these to /token too;
        // without them VK serves degraded answers (captcha-not-supported,
        // immediately-expired tokens).
        req.Headers.TryAddWithoutValidation("X-VK-Android-Client", "new");
        req.Headers.TryAddWithoutValidation("X-Get-Processing-Time", "1");
        req.Headers.TryAddWithoutValidation("Accept", "application/json");

        string body;
        int status;
        try
        {
            // VK answers 401 with a JSON error body for 2FA/captcha, so the
            // status code alone says nothing — always read the body.
            using var resp = await _http.SendAsync(req, ct).ConfigureAwait(false);
            status = (int)resp.StatusCode;
            body = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"login: network failure {e.GetType().Name}");
            return new LoginOutcome.IoFailure(Redactor.Scrub(e.Message));
        }
        if (string.IsNullOrWhiteSpace(body))
        {
            _log.W(Tag, $"login: empty body http={status}");
            return new LoginOutcome.IoFailure($"пустой ответ (HTTP {status})");
        }
        return ParseResponse(body);
    }

    internal LoginOutcome ParseResponse(string body)
    {
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(body);
        }
        catch (JsonException)
        {
            _log.W(Tag, "login: malformed JSON");
            return new LoginOutcome.IoFailure("VK ответил мусором");
        }
        using (doc)
        {
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return new LoginOutcome.IoFailure("VK ответил мусором");

            var token = Str(root, "access_token");
            if (!string.IsNullOrEmpty(token))
            {
                var userId = Long(root, "user_id") ?? 0;
                var expires = Long(root, "expires_in") ?? 86_400;
                // Captured so the next refresh can use auth.refreshTokens instead
                // of the legacy FCM-receipt dance.
                var exchange = Str(root, "exchange_token") ?? Str(root, "webview_refresh_token");
                var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                _session.Update(s =>
                {
                    // Mirror of Android SessionTokens.isAccountChanged: a
                    // change of account means BOTH ids are known and different.
                    // An unknown id (absent / 0) is "unknown", not a change —
                    // wiping the exchange rotator for the same live account is
                    // the K-05 bug that demoted every later refresh to the
                    // flaky FCM-receipt path and ended in "user must re-auth".
                    var storedKnown = long.TryParse(s.UserId, System.Globalization.NumberStyles.Integer,
                        System.Globalization.CultureInfo.InvariantCulture, out var storedId) && storedId > 0;
                    var accountChanged = storedKnown && userId > 0 && storedId != userId;

                    // SessionTokens.resolveExchangeToken: a non-blank incoming
                    // rotator always wins (it was just rotated); on an account
                    // change the old one must not survive; otherwise keep it.
                    s.AccessToken = token;
                    // "0" means "not provided" — overwriting a good id with it
                    // made the next refresh look like an account change.
                    s.UserId = userId > 0 ? userId.ToString() : null;
                    s.TokenCreatedAtMs = now;
                    s.ExchangeToken = !string.IsNullOrWhiteSpace(exchange)
                        ? exchange : accountChanged ? null : s.ExchangeToken;
                    if (accountChanged)
                    {
                        // The old account's refresh material must not survive.
                        s.GcmAid = null;
                        s.GcmSecurityToken = null;
                        s.GcmReceipt = null;
                        s.GcmReceiptCreatedAtMs = 0;
                        s.UserName = null;
                    }
                });
                _log.I(Tag, $"login: success userId={userId} expires={expires}s exchange={(exchange?.Length ?? 0) > 0}");
                return new LoginOutcome.Success(token, userId, expires);
            }

            var error = Str(root, "error") ?? "";
            var description = Str(root, "error_description") ?? "";
            switch (error)
            {
                case "need_validation":
                    var vtype = Str(root, "validation_type");
                    _log.I(Tag, $"login: need 2FA type={vtype}");
                    return new LoginOutcome.NeedCode(Str(root, "validation_sid") ?? "", Str(root, "phone_mask"), vtype);
                case "need_captcha":
                    var sid = Str(root, "captcha_sid") ?? (root.TryGetProperty("captcha_sid", out var sidEl) ? sidEl.ToString() : "");
                    // Truncated sid only: the full value plus a leaked answer could replay the bypass.
                    _log.I(Tag, $"login: need captcha sid=…{(sid.Length > 4 ? sid[^4..] : sid)}");
                    return new LoginOutcome.NeedCaptcha(sid, Str(root, "captcha_img") ?? "");
                case "invalid_request":
                case "invalid_client":
                    var errType = Str(root, "error_type") ?? "";
                    // Code check first: a wrong 2FA code comes back as e.g.
                    // "otp_format_is_incorrect"/"wrong_otp", which the generic
                    // "incorrect" test below would misreport as a bad password.
                    if (errType.Contains("otp", StringComparison.OrdinalIgnoreCase) ||
                        errType.Contains("code", StringComparison.OrdinalIgnoreCase))
                        return new LoginOutcome.WrongCredentials("Неверный код подтверждения");
                    if (errType.Contains("password", StringComparison.OrdinalIgnoreCase) ||
                        errType.Contains("incorrect", StringComparison.OrdinalIgnoreCase) ||
                        description.Contains("password", StringComparison.OrdinalIgnoreCase))
                        return new LoginOutcome.WrongCredentials("Неверный логин или пароль");
                    return new LoginOutcome.Blocked(string.IsNullOrWhiteSpace(description) ? $"VK отклонил запрос: {error}" : description);
                default:
                    // Never echo the raw body: VK sometimes reflects request params
                    // (including the password) in error answers.
                    _log.W(Tag, $"login: unknown error={error}");
                    return new LoginOutcome.Blocked(string.IsNullOrWhiteSpace(description) ? $"Ошибка VK: {error}" : description);
            }
        }
    }

    private static string? Str(JsonElement o, string name) =>
        o.TryGetProperty(name, out var e) && e.ValueKind == JsonValueKind.String && e.GetString() is { Length: > 0 } s ? s : null;

    private static long? Long(JsonElement o, string name)
    {
        if (!o.TryGetProperty(name, out var e)) return null;
        if (e.ValueKind == JsonValueKind.Number && e.TryGetInt64(out var v)) return v;
        if (e.ValueKind == JsonValueKind.String && long.TryParse(e.GetString(), out var sv)) return sv;
        return null;
    }
}
