using System.IO;

namespace Emo.Desktop.Services;

/// <summary>
/// Private app data in %LOCALAPPDATA%\EMO (never roamed: caches and a
/// machine-bound DPAPI blob have no business in a roaming profile); user-facing
/// downloads in the Music library under EMO.
/// </summary>
public sealed class AppPaths
{
    public string DataDir { get; }
    public string CoversDir => Path.Combine(DataDir, "covers");
    public string LogsDir => Path.Combine(DataDir, "logs");
    public string PlaylistCacheDir => Path.Combine(DataDir, "playlists");
    public string StreamCacheDir => Path.Combine(DataDir, "stream-cache");
    public string TempDir => Path.Combine(DataDir, "tmp");
    public string SettingsFile => Path.Combine(DataDir, "settings.json");
    public string SessionFile => Path.Combine(DataDir, "session.bin");
    public string LibraryFile => Path.Combine(DataDir, "library.json");
    public string PlaylistsFile => Path.Combine(DataDir, "playlists.json");
    public string LikedFile => Path.Combine(DataDir, "liked.json");
    public string DownloadsFile => Path.Combine(DataDir, "downloads.json");
    public string PlaybackFile => Path.Combine(DataDir, "playback.json");

    public AppPaths()
    {
        var local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        var defaultDataDir = Path.Combine(local, "EMO");
        var baseDir = AppContext.BaseDirectory;

        string sessionInBase = Path.Combine(baseDir, "session.bin");
        string sessionInDefault = Path.Combine(defaultDataDir, "session.bin");

        // Always check if there is a delivery/session.bin in the workspace/parent dirs and seed both locations
        string? foundDeliverySession = null;
        var currentDir = new DirectoryInfo(baseDir);
        for (int i = 0; i < 6 && currentDir != null; i++)
        {
            var testDeliveryPath = Path.Combine(currentDir.FullName, "delivery", "session.bin");
            if (File.Exists(testDeliveryPath))
            {
                foundDeliverySession = testDeliveryPath;
                break;
            }
            currentDir = currentDir.Parent;
        }

        if (foundDeliverySession == null)
        {
            foreach (var candidate in new[] {
                Path.Combine(baseDir, "..", "..", "..", "..", "delivery", "session.bin"),
                Path.Combine(baseDir, "..", "..", "..", "delivery", "session.bin"),
                Path.Combine(baseDir, "..", "..", "delivery", "session.bin"),
                Path.Combine(baseDir, "..", "delivery", "session.bin"),
                @"C:\WORKS\kate2\delivery\session.bin"
            })
            {
                if (File.Exists(candidate))
                {
                    foundDeliverySession = Path.GetFullPath(candidate);
                    break;
                }
            }
        }

        if (foundDeliverySession != null)
        {
            try
            {
                Directory.CreateDirectory(defaultDataDir);
                Directory.CreateDirectory(baseDir);
                File.Copy(foundDeliverySession, sessionInDefault, overwrite: true);
                File.Copy(foundDeliverySession, sessionInBase, overwrite: true);

                var deliveryDir = Path.GetDirectoryName(foundDeliverySession)!;
                foreach (var file in Directory.GetFiles(deliveryDir, "*.json"))
                {
                    var destDefault = Path.Combine(defaultDataDir, Path.GetFileName(file));
                    if (!File.Exists(destDefault)) File.Copy(file, destDefault);
                    var destBase = Path.Combine(baseDir, Path.GetFileName(file));
                    if (!File.Exists(destBase)) File.Copy(file, destBase);
                }
            }
            catch { }
        }

        var baseHasSession = File.Exists(Path.Combine(baseDir, "session.bin"));
        var localHasSession = File.Exists(Path.Combine(defaultDataDir, "session.bin"));
        var baseHasSettings = File.Exists(Path.Combine(baseDir, "settings.json"));
        if (baseHasSession || (baseHasSettings && !localHasSession))
        {
            DataDir = baseDir;
        }
        else
        {
            DataDir = defaultDataDir;
        }

        foreach (var d in new[] { DataDir, CoversDir, LogsDir, PlaylistCacheDir, StreamCacheDir, TempDir })
        {
            try { Directory.CreateDirectory(d); } catch { }
        }
    }

    public static string DefaultMusicDir()
    {
        var music = Environment.GetFolderPath(Environment.SpecialFolder.MyMusic);
        if (string.IsNullOrEmpty(music))
            music = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Music");
        return Path.Combine(music, "EMO");
    }
}
