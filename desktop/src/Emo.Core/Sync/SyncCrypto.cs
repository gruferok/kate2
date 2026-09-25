using System.Security.Cryptography;
using System.Text;

namespace Emo.Core.Sync;

/// <summary>
/// Pairing KDF + frame MACs (sections 4.1 and 5). Pure so it is unit-tested
/// against the spec's Python-computed vectors.
/// </summary>
public static class SyncCrypto
{
    public const int Pbkdf2Iterations = 100_000;
    public const int KeyBytes = 32;
    private const string PairPrefix = "EMO-PAIR1";
    private const string FramePrefix = "EMO1";

    public static string RandomHex(int bytes = 16) => ToHex(RandomNumberGenerator.GetBytes(bytes));

    /// <summary>Uniform 000000–999999 from a CSPRNG (no modulo bias).</summary>
    public static string RandomPin() => RandomNumberGenerator.GetInt32(0, 1_000_000).ToString("D6");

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

public enum PinCheck { Ok, BadPin, Locked, Expired }

/// <summary>
/// Responder side of one pairing (section 4): owns the PIN, its 120 s
/// validity and the 3-attempt lock. The key is derived once from our own PIN
/// when the challenge goes out, so each proof check is a single HMAC.
/// </summary>
public sealed class PairingResponder
{
    private readonly long _issuedAt;
    private int _failures;

    public PairingResponder(string myId, string requesterId, string requesterNonce, long nowMs, string? pin = null, string? responderNonce = null)
    {
        MyId = myId;
        RequesterId = requesterId;
        RequesterNonce = requesterNonce;
        ResponderNonce = responderNonce ?? SyncCrypto.RandomHex();
        Pin = pin ?? SyncCrypto.RandomPin();
        _issuedAt = nowMs;
    }

    public string MyId { get; }
    public string RequesterId { get; }
    public string RequesterNonce { get; }
    public string ResponderNonce { get; }
    public string Pin { get; }
    public byte[]? Key { get; private set; }
    public bool Finished { get; private set; }

    public bool IsExpired(long nowMs) => nowMs - _issuedAt > SyncProtocol.PinValidityMs;

    /// <summary>Slow (PBKDF2): call off the UI thread.</summary>
    public void DeriveKey() => Key ??= SyncCrypto.DeriveKey(Pin, RequesterId, MyId, RequesterNonce, ResponderNonce);

    public PinCheck Check(string proof, long nowMs)
    {
        if (IsExpired(nowMs)) return PinCheck.Expired;
        DeriveKey();
        if (SyncCrypto.ConstantTimeEquals(SyncCrypto.ConfirmProof(Key!, RequesterId), (proof ?? "").ToLowerInvariant()))
        {
            Finished = true;
            return PinCheck.Ok;
        }
        return ++_failures >= SyncProtocol.MaxPinAttempts ? PinCheck.Locked : PinCheck.BadPin;
    }

    public string OkProof() => SyncCrypto.OkProof(Key!, MyId);
}
