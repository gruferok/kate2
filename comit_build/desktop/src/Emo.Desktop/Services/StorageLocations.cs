using System.Diagnostics;
using System.Globalization;
using System.IO;
using Emo.Core.Storage;

namespace Emo.Desktop.Services;

/// <summary>
/// Small helpers shared by the storage settings page and the composition
/// root: resolving the configured folders, proving a folder is writable
/// before anything is pointed at it, and human-readable sizes.
/// </summary>
public static class StorageLocations
{
    public const int MinCacheMb = 64;

    public static string DownloadDir(AppSettings s) =>
        string.IsNullOrWhiteSpace(s.DownloadFolder) ? AppPaths.DefaultMusicDir() : s.DownloadFolder!;

    /// <summary>
    /// The configured stream cache folder, or the default one when it is not
    /// set or can't be used right now (unplugged drive, revoked access). It is
    /// only a cache, so silently falling back beats failing playback.
    /// </summary>
    public static string StreamCacheDir(AppSettings s, AppPaths paths)
    {
        if (string.IsNullOrWhiteSpace(s.StreamCacheFolder)) return paths.StreamCacheDir;
        try
        {
            Directory.CreateDirectory(s.StreamCacheFolder!);
            return s.StreamCacheFolder!;
        }
        catch (Exception)
        {
            return paths.StreamCacheDir;
        }
    }

    public static long CacheLimitBytes(AppSettings s) => Math.Max(MinCacheMb, s.StreamCacheMaxMb) * 1024L * 1024L;

    /// <summary>
    /// Creates the folder, writes and deletes a probe file. Returns null when
    /// the folder is usable, otherwise a message for the user. A folder that
    /// merely exists proves nothing: read-only media, a protected system path
    /// or a network share without write rights all pass Directory.Exists.
    /// </summary>
    public static string? ProbeWritable(string dir)
    {
        string full;
        try
        {
            full = Path.GetFullPath(dir);
        }
        catch (Exception)
        {
            return "Некорректный путь к папке";
        }
        var probe = Path.Combine(full, ".emo-write-test-" + Guid.NewGuid().ToString("N") + ".tmp");
        try
        {
            Directory.CreateDirectory(full);
            using (var fs = new FileStream(probe, FileMode.CreateNew, FileAccess.Write, FileShare.None, 1))
            {
                fs.WriteByte(0x45);
            }
            File.Delete(probe);
            return null;
        }
        catch (UnauthorizedAccessException)
        {
            return "Нет прав на запись в эту папку";
        }
        catch (PathTooLongException)
        {
            return "Слишком длинный путь к папке";
        }
        catch (Exception e) when (e is DirectoryNotFoundException or DriveNotFoundException)
        {
            return "Папка или диск недоступны";
        }
        catch (IOException)
        {
            return "Не удалось записать файл в эту папку";
        }
        catch (Exception e)
        {
            return "Папка недоступна: " + e.GetType().Name;
        }
        finally
        {
            try { if (File.Exists(probe)) File.Delete(probe); } catch (Exception) { }
        }
    }

    public static string Normalize(string dir)
    {
        try
        {
            var full = Path.GetFullPath(dir);
            // Keep "D:\" as is: trimming it would turn the drive root into "D:",
            // which Windows reads as "the current directory on D".
            var root = Path.GetPathRoot(full);
            return string.Equals(full, root, StringComparison.OrdinalIgnoreCase)
                ? full
                : full.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
        }
        catch (Exception)
        {
            return dir;
        }
    }

    public static bool SamePath(string? a, string? b) =>
        a != null && b != null && string.Equals(Normalize(a), Normalize(b), StringComparison.OrdinalIgnoreCase);

    /// <summary>True when <paramref name="file"/> sits directly in <paramref name="dir"/>.</summary>
    public static bool IsDirectlyIn(string file, string dir)
    {
        try
        {
            return SamePath(Path.GetDirectoryName(Path.GetFullPath(file)), dir);
        }
        catch (Exception)
        {
            return false;
        }
    }

    public static void OpenInExplorer(string dir)
    {
        Directory.CreateDirectory(dir);
        Process.Start(new ProcessStartInfo("explorer.exe", $"\"{dir}\"") { UseShellExecute = true });
    }

    // Russian decimal comma without depending on the ru-RU culture being installed.
    private static readonly NumberFormatInfo Ru = new() { NumberDecimalSeparator = "," };

    /// <summary>"0 Б", "740 КБ", "312 МБ", "3,1 ГБ".</summary>
    public static string FormatSize(long bytes)
    {
        if (bytes < 1024) return $"{bytes} Б";
        double kb = bytes / 1024.0;
        if (kb < 1024) return kb.ToString("0", Ru) + " КБ";
        double mb = kb / 1024.0;
        if (mb < 1024) return mb.ToString("0", Ru) + " МБ";
        double gb = mb / 1024.0;
        return gb.ToString(gb < 10 ? "0.#" : "0", Ru) + " ГБ";
    }

    public static string FormatMb(int mb) =>
        mb >= 1024 ? (mb / 1024.0).ToString("0.#", Ru) + " ГБ" : mb + " МБ";

    /// <summary>Russian plural: 1 трек, 2 трека, 5 треков.</summary>
    public static string Plural(int n, string one, string few, string many)
    {
        var n10 = n % 10;
        var n100 = n % 100;
        if (n10 == 1 && n100 != 11) return one;
        if (n10 is >= 2 and <= 4 && (n100 < 12 || n100 > 14)) return few;
        return many;
    }
}
