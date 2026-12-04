using System.Collections.ObjectModel;
using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Windows;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using Emo.Core.Hls;
using Emo.Core.Models;
using Emo.Core.Playback;
using Emo.Core.Storage;
using Emo.Core.Util;
using Emo.Core.Vk;
using Emo.Desktop.Infrastructure;
using Emo.Desktop.Services;

namespace Emo.Desktop.ViewModels;

/// <summary>
/// The one view model (the mobile app's one-VM decision carried over): session,
/// navigation, library state and the play queue all live here. The player only
/// ever holds ONE item; this class decides what plays next.
/// </summary>
public sealed class MainViewModel : ObservableObject
{
    private const string Tag = "Main";

    public static MainViewModel Instance { get; private set; } = null!;

    private readonly Dispatcher _ui;
    private readonly DispatcherTimer _positionTimer;
    private readonly DispatcherTimer _toastTimer;
    private readonly List<PageViewModel> _back = new();
    private readonly HashSet<string> _downloading = new();

    private List<Track> _library = new();
    private HashSet<string> _libraryIds = new();
    private readonly Dictionary<string, string> _copyIds = new();
    private List<Playlist> _playlists = new();
    private List<Track> _liked = new();
    private HashSet<string> _likedIds = new();
    private string? _currentId;

    private PageViewModel _currentPage;
    private NavSection _section = NavSection.Library;
    private bool _isLoggedIn;
    private string? _userName;
    private TrackRow? _nowPlaying;
    private bool _isPlaying, _isBuffering, _queueOpen, _resolvingArtist, _toastVisible, _canGoBack;
    private double _position, _duration, _volume;
    private bool _shuffle;
    private RepeatMode _repeat;
    private string? _toastText;
    private ObservableCollection<QueueRow> _queueRows = new();
    private Brush? _backdrop;

    private bool _windowVisible = true;
    private CancellationTokenSource? _playCts;
    private int _playSeq;
    private bool _restorePending;
    private TimeSpan _restorePosition;
    private int _autoFailures;
    private bool _lastPlayAuto, _fallbackTried;
    private Track? _playingTrack;
    private string? _currentUrl;
    private Task? _libraryTask;
    private bool _libraryLoadedFromDisk;
    // Bumped on logout so an in-flight library sweep can tell its result is stale.
    private int _sessionEpoch;
    // Coalesced saves: one play/pause/queue edit fires several state changes,
    // each of which used to start its own overlapping write of the same file.
    private DebouncedSave? _playbackSave, _settingsSave;
    private bool _shutDown;
    private static readonly TimeSpan SaveDelay = TimeSpan.FromMilliseconds(500);
    private static readonly TimeSpan FlushTimeout = TimeSpan.FromSeconds(2);

    public MainViewModel(AppServices services, Dispatcher ui)
    {
        Instance = this;
        Services = services;
        _ui = ui;
        Registry = new RowRegistry(
            id => id == _currentId,
            id => Services.Downloads.IsDownloaded(id),
            id => _likedIds.Contains(id),
            id => _libraryIds.Contains(id) || _copyIds.ContainsKey(id),
            id => _downloading.Contains(id));

        LibraryPage = new LibraryPage(this);
        PlaylistsPage = new PlaylistsPage(this);
        LikedPage = new LikedPage(this);
        RecommendationsPage = new RecommendationsPage(this);
        SearchPage = new SearchPage(this);
        FriendsPage = new FriendsPage(this);
        DownloadsPage = new DownloadsPage(this);
        Login = new LoginViewModel(this);
        _currentPage = LibraryPage;

        PlayPauseCommand = new RelayCommand(TogglePlay);
        NextCommand = new RelayCommand(() => Advance(manual: true));
        PreviousCommand = new RelayCommand(Previous);
        ToggleShuffleCommand = new RelayCommand(() => Shuffle = !Shuffle);
        CycleRepeatCommand = new RelayCommand(() => Repeat = QueueLogic.Cycle(Repeat));
        ToggleQueueCommand = new RelayCommand(() => QueueOpen = !QueueOpen);
        ClearQueueCommand = new RelayCommand(ClearQueue);
        GoBackCommand = new RelayCommand(GoBack);
        LogoutCommand = new RelayCommand(Logout);
        LikeCurrentCommand = new RelayCommand(() => { if (_playingTrack != null) ToggleLike(_playingTrack); });
        DownloadCurrentCommand = new RelayCommand(() => { if (_playingTrack != null) Download(_playingTrack); });
        ArtistOfCurrentCommand = new RelayCommand(() => { if (_playingTrack != null) _ = GoToArtistAsync(_playingTrack); });
        // Devices (LAN sync) is owned by another area and resolved by name so
        // the shell builds with or without it.
        OpenDevicesCommand = new RelayCommand(() => NavigateByTypeName("Emo.Desktop.ViewModels.DevicesViewModel", "Синхронизация с телефоном пока недоступна"));
        // Same toggle as the mini-player cover: open the player, or close it when shown.
        OpenNowPlayingCommand = NowPlayingPage.ToggleCommand;
        NavigateCommand = new RelayCommand(p => { if (p is NavSection s) NavigateRoot(s); else if (p is string str && Enum.TryParse<NavSection>(str, out var ns)) NavigateRoot(ns); });

        _positionTimer = new DispatcherTimer(DispatcherPriority.Background, ui) { Interval = TimeSpan.FromMilliseconds(250) };
        _positionTimer.Tick += (_, _) => UpdatePosition();
        _toastTimer = new DispatcherTimer(DispatcherPriority.Background, ui) { Interval = TimeSpan.FromSeconds(3) };
        _toastTimer.Tick += (_, _) => { _toastTimer.Stop(); ToastVisible = false; };

        var player = Services.Player;
        player.MediaEnded += () => Advance(manual: false);
        player.MediaFailed += OnMediaFailed;
        player.StateChanged += OnPlayerStateChanged;
        player.Opened += () => { if (player.Duration > TimeSpan.Zero) Duration = player.Duration.TotalSeconds; UpdatePosition(); };
        player.TransportPressed += b =>
        {
            switch (b)
            {
                case TransportButton.Play: if (!player.HasSource || _restorePending) TogglePlay(); else player.Play(); break;
                case TransportButton.Pause: player.Pause(); break;
                case TransportButton.Next: Advance(manual: true); break;
                case TransportButton.Previous: Previous(); break;
            }
        };
        Queue.Changed += RebuildQueueRows;
        Services.Downloads.DownloadedChanged += (id, done) =>
        {
            _downloading.Remove(id);
            Registry.Update(id, r => { r.IsDownloaded = done; r.IsDownloading = false; });
            // Incremental: a full Reload() swaps the Rows instance and jumps the
            // Downloads list back to the top on every finished track.
            if (!done) DownloadsPage.RemoveTrack(id);
            else if (Services.Downloads.Items.FirstOrDefault(i => i.Track.Id == id) is { } it) DownloadsPage.InsertTop(it.Track);
            else DownloadsPage.Reload();
        };
        Services.Downloads.Notice += Toast;
        Services.Api.AuthRequired += () => _ui.InvokeAsync(OnSessionExpired);
        // One modal at a time; the API call awaits the user's answer.
        Services.Api.CaptchaSolver = (img, ct) => _ui.InvokeAsync(() => Dialogs.Captcha(img, Services)).Task.Unwrap();
        Services.Api.WebCaptchaSolver = (url, ct) => _ui.InvokeAsync(() => Dialogs.WebCaptchaAsync(url, Services)).Task.Unwrap();
        AsyncCommand.ErrorHandler = ReportError;
    }

