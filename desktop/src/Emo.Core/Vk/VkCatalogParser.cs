using System.Text.Json;
using Emo.Core.Models;

namespace Emo.Core.Vk;

/// <summary>
/// Tree-based parsing for VK audio/catalog responses — port of VkCatalogParser.kt.
///
/// Deliberately not typed DTOs: the catalog.* family is the official client's
/// section/block protocol and its shape drifts between API versions (titles
/// move between a block and a preceding header block, "show all" section ids
/// hop between the button and its action, ids sometimes carry an access-key
/// suffix). Walking JsonElements lets every field be optional and an unknown
/// block be skipped instead of failing the whole page.
/// </summary>
public static class VkCatalogParser
{
    // ── Primitive helpers ────────────────────────────────────────────────────

    internal static string? Str(this JsonElement o, string name)
    {
        if (o.ValueKind != JsonValueKind.Object || !o.TryGetProperty(name, out var e)) return null;
        var s = e.ValueKind switch
        {
            JsonValueKind.String => e.GetString(),
            JsonValueKind.Number => e.GetRawText(),
            JsonValueKind.True => "true",
            JsonValueKind.False => "false",
            _ => null
        };
        return string.IsNullOrEmpty(s) ? null : s;
    }

    internal static long? Long(this JsonElement o, string name)
    {
        if (o.ValueKind != JsonValueKind.Object || !o.TryGetProperty(name, out var e)) return null;
        if (e.ValueKind == JsonValueKind.Number)
        {
            if (e.TryGetInt64(out var v)) return v;
            if (e.TryGetDouble(out var d)) return (long)d;
            return null;
        }
        if (e.ValueKind == JsonValueKind.String && long.TryParse(e.GetString(), out var sv)) return sv;
        return null;
    }

    internal static JsonElement? Obj(this JsonElement o, string name) =>
        o.ValueKind == JsonValueKind.Object && o.TryGetProperty(name, out var e) && e.ValueKind == JsonValueKind.Object ? e : null;

    internal static JsonElement? Arr(this JsonElement o, string name) =>
        o.ValueKind == JsonValueKind.Object && o.TryGetProperty(name, out var e) && e.ValueKind == JsonValueKind.Array ? e : null;

    internal static IEnumerable<JsonElement> Objects(this JsonElement? arr)
    {
        if (arr is not { ValueKind: JsonValueKind.Array } a) yield break;
        foreach (var e in a.EnumerateArray())
            if (e.ValueKind == JsonValueKind.Object) yield return e;
    }

    internal static IEnumerable<string> Strings(this JsonElement? arr)
    {
        if (arr is not { ValueKind: JsonValueKind.Array } a) yield break;
        foreach (var e in a.EnumerateArray())
        {
            var s = e.ValueKind switch
            {
                JsonValueKind.String => e.GetString(),
                JsonValueKind.Number => e.GetRawText(),
                _ => null
            };
            if (!string.IsNullOrEmpty(s)) yield return s;
        }
    }

    /// <summary>Parses a raw body into its `response` element (detached); null on an unparsable body.</summary>
    public static JsonElement? Response(string body)
    {
        try
        {
            using var doc = JsonDocument.Parse(body);
            return doc.RootElement.ValueKind == JsonValueKind.Object && doc.RootElement.TryGetProperty("response", out var r)
                ? r.Clone()
                : null;
        }
        catch (JsonException)
        {
            return null;
        }
    }

    /// <summary>
    /// Catalog id lists reference objects as "&lt;owner&gt;_&lt;id&gt;" but sometimes append
    /// the access key ("&lt;owner&gt;_&lt;id&gt;_&lt;key&gt;"). Lookup maps are keyed by the first two parts.
    /// </summary>
    public static string OwnerIdKey(string raw)
    {
        var parts = raw.Split('_');
        return parts.Length >= 2 ? $"{parts[0]}_{parts[1]}" : raw;
    }

    // ── Entities ─────────────────────────────────────────────────────────────

    /// <summary>
    /// One audio item. Used for EVERY audio list (audio.get, search, catalog),
    /// so one mapping rule feeds every screen — the mobile client learned the
    /// hard way that two mappers flip-flop stored values per screen.
    /// </summary>
    public static Track? Track(JsonElement o)
    {
        var owner = o.Long("owner_id");
        var id = o.Long("id");
        if (owner == null || id == null) return null;
        var thumb = o.Obj("album")?.Obj("thumb");
        var cover = thumb is { } t ? t.Str("photo_300") ?? t.Str("photo_135") : null;
        return new Track(
            Id: $"{owner}_{id}",
            Title: o.Str("title") ?? "Без названия",
            Artist: o.Str("artist") ?? "Неизвестный исполнитель",
            DurationSec: (int)(o.Long("duration") ?? 0),
            CoverUrl: cover,
            StreamUrl: o.Str("url"),
            AccessKey: o.Str("access_key"));
    }

    public static VkArtist? Artist(JsonElement o)
    {
        var id = o.Str("id");
        var name = o.Str("name");
        if (id == null || name == null) return null;
        return new VkArtist(id, name, ArtistPhoto(o));
    }

