using System.Text;
using System.Text.RegularExpressions;

namespace Emo.Core.Storage;

/// <summary>
/// "Artist - Title.ext" file naming for the visible download folder —
/// LibraryLayout.sanitize from the mobile client, extended with the rules
/// Windows adds on top of FAT/ext4 (reserved device names, no trailing dot or
/// space) so a track called "CON" or "Intro..." can't break the download.
/// </summary>
public static partial class FileNames
{
    public const int MaxBaseLength = 120;

    [GeneratedRegex(@"[\\/:*?""<>|\u0000-\u001F]")]
    private static partial Regex Forbidden();

    [GeneratedRegex(@"\s+")]
    private static partial Regex Whitespace();

    private static readonly HashSet<string> Reserved = new(StringComparer.OrdinalIgnoreCase)
    {
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    };

    public static string Sanitize(string? s)
    {
        var t = Forbidden().Replace(s ?? "", "_");
        t = Whitespace().Replace(t, " ").Trim();
        if (t.Length > MaxBaseLength)
        {
            t = t[..MaxBaseLength];
            // Cutting between a surrogate pair (emoji, rare CJK) leaves a lone
            // high surrogate, which Windows rejects / mangles in a file name.
            if (char.IsHighSurrogate(t[^1])) t = t[..^1];
        }
        // Windows silently strips trailing dots/spaces, so "a." and "a" would
        // collide and the stored path would point at a name that doesn't exist.
        t = t.TrimEnd('.', ' ');
        if (t.Length == 0) return "untitled";
        var stem = t.Split('.')[0];
        if (Reserved.Contains(stem.Trim())) t = "_" + t;
        return t;
    }

    public static string BaseName(string artist, string title) => Sanitize($"{artist} - {title}");

    public static string FileName(string artist, string title, string ext) => $"{BaseName(artist, title)}.{ext}";

    /// <summary>
    /// First free "base.ext", "base (2).ext", ... in <paramref name="dir"/>.
    /// <paramref name="isFree"/> lets the caller treat a path already owned by the
    /// same track as reusable.
    /// </summary>
    public static string UniquePath(string dir, string baseName, string ext, Func<string, bool>? isFree = null)
    {
        isFree ??= p => !File.Exists(p);
        for (var i = 1; i < 10_000; i++)
        {
            var name = i == 1 ? $"{baseName}.{ext}" : $"{baseName} ({i}).{ext}";
            var path = Path.Combine(dir, name);
            if (isFree(path)) return path;
        }
        return Path.Combine(dir, $"{baseName} ({Guid.NewGuid():N}).{ext}");
    }

    /// <summary>Stable, collision-free, filesystem-safe name for caches keyed by an arbitrary identity.</summary>
    public static string CacheName(string key) => Util.Hashing.Md5Hex(key);
}