    // ── Exposed state ───────────────────────────────────────────────────────

    public AppServices Services { get; }
    public RowRegistry Registry { get; }
    public PlayQueue Queue { get; } = new();
    public LoginViewModel Login { get; }

    public LibraryPage LibraryPage { get; }
    public PlaylistsPage PlaylistsPage { get; }
    public LikedPage LikedPage { get; }
    public RecommendationsPage RecommendationsPage { get; }
    public SearchPage SearchPage { get; }
    public FriendsPage FriendsPage { get; }
    public DownloadsPage DownloadsPage { get; }

    public ICommand PlayPauseCommand { get; }
    public ICommand NextCommand { get; }
    public ICommand PreviousCommand { get; }
    public ICommand ToggleShuffleCommand { get; }
    public ICommand CycleRepeatCommand { get; }
    public ICommand ToggleQueueCommand { get; }
    public ICommand ClearQueueCommand { get; }
    public ICommand GoBackCommand { get; }
    public ICommand LogoutCommand { get; }
    public ICommand LikeCurrentCommand { get; }
    public ICommand DownloadCurrentCommand { get; }
    public ICommand ArtistOfCurrentCommand { get; }
    public ICommand NavigateCommand { get; }
    public ICommand OpenDevicesCommand { get; }
    public ICommand OpenNowPlayingCommand { get; }

    private void NavigateByTypeName(string typeName, string? missingMessage)
    {
        var type = typeof(MainViewModel).Assembly.GetType(typeName);
        if (type == null || !typeof(PageViewModel).IsAssignableFrom(type))
        {
            if (missingMessage != null) Toast(missingMessage);
            else QueueOpen = !QueueOpen;
            return;
        }
        if (CurrentPage.GetType() == type) return;
        if (Activator.CreateInstance(type, this) is PageViewModel page) Navigate(page);
    }

    public PageViewModel CurrentPage { get => _currentPage; private set => Set(ref _currentPage, value); }
    public bool CanGoBack { get => _canGoBack; private set => Set(ref _canGoBack, value); }

    public NavSection Section
    {
        get => _section;
        set
        {
            if (value != NavSection.None && (value != _section || CurrentPage.Section != value)) NavigateRoot(value);
        }
    }

    public bool IsLoggedIn { get => _isLoggedIn; private set => Set(ref _isLoggedIn, value); }
    public string? UserName { get => _userName; private set => Set(ref _userName, value); }

    public TrackRow? NowPlaying { get => _nowPlaying; private set { if (Set(ref _nowPlaying, value)) OnPropertyChanged(nameof(HasTrack)); } }
    public bool HasTrack => _nowPlaying != null;
    public bool IsPlaying { get => _isPlaying; private set { if (Set(ref _isPlaying, value)) OnPropertyChanged(nameof(PlayGlyph)); } }
    public string PlayGlyph => _isPlaying ? "" : "";
    public bool IsBuffering { get => _isBuffering; private set => Set(ref _isBuffering, value); }
    public bool ResolvingArtist { get => _resolvingArtist; private set => Set(ref _resolvingArtist, value); }

    public double Position
    {
        get => _position;
        set { if (Set(ref _position, value)) OnPropertyChanged(nameof(PositionText)); }
    }

    public double Duration
    {
        get => _duration;
        private set { if (Set(ref _duration, Math.Max(1, value))) OnPropertyChanged(nameof(DurationText)); }
    }

    public string PositionText => Fmt(_position);
    public string DurationText => _nowPlaying == null ? "0:00" : Fmt(_duration);

    /// <summary>Set while the user drags the seek bar so the timer doesn't fight the thumb.</summary>
    public bool UserSeeking { get; set; }

    public double Volume
    {
        get => _volume;
        set
        {
            if (!Set(ref _volume, Math.Clamp(value, 0, 100))) return;
            Services.Player.Volume = _volume / 100;
            Services.Settings.Volume = _volume / 100;
            SaveSettingsSoon();
            OnPropertyChanged(nameof(VolumeGlyph));
        }
    }

    public string VolumeGlyph => _volume <= 0 ? "" : _volume < 34 ? "" : _volume < 67 ? "" : "";

    public bool Shuffle
    {
        get => _shuffle;
        set
        {
            if (!Set(ref _shuffle, value)) return;
            Services.Settings.Shuffle = value;
            SaveSettingsSoon();
        }
    }

    public RepeatMode Repeat
    {
        get => _repeat;
        set
        {
            if (!Set(ref _repeat, value)) return;
            Services.Settings.Repeat = value;
            SaveSettingsSoon();
            OnPropertyChanged(nameof(RepeatOn));
            OnPropertyChanged(nameof(RepeatGlyph));
            OnPropertyChanged(nameof(RepeatTip));
        }
    }

