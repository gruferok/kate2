using System.Windows.Threading;
using Emo.Core.Util;
using Windows.Media;
using Windows.Media.Core;
using Windows.Media.Playback;
using Windows.Media.Streaming.Adaptive;
using Windows.Storage;
using Windows.Storage.Streams;

namespace Emo.Desktop.Services;

public enum SourceKind { None, File, Progressive, Hls }

public sealed class HlsUnsupportedException(string status) : Exception($"AdaptiveMediaSource: {status}");

public enum TransportButton { Play, Pause, Next, Previous }

/// <summary>
/// Thin wrapper over the OS media stack. MediaPlayer decodes in Media
/// Foundation (hardware-offloaded where the audio driver supports it), plays
/// VK's AES-128 HLS natively through AdaptiveMediaSource, and owns the
/// SystemMediaTransportControls session — so media keys, the Win10 volume
/// overlay and the lock screen all work with no polling on our side.
///
/// Like the mobile player, it only ever holds ONE item: the queue lives in the
/// view model, which decides what happens when a track ends.
/// </summary>
public sealed class PlayerService : IDisposable
{
    private const string Tag = "Player";

    private readonly MediaPlayer _player;
    private readonly SystemMediaTransportControls _smtc;
    private readonly Dispatcher _ui;
    private readonly ILog _log;
    private TimeSpan? _pendingSeek;
    private int _generation;

    public PlayerService(Dispatcher ui, ILog log)
    {
        _ui = ui;
        _log = log;
        _player = new MediaPlayer
        {
            AutoPlay = false,
            AudioCategory = MediaPlayerAudioCategory.Media,
            // Player never loops on its own; repeat is decided by the queue.
            IsLoopingEnabled = false
        };
        // We drive SMTC ourselves: the built-in command manager would try to
        // "next" inside a single-item source and do nothing useful.
        _player.CommandManager.IsEnabled = false;
        _smtc = _player.SystemMediaTransportControls;
        _smtc.IsEnabled = true;
        _smtc.IsPlayEnabled = true;
        _smtc.IsPauseEnabled = true;
        _smtc.IsNextEnabled = true;
        _smtc.IsPreviousEnabled = true;
        _smtc.IsStopEnabled = false;
        _smtc.ButtonPressed += OnSmtcButton;
        _smtc.PlaybackPositionChangeRequested += OnSmtcPositionRequested;

        _player.MediaEnded += OnPlayerMediaEnded;
        _player.MediaFailed += OnMediaFailed;
        _player.MediaOpened += OnMediaOpened;
        _player.PlaybackSession.PlaybackStateChanged += OnPlaybackSessionStateChanged;
    }

    public event Action? MediaEnded;
    public event Action<string>? MediaFailed;
    public event Action? StateChanged;
    public event Action? Opened;
    public event Action<TransportButton>? TransportPressed;

    public SourceKind CurrentKind { get; private set; }

    public bool IsPlaying => _player.PlaybackSession.PlaybackState == MediaPlaybackState.Playing;

    public bool IsBusy => _player.PlaybackSession.PlaybackState is MediaPlaybackState.Opening or MediaPlaybackState.Buffering;

    public TimeSpan Position => _player.PlaybackSession.Position;

    public TimeSpan Duration => _player.PlaybackSession.NaturalDuration;

    public double Volume
    {
        get => _player.Volume;
        set => _player.Volume = Math.Clamp(value, 0, 1);
    }

    public bool HasSource => _player.Source != null;

    // MediaPlayer/SMTC events arrive on MTA worker threads; all state lives on the UI thread.
    private void Post(Action a) => _ui.InvokeAsync(a);

    /// <summary>Opens a new source, replacing (and releasing) the old one.</summary>
    public async Task OpenAsync(string location, SourceKind kind, TimeSpan startAt, bool autoplay)
    {
        var gen = ++_generation;
        MediaSource source;
        switch (kind)
        {
            case SourceKind.Hls:
                var result = await AdaptiveMediaSource.CreateFromUriAsync(new Uri(location));
                if (result.Status != AdaptiveMediaSourceCreationStatus.Success)
                    throw new HlsUnsupportedException(result.Status.ToString());
                source = MediaSource.CreateFromAdaptiveMediaSource(result.MediaSource);
                break;
            case SourceKind.File:
                source = MediaSource.CreateFromUri(new Uri(location, UriKind.Absolute));
                break;
            default:
                source = MediaSource.CreateFromUri(new Uri(location));
                break;
        }
        if (gen != _generation)
        {
            // A newer Open raced past us while AMS was resolving.
            source.Dispose();
            return;
        }
        var old = _player.Source as MediaPlaybackItem;
        _pendingSeek = startAt > TimeSpan.FromSeconds(1) ? startAt : null;
        CurrentKind = kind;
        _player.Source = new MediaPlaybackItem(source);
        // Release the previous source's buffers and HTTP connections right away.
        old?.Source?.Dispose();
        if (autoplay) _player.Play();
        _log.D(Tag, $"open kind={kind}");
    }

    public void Play()
    {
        if (_player.Source != null) _player.Play();
    }

    public void Pause() => _player.Pause();

    public void Seek(TimeSpan position)
    {
        if (_player.Source == null) return;
        var session = _player.PlaybackSession;
        if (!session.CanSeek)
        {
            _pendingSeek = position;
            return;
        }
        session.Position = position < TimeSpan.Zero ? TimeSpan.Zero : position;
        UpdateTimeline();
    }

