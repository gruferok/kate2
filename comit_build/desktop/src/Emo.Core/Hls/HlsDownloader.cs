using System.Net;
using Emo.Core.Util;

namespace Emo.Core.Hls;

public sealed record AudioDownloadResult(AudioCodec Codec, long Bytes);

/// <summary>Segment/URL answered 403/404/410 — the signed URL expired; a fresh audio.getById fixes it.</summary>
public sealed class UrlExpiredException(string message) : Exception(message);

/// <summary>
/// Fetches a VK track into a local file without any codec work:
///  - progressive URL (mp3) → streamed as-is;
///  - HLS (m3u8, AES-128) → segments fetched a few at a time, decrypted when
///    the playlist says so and the bytes aren't already plaintext TS, and
///    demuxed into a raw ADTS/MP3 elementary stream.
/// </summary>
public sealed class HlsDownloader
{
    private const string Tag = "HlsDownloader";

    /// <summary>
    /// Segments in flight per track. Small on purpose: enough to hide latency,
    /// gentle on VK's CDN when two tracks download at once.
    /// </summary>
    private const int SegmentWindow = 3;

    private readonly HttpClient _http;
    private readonly ILog _log;

    public HlsDownloader(HttpClient http, ILog log)
    {
        _http = http;
        _log = log;
    }

    public static bool IsHls(string url) => url.Contains(".m3u8", StringComparison.OrdinalIgnoreCase);

