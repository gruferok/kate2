using System.Collections.ObjectModel;
using System.Windows.Input;
using Emo.Core.Models;
using Emo.Desktop.Behaviors;
using Emo.Desktop.Infrastructure;

namespace Emo.Desktop.ViewModels;

public enum SearchTab { Tracks, Artists, Playlists }

/// <summary>
/// Search with tabs, ordering and paging — port of the mobile VM's search
/// section (startSearch / reloadSearchTracks / loadMoreSearchTracks /
/// ensureSearchTabLoaded). Every in-flight request is cancelled before a newer
/// one starts: a slow answer for an earlier keystroke must never land on top
/// of the current query.
/// </summary>
public sealed class SearchPage : PageViewModel, ITrackQueueSource
{
    private string _query = "";
    private string _activeQuery = "";
    private SearchTab _tab = SearchTab.Tracks;
    private TrackSearchSort _sort;
    private bool _performerOnly;
    private ObservableCollection<TrackRow> _tracks = new();
    private ObservableCollection<ArtistRow> _artists = new();
    private ObservableCollection<PlaylistRow> _playlists = new();
    private SearchCursor? _cursor;
    private bool _tracksLoading, _tracksLoadingMore, _tracksFailed, _artistsLoading, _playlistsLoading;
    private string? _artistsLoadedFor, _playlistsLoadedFor;
    private CancellationTokenSource? _debounceCts, _searchCts, _moreCts, _tabCts;

    public SearchPage(MainViewModel main) : base(main)
    {
        _sort = main.Services.Settings.SearchSort;
        LoadMoreCommand = new RelayCommand(LoadMoreTracks);
        RetryCommand = new RelayCommand(() =>
        {
            if (_tracks.Count == 0) StartSearch(_activeQuery);
            else LoadMoreTracks();
        });
        ClearCommand = new RelayCommand(() => Query = "");
    }

    public override string Title => "Поиск";
    public override NavSection Section => NavSection.Search;

    public ICommand LoadMoreCommand { get; }
    public ICommand RetryCommand { get; }
    public ICommand ClearCommand { get; }

    public string Query
    {
        get => _query;
        set
        {
            if (Set(ref _query, value)) ScheduleSearch();
        }
    }

    public SearchTab Tab
    {
        get => _tab;
        set
        {
            if (!Set(ref _tab, value)) return;
            OnPropertyChanged(nameof(IsTracksTab));
            OnPropertyChanged(nameof(IsArtistsTab));
            OnPropertyChanged(nameof(IsPlaylistsTab));
            UpdateMessage();
            EnsureTabLoaded();
        }
    }

    public bool IsTracksTab => _tab == SearchTab.Tracks;
    public bool IsArtistsTab => _tab == SearchTab.Artists;
    public bool IsPlaylistsTab => _tab == SearchTab.Playlists;

    /// <summary>Changing the order only re-fetches tracks; artists/playlists don't depend on it.</summary>
    public TrackSearchSort Sort
    {
        get => _sort;
        set
        {
            if (!Set(ref _sort, value)) return;
            Main.Services.Settings.SearchSort = value;
            Main.SaveSettingsSoon();
            ReloadTracks();
        }
    }

    public bool PerformerOnly
    {
        get => _performerOnly;
        set
        {
            if (Set(ref _performerOnly, value)) ReloadTracks();
        }
    }

    public ObservableCollection<TrackRow> Tracks { get => _tracks; private set => Set(ref _tracks, value); }
    public ObservableCollection<ArtistRow> Artists { get => _artists; private set => Set(ref _artists, value); }
    public ObservableCollection<PlaylistRow> Playlists { get => _playlists; private set => Set(ref _playlists, value); }

    public bool TracksLoading { get => _tracksLoading; private set { if (Set(ref _tracksLoading, value)) UpdateMessage(); } }
    public bool TracksLoadingMore { get => _tracksLoadingMore; private set => Set(ref _tracksLoadingMore, value); }
    public bool TracksFailed { get => _tracksFailed; private set { if (Set(ref _tracksFailed, value)) UpdateMessage(); } }
    public bool ArtistsLoading { get => _artistsLoading; private set { if (Set(ref _artistsLoading, value)) UpdateMessage(); } }
    public bool PlaylistsLoading { get => _playlistsLoading; private set { if (Set(ref _playlistsLoading, value)) UpdateMessage(); } }
    public bool CanLoadMore => _cursor != null;
    public bool IsLoadingAny => TracksLoading || ArtistsLoading || PlaylistsLoading;

    public IReadOnlyList<Track> QueueTracks => _tracks.Select(r => r.Track).ToList();

    private void UpdateMessage()
    {
        OnPropertyChanged(nameof(IsLoadingAny));
        if (_activeQuery.Length == 0)
        {
            Message = "Найдите треки, исполнителей и альбомы VK";
            return;
        }
        Message = _tab switch
        {
            SearchTab.Tracks when TracksLoading => null,
            SearchTab.Tracks when _tracks.Count == 0 && TracksFailed => "Не удалось загрузить — проверьте сеть",
            SearchTab.Tracks when _tracks.Count == 0 => "Ничего не найдено",
            SearchTab.Artists when !ArtistsLoading && _artists.Count == 0 => "Исполнители не найдены",
            SearchTab.Playlists when !PlaylistsLoading && _playlists.Count == 0 => "Плейлисты не найдены",
            _ => null
        };
    }

