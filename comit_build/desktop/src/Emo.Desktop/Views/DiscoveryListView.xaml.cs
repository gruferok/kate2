using System.Collections.Specialized;
using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Data;
using Emo.Desktop.ViewModels;
using Emo.Desktop.Views.Parts;

namespace Emo.Desktop.Views;

/// <summary>
/// View for the discovery TrackListPages (Similar / ArtistTracks / Section /
/// PlaylistTracks). The list is a CompositeCollection: section playlists,
/// section artists, the track rows and a LoadMoreFooter — one virtualized
/// ListBox, so a 2 000-track artist catalogue scrolls like a 20-track one.
/// </summary>
/// <remarks>
/// A ContentPresenter keeps the same view instance when the next page uses
/// the same DataTemplate (e.g. "Похожие" → back → another "Похожие"), so
/// everything is re-derived on DataContext changes, not just once.
/// </remarks>
public partial class DiscoveryListView : UserControl
{
    private readonly CollectionContainer _playlists = new();
    private readonly CollectionContainer _artists = new();
    private readonly CollectionContainer _rows = new();
    private readonly LoadMoreFooter _footer = new();
    private TrackListPage? _page;
    private INotifyCollectionChanged? _hookedRows, _hookedPlaylists, _hookedArtists;
    private bool _saveRequested;

    public DiscoveryListView()
    {
        InitializeComponent();
        var footerItem = new ListBoxItem
        {
            Content = _footer,
            Focusable = false,
            Style = (Style)FindResource("DiscPlainItem")
        };
        ItemsList.ItemsSource = new CompositeCollection { _playlists, _artists, _rows, footerItem };

        // Pages sit in the back stack; a handler left on one would pin this view.
        Loaded += (_, _) => Attach(DataContext as TrackListPage);
        Unloaded += (_, _) => Attach(null);
        DataContextChanged += (_, _) =>
        {
            if (IsLoaded) Attach(DataContext as TrackListPage);
        };
    }

    private void Attach(TrackListPage? page)
    {
        if (ReferenceEquals(_page, page)) return;
        if (_page != null) _page.PropertyChanged -= OnPageChanged;
        _page = page;
        _saveRequested = false;
        SaveButton.IsEnabled = true;
        var section = page as SectionPage;
        _playlists.Collection = section?.Playlists;
        _artists.Collection = section?.Artists;
        _rows.Collection = page?.Rows;
        Hook(page?.Rows, section?.Playlists, section?.Artists);
        if (page != null)
        {
            page.PropertyChanged += OnPageChanged;
            InfiniteScroll.SetCommand(ItemsList, page.LoadMoreCommand);
            _footer.RetryCommand = page.LoadMoreCommand;
            ScrollToTop();
        }
        else
        {
            InfiniteScroll.SetCommand(ItemsList, null);
            _footer.RetryCommand = null;
        }
        UpdateState();
    }

    private void Hook(INotifyCollectionChanged? rows, INotifyCollectionChanged? playlists, INotifyCollectionChanged? artists)
    {
        if (_hookedRows != null) _hookedRows.CollectionChanged -= OnCollectionChanged;
        if (_hookedPlaylists != null) _hookedPlaylists.CollectionChanged -= OnCollectionChanged;
        if (_hookedArtists != null) _hookedArtists.CollectionChanged -= OnCollectionChanged;
        _hookedRows = rows;
        _hookedPlaylists = playlists;
        _hookedArtists = artists;
        if (rows != null) rows.CollectionChanged += OnCollectionChanged;
        if (playlists != null) playlists.CollectionChanged += OnCollectionChanged;
        if (artists != null) artists.CollectionChanged += OnCollectionChanged;
    }

    private void OnCollectionChanged(object? sender, NotifyCollectionChangedEventArgs e) => UpdateState();

    private void OnPageChanged(object? sender, PropertyChangedEventArgs e)
    {
        var page = _page;
        if (page == null) return;
        if (e.PropertyName == nameof(TrackListPage.Rows))
        {
            // Filtering / reloading swaps the whole collection instance.
            _rows.Collection = page.Rows;
            var section = page as SectionPage;
            Hook(page.Rows, section?.Playlists, section?.Artists);
            ScrollToTop();
        }
        UpdateState();
    }

    private void ScrollToTop()
    {
        if (ItemsList.Items.Count > 0) ItemsList.ScrollIntoView(ItemsList.Items[0]);
    }

    private void UpdateState()
    {
        var page = _page;
        if (page == null) return;
        var section = page as SectionPage;
        var extra = section == null ? 0 : section.Playlists.Count + section.Artists.Count;
        var rows = page.Rows.Count;
        var hasContent = rows + extra > 0;
        var hasTracks = page.AllTracks.Count > 0;
        var busy = page.IsBusy;

        ItemsList.Visibility = Vis(hasContent);
        CenterSpinner.Visibility = Vis(busy && !hasContent);
        BusySpinner.Visibility = Vis(busy && hasContent);
        RefreshButton.Visibility = Vis(page.CanRefresh && !busy);

        // A filter with no match keeps the actions + filter box so it can be cleared.
        ActionBar.Visibility = Vis(hasTracks);
        FilterBox.Visibility = Vis(page.ShowFilter && hasTracks);
        SaveButton.Visibility = Vis(page is PlaylistTracksPage { CanSave: true } && hasTracks);
        SaveButton.IsEnabled = !_saveRequested;

        // Nothing to show and not loading: the page's empty/error text, or, when
        // LoadAsync threw (the page base reports it and leaves Message null), a
        // generic failure, so the screen is never just blank.
        var message = string.IsNullOrEmpty(page.Message) ? null : page.Message;
        var showMessage = !busy && !hasContent;
        MessagePanel.Visibility = Vis(showMessage);
        if (showMessage)
        {
            var failed = message == null || page.LoadMoreFailed || message.StartsWith("Не удалось", StringComparison.Ordinal);
            MessageText.Content = message ?? "Не удалось загрузить — проверьте сеть";
            MessageText.Tag = failed ? "\uE783" : "\uE8D6";
            RetryButton.Visibility = Vis(failed);
        }

        _footer.IsLoading = page.IsLoadingMore;
        _footer.IsFailed = page.LoadMoreFailed && hasContent;
        _footer.IsActive = page.CanLoadMore && hasContent;
        // Paused while a page is in flight too: un-pausing re-checks the scroll
        // position, so a page that lands with the user still at the bottom pulls the next.
        InfiniteScroll.SetIsPaused(ItemsList, busy || page.LoadMoreFailed || page.IsLoadingMore || !page.CanLoadMore);
    }

    private void OnSaveClick(object sender, RoutedEventArgs e)
    {
        if (_page is not PlaylistTracksPage { CanSave: true } p || _saveRequested) return;
        if (!p.SaveCommand.CanExecute(null)) return;
        _saveRequested = true;
        SaveButton.IsEnabled = false;
        // The outcome (saved / copied / failed) arrives as a toast from MainViewModel.
        p.SaveCommand.Execute(null);
    }

    private static Visibility Vis(bool v) => v ? Visibility.Visible : Visibility.Collapsed;
}
