using System.Text.Json.Serialization;

namespace Emo.Core.Models;

/// <summary>
/// One VK audio. <see cref="Id"/> is always "&lt;owner&gt;_&lt;audio&gt;" (owner may be
/// negative) — the same identity the mobile client keys everything by.
/// Immutable on purpose: lists share instances and UI state lives in row wrappers.
/// </summary>
public sealed record Track(
    string Id,
    string Title,
    string Artist,
    int DurationSec,
    string? CoverUrl,
    string? StreamUrl,
    string? AccessKey = null)
{
    /// <summary>
    /// VK returns blocked-for-this-region tracks with an empty url. The mobile
    /// client keeps them in lists with a "Недоступно" badge instead of hiding
    /// them, so the user can see what was lost; we do the same.
    /// </summary>
    [JsonIgnore]
    public bool IsUnavailable => string.IsNullOrEmpty(StreamUrl);

    [JsonIgnore]
    public bool IsVkTrack => VkIds.IsTrackId(Id);

    [JsonIgnore]
    public string DurationText => FormatDuration(DurationSec);

    public static string FormatDuration(int totalSec)
    {
        if (totalSec <= 0) return "";
        var h = totalSec / 3600;
        var m = totalSec % 3600 / 60;
        var s = totalSec % 60;
        return h > 0 ? $"{h}:{m:00}:{s:00}" : $"{m}:{s:00}";
    }
}

public static class VkIds
{
    /// <summary>
    /// Same rule as the mobile CacheRecovery filter (^-?\d+_\d+$). Anything else
    /// is not a VK audio and must never be sent to audio.* methods.
    /// </summary>
    public static bool IsTrackId(string? id)
    {
        if (string.IsNullOrEmpty(id)) return false;
        var span = id.AsSpan();
        var i = 0;
        if (span[0] == '-') i = 1;
        var ownerStart = i;
        while (i < span.Length && char.IsAsciiDigit(span[i])) i++;
        if (i == ownerStart || i >= span.Length || span[i] != '_') return false;
        i++;
        var audioStart = i;
        while (i < span.Length && char.IsAsciiDigit(span[i])) i++;
        return i > audioStart && i == span.Length;
    }

    /// <summary>Splits "&lt;owner&gt;_&lt;audio&gt;"; false for anything else.</summary>
    public static bool TrySplit(string id, out string ownerId, out string audioId)
    {
        ownerId = audioId = "";
        if (!IsTrackId(id)) return false;
        var idx = id.IndexOf('_');
        ownerId = id[..idx];
        audioId = id[(idx + 1)..];
        return true;
    }
}

/// <summary>A VK playlist or album as the playlist-track loader needs it.</summary>
public sealed record Playlist(
    string Id,
    string OwnerId,
    string Title,
    string? AccessKey,
    string? CoverUrl,
    int TrackCount,
    /// <summary>Display-only second line for catalog albums ("Artist · 2021").</summary>
    string? Subtitle = null)
{
    [JsonIgnore]
    public string Key => $"{OwnerId}_{Id}";
}

/// <summary>A VK music artist (catalog entity, not a user/group). Id is VK's opaque string.</summary>
public sealed record VkArtist(string Id, string Name, string? PhotoUrl);

/// <summary>
/// One visual block of a catalog section ("Популярные треки", "Альбомы",
/// "Участвует в релизах", "Похожие исполнители"...). Normally exactly one of the
/// three lists is non-empty.
/// </summary>
public sealed record CatalogBlock(
    string Title,
    IReadOnlyList<Track> Tracks,
    IReadOnlyList<Playlist> Playlists,
    IReadOnlyList<VkArtist> Artists,
    string? MoreSectionId = null)
{
    public static CatalogBlock OfTracks(string title, IReadOnlyList<Track> tracks) =>
        new(title, tracks, Array.Empty<Playlist>(), Array.Empty<VkArtist>());

    public static CatalogBlock OfPlaylists(string title, IReadOnlyList<Playlist> playlists) =>
        new(title, Array.Empty<Track>(), playlists, Array.Empty<VkArtist>());
}

/// <summary>A catalog section page. NextFrom is the opaque start_from for the next page; null = end.</summary>
public sealed record CatalogPage(string? Title, IReadOnlyList<CatalogBlock> Blocks, string? NextFrom);

public sealed record ArtistPage(VkArtist Artist, IReadOnlyList<CatalogBlock> Blocks);

/// <summary>
/// Track-search ordering. Vk mirrors the official client (catalog search — VK's
/// own relevance ranking); the rest map onto audio.search's sort parameter.
/// </summary>
public enum TrackSearchSort
{
    Vk,
    Popular,
    Newest,
    Duration
}

public static class TrackSearchSortExtensions
{
    public static string Label(this TrackSearchSort s) => s switch
    {
        TrackSearchSort.Vk => "Как в VK",
        TrackSearchSort.Popular => "Популярные",
        TrackSearchSort.Newest => "Новые",
        TrackSearchSort.Duration => "По длительности",
        _ => s.ToString()
    };

    /// <summary>audio.search `sort`: 2 = popularity, 0 = date added, 1 = duration.</summary>
    public static int? ApiSort(this TrackSearchSort s) => s switch
    {
        TrackSearchSort.Popular => 2,
        TrackSearchSort.Newest => 0,
        TrackSearchSort.Duration => 1,
        _ => null
    };
}

/// <summary>Where the next page of track-search results comes from.</summary>
public abstract record SearchCursor
{
    /// <summary>Catalog section paging (catalog.getSection + start_from).</summary>
    public sealed record Catalog(string SectionId, string NextFrom) : SearchCursor;

    /// <summary>audio.search / audio.getAudiosByArtist offset paging.</summary>
    public sealed record Offset(int Value) : SearchCursor;
}

/// <param name="Next">Null when there is nothing more to load.</param>
/// <param name="Failed">
/// True when the request itself failed. Next then still points at the page that
/// failed, so a manual retry resumes instead of the list silently ending.
/// </param>
public sealed record TrackPage(IReadOnlyList<Track> Tracks, SearchCursor? Next, bool Failed = false)
{
    public static TrackPage Empty { get; } = new(Array.Empty<Track>(), null);
}

/// <summary>
/// First-page answer for a query: the tracks page plus whatever artists and
/// playlists VK's catalog search surfaced, so the other tabs render without a
/// second round-trip.
/// </summary>
public sealed record SearchBundle(TrackPage Tracks, IReadOnlyList<VkArtist> Artists, IReadOnlyList<Playlist> Playlists);

public sealed record Friend(long Id, string FirstName, string LastName, string? PhotoUrl)
{
    [JsonIgnore]
    public string FullName => $"{FirstName} {LastName}".Trim();
}

public enum FriendPlaylistsStatus { Ok, PrivacyDenied, NetworkError }

public sealed record FriendPlaylistsResult(FriendPlaylistsStatus Status, IReadOnlyList<Playlist> Playlists);

public enum FollowPlaylistOutcome { Followed, CopiedTracks, Failed }

public sealed record FollowPlaylistResult(FollowPlaylistOutcome Outcome, int Added = 0, int Total = 0);

/// <summary>Result of a paged audio.getPlaylists sweep.</summary>
/// <param name="Complete">False when a page failed midway — callers must not treat it as authoritative.</param>
public sealed record PlaylistFetch(IReadOnlyList<Playlist> Items, bool Complete);

/// <summary>
/// Media3 semantics kept as-is: the queue, not the player, owns repeat. Cycle
/// order Off → All → One → Off matches the mobile repeat button.
/// </summary>
public enum RepeatMode { Off = 0, One = 1, All = 2 }
