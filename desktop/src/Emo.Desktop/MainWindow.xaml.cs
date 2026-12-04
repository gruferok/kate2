using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using Emo.Desktop.Infrastructure;
using Emo.Desktop.Services;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop;

public partial class MainWindow : Window
{
    private readonly MainViewModel _vm;
    private Point _dragStart;
    private QueueRow? _dragRow;
    private double _volumeBeforeMute = 80;

    public MainWindow(MainViewModel vm)
    {
        _vm = vm;
        DataContext = vm;
        InitializeComponent();
        _vm.Login.PasswordCleared += () =>
        {
            if (PasswordInput.Password.Length > 0) PasswordInput.Password = "";
            PasswordHint.Visibility = Visibility.Visible;
            if (PasswordStepInput.Password.Length > 0) PasswordStepInput.Password = "";
            PasswordStepHint.Visibility = Visibility.Visible;
        };
        var s = vm.Services.Settings;
        Width = s.WindowWidth;
        Height = s.WindowHeight;
        if (!double.IsNaN(s.WindowLeft) && !double.IsNaN(s.WindowTop))
        {
            Left = s.WindowLeft;
            Top = s.WindowTop;
            WindowStartupLocation = WindowStartupLocation.Manual;
        }
        else
        {
            WindowStartupLocation = WindowStartupLocation.CenterScreen;
        }
        if (s.WindowMaximized) WindowState = WindowState.Maximized;

        SourceInitialized += (_, _) => NativeMethods.UseDarkTitleBar(this);
        Loaded += (_, _) => Cover.DpiScale = VisualTreeHelper.GetDpi(this).DpiScaleX;
        DpiChanged += (_, e) => Cover.DpiScale = e.NewDpi.DpiScaleX;
        StateChanged += (_, _) => OnWindowStateChanged();
        IsVisibleChanged += (_, _) => _vm.SetWindowVisible(IsVisible && WindowState != WindowState.Minimized);
        PreviewKeyDown += OnPreviewKeyDown;
        Closing += (_, _) => SaveBounds();
        Closed += (_, _) => _vm.Shutdown();
        // Hooked only once shown, so applying the saved bounds above doesn't echo a save.
        Loaded += (_, _) =>
        {
            LocationChanged += (_, _) => SaveBoundsSoon();
            SizeChanged += (_, _) => SaveBoundsSoon();
            StateChanged += (_, _) => SaveBoundsSoon();
        };
        OnWindowStateChanged();
    }

    /// <summary>
    /// Bounds are pushed into settings as they change (the save itself is
    /// debounced), so a logoff or crash that never delivers Closing keeps them.
    /// </summary>
    private void SaveBoundsSoon()
    {
        // Minimized: RestoreBounds is right but WindowMaximized would read
        // false and forget a maximized layout; Closing still covers that case.
        if (WindowState == WindowState.Minimized) return;
        SaveBounds();
        _vm.SaveSettingsSoon();
    }

    private void OnWindowStateChanged()
    {
        // Maximized WindowChrome windows overhang the screen by the resize
        // border; pad the content so nothing is clipped.
        Root.Margin = WindowState == WindowState.Maximized ? new Thickness(7) : new Thickness(0);
        MaxButton.Content = WindowState == WindowState.Maximized ? "" : "";
        _vm.SetWindowVisible(IsVisible && WindowState != WindowState.Minimized);
    }

    private void SaveBounds()
    {
        if (WindowState == WindowState.Minimized) return;
        var s = _vm.Services.Settings;
        s.WindowMaximized = WindowState == WindowState.Maximized;
        var b = WindowState == WindowState.Normal ? new Rect(Left, Top, Width, Height) : RestoreBounds;
        if (!b.IsEmpty && b.Left > -10000 && b.Top > -10000)
        {
            s.WindowLeft = b.Left;
            s.WindowTop = b.Top;
            s.WindowWidth = b.Width;
            s.WindowHeight = b.Height;
        }
    }

