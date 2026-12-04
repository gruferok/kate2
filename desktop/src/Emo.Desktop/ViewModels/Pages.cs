using System.Collections.ObjectModel;
using System.Windows.Input;
using Emo.Core.Models;
using Emo.Desktop.Behaviors;
using Emo.Desktop.Infrastructure;
using Emo.Desktop.Services;

namespace Emo.Desktop.ViewModels;

public enum NavSection { None, Library, Playlists, Liked, Recommendations, Search, Friends, Downloads }

public abstract class PageViewModel : ObservableObject
{
    private string? _subtitle;
    private bool _isBusy;
    private string? _message;
    private bool _loadedOnce;
    private AsyncCommand? _refresh;

    protected PageViewModel(MainViewModel main) => Main = main;

    public MainViewModel Main { get; }
    public abstract string Title { get; }
    public virtual NavSection Section => NavSection.None;
    public string? Subtitle { get => _subtitle; protected set => Set(ref _subtitle, value); }
    public bool IsBusy { get => _isBusy; set => Set(ref _isBusy, value); }

    /// <summary>Empty-state / error text shown in place of the list.</summary>
    public string? Message { get => _message; protected set => Set(ref _message, value); }

    public virtual bool CanRefresh => false;
    public ICommand RefreshCommand => _refresh ??= new AsyncCommand(() => LoadAsync(force: true));

    /// <summary>Called on every navigation to the page; the first call loads.</summary>
    public void OnNavigatedTo()
    {
        if (_loadedOnce) return;
        _loadedOnce = true;
        _ = RunLoadAsync(force: false);
    }

    /// <summary>
    /// Logout: drop what was shown and forget that it was loaded, so the next
    /// account's first visit fetches its own data instead of showing the
    /// previous account's. Overrides clear their own lists, then call base.
    /// </summary>
    public virtual void ResetLoaded()
    {
        _loadedOnce = false;
        IsBusy = false;
        Message = null;
    }

    private async Task RunLoadAsync(bool force)
    {
        try
        {
            await LoadAsync(force);
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception e)
        {
            Main.ReportError(e);
            IsBusy = false;
        }
    }

    protected virtual Task LoadAsync(bool force) => Task.CompletedTask;
}

/// <summary>
/// Any page that is a list of tracks. Keeps the full list and exposes a
/// filtered view; large replacements swap the whole collection instance so
/// the ListBox re-binds once instead of reacting to thousands of Add events.
/// </summary>
public class TrackListPage : PageViewModel, ITrackQueueSource
{
    private readonly string _title;
    private List<Track> _all = new();
    private ObservableCollection<TrackRow> _rows = new();
    private string _filterText = "";
    private CancellationTokenSource? _filterCts;
    private bool _canLoadMore;
    private bool _isLoadingMore;
    private bool _loadMoreFailed;
    private AsyncCommand? _loadMore;

    public TrackListPage(MainViewModel main, string title, string? subtitle = null) : base(main)
    {
        _title = title;
        Subtitle = subtitle;
        PlayAllCommand = new RelayCommand(() => Main.PlayList(Rows.Select(r => r.Track).ToList(), 0, shuffle: false));
        ShuffleAllCommand = new RelayCommand(() => Main.PlayList(Rows.Select(r => r.Track).ToList(), 0, shuffle: true));
    }

    public override string Title => _title;

    public ObservableCollection<TrackRow> Rows { get => _rows; private set => Set(ref _rows, value); }

    public IReadOnlyList<Track> AllTracks => _all;

    public IReadOnlyList<Track> QueueTracks => Rows.Select(r => r.Track).ToList();

    public ICommand PlayAllCommand { get; }
    public ICommand ShuffleAllCommand { get; }

    public virtual bool ShowFilter => true;
    public virtual string EmptyText => "Здесь пока пусто";

    /// <summary>Own playlist: rows offer "Удалить из плейлиста".</summary>
    public virtual Playlist? EditablePlaylist => null;

    public string FilterText
    {
        get => _filterText;
        set
        {
            if (Set(ref _filterText, value)) ScheduleFilter();
        }
    }

    public bool CanLoadMore { get => _canLoadMore; protected set => Set(ref _canLoadMore, value); }
    public bool IsLoadingMore { get => _isLoadingMore; protected set => Set(ref _isLoadingMore, value); }
    public bool LoadMoreFailed { get => _loadMoreFailed; protected set => Set(ref _loadMoreFailed, value); }

