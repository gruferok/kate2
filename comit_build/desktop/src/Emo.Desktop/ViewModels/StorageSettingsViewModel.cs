using System.ComponentModel;
using System.IO;
using System.Windows;
using System.Windows.Input;
using Emo.Core.Storage;
using Emo.Desktop.Infrastructure;
using Emo.Desktop.Services;
using Microsoft.Win32;

namespace Emo.Desktop.ViewModels;

/// <summary>One size pill of the stream cache limit ("256 МБ" … "5 ГБ").</summary>
public sealed class CacheLimitOption : ObservableObject
{
    private readonly Action<CacheLimitOption> _onPicked;
    private bool _isSelected;

    public CacheLimitOption(int mb, Action<CacheLimitOption> onPicked)
    {
        Mb = mb;
        Label = StorageLocations.FormatMb(mb);
        _onPicked = onPicked;
    }

    public int Mb { get; }
    public string Label { get; }

    /// <summary>Two-way bound to the pill; a user pick reports back to the page.</summary>
    public bool IsSelected
    {
        get => _isSelected;
        set
        {
            if (Set(ref _isSelected, value) && value) _onPicked(this);
        }
    }

    internal void SetSilently(bool value) => Set(ref _isSelected, value, nameof(IsSelected));
}

/// <summary>
/// "Хранилище": where downloads go, where the "recently played" cache lives
/// and how big it may grow. Every change applies immediately (DownloadService
/// .MusicDir, StreamCache.SetDirectory / MaxBytes) and is saved to settings
/// right away, not only at shutdown. Opened from the Downloads header and the
/// sidebar through <see cref="OpenCommand"/>.
/// </summary>
public sealed class StorageSettingsViewModel : PageViewModel
{
    private static readonly int[] LimitChoicesMb = { 256, 512, 1024, 2048, 5120 };

    /// <summary>Navigation entry point usable from XAML via x:Static (no shell changes needed).</summary>
    public static ICommand OpenCommand { get; } = new RelayCommand(() =>
    {
        var main = MainViewModel.Instance;
        if (main == null || main.CurrentPage is StorageSettingsViewModel) return;
        main.Navigate(new StorageSettingsViewModel(main));
    });

    private string? _downloadError, _cacheError, _downloadStats, _cacheUsage;
    private int _outsideCount;
    private double _cacheRatio;
    private bool _isApplying, _isClearing;
    private int _statsSeq, _usageSeq;

    public StorageSettingsViewModel(MainViewModel main) : base(main)
    {
        Subtitle = "Папки загрузок и кэша";

        ChangeDownloadFolderCommand = new AsyncCommand(ChangeDownloadFolderAsync);
        OpenDownloadFolderCommand = new RelayCommand(() => Open(DownloadFolder, e => DownloadError = e));
        ResetDownloadFolderCommand = new AsyncCommand(() => ApplyDownloadFolderAsync(AppPaths.DefaultMusicDir()));
        MoveDownloadsCommand = new AsyncCommand(MoveDownloadsAsync);

        ChangeCacheFolderCommand = new AsyncCommand(ChangeCacheFolderAsync);
        OpenCacheFolderCommand = new RelayCommand(() => Open(CacheFolder, e => CacheError = e));
        ResetCacheFolderCommand = new AsyncCommand(() => ApplyCacheFolderAsync(Main.Services.Paths.StreamCacheDir));
        ClearCacheCommand = new AsyncCommand(ClearCacheAsync);

        LimitOptions = LimitChoicesMb.Select(mb => new CacheLimitOption(mb, OnLimitPicked)).ToList();
        // A hand-edited value outside the list lights the nearest pill; it is
        // only rewritten once the user actually picks one.
        var current = Settings.StreamCacheMaxMb;
        LimitOptions.OrderBy(o => Math.Abs(o.Mb - current)).First().SetSilently(true);

        // Weak: the move state is process-wide and must not keep every page
        // instance ever opened alive.
        PropertyChangedEventManager.AddHandler(Move, OnMoveChanged, nameof(DownloadMoveState.IsRunning));
    }

