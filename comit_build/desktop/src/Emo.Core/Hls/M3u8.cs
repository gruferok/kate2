using System.Globalization;

namespace Emo.Core.Hls;

public enum HlsKeyMethod { None, Aes128, SampleAes, Unknown }

/// <summary>An EXT-X-KEY in force for a segment. Iv null = derive from the media sequence number.</summary>
public sealed record HlsKey(HlsKeyMethod Method, Uri? KeyUri, byte[]? Iv);

public sealed record HlsSegment(Uri Uri, double DurationSec, long SequenceNumber, HlsKey? Key);

public sealed record HlsVariant(Uri Uri, long Bandwidth);

public sealed class HlsPlaylist
{
    public bool IsMaster => Variants.Count > 0;
    public List<HlsVariant> Variants { get; } = new();
    public List<HlsSegment> Segments { get; } = new();
    public long MediaSequence { get; set; }

    /// <summary>fMP4 (EXT-X-MAP) or byte-range segments — shapes the downloader doesn't reassemble.</summary>
    public bool HasUnsupportedLayout { get; set; }

    public double TotalDurationSec => Segments.Sum(s => s.DurationSec);

    /// <summary>
    /// Highest-bandwidth variant: VK's audio masters normally hold a single
    /// rendition, and when there are several the best one is what the user
    /// downloads a track for.
    /// </summary>
    public HlsVariant? BestVariant() => Variants.OrderByDescending(v => v.Bandwidth).FirstOrDefault();
}

/// <summary>
/// Minimal m3u8 reader for VK's audio playlists. Unlike the mobile port (which
/// read only the FIRST EXT-X-KEY and relied on a 0x47 sniff), each EXT-X-KEY
/// here applies to the segments that follow it until the next one — VK mixes
/// METHOD=AES-128 and METHOD=NONE within one playlist.
/// </summary>
public static class M3u8Parser
{
    public static HlsPlaylist Parse(string text, Uri baseUri)
    {
        var pl = new HlsPlaylist();
        if (!text.Contains("#EXTM3U", StringComparison.Ordinal))
            throw new FormatException("not an m3u8 playlist");

        HlsKey? currentKey = null;
        double pendingDuration = 0;
        long? pendingBandwidth = null;
        var expectVariantUri = false;
        var sequence = 0L;

        foreach (var rawLine in text.Split('\n'))
        {
            var line = rawLine.Trim();
            if (line.Length == 0) continue;
            if (line[0] == '#')
            {
                if (line.StartsWith("#EXT-X-MEDIA-SEQUENCE:", StringComparison.Ordinal))
                {
                    if (long.TryParse(line.AsSpan("#EXT-X-MEDIA-SEQUENCE:".Length), NumberStyles.Integer, CultureInfo.InvariantCulture, out var msn))
                    {
                        pl.MediaSequence = msn;
                        // Only honoured before the first segment, per spec.
                        if (pl.Segments.Count == 0) sequence = msn;
                    }
                }
                else if (line.StartsWith("#EXTINF:", StringComparison.Ordinal))
                {
                    var v = line["#EXTINF:".Length..];
                    var comma = v.IndexOf(',');
                    if (comma >= 0) v = v[..comma];
                    double.TryParse(v, NumberStyles.Float, CultureInfo.InvariantCulture, out pendingDuration);
                }
                else if (line.StartsWith("#EXT-X-KEY:", StringComparison.Ordinal))
                {
                    currentKey = ParseKey(line["#EXT-X-KEY:".Length..], baseUri);
                }
                else if (line.StartsWith("#EXT-X-STREAM-INF:", StringComparison.Ordinal))
                {
                    var attrs = ParseAttributes(line["#EXT-X-STREAM-INF:".Length..]);
                    pendingBandwidth = attrs.TryGetValue("BANDWIDTH", out var bw) && long.TryParse(bw, out var b) ? b : 0;
                    expectVariantUri = true;
                }
                else if (line.StartsWith("#EXT-X-MAP:", StringComparison.Ordinal) ||
                         line.StartsWith("#EXT-X-BYTERANGE:", StringComparison.Ordinal))
                {
                    pl.HasUnsupportedLayout = true;
                }
                continue;
            }

            var uri = Resolve(baseUri, line);
            if (expectVariantUri)
            {
                pl.Variants.Add(new HlsVariant(uri, pendingBandwidth ?? 0));
                expectVariantUri = false;
                pendingBandwidth = null;
                continue;
            }
            pl.Segments.Add(new HlsSegment(uri, pendingDuration, sequence, currentKey is { Method: HlsKeyMethod.None } ? null : currentKey));
            sequence++;
            pendingDuration = 0;
        }
        return pl;
    }

    internal static HlsKey ParseKey(string attrText, Uri baseUri)
    {
        var attrs = ParseAttributes(attrText);
        var method = attrs.GetValueOrDefault("METHOD", "NONE").ToUpperInvariant() switch
        {
            "NONE" => HlsKeyMethod.None,
            "AES-128" => HlsKeyMethod.Aes128,
            "SAMPLE-AES" => HlsKeyMethod.SampleAes,
            _ => HlsKeyMethod.Unknown
        };
        Uri? keyUri = attrs.TryGetValue("URI", out var u) && u.Length > 0 ? Resolve(baseUri, u) : null;
        byte[]? iv = null;
        if (attrs.TryGetValue("IV", out var ivText) && ivText.Length > 0)
        {
            var hex = ivText.StartsWith("0x", StringComparison.OrdinalIgnoreCase) ? ivText[2..] : ivText;
            // Spec says 128 bits; some encoders emit unpadded hex.
            if (hex.Length <= 32 && hex.All(Uri.IsHexDigit)) iv = Convert.FromHexString(hex.PadLeft(32, '0'));
        }
        return new HlsKey(method, keyUri, iv);
    }

    /// <summary>Attribute lists are comma-separated KEY=VALUE with optional quoted values that may contain commas.</summary>
    internal static Dictionary<string, string> ParseAttributes(string s)
    {
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        var i = 0;
        while (i < s.Length)
        {
            while (i < s.Length && (s[i] == ',' || s[i] == ' ')) i++;
            var eq = s.IndexOf('=', i);
            if (eq < 0) break;
            var key = s[i..eq].Trim();
            i = eq + 1;
            string value;
            if (i < s.Length && s[i] == '"')
            {
                var close = s.IndexOf('"', i + 1);
                if (close < 0) close = s.Length;
                value = s[(i + 1)..close];
                i = close + 1;
            }
            else
            {
                var comma = s.IndexOf(',', i);
                if (comma < 0) comma = s.Length;
                value = s[i..comma].Trim();
                i = comma;
            }
            if (key.Length > 0) result[key] = value;
        }
        return result;
    }

    // Only http(s) counts as absolute: on Unix "/p16/seg.ts" would otherwise
    // parse as a file:// URI instead of resolving against the playlist host.
    private static Uri Resolve(Uri baseUri, string reference) =>
        reference.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
        reference.StartsWith("https://", StringComparison.OrdinalIgnoreCase)
            ? new Uri(reference)
            : new Uri(baseUri, reference);

    /// <summary>
    /// HLS default IV: the segment's media sequence number as a 128-bit
    /// big-endian integer (upper 8 bytes zero).
    /// </summary>
    public static byte[] SequenceIv(long sequenceNumber)
    {
        var iv = new byte[16];
        for (var i = 0; i < 8; i++) iv[15 - i] = (byte)((sequenceNumber >> (i * 8)) & 0xFF);
        return iv;
    }
}
