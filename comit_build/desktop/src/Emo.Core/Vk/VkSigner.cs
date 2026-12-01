using System.Text;
using Emo.Core.Util;

namespace Emo.Core.Vk;

/// <summary>
/// VK request signature as the official client computes it:
/// md5("/method/&lt;method&gt;?&lt;k=v sorted by key, joined by &amp;&gt;&lt;secret&gt;").
/// Values are the RAW (not URL-encoded) strings — the server re-derives the
/// signature from decoded params, so encoding here would break every request
/// containing a space or Cyrillic query.
/// </summary>
public static class VkSigner
{
    public static string Sign(string method, IEnumerable<KeyValuePair<string, string>> parameters, string secret)
    {
        // Ordinal == Java TreeMap natural String order (UTF-16 code units),
        // which is what the Kotlin port sorts with.
        var sorted = parameters.OrderBy(p => p.Key, StringComparer.Ordinal);
        var sb = new StringBuilder(256);
        sb.Append("/method/").Append(method).Append('?');
        var first = true;
        foreach (var (k, v) in sorted)
        {
            if (!first) sb.Append('&');
            sb.Append(k).Append('=').Append(v);
            first = false;
        }
        sb.Append(secret);
        return Hashing.Md5Hex(sb.ToString());
    }
}
