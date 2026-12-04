using System.Collections.ObjectModel;
using System.IO;
using System.Net.Http;
using System.Windows.Threading;
using Emo.Core.Hls;
using Emo.Core.Models;
using Emo.Core.Storage;
using Emo.Core.Util;
using Emo.Core.Vk;
using Emo.Desktop.Infrastructure;

namespace Emo.Desktop.Services;

public enum DownloadState { Queued, Running, Done, Failed, Canceled }

public sealed class DownloadItem : ObservableObject, ICoverSource
{
    private double _progress;
    private DownloadState _state;
    private string _status = "В очереди";

    public DownloadItem(Track track) => Track = track;

    public Track Track { get; }
    public string Title => Track.Title;
    public string Artist => Track.Artist;
    public string? CoverUrl => Track.CoverUrl;
    public string CoverKey => "vkart:" + Track.Id;

    public double Progress { get => _progress; set => Set(ref _progress, value); }

    public DownloadState State
    {
        get => _state;
        set
        {
            if (!Set(ref _state, value)) return;
            OnPropertyChanged(nameof(IsActive));
            OnPropertyChanged(nameof(CanRetry));
        }
    }

    public string Status { get => _status; set => Set(ref _status, value); }
    public bool IsActive => State is DownloadState.Queued or DownloadState.Running;
    public bool CanRetry => State is DownloadState.Failed or DownloadState.Canceled;

    internal CancellationTokenSource? Cts { get; set; }
}

/// <summary>
/// Offline downloads: at most two tracks at a time (VK's CDN rate-limits
/// bursts, and two saturate a home link anyway). Files land in the visible
/// music folder as "Artist - Title.ext"; the index maps track id → file.
/// </summary>
public sealed class DownloadService
{
    private const string Tag = "Downloads";

    private readonly AppPaths _paths;
    private readonly VkMusicService _music;
    private readonly HlsDownloader _downloader;
    private readonly ILog _log;
    private readonly Dispatcher _ui;
    private readonly SemaphoreSlim _slots = new(2);
    private readonly SemaphoreSlim _saveGate = new(1, 1);
    private readonly Dictionary<string, DownloadRecord> _index;
    // Ids whose download folder was missing when last checked (UI thread only).
    private readonly HashSet<string> _unavailable = new();

    public DownloadService(AppPaths paths, VkMusicService music, HlsDownloader downloader, ILog log, Dispatcher ui, string musicDir)
    {
        _paths = paths;
        _music = music;
        _downloader = downloader;
        _log = log;
        _ui = ui;
        MusicDir = musicDir;
        _index = JsonFile.Load(paths.DownloadsFile, EmoJsonContext.Default.DictionaryStringDownloadRecord, log) ?? new();
    }

    public string MusicDir { get; set; }

    public ObservableCollection<DownloadItem> Items { get; } = new();

    /// <summary>(trackId, isDownloaded) — rows update their badge from this.</summary>
    public event Action<string, bool>? DownloadedChanged;

    public event Action<string>? Notice;

    public bool IsDownloaded(string trackId) => _index.ContainsKey(trackId);

    public IReadOnlyCollection<string> DownloadedIds => _index.Keys;

    public IReadOnlyList<DownloadRecord> Records => _index.Values.OrderByDescending(r => r.DownloadedAtMs).ToList();

    /// <summary>
    /// The on-disk file for a track, only when it really exists and isn't a
    /// stub. A stale index entry is dropped instead of blocking a re-download
    /// forever (the mobile "phantom isCached" lesson).
    /// </summary>
    public string? GetPlayablePath(string trackId)
    {
        if (!_index.TryGetValue(trackId, out var rec)) return null;
        if (DownloadPlacement.IsUsableFile(rec.Path))
        {
            _unavailable.Remove(trackId);
            return rec.Path;
        }
        if (IsFolderUnreachable(rec.Path))
        {
            // Unplugged drive / offline share, not a deleted file: keep the
            // record so it plays locally again once the folder is back; stream for now.
            _unavailable.Add(trackId);
            return null;
        }
        _unavailable.Remove(trackId);
        _index.Remove(trackId);
        _ = SaveIndexAsync();
        DownloadedChanged?.Invoke(trackId, false);
        return null;
    }

    /// <summary>
    /// Indexed download whose folder is currently unreachable (unplugged drive,
    /// offline network share). Its record is kept, not forgotten.
    /// </summary>
    public bool IsUnavailable(string trackId) => _unavailable.Contains(trackId) && _index.ContainsKey(trackId);

