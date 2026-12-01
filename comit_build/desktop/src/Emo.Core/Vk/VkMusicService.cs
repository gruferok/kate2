using System.Text.Json;
using Emo.Core.Models;
using Emo.Core.Util;

namespace Emo.Core.Vk;

/// <summary>
/// VK music operations — port of the network half of MusicRepositoryImpl.kt.
/// Persistence (the mobile Room layer) is the desktop host's business; this
/// class only talks to VK and maps answers into models.
/// </summary>
public sealed class VkMusicService
{
    private const string Tag = "VkMusic";

    private readonly VkApiClient _api;
    private readonly ISessionStore _session;
    private readonly ILog _log;

    // Artist credits never change per track, and "go to artist" is often
    // repeated (open, back, open again) — a small LRU saves the round-trip.
    private readonly LinkedList<(string Id, IReadOnlyList<VkArtist> Artists)> _artistLru = new();
    private const int ArtistLruSize = 200;

    public VkMusicService(VkApiClient api, ISessionStore session, ILog log)
    {
        _api = api;
        _session = session;
        _log = log;
    }

    private static Dictionary<string, string> P(params (string Key, string Value)[] kv)
    {
        var d = new Dictionary<string, string>(kv.Length);
        foreach (var (k, v) in kv) d[k] = v;
        return d;
    }

    private PageRequest AudioGet => (p, ct) => _api.TryCallAsync("audio.get", p, ct);

    private static List<Track> PlayableOnly(IEnumerable<Track> tracks) => tracks.Where(t => !t.IsUnavailable).ToList();

    private static List<T> Distinct<T>(IEnumerable<T> items, Func<T, string> key)
    {
        var seen = new HashSet<string>();
        return items.Where(i => seen.Add(key(i))).ToList();
    }

    // ── Account ──────────────────────────────────────────────────────────────

    public async Task<string?> ResolveUserIdAsync(CancellationToken ct = default)
    {
        var known = _session.Current.UserId;
        if (!string.IsNullOrEmpty(known) && known != "0") return known;
        var r = await _api.TryCallAsync("users.get", P(), ct).ConfigureAwait(false);
        var id = VkCatalogParser.Items(r).FirstOrDefault().Long("id")?.ToString();
        if (id != null) _session.Update(s => s.UserId = id);
        return id;
    }

    public async Task<string?> GetUserNameAsync(CancellationToken ct = default)
    {
        var r = await _api.TryCallAsync("users.get", P(), ct).ConfigureAwait(false);
        var u = VkCatalogParser.Items(r).FirstOrDefault();
        if (u.ValueKind != JsonValueKind.Object) return null;
        var name = $"{u.Str("first_name")} {u.Str("last_name")}".Trim();
        return name.Length > 0 ? name : null;
    }

    // ── Library & playlists ──────────────────────────────────────────────────

    /// <summary>
    /// The whole "Моя музыка", paged. Region-blocked tracks (empty url) are
    /// KEPT so the UI can show what was lost with a "Недоступно" badge.
    /// Null = first page failed; keep the cached set. Complete = false = merge, don't replace.
    /// </summary>
    public async Task<AudioFetch?> GetLibraryAsync(CancellationToken ct = default)
    {
        var owner = await ResolveUserIdAsync(ct).ConfigureAwait(false);
        if (owner == null) return null;
        var fetch = await VkPaging.FetchAudioAsync(AudioGet, P(("owner_id", owner)), ct).ConfigureAwait(false);
        if (fetch is { Complete: false })
            _log.W(Tag, $"getLibrary: partial snapshot ({fetch.Items.Count})");
        return fetch;
    }

    /// <summary>Own playlists, paged. Null = first page failed.</summary>
    public async Task<PlaylistFetch?> GetPlaylistsAsync(CancellationToken ct = default)
    {
        var owner = await ResolveUserIdAsync(ct).ConfigureAwait(false);
        if (owner == null) return null;
        var fetch = await VkPaging.FetchPlaylistsAsync(
            (p, c) => _api.TryCallAsync("audio.getPlaylists", p, c),
            P(("owner_id", owner)), VkCatalogParser.OwnPlaylist, ct).ConfigureAwait(false);
        if (fetch is { Complete: false })
            _log.W(Tag, $"getPlaylists: partial snapshot ({fetch.Items.Count})");
        return fetch;
    }

