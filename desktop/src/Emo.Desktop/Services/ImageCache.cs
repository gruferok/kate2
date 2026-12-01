using System.IO;
using System.Net.Http;
using System.Windows;
using System.Runtime.CompilerServices;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Emo.Core.Storage;
using Emo.Core.Util;

namespace Emo.Desktop.Services;

/// <summary>Anything that shows a cover. Key is an IDENTITY, not the URL.</summary>
public interface ICoverSource
{
    string? CoverUrl { get; }

    /// <summary>
    /// "vkart:&lt;trackId&gt;" / "vkpl:&lt;playlistId&gt;" style key. VK signs cover URLs
    /// and rotates the CDN shard/hash on every API refresh, so caching by URL
    /// would miss and covers would vanish offline (mobile CoverCacheKey lesson).
    /// </summary>
    string CoverKey { get; }
}

/// <summary>
/// Two-level cover cache: originals on disk (small VK jpegs), decoded bitmaps
/// in a byte-bounded LRU at DISPLAY size — a 40px row never holds a 300px
/// decode in memory.
/// </summary>
public sealed class ImageCache
{
    private const long MemoryBudgetBytes = 48L * 1024 * 1024;
    private const int MaxDiskFiles = 6000;

    private readonly HttpClient _http;
    private readonly string _dir;
    private readonly ILog _log;
    private readonly SemaphoreSlim _network = new(4);
    private readonly object _sync = new();
    private readonly Dictionary<string, Task<BitmapSource?>> _inflight = new();
    private readonly Dictionary<string, Task<FetchResult>> _inflightFiles = new();
    // url → Environment.TickCount64 before which it isn't retried (long.MaxValue:
    // never again this session). A plain "failed" set used to blank every cover
    // for the whole session after an offline start.
    private readonly Dictionary<string, long> _retryAfter = new();
    private const long TransientBackoffMs = 2 * 60 * 1000;
    private const int MaxRetryEntries = 1000;

    private enum FetchResult { Ok, Transient, Permanent }
    private readonly LinkedList<(string Key, BitmapSource Bitmap, long Bytes)> _lru = new();
    private readonly Dictionary<string, LinkedListNode<(string Key, BitmapSource Bitmap, long Bytes)>> _index = new();
    private long _bytes;

    public ImageCache(HttpClient http, string dir, ILog log)
    {
        _http = http;
        _dir = dir;
        _log = log;
    }

    private string PathFor(string key) => Path.Combine(_dir, FileNames.CacheName(key) + ".img");

    public string? CachedFilePath(string key)
    {
        var p = PathFor(key);
        return File.Exists(p) ? p : null;
    }

    public BitmapSource? TryGetMemory(string key, int px)
    {
        lock (_sync)
        {
            if (!_index.TryGetValue($"{key}|{px}", out var node)) return null;
            _lru.Remove(node);
            _lru.AddFirst(node);
            return node.Value.Bitmap;
        }
    }

    public Task<BitmapSource?> GetAsync(string? url, string key, int px)
    {
        var mk = $"{key}|{px}";
        lock (_sync)
        {
            if (_index.TryGetValue(mk, out var node))
            {
                _lru.Remove(node);
                _lru.AddFirst(node);
                return Task.FromResult<BitmapSource?>(node.Value.Bitmap);
            }
            if (_inflight.TryGetValue(mk, out var running)) return running;
            var task = LoadAsync(url, key, px, mk);
            if (!task.IsCompleted) _inflight[mk] = task;
            return task;
        }
    }

    /// <summary>Ensures the original is on disk (for the media overlay thumbnail) without decoding.</summary>
    public async Task<string?> EnsureFileAsync(string? url, string key)
    {
        var path = PathFor(key);
        if (File.Exists(path)) return path;
        if (string.IsNullOrEmpty(url) || !url.StartsWith("http", StringComparison.OrdinalIgnoreCase)) return null;
        return await DownloadToDiskDedupedAsync(url, path).ConfigureAwait(false) == FetchResult.Ok ? path : null;
    }

    private bool IsBackedOff(string url)
    {
        lock (_sync)
        {
            return _retryAfter.TryGetValue(url, out var until) && Environment.TickCount64 < until;
        }
    }

    private void RecordBackoff(string url, FetchResult r)
    {
        var now = Environment.TickCount64;
        lock (_sync)
        {
            if (_retryAfter.Count > MaxRetryEntries)
            {
                var expired = _retryAfter.Where(kv => kv.Value != long.MaxValue && kv.Value <= now).Select(kv => kv.Key).ToList();
                foreach (var k in expired) _retryAfter.Remove(k);
                if (_retryAfter.Count > MaxRetryEntries * 2) _retryAfter.Clear();
            }
            _retryAfter[url] = r == FetchResult.Permanent ? long.MaxValue : now + TransientBackoffMs;
        }
    }

