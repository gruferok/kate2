using System.IO;
using System.Text.Json.Serialization.Metadata;
using Emo.Core.Models;
using Emo.Core.Storage;
using Emo.Core.Util;

namespace Emo.Desktop.Services;

/// <summary>
/// Local snapshots of VK lists (so the app opens instantly and works offline)
/// plus the purely local data: liked list, settings, last playback state.
/// Writes are serialised per file and always atomic (temp + replace).
/// </summary>
public sealed class LibraryStore
{
    private readonly AppPaths _paths;
    private readonly ILog _log;
    private readonly Dictionary<string, SemaphoreSlim> _gates = new();

    public LibraryStore(AppPaths paths, ILog log)
    {
        _paths = paths;
        _log = log;
    }

    public List<Track> LoadLibrary() => JsonFile.Load(_paths.LibraryFile, EmoJsonContext.Default.ListTrack, _log) ?? new();
    public Task SaveLibraryAsync(List<Track> tracks) => SaveAsync(_paths.LibraryFile, tracks, EmoJsonContext.Default.ListTrack);

    public List<Playlist> LoadPlaylists() => JsonFile.Load(_paths.PlaylistsFile, EmoJsonContext.Default.ListPlaylist, _log) ?? new();
    public Task SavePlaylistsAsync(List<Playlist> playlists) => SaveAsync(_paths.PlaylistsFile, playlists, EmoJsonContext.Default.ListPlaylist);

    public List<Track> LoadLiked() => JsonFile.Load(_paths.LikedFile, EmoJsonContext.Default.ListTrack, _log) ?? new();
    public Task SaveLikedAsync(List<Track> tracks) => SaveAsync(_paths.LikedFile, tracks, EmoJsonContext.Default.ListTrack);

    private string PlaylistFile(Playlist p) => Path.Combine(_paths.PlaylistCacheDir, FileNames.Sanitize($"{p.OwnerId}_{p.Id}") + ".json");
    public List<Track>? LoadPlaylistTracks(Playlist p) => JsonFile.Load(PlaylistFile(p), EmoJsonContext.Default.ListTrack, _log);
    public Task SavePlaylistTracksAsync(Playlist p, List<Track> tracks) => SaveAsync(PlaylistFile(p), tracks, EmoJsonContext.Default.ListTrack);

    public PlaybackSnapshot? LoadPlayback() => JsonFile.Load(_paths.PlaybackFile, EmoJsonContext.Default.PlaybackSnapshot, _log);

    /// <summary>
    /// Synchronous on purpose (the shutdown path must finish before exit), but
    /// serialised through the same per-file gate as the async saves: the VM
    /// fires these from Task.Run and from the UI thread, and two unordered
    /// writers used to race on one file.
    /// </summary>
    public void SavePlayback(PlaybackSnapshot snapshot) =>
        SaveSync(_paths.PlaybackFile, snapshot, EmoJsonContext.Default.PlaybackSnapshot);

    public AppSettings LoadSettings() => JsonFile.Load(_paths.SettingsFile, EmoJsonContext.Default.AppSettings, _log) ?? new AppSettings();

    public void SaveSettings(AppSettings settings) =>
        SaveSync(_paths.SettingsFile, settings, EmoJsonContext.Default.AppSettings);

    /// <summary>On logout: VK snapshots belong to the account; liked list, downloads and settings stay.</summary>
    public void ClearAccountCaches()
    {
        foreach (var f in new[] { _paths.LibraryFile, _paths.PlaylistsFile, _paths.PlaybackFile })
        {
            try { File.Delete(f); } catch (Exception) { }
        }
        try
        {
            foreach (var f in Directory.GetFiles(_paths.PlaylistCacheDir, "*.json")) File.Delete(f);
        }
        catch (Exception)
        {
        }
    }

    private SemaphoreSlim GateFor(string path)
    {
        lock (_gates)
        {
            if (!_gates.TryGetValue(path, out var gate)) _gates[path] = gate = new SemaphoreSlim(1, 1);
            return gate;
        }
    }

    private void SaveSync<T>(string path, T value, JsonTypeInfo<T> info)
    {
        var gate = GateFor(path);
        // Blocking wait is safe: every holder is either another SaveSync or a
        // SaveAsync whose continuations don't need this thread (ConfigureAwait(false)).
        gate.Wait();
        try
        {
            JsonFile.Save(path, value, info);
        }
        catch (Exception e)
        {
            _log.W("Store", $"save {Path.GetFileName(path)} failed: {e.GetType().Name}");
        }
        finally
        {
            gate.Release();
        }
    }

    private async Task SaveAsync<T>(string path, T value, JsonTypeInfo<T> info)
    {
        var gate = GateFor(path);
        await gate.WaitAsync().ConfigureAwait(false);
        try
        {
            await JsonFile.SaveAsync(path, value, info).ConfigureAwait(false);
        }
        catch (Exception e)
        {
            _log.W("Store", $"save {Path.GetFileName(path)} failed: {e.GetType().Name}");
        }
        finally
        {
            gate.Release();
        }
    }
}