    /// <summary>All tracks of a playlist/album (own or foreign), paged. Null = first page failed; Complete = false = merge.</summary>
    public Task<AudioFetch?> GetPlaylistTracksAsync(Playlist playlist, CancellationToken ct = default)
    {
        var p = P(("owner_id", playlist.OwnerId), ("album_id", playlist.Id));
        if (!string.IsNullOrEmpty(playlist.AccessKey)) p["access_key"] = playlist.AccessKey;
        return VkPaging.FetchAudioAsync(AudioGet, p, ct);
    }

    public async Task<IReadOnlyList<Track>?> GetRecommendationsAsync(int count = 100, CancellationToken ct = default)
    {
        var r = await _api.TryCallAsync("audio.getRecommendations", P(("count", count.ToString()), ("shuffle", "1")), ct).ConfigureAwait(false);
        if (r == null) return null;
        return PlayableOnly(VkCatalogParser.Items(r).Select(VkCatalogParser.Track).OfType<Track>());
    }

    /// <summary>
    /// Fresh stream URL via audio.getById. VK signs HLS URLs with ~30 min
    /// expiry, so a stored URL must never be preferred for playback.
    /// </summary>
    public async Task<string> GetStreamUrlAsync(Track track, CancellationToken ct = default)
    {
        if (!track.IsVkTrack) throw new InvalidOperationException("not a VK track");
        var audios = string.IsNullOrEmpty(track.AccessKey) ? track.Id : $"{track.Id}_{track.AccessKey}";
        var r = await _api.CallAsync("audio.getById", P(("audios", audios)), ct).ConfigureAwait(false);
        var url = VkCatalogParser.Items(r).FirstOrDefault().Str("url");
        return string.IsNullOrEmpty(url) ? throw new InvalidOperationException("Трек недоступен в VK") : url;
    }

    // ── Mutations ────────────────────────────────────────────────────────────

    /// <summary>audio.add. Error 15 means it's already in the library — success.</summary>
    public async Task<bool> AddToMyMusicAsync(Track track, CancellationToken ct = default) =>
        await AddToMyMusicWithIdAsync(track, ct).ConfigureAwait(false) != null;