    private static string? SafeDirectoryName(string? path)
    {
        try
        {
            var dir = Path.GetDirectoryName(path);
            return string.IsNullOrEmpty(dir) ? null : dir;
        }
        catch (Exception)
        {
            return null;
        }
    }

    /// <summary>
    /// True when the record's folder itself is missing. A path with no folder
    /// part is garbage, not "temporarily offline", so it counts as reachable
    /// (and gets dropped).
    /// </summary>
    private static bool IsFolderUnreachable(string? path) =>
        SafeDirectoryName(path) is { } dir && !Directory.Exists(dir);

    /// <summary>
    /// Startup sweep: forget files the user deleted in Explorer — but only when
    /// their folder is there. A missing folder means the drive or share is
    /// offline right now; dropping those records would lose them for good.
    /// </summary>
    public void ValidateInBackground()
    {
        var snapshot = _index.Values.ToList();
        Task.Run(() =>
            {
                // One Directory.Exists per folder and no per-file probes into an
                // absent one: every probe of an offline share can block for seconds.
                var folderUp = new Dictionary<string, bool>(StringComparer.OrdinalIgnoreCase);
                var gone = new List<DownloadRecord>();
                var unavailable = new List<string>();
                foreach (var r in snapshot)
                {
                    if (SafeDirectoryName(r.Path) is { } dir)
                    {
                        if (!folderUp.TryGetValue(dir, out var up)) folderUp[dir] = up = Directory.Exists(dir);
                        if (!up)
                        {
                            unavailable.Add(r.TrackId);
                            continue;
                        }
                    }
                    if (!DownloadPlacement.IsUsableFile(r.Path)) gone.Add(r);
                }
                try
                {
                    foreach (var f in Directory.GetFiles(_paths.TempDir, "*.part")) File.Delete(f);
                }
                catch (Exception)
                {
                }
                DownloadPlacement.CleanStaging(MusicDir);
                return (gone, unavailable);
            })
            .ContinueWith(t =>
            {
                if (t.IsCanceled || t.IsFaulted) return;
                var (gone, unavailable) = t.Result;
                foreach (var id in unavailable) _unavailable.Add(id);
                if (unavailable.Count > 0) _log.I(Tag, $"kept {unavailable.Count} downloads in unreachable folders");
                var removed = false;
                foreach (var r in gone)
                {
                    // A re-download may have replaced the record while the sweep ran.
                    if (!_index.TryGetValue(r.TrackId, out var cur) || cur.Path != r.Path) continue;
                    _index.Remove(r.TrackId);
                    DownloadedChanged?.Invoke(r.TrackId, false);
                    removed = true;
                }
                if (removed) _ = SaveIndexAsync();
            }, TaskScheduler.FromCurrentSynchronizationContext());
    }

    public bool Enqueue(Track track)
    {
        if (!track.IsVkTrack) return false;
        if (GetPlayablePath(track.Id) != null)
        {
            Notice?.Invoke("Уже скачан: " + track.Title);
            return false;
        }
        if (Items.Any(i => i.Track.Id == track.Id && i.IsActive)) return false;
        var existing = Items.FirstOrDefault(i => i.Track.Id == track.Id);
        if (existing != null) Items.Remove(existing);
        var item = new DownloadItem(track);
        Items.Insert(0, item);
        _ = RunAsync(item);
        return true;
    }

    public void Cancel(DownloadItem item)
    {
        var cts = item.Cts;
        if (cts == null) return;
        try { cts.Cancel(); }
        catch (ObjectDisposedException) { }
    }

    public void Retry(DownloadItem item)
    {
        if (!item.CanRetry) return;
        Items.Remove(item);
        Enqueue(item.Track);
    }

    public void ClearFinished()
    {
        foreach (var i in Items.Where(i => !i.IsActive).ToList()) Items.Remove(i);
    }

    public bool DeleteDownload(string trackId)
    {
        if (!_index.TryGetValue(trackId, out var rec)) return false;
        try
        {
            if (File.Exists(rec.Path)) File.Delete(rec.Path);
        }
        catch (Exception e)
        {
            _log.W(Tag, $"delete failed: {e.GetType().Name}");
            return false;
        }
        _index.Remove(trackId);
        _ = SaveIndexAsync();
        DownloadedChanged?.Invoke(trackId, false);
        return true;
    }