    public ICommand LoadMoreCommand => _loadMore ??= new AsyncCommand(async () =>
    {
        if (!CanLoadMore || IsLoadingMore) return;
        IsLoadingMore = true;
        LoadMoreFailed = false;
        try
        {
            await LoadMoreAsync();
        }
        finally
        {
            IsLoadingMore = false;
        }
    });

    protected virtual Task LoadMoreAsync() => Task.CompletedTask;

    public void SetTracks(IEnumerable<Track> tracks)
    {
        _all = tracks.ToList();
        ApplyFilter();
    }

    public override void ResetLoaded()
    {
        _filterCts?.Cancel();
        _filterText = "";
        OnPropertyChanged(nameof(FilterText));
        _all = new();
        Rows = new ObservableCollection<TrackRow>();
        CanLoadMore = false;
        LoadMoreFailed = false;
        base.ResetLoaded();
    }

    /// <summary>Appends a page, skipping ids already shown (catalog and audio.search pages overlap).</summary>
    public int AppendTracks(IEnumerable<Track> tracks)
    {
        var seen = _all.Select(t => t.Id).ToHashSet();
        var added = 0;
        foreach (var t in tracks)
        {
            if (!seen.Add(t.Id)) continue;
            _all.Add(t);
            if (Matches(t)) Rows.Add(Main.Registry.Create(t));
            added++;
        }
        UpdateCaption();
        return added;
    }

    public void RemoveTrack(string id)
    {
        _all.RemoveAll(t => t.Id == id);
        foreach (var r in Rows.Where(r => r.Id == id).ToList()) Rows.Remove(r);
        UpdateCaption();
    }

    public void InsertTop(Track t)
    {
        _all.RemoveAll(x => x.Id == t.Id);
        _all.Insert(0, t);
        foreach (var r in Rows.Where(r => r.Id == t.Id).ToList()) Rows.Remove(r);
        if (Matches(t)) Rows.Insert(0, Main.Registry.Create(t));
        UpdateCaption();
    }

    private async void ScheduleFilter()
    {
        var old = _filterCts;
        var cts = _filterCts = new CancellationTokenSource();
        var token = cts.Token;
        if (old != null)
        {
            try { old.Cancel(); } catch (ObjectDisposedException) { }
            old.Dispose();
        }
        try
        {
            await Task.Delay(200, token);
        }
        catch (OperationCanceledException)
        {
            return;
        }
        finally
        {
            if (_filterCts == cts) _filterCts = null;
            cts.Dispose();
        }
        if (!token.IsCancellationRequested) ApplyFilter();
    }

    private bool Matches(Track t)
    {
        var f = _filterText.Trim();
        return f.Length == 0 ||
               t.Title.Contains(f, StringComparison.CurrentCultureIgnoreCase) ||
               t.Artist.Contains(f, StringComparison.CurrentCultureIgnoreCase);
    }

    private void ApplyFilter()
    {
        Rows = new ObservableCollection<TrackRow>(Main.Registry.CreateAll(_all.Where(Matches)));
        UpdateCaption();
    }

    protected virtual void UpdateCaption()
    {
        if (!IsBusy) Message = _all.Count == 0 ? EmptyText : Rows.Count == 0 ? "Ничего не найдено" : null;
    }

    protected void ShowCount(string? prefix = null)
    {
        var count = PlaylistRow.TrackCountText(_all.Count);
        Subtitle = prefix == null ? count : $"{prefix} · {count}";
    }
}

public sealed class LibraryPage : TrackListPage
{
    public LibraryPage(MainViewModel main) : base(main, "Моя музыка") { }
    public override NavSection Section => NavSection.Library;
    public override bool CanRefresh => true;
    public override string EmptyText => IsBusy ? "" : "В «Моей музыке» пока пусто";
    protected override Task LoadAsync(bool force) => Main.RefreshLibraryAsync(force);
    protected override void UpdateCaption()
    {
        base.UpdateCaption();
        ShowCount();
    }
}

public sealed class LikedPage : TrackListPage
{
    public LikedPage(MainViewModel main) : base(main, "Понравившиеся") { }
    public override NavSection Section => NavSection.Liked;
    public override string EmptyText => "Отмечайте треки сердечком — они появятся здесь.\nСписок хранится только на этом компьютере.";
    protected override void UpdateCaption()
    {
        base.UpdateCaption();
        ShowCount();
    }
}

