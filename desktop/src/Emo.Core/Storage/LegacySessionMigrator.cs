using Emo.Core.Util;

namespace Emo.Core.Storage;

public enum MigrationStatus
{
    SkippedExplicitLogout,
    AlreadyPresent,
    Migrated,
    NotFound
}

public sealed record LegacyMigrationResult(
    MigrationStatus Status,
    string? SourceDir,
    bool SettingsUpdated);

/// <summary>
/// Automatically recovers an active session (and matching DeviceId / UserAgent
/// + offline caches) from an earlier EMO / KatPlus installation or the bundled
/// `comit` / `delivery` / `publish` builds on startup, while respecting explicit
/// user logout.
/// </summary>
public static class LegacySessionMigrator
{
    private const string Tag = "Migration";
    private static readonly string[] DataJsonFiles =
    {
        "library.json",
        "playlists.json",
        "liked.json",
        "downloads.json",
        "playback.json"
    };

    public static LegacyMigrationResult TryMigrate(
        string targetDataDir,
        AppSettings settings,
        Func<byte[], byte[]?> unprotect,
        ILog log,
        IReadOnlyList<string>? candidateDirs = null)
    {
        if (settings.ExplicitLogout)
        {
            log.I(Tag, "skipping auto-migration (ExplicitLogout=true)");
            return new LegacyMigrationResult(MigrationStatus.SkippedExplicitLogout, null, false);
        }

        var targetSessionFile = Path.Combine(targetDataDir, "session.bin");
        var targetExisting = TryReadSessionFile(targetSessionFile, unprotect)
            ?? TryReadSessionFile(Path.Combine(targetDataDir, "session.json"), unprotect);
        if (targetExisting != null && targetExisting.Data.HasToken)
        {
            var settingsUpdated = AdoptIdentityIfMissing(targetDataDir, targetExisting, settings);
            return new LegacyMigrationResult(MigrationStatus.AlreadyPresent, targetDataDir, settingsUpdated);
        }

        var dirs = candidateDirs ?? DiscoverDefaultDirs(AppContext.BaseDirectory);
        var normalizedTarget = NormalizeDir(targetDataDir);
        var seen = new HashSet<string>(OperatingSystem.IsWindows() ? StringComparer.OrdinalIgnoreCase : StringComparer.Ordinal);
        if (normalizedTarget != null) seen.Add(normalizedTarget);

        foreach (var rawDir in dirs)
        {
            var dir = NormalizeDir(rawDir);
            if (dir == null || !seen.Add(dir) || !Directory.Exists(dir)) continue;

            var candidateFile = FindValidSessionFile(dir, unprotect, out var parsed);
            if (candidateFile == null || parsed == null) continue;

            try
            {
                Directory.CreateDirectory(targetDataDir);
                File.Copy(candidateFile, targetSessionFile, overwrite: true);
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                log.W(Tag, $"copy session from {dir} failed: {e.GetType().Name}");
                continue;
            }

            var settingsUpdated = AdoptIdentityFromSource(dir, parsed, settings, log);
            CopyMissingDataFiles(dir, targetDataDir);
            log.I(Tag, $"migrated session from {dir} (deviceRestored={settingsUpdated})");
            return new LegacyMigrationResult(MigrationStatus.Migrated, dir, settingsUpdated);
        }

        return new LegacyMigrationResult(MigrationStatus.NotFound, null, false);
    }

    public static IReadOnlyList<string> DiscoverDefaultDirs(string? baseDir = null)
    {
        var dirs = new List<string>();
        var effectiveBase = string.IsNullOrWhiteSpace(baseDir) ? AppContext.BaseDirectory : baseDir;
        if (!string.IsNullOrWhiteSpace(effectiveBase))
        {
            dirs.Add(effectiveBase);
            var cur = new DirectoryInfo(effectiveBase);
            for (var i = 0; i < 7 && cur != null; i++)
            {
                foreach (var sub in new[] { "comit", "comit_build", "delivery", "publish" })
                {
                    dirs.Add(Path.Combine(cur.FullName, sub));
                }
                cur = cur.Parent;
            }
        }

        var localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        if (!string.IsNullOrEmpty(localAppData))
        {
            dirs.Add(Path.Combine(localAppData, "EMO"));
            dirs.Add(Path.Combine(localAppData, "KatPlus"));
        }

        var roamingAppData = Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData);
        if (!string.IsNullOrEmpty(roamingAppData))
        {
            dirs.Add(Path.Combine(roamingAppData, "EMO"));
            dirs.Add(Path.Combine(roamingAppData, "KatPlus"));
        }