    private async void ScheduleSearch()
    {
        var (cts, token) = ReplaceCts(ref _debounceCts);
        try
        {
            await Task.Delay(300, token);
        }
        catch (OperationCanceledException)
        {
            return;
        }
        finally
        {
            if (_debounceCts == cts) _debounceCts = null;
            cts.Dispose();
        }
        if (token.IsCancellationRequested) return;
        var q = _query.Trim();
        if (q == _activeQuery) return; // distinctUntilChanged
        StartSearch(q);
    }

    /// <summary>Search tracks BY an artist name (fallback when a track has no VK artist card).</summary>
    public void SearchByArtistName(string name)
    {
        var q = name.Trim();
        if (q.Length == 0) return;
        CancelAndDispose(ref _debounceCts);
        _performerOnly = true;
        OnPropertyChanged(nameof(PerformerOnly));
        _tab = SearchTab.Tracks;
        OnPropertyChanged(nameof(Tab));
        OnPropertyChanged(nameof(IsTracksTab));
        OnPropertyChanged(nameof(IsArtistsTab));
        OnPropertyChanged(nameof(IsPlaylistsTab));
        _query = q;
        OnPropertyChanged(nameof(Query));
        StartSearch(q);
    }

    private static (CancellationTokenSource Cts, CancellationToken Token) ReplaceCts(ref CancellationTokenSource? slot)
    {
        var old = slot;
        var next = slot = new CancellationTokenSource();
        var token = next.Token;
        if (old != null)
        {
            try { old.Cancel(); } catch (ObjectDisposedException) { }
            old.Dispose();
        }
        return (next, token);
    }

    private static void CancelAndDispose(ref CancellationTokenSource? slot)
    {
        var old = slot;
        slot = null;
        if (old != null)
        {
            try { old.Cancel(); } catch (ObjectDisposedException) { }
            old.Dispose();
        }
    }

    private void CancelAll()
    {
        CancelAndDispose(ref _searchCts);
        CancelAndDispose(ref _moreCts);
        CancelAndDispose(ref _tabCts);
    }

    private async void StartSearch(string query)
    {
        CancelAll();
        _artistsLoadedFor = null;
        _playlistsLoadedFor = null;
        _activeQuery = query;
        _cursor = null;
        OnPropertyChanged(nameof(CanLoadMore));
        Tracks = new();
        Artists = new();
        Playlists = new();
        TracksFailed = false;
        if (query.Length == 0)
        {
            TracksLoading = false;
            UpdateMessage();
            return;
        }
        TracksLoading = true;
        var (cts, token) = ReplaceCts(ref _searchCts);
        try
        {
            var bundle = await Main.Services.Music.SearchAllAsync(query, _sort, _performerOnly, token);
            if (token.IsCancellationRequested) return;
            Tracks = new ObservableCollection<TrackRow>(Main.Registry.CreateAll(bundle.Tracks.Tracks.DistinctBy(t => t.Id)));
            _cursor = bundle.Tracks.Next;
            OnPropertyChanged(nameof(CanLoadMore));
            TracksFailed = bundle.Tracks.Failed && Tracks.Count == 0;
            Artists = new ObservableCollection<ArtistRow>(bundle.Artists.Select(a => new ArtistRow(a)));
            Playlists = new ObservableCollection<PlaylistRow>(bundle.Playlists.Select(p => new PlaylistRow(p)));
            TracksLoading = false;
            EnsureTabLoaded();
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception e)
        {
            if (token.IsCancellationRequested) return;
            Main.LogWarn("search failed", e);
            TracksLoading = false;
            TracksFailed = true;
        }
        finally
        {
            if (_searchCts == cts)
            {
                _searchCts = null;
                if (TracksLoading) TracksLoading = false;
            }
            cts.Dispose();
            UpdateMessage();
        }
    }

    private async void ReloadTracks()
    {
        var q = _activeQuery;
        if (q.Length == 0) return;
        CancelAndDispose(ref _moreCts);
        Tracks = new();
        _cursor = null;
        OnPropertyChanged(nameof(CanLoadMore));
        TracksFailed = false;
        TracksLoading = true;
        var (cts, token) = ReplaceCts(ref _searchCts);
        try
        {
            var page = _sort == TrackSearchSort.Vk && !_performerOnly
                ? (await Main.Services.Music.SearchAllAsync(q, _sort, _performerOnly, token)).Tracks
                : await Main.Services.Music.SearchTracksMoreAsync(q, _sort, _performerOnly, new SearchCursor.Offset(0), token);
            if (token.IsCancellationRequested) return;
            Tracks = new ObservableCollection<TrackRow>(Main.Registry.CreateAll(page.Tracks.DistinctBy(t => t.Id)));
            _cursor = page.Next;
            OnPropertyChanged(nameof(CanLoadMore));
            TracksFailed = page.Failed && Tracks.Count == 0;
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception e)
        {
            if (token.IsCancellationRequested) return;
            Main.LogWarn("search reload failed", e);
            TracksFailed = true;
        }
        finally
        {
            if (_searchCts == cts)
            {
                _searchCts = null;
                TracksLoading = false;
            }
            cts.Dispose();
            UpdateMessage();
        }
    }

