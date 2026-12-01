using System.Collections;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using Emo.Core.Models;
using Track = Emo.Core.Models.Track;
using Emo.Desktop.Services;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop.Behaviors;

/// <summary>Anything a track list lives in that knows the queue a tap should start.</summary>
public interface ITrackQueueSource
{
    /// <summary>
    /// The full list to queue — for an artist block that's all its tracks,
    /// not just the ten rows shown (mobile ArtistScreen rule).
    /// </summary>
    IReadOnlyList<Track> QueueTracks { get; }

    /// <summary>Own playlist the rows belong to, enabling "Удалить из плейлиста".</summary>
    Playlist? EditablePlaylist => null;
}

/// <summary>
/// Row gestures, attached once per row template: double-click plays the row
/// within its list, right-click (or the ⋮ button) opens the track sheet.
/// Menus are built on demand, so thousands of rows carry no menu objects.
/// </summary>
public static class TrackRowBehavior
{
    public static readonly DependencyProperty IsEnabledProperty = DependencyProperty.RegisterAttached(
        "IsEnabled", typeof(bool), typeof(TrackRowBehavior), new PropertyMetadata(false, OnIsEnabledChanged));

    public static readonly DependencyProperty MenuButtonProperty = DependencyProperty.RegisterAttached(
        "MenuButton", typeof(bool), typeof(TrackRowBehavior), new PropertyMetadata(false, OnMenuButtonChanged));

    public static bool GetIsEnabled(DependencyObject d) => (bool)d.GetValue(IsEnabledProperty);
    public static void SetIsEnabled(DependencyObject d, bool v) => d.SetValue(IsEnabledProperty, v);
    public static bool GetMenuButton(DependencyObject d) => (bool)d.GetValue(MenuButtonProperty);
    public static void SetMenuButton(DependencyObject d, bool v) => d.SetValue(MenuButtonProperty, v);

    private static void OnIsEnabledChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is not UIElement el) return;
        el.MouseLeftButtonDown -= OnMouseDown;
        el.MouseRightButtonUp -= OnRightUp;
        if (e.NewValue is true)
        {
            el.MouseLeftButtonDown += OnMouseDown;
            el.MouseRightButtonUp += OnRightUp;
        }
    }

    private static void OnMenuButtonChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is not ButtonBase b) return;
        b.Click -= OnMenuButtonClick;
        if (e.NewValue is true) b.Click += OnMenuButtonClick;
    }

    private static void OnMenuButtonClick(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement fe && fe.DataContext is TrackRow row) ShowMenu(fe, row);
    }

    private static void OnMouseDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ClickCount != 2 || sender is not FrameworkElement fe || fe.DataContext is not TrackRow row) return;
        Play(fe, row);
        e.Handled = true;
    }

    private static void OnRightUp(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement fe || fe.DataContext is not TrackRow row) return;
        ShowMenu(fe, row);
        e.Handled = true;
    }

    public static void Play(FrameworkElement fe, TrackRow row)
    {
        var (queue, _) = ResolveContext(fe);
        MainViewModel.Instance.PlayFromList(queue, row);
    }

    /// <summary>
    /// The list a row lives in: the nearest ItemsControl's DataContext when it
    /// is a queue source (page / artist block), else the ItemsControl's rows.
    /// </summary>
    public static (IReadOnlyList<Track> Queue, Playlist? Editable) ResolveContext(DependencyObject fe)
    {
        DependencyObject? cur = fe;
        while (cur != null && cur is not ItemsControl) cur = VisualTreeHelper.GetParent(cur);
        if (cur is ItemsControl ic)
        {
            if (ic.DataContext is ITrackQueueSource src) return (src.QueueTracks, src.EditablePlaylist);
            if (ic.ItemsSource is IEnumerable items)
                return (items.OfType<TrackRow>().Select(r => r.Track).ToList(), null);
        }
        return (fe is FrameworkElement { DataContext: TrackRow r } ? new[] { r.Track } : Array.Empty<Track>(), null);
    }

    public static void ShowMenu(FrameworkElement target, TrackRow row)
    {
        var (queue, editable) = ResolveContext(target);
        var menu = TrackMenu.Build(MainViewModel.Instance, row, queue, editable);
        menu.PlacementTarget = target;
        menu.Placement = PlacementMode.MousePoint;
        menu.IsOpen = true;
    }
}

/// <summary>
/// The mobile long-press sheet as a desktop context menu: a header row with
/// the cover, Border dividers, 24px tinted icons and the same wording/order.
/// </summary>
public static class TrackMenu
{
    private static Brush Res(string key) => (Brush)Application.Current.FindResource(key);