    public bool RepeatOn => _repeat != RepeatMode.Off;
    public string RepeatGlyph => _repeat == RepeatMode.One ? "" : "";
    public string RepeatTip => _repeat switch { RepeatMode.All => "Повтор очереди", RepeatMode.One => "Повтор трека", _ => "Повтор выключен" };

    public bool QueueOpen
    {
        get => _queueOpen;
        set
        {
            if (!Set(ref _queueOpen, value)) return;
            Services.Settings.QueuePanelOpen = value;
            SaveSettingsSoon();
        }
    }

    public ObservableCollection<QueueRow> QueueRows { get => _queueRows; private set => Set(ref _queueRows, value); }
    public string QueueCountText => Queue.Count == 0 ? "" : PlaylistRow.TrackCountText(Queue.Count);

    /// <summary>DynamicBackground: gradient from the current cover's colours.</summary>
    public Brush? Backdrop { get => _backdrop; private set => Set(ref _backdrop, value); }

    public string? ToastText { get => _toastText; private set => Set(ref _toastText, value); }
    public bool ToastVisible { get => _toastVisible; private set => Set(ref _toastVisible, value); }

    private static string Fmt(double seconds)
    {
        var s = (int)Math.Max(0, seconds);
        return s >= 3600 ? $"{s / 3600}:{s % 3600 / 60:00}:{s % 60:00}" : $"{s / 60}:{s % 60:00}";
    }

    // ── Startup / session ───────────────────────────────────────────────────

    public void Initialize()
    {
        var st = Services.Settings;
        _volume = Math.Clamp(st.Volume * 100, 0, 100);
        Services.Player.Volume = st.Volume;
        OnPropertyChanged(nameof(Volume));
        _shuffle = st.Shuffle;
        _repeat = st.Repeat;
        _queueOpen = st.QueuePanelOpen;
        _liked = Services.Store.LoadLiked();
        _likedIds = _liked.Select(t => t.Id).ToHashSet();
        LikedPage.SetTracks(_liked);
        Services.Images.TrimDiskInBackground();
        Services.Downloads.ValidateInBackground();
        Services.StreamCache.CleanPartials();
        RestorePlayback();

        IsLoggedIn = Services.Session.Current.HasToken;
        if (IsLoggedIn) _ = StartSessionAsync();
        NavigateRoot(NavSection.Library);
    }

    private void RestorePlayback()
    {
        var snap = Services.Store.LoadPlayback();
        if (snap == null || snap.Queue.Count == 0 || snap.Index < 0 || snap.Index >= snap.Queue.Count) return;
        Queue.Set(snap.Queue, snap.Index);
        var track = snap.Queue[snap.Index];
        _restorePending = true;
        _restorePosition = TimeSpan.FromMilliseconds(snap.PositionMs);
        SetNowPlaying(track);
        Position = _restorePosition.TotalSeconds;
    }

    private async Task StartSessionAsync()
    {
        UserName = Services.Session.Current.UserName;
        _ = RefreshLibraryAsync(force: true);
        var cachedPlaylists = await Task.Run(() => Services.Store.LoadPlaylists());
        if (_playlists.Count == 0 && cachedPlaylists.Count > 0)
        {
            _playlists = cachedPlaylists;
            PlaylistsPage.SetPlaylists(_playlists);
        }
        var epoch = _sessionEpoch;
        var name = await Services.Music.GetUserNameAsync();
        if (name != null && epoch == _sessionEpoch)
        {
            // DPAPI encrypt + file write: keep it off the UI thread.
            await Task.Run(() => Services.Session.Update(s => s.UserName = name));
            if (epoch == _sessionEpoch) UserName = name;
        }
    }

    public void OnLoggedIn()
    {
        Services.Api.ResetAuthState();
        if (Services.Settings.ExplicitLogout)
        {
            _settingsSave?.CancelPending();
            Services.Settings.ExplicitLogout = false;
            Services.Store.SaveSettings(Services.Settings);
        }
        IsLoggedIn = true;
        _ = StartSessionAsync();
        NavigateRoot(NavSection.Library);
    }

    private void OnSessionExpired()
    {
        if (!IsLoggedIn) return;
        IsLoggedIn = false;
        Login.Reset("Сессия VK истекла — войдите снова");
    }

    private void Logout()
    {
        if (!Dialogs.Confirm("Выйти из аккаунта?", "Скачанные треки и понравившиеся останутся на этом компьютере.", "Выйти")) return;
        // A track still resolving its URL must not start playing after logout.
        CancelAndDisposePlayCts();
        _playbackSave?.CancelPending();
        Services.Player.Stop();
        IsPlaying = false;
        Queue.Clear();
        NowPlaying = null;
        _currentId = null;
        _sessionEpoch++;
        _settingsSave?.CancelPending();
        Services.Settings.ExplicitLogout = true;
        Services.Store.SaveSettings(Services.Settings);
        Services.Api.ResetAuthState();
        Services.Session.Clear();
        Services.Store.ClearAccountCaches();
        _library = new();
        _libraryIds = new();
        _copyIds.Clear();
        _playlists = new();
        _libraryLoadedFromDisk = false;
        LibraryPage.SetTracks(_library);
        PlaylistsPage.SetPlaylists(_playlists);
        // Account-bound pages reload on the next visit instead of showing the
        // previous account's data. Liked and Downloads are local and stay
        // (as the confirm text promises); Liked has no loader to refill it.
        foreach (var page in new PageViewModel[] { LibraryPage, PlaylistsPage, RecommendationsPage, SearchPage, FriendsPage })
            page.ResetLoaded();
        UserName = null;
        IsLoggedIn = false;
        Login.Reset(null);
    }

    public Task RefreshLibraryAsync(bool force)
    {
        if (_libraryTask is { IsCompleted: false }) return _libraryTask;
        return _libraryTask = RefreshLibraryCoreAsync(force);
    }

