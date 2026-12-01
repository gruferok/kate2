namespace Emo.Core.Vk;

/// <summary>
/// Everything secret the client holds. Persisted as one blob that the desktop
/// host encrypts with DPAPI (CurrentUser) — see <see cref="IDataProtector"/>.
/// </summary>
public sealed class SessionData
{
    public string? AccessToken { get; set; }
    public string? UserId { get; set; }
    public long TokenCreatedAtMs { get; set; }

    /// <summary>
    /// exchange_token (or webview_refresh_token) captured at login; what the
    /// official app feeds into auth.refreshTokens. Rotated on every refresh.
    /// </summary>
    public string? ExchangeToken { get; set; }

    // Legacy FCM-receipt refresh path (auth.refreshToken, singular).
    public string? GcmAid { get; set; }
    public string? GcmSecurityToken { get; set; }
    public string? GcmReceipt { get; set; }
    public long GcmReceiptCreatedAtMs { get; set; }

    /// <summary>Display name fetched after login; cosmetic only.</summary>
    public string? UserName { get; set; }

    /// <summary>The session is "logged in" when it has an access token — nothing
    /// else is required (old profiles may hold no UserId/ExchangeToken yet; the
    /// id is resolved later via users.get). Whitespace is not a token.</summary>
    public bool HasToken => !string.IsNullOrWhiteSpace(AccessToken);

    public SessionData Clone() => (SessionData)MemberwiseClone();
}

/// <summary>Encrypts the session blob at rest. DPAPI on Windows; pass-through in tests.</summary>
public interface IDataProtector
{
    byte[] Protect(byte[] plain);
    byte[] Unprotect(byte[] cipher);
}

public sealed class PassThroughProtector : IDataProtector
{
    public byte[] Protect(byte[] plain) => (byte[])plain.Clone();
    public byte[] Unprotect(byte[] cipher) => (byte[])cipher.Clone();
}

public interface ISessionStore
{
    /// <summary>Snapshot copy; mutate through <see cref="Update"/>.</summary>
    SessionData Current { get; }

    void Update(Action<SessionData> mutate);

    void Clear();

    /// <summary>Raised after any change (login, refresh, logout).</summary>
    event Action? Changed;
}

public sealed class InMemorySessionStore : ISessionStore
{
    private readonly object _gate = new();
    private SessionData _data = new();

    public SessionData Current { get { lock (_gate) return _data.Clone(); } }

    public event Action? Changed;

    public void Update(Action<SessionData> mutate)
    {
        lock (_gate)
        {
            var copy = _data.Clone();
            mutate(copy);
            _data = copy;
        }
        Changed?.Invoke();
    }

    public void Clear()
    {
        lock (_gate) _data = new SessionData();
        Changed?.Invoke();
    }
}
