using Emo.Core.Models;
using Emo.Desktop.Infrastructure;
using Emo.Desktop.Services;

namespace Emo.Desktop.ViewModels;

/// <summary>
/// One visible track. The Track itself is immutable and shared; only the UI
/// badges live here and are pushed by <see cref="RowRegistry"/>, so a badge
/// change touches the few rows showing that id instead of rebuilding lists.
/// </summary>
public sealed class TrackRow : ObservableObject, ICoverSource
{
    private bool _isCurrent;
    private bool _isDownloaded;
    private bool _isDownloading;
    private bool _isLiked;
    private bool _inLibrary;

    public TrackRow(Track track) => Track = track;

    public Track Track { get; }
    public string Id => Track.Id;
    public string Title => Track.Title;
    public string Artist => Track.Artist;
    public string DurationText => Track.DurationText;
    public bool IsUnavailable => Track.IsUnavailable && !_isDownloaded;
    public string? CoverUrl => Track.CoverUrl;
    public string CoverKey => "vkart:" + Track.Id;

    public bool IsCurrent { get => _isCurrent; set => Set(ref _isCurrent, value); }

    public bool IsDownloaded
    {
        get => _isDownloaded;
        set
        {
            if (Set(ref _isDownloaded, value)) OnPropertyChanged(nameof(IsUnavailable));
        }
    }

    public bool IsLiked { get => _isLiked; set => Set(ref _isLiked, value); }

    public bool IsDownloading { get => _isDownloading; set => Set(ref _isDownloading, value); }

    /// <summary>Drives the row's "add to my music" button, shown only when the track isn't there yet.</summary>
    public bool InLibrary
    {
        get => _inLibrary;
        set
        {
            if (Set(ref _inLibrary, value)) OnPropertyChanged(nameof(CanAddToLibrary));
        }
    }

    public bool CanAddToLibrary => !_inLibrary && Track.IsVkTrack;
}

public sealed class PlaylistRow : ICoverSource
{
    public PlaylistRow(Playlist p) => Playlist = p;
    public Playlist Playlist { get; }
    public string Title => Playlist.Title;
    public string Subtitle => Playlist.Subtitle ?? TrackCountText(Playlist.TrackCount);
    public string? CoverUrl => Playlist.CoverUrl;
    public string CoverKey => $"vkpl:{Playlist.OwnerId}_{Playlist.Id}";

    public static string TrackCountText(int n)
    {
        if (n <= 0) return "Плейлист";
        var mod10 = n % 10;
        var mod100 = n % 100;
        var word = mod10 == 1 && mod100 != 11 ? "трек"
            : mod10 is >= 2 and <= 4 && (mod100 < 12 || mod100 > 14) ? "трека"
            : "треков";
        return $"{n} {word}";
    }
}

public sealed class ArtistRow : ICoverSource
{
    public ArtistRow(VkArtist a) => Artist = a;
    public VkArtist Artist { get; }
    public string Name => Artist.Name;
    public string? CoverUrl => Artist.PhotoUrl;
    public string CoverKey => "vkartist:" + Artist.Id;
}

public sealed class FriendRow : ICoverSource
{
    public FriendRow(Friend f) => Friend = f;
    public Friend Friend { get; }
    public string Name => Friend.FullName;
    public string? CoverUrl => Friend.PhotoUrl;
    public string CoverKey => "vkuser:" + Friend.Id;
}

public sealed class QueueRow : ObservableObject, ICoverSource
{
    private bool _isCurrent;

    public QueueRow(Track track, long slotId, int index)
    {
        Track = track;
        SlotId = slotId;
        Index = index;
    }

    public Track Track { get; }
    public long SlotId { get; }
    public int Index { get; }
    public string Title => Track.Title;
    public string Artist => Track.Artist;
    public string? CoverUrl => Track.CoverUrl;
    public string CoverKey => "vkart:" + Track.Id;
    public bool IsCurrent { get => _isCurrent; set => Set(ref _isCurrent, value); }
}

/// <summary>
/// Creates rows with their badges pre-set and keeps weak handles by track id,
/// so "now playing", "downloaded" and "liked" flips are O(rows with that id).
/// Weak references let rows die with their page; dead handles are swept
/// periodically.
/// </summary>
public sealed class RowRegistry
{
    private readonly Dictionary<string, List<WeakReference<TrackRow>>> _byId = new();
    private readonly Func<string, bool> _isCurrent;
    private readonly Func<string, bool> _isDownloaded;
    private readonly Func<string, bool> _isLiked;
    private readonly Func<string, bool> _inLibrary;
    private readonly Func<string, bool> _isDownloading;
    private int _sinceSweep;

    public RowRegistry(Func<string, bool> isCurrent, Func<string, bool> isDownloaded, Func<string, bool> isLiked,
        Func<string, bool> inLibrary, Func<string, bool> isDownloading)
    {
        _isCurrent = isCurrent;
        _isDownloaded = isDownloaded;
        _isLiked = isLiked;
        _inLibrary = inLibrary;
        _isDownloading = isDownloading;
    }

    public TrackRow Create(Track t)
    {
        var row = new TrackRow(t)
        {
            IsCurrent = _isCurrent(t.Id),
            IsDownloaded = _isDownloaded(t.Id),
            IsLiked = _isLiked(t.Id),
            InLibrary = _inLibrary(t.Id),
            IsDownloading = _isDownloading(t.Id)
        };
        if (!_byId.TryGetValue(t.Id, out var list)) _byId[t.Id] = list = new List<WeakReference<TrackRow>>(1);
        list.Add(new WeakReference<TrackRow>(row));
        if (++_sinceSweep >= 5000) Sweep();
        return row;
    }

    public List<TrackRow> CreateAll(IEnumerable<Track> tracks) => tracks.Select(Create).ToList();

    public void Update(string id, Action<TrackRow> apply)
    {
        if (!_byId.TryGetValue(id, out var list)) return;
        foreach (var w in list)
            if (w.TryGetTarget(out var row)) apply(row);
    }

    private void Sweep()
    {
        _sinceSweep = 0;
        var dead = new List<string>();
        foreach (var (id, list) in _byId)
        {
            list.RemoveAll(w => !w.TryGetTarget(out _));
            if (list.Count == 0) dead.Add(id);
        }
        foreach (var id in dead) _byId.Remove(id);
    }
}
