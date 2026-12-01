using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Threading;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop.Views;

/// <summary>
/// Full player. Everything animated here is gated: the breathing clock only
/// exists while music plays AND the view is on screen AND the window isn't
/// minimized; the backdrop cross-fade and the pause snap are short, finite
/// animations. Nothing ticks while idle, so the render loop can sleep.
/// </summary>
public partial class NowPlayingView : UserControl
{
    public static readonly DependencyProperty CloseCommandProperty = DependencyProperty.Register(
        nameof(CloseCommand), typeof(ICommand), typeof(NowPlayingView), new PropertyMetadata(NowPlayingPage.ToggleCommand));

    private const double PausedScale = 0.92;
    private const double BloomIdle = 0.06;
    private const double QueueMinWidth = 900;

    // Remembered for the session: the view is rebuilt on every navigation.
    private static bool _queueWanted = true;
    private static readonly Brush DefaultBackdrop = CreateDefaultBackdrop();

    private MainViewModel? _vm;
    private Window? _window;
    private Storyboard? _breath;
    private bool _breathing;
    private bool _seeking;
    private bool _narrowOverride;
    private double _volumeBeforeMute = 60;
    private Brush? _currentBackdrop;

    public NowPlayingView()
    {
        InitializeComponent();
        // IsMoveToPointEnabled makes Slider's class handler mark a track click
        // handled before a XAML handler runs, so OnSeekDown must see handled events too.
        seek.AddHandler(UIElement.PreviewMouseLeftButtonDownEvent, new MouseButtonEventHandler(OnSeekDown), handledEventsToo: true);
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
        IsVisibleChanged += (_, _) => UpdateBreathing();
        DataContextChanged += (_, _) =>
        {
            if (!IsLoaded) return;
            Detach();
            Attach();
        };
        SizeChanged += (_, _) => UpdateQueueVisibility();
    }

    /// <summary>Top-left chevron. Defaults to closing the NowPlayingPage; an overlay host can supply its own.</summary>
    public ICommand? CloseCommand { get => (ICommand?)GetValue(CloseCommandProperty); set => SetValue(CloseCommandProperty, value); }