    private async Task RefreshLibraryCoreAsync(bool force)
    {
        if (!_libraryLoadedFromDisk)
        {
            _libraryLoadedFromDisk = true;
            var cached = await Task.Run(() => Services.Store.LoadLibrary());
            if (_library.Count == 0 && cached.Count > 0) SetLibrary(cached);
        }
        if (!IsLoggedIn) return;
        LibraryPage.IsBusy = _library.Count == 0;
        try
        {
            var epoch = _sessionEpoch;
            var fresh = await Services.Music.GetLibraryAsync();
            // Logged out (maybe back in as someone else) while the sweep ran:
            // its result belongs to the old account and must not be shown or
            // re-saved over the caches Logout just wiped.
            if (epoch != _sessionEpoch) return;
            if (fresh == null)
            {
                if (_library.Count > 0 && force) Toast("Нет связи с VK — показана сохранённая «Моя музыка»");
                return;
            }
            // Don't blow away the cached library on a transient empty answer.
            if (fresh.Items.Count == 0 && _library.Count > 0) return;
            // A sweep that died midway (or hit the cap) is merged, never used as
            // the whole library — otherwise the unfetched tail vanishes and is saved that way.
            var tracks = fresh.MergedWith(_library);
            SetLibrary(tracks);
            // Snapshot: the live list becomes _library, which the UI mutates
            // while the save serializes off-thread.
            _ = Services.Store.SaveLibraryAsync(tracks.ToList());
        }
        finally
        {
            LibraryPage.IsBusy = false;
            LibraryPage.SetTracks(_library);
        }
    }

    private void SetLibrary(List<Track> tracks)
    {
        var old = _libraryIds;
        _library = tracks;
        _libraryIds = tracks.Select(t => t.Id).ToHashSet();
        foreach (var id in old.Except(_libraryIds)) Registry.Update(id, r => r.InLibrary = _copyIds.ContainsKey(id));
        foreach (var id in _libraryIds.Except(old)) Registry.Update(id, r => r.InLibrary = true);
        LibraryPage.SetTracks(tracks);
    }

    public async Task RefreshPlaylistsAsync()
    {
        if (!IsLoggedIn) return;
        PlaylistsPage.IsBusy = _playlists.Count == 0;
        try
        {
            if (_playlists.Count == 0)
            {
                _playlists = await Task.Run(() => Services.Store.LoadPlaylists());
                PlaylistsPage.SetPlaylists(_playlists);
            }
            var fetch = await Services.Music.GetPlaylistsAsync();
            if (fetch == null) return;
            var items = fetch.Items.ToList();
            if (!fetch.Complete)
            {
                // Paging died partway: merge so nothing past that point disappears.
                var have = items.Select(p => p.Key).ToHashSet();
                items.AddRange(_playlists.Where(p => have.Add(p.Key)));
            }
            _playlists = items;
            _ = Services.Store.SavePlaylistsAsync(items);
        }
        finally
        {
            PlaylistsPage.IsBusy = false;
            PlaylistsPage.SetPlaylists(_playlists);
        }
    }

    // ── Navigation ──────────────────────────────────────────────────────────

    private PageViewModel RootPage(NavSection s) => s switch
    {
        NavSection.Playlists => PlaylistsPage,
        NavSection.Liked => LikedPage,
        NavSection.Recommendations => RecommendationsPage,
        NavSection.Search => SearchPage,
        NavSection.Friends => FriendsPage,
        NavSection.Downloads => DownloadsPage,
        _ => LibraryPage
    };

    public void NavigateRoot(NavSection s)
    {
        _back.Clear();
        _section = s;
        SetPage(RootPage(s));
        OnPropertyChanged(nameof(Section));
    }

    public void Navigate(PageViewModel page)
    {
        _back.Add(CurrentPage);
        if (_back.Count > 25) _back.RemoveAt(0);
        SetPage(page);
    }

    private void GoBack()
    {
        if (_back.Count == 0) return;
        var p = _back[^1];
        _back.RemoveAt(_back.Count - 1);
        SetPage(p);
    }

    private void SetPage(PageViewModel page)
    {
        CurrentPage = page;
        CanGoBack = _back.Count > 0;
        page.OnNavigatedTo();
    }

    public void OpenPlaylist(Playlist p) =>
        Navigate(new PlaylistTracksPage(this, p, isOwn: p.OwnerId == Services.Session.Current.UserId));

    public void OpenArtist(VkArtist a) => Navigate(new ArtistPageViewModel(this, a.Id, a.Name));
    public void OpenSection(string sectionId, string title, string? subtitle) => Navigate(new SectionPage(this, sectionId, title, subtitle));
    public void OpenArtistTracks(string artistId, string name) => Navigate(new ArtistTracksPage(this, artistId, name));
    public void OpenFriend(Friend f) => Navigate(new FriendPlaylistsPage(this, f));
    public void ShowSimilar(Track t) => Navigate(new SimilarPage(this, t));

    public void SearchByArtistName(string name)
    {
        NavigateRoot(NavSection.Search);
        SearchPage.SearchByArtistName(name);
    }

    // ── Playback ────────────────────────────────────────────────────────────

    public void PlayList(IReadOnlyList<Track> list, int index, bool shuffle)
    {
        if (list.Count == 0) return;
        if (shuffle)
        {
            Shuffle = true;
            index = Random.Shared.Next(list.Count);
        }
        _ = PlayTrackAsync(list[index], list, index, auto: false);
    }

    public void PlayFromList(IReadOnlyList<Track> list, TrackRow row)
    {
        if (row.IsUnavailable)
        {
            Toast("Трек недоступен в вашем регионе");
            return;
        }
        var idx = -1;
        for (var i = 0; i < list.Count; i++)
            if (ReferenceEquals(list[i], row.Track)) { idx = i; break; }
        if (idx < 0) idx = list.ToList().FindIndex(t => t.Id == row.Id);
        if (idx < 0) _ = PlayTrackAsync(row.Track, new[] { row.Track }, 0, auto: false);
        else _ = PlayTrackAsync(list[idx], list, idx, auto: false);
    }

    public void PlayFromQueue(int index)
    {
        if (index < 0 || index >= Queue.Count) return;
        _ = PlayTrackAsync(Queue.Tracks[index], null, index, auto: false);
    }