    /// <summary>
    /// Artist photos are a size ladder [{url,width,height}, ...]. Pick the
    /// smallest rendition still ≥ 300px wide (sharp in a tile without pulling
    /// a 1500px banner), else the widest available.
    /// </summary>
    private static string? ArtistPhoto(JsonElement o)
    {
        var ladder = (o.Arr("photo") ?? o.Arr("photos")).Objects()
            .Select(p => (Url: p.Str("url"), Width: p.Long("width") ?? 0))
            .Where(p => p.Url != null)
            .ToList();
        if (ladder.Count == 0) return null;
        var big = ladder.Where(p => p.Width >= 300).OrderBy(p => p.Width).FirstOrDefault();
        if (big.Url != null) return big.Url;
        return ladder.OrderByDescending(p => p.Width).First().Url;
    }

    /// <summary>
    /// A playlist/album the playlist-track loader can open. For a followed copy
    /// we resolve to the ORIGINAL (owner, id, key): audio.get on a copy we don't
    /// own comes back empty.
    /// </summary>
    public static Playlist? Playlist(JsonElement o)
    {
        var title = o.Str("title");
        if (title == null) return null;
        var original = o.Obj("original");
        var owner = original?.Long("owner_id") ?? o.Long("owner_id");
        var id = original?.Long("playlist_id") ?? o.Long("id");
        if (owner == null || id == null) return null;
        var key = original?.Str("access_key") ?? o.Str("access_key");
        // Albums carry `photo`; user playlists usually only `thumbs` (a mosaic source).
        var cover = PhotoOf(o.Obj("photo")) ?? PhotoOf(o.Arr("thumbs").Objects().Cast<JsonElement?>().FirstOrDefault());
        var artists = o.Arr("main_artists").Objects().Select(a => a.Str("name")).Where(n => n != null).ToList();
        var yearRaw = o.Long("year");
        long? year = yearRaw > 0 ? yearRaw : null;
        var parts = new List<string>();
        if (artists.Count > 0) parts.Add(string.Join(", ", artists));
        if (year != null) parts.Add(year.Value.ToString());
        return new Playlist(
            Id: id.Value.ToString(),
            OwnerId: owner.Value.ToString(),
            Title: title,
            AccessKey: key,
            CoverUrl: cover,
            TrackCount: (int)(o.Long("count") ?? 0),
            Subtitle: parts.Count > 0 ? string.Join(" · ", parts) : null);
    }

    /// <summary>
    /// The user's OWN playlists list keeps the LOCAL ids (the user's copy):
    /// audio.get and audio.deletePlaylist both work on the user's own pair,
    /// including followed playlists VK gave us a local copy of.
    /// </summary>
    public static Playlist? OwnPlaylist(JsonElement o)
    {
        var title = o.Str("title");
        var id = o.Long("id");
        var owner = o.Long("owner_id");
        if (title == null || id == null || owner == null) return null;
        var photo = o.Obj("photo");
        var cover = photo is { } p ? p.Str("photo_300") ?? p.Str("photo_135") : null;
        cover ??= PhotoOf(o.Arr("thumbs").Objects().Cast<JsonElement?>().FirstOrDefault());
        return new Playlist(id.Value.ToString(), owner.Value.ToString(), title, o.Str("access_key"), cover, (int)(o.Long("count") ?? 0));
    }

    private static string? PhotoOf(JsonElement? p) =>
        p is { } x ? x.Str("photo_300") ?? x.Str("photo_270") ?? x.Str("photo_135") : null;

    /// <summary>main_artists then featured_artists of one audio item, de-duplicated by id.</summary>
    public static IReadOnlyList<VkArtist> TrackArtists(JsonElement o)
    {
        var outMap = new List<VkArtist>();
        var seen = new HashSet<string>();
        foreach (var field in new[] { "main_artists", "featured_artists" })
            foreach (var a in o.Arr(field).Objects())
                if (Artist(a) is { } artist && seen.Add(artist.Id))
                    outMap.Add(artist);
        return outMap;
    }

    /// <summary>The artist with <paramref name="id"/> from a catalog answer's top-level `artists` array.</summary>
    public static VkArtist? ArtistFrom(JsonElement? response, string id)
    {
        if (response is not { ValueKind: JsonValueKind.Object } r) return null;
        foreach (var a in r.Arr("artists").Objects())
            if (a.Str("id") == id)
                return Artist(a);
        return null;
    }

    // ── Plain list responses ─────────────────────────────────────────────────

    /// <summary>Items of a {count, items} page, or a bare array (audio.getById answers that way).</summary>
    public static IReadOnlyList<JsonElement> Items(JsonElement? response)
    {
        if (response is not { } r) return Array.Empty<JsonElement>();
        return r.ValueKind switch
        {
            JsonValueKind.Array => ((JsonElement?)r).Objects().ToList(),
            JsonValueKind.Object => r.Arr("items").Objects().ToList(),
            _ => Array.Empty<JsonElement>()
        };
    }

    /// <summary>`count` of a {count, items} page, when present.</summary>
    public static int? Total(JsonElement? response) =>
        response is { ValueKind: JsonValueKind.Object } r && r.Long("count") is { } c ? (int)c : null;

