using System.Net;
using System.Text.Json;
using Emo.Core.Util;

namespace Emo.Core.Vk;

public class VkApiException : Exception
{
    public int Code { get; }
    public VkApiException(int code, string message) : base($"VK error {code}: {message}") => Code = code;
}

/// <summary>VK error 14. The request can be replayed with captcha_sid + captcha_key.</summary>
public sealed class VkCaptchaException : VkApiException
{
    public string CaptchaSid { get; }
    public string CaptchaImg { get; }
    public string? RedirectUri { get; }
    public VkCaptchaException(string sid, string img, string? redirectUri = null) : base(14, "Captcha needed")
    {
        CaptchaSid = sid;
        CaptchaImg = img;
        RedirectUri = redirectUri;
    }
}

/// <summary>VK error 5 — the access token is dead.</summary>
public sealed class VkTokenInvalidException : VkApiException
{
    public VkTokenInvalidException(string message) : base(5, message) { }
}

/// <summary>Token is dead and every silent refresh path failed: the user must log in again.</summary>
public sealed class VkAuthRequiredException : Exception
{
    public VkAuthRequiredException() : base("Сессия VK истекла — войдите заново") { }
}

/// <summary>Non-retryable HTTP status (4xx other than 429).</summary>
public sealed class VkHttpException : Exception
{
    public HttpStatusCode Status { get; }
    public VkHttpException(HttpStatusCode status, string method) : base($"VK API {method} returned HTTP {(int)status}") => Status = status;
}

/// <summary>Outcome of one silent token refresh — see <see cref="ITokenRefresher.RefreshAsync"/>.</summary>
public enum RefreshResult
{
    /// <summary>A fresh access token is installed in the session.</summary>
    Success,
    /// <summary>Timeout / DNS / IO: retry later; the session is still valid and must NOT be thrown to the login screen.</summary>
    TransientFailure,
    /// <summary>VK (or the refresh-window rules) refused: the user must log in again.</summary>
    AuthRejected
}

public interface ITokenRefresher
{
    /// <summary>
    /// Swaps the dead token for a fresh one and stores it. Only
    /// <see cref="RefreshResult.AuthRejected"/> means "the session is dead".
    /// </summary>
    Task<RefreshResult> RefreshAsync(CancellationToken ct);
}

/// <summary>
/// Signed VK API transport. Ports MusicRepositoryImpl.doNativeRequest /
/// doNativeRequestWithRetry / performNativeRequest(OrThrow) with two
/// deliberate differences:
///  - requests are POSTed as a form body, so the access_token never appears
///    in a URL (proxy logs, exception messages) — the sig is computed over the
///    same params either way;
///  - captcha (error 14) can be answered interactively via <see cref="CaptchaSolver"/>
///    instead of silently failing the call.
/// </summary>
public sealed class VkApiClient
{
    private const string Tag = "VkApi";

    private readonly HttpClient _http;
    private readonly ISessionStore _session;
    private readonly DeviceProfile _device;
    private readonly ILog _log;
    private readonly SemaphoreSlim _refreshGate = new(1, 1);
    private readonly SemaphoreSlim _probeGate = new(1, 1);
    private readonly object _stateLock = new();

    // The token whose refresh/liveness last failed (guarded by _stateLock).
    private string? _lastFailedToken;
    private RefreshResult _lastFailureKind;
    private long _lastFailureAtMs;
    private string? _probedDeadToken;
    private string? _lastAuthRequiredToken;

    /// <summary>How long a transient refresh failure blocks re-attempts for the same token.</summary>
    internal TimeSpan TransientRetryWindow { get; set; } = TimeSpan.FromSeconds(5);

    /// <summary>
    /// Writes VK applies on arrival. Replaying one whose ANSWER was lost
    /// (timeout, 5xx, dropped response) creates a duplicate playlist, a second
    /// copy of a track, etc., so these are retried only when the request
    /// provably never reached VK (see <see cref="NeverReachedServer"/>) or VK
    /// explicitly rejected it (error 6).
    /// </summary>
    private static readonly HashSet<string> NonIdempotent = new(StringComparer.Ordinal)
    {
        "audio.createPlaylist", "audio.add", "audio.addToPlaylist", "audio.followPlaylist",
        "audio.delete", "audio.deletePlaylist", "audio.removeFromPlaylist"
    };

