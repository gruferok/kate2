using System.Globalization;
using System.Text;
using System.Text.Json;
using Emo.Core.Util;

namespace Emo.Core.Vk;

/// <summary>What the login UI must do next.</summary>
public abstract record LoginOutcome
{
    public sealed record Success(string Token, long UserId, long ExpiresInSec) : LoginOutcome;
    public sealed record NeedCode(
        string ValidationSid,
        string? PhoneMask,
        string? ValidationType,
        string? InfoMessage = null,
        bool CanSwitchToSms = false,
        bool CanResend = true) : LoginOutcome;
    public sealed record NeedPassword(string? Message) : LoginOutcome;
    public sealed record NeedCaptcha(string CaptchaSid, string CaptchaImg) : LoginOutcome;
    public sealed record NeedWebCaptcha(string RedirectUri, string CaptchaSid, string CaptchaImg) : LoginOutcome;
    public sealed record WrongCredentials(string Message) : LoginOutcome;
    public sealed record Blocked(string Message) : LoginOutcome;
    public sealed record IoFailure(string Message) : LoginOutcome;
}

/// <summary>
/// Multi-step official VK Android authentication flow (`client_id=2274003`,
/// `VKAndroidApp/8.174.1-51488`, `X-VK-Android-Client: new`).
///
/// Direct `oauth.vk.com/token?grant_type=password` triggers flood control
/// (`error_code=9`) on phone/password logins; this client walks the official
/// `get_anonym_token` -> `auth.validateAccount` -> `ecosystem.*` -> `/token`
/// (`without_password` or `tg_flow`) state machine and resumes cleanly from
/// `id.vk.com/not_robot_captcha` or classic image captchas at any stage.
/// </summary>
public sealed class VkAuthClient
{
    private const string Tag = "VkAuthLogin";
    private const string SupportedWays = "password,sms,push,callreset,email,codegen,reserve_code";
    private static readonly string[] OtpPriority = { "push", "sms", "callreset", "email", "codegen" };
    private static readonly int[] AnonymExpiredCodes = { 5, 1114, 1116 };
    private const long AnonymRefreshMarginSec = 300;
    private const long DefaultAnonymTtlSec = 1800;

    internal enum PendingStage
    {
        ValidateAccount,
        GetVerificationMethods,
        SendOtp,
        CheckOtp,
        OAuthToken,
        OAuthDirect
    }

    private sealed class AuthFlowContext
    {
        public string Sid { get; set; } = "";
        public string Username { get; set; } = "";
        public string Password { get; set; } = "";
        public PendingStage PendingStage { get; set; } = PendingStage.ValidateAccount;
        public string SelectedMethod { get; set; } = "";
        public List<string> AvailableMethods { get; set; } = new();
        public string? InfoMessage { get; set; }
        public bool CanSkipPassword { get; set; } = true;
        public string OAuthGrantType { get; set; } = "without_password";
        public string SmsCode { get; set; } = "";
        public string? CaptchaSuccessToken { get; set; }
        public string? CaptchaSid { get; set; }
        public string? CaptchaKey { get; set; }
    }

    private readonly HttpClient _http;
    private readonly ISessionStore _session;
    private readonly DeviceProfile _device;
    private readonly ILog _log;
    private readonly object _stateLock = new();
    private readonly object _anonymLock = new();

    private AuthFlowContext? _flowCtx;
    private string? _cachedAnonymToken;
    private long _cachedAnonymExpEpochSec;
    private string? _cachedAnonymDeviceId;

    public VkAuthClient(HttpClient http, ISessionStore session, DeviceProfile device, ILog log)
    {
        _http = http;
        _session = session;
        _device = device;
        _log = log;
    }

    public Task<LoginOutcome> LoginAsync(string username, string password, CancellationToken ct = default)
    {
        var ctx = new AuthFlowContext
        {
            Sid = Guid.NewGuid().ToString(),
            Username = username.Trim(),
            Password = password
        };
        lock (_stateLock) _flowCtx = ctx;
        return RunValidateAccountAsync(ctx, ct);
    }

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
        AddOfficialHeaders(req);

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
                var first = Str(u, "first_name") ?? "";
                var last = Str(u, "last_name") ?? "";
                var fullName = $"{first} {last}".Trim();
                var userIdStr = userId > 0 ? userId.ToString(CultureInfo.InvariantCulture) : parsed.UserId;
                var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