    /// <summary>
    /// audio.add, returning the id of the user's COPY ("&lt;me&gt;_&lt;newId&gt;"): VK
    /// answers with a fresh audio id, and only that id can later be passed to
    /// audio.delete. Null on failure; the original id when VK says it's
    /// already there (error 15) and gives no new id.
    /// </summary>
    public async Task<string?> AddToMyMusicWithIdAsync(Track track, CancellationToken ct = default)
    {
        // Invariant from the mobile client: non-VK ids never reach audio.*.
        if (!VkIds.TrySplit(track.Id, out var owner, out var audio)) return null;
        try
        {
            var r = await _api.CallAsync("audio.add", P(("owner_id", owner), ("audio_id", audio)), ct).ConfigureAwait(false);
            _log.I(Tag, $"addToMyMusic ok {track.Id}");
            var me = await ResolveUserIdAsync(ct).ConfigureAwait(false);
            return r.ValueKind == JsonValueKind.Number && r.TryGetInt64(out var newId) && me != null
                ? $"{me}_{newId}"
                : track.Id;
        }
        catch (VkApiException e) when (e.Code == 15)
        {
            return track.Id;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"addToMyMusic failed {track.Id}: {Redactor.Scrub(e.Message)}");
            return null;
        }
    }

    public async Task<bool> RemoveFromMyMusicAsync(Track track, CancellationToken ct = default)
    {
        if (!VkIds.TrySplit(track.Id, out var owner, out var audio)) return false;
        var r = await _api.TryCallAsync("audio.delete", P(("owner_id", owner), ("audio_id", audio)), ct).ConfigureAwait(false);
        return r is { ValueKind: JsonValueKind.Number } n && n.TryGetInt32(out var v) && v == 1;
    }

    /// <summary>
    /// audio.addToPlaylist (camelCase — the snake_case name does not exist).
    /// 15 = already in the playlist → idempotent success.
    /// </summary>
    public async Task<bool> AddToPlaylistAsync(Track track, Playlist playlist, CancellationToken ct = default)
    {
        if (!track.IsVkTrack) return false;
        try
        {
            await _api.CallAsync("audio.addToPlaylist",
                P(("audio_ids", track.Id), ("playlist_id", playlist.Id), ("owner_id", playlist.OwnerId)), ct).ConfigureAwait(false);
            return true;
        }
        catch (VkApiException e) when (e.Code == 15)
        {
            return true;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"addToPlaylist failed {track.Id}: {Redactor.Scrub(e.Message)}");
            return false;
        }
    }

    public async Task<bool> RemoveFromPlaylistAsync(Track track, Playlist playlist, CancellationToken ct = default)
    {
        if (!track.IsVkTrack) return false;
        try
        {
            await _api.CallAsync("audio.removeFromPlaylist",
                P(("audio_ids", track.Id), ("playlist_id", playlist.Id), ("owner_id", playlist.OwnerId)), ct).ConfigureAwait(false);
            return true;
        }
        catch (VkApiException e) when (e.Code == 15)
        {
            // Usually "not in playlist" — the desired end state either way.
            return true;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"removeFromPlaylist failed {track.Id}: {Redactor.Scrub(e.Message)}");
            return false;
        }
    }

    public async Task<Playlist?> CreatePlaylistAsync(string title, CancellationToken ct = default)
    {
        var name = title.Trim();
        if (name.Length == 0) return null;
        var owner = await ResolveUserIdAsync(ct).ConfigureAwait(false);
        if (owner == null) return null;
        // Answers with ONE playlist object, not a page.
        var r = await _api.TryCallAsync("audio.createPlaylist", P(("owner_id", owner), ("title", name)), ct).ConfigureAwait(false);
        if (r is not { ValueKind: JsonValueKind.Object } o) return null;
        var created = VkCatalogParser.OwnPlaylist(o);
        if (created == null && o.Long("id") is { } id) created = new Playlist(id.ToString(), owner, name, null, null, 0);
        return created;
    }

    /// <summary>
    /// Save a foreign playlist: audio.followPlaylist, falling back to copying
    /// its tracks into "Моя музыка" when VK refuses the follow.
    /// </summary>
    public async Task<FollowPlaylistResult> FollowOrCopyPlaylistAsync(Playlist playlist, IReadOnlyList<Track> tracks, CancellationToken ct = default)
    {
        var p = P(("owner_id", playlist.OwnerId), ("playlist_id", playlist.Id));
        if (!string.IsNullOrEmpty(playlist.AccessKey)) p["access_key"] = playlist.AccessKey;
        var followed = await _api.TryCallAsync("audio.followPlaylist", p, ct).ConfigureAwait(false) != null;
        if (followed) return new FollowPlaylistResult(FollowPlaylistOutcome.Followed);

        var added = 0;
        foreach (var t in tracks)
            if (await AddToMyMusicAsync(t, ct).ConfigureAwait(false)) added++;
        return added > 0 || tracks.Count == 0
            ? new FollowPlaylistResult(FollowPlaylistOutcome.CopiedTracks, added, tracks.Count)
            : new FollowPlaylistResult(FollowPlaylistOutcome.Failed);
    }

    // ── Discovery: search tabs, artist page, similar tracks ──────────────────

    private async Task<CatalogPage?> CatalogRequestAsync(string method, Dictionary<string, string> p, CancellationToken ct)
    {
        p["need_blocks"] = "1";
        p["v"] = VkConstants.CatalogApiVersion;
        var r = await _api.TryCallAsync(method, p, ct).ConfigureAwait(false);
        return VkCatalogParser.ParseCatalogPage(r);
    }

    /// <summary>
    /// One catalog call feeds all three search tabs. It is what the official
    /// app runs for its search screen, so its track order is VK's own
    /// relevance ranking — the thing plain audio.search visibly lacks.
    /// </summary>
    public async Task<SearchBundle> SearchAllAsync(string query, TrackSearchSort sort, bool performerOnly, CancellationToken ct = default)
    {
        var q = query.Trim();
        if (q.Length == 0) return new SearchBundle(TrackPage.Empty, Array.Empty<VkArtist>(), Array.Empty<Playlist>());
        var catalog = await CatalogRequestAsync("catalog.getAudioSearch", P(("query", q)), ct).ConfigureAwait(false);
        if (catalog == null) _log.W(Tag, "searchAll: catalog search unavailable, using audio.search");
        var blocks = catalog?.Blocks ?? Array.Empty<CatalogBlock>();
        var artists = Distinct(blocks.SelectMany(b => b.Artists), a => a.Id);
        var playlists = Distinct(blocks.SelectMany(b => b.Playlists), p => p.Key);
        var tracks = sort == TrackSearchSort.Vk && !performerOnly
            ? await CatalogSearchTracksAsync(catalog, ct).ConfigureAwait(false) ?? await AudioSearchPageAsync(q, sort, performerOnly, 0, ct).ConfigureAwait(false)
            : await AudioSearchPageAsync(q, sort, performerOnly, 0, ct).ConfigureAwait(false);
        return new SearchBundle(tracks, artists, playlists);
    }

    /// <summary>
    /// The catalog overview only previews a handful of tracks; the full ranked
    /// list sits behind the block's "Показать все" section. When that runs out
    /// (or isn't offered) paging continues with audio.search — the caller
    /// de-duplicates, so the tail just adds depth. Null when the catalog had no tracks.
    /// </summary>
    private async Task<TrackPage?> CatalogSearchTracksAsync(CatalogPage? catalog, CancellationToken ct)
    {
        var block = catalog?.Blocks.FirstOrDefault(b => b.Tracks.Count > 0);
        if (block == null) return null;
        if (block.MoreSectionId is { } moreId)
        {
            var section = await GetCatalogSectionAsync(moreId, null, ct).ConfigureAwait(false);
            var sectionTracks = PlayableOnly(section?.Blocks.SelectMany(b => b.Tracks) ?? Enumerable.Empty<Track>());
            if (sectionTracks.Count > 0)
            {
                SearchCursor next = section?.NextFrom is { } nf ? new SearchCursor.Catalog(moreId, nf) : new SearchCursor.Offset(0);
                return new TrackPage(sectionTracks, next);
            }
        }
        var preview = PlayableOnly(block.Tracks);
        return preview.Count == 0 ? null : new TrackPage(preview, new SearchCursor.Offset(0));
    }

    private async Task<TrackPage> AudioSearchPageAsync(string q, TrackSearchSort sort, bool performerOnly, int offset, CancellationToken ct)
    {
        var p = P(("q", q), ("count", "100"), ("offset", offset.ToString()),
            // Server-side typo correction, as the official search box does.
            ("auto_complete", "1"));
        if (sort.ApiSort() is { } s) p["sort"] = s.ToString();
        if (performerOnly) p["performer_only"] = "1";
        var r = await _api.TryCallAsync("audio.search", p, ct).ConfigureAwait(false);
        if (r == null) return new TrackPage(Array.Empty<Track>(), new SearchCursor.Offset(offset), Failed: true);
        var raw = VkCatalogParser.Items(r);
        var total = VkCatalogParser.Total(r);
        // Advance by what VK RETURNED (blocked rows included), never by the page size.
        var consumed = offset + raw.Count;
        var more = raw.Count > 0 && (total == null || consumed < total) && consumed < VkConstants.SearchOffsetCap;
        var tracks = PlayableOnly(raw.Select(VkCatalogParser.Track).OfType<Track>());
        return new TrackPage(tracks, more ? new SearchCursor.Offset(consumed) : null);
    }

    public async Task<TrackPage> SearchTracksMoreAsync(string query, TrackSearchSort sort, bool performerOnly, SearchCursor cursor, CancellationToken ct = default)
    {
        switch (cursor)
        {
            case SearchCursor.Offset o:
                return await AudioSearchPageAsync(query.Trim(), sort, performerOnly, o.Value, ct).ConfigureAwait(false);
            case SearchCursor.Catalog c:
                var section = await GetCatalogSectionAsync(c.SectionId, c.NextFrom, ct).ConfigureAwait(false);
                if (section == null) return new TrackPage(Array.Empty<Track>(), cursor, Failed: true);
                SearchCursor next = section.NextFrom is { } nf ? new SearchCursor.Catalog(c.SectionId, nf) : new SearchCursor.Offset(0);
                return new TrackPage(PlayableOnly(section.Blocks.SelectMany(b => b.Tracks)), next);
            default:
                return TrackPage.Empty;
        }
    }

    public async Task<IReadOnlyList<VkArtist>> SearchArtistsAsync(string query, CancellationToken ct = default)
    {
        var q = query.Trim();
        if (q.Length == 0) return Array.Empty<VkArtist>();
        var r = await _api.TryCallAsync("audio.searchArtists", P(("q", q), ("count", "50")), ct).ConfigureAwait(false);
        return Distinct(VkCatalogParser.Items(r).Select(VkCatalogParser.Artist).OfType<VkArtist>(), a => a.Id);
    }

    /// <summary>Official albums first (what people usually mean), then user playlists.</summary>
    public async Task<IReadOnlyList<Playlist>> SearchPlaylistsAsync(string query, CancellationToken ct = default)
    {
        var q = query.Trim();
        if (q.Length == 0) return Array.Empty<Playlist>();
        var all = new List<Playlist>();
        foreach (var method in new[] { "audio.searchAlbums", "audio.searchPlaylists" })
        {
            var r = await _api.TryCallAsync(method, P(("q", q), ("count", "50")), ct).ConfigureAwait(false);
            if (r == null) continue;
            all.AddRange(VkCatalogParser.Items(r).Select(VkCatalogParser.Playlist).OfType<Playlist>());
        }
        return Distinct(all, p => p.Key);
    }

    public Task<CatalogPage?> GetCatalogSectionAsync(string sectionId, string? startFrom, CancellationToken ct = default)
    {
        var p = P(("section_id", sectionId));
        if (startFrom != null) p["start_from"] = startFrom;
        return CatalogRequestAsync("catalog.getSection", p, ct);
    }

    public async Task<ArtistPage?> GetArtistPageAsync(string artistId, CancellationToken ct = default)
    {
        var r = await _api.TryCallAsync("catalog.getAudioArtist",
            P(("artist_id", artistId), ("need_blocks", "1"), ("v", VkConstants.CatalogApiVersion)), ct).ConfigureAwait(false);
        var catalog = VkCatalogParser.ParseCatalogPage(r);
        // The page's own artist shows up as a one-item "artists" block (the
        // banner); it belongs in the header, not in "similar artists".
        var blocks = (catalog?.Blocks ?? Array.Empty<CatalogBlock>())
            .Select(b => b.Artists.Count == 0 ? b : b with { Artists = b.Artists.Where(a => a.Id != artistId).ToList() })
            .Where(b => b.Tracks.Count > 0 || b.Playlists.Count > 0 || b.Artists.Count > 0)
            .ToList();
        var artist = VkCatalogParser.ArtistFrom(r, artistId) ?? await FetchArtistByIdAsync(artistId, ct).ConfigureAwait(false);
        if (blocks.Count > 0)
            return new ArtistPage(artist ?? new VkArtist(artistId, catalog?.Title ?? "", null), blocks);

        // Catalog unavailable (older token scope, API change): the legacy
        // per-artist methods still give tracks + albums, just without the
        // "appears on" / similar-artists blocks.
        _log.W(Tag, $"getArtistPage: catalog empty for {artistId}, using legacy methods");
        var tracks = await GetArtistTracksAsync(artistId, 0, ct).ConfigureAwait(false);
        var albumsR = await _api.TryCallAsync("audio.getAlbumsByArtist", P(("artist_id", artistId), ("count", "100")), ct).ConfigureAwait(false);
        var albums = VkCatalogParser.Items(albumsR).Select(VkCatalogParser.Playlist).OfType<Playlist>().ToList();
        var legacy = new List<CatalogBlock>();
        if (tracks.Tracks.Count > 0) legacy.Add(CatalogBlock.OfTracks("Треки", tracks.Tracks));
        if (albums.Count > 0) legacy.Add(CatalogBlock.OfPlaylists("Альбомы", albums));
        if (legacy.Count == 0 && artist == null) return null;
        return new ArtistPage(artist ?? new VkArtist(artistId, "", null), legacy);
    }

    private async Task<VkArtist?> FetchArtistByIdAsync(string artistId, CancellationToken ct)
    {
        var r = await _api.TryCallAsync("audio.getArtistById", P(("artist_id", artistId)), ct).ConfigureAwait(false);
        return r is { ValueKind: JsonValueKind.Object } o ? VkCatalogParser.Artist(o) : null;
    }

    /// <summary>All tracks of an artist, offset-paged. Blocked rows are kept (badged in the UI).</summary>
    public async Task<TrackPage> GetArtistTracksAsync(string artistId, int offset, CancellationToken ct = default)
    {
        var r = await _api.TryCallAsync("audio.getAudiosByArtist",
            P(("artist_id", artistId), ("count", "100"), ("offset", offset.ToString())), ct).ConfigureAwait(false);
        if (r == null) return new TrackPage(Array.Empty<Track>(), new SearchCursor.Offset(offset), Failed: true);
        var raw = VkCatalogParser.Items(r);
        var total = VkCatalogParser.Total(r);
        var consumed = offset + raw.Count;
        var more = raw.Count > 0 && (total == null || consumed < total) && consumed < 5_000;
        var tracks = raw.Select(VkCatalogParser.Track).OfType<Track>().ToList();
        return new TrackPage(tracks, more ? new SearchCursor.Offset(consumed) : null);
    }

    /// <summary>"Похожие треки": audio.getRecommendations seeded with target_audio.</summary>
    public async Task<IReadOnlyList<Track>?> GetSimilarTracksAsync(Track track, CancellationToken ct = default)
    {
        // Non-VK ids have no VK identity to seed recommendations.
        if (!track.IsVkTrack) return Array.Empty<Track>();
        var r = await _api.TryCallAsync("audio.getRecommendations",
            P(("target_audio", track.Id), ("count", "100"), ("shuffle", "0")), ct).ConfigureAwait(false);
        if (r == null) return null;
        return Distinct(PlayableOnly(VkCatalogParser.Items(r).Select(VkCatalogParser.Track).OfType<Track>())
            .Where(t => t.Id != track.Id), t => t.Id);
    }

    /// <summary>VK artists credited on a track (audio.getById main_artists + featured_artists).</summary>
    public async Task<IReadOnlyList<VkArtist>> GetTrackArtistsAsync(Track track, CancellationToken ct = default)
    {
        if (!track.IsVkTrack) return Array.Empty<VkArtist>();
        lock (_artistLru)
        {
            for (var n = _artistLru.First; n != null; n = n.Next)
            {
                if (n.Value.Id != track.Id) continue;
                _artistLru.Remove(n);
                _artistLru.AddFirst(n);
                return n.Value.Artists;
            }
        }
        var audios = string.IsNullOrEmpty(track.AccessKey) ? track.Id : $"{track.Id}_{track.AccessKey}";
        var r = await _api.TryCallAsync("audio.getById", P(("audios", audios)), ct).ConfigureAwait(false);
        var item = VkCatalogParser.Items(r).FirstOrDefault();
        if (item.ValueKind != JsonValueKind.Object) return Array.Empty<VkArtist>();
        var artists = VkCatalogParser.TrackArtists(item);
        if (artists.Count > 0)
        {
            lock (_artistLru)
            {
                _artistLru.AddFirst((track.Id, artists));
                while (_artistLru.Count > ArtistLruSize) _artistLru.RemoveLast();
            }
        }
        return artists;
    }

    // ── Friends ──────────────────────────────────────────────────────────────

    /// <summary>
    /// All friends, offset-paged: a single count=500 call silently dropped
    /// everyone past the first page. Null = first page failed; a later failure
    /// returns what we have (the list is display-only, never saved).
    /// </summary>
    public async Task<IReadOnlyList<Friend>?> GetFriendsAsync(int pageSize = 500, CancellationToken ct = default)
    {
        // VK's own friend limit; a runaway guard, not an expected size.
        const int hardCap = 10_000;
        var all = new List<Friend>();
        var seen = new HashSet<long>();
        var consumed = 0;
        int? total = null;
        while (true)
        {
            var r = await _api.TryCallAsync("friends.get",
                P(("fields", "photo_100,first_name,last_name"), ("order", "hints"),
                    ("count", pageSize.ToString()), ("offset", consumed.ToString())), ct).ConfigureAwait(false);
            if (r == null) return consumed == 0 ? null : all;
            var items = VkCatalogParser.Items(r);
            total ??= VkCatalogParser.Total(r);
            var added = 0;
            foreach (var o in items)
            {
                // Friends can't legitimately repeat: a page of pure repeats means
                // VK ignored the offset, and PageCursor stops on added == 0.
                if (o.Long("id") is not { } id || !seen.Add(id)) continue;
                added++;
                all.Add(new Friend(id, o.Str("first_name") ?? "", o.Str("last_name") ?? "", o.Str("photo_100")));
            }
            // Advance by what VK RETURNED, never by the page size (see PageCursor).
            consumed += items.Count;
            if (!PageCursor.ShouldContinue(consumed, items.Count, added, pageSize, total, hardCap)) break;
            await Task.Delay(VkPaging.PageGap, ct).ConfigureAwait(false);
        }
        return all;
    }

    public async Task<FriendPlaylistsResult> GetFriendPlaylistsAsync(long friendId, CancellationToken ct = default)
    {
        try
        {
            var fetch = await VkPaging.FetchPlaylistsAsync(
                async (p, c) =>
                {
                    // Only the first page surfaces VK errors — privacy (15) and
                    // auth decide the whole result; a later failure degrades to a
                    // partial list instead of discarding the pages we have.
                    if (p.TryGetValue("offset", out var off) && off == "0")
                        return await _api.CallAsync("audio.getPlaylists", p, c).ConfigureAwait(false);
                    return await _api.TryCallAsync("audio.getPlaylists", p, c).ConfigureAwait(false);
                },
                P(("owner_id", friendId.ToString())),
                // A friend's list resolves to originals: we hold no local copy of theirs.
                VkCatalogParser.Playlist, ct).ConfigureAwait(false);
            return fetch == null
                ? new FriendPlaylistsResult(FriendPlaylistsStatus.NetworkError, Array.Empty<Playlist>())
                : new FriendPlaylistsResult(FriendPlaylistsStatus.Ok, fetch.Items);
        }
        catch (VkApiException e) when (e.Code == 15 || e.Code == 201 || e.Code == 30)
        {
            return new FriendPlaylistsResult(FriendPlaylistsStatus.PrivacyDenied, Array.Empty<Playlist>());
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception e)
        {
            _log.W(Tag, $"getFriendPlaylists {friendId} failed: {Redactor.Scrub(e.Message)}");
            return new FriendPlaylistsResult(FriendPlaylistsStatus.NetworkError, Array.Empty<Playlist>());
        }
    }
}
