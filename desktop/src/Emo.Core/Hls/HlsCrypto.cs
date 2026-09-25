using System.Security.Cryptography;

namespace Emo.Core.Hls;

public static class HlsCrypto
{
    public const byte TsSync = 0x47;

    public const int TsPacketSize = 188;

    /// <summary>
    /// AES-128-CBC. The HLS spec says PKCS#7, but in practice segments are
    /// sometimes exact-block-length and unpadded. Trying PKCS#7 first is wrong
    /// for those: an unpadded segment whose last byte happens to be 0x01 (or
    /// ends in a valid-looking 02 02, ...) "succeeds" and silently loses its
    /// tail. So decrypt raw and strip padding only when it is valid AND
    /// removing it leaves whole 188-byte TS packets — real padding always
    /// does, while an unpadded whole-packet segment never can (pad &lt; 188).
    /// </summary>
    public static byte[] DecryptAes128Cbc(byte[] key, byte[] iv, byte[] data)
    {
        using var aes = Aes.Create();
        aes.Key = key;
        var plain = aes.DecryptCbc(data, iv, PaddingMode.None);
        var pad = Pkcs7PadLength(plain);
        if (pad > 0 && (plain.Length - pad) % TsPacketSize == 0) return plain[..^pad];
        return plain;
    }

    /// <returns>the PKCS#7 pad length (1..16) when the tail is valid padding, else 0.</returns>
    private static int Pkcs7PadLength(ReadOnlySpan<byte> plain)
    {
        if (plain.Length == 0) return 0;
        int pad = plain[^1];
        if (pad is < 1 or > 16 || pad > plain.Length) return 0;
        for (var i = plain.Length - pad; i < plain.Length; i++)
            if (plain[i] != pad) return 0;
        return pad;
    }

    /// <summary>
    /// True when bytes already are plaintext MPEG-TS. Two sync bytes one
    /// packet apart is a ~1/65536 false-positive for real ciphertext, and a
    /// length that isn't a multiple of 16 can't be CBC output at all. Guards
    /// against double-decrypting segments a CDN or proxy served in the clear —
    /// the failure mode the mobile client documented as "garbage after decrypt".
    /// </summary>
    public static bool LooksLikePlainTs(ReadOnlySpan<byte> data)
    {
        if (data.Length == 0) return false;
        if (data.Length % 16 != 0) return true;
        if (data[0] != TsSync) return false;
        return data.Length <= 188 || data[188] == TsSync;
    }
}
