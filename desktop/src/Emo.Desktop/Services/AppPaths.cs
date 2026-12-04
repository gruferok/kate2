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