    /// <summary>Downloads <paramref name="url"/> into <paramref name="outputPath"/> (overwritten).</summary>
    public async Task<AudioDownloadResult> DownloadAsync(string url, string outputPath, IProgress<double>? progress, CancellationToken ct)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(outputPath))!);
        try
        {
            return IsHls(url)
                ? await DownloadHlsAsync(new Uri(url), outputPath, progress, ct).ConfigureAwait(false)
                : await DownloadProgressiveAsync(url, outputPath, progress, ct).ConfigureAwait(false);
        }
        catch
        {
            TryDelete(outputPath);
            throw;
        }
    }

    private async Task<AudioDownloadResult> DownloadProgressiveAsync(string url, string outputPath, IProgress<double>? progress, CancellationToken ct)
    {
        using var req = new HttpRequestMessage(HttpMethod.Get, url);
        using var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
        ThrowForStatus(resp, "progressive");
        var total = resp.Content.Headers.ContentLength ?? -1;
        await using var src = await resp.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
        await using var dst = new FileStream(outputPath, FileMode.Create, FileAccess.Write, FileShare.None, 81920, useAsync: true);
        var buffer = new byte[81920];
        long done = 0;
        var head = new byte[4];
        var headLen = 0;
        int n;
        while ((n = await src.ReadAsync(buffer, ct).ConfigureAwait(false)) > 0)
        {
            if (headLen < 4)
            {
                var take = Math.Min(4 - headLen, n);
                Array.Copy(buffer, 0, head, headLen, take);
                headLen += take;
            }
            await dst.WriteAsync(buffer.AsMemory(0, n), ct).ConfigureAwait(false);
            done += n;
            if (total > 0) progress?.Report(Math.Min(1.0, (double)done / total));
        }
        if (done < 1024) throw new InvalidDataException($"response too small ({done} B)");
        // VK serves mp3 progressively; an ADTS file would start with the 0xFFF1/9 sync.
        var codec = headLen >= 2 && head[0] == 0xFF && (head[1] & 0xF6) == 0xF0 ? AudioCodec.Aac : AudioCodec.Mp3;
        progress?.Report(1.0);
        return new AudioDownloadResult(codec, done);
    }

    private async Task<AudioDownloadResult> DownloadHlsAsync(Uri url, string outputPath, IProgress<double>? progress, CancellationToken ct)
    {
        var playlist = await FetchMediaPlaylistAsync(url, ct).ConfigureAwait(false);
        if (playlist.HasUnsupportedLayout) throw new NotSupportedException("fMP4/byte-range HLS не поддерживается");
        if (playlist.Segments.Count == 0) throw new InvalidDataException("HLS playlist has no segments");
        if (playlist.Segments.Any(s => s.Key is { Method: HlsKeyMethod.SampleAes or HlsKeyMethod.Unknown }))
            throw new NotSupportedException("SAMPLE-AES / неизвестное шифрование HLS не поддерживается");

        var keys = new Dictionary<Uri, byte[]>();
        await using var dst = new FileStream(outputPath, FileMode.Create, FileAccess.Write, FileShare.None, 81920, useAsync: false);
        var demux = new TsAudioDemuxer(dst);
        var segments = playlist.Segments;

        // Sliding window: keep up to SegmentWindow fetches running, consume in
        // order. The linked source stops the look-ahead fetches when one fails.
        using var windowCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var inFlight = new Queue<Task<byte[]>>();
        var next = 0;
        try
        {
            for (var i = 0; i < segments.Count; i++)
            {
                while (next < segments.Count && inFlight.Count < SegmentWindow)
                {
                    var seg = segments[next++];
                    inFlight.Enqueue(FetchBytesWithRetryAsync(seg.Uri, windowCts.Token));
                }
                var raw = await inFlight.Dequeue().ConfigureAwait(false);
                var segment = segments[i];
                var bytes = raw;
                if (segment.Key is { Method: HlsKeyMethod.Aes128 } key && !HlsCrypto.LooksLikePlainTs(raw))
                {
                    if (key.KeyUri == null) throw new InvalidDataException("AES-128 key without URI");
                    if (!keys.TryGetValue(key.KeyUri, out var keyBytes))
                    {
                        keyBytes = await FetchBytesWithRetryAsync(key.KeyUri, ct).ConfigureAwait(false);
                        if (keyBytes.Length != 16) throw new InvalidDataException($"AES key must be 16 bytes, got {keyBytes.Length}");
                        keys[key.KeyUri] = keyBytes;
                    }
                    var iv = key.Iv ?? M3u8Parser.SequenceIv(segment.SequenceNumber);
                    bytes = HlsCrypto.DecryptAes128Cbc(keyBytes, iv, raw);
                }
                if (bytes.Length == 0 || bytes[0] != HlsCrypto.TsSync)
                    throw new InvalidDataException($"segment {i} is not MPEG-TS after decrypt");
                demux.Feed(bytes);
                // Segments are self-contained: never glue one's leftover bytes to the next.
                demux.EndSegment();
                progress?.Report((i + 1.0) / segments.Count);
            }
        }
        finally
        {
            windowCts.Cancel();
            // Observe abandoned look-ahead fetches so their faults don't linger.
            foreach (var t in inFlight) _ = t.ContinueWith(static x => _ = x.Exception, TaskScheduler.Default);
        }
        demux.Complete();
        if (demux.BytesWritten == 0) throw new InvalidDataException("no audio stream found in HLS segments");
        var codec = demux.Codec == AudioCodec.Unknown ? AudioCodec.Mp3 : demux.Codec;
        _log.D(Tag, $"hls done: segments={segments.Count} codec={codec} bytes={demux.BytesWritten}");
        return new AudioDownloadResult(codec, demux.BytesWritten);
    }

    /// <summary>Resolves a master playlist to its best media playlist (bounded depth).</summary>
    public async Task<HlsPlaylist> FetchMediaPlaylistAsync(Uri url, CancellationToken ct)
    {
        for (var depth = 0; depth < 3; depth++)
        {
            var text = await FetchTextAsync(url, ct).ConfigureAwait(false);
            var pl = M3u8Parser.Parse(text, url);
            if (!pl.IsMaster) return pl;
            url = pl.BestVariant()!.Uri;
        }
        throw new InvalidDataException("HLS master playlists nest too deep");
    }

    private async Task<string> FetchTextAsync(Uri url, CancellationToken ct)
    {
        var bytes = await FetchBytesWithRetryAsync(url, ct).ConfigureAwait(false);
        return System.Text.Encoding.UTF8.GetString(bytes);
    }

    private async Task<byte[]> FetchBytesWithRetryAsync(Uri url, CancellationToken ct)
    {
        Exception? last = null;
        for (var attempt = 1; attempt <= 3; attempt++)
        {
            try
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, url);
                // Identity: a CDN that gzips a segment anyway would otherwise
                // hand us compressed bytes to concatenate (mobile audit bug #10).
                req.Headers.TryAddWithoutValidation("Accept-Encoding", "identity");
                using var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseContentRead, ct).ConfigureAwait(false);
                ThrowForStatus(resp, "segment");
                return await resp.Content.ReadAsByteArrayAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (UrlExpiredException)
            {
                throw;
            }
            catch (Exception e) when (e is HttpRequestException or IOException or TaskCanceledException)
            {
                last = e;
            }
            await Task.Delay(TimeSpan.FromMilliseconds(500 * attempt), ct).ConfigureAwait(false);
        }
        throw last ?? new IOException("segment fetch failed");
    }

    private static void ThrowForStatus(HttpResponseMessage resp, string what)
    {
        if (resp.IsSuccessStatusCode) return;
        if (resp.StatusCode is HttpStatusCode.Forbidden or HttpStatusCode.NotFound or HttpStatusCode.Gone)
            throw new UrlExpiredException($"{what}: HTTP {(int)resp.StatusCode}");
        throw new HttpRequestException($"{what}: HTTP {(int)resp.StatusCode}", null, resp.StatusCode);
    }

    private static void TryDelete(string path)
    {
        try { if (File.Exists(path)) File.Delete(path); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }
}
