using System.Security.Cryptography;
using System.Text;

namespace Emo.Core.Util;

public static class Hashing
{
    /// <summary>Lower-case hex MD5 of the UTF-8 bytes — the exact form VK's `sig` expects.</summary>
    public static string Md5Hex(string input)
    {
        var bytes = Encoding.UTF8.GetBytes(input);
        Span<byte> hash = stackalloc byte[16];
        MD5.HashData(bytes, hash);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    public static byte[] HexToBytes(string hex)
    {
        if (hex.Length % 2 != 0) throw new FormatException("odd hex length");
        return Convert.FromHexString(hex);
    }
}