    public VkApiClient(HttpClient http, ISessionStore session, DeviceProfile device, ILog log)
    {
        _http = http;
        _session = session;
        _device = device;
        _log = log;
    }

    public ITokenRefresher? Refresher { get; set; }

    /// <summary>Shows the captcha image to the user; returns the typed text or null to give up.</summary>
    public Func<string, CancellationToken, Task<string?>>? CaptchaSolver { get; set; }

    /// <summary>Interactive `id.vk.com/not_robot_captcha` WebView2 solver returning `success_token`.</summary>
    public Func<string, CancellationToken, Task<string?>>? WebCaptchaSolver { get; set; }

    /// <summary>Raised once per failed refresh so the UI can route to the login screen.</summary>
    public event Action? AuthRequired;

    /// <summary>Test seam: replaces the retry backoff sleep.</summary>
    internal Func<TimeSpan, CancellationToken, Task> Delay { get; set; } = Task.Delay;

    /// <summary>
    /// Cap on one attempt, send through body parse. Without it a server that
    /// sends headers and then stalls the body hangs the call forever: the
    /// HttpClient timeout doesn't cover a streamed body, and callers mostly
    /// pass no token of their own.
    /// </summary>
    internal TimeSpan RequestTimeout { get; set; } = TimeSpan.FromSeconds(30);

    /// <summary>
    /// Calls <paramref name="method"/> and returns its `response` element.
    /// Throws <see cref="VkApiException"/> subtypes for VK-level errors (so callers
    /// can inspect e.g. 15 = access denied), <see cref="VkAuthRequiredException"/>
    /// when the token is dead for good, and I/O exceptions after retries.
    /// </summary>
    public async Task<JsonElement> CallAsync(string method, IReadOnlyDictionary<string, string> parameters, CancellationToken ct = default)
    {
        var p = new Dictionary<string, string>(parameters);
        var refreshed = false;
        var captchaRounds = 0;
        while (true)
        {
            var tokenUsed = _session.Current.AccessToken;
            try
            {
                return await CallWithRetryAsync(method, p, tokenUsed, ct).ConfigureAwait(false);
            }
            catch (VkTokenInvalidException) when (!refreshed)
            {
                refreshed = true;
                _log.W(Tag, $"token invalid for {method}, attempting silent refresh");
                switch (await RefreshOnceAsync(tokenUsed, ct).ConfigureAwait(false))
                {
                    case RefreshResult.Success:
                        break; // loop: retry with the rotated token
                    case RefreshResult.TransientFailure:
                        // The refresh only failed on the network. The session
                        // may still be fine — fail THIS call like a network
                        // error; never route the user to the login screen.
                        _log.W(Tag, "token refresh hit a network failure; keeping session");
                        throw new IOException($"token refresh timed out or failed on the network for {method}");
                    default:
                        var latest = _session.Current.AccessToken;
                        if (!string.IsNullOrEmpty(latest) && latest != tokenUsed)
                        {
                            refreshed = false;
                            break;
                        }
                        // The refresh paths are exhausted. Before claiming the session
                        // died, confirm via a single-flight `users.get` probe.
                        if (await TokenIsReallyDeadAsync(tokenUsed, ct).ConfigureAwait(false))
                        {
                            _log.E(Tag, "token refresh failed and the token is dead; user must re-auth");
                            RaiseAuthRequiredOnce(tokenUsed);
                            throw new VkAuthRequiredException();
                        }
                        throw; // method-scoped error 5: surface it, keep the session
                }
            }
            catch (VkTokenInvalidException)
            {
                // Refreshed once already and this method still answers error 5:
                // same rule — only a dead token for base methods may kick.
                var probeTarget = _session.Current.AccessToken;
                if (string.IsNullOrEmpty(probeTarget)) probeTarget = tokenUsed;
                if (await TokenIsReallyDeadAsync(probeTarget, ct).ConfigureAwait(false))
                {
                    RaiseAuthRequiredOnce(probeTarget);
                    throw new VkAuthRequiredException();
                }
                throw;
            }
            catch (VkCaptchaException cap) when (captchaRounds < 2 &&
                ((!string.IsNullOrWhiteSpace(cap.RedirectUri) && WebCaptchaSolver != null) || CaptchaSolver != null))
            {
                captchaRounds++;
                if (!string.IsNullOrWhiteSpace(cap.RedirectUri) && WebCaptchaSolver != null)
                {
                    var successToken = await WebCaptchaSolver(cap.RedirectUri!, ct).ConfigureAwait(false);
                    if (!string.IsNullOrWhiteSpace(successToken))
                    {
                        p["success_token"] = successToken.Trim();
                        p.Remove("captcha_sid");
                        p.Remove("captcha_key");
                        continue;
                    }
                    if (CaptchaSolver == null || string.IsNullOrWhiteSpace(cap.CaptchaImg)) throw;
                }
                if (CaptchaSolver == null) throw;
                var key = await CaptchaSolver(cap.CaptchaImg, ct).ConfigureAwait(false);
                if (string.IsNullOrWhiteSpace(key)) throw;
                p["captcha_sid"] = cap.CaptchaSid;
                p["captcha_key"] = key.Trim();
            }
        }
    }

