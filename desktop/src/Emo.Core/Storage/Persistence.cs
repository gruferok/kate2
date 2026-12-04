using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.Json.Serialization.Metadata;
using Emo.Core.Hls;
using Emo.Core.Models;
using Emo.Core.Util;
using Emo.Core.Vk;

namespace Emo.Core.Storage;

public sealed class AppSettings
{
    public string? DeviceId { get; set; }
    public string? UserAgent { get; set; }
    public double Volume { get; set; } = 0.8;
    public RepeatMode Repeat { get; set; } = RepeatMode.Off;
    public bool Shuffle { get; set; }
    public bool QueuePanelOpen { get; set; } = true;
    public double WindowLeft { get; set; } = double.NaN;
    public double WindowTop { get; set; } = double.NaN;
    public double WindowWidth { get; set; } = 1200;
    public double WindowHeight { get; set; } = 760;
    public bool WindowMaximized { get; set; }
    public string? DownloadFolder { get; set; }
    public TrackSearchSort SearchSort { get; set; } = TrackSearchSort.Vk;
    /// <summary>"Recently played" cache folder; null = %LOCALAPPDATA%\EMO\stream-cache.</summary>
    public string? StreamCacheFolder { get; set; }
    /// <summary>Size cap for that cache; the oldest files go first once it is exceeded.</summary>
    public int StreamCacheMaxMb { get; set; } = 1024;
    /// <summary>Set when the user explicitly logs out so legacy sessions are not auto-reimported on next launch.</summary>
    public bool ExplicitLogout { get; set; }
}

/// <summary>A finished download: where the file lives and what it is.</summary>
public sealed record DownloadRecord(string TrackId, string Path, string Artist, string Title, int DurationSec, string? CoverUrl, AudioCodec Codec, long DownloadedAtMs)
{
    public Track ToTrack() => new(TrackId, Title, Artist, DurationSec, CoverUrl, null);
}

/// <summary>"What was playing" so the player comes back after a restart (paused, not auto-playing).</summary>
public sealed class PlaybackSnapshot
{
    public List<Track> Queue { get; set; } = new();
    public int Index { get; set; } = -1;
    public long PositionMs { get; set; }
}

[JsonSourceGenerationOptions(WriteIndented = false, UseStringEnumConverter = true, NumberHandling = JsonNumberHandling.AllowNamedFloatingPointLiterals)]
[JsonSerializable(typeof(AppSettings))]
[JsonSerializable(typeof(SessionData))]
[JsonSerializable(typeof(List<Track>))]
[JsonSerializable(typeof(List<Playlist>))]
[JsonSerializable(typeof(Dictionary<string, DownloadRecord>))]
[JsonSerializable(typeof(PlaybackSnapshot))]
public sealed partial class EmoJsonContext : JsonSerializerContext;

/// <summary>
/// Crash-safe JSON files: write to a sibling temp file, flush it to disk, then
/// atomically replace, so a kill or power loss mid-write never leaves a
/// truncated library behind.
/// </summary>
public static class JsonFile
{
    public static T? Load<T>(string path, JsonTypeInfo<T> info, ILog? log = null)
    {
        try
        {
            if (!File.Exists(path)) return default;
            using (var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 65536))
            {
                return JsonSerializer.Deserialize(fs, info);
            }
        }
        catch (JsonException e)
        {
            // Unparseable content: the caller falls back to empty data and its
            // next save would overwrite the file for good. Move it aside first
            // so a library/download index can still be recovered by hand.
            log?.W("JsonFile", $"load failed {Path.GetFileName(path)}: {e.GetType().Name}; kept as .corrupt");
            try { File.Move(path, path + ".corrupt", overwrite: true); }
            catch (Exception me) when (me is IOException or UnauthorizedAccessException) { }
            return default;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or NotSupportedException)
        {
            log?.W("JsonFile", $"load failed {Path.GetFileName(path)}: {e.GetType().Name}");
            return default;
        }
    }

    // Unique per write: two uncoordinated writers of the same file must never
    // share (and truncate / move away) one another's temp file.
    private static string TempPathFor(string path) => $"{path}.{Guid.NewGuid():N}.tmp";

    public static void Save<T>(string path, T value, JsonTypeInfo<T> info)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(path))!);
        var tmp = TempPathFor(path);
        try
        {
            using (var fs = new FileStream(tmp, FileMode.CreateNew, FileAccess.Write, FileShare.None, 65536))
            {
                JsonSerializer.Serialize(fs, value, info);
                // Without this the rename can reach the disk before the data
                // does, and a power cut leaves a zero-length "atomic" file.
                fs.Flush(flushToDisk: true);
            }
            File.Move(tmp, path, overwrite: true);
        }
        catch
        {
            TryDelete(tmp);
            throw;
        }
    }

    public static async Task SaveAsync<T>(string path, T value, JsonTypeInfo<T> info, CancellationToken ct = default)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(path))!);
        var tmp = TempPathFor(path);
        try
        {
            await using (var fs = new FileStream(tmp, FileMode.CreateNew, FileAccess.Write, FileShare.None, 65536, useAsync: true))
            {
                await JsonSerializer.SerializeAsync(fs, value, info, ct).ConfigureAwait(false);
                await fs.FlushAsync(ct).ConfigureAwait(false);
                fs.Flush(flushToDisk: true); // see Save: data must hit the disk before the rename
            }
            File.Move(tmp, path, overwrite: true);
        }
        catch
        {
            TryDelete(tmp);
            throw;
        }
    }

    private static void TryDelete(string path)
    {
        try { File.Delete(path); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }
}