    /// <summary>
    /// Next page of tracks. Pages that only repeat what's shown (catalog order
    /// and audio.search overlap) are skipped transparently, up to a few in a
    /// row, so the list doesn't look finished while more exists.
    /// </summary>
    private async void LoadMoreTracks()
    {
        var cursor = _cursor;
        if (cursor == null || TracksLoading || TracksLoadingMore) return;
        var q = _activeQuery;
        TracksLoadingMore = true;
        TracksFailed = false;
        var (cts, token) = ReplaceCts(ref _moreCts);
        SearchCursor? next = cursor;
        var failed = false;
        var seen = _tracks.Select(r => r.Id).ToHashSet();
        var added = new List<Track>();
        try
        {
            var attempts = 0;
            while (next != null && added.Count == 0 && attempts < 4)
            {
                attempts++;
                var page = await Main.Services.Music.SearchTracksMoreAsync(q, _sort, _performerOnly, next, token);
                if (page.Failed)
                {
                    failed = true;
                    break;
                }
                added.AddRange(page.Tracks.Where(t => seen.Add(t.Id)));
                next = page.Next;
            }
        }
        catch (OperationCanceledException)
        {
            return;
        }
        catch (Exception e)
        {
            Main.LogWarn("search load-more failed", e);
            failed = true;
        }
        finally
        {
            if (_moreCts == cts)
            {
                _moreCts = null;
                TracksLoadingMore = false;
            }
            cts.Dispose();
        }
        if (token.IsCancellationRequested || q != _activeQuery) return;
        foreach (var t in added) _tracks.Add(Main.Registry.Create(t));
        // On failure keep the old cursor so a retry resumes at the page that broke.
        _cursor = failed ? cursor : next;
        OnPropertyChanged(nameof(CanLoadMore));
        TracksFailed = failed;
    }

    /// <summary>
    /// The catalog search surfaces only a handful of artists/playlists. The
    /// first time a tab is opened for a query, run the dedicated search and
    /// merge it in (catalog order first). Lazy: most searches never leave Tracks.
    /// </summary>
    private async void EnsureTabLoaded()
    {
        var q = _activeQuery;
        if (q.Length == 0) return;
        var tab = _tab;
        switch (tab)
        {
            case SearchTab.Tracks:
                return;
            case SearchTab.Artists when _artistsLoadedFor == q:
            case SearchTab.Playlists when _playlistsLoadedFor == q:
                return;
        }
        if (tab == SearchTab.Artists) _artistsLoadedFor = q;
        else _playlistsLoadedFor = q;
        var (cts, token) = ReplaceCts(ref _tabCts);
        try
        {
            if (tab == SearchTab.Artists)
            {
                ArtistsLoading = true;
                var found = await Main.Services.Music.SearchArtistsAsync(q, token);
                if (token.IsCancellationRequested || q != _activeQuery) return;
                var seen = _artists.Select(a => a.Artist.Id).ToHashSet();
                foreach (var a in found.Where(a => seen.Add(a.Id))) _artists.Add(new ArtistRow(a));
            }
            else
            {
                PlaylistsLoading = true;
                var found = await Main.Services.Music.SearchPlaylistsAsync(q, token);
                if (token.IsCancellationRequested || q != _activeQuery) return;
                var seen = _playlists.Select(p => p.Playlist.Key).ToHashSet();
                foreach (var p in found.Where(p => seen.Add(p.Key))) _playlists.Add(new PlaylistRow(p));
            }
        }
        catch (OperationCanceledException)
        {
            if (tab == SearchTab.Artists && _artistsLoadedFor == q) _artistsLoadedFor = null;
            if (tab == SearchTab.Playlists && _playlistsLoadedFor == q) _playlistsLoadedFor = null;
        }
        catch (Exception e)
        {
            Main.LogWarn($"search tab {tab} failed", e);
        }
        finally
        {
            if (_tabCts == cts)
            {
                _tabCts = null;
                ArtistsLoading = false;
                PlaylistsLoading = false;
            }
            cts.Dispose();
            UpdateMessage();
        }
    }

    public override void ResetLoaded()
    {
        base.ResetLoaded();
        CancelAndDispose(ref _debounceCts);
        _query = "";
        OnPropertyChanged(nameof(Query));
        // Empty query: cancels in-flight requests, clears all tabs and resets
        // the hint text synchronously.
        StartSearch("");
    }

    protected override Task LoadAsync(bool force)
    {
        UpdateMessage();
        return Task.CompletedTask;
    }
}