    /// <summary>
    /// performNativeRequest semantics: any VK / network failure becomes null
    /// (logged), so list loaders can fall back to their cached snapshot.
    /// Cancellation still propagates — a superseded search must stop, not
    /// masquerade as "no results".
    /// </summary>
    public async Task<JsonElement?> TryCallAsync(string method, IReadOnlyDictionary<string, string> parameters, CancellationToken ct = default)
    {
        try
        {
            return await CallAsync(method, parameters, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (VkAuthRequiredException)
        {
            return null;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"VK API {method} failed: {Redactor.Scrub(e.Message)}");
            return null;
        }
    }

    /// <summary>Clears cached auth-failure/liveness verdicts after fresh login or logout.</summary>
    public void ResetAuthState()
    {
        lock (_stateLock)
        {
            _lastFailedToken = null;
            _lastFailureAtMs = 0;
            _probedDeadToken = null;
            _lastAuthRequiredToken = null;
        }
    }

    private void RaiseAuthRequiredOnce(string? deadToken)
    {
        var key = deadToken ?? "";
        lock (_stateLock)
        {
            var cur = _session.Current.AccessToken ?? "";
            if (cur.Length > 0 && key.Length > 0 && cur != key) return;
            if (key.Length > 0 && _lastAuthRequiredToken == key) return;
            _lastAuthRequiredToken = key;
        }
        AuthRequired?.Invoke();
    }

    private async Task<RefreshResult> RefreshOnceAsync(string? tokenUsed, CancellationToken ct)
    {
        var refresher = Refresher;
        if (refresher == null) return RefreshResult.AuthRejected;
        await _refreshGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            // Several calls fail with error 5 at once when a token dies; only the
            // first needs to refresh — the rest just retry with the new token.
            var now = _session.Current.AccessToken;
            if (!string.IsNullOrEmpty(now) && now != tokenUsed) return RefreshResult.Success;
            // ...or, when that first refresh already failed, reuse its verdict
            // instead of re-running the doomed exchange + Google checkin chain.
            if (!string.IsNullOrEmpty(tokenUsed))
            {
                lock (_stateLock)
                {
                    if (tokenUsed == _lastFailedToken)
                    {
                        var windowExpired = _lastFailureKind == RefreshResult.TransientFailure &&
                            Environment.TickCount64 - _lastFailureAtMs >= TransientRetryWindow.TotalMilliseconds;
                        if (!windowExpired) return _lastFailureKind;
                    }
                }
            }
            var outcome = RefreshResult.TransientFailure;
            try
            {
                outcome = await refresher.RefreshAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception e)
            {
                // A refresher that fell over mid-flight is a transport problem,
                // never proof the session died — and its exception must not
                // escape out of the error-5 recovery path.
                _log.W(Tag, $"refresh threw {e.GetType().Name}; treating as transient");
                outcome = RefreshResult.TransientFailure;
            }
            lock (_stateLock)
            {
                if (outcome == RefreshResult.Success)
                {
                    _lastFailedToken = null;
                    _probedDeadToken = null;
                    _lastAuthRequiredToken = null;
                }
                else
                {
                    _lastFailedToken = tokenUsed;
                    _lastFailureKind = outcome;
                    _lastFailureAtMs = Environment.TickCount64;
                }
            }
            return outcome;
        }
        finally
        {
            _refreshGate.Release();
        }
    }