    public static ContextMenu Build(MainViewModel vm, TrackRow row, IReadOnlyList<Track> queue, Playlist? editable)
    {
        var t = row.Track;
        var menu = new ContextMenu();
        menu.Items.Add(Header(row));
        menu.Items.Add(new Separator());

        void Add(string glyph, string brushKey, string text, Action action)
        {
            if (menu.Items.Count > 2) menu.Items.Add(new Separator());
            var item = new MenuItem
            {
                Header = text,
                Icon = new TextBlock
                {
                    Text = glyph,
                    FontFamily = (FontFamily)Application.Current.FindResource("IconFont"),
                    FontSize = 20,
                    Foreground = Res(brushKey),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center
                }
            };
            item.Click += (_, _) => action();
            menu.Items.Add(item);
        }

        var playable = !row.IsUnavailable;
        if (playable)
        {
            Add("", "PinkBrush", "Воспроизвести", () => vm.PlayFromList(queue, row));
            Add("", "PinkBrush", "Добавить в очередь", () => vm.PlayNext(t));
        }
        if (t.IsVkTrack) Add("", "BlushBrush", "Похожие треки", () => vm.ShowSimilar(t));
        if (!string.IsNullOrWhiteSpace(t.Artist)) Add("", "BlushBrush", "Перейти к исполнителю", () => _ = vm.GoToArtistAsync(t));
        if (row.CanAddToLibrary) Add("", "BlushBrush", "Добавить в мою музыку", () => _ = vm.AddToLibraryAsync(t));
        if (editable != null) Add("", "DangerBrush", "Удалить из плейлиста", () => _ = vm.RemoveFromPlaylistAsync(t, editable));
        if (row.InLibrary) Add("", "DangerBrush", "Удалить из моей музыки", () => _ = vm.RemoveFromLibraryAsync(t));
        if (playable && t.IsVkTrack) Add("", "BlushBrush", "Добавить в плейлист", () => _ = vm.AddToPlaylistAsync(t));
        Add(row.IsLiked ? "" : "", "PinkBrush", row.IsLiked ? "Убрать из понравившихся" : "Нравится", () => vm.ToggleLike(t));
        if (row.IsDownloaded) Add("", "GrayBrush", "Удалить скачанный файл", () => vm.DeleteDownload(t));
        else if (playable && t.IsVkTrack && !row.IsDownloading) Add("", "BlushBrush", "Скачать", () => vm.Download(t));
        if (t.IsVkTrack) Add("", "GrayBrush", "Скопировать ссылку", () => vm.CopyLink(t));
        return menu;
    }

    private static FrameworkElement Header(TrackRow row)
    {
        var grid = new Grid { Margin = new Thickness(16, 10, 16, 10), IsHitTestVisible = false };
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(48) });
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(12) });
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        var tile = new Border { Width = 48, Height = 48, CornerRadius = new CornerRadius(6), Background = Res("LayerBrush") };
        var cover = new Border { Width = 48, Height = 48, CornerRadius = new CornerRadius(6) };
        Cover.SetSize(cover, 48);
        Cover.SetFallback(cover, Res("EmoLogoBrush"));
        Cover.SetSource(cover, row);
        grid.Children.Add(tile);
        grid.Children.Add(cover);
        var text = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
        Grid.SetColumn(text, 2);
        text.Children.Add(new TextBlock
        {
            Text = row.Title,
            FontSize = 14,
            FontWeight = FontWeights.SemiBold,
            Foreground = Res("WhiteBrush"),
            TextTrimming = TextTrimming.CharacterEllipsis
        });
        text.Children.Add(new TextBlock
        {
            Text = row.Artist,
            FontSize = 12,
            Foreground = Res("GrayBrush"),
            TextTrimming = TextTrimming.CharacterEllipsis
        });
        grid.Children.Add(text);
        return grid;
    }
}

/// <summary>
/// Row buttons bind to these static commands instead of walking up to the
/// window's DataContext per row — no ancestor lookups while scrolling.
/// </summary>
public static class TrackCommands
{
    private static MainViewModel Vm => MainViewModel.Instance;

    public static ICommand ToggleLike { get; } = new Infrastructure.RelayCommand(p =>
    {
        if (p is TrackRow r) Vm.ToggleLike(r.Track);
    });

    public static ICommand AddToLibrary { get; } = new Infrastructure.RelayCommand(p =>
    {
        if (p is TrackRow r) _ = Vm.AddToLibraryAsync(r.Track);
    });

    /// <summary>Mobile cache button: download, or (confirmed) delete the file when already downloaded.</summary>
    public static ICommand DownloadToggle { get; } = new Infrastructure.RelayCommand(p =>
    {
        if (p is not TrackRow r) return;
        if (r.IsDownloaded) Vm.DeleteDownload(r.Track);
        else if (!r.IsDownloading) Vm.Download(r.Track);
    });

    public static ICommand OpenPlaylist { get; } = new Infrastructure.RelayCommand(p =>
    {
        if (p is PlaylistRow r) Vm.OpenPlaylist(r.Playlist);
    });

    public static ICommand OpenArtist { get; } = new Infrastructure.RelayCommand(p =>
    {
        if (p is ArtistRow r) Vm.OpenArtist(r.Artist);
    });

    public static ICommand OpenFriend { get; } = new Infrastructure.RelayCommand(p =>
    {
        if (p is FriendRow r) Vm.OpenFriend(r.Friend);
    });

    public static ICommand PlayQueueRow { get; } = new Infrastructure.RelayCommand(p =>
    {
        if (p is QueueRow r) Vm.PlayFromQueue(r.Index);
    });

    public static ICommand RemoveQueueRow { get; } = new Infrastructure.RelayCommand(p =>
    {
        if (p is QueueRow r) Vm.RemoveFromQueue(r);
    });
}