public sealed class RecommendationsPage : TrackListPage
{
    public RecommendationsPage(MainViewModel main) : base(main, "Рекомендации", "Подборка VK на основе ваших треков") { }
    public override NavSection Section => NavSection.Recommendations;
    public override bool CanRefresh => true;
    public override bool ShowFilter => false;
    public override string EmptyText => "VK не вернул рекомендаций";

    protected override async Task LoadAsync(bool force)
    {
        IsBusy = true;
        Message = null;
        try
        {
            var tracks = await Main.Services.Music.GetRecommendationsAsync(100);
            if (tracks == null)
            {
                Message = "Не удалось загрузить — проверьте сеть";
                return;
            }
            IsBusy = false;
            SetTracks(tracks);
        }
        finally
        {
            IsBusy = false;
        }
    }
}

public sealed class PlaylistTracksPage : TrackListPage
{
    private readonly bool _isOwn;

    public PlaylistTracksPage(MainViewModel main, Playlist playlist, bool isOwn)
        : base(main, playlist.Title, playlist.Subtitle)
    {
        Playlist = playlist;
        _isOwn = isOwn;
        SaveCommand = new AsyncCommand(() => Main.SavePlaylistAsync(Playlist, AllTracks));
    }

    public Playlist Playlist { get; }
    public bool IsOwn => _isOwn;
    public bool CanSave => !_isOwn;
    public ICommand SaveCommand { get; }
    public override bool CanRefresh => true;
    public override Playlist? EditablePlaylist => _isOwn ? Playlist : null;
    public override string EmptyText => "Плейлист пуст или недоступен";

    protected override async Task LoadAsync(bool force)
    {
        IsBusy = true;
        Message = null;
        try
        {
            // Off the UI thread: a big playlist's JSON takes a visible moment to parse.
            var cached = !force && AllTracks.Count == 0 ? await Task.Run(() => Main.Services.Store.LoadPlaylistTracks(Playlist)) : null;
            if (cached is { Count: > 0 }) SetTracks(cached);
            var fresh = await Main.Services.Music.GetPlaylistTracksAsync(Playlist);
            IsBusy = false;
            if (fresh == null)
            {
                if (AllTracks.Count == 0) Message = "Не удалось загрузить — проверьте сеть";
                else Main.Toast("Нет сети — показана сохранённая копия");
                return;
            }
            // An empty answer for a non-empty cached list is far more likely a
            // transient glitch than a wiped playlist; keep what we have.
            if (fresh.Items.Count == 0 && AllTracks.Count > 0) return;
            var tracks = fresh.Items;
            if (!fresh.Complete)
            {
                // Paging died partway (or hit the cap): merge so the unfetched
                // tail survives on screen and in the saved copy. With nothing on
                // screen (forced refresh of an empty page) the saved copy is
                // what would otherwise be overwritten by the truncated list.
                IEnumerable<Track> existing = AllTracks.Count > 0
                    ? AllTracks
                    : await Task.Run(() => Main.Services.Store.LoadPlaylistTracks(Playlist)) ?? new List<Track>();
                tracks = fresh.MergedWith(existing);
            }
            SetTracks(tracks);
            _ = Main.Services.Store.SavePlaylistTracksAsync(Playlist, tracks);
        }
        finally
        {
            IsBusy = false;
            UpdateCaption();
        }
    }

    protected override void UpdateCaption()
    {
        base.UpdateCaption();
        ShowCount(Playlist.Subtitle);
    }
}

public sealed class SimilarPage : TrackListPage
{
    private readonly Track _seed;

    public SimilarPage(MainViewModel main, Track seed) : base(main, "Похожие треки", $"{seed.Artist} — {seed.Title}") => _seed = seed;

    public override bool ShowFilter => false;
    public override bool CanRefresh => true;
    public override string EmptyText => "VK не нашёл похожих треков";

    protected override async Task LoadAsync(bool force)
    {
        IsBusy = true;
        Message = null;
        try
        {
            var tracks = await Main.Services.Music.GetSimilarTracksAsync(_seed);
            IsBusy = false;
            if (tracks == null)
            {
                Message = "Не удалось загрузить — проверьте сеть";
                return;
            }
            SetTracks(tracks);
        }
        finally
        {
            IsBusy = false;
        }
    }
}