    public void Stop()
    {
        _generation++;
        var old = _player.Source as MediaPlaybackItem;
        _player.Source = null;
        old?.Source?.Dispose();
        CurrentKind = SourceKind.None;
        _smtc.PlaybackStatus = MediaPlaybackStatus.Stopped;
    }

    /// <summary>
    /// Title/artist/cover for the Win10 media overlay and lock screen.
    /// <paramref name="stillCurrent"/> is re-checked after the only await: the
    /// DisplayUpdater is one shared object, so a call for a track that was
    /// skipped meanwhile must not overwrite (or half-mix into) the newer one.
    /// </summary>
    public async Task SetMetadataAsync(string title, string artist, string? coverFile, string? coverUrl, Func<bool>? stillCurrent = null)
    {
        try
        {
            // Resolve the thumbnail BEFORE touching the updater, so all field
            // writes + Update() below happen in one synchronous block.
            RandomAccessStreamReference? thumb = null;
            if (!string.IsNullOrEmpty(coverFile))
            {
                var file = await StorageFile.GetFileFromPathAsync(coverFile);
                thumb = RandomAccessStreamReference.CreateFromFile(file);
            }
            else if (!string.IsNullOrEmpty(coverUrl) && coverUrl.StartsWith("http", StringComparison.OrdinalIgnoreCase))
            {
                thumb = RandomAccessStreamReference.CreateFromUri(new Uri(coverUrl));
            }
            if (stillCurrent != null && !stillCurrent()) return;
            var du = _smtc.DisplayUpdater;
            du.ClearAll();
            du.Type = MediaPlaybackType.Music;
            du.AppMediaId = "EMO";
            du.MusicProperties.Title = title;
            du.MusicProperties.Artist = artist;
            if (thumb != null) du.Thumbnail = thumb;
            du.Update();
        }
        catch (Exception e)
        {
            _log.D(Tag, $"smtc metadata failed: {e.GetType().Name}");
        }
    }

    private void OnSmtcButton(SystemMediaTransportControls sender, SystemMediaTransportControlsButtonPressedEventArgs args)
    {
        TransportButton? b = args.Button switch
        {
            SystemMediaTransportControlsButton.Play => TransportButton.Play,
            SystemMediaTransportControlsButton.Pause => TransportButton.Pause,
            SystemMediaTransportControlsButton.Next => TransportButton.Next,
            SystemMediaTransportControlsButton.Previous => TransportButton.Previous,
            _ => null
        };
        if (b is { } button) Post(() => TransportPressed?.Invoke(button));
    }

    private void OnMediaOpened(MediaPlayer sender, object args)
    {
        var gen = _generation;
        Post(() =>
        {
            if (gen != _generation) return;
            if (_pendingSeek is { } seek && _player.PlaybackSession.CanSeek)
            {
                _player.PlaybackSession.Position = seek;
            }
            _pendingSeek = null;
            UpdateTimeline();
            Opened?.Invoke();
        });
    }

    private void OnMediaFailed(MediaPlayer sender, MediaPlayerFailedEventArgs args)
    {
        var msg = $"{args.Error}: {args.ErrorMessage} (0x{args.ExtendedErrorCode?.HResult:X8})";
        var gen = _generation;
        Post(() =>
        {
            if (gen != _generation) return;
            _log.W(Tag, $"media failed kind={CurrentKind} {msg}");
            MediaFailed?.Invoke(msg);
        });
    }

    private void OnStateChanged()
    {
        _smtc.PlaybackStatus = _player.PlaybackSession.PlaybackState switch
        {
            MediaPlaybackState.Playing => MediaPlaybackStatus.Playing,
            MediaPlaybackState.Paused => MediaPlaybackStatus.Paused,
            MediaPlaybackState.Opening or MediaPlaybackState.Buffering => MediaPlaybackStatus.Changing,
            _ => MediaPlaybackStatus.Stopped
        };
        // Timeline is pushed on transitions only — never on a timer.
        UpdateTimeline();
        StateChanged?.Invoke();
    }

    private void UpdateTimeline()
    {
        try
        {
            var duration = Duration;
            if (duration <= TimeSpan.Zero) return;
            _smtc.UpdateTimelineProperties(new SystemMediaTransportControlsTimelineProperties
            {
                StartTime = TimeSpan.Zero,
                EndTime = duration,
                MinSeekTime = TimeSpan.Zero,
                MaxSeekTime = duration,
                Position = Position
            });
        }
        catch (Exception)
        {
        }
    }

    private void OnSmtcPositionRequested(SystemMediaTransportControls sender, PlaybackPositionChangeRequestedEventArgs args) =>
        Post(() => Seek(args.RequestedPlaybackPosition));

    private void OnPlayerMediaEnded(MediaPlayer sender, object args)
    {
        var gen = _generation;
        Post(() =>
        {
            if (gen == _generation) MediaEnded?.Invoke();
        });
    }

    private void OnPlaybackSessionStateChanged(MediaPlaybackSession sender, object args) =>
        Post(OnStateChanged);

    public void Dispose()
    {
        try
        {
            _smtc.ButtonPressed -= OnSmtcButton;
            _smtc.PlaybackPositionChangeRequested -= OnSmtcPositionRequested;
            _player.MediaEnded -= OnPlayerMediaEnded;
            _player.MediaFailed -= OnMediaFailed;
            _player.MediaOpened -= OnMediaOpened;
            _player.PlaybackSession.PlaybackStateChanged -= OnPlaybackSessionStateChanged;
            Stop();
            _player.Dispose();
        }
        catch (Exception)
        {
        }
    }
}
