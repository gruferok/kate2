using System.Security.Cryptography;
using System.Text;

namespace Emo.Core.Sync;

/// <summary>
/// Pairing KDF + frame MACs (sections 4.1 and 5). Pure so it is unit-tested
/// against the spec's Python-computed vectors.
/// </summary>
public static class SyncCrypto
{
    public const int Pbkdf2Iterations = 200_000;
    public const int KeyBytes = 32;
    private const string PairPrefix = "EMO-PAIR1";
    private const string FramePrefix = "EMO1";

    /// <summary>Pairing-code alphabet: 32 chars without 0/1/I/O, 8 positions = 40 bits of entropy.</summary>
    public const string PairCodeAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    public const int PairCodeLength = 8;

    public static string RandomHex(int bytes = 16) => ToHex(RandomNumberGenerator.GetBytes(bytes));

    /// <summary>Uniform 8-char code from a CSPRNG over <see cref="PairCodeAlphabet"/> (no modulo bias).</summary>
    public static string RandomPairCode()
    {
        Span<char> chars = stackalloc char[PairCodeLength];
        for (int i = 0; i < chars.Length; i++)
            chars[i] = PairCodeAlphabet[RandomNumberGenerator.GetInt32(PairCodeAlphabet.Length)];
        return new string(chars);
    }

    /// <summary>UI form of a code: "XXXXXXXX" -> "XXXX-XXXX".</summary>
    public static string FormatPairCode(string code) =>
        code.Length == PairCodeLength ? code[..4] + "-" + code[4..] : code;

    /// <summary>
    /// Canonical form of user input: trims, drops '-' and spaces, uppercases
    /// (InvariantCulture). Returns null unless the result is exactly
    /// <see cref="PairCodeLength"/> chars of <see cref="PairCodeAlphabet"/> —
    /// so 0/1/I/O and wrong lengths are rejected before any KDF work. The
    /// derived key must be fed THIS form.
    /// </summary>
    public static string? NormalizePairCode(string input)
    {
        var s = (input ?? "").Trim().Replace("-", "").Replace(" ", "").ToUpperInvariant();
        return s.Length == PairCodeLength && s.All(PairCodeAlphabet.Contains) ? s : null;
    }

    public static byte[] HmacSha256(byte[] key, string data) => HMACSHA256.HashData(key, Encoding.UTF8.GetBytes(data));

    public static string PairingSalt(string idA, string idB, string requesterNonce, string responderNonce)
    {
        var aFirst = string.CompareOrdinal(idA, idB) <= 0;
        var lo = aFirst ? idA : idB;
        var hi = aFirst ? idB : idA;
        // NR always precedes NS, whatever the id order.
        return $"{PairPrefix}|{lo}|{hi}|{requesterNonce}|{responderNonce}";
    }

    public static byte[] DeriveKey(string pin, string requesterId, string responderId, string requesterNonce, string responderNonce,
        int iterations = Pbkdf2Iterations) =>
        Rfc2898DeriveBytes.Pbkdf2(
            Encoding.UTF8.GetBytes(pin),
            Encoding.UTF8.GetBytes(PairingSalt(requesterId, responderId, requesterNonce, responderNonce)),
            iterations,
            HashAlgorithmName.SHA256,
            KeyBytes);

    public static string ConfirmProof(byte[] key, string requesterId) => ToHex(HmacSha256(key, $"{PairPrefix}|confirm|{requesterId}"));

    public static string OkProof(byte[] key, string responderId) => ToHex(HmacSha256(key, $"{PairPrefix}|ok|{responderId}"));

    /// <summary>
    /// K-27: short-auth-string fingerprint of a fresh pairing key — both
    /// devices display the same six digits and the user compares them. A
    /// spoofed beacon's impostor establishes a different key, so the digits
    /// differ. Ids are canonicalised (ordinal-sorted) so requester and
    /// responder derive the identical value. Mirrors SyncCrypto.pairFingerprint.
    /// </summary>
    public static string PairFingerprint(byte[] key, string idA, string idB)
    {
        var (a, b) = string.CompareOrdinal(idA, idB) <= 0 ? (idA, idB) : (idB, idA);
        var mac = HmacSha256(key, $"{PairPrefix}|fp|{a}|{b}");
        int n = (((mac[0] & 0xff) << 16) | ((mac[1] & 0xff) << 8) | (mac[2] & 0xff)) % 1_000_000;
        return n.ToString("D6", System.Globalization.CultureInfo.InvariantCulture);
    }

    /// <summary>Decimal integers via invariant formatting: no leading zeros, no '+'.</summary>
    public static string Canonical(string sid, string senderId, long seq, long ts, string p) =>
        string.Concat(FramePrefix, "|", sid, "|", senderId, "|",
            seq.ToString(System.Globalization.CultureInfo.InvariantCulture), "|",
            ts.ToString(System.Globalization.CultureInfo.InvariantCulture), "|", p);

    public static string FrameMac(byte[] key, string sid, string senderId, long seq, long ts, string p) =>
        ToHex(HmacSha256(key, Canonical(sid, senderId, seq, ts, p)));

    public static bool ConstantTimeEquals(string a, string b) =>
        CryptographicOperations.FixedTimeEquals(Encoding.ASCII.GetBytes(a), Encoding.ASCII.GetBytes(b));

