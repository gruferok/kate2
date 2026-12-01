using System.Collections.ObjectModel;
using System.Windows.Input;
using Emo.Core.Models;
using Emo.Desktop.Behaviors;
using Emo.Desktop.Infrastructure;

namespace Emo.Desktop.ViewModels;

/// <summary>One catalog block on the artist page, trimmed to a preview.</summary>
public sealed class BlockViewModel : ITrackQueueSource
{
    private const int PreviewTracks = 10;
    private const int PreviewTiles = 12;

    public BlockViewModel(MainViewModel main, CatalogBlock block, string artistId, string artistName)
    {
        Title = block.Title;
        AllTracks = block.Tracks;
        Tracks = main.Registry.CreateAll(block.Tracks.Take(PreviewTracks));
        Playlists = block.Playlists.Take(PreviewTiles).Select(p => new PlaylistRow(p)).ToList();
        Artists = block.Artists.Take(PreviewTiles).Select(a => new ArtistRow(a)).ToList();
        // "Показать все": the block's own catalog section when VK offers one;
        // for a track block without it, the artist's full track list.
        if (block.MoreSectionId is { } sectionId)
            MoreCommand = new RelayCommand(() => main.OpenSection(sectionId, block.Title, artistName));
        else if (block.Tracks.Count > 0)
            MoreCommand = new RelayCommand(() => main.OpenArtistTracks(artistId, artistName));
        else if (block.Playlists.Count > PreviewTiles || block.Artists.Count > PreviewTiles)
            MoreCommand = null;
        PlayCommand = new RelayCommand(() => main.PlayList(AllTracks, 0, shuffle: false));
    }

    public string Title { get; }
    public IReadOnlyList<Track> AllTracks { get; }
    public IReadOnlyList<Track> QueueTracks => AllTracks;
    public List<TrackRow> Tracks { get; }
    public List<PlaylistRow> Playlists { get; }
    public List<ArtistRow> Artists { get; }
    public bool HasTracks => Tracks.Count > 0;
    public bool HasPlaylists => Playlists.Count > 0;
    public bool HasArtists => Artists.Count > 0;
    public ICommand? MoreCommand { get; }
    public bool HasMore => MoreCommand != null;
    public ICommand PlayCommand { get; }
}

public sealed class ArtistPageViewModel : PageViewModel
{
    private readonly string _artistId;
    private string _name;
    private ArtistRow? _header;
    private ObservableCollection<BlockViewModel> _blocks = new();

    public ArtistPageViewModel(MainViewModel main, string artistId, string? name) : base(main)
    {
        _artistId = artistId;
        _name = name ?? "";
        PlayCommand = new RelayCommand(() =>
        {
            var first = _blocks.FirstOrDefault(b => b.HasTracks);
            if (first != null) Main.PlayList(first.AllTracks, 0, shuffle: false);
        });
        AllTracksCommand = new RelayCommand(() => Main.OpenArtistTracks(_artistId, _name));
    }

    public override string Title => _name.Length > 0 ? _name : "Исполнитель";
    public override bool CanRefresh => true;
    public ArtistRow? Header { get => _header; private set => Set(ref _header, value); }
    public ObservableCollection<BlockViewModel> Blocks { get => _blocks; private set => Set(ref _blocks, value); }
    public ICommand PlayCommand { get; }
    public ICommand AllTracksCommand { get; }

    protected override async Task LoadAsync(bool force)
    {
        IsBusy = true;
        Message = null;
        try
        {
            var page = await Main.Services.Music.GetArtistPageAsync(_artistId);
            if (page == null)
            {
                Message = "Не удалось загрузить исполнителя";
                return;
            }
            if (!string.IsNullOrWhiteSpace(page.Artist.Name))
            {
                _name = page.Artist.Name;
                OnPropertyChanged(nameof(Title));
            }
            Header = new ArtistRow(page.Artist with { Name = _name });
            Blocks = new ObservableCollection<BlockViewModel>(page.Blocks.Select(b => new BlockViewModel(Main, b, _artistId, _name)));
            Subtitle = "Исполнитель";
            if (Blocks.Count == 0) Message = "У исполнителя нет доступных треков";
        }
        finally
        {
            IsBusy = false;
        }
    }
}