    private void OnMoveChanged(object? sender, PropertyChangedEventArgs e)
    {
        OnPropertyChanged(nameof(CanEditDownloads));
        // A move started from another instance of the page finished: counts changed.
        if (!Move.IsRunning) _ = RefreshDownloadStatsAsync();
    }

    public override string Title => "Хранилище";

    private AppSettings Settings => Main.Services.Settings;
    private DownloadService Downloads => Main.Services.Downloads;
    private StreamCache Cache => Main.Services.StreamCache;

    // ── Downloads ────────────────────────────────────────────────────────────

    public string DownloadFolder => Downloads.MusicDir;
    public bool IsDefaultDownloadFolder => StorageLocations.SamePath(Downloads.MusicDir, AppPaths.DefaultMusicDir());

    public string? DownloadStats { get => _downloadStats; private set => Set(ref _downloadStats, value); }
    public string? DownloadError { get => _downloadError; private set => Set(ref _downloadError, value); }

    /// <summary>Indexed downloads that live outside the current folder (older folder choices).</summary>
    public int OutsideCount
    {
        get => _outsideCount;
        private set
        {
            if (!Set(ref _outsideCount, value)) return;
            OnPropertyChanged(nameof(HasOutside));
            OnPropertyChanged(nameof(OutsideText));
        }
    }

    public bool HasOutside => _outsideCount > 0;

    public string OutsideText => _outsideCount == 0
        ? ""
        : $"В других папках: {_outsideCount} {StorageLocations.Plural(_outsideCount, "файл", "файла", "файлов")}";

    /// <summary>Shared with any other open instance of the page: only one move runs at a time.</summary>
    public DownloadMoveState Move => DownloadRelocator.State;

    public ICommand ChangeDownloadFolderCommand { get; }
    public ICommand OpenDownloadFolderCommand { get; }
    public ICommand ResetDownloadFolderCommand { get; }
    public ICommand MoveDownloadsCommand { get; }

    // ── Stream cache ─────────────────────────────────────────────────────────

    public string CacheFolder => Cache.Folder;
    public bool IsDefaultCacheFolder => StorageLocations.SamePath(Cache.Folder, Main.Services.Paths.StreamCacheDir);

    public IReadOnlyList<CacheLimitOption> LimitOptions { get; }

    public string? CacheUsage { get => _cacheUsage; private set => Set(ref _cacheUsage, value); }
    public double CacheRatio { get => _cacheRatio; private set => Set(ref _cacheRatio, value); }
    public string? CacheError { get => _cacheError; private set => Set(ref _cacheError, value); }

    /// <summary>A folder check or change is in flight: folder buttons are disabled meanwhile.</summary>
    public bool IsApplying
    {
        get => _isApplying;
        private set
        {
            if (!Set(ref _isApplying, value)) return;
            OnPropertyChanged(nameof(CanEditDownloads));
            OnPropertyChanged(nameof(CanEditCache));
        }
    }

    /// <summary>Download folder buttons: not while a folder is being checked or a move is running.</summary>
    public bool CanEditDownloads => !_isApplying && !Move.IsRunning;

    public bool CanEditCache => !_isApplying;

    public bool IsClearing { get => _isClearing; private set => Set(ref _isClearing, value); }

    public ICommand ChangeCacheFolderCommand { get; }
    public ICommand OpenCacheFolderCommand { get; }
    public ICommand ResetCacheFolderCommand { get; }
    public ICommand ClearCacheCommand { get; }

    protected override async Task LoadAsync(bool force)
    {
        await Task.WhenAll(RefreshDownloadStatsAsync(), RefreshCacheUsageAsync());
    }

    // ── Download folder ──────────────────────────────────────────────────────

    private async Task ChangeDownloadFolderAsync()
    {
        var picked = PickFolder("Папка для скачанных треков", DownloadFolder);
        if (picked != null) await ApplyDownloadFolderAsync(picked);
    }

