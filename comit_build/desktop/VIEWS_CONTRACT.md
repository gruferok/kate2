# EMO Desktop — view contract (for the agents writing views in parallel)

Project: `src/Emo.Desktop` (WPF, net8.0-windows10.0.19041.0). Non-UI logic lives in `src/Emo.Core`.

## Page = view model + implicit DataTemplate

- The shell hosts `MainViewModel.CurrentPage` (a `PageViewModel`) in a `ContentControl`.
  The view is chosen by an **implicit DataTemplate** (`DataType="{x:Type vm:XxxPage}"`, no `x:Key`).
- Put your DataTemplates in your area's dictionary. It is already merged in `App.xaml`:
  - Agent A (search / artist / discovery lists): `Views/SearchViews.xaml`
  - Agent B (library / liked / recommendations / playlists / friends / downloads / now playing): `Views/LibraryViews.xaml`
  - Agent C (sync / devices): `Views/SyncViews.xaml`
- A DataTemplate may inline the XAML, or wrap a UserControl `Views/XxxView.xaml` (+ `.xaml.cs`).
- xmlns: `vm="clr-namespace:Emo.Desktop.ViewModels"`, `svc="clr-namespace:Emo.Desktop.Services"`,
  `beh="clr-namespace:Emo.Desktop.Behaviors"`, `ctl="clr-namespace:Emo.Desktop.Controls"`.

## Existing view models (`ViewModels/`) — build views around them

| Type | Key members |
|---|---|
| `PageViewModel` (base) | `Title`, `Subtitle`, `IsBusy`, `Message` (empty/error text), `CanRefresh`, `RefreshCommand`, `Main` |
| `TrackListPage` (base of Library/Liked/Recommendations/PlaylistTracks/Similar/ArtistTracks/Section/Downloads) | `Rows` (ObservableCollection&lt;TrackRow&gt;), `FilterText`, `ShowFilter`, `PlayAllCommand`, `ShuffleAllCommand`, `CanLoadMore`, `IsLoadingMore`, `LoadMoreFailed`, `LoadMoreCommand`, `EmptyText` |
| `PlaylistTracksPage` | `Playlist`, `IsOwn`, `CanSave`, `SaveCommand` ("Сохранить плейлист") |
| `SectionPage` | also `Playlists` (PlaylistRow), `Artists` (ArtistRow) |
| `PlaylistsPage` | `Rows` (PlaylistRow), `CreateCommand` |
| `FriendsPage` / `FriendPlaylistsPage` | `Rows` (FriendRow / PlaylistRow), `FilterText` (friends) |
| `DownloadsPage` | `Active` (DownloadItem: Title, Artist, Progress 0..1, Status, IsActive, CanRetry), `OpenFolderCommand`, `ClearFinishedCommand`, `FolderPath` + downloaded tracks as `Rows` |
| `SearchPage` | `Query`, `Tab` (SearchTab), `IsTracksTab/IsArtistsTab/IsPlaylistsTab`, `Sort` (TrackSearchSort), `PerformerOnly`, `Tracks`, `Artists`, `Playlists`, `TracksLoading`, `TracksLoadingMore`, `TracksFailed`, `CanLoadMore`, `LoadMoreCommand`, `RetryCommand`, `ClearCommand` |
| `ArtistPageViewModel` | `Header` (ArtistRow), `Blocks` (BlockViewModel: Title, Tracks, Playlists, Artists, HasMore, MoreCommand, PlayCommand), `PlayCommand`, `AllTracksCommand` |

Missing a member? Add it in a **new partial file** (for example `ViewModels/SearchPage.Ui.cs`; make the class `partial` there only if you must) or leave a `// TODO(shell)` note. Don't rewrite the existing files.

## Navigation and services

- `MainViewModel.Instance` is the shell (one VM, same as mobile). Each page also holds it as `Main`.
- Services: `Main.Services` (`AppServices`): `Music` (VkMusicService), `Downloads`, `Player`, `Store`, `Images`, `Settings`, `Session`, `Log`.
- Navigation: `Main.Navigate(page)` pushes; `Main.NavigateRoot(NavSection.X)` switches the sidebar root; `GoBackCommand` goes back.
  Helpers: `OpenPlaylist(Playlist)`, `OpenArtist(VkArtist)`, `OpenSection(id, title, subtitle)`,
  `OpenArtistTracks(id, name)`, `OpenFriend(Friend)`, `ShowSimilar(Track)`, `SearchByArtistName(name)`.