    /// <summary>
    /// Port of MusicViewModel.playTrack: the latest request wins, a downloaded
    /// file beats the network, and a non-downloaded track ALWAYS gets a fresh
    /// URL (VK signs HLS URLs with ~30 min expiry).
    /// </summary>
    private async Task PlayTrackAsync(Track track, IReadOnlyList<Track>? queue, int? targetIndex, bool auto, TimeSpan startAt = default)
    {
        if (queue != null)
        {
            var idx = targetIndex is { } ti && ti >= 0 && ti < queue.Count ? ti : Math.Max(0, queue.ToList().FindIndex(t => t.Id == track.Id));
            Queue.Set(queue, idx);
        }
        else if (targetIndex is { } t2 && t2 >= 0 && t2 < Queue.Count)
        {
            Queue.Index = t2;
        }
        else if (Queue.Count == 0)
        {
            Queue.Set(new[] { track }, 0);
        }
        else
        {
            var idx = Queue.Tracks.ToList().FindIndex(t => t.Id == track.Id);
            if (idx >= 0) Queue.Index = idx;
        }
        UpdateQueueCurrent();

        var (cts, token) = ReplacePlayCts();
        var seq = ++_playSeq;
        _restorePending = false;
        _lastPlayAuto = auto;
        _fallbackTried = false;
        IsBuffering = true;
        try
        {
            var player = Services.Player;
            var file = Services.Downloads.GetPlayablePath(track.Id) ?? Services.StreamCache.GetUsable(track.Id);
            if (file != null)
            {
                _currentUrl = null;
                await player.OpenAsync(file, SourceKind.File, startAt, autoplay: true);
            }
            else
            {
                if (!track.IsVkTrack) throw new InvalidOperationException("Трек недоступен");
                string url;
                try
                {
                    url = await Services.Music.GetStreamUrlAsync(track, token);
                }
                catch (Exception e) when (e is not OperationCanceledException && e is not VkAuthRequiredException && !string.IsNullOrEmpty(track.StreamUrl))
                {
                    Services.Log.W(Tag, $"getStreamUrl failed, using stored URL: {e.GetType().Name}");
                    url = track.StreamUrl!;
                }
                if (seq != _playSeq) return;
                _currentUrl = url;
                if (HlsDownloader.IsHls(url))
                {
                    try
                    {
                        await player.OpenAsync(url, SourceKind.Hls, startAt, autoplay: true);
                    }
                    catch (HlsUnsupportedException e)
                    {
                        Services.Log.W(Tag, $"AMS refused stream ({e.Message}); using demux fallback");
                        _fallbackTried = true;
                        await PlayViaFallbackAsync(track, url, token, startAt);
                    }
                }
                else
                {
                    await player.OpenAsync(url, SourceKind.Progressive, startAt, autoplay: true);
                }
            }
            if (seq != _playSeq) return;
            SetNowPlaying(track);
            PersistPlayback();
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested)
        {
        }
        catch (Exception e)
        {
            if (seq != _playSeq) return;
            Services.Player.Stop();
            IsPlaying = false;
            Toast("Ошибка воспроизведения: " + Friendly(e));
            Services.Log.W(Tag, $"play failed {track.Id}: {e.GetType().Name} {Redactor.Scrub(e.Message)}");
            if (auto) SkipAfterFailure();
        }
        finally
        {
            if (seq == _playSeq) IsBuffering = false;
        }
    }

    /// <summary>Own downloader (decrypt + demux) into the stream cache, then play the file.</summary>
    private async Task PlayViaFallbackAsync(Track track, string url, CancellationToken ct, TimeSpan startAt)
    {
        string path;
        try
        {
            path = await Services.StreamCache.FetchAsync(track, url, ct);
        }
        catch (UrlExpiredException)
        {
            url = await Services.Music.GetStreamUrlAsync(track, ct);
            path = await Services.StreamCache.FetchAsync(track, url, ct);
        }
        ct.ThrowIfCancellationRequested();
        await Services.Player.OpenAsync(path, SourceKind.File, startAt, autoplay: true);
    }

    private async void OnMediaFailed(string message)
    {
        // A newer track is loading (queue, _playCts, _currentUrl and
        // _fallbackTried already belong to it, the player still holds the old
        // item): this failure is the outgoing track's. Acting on it would run
        // the old track's fallback under the new token and replace the new one.
        if (IsBuffering) return;
        var track = _playingTrack;
        if (Services.Player.CurrentKind == SourceKind.Hls && !_fallbackTried && track != null && _currentUrl != null)
        {
            // Media Foundation opened the playlist but can't decode it: fall
            // back to our own decrypt+demux path once for this track.
            _fallbackTried = true;
            var seq = _playSeq;
            var token = _playCts != null ? _playCts.Token : ReplacePlayCts().Token;
            // Resume where it broke instead of restarting the song. The VM's
            // Position goes stale while the window is hidden (no timer ticks)
            // and the player's may already be reset by the failure: take the later.
            var resumeAt = TimeSpan.FromSeconds(Math.Max(Position, Services.Player.Position.TotalSeconds));
            IsBuffering = true;
            try
            {
                await PlayViaFallbackAsync(track, _currentUrl, token, resumeAt);
                return;
            }
            catch (OperationCanceledException)
            {
                return;
            }
            catch (Exception e)
            {
                if (seq != _playSeq) return;
                Toast("Не удалось воспроизвести: " + Friendly(e));
            }
            finally
            {
                if (seq == _playSeq) IsBuffering = false;
            }
        }
        else
        {
            Toast("Не удалось воспроизвести трек");
        }
        IsPlaying = false;
        if (_lastPlayAuto) SkipAfterFailure();
    }

    private void SkipAfterFailure()
    {
        // Bounded: a queue of region-blocked tracks must not spin forever.
        if (++_autoFailures > 5)
        {
            _autoFailures = 0;
            return;
        }
        if (Queue.Count == 0 || Queue.Index < 0) return;
        var next = QueueLogic.NextIndex(Queue.Count, Queue.Index, Repeat, Shuffle, manual: true);
        if (next >= 0 && next != Queue.Index) _ = PlayTrackAsync(Queue.Tracks[next], null, next, auto: true);
    }

