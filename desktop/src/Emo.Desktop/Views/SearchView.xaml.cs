using System.Collections.Specialized;
using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Data;
using System.Windows.Input;
using Emo.Desktop.ViewModels;
using Emo.Desktop.Views.Parts;

namespace Emo.Desktop.Views;

/// <summary>
/// View for <see cref="SearchPage"/>. Each tab's list is its results plus a
/// LoadMoreFooter as the last item (CompositeCollection), so the footer
/// scrolls with the list like the mobile LazyColumn footer while the rows
/// stay virtualized. The VM swaps whole collection instances on a new query;
/// the containers are re-pointed on those PropertyChanged notifications.
/// </summary>
public partial class SearchView : UserControl
{
    // SearchPage.UpdateMessage's text while no query is active. Seeing it with
    // a non-empty box means the 300 ms debounce hasn't fired yet (mobile shows
    // a spinner for that "typed, not started" moment).
    private const string HintText = "Найдите треки, исполнителей и альбомы VK";

    private readonly CollectionContainer _tracks = new();
    private readonly CollectionContainer _artists = new();
    private readonly CollectionContainer _playlists = new();
    private readonly LoadMoreFooter _tracksFooter = new();
    private readonly LoadMoreFooter _artistsFooter = new();
    private readonly LoadMoreFooter _playlistsFooter = new();
    private SearchPage? _vm;
    private INotifyCollectionChanged? _hookedArtists, _hookedPlaylists;

    public SearchView()
    {
        InitializeComponent();
        TracksList.ItemsSource = new CompositeCollection { _tracks, FooterItem(_tracksFooter) };
        ArtistsList.ItemsSource = new CompositeCollection { _artists, FooterItem(_artistsFooter) };
        PlaylistsList.ItemsSource = new CompositeCollection { _playlists, FooterItem(_playlistsFooter) };

        // Subscribe only while shown: the SearchPage outlives every view instance,
        // and a handler left on it would keep a dead view alive.
        Loaded += (_, _) =>
        {
            Attach(DataContext as SearchPage);
            // Landing on search means "I want to type": focus the field (mobile
            // keeps the keyboard up on the search tab).
            QueryBox.Focus();
            QueryBox.CaretIndex = QueryBox.Text.Length;
        };
        Unloaded += (_, _) => Attach(null);
        DataContextChanged += (_, _) =>
        {
            if (IsLoaded) Attach(DataContext as SearchPage);
        };
    }

    private ListBoxItem FooterItem(LoadMoreFooter footer) => new()
    {
        Content = footer,
        Focusable = false,
        Style = (Style)FindResource("DiscPlainItem")
    };

    private void Attach(SearchPage? vm)
    {
        if (ReferenceEquals(_vm, vm)) return;
        if (_vm != null) _vm.PropertyChanged -= OnVmChanged;
        HookCollections(null);
        _vm = vm;
        if (vm != null)
        {
            vm.PropertyChanged += OnVmChanged;
            InfiniteScroll.SetCommand(TracksList, vm.LoadMoreCommand);
            _tracksFooter.RetryCommand = vm.RetryCommand;
            HookCollections(vm);
        }
        else
        {
            InfiniteScroll.SetCommand(TracksList, null);
        }
        _tracks.Collection = vm?.Tracks;
        _artists.Collection = vm?.Artists;
        _playlists.Collection = vm?.Playlists;
        UpdateState();
    }

    // Artists / playlists grow in place when a tab's dedicated search merges in;
    // the count decides between list, spinner and "не найдены".
    private void HookCollections(SearchPage? vm)
    {
        if (_hookedArtists != null) _hookedArtists.CollectionChanged -= OnCollectionChanged;
        if (_hookedPlaylists != null) _hookedPlaylists.CollectionChanged -= OnCollectionChanged;
        _hookedArtists = vm?.Artists;
        _hookedPlaylists = vm?.Playlists;
        if (_hookedArtists != null) _hookedArtists.CollectionChanged += OnCollectionChanged;
        if (_hookedPlaylists != null) _hookedPlaylists.CollectionChanged += OnCollectionChanged;
    }

    private void OnCollectionChanged(object? sender, NotifyCollectionChangedEventArgs e) => UpdateState();