/// <summary>
/// Session persisted as one encrypted blob. The protector is DPAPI
/// (CurrentUser) on Windows, so the token is unreadable to other accounts and
/// useless if the file is copied to another machine.
///
/// Loading is tolerant: older builds wrote the JSON in other field casings
/// and kept the device identity inside the blob, and some files ended up on
/// disk unencrypted. A file that can be read at all must yield its session —
/// dropping it "because the schema moved" is what threw live accounts to the
/// login screen. See <see cref="SessionCompat"/>.
/// </summary>
public sealed class ProtectedSessionStore : ISessionStore
{
    private readonly string _path;
    private readonly IDataProtector _protector;
    private readonly ILog _log;
    private readonly object _gate = new();
    private SessionData _data;

    /// <summary>
    /// Device id found in an old-format session file (null for current-format
    /// files). The stored token is bound to it — VK answers error 5 for any
    /// other device triple — so the host should seed its settings from here.
    /// </summary>
    public string? LegacyDeviceId { get; }

    /// <summary>See <see cref="LegacyDeviceId"/>.</summary>
    public string? LegacyUserAgent { get; }

    public ProtectedSessionStore(string path, IDataProtector protector, ILog log)
    {
        _path = path;
        _protector = protector;
        _log = log;
        var loaded = LoadOrEmpty();
        _data = loaded.Data;
        LegacyDeviceId = loaded.LegacyDeviceId;
        LegacyUserAgent = loaded.LegacyUserAgent;
    }

    public event Action? Changed;

    public SessionData Current { get { lock (_gate) return _data.Clone(); } }

    public void Update(Action<SessionData> mutate)
    {
        lock (_gate)
        {
            var copy = _data.Clone();
            mutate(copy);
            _data = copy;
            Persist(copy);
        }
        Changed?.Invoke();
    }

    public void Clear()
    {
        lock (_gate)
        {
            _data = new SessionData();
            try { if (File.Exists(_path)) File.Delete(_path); }
            catch (IOException e) { _log.W("Session", $"delete failed: {e.GetType().Name}"); }
        }
        Changed?.Invoke();
    }

    private SessionReadResult LoadOrEmpty()
    {
        try
        {
            if (!File.Exists(_path)) return new SessionReadResult(new SessionData(), null, null);
            var raw = File.ReadAllBytes(_path);

            // 1) Current format: DPAPI blob over JSON. 2) Older builds wrote
            // plain JSON (any BOM) — readable as-is. Whichever decodes, the
            // tolerant reader extracts the fields.
            byte[]? plain = null;
            try
            {
                plain = _protector.Unprotect(raw);
            }
            catch (Exception e)
            {
                _log.W("Session", $"unprotect failed ({e.GetType().Name}); trying plain JSON");
            }

            var result = SessionCompat.Read(plain ?? raw);
            // DPAPI "succeeded" into non-JSON garbage while the file itself
            // holds readable JSON: try the raw bytes before giving up.
            if (result == null && plain != null) result = SessionCompat.Read(raw);
            if (result == null)
            {
                // Not our JSON at all. Keep it for hand recovery instead of
                // letting the next save overwrite it, and start logged out.
                _log.W("Session", "load failed: unreadable; kept as .corrupt, starting logged out");
                try { File.Move(_path, _path + ".corrupt", overwrite: true); }
                catch (Exception me) when (me is IOException or UnauthorizedAccessException) { }
                return new SessionReadResult(new SessionData(), null, null);
            }
            return result;
        }
        catch (Exception e)
        {
            // A blob from another Windows account/machine can't be decrypted:
            // treat as logged out rather than crash at startup.
            _log.W("Session", $"load failed ({e.GetType().Name}); starting logged out");
            return new SessionReadResult(new SessionData(), null, null);
        }
    }

    private void Persist(SessionData data)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(_path))!);
            var plain = JsonSerializer.SerializeToUtf8Bytes(data, EmoJsonContext.Default.SessionData);
            var blob = _protector.Protect(plain);
            Array.Clear(plain);
            var tmp = _path + ".tmp";
            File.WriteAllBytes(tmp, blob);
            File.Move(tmp, _path, overwrite: true);
        }
        catch (Exception e)
        {
            _log.E("Session", $"persist failed: {e.GetType().Name}");
        }
    }
}