    /// <summary>Port of advanceQueue: the queue, not the player, decides repeat/shuffle.</summary>
    private void Advance(bool manual)
    {
        // End-of-track while the next track is still loading: the queue already
        // points at the new track, so advancing now would skip it (play B+1).
        // The loading track replaces the finished one anyway.
        if (!manual && IsBuffering) return;
        if (Queue.Count == 0 || Queue.Index < 0) return;
        var next = QueueLogic.NextIndex(Queue.Count, Queue.Index, Repeat, Shuffle, manual);
        if (next < 0)
        {
            if (!manual)
            {
                // Park at the start so play restarts the track and the overlay
                // doesn't show "playing" over a frozen end.
                Services.Player.Pause();
                Services.Player.Seek(TimeSpan.Zero);
                Position = 0;
            }
            else
            {
                Toast("Конец очереди");
            }
            return;
        }
        if (next == Queue.Index && Services.Player.HasSource && !_restorePending)
        {
            // Repeat-one: the item is already loaded; rewinding beats a fresh
            // audio.getById round-trip.
            Services.Player.Seek(TimeSpan.Zero);
            Services.Player.Play();
            return;
        }
        _ = PlayTrackAsync(Queue.Tracks[next], null, next, auto: !manual);
    }

    private void Previous()
    {
        if (Services.Player.HasSource && Services.Player.Position > QueueLogic.RestartThreshold)
        {
            Services.Player.Seek(TimeSpan.Zero);
            UpdatePosition();
            return;
        }
        var idx = QueueLogic.PreviousIndex(Queue.Count, Queue.Index, Repeat);
        if (idx < 0)
        {
            Services.Player.Seek(TimeSpan.Zero);
            UpdatePosition();
            return;
        }
        _ = PlayTrackAsync(Queue.Tracks[idx], null, idx, auto: false);
    }

    private void TogglePlay()
    {
        var player = Services.Player;
        if (_restorePending || !player.HasSource)
        {
            if (Queue.Current is { } cur) _ = PlayTrackAsync(cur, null, Queue.Index, auto: false, _restorePending ? _restorePosition : default);
            return;
        }
        if (player.IsPlaying) player.Pause();
        else player.Play();
    }

    public void SeekTo(double seconds)
    {
        if (_restorePending)
        {
            _restorePosition = TimeSpan.FromSeconds(seconds);
            Position = seconds;
            return;
        }
        Services.Player.Seek(TimeSpan.FromSeconds(seconds));
        Position = seconds;
    }

    private void OnPlayerStateChanged()
    {
        var p = Services.Player;
        IsPlaying = p.IsPlaying;
        if (p.IsPlaying) _autoFailures = 0;
        UpdateTimerState();
        UpdatePosition();
        if (!p.IsPlaying) PersistPlayback();
    }

    /// <summary>Called by the window: no position ticks while minimized or hidden.</summary>
    public void SetWindowVisible(bool visible)
    {
        _windowVisible = visible;
        UpdateTimerState();
        if (visible) UpdatePosition();
    }

    private void UpdateTimerState()
    {
        var run = _isPlaying && _windowVisible;
        if (run && !_positionTimer.IsEnabled) _positionTimer.Start();
        else if (!run && _positionTimer.IsEnabled) _positionTimer.Stop();
    }

    private void UpdatePosition()
    {
        if (UserSeeking || _restorePending) return;
        var p = Services.Player;
        if (!p.HasSource) return;
        var d = p.Duration.TotalSeconds;
        if (d > 0) Duration = d;
        Position = Math.Min(p.Position.TotalSeconds, _duration);
    }

    private void SetNowPlaying(Track track)
    {
        _playingTrack = track;
        var old = _currentId;
        _currentId = track.Id;
        if (old != null && old != track.Id) Registry.Update(old, r => r.IsCurrent = false);
        Registry.Update(track.Id, r => r.IsCurrent = true);
        NowPlaying = Registry.Create(track);
        Duration = track.DurationSec;
        Position = 0;
        OnPropertyChanged(nameof(DurationText));
        _ = UpdateMediaMetadataAsync(track);
    }

    private async Task UpdateMediaMetadataAsync(Track track)
    {
        try
        {
            var key = "vkart:" + track.Id;
            var file = await Services.Images.EnsureFileAsync(track.CoverUrl, key);
            // A slow cover download must not let a skipped track's title/cover
            // land on the Win10 overlay after the current one's (SMTC is shared).
            if (_playingTrack?.Id != track.Id) return;
            await Services.Player.SetMetadataAsync(track.Title, track.Artist, file, track.CoverUrl,
                stillCurrent: () => _playingTrack?.Id == track.Id);
            var bmp = await Services.Images.GetAsync(track.CoverUrl, key, 64);
            if (_playingTrack?.Id != track.Id) return;
            if (bmp == null)
            {
                Backdrop = null;
                return;
            }
            var (dominant, dark) = await Task.Run(() => CoverPalette.Extract(bmp));
            if (_playingTrack?.Id == track.Id) Backdrop = CoverPalette.Backdrop(dominant, dark);
        }
        catch (Exception e)
        {
            Services.Log.D(Tag, $"metadata update failed: {e.GetType().Name}");
        }
    }

    private DebouncedSave PlaybackSave => _playbackSave ??= new DebouncedSave(SaveDelay, CapturePlayback);

    private DebouncedSave SettingsSave => _settingsSave ??= new DebouncedSave(SaveDelay, CaptureSettings);

    /// <summary>
    /// Debounced: a single play/pause/skip fires several state changes; they
    /// collapse into one write of the state as it is once things settle.
    /// </summary>
    private void PersistPlayback()
    {
        if (_shutDown) return;
        PlaybackSave.Schedule();
    }

    /// <summary>UI thread: snapshot now, the returned write runs off-thread.</summary>
    private Action? CapturePlayback()
    {
        if (Queue.Count == 0) return null;
        var snap = new PlaybackSnapshot
        {
            Queue = Queue.Tracks.ToList(),
            Index = Queue.Index,
            PositionMs = (long)(_restorePending ? _restorePosition.TotalMilliseconds : Services.Player.Position.TotalMilliseconds)
        };
        var store = Services.Store;
        return () => store.SavePlayback(snap);
    }

    /// <summary>Settings changed (volume drag, window move…): save once they settle, not only on Closed.</summary>
    public void SaveSettingsSoon()
    {
        if (_shutDown) return;
        SettingsSave.Schedule();
    }

    private Action? CaptureSettings()
    {
        // Copy on the UI thread: the live object keeps changing (volume
        // slider, window drag) while the write serializes off-thread.
        var info = EmoJsonContext.Default.AppSettings;
        var copy = System.Text.Json.JsonSerializer.Deserialize(System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(Services.Settings, info), info);
        if (copy == null) return null;
        var store = Services.Store;
        return () => store.SaveSettings(copy);
    }