                _session.Update(s =>
                {
                    s.AccessToken = parsed.AccessToken;
                    s.UserId = userIdStr;
                    s.TokenCreatedAtMs = now;
                    s.ExchangeToken = null;
                    s.GcmAid = null;
                    s.GcmSecurityToken = null;
                    s.GcmReceipt = null;
                    s.GcmReceiptCreatedAtMs = 0;
                    s.UserName = string.IsNullOrWhiteSpace(fullName) ? null : fullName;
                });
                ClearFlow();
                _log.I(Tag, $"verifyToken: success userId={userIdStr}");
                return new LoginOutcome.Success(parsed.AccessToken, userId, 0);
            }
            return new LoginOutcome.IoFailure("VK вернул неожиданный ответ при проверке токена");
        }
        catch (JsonException)
        {
            _log.W(Tag, "verifyToken: malformed JSON");
            return new LoginOutcome.IoFailure("VK ответил мусором");
        }
    }

    public Task<LoginOutcome> LoginWithCodeAsync(string username, string password, string code, CancellationToken ct = default)
    {
        var cleanCode = code.Trim();
        AuthFlowContext? ctx;
        lock (_stateLock)
        {
            ctx = _flowCtx;
            if (ctx != null)
            {
                if (!string.IsNullOrEmpty(password)) ctx.Password = password;
                ctx.SmsCode = cleanCode;
            }
        }
        if (ctx == null || ctx.PendingStage == PendingStage.OAuthDirect)
        {
            return RequestOAuthAsync(BuildBaseParams(ctx?.Username ?? username, ctx?.Password ?? password,
                new Dictionary<string, string> { ["code"] = cleanCode }), ct);
        }
        ctx.PendingStage = PendingStage.CheckOtp;
        return RunCheckOtpAsync(ctx, cleanCode, ct);
    }

    public Task<LoginOutcome> SubmitPasswordStepAsync(string password, CancellationToken ct = default)
    {
        AuthFlowContext? ctx;
        lock (_stateLock) ctx = _flowCtx;
        if (ctx == null)
            return Task.FromResult<LoginOutcome>(new LoginOutcome.Blocked("Сессия авторизации сброшена, начните вход заново"));

        ctx.Password = password;
        ctx.OAuthGrantType = "password";
        ctx.PendingStage = PendingStage.OAuthToken;
        return RunOAuthTokenAsync(ctx, "password", useTgFlow: true, ct);
    }

    public Task<LoginOutcome> ResendOtpAsync(bool preferSms = false, CancellationToken ct = default)
    {
        AuthFlowContext? ctx;
        lock (_stateLock) ctx = _flowCtx;
        if (ctx == null)
            return Task.FromResult<LoginOutcome>(new LoginOutcome.Blocked("Сессия авторизации сброшена, начните вход заново"));

        var targetMethod = preferSms && ctx.AvailableMethods.Contains("sms")
            ? "sms"
            : !string.IsNullOrWhiteSpace(ctx.SelectedMethod)
                ? ctx.SelectedMethod
                : ctx.AvailableMethods.FirstOrDefault() ?? "sms";

        ctx.SelectedMethod = targetMethod;
        ctx.PendingStage = PendingStage.SendOtp;
        return RunSendOtpAsync(ctx, targetMethod, ct);
    }

    public Task<LoginOutcome> SubmitWebCaptchaAsync(string successToken, CancellationToken ct = default)
    {
        AuthFlowContext? ctx;
        lock (_stateLock) ctx = _flowCtx;
        if (ctx == null)
            return Task.FromResult<LoginOutcome>(new LoginOutcome.Blocked("Сессия авторизации сброшена, начните вход заново"));

        ctx.CaptchaSuccessToken = successToken.Trim();
        ctx.CaptchaSid = null;
        ctx.CaptchaKey = null;
        return ResumePendingStageAsync(ctx, ct);
    }

    public Task<LoginOutcome> LoginWithCaptchaAsync(
        string username, string password, string captchaSid, string captchaKey, string? smsCode = null, CancellationToken ct = default)
    {
        AuthFlowContext? ctx;
        lock (_stateLock) ctx = _flowCtx;
        if (ctx == null || ctx.PendingStage == PendingStage.OAuthDirect)
        {
            var extra = new Dictionary<string, string>
            {
                ["captcha_sid"] = captchaSid.Trim(),
                ["captcha_key"] = captchaKey.Trim()
            };
            if (!string.IsNullOrWhiteSpace(smsCode)) extra["code"] = smsCode.Trim();
            return RequestOAuthAsync(BuildBaseParams(ctx?.Username ?? username, ctx?.Password ?? password, extra), ct);
        }
        ctx.CaptchaSuccessToken = null;
        ctx.CaptchaSid = captchaSid.Trim();
        ctx.CaptchaKey = captchaKey.Trim();
        if (!string.IsNullOrWhiteSpace(smsCode)) ctx.SmsCode = smsCode.Trim();
        return ResumePendingStageAsync(ctx, ct);
    }

    public void ClearFlow()
    {
        lock (_stateLock)
        {
            if (_flowCtx != null) _flowCtx.Password = "";
            _flowCtx = null;
        }
    }

    internal Dictionary<string, string> BuildBaseParams(string username, string password, Dictionary<string, string>? extra = null)
    {
        var p = new Dictionary<string, string>
        {
            ["grant_type"] = "password",
            ["client_id"] = VkConstants.ClientId,
            ["client_secret"] = VkConstants.ClientSecret,
            ["username"] = username.Trim(),
            ["password"] = password,
            ["2fa_supported"] = "1",
            ["scope"] = "all",
            ["v"] = VkConstants.ApiVersion,
            ["device_id"] = _device.DeviceId,
            ["libverify_support"] = "1",
            ["force_sms"] = "1",
            ["lang"] = "ru"
        };
        if (extra != null)
        {
            foreach (var kv in extra) p[kv.Key] = kv.Value;
        }
        return p;
    }

    private Task<LoginOutcome> ResumePendingStageAsync(AuthFlowContext ctx, CancellationToken ct)
    {
        return ctx.PendingStage switch
        {
            PendingStage.ValidateAccount => RunValidateAccountAsync(ctx, ct),
            PendingStage.GetVerificationMethods => RunGetVerificationMethodsAsync(ctx, ct),
            PendingStage.SendOtp => RunSendOtpAsync(ctx, string.IsNullOrWhiteSpace(ctx.SelectedMethod) ? "sms" : ctx.SelectedMethod, ct),
            PendingStage.CheckOtp => RunCheckOtpAsync(ctx, ctx.SmsCode, ct),
            PendingStage.OAuthToken => RunOAuthTokenAsync(ctx, ctx.OAuthGrantType, useTgFlow: ctx.OAuthGrantType == "password", ct),
            PendingStage.OAuthDirect => ResumeDirectOAuthAsync(ctx, ct),
            _ => RunValidateAccountAsync(ctx, ct)
        };
    }

    private Task<LoginOutcome> ResumeDirectOAuthAsync(AuthFlowContext ctx, CancellationToken ct)
    {
        var extra = ConsumeCaptcha(ctx);
        if (!string.IsNullOrWhiteSpace(ctx.SmsCode)) extra["code"] = ctx.SmsCode;
        return RequestOAuthAsync(BuildBaseParams(ctx.Username, ctx.Password, extra), ct);
    }

    private static Dictionary<string, string> ConsumeCaptcha(AuthFlowContext ctx)
    {
        var dict = new Dictionary<string, string>();
        if (!string.IsNullOrWhiteSpace(ctx.CaptchaSuccessToken))
            dict["success_token"] = ctx.CaptchaSuccessToken!;
        if (!string.IsNullOrWhiteSpace(ctx.CaptchaSid) && !string.IsNullOrWhiteSpace(ctx.CaptchaKey))
        {
            dict["captcha_sid"] = ctx.CaptchaSid!;
            dict["captcha_key"] = ctx.CaptchaKey!;
        }
        ctx.CaptchaSuccessToken = null;
        ctx.CaptchaSid = null;
        ctx.CaptchaKey = null;
        return dict;
    }

    private async Task<LoginOutcome> RunValidateAccountAsync(AuthFlowContext ctx, CancellationToken ct)
    {
        ctx.PendingStage = PendingStage.ValidateAccount;
        var p = new Dictionary<string, string>
        {
            ["flow_type"] = "auth_without_password",
            ["supported_ways"] = SupportedWays,
            ["login"] = ctx.Username,
            ["sid"] = ctx.Sid
        };
        foreach (var kv in ConsumeCaptcha(ctx)) p[kv.Key] = kv.Value;

        var (doc, fail) = await CallVkApiMethodAsync("auth.validateAccount", p, allowAnonymRetry: true, ct).ConfigureAwait(false);
        if (fail != null) return fail;

        using (doc!)
        {
            var resp = doc.RootElement.GetProperty("response");
            if (Str(resp, "sid") is { } newSid) ctx.Sid = newSid;
            if (Bool(resp, "can_skip_password") is { } canSkip) ctx.CanSkipPassword = canSkip;
            if (Str(resp, "info") is { } info) ctx.InfoMessage = info;

            var nextStep = Str(resp, "next_step") ?? "";
            var result = Str(resp, "result") ?? "";
            if (nextStep == "password" || result == "need_password")
            {
                ctx.OAuthGrantType = "password";
                if (!string.IsNullOrEmpty(ctx.Password))
                    return await RunOAuthTokenAsync(ctx, "password", useTgFlow: true, ct).ConfigureAwait(false);

                ctx.PendingStage = PendingStage.OAuthToken;
                return new LoginOutcome.NeedPassword(ctx.InfoMessage ?? "Введите пароль от аккаунта VK");
            }

            if (nextStep == "oauth_token")
            {
                if (!ctx.CanSkipPassword)
                {
                    ctx.OAuthGrantType = "password";
                    if (!string.IsNullOrEmpty(ctx.Password))
                        return await RunOAuthTokenAsync(ctx, "password", useTgFlow: true, ct).ConfigureAwait(false);

                    ctx.PendingStage = PendingStage.OAuthToken;
                    return new LoginOutcome.NeedPassword(ctx.InfoMessage ?? "Введите пароль от аккаунта VK");
                }
                ctx.OAuthGrantType = "without_password";
                return await RunOAuthTokenAsync(ctx, "without_password", useTgFlow: false, ct).ConfigureAwait(false);
            }

            if (resp.TryGetProperty("methods", out var methodsEl) || resp.TryGetProperty("verification_methods", out methodsEl))
            {
                var inline = ParseMethods(methodsEl);
                if (inline.Count > 0)
                    return await HandleMethodsListAsync(ctx, inline, ct).ConfigureAwait(false);
            }
        }

        return await RunGetVerificationMethodsAsync(ctx, ct).ConfigureAwait(false);
    }

    private async Task<LoginOutcome> RunGetVerificationMethodsAsync(AuthFlowContext ctx, CancellationToken ct)
    {
        ctx.PendingStage = PendingStage.GetVerificationMethods;
        var p = new Dictionary<string, string> { ["sid"] = ctx.Sid };
        foreach (var kv in ConsumeCaptcha(ctx)) p[kv.Key] = kv.Value;

        var (doc, fail) = await CallVkApiMethodAsync("ecosystem.getVerificationMethods", p, allowAnonymRetry: true, ct).ConfigureAwait(false);
        if (fail != null) return fail;

        List<VerificationMethodInfo> methods;
        using (doc!)
        {
            var resp = doc.RootElement.GetProperty("response");
            methods = resp.TryGetProperty("methods", out var methodsEl) ? ParseMethods(methodsEl) : new();
        }
        return await HandleMethodsListAsync(ctx, methods, ct).ConfigureAwait(false);
    }

    private async Task<LoginOutcome> HandleMethodsListAsync(AuthFlowContext ctx, List<VerificationMethodInfo> methods, CancellationToken ct)
    {
        var names = methods.Select(m => m.Name).ToList();
        ctx.AvailableMethods = names;
        var preferred = OtpPriority.FirstOrDefault(candidate => names.Contains(candidate));
        if (preferred != null)
        {
            var info = methods.FirstOrDefault(m => m.Name == preferred)?.Info;
            if (!string.IsNullOrWhiteSpace(info)) ctx.InfoMessage = info;
            ctx.SelectedMethod = preferred;
            return await RunSendOtpAsync(ctx, preferred, ct).ConfigureAwait(false);
        }

        if (names.Contains("password") || !string.IsNullOrEmpty(ctx.Password))
        {
            ctx.OAuthGrantType = "password";
            if (!string.IsNullOrEmpty(ctx.Password))
                return await RunOAuthTokenAsync(ctx, "password", useTgFlow: true, ct).ConfigureAwait(false);

            ctx.PendingStage = PendingStage.OAuthToken;
            return new LoginOutcome.NeedPassword(ctx.InfoMessage ?? "Этот аккаунт требует ввода пароля");
        }

        return new LoginOutcome.Blocked("VK не вернул доступные способы подтверждения входа");
    }

    private async Task<LoginOutcome> RunSendOtpAsync(AuthFlowContext ctx, string method, CancellationToken ct)
    {
        ctx.PendingStage = PendingStage.SendOtp;
        ctx.SelectedMethod = method;
        if (method == "codegen")
        {
            ctx.PendingStage = PendingStage.CheckOtp;
            return new LoginOutcome.NeedCode(
                ValidationSid: ctx.Sid,
                PhoneMask: ctx.InfoMessage,
                ValidationType: "app",
                InfoMessage: ctx.InfoMessage ?? "Введите код из приложения-аутентификатора",
                CanSwitchToSms: ctx.AvailableMethods.Contains("sms"),
                CanResend: false);
        }

        var apiMethod = method switch
        {
            "push" => "ecosystem.sendOtpPush",
            "sms" => "ecosystem.sendOtpSms",
            "callreset" => "ecosystem.sendOtpCallReset",
            "email" => "ecosystem.sendOtpEmail",
            _ => "ecosystem.sendOtpSms"
        };

        var p = new Dictionary<string, string> { ["sid"] = ctx.Sid };
        foreach (var kv in ConsumeCaptcha(ctx)) p[kv.Key] = kv.Value;

        var (doc, fail) = await CallVkApiMethodAsync(apiMethod, p, allowAnonymRetry: true, ct).ConfigureAwait(false);
        if (fail != null)
        {
            if (method == "push" && ctx.AvailableMethods.Contains("sms") &&
                fail is not LoginOutcome.NeedCaptcha and not LoginOutcome.NeedWebCaptcha and not LoginOutcome.IoFailure)
            {
                _log.I(Tag, "sendOtpPush unavailable, falling back to sendOtpSms");
                return await RunSendOtpAsync(ctx, "sms", ct).ConfigureAwait(false);
            }
            return fail;
        }

        using (doc!)
        {
            var resp = doc.RootElement.GetProperty("response");
            var phoneMask = Str(resp, "phone_mask") ?? Str(resp, "phone") ?? ctx.InfoMessage;
            var info = Str(resp, "info") ?? Str(resp, "description") ?? ctx.InfoMessage;
            ctx.PendingStage = PendingStage.CheckOtp;
            return new LoginOutcome.NeedCode(
                ValidationSid: ctx.Sid,
                PhoneMask: phoneMask,
                ValidationType: method,
                InfoMessage: info,
                CanSwitchToSms: method != "sms" && ctx.AvailableMethods.Contains("sms"),
                CanResend: method is "sms" or "push" or "callreset" or "email");
        }
    }

    private async Task<LoginOutcome> RunCheckOtpAsync(AuthFlowContext ctx, string code, CancellationToken ct)
    {
        ctx.PendingStage = PendingStage.CheckOtp;
        var p = new Dictionary<string, string>
        {
            ["sid"] = ctx.Sid,
            ["verification_method"] = string.IsNullOrWhiteSpace(ctx.SelectedMethod) ? "sms" : ctx.SelectedMethod,
            ["code"] = code
        };
        foreach (var kv in ConsumeCaptcha(ctx)) p[kv.Key] = kv.Value;

        var (doc, fail) = await CallVkApiMethodAsync("ecosystem.checkOtp", p, allowAnonymRetry: true, ct).ConfigureAwait(false);
        if (fail != null) return fail;

        string? directToken;
        string? rawClone = null;
        using (doc!)
        {
            var resp = doc.RootElement.GetProperty("response");
            if (Str(resp, "sid") is { } newSid) ctx.Sid = newSid;
            if (Bool(resp, "can_skip_password") is { } canSkip) ctx.CanSkipPassword = canSkip;
            var nextStep = Str(resp, "next_step") ?? "";
            directToken = Str(resp, "access_token");
            if (!string.IsNullOrWhiteSpace(directToken)) rawClone = resp.GetRawText();

            if (rawClone == null)
            {
                var needsPassword = !ctx.CanSkipPassword || nextStep == "password";
                if (needsPassword)
                {
                    ctx.OAuthGrantType = "password";
                    if (string.IsNullOrEmpty(ctx.Password))
                    {
                        ctx.PendingStage = PendingStage.OAuthToken;
                        return new LoginOutcome.NeedPassword("Этот аккаунт требует ввода пароля");
                    }
                }
                else
                {
                    ctx.OAuthGrantType = "without_password";
                }
            }
        }

        if (rawClone != null) return ParseResponse(rawClone);
        return await RunOAuthTokenAsync(ctx, ctx.OAuthGrantType, useTgFlow: ctx.OAuthGrantType == "password", ct).ConfigureAwait(false);
    }

    private async Task<LoginOutcome> RunOAuthTokenAsync(AuthFlowContext ctx, string grantType, bool useTgFlow, CancellationToken ct)
    {
        ctx.PendingStage = PendingStage.OAuthToken;
        ctx.OAuthGrantType = grantType;
        var anonymToken = await ObtainAnonymTokenAsync(forceRefresh: false, ct).ConfigureAwait(false);

        var p = new Dictionary<string, string>
        {
            ["grant_type"] = grantType,
            ["client_id"] = VkConstants.ClientId,
            ["client_secret"] = VkConstants.ClientSecret,
            ["device_id"] = _device.DeviceId,
            ["scope"] = "all",
            ["2fa_supported"] = "1",
            ["v"] = VkConstants.AuthApiVersion,
            ["lang"] = "ru",
            ["sid"] = ctx.Sid
        };
        if (!string.IsNullOrWhiteSpace(anonymToken)) p["anonymous_token"] = anonymToken;
        if (!string.IsNullOrWhiteSpace(ctx.Username)) p["username"] = ctx.Username;
        if (grantType == "password")
        {
            p["password"] = ctx.Password;
            if (useTgFlow)
            {
                p["flow_type"] = "tg_flow";
                p["vk_connect_auth"] = "1";
            }
            if (!string.IsNullOrWhiteSpace(ctx.SmsCode)) p["code"] = ctx.SmsCode;
        }
        foreach (var kv in ConsumeCaptcha(ctx)) p[kv.Key] = kv.Value;

        return await RequestOAuthAsync(p, ct).ConfigureAwait(false);
    }

    private async Task<string?> ObtainAnonymTokenAsync(bool forceRefresh, CancellationToken ct)
    {
        var nowSec = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        lock (_anonymLock)
        {
            if (!forceRefresh &&
                _cachedAnonymToken != null &&
                _cachedAnonymDeviceId == _device.DeviceId &&
                nowSec + AnonymRefreshMarginSec < _cachedAnonymExpEpochSec)
            {
                return _cachedAnonymToken;
            }
        }

        var form = new Dictionary<string, string>
        {
            ["client_id"] = VkConstants.ClientId,
            ["api_id"] = VkConstants.ClientId,
            ["client_secret"] = VkConstants.ClientSecret,
            ["device_id"] = _device.DeviceId,
            ["v"] = VkConstants.AuthApiVersion
        };
        using var req = new HttpRequestMessage(HttpMethod.Post, VkConstants.OAuthAnonymTokenUrl)
        {
            Content = new FormUrlEncodedContent(form)
        };
        AddOfficialHeaders(req);

        string body;
        try
        {
            using var resp = await _http.SendAsync(req, ct).ConfigureAwait(false);
            body = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"get_anonym_token failed: {e.GetType().Name}");
            return null;
        }

        try
        {
            using var doc = JsonDocument.Parse(body);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return null;
            var token = Str(root, "token") ?? Str(root, "access_token");
            if (string.IsNullOrWhiteSpace(token)) return null;
            var exp = ParseJwtExpEpochSec(token) ?? (nowSec + DefaultAnonymTtlSec);
            lock (_anonymLock)
            {
                _cachedAnonymToken = token;
                _cachedAnonymExpEpochSec = exp;
                _cachedAnonymDeviceId = _device.DeviceId;
            }
            return token;
        }
        catch (JsonException)
        {
            return null;
        }
    }

    private void InvalidateAnonymToken()
    {
        lock (_anonymLock)
        {
            _cachedAnonymToken = null;
            _cachedAnonymExpEpochSec = 0;
        }
    }

    private async Task<(JsonDocument? Doc, LoginOutcome? Fail)> CallVkApiMethodAsync(
        string method, Dictionary<string, string> parameters, bool allowAnonymRetry, CancellationToken ct)
    {
        var anonymToken = await ObtainAnonymTokenAsync(forceRefresh: false, ct).ConfigureAwait(false);
        if (string.IsNullOrWhiteSpace(anonymToken))
            return (null, new LoginOutcome.IoFailure("Не удалось получить anonymous_token VK"));

        var p = new Dictionary<string, string>(parameters)
        {
            ["device_id"] = _device.DeviceId,
            ["client_id"] = VkConstants.ClientId,
            ["access_token"] = anonymToken,
            ["v"] = VkConstants.AuthApiVersion,
            ["lang"] = "ru"
        };

        using var req = new HttpRequestMessage(HttpMethod.Post, VkConstants.ApiBase + method)
        {
            Content = new FormUrlEncodedContent(p)
        };
        AddOfficialHeaders(req);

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
            _log.W(Tag, $"{method}: network failure {e.GetType().Name}");
            return (null, new LoginOutcome.IoFailure(Redactor.Scrub(e.Message)));
        }

        if (string.IsNullOrWhiteSpace(body))
            return (null, new LoginOutcome.IoFailure($"пустой ответ от {method} (HTTP {status})"));

        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(body);
        }
        catch (JsonException)
        {
            _log.W(Tag, $"{method}: malformed JSON");
            return (null, new LoginOutcome.IoFailure("VK ответил мусором"));
        }

        var root = doc.RootElement;
        if (root.ValueKind != JsonValueKind.Object)
        {
            doc.Dispose();
            return (null, new LoginOutcome.IoFailure("VK ответил мусором"));
        }

        if (root.TryGetProperty("error", out var err) && err.ValueKind == JsonValueKind.Object)
        {
            var code = (int)(Long(err, "error_code") ?? 0);
            var msg = Str(err, "error_msg") ?? "";
            var sid = Str(err, "captcha_sid") ?? (err.TryGetProperty("captcha_sid", out var se) ? se.ToString() : "");
            var img = Str(err, "captcha_img") ?? "";
            var redirectUri = Str(err, "redirect_uri") ?? "";
            doc.Dispose();

            if (allowAnonymRetry && Array.IndexOf(AnonymExpiredCodes, code) >= 0)
            {
                InvalidateAnonymToken();
                await ObtainAnonymTokenAsync(forceRefresh: true, ct).ConfigureAwait(false);
                return await CallVkApiMethodAsync(method, parameters, allowAnonymRetry: false, ct).ConfigureAwait(false);
            }
            if (code == 14)
            {
                _log.I(Tag, $"{method}: captcha web={!string.IsNullOrWhiteSpace(redirectUri)} sid=…{(sid.Length > 4 ? sid[^4..] : sid)}");
                return (null, !string.IsNullOrWhiteSpace(redirectUri)
                    ? new LoginOutcome.NeedWebCaptcha(redirectUri, sid, img)
                    : new LoginOutcome.NeedCaptcha(sid, img));
            }
            if (code == 9 || msg.Contains("flood", StringComparison.OrdinalIgnoreCase))
            {
                _log.W(Tag, $"{method}: flood control ({code})");
                return (null, new LoginOutcome.Blocked("Слишком много попыток входа (Flood control). Подождите немного и попробуйте снова."));
            }
            if (code is 1110 or 1112 ||
                (method == "ecosystem.checkOtp" && (code == 100 || msg.Contains("code", StringComparison.OrdinalIgnoreCase) || msg.Contains("otp", StringComparison.OrdinalIgnoreCase))))
            {
                return (null, new LoginOutcome.WrongCredentials("Неверный или просроченный код подтверждения"));
            }
            _log.W(Tag, $"{method}: error code={code}");
            return (null, new LoginOutcome.Blocked(string.IsNullOrWhiteSpace(msg) ? $"Ошибка VK ({code})" : msg));
        }

        if (!root.TryGetProperty("response", out var respEl) || respEl.ValueKind != JsonValueKind.Object)
        {
            doc.Dispose();
            return (null, new LoginOutcome.IoFailure($"Некорректный ответ {method}"));
        }
        return (doc, null);
    }

    private async Task<LoginOutcome> RequestOAuthAsync(Dictionary<string, string> parameters, CancellationToken ct)
    {
        using var req = new HttpRequestMessage(HttpMethod.Post, VkConstants.OAuthTokenUrl)
        {
            Content = new FormUrlEncodedContent(parameters)
        };
        AddOfficialHeaders(req);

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

    private void AddOfficialHeaders(HttpRequestMessage req)
    {
        req.Headers.TryAddWithoutValidation("User-Agent", _device.UserAgent);
        req.Headers.TryAddWithoutValidation("X-VK-Android-Client", "new");
        req.Headers.TryAddWithoutValidation("X-Get-Processing-Time", "1");
        req.Headers.TryAddWithoutValidation("Accept", "application/json");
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
                var exchange = Str(root, "exchange_token") ?? Str(root, "webview_refresh_token");
                var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                _session.Update(s =>
                {
                    var storedKnown = long.TryParse(s.UserId, NumberStyles.Integer,
                        CultureInfo.InvariantCulture, out var storedId) && storedId > 0;
                    var accountChanged = storedKnown && userId > 0 && storedId != userId;

                    s.AccessToken = token;
                    s.UserId = userId > 0 ? userId.ToString(CultureInfo.InvariantCulture) : null;
                    s.TokenCreatedAtMs = now;
                    s.ExchangeToken = !string.IsNullOrWhiteSpace(exchange)
                        ? exchange : accountChanged ? null : s.ExchangeToken;
                    if (accountChanged)
                    {
                        s.GcmAid = null;
                        s.GcmSecurityToken = null;
                        s.GcmReceipt = null;
                        s.GcmReceiptCreatedAtMs = 0;
                        s.UserName = null;
                    }
                });
                ClearFlow();
                _log.I(Tag, $"login: success userId={userId} expires={expires}s exchange={(exchange?.Length ?? 0) > 0}");
                return new LoginOutcome.Success(token, userId, expires);
            }

            if (root.TryGetProperty("error", out var errObj) && errObj.ValueKind == JsonValueKind.Object)
            {
                var code = (int)(Long(errObj, "error_code") ?? 0);
                var msg = Str(errObj, "error_msg") ?? "";
                if (code == 14)
                {
                    var sidObj = Str(errObj, "captcha_sid") ?? (errObj.TryGetProperty("captcha_sid", out var se) ? se.ToString() : "");
                    var imgObj = Str(errObj, "captcha_img") ?? "";
                    var redirObj = Str(errObj, "redirect_uri") ?? "";
                    return !string.IsNullOrWhiteSpace(redirObj)
                        ? new LoginOutcome.NeedWebCaptcha(redirObj, sidObj, imgObj)
                        : new LoginOutcome.NeedCaptcha(sidObj, imgObj);
                }
                if (code == 9 || msg.Contains("flood", StringComparison.OrdinalIgnoreCase))
                    return new LoginOutcome.Blocked("Слишком много попыток входа (Flood control). Подождите немного и попробуйте снова.");
                return new LoginOutcome.Blocked(string.IsNullOrWhiteSpace(msg) ? $"Ошибка VK ({code})" : msg);
            }

            var error = Str(root, "error") ?? "";
            var description = Str(root, "error_description") ?? "";
            switch (error)
            {
                case "need_validation":
                    lock (_stateLock)
                    {
                        if (_flowCtx != null) _flowCtx.PendingStage = PendingStage.OAuthDirect;
                    }
                    var vtype = Str(root, "validation_type");
                    _log.I(Tag, $"login: need 2FA type={vtype}");
                    return new LoginOutcome.NeedCode(
                        ValidationSid: Str(root, "validation_sid") ?? "",
                        PhoneMask: Str(root, "phone_mask"),
                        ValidationType: vtype,
                        InfoMessage: null,
                        CanSwitchToSms: false,
                        CanResend: false);
                case "need_captcha":
                    var sid = Str(root, "captcha_sid") ?? (root.TryGetProperty("captcha_sid", out var sidEl) ? sidEl.ToString() : "");
                    var img = Str(root, "captcha_img") ?? "";
                    var redirectUri = Str(root, "redirect_uri") ?? "";
                    _log.I(Tag, $"login: need captcha web={!string.IsNullOrWhiteSpace(redirectUri)} sid=…{(sid.Length > 4 ? sid[^4..] : sid)}");
                    return !string.IsNullOrWhiteSpace(redirectUri)
                        ? new LoginOutcome.NeedWebCaptcha(redirectUri, sid, img)
                        : new LoginOutcome.NeedCaptcha(sid, img);
                case "invalid_request":
                case "invalid_client":
                    var errType = Str(root, "error_type") ?? "";
                    var errCode = (int)(Long(root, "error_code") ?? 0);
                    if (errCode == 9 || description.Contains("flood", StringComparison.OrdinalIgnoreCase))
                        return new LoginOutcome.Blocked("Слишком много попыток входа (Flood control). Подождите немного и попробуйте снова.");
                    if (errType.Contains("otp", StringComparison.OrdinalIgnoreCase) ||
                        errType.Contains("code", StringComparison.OrdinalIgnoreCase))
                        return new LoginOutcome.WrongCredentials("Неверный или просроченный код подтверждения");
                    if (errType.Contains("password", StringComparison.OrdinalIgnoreCase) ||
                        errType.Contains("incorrect", StringComparison.OrdinalIgnoreCase) ||
                        description.Contains("password", StringComparison.OrdinalIgnoreCase))
                        return new LoginOutcome.WrongCredentials("Неверный логин или пароль");
                    return new LoginOutcome.Blocked(string.IsNullOrWhiteSpace(description) ? $"VK отклонил запрос: {error}" : description);
                default:
                    _log.W(Tag, $"login: unknown error={error}");
                    return new LoginOutcome.Blocked(string.IsNullOrWhiteSpace(description) ? $"Ошибка VK: {error}" : description);
            }
        }
    }

    internal static long? ParseJwtExpEpochSec(string jwt)
    {
        var parts = jwt.Split('.');
        if (parts.Length < 2) return null;
        var payload = parts[1].Replace('-', '+').Replace('_', '/');
        switch (payload.Length % 4)
        {
            case 2: payload += "=="; break;
            case 3: payload += "="; break;
            case 1: return null;
        }
        try
        {
            var bytes = Convert.FromBase64String(payload);
            using var doc = JsonDocument.Parse(Encoding.UTF8.GetString(bytes));
            return doc.RootElement.ValueKind == JsonValueKind.Object ? Long(doc.RootElement, "exp") : null;
        }
        catch (Exception)
        {
            return null;
        }
    }

    private sealed record VerificationMethodInfo(string Name, string? Info);

    private static List<VerificationMethodInfo> ParseMethods(JsonElement el)
    {
        var list = new List<VerificationMethodInfo>();
        if (el.ValueKind != JsonValueKind.Array) return list;
        foreach (var item in el.EnumerateArray())
        {
            if (item.ValueKind == JsonValueKind.Object)
            {
                var name = Str(item, "name");
                if (!string.IsNullOrWhiteSpace(name))
                    list.Add(new VerificationMethodInfo(name, Str(item, "info") ?? Str(item, "description")));
            }
            else if (item.ValueKind == JsonValueKind.String && item.GetString() is { Length: > 0 } s)
            {
                list.Add(new VerificationMethodInfo(s.Trim(), null));
            }
        }
        return list;
    }

    private static string? Str(JsonElement o, string name) =>
        o.TryGetProperty(name, out var e) && e.ValueKind == JsonValueKind.String && e.GetString() is { Length: > 0 } s ? s : null;

    private static long? Long(JsonElement o, string name)
    {
        if (!o.TryGetProperty(name, out var e)) return null;
        if (e.ValueKind == JsonValueKind.Number && e.TryGetInt64(out var v)) return v;
        if (e.ValueKind == JsonValueKind.String && long.TryParse(e.GetString(), NumberStyles.Integer, CultureInfo.InvariantCulture, out var sv)) return sv;
        return null;
    }

    private static bool? Bool(JsonElement o, string name)
    {
        if (!o.TryGetProperty(name, out var e)) return null;
        if (e.ValueKind == JsonValueKind.True) return true;
        if (e.ValueKind == JsonValueKind.False) return false;
        if (e.ValueKind == JsonValueKind.Number && e.TryGetInt32(out var iv)) return iv != 0;
        if (e.ValueKind == JsonValueKind.String && e.GetString() is { } s)
        {
            if (bool.TryParse(s, out var bv)) return bv;
            if (s == "1") return true;
            if (s == "0") return false;
        }
        return null;
    }
}