    private Task<FetchResult> DownloadToDiskDedupedAsync(string url, string path)
    {
        lock (_sync)
        {
            if (_inflightFiles.TryGetValue(path, out var existing)) return existing;
            var task = DownloadToDiskTrackedAsync(url, path);
            if (!task.IsCompleted) _inflightFiles[path] = task;
            return task;
        }
    }

    private async Task<FetchResult> DownloadToDiskTrackedAsync(string url, string path)
    {
        try
        {
            return await DownloadToDiskAsync(url, path).ConfigureAwait(false);
        }
        finally
        {
            lock (_sync) _inflightFiles.Remove(path);
        }
    }

    private async Task<BitmapSource?> LoadAsync(string? url, string key, int px, string mk)
    {
        try
        {
            var path = PathFor(key);
            var bmp = File.Exists(path) ? await Task.Run(() => DecodeFile(path, px)) : null;
            if (bmp == null && !string.IsNullOrEmpty(url) && url.StartsWith("http", StringComparison.OrdinalIgnoreCase) && !IsBackedOff(url))
            {
                var r = await DownloadToDiskDedupedAsync(url, path);
                if (r == FetchResult.Ok)
                {
                    lock (_sync) _retryAfter.Remove(url);
                    bmp = await Task.Run(() => DecodeFile(path, px));
                }
                else
                {
                    RecordBackoff(url, r);
                }
            }
            if (bmp != null) Remember(mk, bmp);
            return bmp;
        }
        catch (Exception e)
        {
            _log.D("ImageCache", $"load failed: {e.GetType().Name}");
            return null;
        }
        finally
        {
            lock (_sync) _inflight.Remove(mk);
        }
    }

    private async Task<FetchResult> DownloadToDiskAsync(string url, string path)
    {
        await _network.WaitAsync().ConfigureAwait(false);
        string? tmp = null;
        try
        {
            using var resp = await _http.GetAsync(url).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode)
            {
                // A 4xx means this exact URL is dead (expired signature, removed
                // cover); VK hands out a fresh URL on the next refresh anyway.
                // 408/429 and 5xx are the server's momentary problem, not the URL's.
                var code = (int)resp.StatusCode;
                return code is >= 400 and < 500 and not 408 and not 429 ? FetchResult.Permanent : FetchResult.Transient;
            }
            var bytes = await resp.Content.ReadAsByteArrayAsync().ConfigureAwait(false);
            if (bytes.Length < 64) return FetchResult.Transient;
            // GUID, not thread id: after an await two downloads of the same key
            // can run on the same pool thread and would share one temp file.
            tmp = path + "." + Guid.NewGuid().ToString("N") + ".tmp";
            await File.WriteAllBytesAsync(tmp, bytes).ConfigureAwait(false);
            File.Move(tmp, path, overwrite: true);
            tmp = null;
            return FetchResult.Ok;
        }
        catch (Exception)
        {
            // Offline, DNS, timeout, disk: all worth another try later.
            return FetchResult.Transient;
        }
        finally
        {
            if (tmp != null)
            {
                try { File.Delete(tmp); } catch (Exception) { }
            }
            _network.Release();
        }
    }

    private static BitmapSource? DecodeFile(string path, int px)
    {
        try
        {
            using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
            var bi = new BitmapImage();
            bi.BeginInit();
            bi.CacheOption = BitmapCacheOption.OnLoad;
            bi.CreateOptions = BitmapCreateOptions.IgnoreColorProfile;
            if (px > 0) bi.DecodePixelWidth = px;
            bi.StreamSource = fs;
            bi.EndInit();
            // Frozen: decoded off the UI thread, shared by every row that shows it.
            bi.Freeze();
            return bi;
        }
        catch (IOException io) when ((io.HResult & 0xFFFF) is 32 or 33)
        {
            // Transient Windows sharing/lock violation — leave the file intact.
            return null;
        }
        catch (Exception)
        {
            // Corrupt partial file from an interrupted write: drop it so the
            // next request re-downloads instead of failing forever.
            try { File.Delete(path); } catch (Exception) { }
            return null;
        }
    }

    private void Remember(string mk, BitmapSource bmp)
    {
        lock (_sync)
        {
            if (_index.ContainsKey(mk)) return;
            var bytes = (long)bmp.PixelWidth * bmp.PixelHeight * 4;
            var node = _lru.AddFirst((mk, bmp, bytes));
            _index[mk] = node;
            _bytes += bytes;
            while (_bytes > MemoryBudgetBytes && _lru.Last is { } last)
            {
                _lru.RemoveLast();
                _index.Remove(last.Value.Key);
                _bytes -= last.Value.Bytes;
            }
        }
    }

    /// <summary>Background trim of the disk cache to the newest files. Run once at startup.</summary>
    public void TrimDiskInBackground() => Task.Run(() =>
    {
        try
        {
            var files = new DirectoryInfo(_dir).GetFiles("*.img");
            if (files.Length <= MaxDiskFiles) return;
            foreach (var f in files.OrderBy(f => f.LastWriteTimeUtc).Take(files.Length - MaxDiskFiles * 4 / 5))
            {
                try { f.Delete(); } catch (Exception) { }
            }
        }
        catch (Exception)
        {
        }
    });
}