    private void OnVmChanged(object? sender, PropertyChangedEventArgs e)
    {
        var vm = _vm;
        if (vm == null) return;
        switch (e.PropertyName)
        {
            case nameof(SearchPage.Tracks):
                _tracks.Collection = vm.Tracks;
                ScrollToTop(TracksList);
                break;
            case nameof(SearchPage.Artists):
                _artists.Collection = vm.Artists;
                HookCollections(vm);
                ScrollToTop(ArtistsList);
                break;
            case nameof(SearchPage.Playlists):
                _playlists.Collection = vm.Playlists;
                HookCollections(vm);
                ScrollToTop(PlaylistsList);
                break;
        }
        UpdateState();
    }

    private static void ScrollToTop(ListBox list)
    {
        if (list.Items.Count > 0) list.ScrollIntoView(list.Items[0]);
    }

    private void UpdateState()
    {
        var vm = _vm;
        if (vm == null) return;
        var hasQuery = !string.IsNullOrWhiteSpace(vm.Query);
        var message = vm.Message;
        var pending = hasQuery && message == HintText;
        var tab = vm.Tab;

        ClearButton.Visibility = Vis(!string.IsNullOrEmpty(vm.Query));
        SortRow.Visibility = Vis(tab == SearchTab.Tracks && hasQuery);

        var tracksCount = vm.Tracks.Count;
        var showTracks = tab == SearchTab.Tracks && !vm.TracksLoading && tracksCount > 0;
        var showArtists = tab == SearchTab.Artists && vm.Artists.Count > 0;
        var showPlaylists = tab == SearchTab.Playlists && vm.Playlists.Count > 0;
        TracksList.Visibility = Vis(showTracks);
        ArtistsList.Visibility = Vis(showArtists);
        PlaylistsList.Visibility = Vis(showPlaylists);

        // Artists and playlists arrive with the same catalog request as tracks,
        // so an empty artist tab keeps spinning until that request is in.
        var spinner = pending || tab switch
        {
            SearchTab.Tracks => vm.TracksLoading,
            SearchTab.Artists => vm.Artists.Count == 0 && (vm.ArtistsLoading || vm.TracksLoading),
            _ => vm.Playlists.Count == 0 && (vm.PlaylistsLoading || vm.TracksLoading)
        };
        CenterSpinner.Visibility = Vis(spinner);

        var listShown = showTracks || showArtists || showPlaylists;
        var showMessage = !spinner && !listShown && !string.IsNullOrEmpty(message);
        MessagePanel.Visibility = Vis(showMessage);
        if (showMessage)
        {
            var failed = tab == SearchTab.Tracks && vm.TracksFailed && tracksCount == 0;
            MessageText.Tag = !hasQuery ? ""
                : failed ? ""
                : tab == SearchTab.Artists ? ""
                : tab == SearchTab.Playlists ? ""
                : "";
            // Nothing shown yet: re-run the whole search (artists and playlists
            // came from the same failed request).
            RetryButton.Visibility = Vis(failed);
        }

        _tracksFooter.IsLoading = vm.TracksLoadingMore;
        _tracksFooter.IsFailed = vm.TracksFailed && tracksCount > 0;
        _tracksFooter.IsActive = vm.CanLoadMore;
        // Paused while a page is in flight too: un-pausing re-checks the scroll
        // position, so a page that lands with the user still at the bottom pulls the next.
        InfiniteScroll.SetIsPaused(TracksList, vm.TracksFailed || vm.TracksLoading || vm.TracksLoadingMore || !vm.CanLoadMore);

        // The dedicated artist / playlist search merges below the catalog hits.
        _artistsFooter.IsLoading = vm.ArtistsLoading && vm.Artists.Count > 0;
        _playlistsFooter.IsLoading = vm.PlaylistsLoading && vm.Playlists.Count > 0;
    }

    private static Visibility Vis(bool v) => v ? Visibility.Visible : Visibility.Collapsed;

    private void OnQueryKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key != Key.Escape || _vm == null || _vm.Query.Length == 0) return;
        _vm.ClearCommand.Execute(null);
        e.Handled = true;
    }
}