    /// <summary>
    /// Last-resort single-flight check before declaring the session dead.
    /// Concurrent callers share one `users.get` probe for the same token.
    /// </summary>
    private async Task<bool> TokenIsReallyDeadAsync(string? tokenUsed, CancellationToken ct)
    {
        await _probeGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var current = _session.Current.AccessToken;
            if (!string.IsNullOrEmpty(current) && !string.IsNullOrEmpty(tokenUsed) && current != tokenUsed)
                return false;
            var target = !string.IsNullOrEmpty(tokenUsed) ? tokenUsed : current;
            if (string.IsNullOrEmpty(target)) return false;

            lock (_stateLock)
            {
                if (_probedDeadToken == target) return true;
            }

            try
            {
                await CallWithRetryAsync("users.get", new Dictionary<string, string>(), target, ct)
                    .ConfigureAwait(false);
                _log.W(Tag, "users.get still answers with this token: the error 5 was method-scoped, keeping session");
                return false;
            }
            catch (VkTokenInvalidException)
            {
                lock (_stateLock)
                {
                    if (_session.Current.AccessToken == target || string.IsNullOrEmpty(_session.Current.AccessToken))
                        _probedDeadToken = target;
                }
                return true;
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception e)
            {
                _log.W(Tag, $"liveness probe failed ({e.GetType().Name}); keeping the session");
                return false;
            }
        }
        finally
        {
            _probeGate.Release();
        }
    }

    /// <summary>
    /// Bounded retry on transient failures (DNS, timeouts, 5xx/429, VK error 6
    /// "too many requests"). VK-level errors short-circuit — they aren't transient.
    /// <see cref="NonIdempotent"/> writes retry only on pre-send failures and error 6.
    /// Backoff mirrors the mobile client: 400 + 200·2^attempt ms.
    /// </summary>
    private async Task<JsonElement> CallWithRetryAsync(string method, Dictionary<string, string> p, string? token, CancellationToken ct, int maxAttempts = 3)
    {
        var idempotent = !NonIdempotent.Contains(method);
        Exception? last = null;
        for (var attempt = 1; attempt <= maxAttempts; attempt++)
        {
            try
            {
                return await SendOnceAsync(method, p, token, ct).ConfigureAwait(false);
            }
            catch (VkApiException e) when (e.Code == 6)
            {
                // VK refused before executing anything — safe to replay even a write.
                last = e;
            }
            catch (VkApiException)
            {
                throw;
            }
            catch (VkHttpException)
            {
                throw;
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception e) when (e is HttpRequestException or IOException or TaskCanceledException or TimeoutException or TransientHttpException)
            {
                if (!idempotent && !NeverReachedServer(e))
                {
                    _log.W(Tag, $"VK API {method} failed ({e.GetType().Name}); not retrying a write that may have been applied");
                    throw;
                }
                last = e;
            }
            if (attempt < maxAttempts)
                await Delay(TimeSpan.FromMilliseconds(400 + 200 * (1 << attempt)), ct).ConfigureAwait(false);
        }
        _log.W(Tag, $"VK API {method} gave up after {maxAttempts} attempts ({last?.GetType().Name})");
        throw last ?? new IOException($"{method} failed");
    }

    /// <summary>
    /// Connection-phase failures only (no response, and the handler says it
    /// never got a connection up: refused, DNS, TLS, proxy). A mid-flight socket
    /// error surfaces as HttpRequestError.Unknown/ResponseEnded and is NOT
    /// treated as unsent — VK may already have executed the request.
    /// </summary>
    internal static bool NeverReachedServer(Exception e) =>
        e is HttpRequestException { StatusCode: null } h &&
        h.HttpRequestError is HttpRequestError.ConnectionError or HttpRequestError.NameResolutionError
            or HttpRequestError.SecureConnectionError or HttpRequestError.ProxyTunnelError;

    private sealed class TransientHttpException(string message) : IOException(message);

    /// <summary>
    /// Envelope + signature. Returned in the SAME sorted key order the sig was
    /// computed over (ordinal, like <see cref="VkSigner.Sign"/>), so the form
    /// body travels exactly as signed — mirroring the Kotlin
    /// `VkApiRequest.formParams` output order.
    /// </summary>
    internal SortedDictionary<string, string> BuildSignedParams(string method, IReadOnlyDictionary<string, string> p, string? token)
    {
        var all = new Dictionary<string, string>(p);
        if (!string.IsNullOrEmpty(token)) all["access_token"] = token;
        if (!all.ContainsKey("v")) all["v"] = VkConstants.ApiVersion;
        all["lang"] = "ru";
        all["https"] = "1";
        // Same device_id feeds login, refresh and every call: VK fingerprints
        // the triple and invalidates tokens that don't keep it consistent.
        all["device_id"] = _device.DeviceId;
        all["client_id"] = VkConstants.ClientId;
        all["sig"] = VkSigner.Sign(method, all, VkConstants.ClientSecret);
        return new SortedDictionary<string, string>(all, StringComparer.Ordinal);
    }

    private async Task<JsonElement> SendOnceAsync(string method, Dictionary<string, string> p, string? token, CancellationToken ct)
    {
        var form = BuildSignedParams(method, p, token);
        using var req = new HttpRequestMessage(HttpMethod.Post, VkConstants.ApiBase + method)
        {
            Content = new FormUrlEncodedContent(form)
        };
        req.Headers.TryAddWithoutValidation("User-Agent", _device.UserAgent);
        req.Headers.TryAddWithoutValidation("Accept", "application/json");
        // The official app's global interceptor adds these to every call;
        // without them VK answers slower and scores the client as a bot.
        req.Headers.TryAddWithoutValidation("X-VK-Android-Client", "new");
        req.Headers.TryAddWithoutValidation("X-Get-Processing-Time", "1");

        // One deadline for send AND body: with ResponseHeadersRead the body is
        // read after SendAsync returns, outside HttpClient.Timeout's reach.
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(RequestTimeout);
        try
        {
            using var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, timeout.Token).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode)
            {
                var code = (int)resp.StatusCode;
                _log.W(Tag, $"VK API {method} returned HTTP {code}");
                // 5xx and 429 are transient — surface as I/O so the retry loop retries.
                if (code is >= 500 and <= 599 or 429) throw new TransientHttpException($"HTTP {code} for {method}");
                throw new VkHttpException(resp.StatusCode, method);
            }
            await using var stream = await resp.Content.ReadAsStreamAsync(timeout.Token).ConfigureAwait(false);
            using var doc = await JsonDocument.ParseAsync(stream, cancellationToken: timeout.Token).ConfigureAwait(false);
            return ParseEnvelope(doc.RootElement);
        }
        catch (OperationCanceledException) when (timeout.IsCancellationRequested && !ct.IsCancellationRequested)
        {
            // Our deadline, not the caller's cancel: report it as a timeout so the
            // retry loop treats it as transient instead of as a user abort.
            throw new TimeoutException($"VK API {method} timed out after {RequestTimeout.TotalSeconds:0}s");
        }
    }

    /// <summary>Extracts `response` or throws the typed VK error. Clone() detaches it from the pooled document.</summary>
    internal static JsonElement ParseEnvelope(JsonElement root)
    {
        if (root.ValueKind == JsonValueKind.Object && root.TryGetProperty("error", out var err) && err.ValueKind == JsonValueKind.Object)
        {
            var code = err.TryGetProperty("error_code", out var c) && c.TryGetInt32(out var ci) ? ci : 0;
            var msg = err.TryGetProperty("error_msg", out var m) && m.ValueKind == JsonValueKind.String ? m.GetString() ?? "" : "";
            switch (code)
            {
                case 14:
                    var sid = err.TryGetProperty("captcha_sid", out var s) ? s.ToString() : "";
                    var img = err.TryGetProperty("captcha_img", out var i) && i.ValueKind == JsonValueKind.String ? i.GetString() ?? "" : "";
                    var redir = err.TryGetProperty("redirect_uri", out var ru) && ru.ValueKind == JsonValueKind.String ? ru.GetString() : null;
                    throw new VkCaptchaException(sid, img, string.IsNullOrWhiteSpace(redir) ? null : redir);
                case 5:
                case 1117:
                    throw new VkTokenInvalidException(msg);
                default:
                    throw new VkApiException(code, msg);
            }
        }
        if (root.ValueKind == JsonValueKind.Object && root.TryGetProperty("response", out var response))
            return response.Clone();
        throw new VkApiException(-1, "response missing");
    }
}