/// <summary>"Все треки" of an artist — audio.getAudiosByArtist, offset-paged.</summary>
public sealed class ArtistTracksPage : TrackListPage
{
    private readonly string _artistId;
    private int? _nextOffset = 0;

    public ArtistTracksPage(MainViewModel main, string artistId, string artistName) : base(main, "Все треки", artistName) =>
        _artistId = artistId;

    public override bool ShowFilter => false;
    public override string EmptyText => "У исполнителя нет доступных треков";

    protected override async Task LoadAsync(bool force)
    {
        IsBusy = true;
        try
        {
            // A successful retry must drop the failed state left by the last attempt.
            LoadMoreFailed = false;
            _nextOffset = 0;
            SetTracks(Array.Empty<Track>());
            await LoadMoreAsync();
        }
        finally
        {
            IsBusy = false;
            UpdateCaption();
        }
    }

    protected override async Task LoadMoreAsync()
    {
        if (_nextOffset is not { } offset) return;
        var page = await Main.Services.Music.GetArtistTracksAsync(_artistId, offset);
        if (page.Failed)
        {
            LoadMoreFailed = true;
            if (AllTracks.Count == 0) Message = "Не удалось загрузить — проверьте сеть";
            CanLoadMore = true;
            return;
        }
        AppendTracks(page.Tracks);
        _nextOffset = (page.Next as SearchCursor.Offset)?.Value;
        CanLoadMore = _nextOffset != null;
    }
}

/// <summary>A catalog section behind "Показать все": tracks, albums or artists, start_from-paged.</summary>
public sealed class SectionPage : TrackListPage
{
    private readonly string _sectionId;
    private string? _nextFrom;
    private bool _started;

    public SectionPage(MainViewModel main, string sectionId, string title, string? subtitle) : base(main, title, subtitle) =>
        _sectionId = sectionId;

    public ObservableCollection<PlaylistRow> Playlists { get; } = new();
    public ObservableCollection<ArtistRow> Artists { get; } = new();
    public override bool ShowFilter => false;
    public override string EmptyText => Playlists.Count > 0 || Artists.Count > 0 ? "" : "Пусто";

    protected override async Task LoadAsync(bool force)
    {
        IsBusy = true;
        try
        {
            // A successful retry must drop the failed state left by the last attempt.
            LoadMoreFailed = false;
            _started = false;
            _nextFrom = null;
            await LoadMoreAsync();
        }
        finally
        {
            IsBusy = false;
            UpdateCaption();
        }
    }

    protected override async Task LoadMoreAsync()
    {
        if (_started && _nextFrom == null) return;
        var page = await Main.Services.Music.GetCatalogSectionAsync(_sectionId, _started ? _nextFrom : null);
        if (page == null)
        {
            // Keep the cursor so "Ещё" resumes where it broke.
            LoadMoreFailed = true;
            CanLoadMore = true;
            if (!_started) Message = "Не удалось загрузить — проверьте сеть";
            return;
        }
        _started = true;
        AppendTracks(page.Blocks.SelectMany(b => b.Tracks));
        var seenPl = Playlists.Select(p => p.Playlist.Key).ToHashSet();
        foreach (var p in page.Blocks.SelectMany(b => b.Playlists))
            if (seenPl.Add(p.Key)) Playlists.Add(new PlaylistRow(p));
        var seenAr = Artists.Select(a => a.Artist.Id).ToHashSet();
        foreach (var a in page.Blocks.SelectMany(b => b.Artists))
            if (seenAr.Add(a.Id)) Artists.Add(new ArtistRow(a));
        _nextFrom = page.NextFrom;
        CanLoadMore = _nextFrom != null;
    }
}

public sealed class PlaylistsPage : PageViewModel
{
    private ObservableCollection<PlaylistRow> _rows = new();

    public PlaylistsPage(MainViewModel main) : base(main)
    {
        CreateCommand = new AsyncCommand(() => Main.CreatePlaylistInteractiveAsync());
    }

    public override string Title => "Плейлисты";
    public override NavSection Section => NavSection.Playlists;
    public override bool CanRefresh => true;
    public ObservableCollection<PlaylistRow> Rows { get => _rows; private set => Set(ref _rows, value); }
    public ICommand CreateCommand { get; }
    public bool CanCreate => true;

    public void SetPlaylists(IEnumerable<Playlist> playlists)
    {
        Rows = new ObservableCollection<PlaylistRow>(playlists.Select(p => new PlaylistRow(p)));
        Subtitle = Rows.Count > 0 ? $"{Rows.Count}" : null;
        if (!IsBusy) Message = Rows.Count == 0 ? "У вас пока нет плейлистов" : null;
    }