    private async Task ApplyDownloadFolderAsync(string dir)
    {
        if (IsApplying) return;
        DownloadError = null;
        if (Move.IsRunning)
        {
            // The running move keeps copying into the folder it started with.
            DownloadError = "Дождитесь окончания переноса";
            return;
        }
        var target = StorageLocations.Normalize(dir);
        var isDefault = StorageLocations.SamePath(target, AppPaths.DefaultMusicDir());
        if (StorageLocations.SamePath(target, Downloads.MusicDir))
        {
            PersistDownloadFolder(target, isDefault);
            return;
        }
        IsApplying = true;
        try
        {
            // Off the UI thread: probing an offline network path can hang for seconds.
            var error = await Task.Run(() => StorageLocations.ProbeWritable(target));
            if (error != null)
            {
                DownloadError = error;
                return;
            }
            // Downloads already running pick the folder up at placement time,
            // so they land here too. Finished files stay where they are: the
            // index keeps their full paths.
            Downloads.MusicDir = target;
            PersistDownloadFolder(target, isDefault);
            OnPropertyChanged(nameof(DownloadFolder));
            OnPropertyChanged(nameof(IsDefaultDownloadFolder));
            Main.Toast("Новые загрузки будут сохраняться в " + target);
        }
        finally
        {
            IsApplying = false;
        }
        await RefreshDownloadStatsAsync();
    }

    private void PersistDownloadFolder(string target, bool isDefault)
    {
        var value = isDefault ? null : target;
        if (Settings.DownloadFolder == value) return;
        Settings.DownloadFolder = value;
        SaveSettings();
    }

    private async Task MoveDownloadsAsync()
    {
        if (Move.IsRunning || IsApplying) return;
        DownloadError = null;
        await RefreshDownloadStatsAsync();
        var target = DownloadFolder;
        var n = OutsideCount;
        if (n == 0)
        {
            Main.Toast("Все скачанные треки уже в этой папке");
            return;
        }
        if (!Dialogs.Confirm("Перенести скачанные?",
                $"Файлов к переносу: {n}. Новая папка: {target}\n\n" +
                "Каждый файл копируется, размер копии сверяется, и только потом оригинал удаляется. " +
                "Если в новой папке уже есть файл с таким же именем, трек останется на старом месте.",
                "Перенести"))
            return;
        var error = await Task.Run(() => StorageLocations.ProbeWritable(target));
        if (error != null)
        {
            DownloadError = error;
            return;
        }
        try
        {
            var result = await DownloadRelocator.MoveAllAsync(Downloads, target, Main.Services.Log);
            Main.Toast(result.Summary());
        }
        finally
        {
            await RefreshDownloadStatsAsync();
        }
    }

    private async Task RefreshDownloadStatsAsync()
    {
        var seq = ++_statsSeq;
        var paths = Downloads.Records.Select(r => r.Path).ToList();
        var folder = DownloadFolder;
        var (bytes, outside) = await Task.Run(() =>
        {
            long total = 0;
            var outsideCount = 0;
            // One Directory.Exists per folder: per-file probes into an offline
            // share would each block for seconds.
            var folderUp = new Dictionary<string, bool>(StringComparer.OrdinalIgnoreCase);
            foreach (var p in paths)
            {
                if (!StorageLocations.IsDirectlyIn(p, folder)) outsideCount++;
                try
                {
                    var dir = Path.GetDirectoryName(p);
                    if (string.IsNullOrEmpty(dir)) continue;
                    if (!folderUp.TryGetValue(dir, out var up)) folderUp[dir] = up = Directory.Exists(dir);
                    if (!up) continue;
                    var fi = new FileInfo(p);
                    if (fi.Exists) total += fi.Length;
                }
                catch (Exception)
                {
                }
            }
            return (total, outsideCount);
        });
        if (seq != _statsSeq) return;
        var count = paths.Count;
        DownloadStats = count == 0
            ? "Скачанных треков пока нет"
            : $"Скачано: {count} {StorageLocations.Plural(count, "трек", "трека", "треков")} · {StorageLocations.FormatSize(bytes)}";
        OutsideCount = outside;
    }

    // ── Stream cache ─────────────────────────────────────────────────────────

    private async Task ChangeCacheFolderAsync()
    {
        var picked = PickFolder("Папка для кэша прослушанного", CacheFolder);
        if (picked != null) await ApplyCacheFolderAsync(picked);
    }

