using System.IO;
using System.Text.RegularExpressions;
using Emo.Core.Hls;
using Emo.Core.Models;
using Emo.Core.Storage;
using Emo.Core.Util;

namespace Emo.Desktop.Services;

/// <summary>
/// Fallback playback path and small "recently played" cache. When Media
/// Foundation can't open VK's HLS directly (AdaptiveMediaSource refuses the
/// playlist, or the TS carries a codec its HLS stack rejects), the track is
/// fetched with our own downloader — decrypt + demux, no re-encode — and the
/// resulting file is played. Recently played files are kept up to a size cap
/// (settings: StreamCacheMaxMb, oldest-played go first) so replays and short
/// offline stretches don't hit the network again.
/// </summary>
public sealed class StreamCache
{
    private const string Tag = "StreamCache";
    private const long MinBytes = 64L * 1024 * 1024;

    // Only files this class named (md5 hex stem) are ever trimmed, cleared or
    // swept: the folder is user-selectable and may hold the user's own music,
    // browser downloads or even the EMO downloads folder itself.
    private static readonly Regex CacheFileName = new(@"^[0-9a-f]{32}\.(mp3|aac)$",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
    private static readonly Regex PartialFileName = new(@"^[0-9a-f]{32}(\.[0-9a-f]{32})?\.part$",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private readonly object _trimGate = new();
    private volatile string _dir;
    private long _maxBytes = 1024L * 1024 * 1024;
    private readonly HlsDownloader _downloader;
    private readonly ILog _log;

    public StreamCache(string dir, HlsDownloader downloader, ILog log)
    {
        _dir = dir;
        _downloader = downloader;
        _log = log;
    }

    /// <summary>Current cache folder.</summary>
    public string Folder => _dir;

    /// <summary>Size cap in bytes (floor 64 MB). Lowering it does not trim by itself; call <see cref="TrimInBackground"/>.</summary>
    public long MaxBytes
    {
        get => Interlocked.Read(ref _maxBytes);
        set => Interlocked.Exchange(ref _maxBytes, Math.Max(MinBytes, value));
    }

    /// <summary>
    /// Points the cache at another folder (the caller has already proved it
    /// writable). The old folder's files are only a cache: they are deleted in
    /// the background instead of being left behind where nobody looks. A file
    /// the player still holds open simply survives that sweep.
    /// </summary>
    public void SetDirectory(string dir)
    {
        Directory.CreateDirectory(dir);
        var old = _dir;
        _dir = dir;
        if (StorageLocations.SamePath(old, dir)) return;
        _log.I(Tag, "folder changed");
        _ = Task.Run(() =>
        {
            lock (_trimGate)
            {
                foreach (var f in CacheFiles(old)) TryDeleteFile(f.FullName);
            }
            TrimNow();
        });
    }

    private string Stem(string trackId) => Path.Combine(_dir, FileNames.CacheName("stream:" + trackId));

    public string? GetUsable(string trackId)
    {
        foreach (var ext in new[] { "mp3", "aac" })
        {
            var p = $"{Stem(trackId)}.{ext}";
            if (DownloadPlacement.IsUsableFile(p))
            {
                // Replays count as use: the size trim drops the least recently
                // PLAYED files, not the least recently fetched ones.
                try { File.SetLastWriteTimeUtc(p, DateTime.UtcNow); } catch (Exception) { }
                return p;
            }
        }
        return null;
    }

    public async Task<string> FetchAsync(Track track, string url, CancellationToken ct)
    {
        // Unique per fetch: two fetches of the same track (a quick re-click, the
        // media-failed fallback racing a replay) must not write into — or have
        // DownloadAsync's failure cleanup delete — each other's temp file.
        var temp = Stem(track.Id) + "." + Guid.NewGuid().ToString("N") + ".part";
        var result = await _downloader.DownloadAsync(url, temp, null, ct);
        var final = $"{Stem(track.Id)}.{result.Codec.FileExtension()}";
        try
        {
            File.Move(temp, final, overwrite: true);
        }
        catch (IOException) when (DownloadPlacement.IsUsableFile(final))
        {
            // A concurrent fetch already produced the file and the player may
            // hold it open (Windows refuses to replace an open file) — use it.
            TryDelete(temp);
        }
        catch
        {
            TryDelete(temp);
            throw;
        }
        Trim();
        _log.I("StreamCache", $"fallback fetch ok {track.Id} codec={result.Codec}");
        return final;
    }

    // Off the UI thread: with a multi-GB cap the folder can hold hundreds of files.
    private void Trim() => TrimInBackground();

    public void TrimInBackground() => _ = Task.Run(() => TrimNow());

    /// <summary>
    /// Deletes the least recently used files until the cache fits under
    /// <see cref="MaxBytes"/>. The newest file always stays, whatever its size:
    /// it is the one that is about to play.
    /// </summary>
    public void TrimNow()
    {
        lock (_trimGate)
        {
            try
            {
                var max = MaxBytes;
                var files = CacheFiles(_dir).OrderByDescending(f => f.LastWriteTimeUtc).ToList();
                long total = 0, freed = 0;
                var deleted = 0;
                for (var i = 0; i < files.Count; i++)
                {
                    var len = files[i].Length;
                    total += len;
                    if (i == 0 || total <= max) continue;
                    // A file that won't delete (open in the player) still counts
                    // toward the total, so everything older than it goes.
                    if (TryDeleteFile(files[i].FullName))
                    {
                        deleted++;
                        freed += len;
                    }
                }
                if (deleted > 0) _log.I(Tag, $"trim: deleted={deleted} freedMb={freed / (1024 * 1024)} capMb={max / (1024 * 1024)}");
            }
            catch (Exception e)
            {
                _log.W(Tag, $"trim failed: {e.GetType().Name}");
            }
        }
    }

    /// <summary>Bytes and file count currently in the cache. Touches the disk: call off the UI thread.</summary>
    public (long Bytes, int Files) Measure()
    {
        try
        {
            long bytes = 0;
            var count = 0;
            foreach (var f in CacheFiles(_dir))
            {
                bytes += f.Length;
                count++;
            }
            return (bytes, count);
        }
        catch (Exception)
        {
            return (0, 0);
        }
    }

    /// <summary>
    /// "Очистить кэш": deletes every cached track. Returns how many files could
    /// not be deleted (normally just the one the player has open).
    /// </summary>
    public int Clear()
    {
        lock (_trimGate)
        {
            var failed = 0;
            foreach (var f in CacheFiles(_dir))
            {
                if (!TryDeleteFile(f.FullName)) failed++;
            }
            _log.I(Tag, $"cleared, failed={failed}");
            return failed;
        }
    }

    private static IEnumerable<FileInfo> CacheFiles(string dir)
    {
        try
        {
            if (!Directory.Exists(dir)) return Array.Empty<FileInfo>();
            return new DirectoryInfo(dir).GetFiles().Where(f => CacheFileName.IsMatch(f.Name)).ToList();
        }
        catch (Exception)
        {
            return Array.Empty<FileInfo>();
        }
    }

    private static bool TryDeleteFile(string path)
    {
        try
        {
            File.Delete(path);
            return true;
        }
        catch (IOException)
        {
            return false;
        }
        catch (UnauthorizedAccessException)
        {
            return false;
        }
    }

    private static void TryDelete(string path)
    {
        try { File.Delete(path); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    /// <summary>
    /// Leftover .part files from a crash are garbage — but only ours: a
    /// user-chosen folder may hold other programs' unfinished downloads.
    /// </summary>
    public void CleanPartials()
    {
        try
        {
            foreach (var f in Directory.GetFiles(_dir, "*.part"))
            {
                if (PartialFileName.IsMatch(Path.GetFileName(f))) TryDeleteFile(f);
            }
        }
        catch (Exception)
        {
        }
    }
}
