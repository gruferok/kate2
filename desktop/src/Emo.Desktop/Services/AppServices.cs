using System.Net.Http;
using System.Windows.Threading;
using Emo.Core.Hls;
using Emo.Core.Storage;
using Emo.Core.Vk;

namespace Emo.Desktop.Services;

/// <summary>
/// Composition root. Everything is a process-wide singleton created once at
/// startup — there is exactly one HttpClient, one player and one view model.
/// </summary>
public sealed class AppServices : IDisposable
{
    public AppPaths Paths { get; }
    public FileLog Log { get; }
    public LibraryStore Store { get; }
    public AppSettings Settings { get; }
    public DeviceProfile Device { get; }
    public HttpClient Http { get; }
    public ISessionStore Session { get; }
    public VkApiClient Api { get; }
    public VkAuthClient Auth { get; }
    public VkMusicService Music { get; }
    public HlsDownloader Downloader { get; }
    public ImageCache Images { get; }
    public PlayerService Player { get; }
    public DownloadService Downloads { get; }
    public StreamCache StreamCache { get; }

    public AppServices(Dispatcher ui)
    {
        Paths = new AppPaths();
        Log = new FileLog(Paths.LogsDir);
        Store = new LibraryStore(Paths, Log);
        Settings = Store.LoadSettings();

        // The device identity must survive restarts: VK ties tokens to it.
        if (string.IsNullOrEmpty(Settings.DeviceId) || string.IsNullOrEmpty(Settings.UserAgent))
        {
            var fresh = DeviceProfile.CreateNew();
            Settings.DeviceId = fresh.DeviceId;
            Settings.UserAgent = fresh.UserAgent;
            Store.SaveSettings(Settings);
        }
        Device = new DeviceProfile(Settings.DeviceId!, Settings.UserAgent!);

        Http = EmoHttp.Create();
        Session = new ProtectedSessionStore(Paths.SessionFile, new DpapiProtector(), Log);
        Api = new VkApiClient(Http, Session, Device, Log)
        {
            Refresher = new VkTokenRefresher(Http, Session, Device, Log)
        };
        Auth = new VkAuthClient(Http, Session, Device, Log);
        Music = new VkMusicService(Api, Session, Log);
        Downloader = new HlsDownloader(Http, Log);
        Images = new ImageCache(Http, Paths.CoversDir, Log);
        Player = new PlayerService(ui, Log);
        StreamCache = new StreamCache(StorageLocations.StreamCacheDir(Settings, Paths), Downloader, Log)
        {
            MaxBytes = StorageLocations.CacheLimitBytes(Settings)
        };
        // Enforce the cap once per start too: a cache filled under a larger
        // limit (or before the size cap existed) shrinks without waiting for a fetch.
        StreamCache.TrimInBackground();
        Downloads = new DownloadService(Paths, Music, Downloader, Log, ui, StorageLocations.DownloadDir(Settings));
    }

    public void Dispose()
    {
        Player.Dispose();
        Http.Dispose();
        Log.Dispose();
    }
}