    // ── Lifetime ───────────────────────────────────────────────────────────

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        // Loaded can repeat without an Unloaded in between (re-parenting): drop old hooks first.
        if (_window != null) _window.StateChanged -= OnWindowStateChanged;
        _window = Window.GetWindow(this);
        if (_window != null) _window.StateChanged += OnWindowStateChanged;
        Attach();
        UpdateQueueVisibility();
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        Detach();
        if (_window != null) _window.StateChanged -= OnWindowStateChanged;
        _window = null;
        StopBreathing(smooth: false);
    }

    private void Attach()
    {
        Detach();
        _vm = DataContext as MainViewModel;
        if (_vm == null) return;
        // MainViewModel lives for the whole process: the subscription must be
        // dropped on Unloaded or every visit would leak a whole view tree.
        _vm.PropertyChanged += OnVmPropertyChanged;
        ApplyBackdrop(immediate: true);
        ApplySnap(immediate: true);
        UpdateBreathing();
        ScrollQueueToCurrent();
    }

    private void Detach()
    {
        if (_vm != null) _vm.PropertyChanged -= OnVmPropertyChanged;
        _vm = null;
    }

    private void OnWindowStateChanged(object? sender, EventArgs e) => UpdateBreathing();

    private void OnVmPropertyChanged(object? sender, PropertyChangedEventArgs e)
    {
        switch (e.PropertyName)
        {
            case nameof(MainViewModel.IsPlaying):
                ApplySnap(immediate: false);
                UpdateBreathing();
                break;
            case nameof(MainViewModel.Backdrop):
                ApplyBackdrop(immediate: false);
                break;
            case nameof(MainViewModel.NowPlaying):
            case nameof(MainViewModel.QueueRows):
                ScrollQueueToCurrent();
                break;
        }
    }

    // ── Cover: size, pause snap, breathing ──────────────────────────────────

    private void OnCoverAreaSizeChanged(object sender, SizeChangedEventArgs e)
    {
        // Square cover as large as the free area allows; the bloom overhangs it slightly.
        var side = Math.Clamp(Math.Min(e.NewSize.Width, e.NewSize.Height) * 0.92, 120, 480);
        coverHost.Width = coverHost.Height = side;
        bloom.Width = bloom.Height = side * 1.2;
    }

    private void ApplySnap(bool immediate)
    {
        var target = _vm?.IsPlaying == true ? 1.0 : PausedScale;
        if (immediate || !IsVisible)
        {
            snapScale.BeginAnimation(ScaleTransform.ScaleXProperty, null);
            snapScale.BeginAnimation(ScaleTransform.ScaleYProperty, null);
            snapScale.ScaleX = snapScale.ScaleY = target;
            return;
        }
        // Spring-like overshoot (mobile: DampingRatioMediumBouncy), finite.
        var anim = new DoubleAnimation(target, TimeSpan.FromMilliseconds(450))
        {
            EasingFunction = new BackEase { Amplitude = 0.35, EasingMode = EasingMode.EaseOut },
            FillBehavior = FillBehavior.Stop
        };
        // Animate first (the snapshot must see the OLD value), then move the
        // base value so FillBehavior.Stop lands exactly where the animation ended.
        snapScale.BeginAnimation(ScaleTransform.ScaleXProperty, anim, HandoffBehavior.SnapshotAndReplace);
        snapScale.BeginAnimation(ScaleTransform.ScaleYProperty, anim, HandoffBehavior.SnapshotAndReplace);
        snapScale.ScaleX = snapScale.ScaleY = target;
    }

    private bool ShouldBreathe =>
        _vm?.IsPlaying == true && IsLoaded && IsVisible && _window?.WindowState != WindowState.Minimized;

    private void UpdateBreathing()
    {
        if (ShouldBreathe)
        {
            if (!_breathing) StartBreathing();
        }
        else if (_breathing)
        {
            StopBreathing(smooth: IsVisible && _window?.WindowState != WindowState.Minimized);
        }
    }

    private Storyboard BuildBreath()
    {
        // 2.4 s each way, 0 → +3.5 % scale with the bloom pulsing in step
        // (mobile breathScale / bloomAlpha share one InfiniteTransition). A slow
        // pulse at 30 fps is visually identical to 60 and costs half.
        var sb = new Storyboard();
        Timeline.SetDesiredFrameRate(sb, 30);
        var duration = new Duration(TimeSpan.FromMilliseconds(2400));
        var ease = new SineEase { EasingMode = EasingMode.EaseInOut };

        DoubleAnimation Make(DependencyObject target, string path, double to)
        {
            var a = new DoubleAnimation { To = to, Duration = duration, AutoReverse = true, RepeatBehavior = RepeatBehavior.Forever, EasingFunction = ease };
            Storyboard.SetTarget(a, target);
            Storyboard.SetTargetProperty(a, new PropertyPath(path));
            sb.Children.Add(a);
            return a;
        }

        Make(coverHost, "(UIElement.RenderTransform).(TransformGroup.Children)[1].(ScaleTransform.ScaleX)", 1.035);
        Make(coverHost, "(UIElement.RenderTransform).(TransformGroup.Children)[1].(ScaleTransform.ScaleY)", 1.035);
        Make(bloom, "Opacity", 0.28);
        return sb;
    }

    private void StartBreathing()
    {
        _breath ??= BuildBreath();
        // SnapshotAndReplace: starts from wherever a settle animation left the values.
        _breath.Begin(this, HandoffBehavior.SnapshotAndReplace, isControllable: true);
        _breathing = true;
    }

    private void StopBreathing(bool smooth)
    {
        if (!_breathing || _breath == null) return;
        _breathing = false;
        var scale = breathScale.ScaleX;
        var glow = bloom.Opacity;
        // Remove the whole clock tree (a merely replaced clock would keep the
        // timing system ticking), then glide back from the captured values.
        _breath.Remove(this);
        if (!smooth) return;
        var d = TimeSpan.FromMilliseconds(350);
        breathScale.BeginAnimation(ScaleTransform.ScaleXProperty, new DoubleAnimation(scale, 1.0, d) { FillBehavior = FillBehavior.Stop });
        breathScale.BeginAnimation(ScaleTransform.ScaleYProperty, new DoubleAnimation(scale, 1.0, d) { FillBehavior = FillBehavior.Stop });
        bloom.BeginAnimation(OpacityProperty, new DoubleAnimation(glow, BloomIdle, d) { FillBehavior = FillBehavior.Stop });
    }

    // ── DynamicBackground ───────────────────────────────────────────────────

    private static Brush CreateDefaultBackdrop()
    {
        var b = new LinearGradientBrush { StartPoint = new Point(0.5, 0), EndPoint = new Point(0.5, 1) };
        b.GradientStops.Add(new GradientStop(Color.FromRgb(0x16, 0x16, 0x1C), 0));
        b.GradientStops.Add(new GradientStop(Color.FromRgb(0x03, 0x03, 0x04), 1));
        b.Freeze();
        return b;
    }

    private void ApplyBackdrop(bool immediate)
    {
        var next = _vm?.Backdrop ?? DefaultBackdrop;
        if (ReferenceEquals(next, _currentBackdrop)) return;
        var previous = _currentBackdrop;
        _currentBackdrop = next;
        if (immediate || previous == null || !IsVisible)
        {
            bgFront.BeginAnimation(OpacityProperty, null);
            bgBack.Background = next;
            bgFront.Background = null;
            bgFront.Opacity = 0;
            return;
        }
        // Cross-fade: the old gradient stays underneath while the new one fades in.
        bgBack.Background = previous;
        bgFront.Background = next;
        var fade = new DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(600)) { FillBehavior = FillBehavior.Stop };
        fade.Completed += (_, _) =>
        {
            // Settle into the single-layer state so only one gradient is composed.
            if (!ReferenceEquals(_currentBackdrop, next)) return;
            bgBack.Background = next;
            bgFront.Background = null;
            bgFront.Opacity = 0;
        };
        bgFront.Opacity = 1;
        bgFront.BeginAnimation(OpacityProperty, fade);
    }

    // ── Seek bar ────────────────────────────────────────────────────────────

    private void OnSeekDown(object sender, MouseButtonEventArgs e)
    {
        if (_vm == null) return;
        _seeking = true;
        _vm.UserSeeking = true;
    }

    private void OnSeekUp(object sender, MouseButtonEventArgs e) => CommitSeek();

    private void OnSeekLostCapture(object sender, MouseEventArgs e)
    {
        // Thumb drags capture the mouse on the thumb, not the slider; only a
        // capture loss while nothing is pressed means the gesture really ended.
        if (Mouse.LeftButton == MouseButtonState.Released) CommitSeek();
    }

    private void CommitSeek()
    {
        if (!_seeking || _vm == null) return;
        _seeking = false;
        _vm.SeekTo(seek.Value);
        _vm.UserSeeking = false;
    }

    private void OnSeekValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        // Mirror the thumb into the time label while dragging (the position
        // timer is paused by UserSeeking, so nothing fights the thumb).
        if (_seeking && _vm != null) _vm.Position = e.NewValue;
    }

    // ── Volume / queue ──────────────────────────────────────────────────────

    private void OnMuteClick(object sender, RoutedEventArgs e)
    {
        if (_vm == null) return;
        if (_vm.Volume > 0)
        {
            _volumeBeforeMute = _vm.Volume;
            _vm.Volume = 0;
        }
        else
        {
            _vm.Volume = _volumeBeforeMute > 0 ? _volumeBeforeMute : 60;
        }
    }

    private void OnQueueToggle(object sender, RoutedEventArgs e)
    {
        _queueWanted = queueToggle.IsChecked == true;
        // An explicit open on a narrow window wins over the auto-hide.
        _narrowOverride = _queueWanted && ActualWidth > 0 && ActualWidth < QueueMinWidth;
        UpdateQueueVisibility();
        if (_queueWanted) ScrollQueueToCurrent();
    }

    private void UpdateQueueVisibility()
    {
        // Narrow windows give the whole width to the cover; the toggle still forces it open.
        var show = _queueWanted && (ActualWidth <= 0 || ActualWidth >= QueueMinWidth || _narrowOverride);
        queuePanel.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
        // The toggle shows what is on screen, so one click always does the visible thing.
        queueToggle.IsChecked = show;
    }

    private void ScrollQueueToCurrent()
    {
        Dispatcher.BeginInvoke(DispatcherPriority.Loaded, () =>
        {
            if (_vm == null || queuePanel.Visibility != Visibility.Visible) return;
            var current = _vm.QueueRows.FirstOrDefault(r => r.IsCurrent);
            if (current != null) queueList.ScrollIntoView(current);
        });
    }
}