    // ── Catalog ──────────────────────────────────────────────────────────────

    /// <summary>
    /// Parses a catalog answer — catalog.get* ({catalog:{sections}}) or
    /// catalog.getSection ({section:{...}}) — into blocks of resolved objects.
    /// For multi-section answers only the default section is read: that's the
    /// page the official client opens first; others are reachable through the
    /// blocks' "show all" ids.
    /// </summary>
    public static CatalogPage? ParseCatalogPage(JsonElement? response)
    {
        if (response is not { ValueKind: JsonValueKind.Object } root) return null;
        JsonElement section;
        if (root.Obj("section") is { } sec)
        {
            section = sec;
        }
        else
        {
            if (root.Obj("catalog") is not { } catalog) return null;
            var sections = catalog.Arr("sections").Objects().ToList();
            var defaultId = catalog.Str("default_section");
            var pick = sections.FirstOrDefault(s => s.Str("id") == defaultId);
            if (pick.ValueKind != JsonValueKind.Object) pick = sections.FirstOrDefault();
            if (pick.ValueKind != JsonValueKind.Object) return null;
            section = pick;
        }

        var audios = new Dictionary<string, Track>();
        foreach (var o in root.Arr("audios").Objects())
            if (Track(o) is { } t) audios[t.Id] = t;
        var playlists = new Dictionary<string, Playlist>();
        foreach (var o in root.Arr("playlists").Objects())
        {
            // Keyed by the id the block references (the object as listed), not
            // the resolved original — blocks point at the listed object.
            var owner = o.Long("owner_id");
            var id = o.Long("id");
            if (owner == null || id == null) continue;
            if (Playlist(o) is { } p) playlists[$"{owner}_{id}"] = p;
        }
        var artists = new Dictionary<string, VkArtist>();
        foreach (var o in root.Arr("artists").Objects())
            if (Artist(o) is { } a) artists[a.Id] = a;

        var blocks = new List<CatalogBlock>();
        // Newer layouts put the title (and "Показать все") on a separate header
        // block preceding the content block; older ones inline it in the content
        // block's layout. Carry the header forward to cover both.
        string? pendingTitle = null, pendingMore = null;
        foreach (var b in section.Arr("blocks").Objects())
        {
            var layout = b.Obj("layout");
            var layoutName = layout?.Str("name") ?? "";
            var ownTitle = layout?.Str("title");
            var ownMore = MoreSectionId(b);
            var trackIds = b.Arr("audios_ids").Strings().ToList();
            var playlistIds = b.Arr("playlists_ids").Strings().ToList();
            var artistIds = b.Arr("artists_ids").Strings().ToList();
            if (trackIds.Count == 0 && playlistIds.Count == 0 && artistIds.Count == 0)
            {
                if (layoutName.StartsWith("header", StringComparison.Ordinal) || ownTitle != null)
                {
                    pendingTitle = ownTitle ?? pendingTitle;
                    pendingMore = ownMore ?? pendingMore;
                }
                continue;
            }
            var tracks = DistinctBy(trackIds.Select(i => audios.GetValueOrDefault(OwnerIdKey(i))).OfType<Track>(), t => t.Id);
            var pls = DistinctBy(playlistIds.Select(i => playlists.GetValueOrDefault(OwnerIdKey(i))).OfType<Playlist>(), p => p.Key);
            var arts = DistinctBy(artistIds.Select(i => artists.GetValueOrDefault(i)).OfType<VkArtist>(), a => a.Id);
            var block = new CatalogBlock(
                Title: ownTitle ?? pendingTitle ?? DefaultTitle(trackIds, playlistIds),
                Tracks: tracks,
                Playlists: pls,
                Artists: arts,
                MoreSectionId: ownMore ?? pendingMore);
            pendingTitle = null;
            pendingMore = null;
            if (tracks.Count > 0 || pls.Count > 0 || arts.Count > 0) blocks.Add(block);
        }
        return new CatalogPage(section.Str("title"), blocks, section.Str("next_from"));
    }

    private static List<T> DistinctBy<T>(IEnumerable<T> items, Func<T, string> key)
    {
        var seen = new HashSet<string>();
        var list = new List<T>();
        foreach (var i in items)
            if (seen.Add(key(i))) list.Add(i);
        return list;
    }

    private static string DefaultTitle(List<string> trackIds, List<string> playlistIds) =>
        trackIds.Count > 0 ? "Треки" : playlistIds.Count > 0 ? "Альбомы и плейлисты" : "Исполнители";

    /// <summary>Section id behind a block's "show all" button, wherever this API version puts it.</summary>
    private static string? MoreSectionId(JsonElement block)
    {
        foreach (var btn in block.Arr("buttons").Objects())
        {
            var action = btn.Obj("action");
            var type = action?.Str("type") ?? "";
            var sectionId = btn.Str("section_id") ?? action?.Str("section_id");
            if (sectionId != null && (type.Length == 0 || type.Contains("section", StringComparison.Ordinal))) return sectionId;
        }
        return null;
    }
}
