using System.Collections;
using System.Collections.Specialized;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Threading;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop.Views.Parts;

/// <summary>
/// A cover grid that still virtualizes: WPF has no virtualizing WrapPanel, so
/// the playlists are cut into rows of as many tiles as fit the width, and the
/// ROWS go into a recycling ListBox. A 500-playlist account then costs a few
/// visible rows of 140px decodes instead of 500 live tiles.
/// Rebuilds on width change (only when the column count changes) and on
/// collection changes, coalesced to one pass per dispatcher frame.
/// </summary>
public sealed class PlaylistGrid : ListBox
{
    public static readonly DependencyProperty PlaylistsProperty = DependencyProperty.Register(
        nameof(Playlists), typeof(IEnumerable), typeof(PlaylistGrid), new PropertyMetadata(null, OnPlaylistsChanged));

    public static readonly DependencyProperty TileWidthProperty = DependencyProperty.Register(
        nameof(TileWidth), typeof(double), typeof(PlaylistGrid), new PropertyMetadata(158.0, (d, _) => ((PlaylistGrid)d).Rebuild(force: true)));

    private int _columns;
    private bool _scheduled;

    public PlaylistGrid()
    {
        SizeChanged += (_, e) =>
        {
            if (e.WidthChanged) Rebuild(force: false);
        };
    }

    public IEnumerable? Playlists { get => (IEnumerable?)GetValue(PlaylistsProperty); set => SetValue(PlaylistsProperty, value); }

    /// <summary>Tile width including its right margin (PlaylistTileTemplate: 152 + 6).</summary>
    public double TileWidth { get => (double)GetValue(TileWidthProperty); set => SetValue(TileWidthProperty, value); }

    private static void OnPlaylistsChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        var grid = (PlaylistGrid)d;
        if (e.OldValue is INotifyCollectionChanged oldIncc) oldIncc.CollectionChanged -= grid.OnCollectionChanged;
        if (e.NewValue is INotifyCollectionChanged newIncc) newIncc.CollectionChanged += grid.OnCollectionChanged;
        grid.Rebuild(force: true);
    }

    // FriendPlaylistsPage fills its collection with one Add per playlist:
    // coalesce the burst into a single re-chunk.
    private void OnCollectionChanged(object? sender, NotifyCollectionChangedEventArgs e)
    {
        if (_scheduled) return;
        _scheduled = true;
        Dispatcher.BeginInvoke(DispatcherPriority.Background, () =>
        {
            _scheduled = false;
            Rebuild(force: true);
        });
    }

    private void Rebuild(bool force)
    {
        var width = ActualWidth - Padding.Left - Padding.Right - 24; // scrollbar + row margins
        var columns = width > 0 ? Math.Max(1, (int)(width / TileWidth)) : 1;
        if (!force && columns == _columns) return;
        _columns = columns;
        var rows = new List<PlaylistRow[]>();
        if (Playlists != null)
        {
            var chunk = new List<PlaylistRow>(columns);
            foreach (var o in Playlists)
            {
                if (o is not PlaylistRow r) continue;
                chunk.Add(r);
                if (chunk.Count == columns)
                {
                    rows.Add(chunk.ToArray());
                    chunk.Clear();
                }
            }
            if (chunk.Count > 0) rows.Add(chunk.ToArray());
        }
        ItemsSource = rows;
    }
}