    // ── Queue panel ─────────────────────────────────────────────────────────

    private void RebuildQueueRows()
    {
        var rows = new ObservableCollection<QueueRow>();
        for (var i = 0; i < Queue.Count; i++)
            rows.Add(new QueueRow(Queue.Tracks[i], Queue.SlotIds[i], i) { IsCurrent = i == Queue.Index });
        QueueRows = rows;
        OnPropertyChanged(nameof(QueueCountText));
    }

    private void UpdateQueueCurrent()
    {
        foreach (var r in _queueRows) r.IsCurrent = r.Index == Queue.Index;
    }

    /// <summary>"Добавить в очередь": plays right after the current track (LIFO, like mobile).</summary>
    public void PlayNext(Track t)
    {
        var wasEmpty = Queue.Count == 0;
        if (wasEmpty && _playingTrack is { } playing && Services.Player.HasSource)
        {
            // The queue was cleared/emptied while a track kept playing. A bare
            // InsertNext would make the added track slot 0 = "current", so the
            // end-of-track advance sees a 1-slot queue and parks — the added
            // track never plays. Re-seed with the playing track so the new one
            // really lands next (same fix as mobile MusicViewModel.addToQueue).
            Queue.Set(new[] { playing, t }, 0);
            wasEmpty = false;
        }
        else
        {
            Queue.InsertNext(t);
        }
        UpdateQueueCurrent();
        Toast(wasEmpty ? $"Добавлено в очередь: {t.Title}" : $"Играет следующим: {t.Title}");
        PersistPlayback();
    }

    public void RemoveFromQueue(QueueRow row)
    {
        // K-15: deleting the PLAYING slot must move the audio too — otherwise
        // the removed track keeps sounding while the queue highlights another.
        var removingPlaying = row.Index == Queue.Index;
        Queue.RemoveAt(row.Index);
        UpdateQueueCurrent();
        if (removingPlaying)
        {
            if (Queue.Current is { } next)
            {
                _ = PlayTrackAsync(next, null, Queue.Index, auto: true);
            }
            else
            {
                // Queue empty: stop so the player/notification don't keep a
                // track the user just deleted.
                Services.Player.Stop();
                _playingTrack = null;
                IsPlaying = false;
            }
        }
        PersistPlayback();
    }

    public void MoveQueue(int from, int to)
    {
        Queue.Move(from, to);
        UpdateQueueCurrent();
        PersistPlayback();
    }

    private void ClearQueue()
    {
        Queue.Clear();
        // Off the UI thread, and through the same chain as the debounced saves:
        // a pending snapshot of the old queue is dropped, an in-flight one lands first.
        var store = Services.Store;
        PlaybackSave.WriteNow(() => store.SavePlayback(new PlaybackSnapshot()));
    }

    // ── Track actions ───────────────────────────────────────────────────────

    public bool IsLiked(string id) => _likedIds.Contains(id);

    /// <summary>Local liked list, newest first — same as the mobile liked set.</summary>
    public void ToggleLike(Track t)
    {
        bool liked;
        if (_likedIds.Remove(t.Id))
        {
            _liked.RemoveAll(x => x.Id == t.Id);
            LikedPage.RemoveTrack(t.Id);
            liked = false;
        }
        else
        {
            _likedIds.Add(t.Id);
            _liked.Insert(0, t);
            LikedPage.InsertTop(t);
            liked = true;
        }
        Registry.Update(t.Id, r => r.IsLiked = liked);
        _ = Services.Store.SaveLikedAsync(_liked.ToList());
    }

    public async Task AddToLibraryAsync(Track t)
    {
        var copyId = await Services.Music.AddToMyMusicWithIdAsync(t);
        if (copyId == null)
        {
            Toast("Не удалось добавить в «Мою музыку»");
            return;
        }
        if (copyId != t.Id) _copyIds[t.Id] = copyId;
        var copy = copyId == t.Id ? t : t with { Id = copyId };
        _library.Insert(0, copy);
        _libraryIds.Add(copyId);
        _libraryIds.Add(t.Id);
        Registry.Update(t.Id, r => r.InLibrary = true);
        LibraryPage.InsertTop(copy);
        _ = Services.Store.SaveLibraryAsync(_library.ToList());
        Toast("Добавлено в «Мою музыку»");
    }

    public async Task RemoveFromLibraryAsync(Track t)
    {
        var target = _copyIds.TryGetValue(t.Id, out var copy) ? copy : t.Id;
        if (!await Services.Music.RemoveFromMyMusicAsync(t with { Id = target }))
        {
            Toast("Не удалось удалить из «Моей музыки»");
            return;
        }
        _copyIds.Remove(t.Id);
        foreach (var id in new[] { t.Id, target })
        {
            _libraryIds.Remove(id);
            _library.RemoveAll(x => x.Id == id);
            LibraryPage.RemoveTrack(id);
            Registry.Update(id, r => r.InLibrary = false);
        }
        _ = Services.Store.SaveLibraryAsync(_library.ToList());
        Toast("Удалено из «Моей музыки»");
    }

    public async Task AddToPlaylistAsync(Track t)
    {
        if (_playlists.Count == 0) await RefreshPlaylistsAsync();
        var mine = _playlists.Where(p => p.OwnerId == Services.Session.Current.UserId).ToList();
        var picked = Dialogs.PickPlaylist(mine);
        if (picked == null) return;
        if (picked.Id == Dialogs.NewPlaylistId)
        {
            picked = await CreatePlaylistInteractiveAsync();
            if (picked == null) return;
        }
        if (await Services.Music.AddToPlaylistAsync(t, picked))
        {
            Toast($"Добавлено в «{picked.Title}»");
            var cached = await Task.Run(() => Services.Store.LoadPlaylistTracks(picked));
            if (cached != null && cached.All(x => x.Id != t.Id))
            {
                cached.Add(t);
                _ = Services.Store.SavePlaylistTracksAsync(picked, cached);
            }
        }
        else
        {
            Toast("Не удалось добавить в плейлист");
        }
    }