- Playback: `PlayList(tracks, index, shuffle)`, `PlayFromList(queue, TrackRow)`, `PlayNext(Track)`.
- Messages: `Main.Toast(text)`.

## Shared templates and styles (`Themes/TrackRow.xaml`, `Themes/Theme.xaml`)

- Track rows: `ItemTemplate="{StaticResource TrackRowTemplate}"` plus `ItemContainerStyle="{StaticResource RowItem}"`
  inside a `ListBox Style="{StaticResource PlainListBox}"` (virtualized, recycling).
  - Double-click plays the row within its list.
  - Right-click or the ⋮ button opens the sheet menu: Воспроизвести, Добавить в очередь, Похожие треки,
    Перейти к исполнителю, Добавить в / Удалить из моей музыки, Удалить из плейлиста, Добавить в плейлист,
    Нравится, Скачать / Удалить файл, Скопировать ссылку.
  - The queue a double-click starts is the `ItemsControl.DataContext` when it implements `ITrackQueueSource`
    (pages and BlockViewModel already do). Otherwise it is the ItemsSource rows.
  - Row buttons bind to static commands in `beh:TrackCommands` (ToggleLike, AddToLibrary, DownloadToggle,
    OpenPlaylist, OpenArtist, OpenFriend).
- Other rows: `PlaylistRowTemplate`, `PlaylistTileTemplate` (140px), `ArtistRowTemplate`, `ArtistTileTemplate` (96px circle),
  `FriendRowTemplate`, `QueueRowTemplate`.
- Header: `<ContentControl Style="{StaticResource PageHeader}">trailing buttons</ContentControl>` with DataContext = the page.
- Empty or error state: `<ContentControl Style="{StaticResource MessageState}" Tag="&#xE721;" Content="{Binding Message}"/>`.
- Spinner: `<ctl:Spinner Stroke="{StaticResource PinkBrush}"/>`. It animates only while it is visible.
- Covers: `<Border CornerRadius="6" svc:Cover.Size="52" svc:Cover.Source="{Binding}" svc:Cover.Fallback="{StaticResource EmoLogoBrush}"/>`.
  The source must implement `ICoverSource`.
- Styles: `IconButton`, `IconToggle`, `PlayButton` (Blush→Peach), `PrimaryButton`, `PillButton`, `OutlinedButton` (Повторить),
  `TextButton`, `RowButton`, `FilterPill` / `FilterPillRadio`, `SegmentTab`, `EmoSlider`, `PlainListBox`, `RowItem`;
  text: `HeadlineText`, `TitleLargeText`, `TitleMediumText`, `TitleSmallText`, `BodyMediumText`, `BodySmallText`, `IconText`.
- Converters: `BoolToVis`, `InvBoolToVis`, `NotEmptyToVis`, `EmptyToVis`, `EnumEquals`.
- Brushes follow `Color.kt`: `VoidBrush`, `SurfaceBrush`, `LayerBrush`, `BorderBrush`, `PinkBrush`, `BlushBrush`, `PeachBrush`,
  `GrayBrush`, `WhiteBrush`, `DangerBrush`, `PinkSelectedBrush`, `BlushPeachBrush`, `EmoLogo` / `EmoLogoBrush`.
- Icons are glyphs from `{StaticResource IconFont}` (Segoe Fluent Icons / MDL2).

## Performance rules

- Long lists must use `PlainListBox` (virtualized). Don't nest them in an outer ScrollViewer.
- No per-row effects or animations. Decode covers at display size (`Cover.Size`).
- No timers. Any animation must stop while it is hidden or while playback is paused.

## Agent C: devices page

The sidebar entry "Устройства" navigates to `Emo.Desktop.ViewModels.DevicesViewModel : PageViewModel`, constructed as `new DevicesViewModel(MainViewModel main)`. Its implicit DataTemplate lives in `Views/SyncViews.xaml`.