    private void OnMinimize(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;

    private void OnMaximize(object sender, RoutedEventArgs e) =>
        WindowState = WindowState == WindowState.Maximized ? WindowState.Normal : WindowState.Maximized;

    private void OnClose(object sender, RoutedEventArgs e) => Close();

    /// <summary>Space toggles play (unless typing), Ctrl+←/→ switch tracks, ←/→ seek 5 s, Ctrl+F search, Alt+← back.</summary>
    private void OnPreviewKeyDown(object sender, KeyEventArgs e)
    {
        var typing = Keyboard.FocusedElement is TextBox or PasswordBox;
        var ctrl = (Keyboard.Modifiers & ModifierKeys.Control) != 0;
        switch (e.Key)
        {
            case Key.Space when !typing:
                _vm.PlayPauseCommand.Execute(null);
                e.Handled = true;
                break;
            case Key.Right when ctrl && !typing:
                _vm.NextCommand.Execute(null);
                e.Handled = true;
                break;
            case Key.Left when ctrl && !typing:
                _vm.PreviousCommand.Execute(null);
                e.Handled = true;
                break;
            case Key.Right when !typing && !(Keyboard.FocusedElement is ListBoxItem):
                _vm.SeekTo(Math.Min(_vm.Duration, _vm.Position + 5));
                e.Handled = true;
                break;
            case Key.Left when !typing && !(Keyboard.FocusedElement is ListBoxItem):
                _vm.SeekTo(Math.Max(0, _vm.Position - 5));
                e.Handled = true;
                break;
            case Key.F when ctrl:
                _vm.NavigateRoot(NavSection.Search);
                e.Handled = true;
                break;
            case Key.Left when (Keyboard.Modifiers & ModifierKeys.Alt) != 0:
            case Key.BrowserBack:
                _vm.GoBackCommand.Execute(null);
                e.Handled = true;
                break;
            case Key.F5:
                if (_vm.CurrentPage.CanRefresh) _vm.CurrentPage.RefreshCommand.Execute(null);
                e.Handled = true;
                break;
        }
    }

    // ── Seek bar: the thumb follows the mouse while dragging; seek on release ──

    private void OnSeekDragStarted(object sender, DragStartedEventArgs e) => _vm.UserSeeking = true;

    private void OnSeekDragCompleted(object sender, DragCompletedEventArgs e)
    {
        _vm.UserSeeking = false;
        _vm.SeekTo(SeekSlider.Value);
    }

    private void OnSeekMouseUp(object sender, MouseButtonEventArgs e)
    {
        if (_vm.UserSeeking) return;
        _vm.SeekTo(SeekSlider.Value);
    }

    private void OnMuteClick(object sender, RoutedEventArgs e)
    {
        if (_vm.Volume > 0)
        {
            _volumeBeforeMute = _vm.Volume;
            _vm.Volume = 0;
        }
        else
        {
            _vm.Volume = _volumeBeforeMute > 0 ? _volumeBeforeMute : 80;
        }
    }

    private void OnArtistClick(object sender, MouseButtonEventArgs e) => _vm.ArtistOfCurrentCommand.Execute(null);

    private void OnNowPlayingCoverClick(object sender, MouseButtonEventArgs e) => _vm.OpenNowPlayingCommand.Execute(null);

    // ── Login: PasswordBox can't bind by design ──

    private void OnPasswordChanged(object sender, RoutedEventArgs e)
    {
        _vm.Login.Password = PasswordInput.Password;
        PasswordHint.Visibility = PasswordInput.Password.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void OnPasswordStepChanged(object sender, RoutedEventArgs e)
    {
        _vm.Login.PasswordStepValue = PasswordStepInput.Password;
        PasswordStepHint.Visibility = PasswordStepInput.Password.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void OnLoginKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key != Key.Enter) return;
        if (sender is TextBox tb) tb.GetBindingExpression(TextBox.TextProperty)?.UpdateSource();
        _vm.Login.SubmitCommand.Execute(null);
        e.Handled = true;
    }

    // ── Queue drag-reorder (mobile queue drawer supports it too) ──

    private void OnQueueMouseDown(object sender, MouseButtonEventArgs e)
    {
        _dragStart = e.GetPosition(QueueList);
        _dragRow = (e.OriginalSource as FrameworkElement)?.DataContext as QueueRow;
    }

    private void OnQueueMouseMove(object sender, MouseEventArgs e)
    {
        if (_dragRow == null || e.LeftButton != MouseButtonState.Pressed) return;
        var delta = e.GetPosition(QueueList) - _dragStart;
        if (Math.Abs(delta.Y) < SystemParameters.MinimumVerticalDragDistance) return;
        var row = _dragRow;
        _dragRow = null;
        DragDrop.DoDragDrop(QueueList, row, DragDropEffects.Move);
    }

    private void OnQueueDrop(object sender, DragEventArgs e)
    {
        if (e.Data.GetData(typeof(QueueRow)) is not QueueRow source) return;
        var target = (e.OriginalSource as FrameworkElement)?.DataContext as QueueRow;
        var to = target?.Index ?? _vm.QueueRows.Count - 1;
        if (to != source.Index) _vm.MoveQueue(source.Index, to);
    }
}