        return dirs;
    }

    private static string? FindValidSessionFile(string dir, Func<byte[], byte[]?> unprotect, out SessionReadResult? parsed)
    {
        foreach (var name in new[] { "session.bin", "session.json" })
        {
            var path = Path.Combine(dir, name);
            var read = TryReadSessionFile(path, unprotect);
            if (read != null && read.Data.HasToken)
            {
                parsed = read;
                return path;
            }
        }
        parsed = null;
        return null;
    }

    private static SessionReadResult? TryReadSessionFile(string path, Func<byte[], byte[]?> unprotect)
    {
        try
        {
            if (!File.Exists(path)) return null;
            var raw = File.ReadAllBytes(path);
            if (raw.Length == 0) return null;

            byte[]? plain = null;
            try
            {
                plain = unprotect(raw);
            }
            catch (Exception)
            {
            }

            var parsed = SessionCompat.Read(plain ?? raw);
            if (parsed == null && plain != null) parsed = SessionCompat.Read(raw);
            return parsed;
        }
        catch (Exception)
        {
            return null;
        }
    }

    private static bool AdoptIdentityFromSource(string sourceDir, SessionReadResult parsed, AppSettings targetSettings, ILog log)
    {
        var updated = false;
        var sourceSettingsPath = Path.Combine(sourceDir, "settings.json");
        var sourceSettings = File.Exists(sourceSettingsPath)
            ? JsonFile.Load(sourceSettingsPath, EmoJsonContext.Default.AppSettings, log)
            : null;

        var incomingDeviceId = NonEmpty(parsed.LegacyDeviceId) ?? NonEmpty(sourceSettings?.DeviceId);
        var incomingUserAgent = NonEmpty(parsed.LegacyUserAgent) ?? NonEmpty(sourceSettings?.UserAgent);

        if (incomingDeviceId != null && targetSettings.DeviceId != incomingDeviceId)
        {
            targetSettings.DeviceId = incomingDeviceId;
            updated = true;
        }
        if (incomingUserAgent != null && targetSettings.UserAgent != incomingUserAgent)
        {
            targetSettings.UserAgent = incomingUserAgent;
            updated = true;
        }
        if (sourceSettings != null)
        {
            if (string.IsNullOrWhiteSpace(targetSettings.DownloadFolder) && !string.IsNullOrWhiteSpace(sourceSettings.DownloadFolder))
            {
                targetSettings.DownloadFolder = sourceSettings.DownloadFolder;
                updated = true;
            }
            if (string.IsNullOrWhiteSpace(targetSettings.StreamCacheFolder) && !string.IsNullOrWhiteSpace(sourceSettings.StreamCacheFolder))
            {
                targetSettings.StreamCacheFolder = sourceSettings.StreamCacheFolder;
                updated = true;
            }
        }
        return updated;
    }

    private static bool AdoptIdentityIfMissing(string dataDir, SessionReadResult existing, AppSettings settings)
    {
        var updated = false;
        if (!string.IsNullOrWhiteSpace(existing.LegacyDeviceId) && settings.DeviceId != existing.LegacyDeviceId)
        {
            settings.DeviceId = existing.LegacyDeviceId;
            updated = true;
        }
        if (!string.IsNullOrWhiteSpace(existing.LegacyUserAgent) && settings.UserAgent != existing.LegacyUserAgent)
        {
            settings.UserAgent = existing.LegacyUserAgent;
            updated = true;
        }
        return updated;
    }

    private static void CopyMissingDataFiles(string sourceDir, string targetDataDir)
    {
        foreach (var file in DataJsonFiles)
        {
            var src = Path.Combine(sourceDir, file);
            var dst = Path.Combine(targetDataDir, file);
            if (!File.Exists(src) || File.Exists(dst)) continue;
            try { File.Copy(src, dst, overwrite: false); } catch (Exception) { }
        }
    }

    private static string? NormalizeDir(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return null;
        try
        {
            return Path.GetFullPath(path).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
        }
        catch (Exception)
        {
            return null;
        }
    }

    private static string? NonEmpty(string? s) => string.IsNullOrWhiteSpace(s) ? null : s.Trim();
}