    private async Task RunAsync(DownloadItem item)
    {
        var id = item.Track.Id;
        using var cts = new CancellationTokenSource();
        item.Cts = cts;
        var ct = cts.Token;
        // Unique per run: a retry must never share a temp file with a previous
        // attempt that is still unwinding (its finally deletes the temp).
        var temp = Path.Combine(_paths.TempDir, $"{FileNames.CacheName("dl:" + id)}.{Guid.NewGuid():N}.part");
        try
        {
            await _slots.WaitAsync(ct);
            try
            {
                item.State = DownloadState.Running;
                item.Status = "Загрузка…";
                // Created on the UI thread, so reports are marshalled back to it.
                var progress = new Progress<double>(p => item.Progress = p);
                // Always a fresh URL: VK signs HLS URLs with a ~30 min expiry.
                var url = await _music.GetStreamUrlAsync(item.Track, ct);
                AudioDownloadResult result;
                try
                {
                    result = await _downloader.DownloadAsync(url, temp, progress, ct);
                }
                catch (UrlExpiredException)
                {
                    _log.I(Tag, $"url expired mid-download {id}, refetching");
                    url = await _music.GetStreamUrlAsync(item.Track, ct);
                    result = await _downloader.DownloadAsync(url, temp, progress, ct);
                }
                var musicDir = MusicDir;
                var final = await Task.Run(() => DownloadPlacement.Place(temp, musicDir, item.Track, result.Codec), ct);
                var t = item.Track;
                _index[id] = new DownloadRecord(id, final, t.Artist, t.Title, t.DurationSec, t.CoverUrl, result.Codec,
                    DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
                await SaveIndexAsync();
                item.Progress = 1;
                item.State = DownloadState.Done;
                item.Status = "Готово";
                _log.I(Tag, $"done {id} codec={result.Codec}");
                DownloadedChanged?.Invoke(id, true);
            }
            finally
            {
                _slots.Release();
            }
        }
        catch (OperationCanceledException)
        {
            item.State = DownloadState.Canceled;
            item.Status = "Отменено";
        }
        catch (VkAuthRequiredException)
        {
            item.State = DownloadState.Failed;
            item.Status = "Нужно войти заново";
        }
        catch (Exception e)
        {
            item.State = DownloadState.Failed;
            item.Status = "Ошибка: " + Friendly(e);
            _log.W(Tag, $"failed {id}: {e.GetType().Name} {Redactor.Scrub(e.Message)}");
        }
        finally
        {
            item.Cts = null;
            try { if (File.Exists(temp)) File.Delete(temp); } catch (Exception) { }
        }
    }

    private static string Friendly(Exception e) => e switch
    {
        UrlExpiredException => "ссылка VK устарела",
        NotSupportedException => e.Message,
        InvalidOperationException => e.Message,
        HttpRequestException => "нет сети",
        IOException => "ошибка записи на диск",
        UnauthorizedAccessException => "нет доступа к папке",
        _ => e.GetType().Name
    };

    private async Task SaveIndexAsync()
    {
        var snapshot = new Dictionary<string, DownloadRecord>(_index);
        await _saveGate.WaitAsync();
        try
        {
            await JsonFile.SaveAsync(_paths.DownloadsFile, snapshot, EmoJsonContext.Default.DictionaryStringDownloadRecord);
        }
        catch (Exception e)
        {
            _log.W(Tag, $"index save failed: {e.GetType().Name}");
        }
        finally
        {
            _saveGate.Release();
        }
    }

    // ── Storage settings: moving finished downloads (see DownloadRelocator) ──

    /// <summary>
    /// Re-points one record at its moved copy, but only while the record still
    /// names <paramref name="oldPath"/> — a track deleted or re-downloaded
    /// during the move keeps its current record. UI thread only.
    /// </summary>
    public bool RelocateRecord(string trackId, string oldPath, string newPath)
    {
        if (!_index.TryGetValue(trackId, out var cur) || cur.Path != oldPath) return false;
        _index[trackId] = cur with { Path = newPath };
        return true;
    }

    /// <summary>
    /// Saves the index and reports whether it reached the disk: a move deletes
    /// the original files only once the saved index names their copies. Same
    /// gate as every other save, snapshot taken on the UI thread first, so an
    /// older queued save can never land after this one.
    /// </summary>
    public async Task<bool> FlushIndexAsync()
    {
        var snapshot = new Dictionary<string, DownloadRecord>(_index);
        await _saveGate.WaitAsync();
        try
        {
            await JsonFile.SaveAsync(_paths.DownloadsFile, snapshot, EmoJsonContext.Default.DictionaryStringDownloadRecord);
            return true;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"index flush failed: {e.GetType().Name}");
            return false;
        }
        finally
        {
            _saveGate.Release();
        }
    }
}