    public static string ToHex(ReadOnlySpan<byte> bytes) => Convert.ToHexString(bytes).ToLowerInvariant();

    public static byte[] FromHex(string hex) => Convert.FromHexString(hex);

    public static bool IsHex(string? s, int length)
    {
        if (s == null || s.Length != length) return false;
        foreach (var c in s)
            if (!(c is >= '0' and <= '9' or >= 'a' and <= 'f')) return false;
        return true;
    }

    public static bool IsDeviceId(string? s) => IsHex(s, 32);
}

public enum FrameVerdict { Ok, Stale, BadMac, Replay }

/// <summary>
/// Signs outgoing frames with a strictly increasing seq and verifies incoming
/// ones in the spec's order: MAC, then replay (seq), then the ts window.
/// Thread-safe so seq order always equals wire order when callers sign and
/// enqueue under one lock.
/// </summary>
public sealed class SecureChannel
{
    private readonly byte[] _key;
    private readonly object _gate = new();
    private long _sendSeq;

    public SecureChannel(byte[] key, string sid, string myId, string peerId)
    {
        _key = key;
        Sid = sid;
        MyId = myId;
        PeerId = peerId;
    }

    public string Sid { get; }
    public string MyId { get; }
    public string PeerId { get; }
    public long LastReceivedSeq { get; private set; }

    public SignedFrame Sign(string payload, long ts)
    {
        lock (_gate)
        {
            var seq = ++_sendSeq;
            return new SignedFrame { Seq = seq, Ts = ts, P = payload, Mac = SyncCrypto.FrameMac(_key, Sid, MyId, seq, ts, payload) };
        }
    }

    /// <param name="peerNow">local clock + current offset estimate, i.e. "now" on the peer's clock.</param>
    public FrameVerdict Verify(SignedFrame f, long peerNow)
    {
        lock (_gate)
        {
            var expected = SyncCrypto.FrameMac(_key, Sid, PeerId, f.Seq, f.Ts, f.P);
            if (!SyncCrypto.ConstantTimeEquals(expected, f.Mac.ToLowerInvariant())) return FrameVerdict.BadMac;
            if (f.Seq <= LastReceivedSeq) return FrameVerdict.Replay;
            LastReceivedSeq = f.Seq;
            // Authentic but out of the window: drop silently, keep the connection.
            return Math.Abs(f.Ts - peerNow) > SyncProtocol.TsWindowMs ? FrameVerdict.Stale : FrameVerdict.Ok;
        }
    }
}

public enum PinCheck { Ok, BadCode, Locked, Expired }

/// <summary>
/// Responder side of one pairing (section 4): owns the code, its generation-time
/// TTL and the 3-attempt lock. The key is derived once from our own code when
/// the challenge goes out, so each proof check is a single HMAC. The code is
/// burned from memory the moment it is spent (success, 3rd failure or expiry).
/// Mirrors com.katplus.app.sync.PairingResponder on Android — the two must
/// agree rule for rule.
/// </summary>
public sealed class PairingResponder
{
    private readonly long _issuedAt;
    private int _failures;

    public PairingResponder(string myId, string requesterId, string requesterNonce, long nowMs, string? code = null, string? responderNonce = null)
    {
        MyId = myId;
        RequesterId = requesterId;
        RequesterNonce = requesterNonce;
        ResponderNonce = responderNonce ?? SyncCrypto.RandomHex();
        Code = code ?? SyncCrypto.RandomPairCode();
        _issuedAt = nowMs;
    }

    public string MyId { get; }
    public string RequesterId { get; }
    public string RequesterNonce { get; }
    public string ResponderNonce { get; }
    /// <summary>The 8-char code; emptied by the burn paths — display copies keep their own string.</summary>
    public string Code { get; private set; }
    public byte[]? Key { get; private set; }
    public bool Finished { get; private set; }

    public bool IsExpired(long nowMs) => nowMs - _issuedAt > SyncProtocol.PairCodeTtlMs;

    /// <summary>Slow (PBKDF2): call off the UI thread.</summary>
    public void DeriveKey() => Key ??= SyncCrypto.DeriveKey(Code, RequesterId, MyId, RequesterNonce, ResponderNonce);

    /// <summary>
    /// Constant-time proof check. The 3rd wrong proof burns code AND key and
    /// returns <see cref="PinCheck.Locked"/>; success burns the code immediately
    /// (the key survives — it becomes THE pairing key). Expiry burns everything.
    /// </summary>
    public PinCheck Check(string proof, long nowMs)
    {
        if (Finished || Code.Length == 0) return PinCheck.BadCode; // a spent code is dead
        if (IsExpired(nowMs)) { Burn(); return PinCheck.Expired; }
        DeriveKey();
        if (SyncCrypto.ConstantTimeEquals(SyncCrypto.ConfirmProof(Key!, RequesterId), (proof ?? "").ToLowerInvariant()))
        {
            Finished = true;
            Code = "";
            return PinCheck.Ok;
        }
        if (++_failures >= SyncProtocol.MaxPairAttempts) { Burn(); return PinCheck.Locked; }
        return PinCheck.BadCode;
    }

    public string OkProof() => SyncCrypto.OkProof(Key!, MyId);

    /// <summary>Lockout/expiry path: drop the code and zero the derived key.</summary>
    public void Burn()
    {
        Code = "";
        if (Key != null) { CryptographicOperations.ZeroMemory(Key); Key = null; }
    }
}