    private async Task ApplyCacheFolderAsync(string dir)
    {
        if (IsApplying) return;
        CacheError = null;
        var target = StorageLocations.Normalize(dir);
        var isDefault = StorageLocations.SamePath(target, Main.Services.Paths.StreamCacheDir);
        if (StorageLocations.SamePath(target, Cache.Folder))
        {
            PersistCacheFolder(target, isDefault);
            return;
        }
        IsApplying = true;
        try
        {
            var error = await Task.Run(() => StorageLocations.ProbeWritable(target));
            if (error != null)
            {
                CacheError = error;
                return;
            }
            Cache.SetDirectory(target);
            PersistCacheFolder(target, isDefault);
            OnPropertyChanged(nameof(CacheFolder));
            OnPropertyChanged(nameof(IsDefaultCacheFolder));
            Main.Toast("Кэш теперь хранится в " + target);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            CacheError = "Не удалось использовать эту папку";
        }
        finally
        {
            IsApplying = false;
        }
        await RefreshCacheUsageAsync();
    }

    private void PersistCacheFolder(string target, bool isDefault)
    {
        var value = isDefault ? null : target;
        if (Settings.StreamCacheFolder == value) return;
        Settings.StreamCacheFolder = value;
        SaveSettings();
    }

    private void OnLimitPicked(CacheLimitOption picked)
    {
        foreach (var o in LimitOptions)
        {
            if (!ReferenceEquals(o, picked)) o.SetSilently(false);
        }
        if (Settings.StreamCacheMaxMb == picked.Mb) return;
        Settings.StreamCacheMaxMb = picked.Mb;
        SaveSettings();
        Cache.MaxBytes = StorageLocations.CacheLimitBytes(Settings);
        _ = TrimAndRefreshAsync();
    }

    private async Task TrimAndRefreshAsync()
    {
        try
        {
            await Task.Run(() => Cache.TrimNow());
            await RefreshCacheUsageAsync();
        }
        catch (Exception e)
        {
            Main.LogWarn("cache trim after limit change failed", e);
        }
    }

    private async Task ClearCacheAsync()
    {
        if (IsClearing) return;
        if (!Dialogs.Confirm("Очистить кэш?",
                "Недавно прослушанные треки будут удалены с диска и при следующем прослушивании загрузятся заново. " +
                "Скачанные треки это не затронет.",
                "Очистить"))
            return;
        IsClearing = true;
        try
        {
            var failed = await Task.Run(() => Cache.Clear());
            Main.Toast(failed == 0
                ? "Кэш очищен"
                : $"Кэш очищен, кроме {failed} {StorageLocations.Plural(failed, "файла", "файлов", "файлов")}, занятых плеером");
        }
        finally
        {
            IsClearing = false;
            await RefreshCacheUsageAsync();
        }
    }

    private async Task RefreshCacheUsageAsync()
    {
        var seq = ++_usageSeq;
        var cache = Cache;
        var (bytes, files) = await Task.Run(() => cache.Measure());
        if (seq != _usageSeq) return;
        var cap = cache.MaxBytes;
        CacheUsage = files == 0
            ? $"Кэш пуст · лимит {StorageLocations.FormatSize(cap)}"
            : $"Занято {StorageLocations.FormatSize(bytes)} из {StorageLocations.FormatSize(cap)} · " +
              $"{files} {StorageLocations.Plural(files, "трек", "трека", "треков")}";
        CacheRatio = cap > 0 ? Math.Min(1, bytes / (double)cap) : 0;
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private void SaveSettings() => Main.Services.Store.SaveSettings(Settings);

    private static string? PickFolder(string title, string current)
    {
        var dlg = new OpenFolderDialog { Title = title, Multiselect = false };
        try
        {
            if (Directory.Exists(current)) dlg.InitialDirectory = current;
        }
        catch (Exception)
        {
        }
        var owner = Application.Current?.MainWindow;
        var ok = owner is { IsVisible: true } ? dlg.ShowDialog(owner) : dlg.ShowDialog();
        return ok == true && !string.IsNullOrWhiteSpace(dlg.FolderName) ? dlg.FolderName : null;
    }

    private void Open(string dir, Action<string?> setError)
    {
        setError(null);
        try
        {
            StorageLocations.OpenInExplorer(dir);
        }
        catch (Exception e)
        {
            Main.LogWarn("open folder failed", e);
            setError("Не удалось открыть папку");
        }
    }
}