    public async Task RemoveFromPlaylistAsync(Track t, Playlist p)
    {
        if (!await Services.Music.RemoveFromPlaylistAsync(t, p))
        {
            Toast("Не удалось удалить из плейлиста");
            return;
        }
        if (CurrentPage is PlaylistTracksPage page && page.Playlist.Key == p.Key)
        {
            page.RemoveTrack(t.Id);
            _ = Services.Store.SavePlaylistTracksAsync(p, page.AllTracks.ToList());
        }
        Toast("Удалено из плейлиста");
    }

    public async Task<Playlist?> CreatePlaylistInteractiveAsync()
    {
        var name = Dialogs.Prompt("Новый плейлист", "Название плейлиста", "Создать");
        if (string.IsNullOrWhiteSpace(name)) return null;
        var created = await Services.Music.CreatePlaylistAsync(name);
        if (created == null)
        {
            Toast("Не удалось создать плейлист");
            return null;
        }
        _playlists.Insert(0, created);
        PlaylistsPage.SetPlaylists(_playlists);
        _ = Services.Store.SavePlaylistsAsync(_playlists.ToList());
        Toast($"Плейлист «{created.Title}» создан");
        return created;
    }

    public async Task SavePlaylistAsync(Playlist p, IReadOnlyList<Track> tracks)
    {
        var r = await Services.Music.FollowOrCopyPlaylistAsync(p, tracks);
        Toast(r.Outcome switch
        {
            FollowPlaylistOutcome.Followed => $"Плейлист сохранён: {p.Title}",
            FollowPlaylistOutcome.CopiedTracks => $"Добавлено {r.Added} из {r.Total} треков",
            _ => "Не удалось сохранить плейлист"
        });
        if (r.Outcome == FollowPlaylistOutcome.Followed) _ = RefreshPlaylistsAsync();
        else if (r.Outcome == FollowPlaylistOutcome.CopiedTracks) _ = RefreshLibraryAsync(force: false);
    }

    /// <summary>
    /// "Перейти к исполнителю": VK's credited artists (audio.getById
    /// main_artists); several → chooser; none → search by name, performer only.
    /// </summary>
    public async Task GoToArtistAsync(Track t)
    {
        ResolvingArtist = true;
        IReadOnlyList<VkArtist> artists;
        try
        {
            artists = await Services.Music.GetTrackArtistsAsync(t);
        }
        finally
        {
            ResolvingArtist = false;
        }
        switch (artists.Count)
        {
            case 0:
                SearchByArtistName(t.Artist);
                break;
            case 1:
                OpenArtist(artists[0]);
                break;
            default:
                if (Dialogs.PickArtist(artists) is { } a) OpenArtist(a);
                break;
        }
    }

    public void Download(Track t)
    {
        if (!Services.Downloads.Enqueue(t)) return;
        _downloading.Add(t.Id);
        Registry.Update(t.Id, r => r.IsDownloading = true);
        Toast($"Скачивание: {t.Title}");
    }

    public void DeleteDownload(Track t)
    {
        if (!Dialogs.Confirm("Удалить скачанный файл?", $"{t.Artist} — {t.Title}", "Удалить")) return;
        if (Services.Downloads.DeleteDownload(t.Id)) Toast("Файл удалён");
    }

    public void CopyLink(Track t)
    {
        try
        {
            Clipboard.SetText("https://vk.com/audio" + t.Id);
            Toast("Ссылка скопирована");
        }
        catch (Exception)
        {
            // Clipboard can be locked by another process; not worth an error.
        }
    }

    public void OpenDownloadsFolder()
    {
        try
        {
            Directory.CreateDirectory(Services.Downloads.MusicDir);
            Process.Start(new ProcessStartInfo("explorer.exe", $"\"{Services.Downloads.MusicDir}\"") { UseShellExecute = true });
        }
        catch (Exception e)
        {
            ReportError(e);
        }
    }

    // ── Messages ────────────────────────────────────────────────────────────

    public void Toast(string message)
    {
        ToastText = message;
        ToastVisible = true;
        _toastTimer.Stop();
        _toastTimer.Start();
    }

    public void ReportError(Exception e)
    {
        Services.Log.W(Tag, $"error: {e.GetType().Name} {Redactor.Scrub(e.Message)}");
        Toast(Friendly(e));
    }

    public void LogWarn(string message, Exception e) => Services.Log.W(Tag, message, e);

    public static string Friendly(Exception e) => e switch
    {
        VkAuthRequiredException => "Сессия VK истекла — войдите снова",
        VkCaptchaException => "VK просит капчу — повторите действие",
        VkApiException v => $"VK: ошибка {v.Code}",
        HttpRequestException or TaskCanceledException => "Нет связи с VK",
        IOException => "Не удалось прочитать или записать файл",
        UrlExpiredException => "Ссылка VK устарела — попробуйте ещё раз",
        InvalidOperationException => e.Message,
        _ => e.Message
    };

    /// <summary>
    /// Writes playback + settings now, synchronously, after any in-flight
    /// background write (session end, exit). Disposes nothing, so the app
    /// keeps working if another program vetoes the logoff.
    /// </summary>
    public void SaveState()
    {
        if (_shutDown) return;
        PlaybackSave.Flush(FlushTimeout);
        SettingsSave.Flush(FlushTimeout);
    }

    /// <summary>Idempotent: SessionEnding and Closed may both get here.</summary>
    public void Shutdown()
    {
        if (_shutDown) return;
        try
        {
            SaveState();
        }
        finally
        {
            // Set before Dispose: stopping the player raises state changes
            // that would otherwise schedule saves against disposed services.
            _shutDown = true;
            CancelAndDisposePlayCts();
            Services.Dispose();
        }
    }

    private (CancellationTokenSource Cts, CancellationToken Token) ReplacePlayCts()
    {
        var old = _playCts;
        var next = _playCts = new CancellationTokenSource();
        var token = next.Token;
        if (old != null)
        {
            try { old.Cancel(); } catch (ObjectDisposedException) { }
            old.Dispose();
        }
        return (next, token);
    }

    private void CancelAndDisposePlayCts()
    {
        var old = _playCts;
        _playCts = null;
        if (old != null)
        {
            try { old.Cancel(); } catch (ObjectDisposedException) { }
            old.Dispose();
        }
    }
}