    public override void ResetLoaded()
    {
        Rows = new ObservableCollection<PlaylistRow>();
        Subtitle = null;
        base.ResetLoaded();
    }

    protected override Task LoadAsync(bool force) => Main.RefreshPlaylistsAsync();
}

public sealed class FriendsPage : PageViewModel
{
    private ObservableCollection<FriendRow> _rows = new();
    private string _filterText = "";
    private List<Friend> _all = new();

    public FriendsPage(MainViewModel main) : base(main) { }

    public override string Title => "Друзья";
    public override NavSection Section => NavSection.Friends;
    public override bool CanRefresh => true;
    public ObservableCollection<FriendRow> Rows { get => _rows; private set => Set(ref _rows, value); }

    public string FilterText
    {
        get => _filterText;
        set
        {
            if (Set(ref _filterText, value)) Apply();
        }
    }

    private void Apply()
    {
        var f = _filterText.Trim();
        Rows = new ObservableCollection<FriendRow>(_all
            .Where(x => f.Length == 0 || x.FullName.Contains(f, StringComparison.CurrentCultureIgnoreCase))
            .Select(x => new FriendRow(x)));
    }

    public override void ResetLoaded()
    {
        _all = new();
        _filterText = "";
        OnPropertyChanged(nameof(FilterText));
        Rows = new ObservableCollection<FriendRow>();
        Subtitle = null;
        base.ResetLoaded();
    }

    protected override async Task LoadAsync(bool force)
    {
        IsBusy = true;
        Message = null;
        try
        {
            var friends = await Main.Services.Music.GetFriendsAsync();
            if (friends == null)
            {
                Message = "Не удалось загрузить — проверьте сеть";
                return;
            }
            _all = friends.ToList();
            Apply();
            Subtitle = _all.Count > 0 ? $"{_all.Count}" : null;
            if (_all.Count == 0) Message = "Список друзей пуст";
        }
        finally
        {
            IsBusy = false;
        }
    }
}

public sealed class FriendPlaylistsPage : PageViewModel
{
    private readonly Friend _friend;

    public FriendPlaylistsPage(MainViewModel main, Friend friend) : base(main)
    {
        _friend = friend;
        Subtitle = "Плейлисты";
    }

    public override string Title => _friend.FullName;
    public override bool CanRefresh => true;
    public ObservableCollection<PlaylistRow> Rows { get; } = new();

    protected override async Task LoadAsync(bool force)
    {
        IsBusy = true;
        Message = null;
        try
        {
            var r = await Main.Services.Music.GetFriendPlaylistsAsync(_friend.Id);
            Rows.Clear();
            switch (r.Status)
            {
                case FriendPlaylistsStatus.PrivacyDenied:
                    Message = "Пользователь скрыл свои аудиозаписи";
                    return;
                case FriendPlaylistsStatus.NetworkError:
                    Message = "Не удалось загрузить — проверьте сеть";
                    return;
            }
            foreach (var p in r.Playlists) Rows.Add(new PlaylistRow(p));
            if (Rows.Count == 0) Message = "Плейлистов нет";
        }
        finally
        {
            IsBusy = false;
        }
    }
}

public sealed class DownloadsPage : TrackListPage
{
    public DownloadsPage(MainViewModel main) : base(main, "Загрузки")
    {
        OpenFolderCommand = new RelayCommand(() => Main.OpenDownloadsFolder());
        ClearFinishedCommand = new RelayCommand(() => Main.Services.Downloads.ClearFinished());
    }

    public override NavSection Section => NavSection.Downloads;
    public ObservableCollection<DownloadItem> Active => Main.Services.Downloads.Items;
    public ICommand OpenFolderCommand { get; }
    public ICommand ClearFinishedCommand { get; }
    public string FolderPath => Main.Services.Downloads.MusicDir;
    public override string EmptyText => "Скачанных треков пока нет.\nВыберите «Скачать» в меню трека.";

    public void Reload() => SetTracks(Main.Services.Downloads.Records.Select(r => r.ToTrack()));

    protected override Task LoadAsync(bool force)
    {
        Reload();
        return Task.CompletedTask;
    }

    protected override void UpdateCaption()
    {
        base.UpdateCaption();
        ShowCount();
    }
}