/// <summary>
/// Attached property that loads a cover asynchronously at display size into
/// either an &lt;Image&gt; (Source) or a &lt;Border&gt; (Background ImageBrush — gives
/// rounded corners and circles for free, one element per tile). Safe under
/// container recycling: a late result is dropped if the element has been
/// rebound to another item meanwhile. Fallback (the EMO mark for tracks)
/// is painted when there is no cover or it fails to load, like TrackCover.
/// </summary>
public static class Cover
{
    public static ImageCache? Cache { get; set; }

    /// <summary>Device pixels per DIP of the main window; updated on DPI change.</summary>
    public static double DpiScale { get; set; } = 1.0;

    // One frozen brush per decoded bitmap, shared by every tile showing it.
    private static readonly ConditionalWeakTable<BitmapSource, ImageBrush> Brushes = new();

    public static readonly DependencyProperty SourceProperty = DependencyProperty.RegisterAttached(
        "Source", typeof(ICoverSource), typeof(Cover), new PropertyMetadata(null, OnSourceChanged));

    public static readonly DependencyProperty SizeProperty = DependencyProperty.RegisterAttached(
        "Size", typeof(double), typeof(Cover), new PropertyMetadata(52.0));

    public static readonly DependencyProperty FallbackProperty = DependencyProperty.RegisterAttached(
        "Fallback", typeof(Brush), typeof(Cover), new PropertyMetadata(null));

    public static ICoverSource? GetSource(DependencyObject d) => (ICoverSource?)d.GetValue(SourceProperty);
    public static void SetSource(DependencyObject d, ICoverSource? v) => d.SetValue(SourceProperty, v);
    public static double GetSize(DependencyObject d) => (double)d.GetValue(SizeProperty);
    public static void SetSize(DependencyObject d, double v) => d.SetValue(SizeProperty, v);
    public static Brush? GetFallback(DependencyObject d) => (Brush?)d.GetValue(FallbackProperty);
    public static void SetFallback(DependencyObject d, Brush? v) => d.SetValue(FallbackProperty, v);

    private static void Apply(DependencyObject d, BitmapSource? bmp, bool final)
    {
        switch (d)
        {
            case Border b:
                if (bmp != null) b.Background = BrushFor(bmp);
                else b.Background = final ? GetFallback(b) : null;
                break;
            case Image img:
                img.Source = bmp ?? (final && GetFallback(img) is ImageBrush ib ? ib.ImageSource : null);
                break;
        }
    }

    private static ImageBrush BrushFor(BitmapSource bmp) => Brushes.GetValue(bmp, static b =>
    {
        var brush = new ImageBrush(b) { Stretch = Stretch.UniformToFill };
        brush.Freeze();
        return brush;
    });

    private static async void OnSourceChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        var src = e.NewValue as ICoverSource;
        var cache = Cache;
        if (src == null || cache == null)
        {
            Apply(d, null, final: src != null);
            return;
        }
        var px = (int)Math.Ceiling(GetSize(d) * DpiScale);
        if (cache.TryGetMemory(src.CoverKey, px) is { } hit)
        {
            Apply(d, hit, final: true);
            return;
        }
        if (string.IsNullOrEmpty(src.CoverUrl) && cache.CachedFilePath(src.CoverKey) == null)
        {
            Apply(d, null, final: true);
            return;
        }
        Apply(d, null, final: false);
        var bmp = await cache.GetAsync(src.CoverUrl, src.CoverKey, px);
        if (ReferenceEquals(GetSource(d), src)) Apply(d, bmp, final: true);
    }
}
