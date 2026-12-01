using System.Windows;
using System.Windows.Controls;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop.Views.Parts;

/// <summary>
/// One virtualized list that mixes playlists, artists and tracks (a catalog
/// section behind "Показать все") picks the shared row template per item type.
/// </summary>
public sealed class RowTemplateSelector : DataTemplateSelector
{
    public DataTemplate? TrackTemplate { get; set; }
    public DataTemplate? PlaylistTemplate { get; set; }
    public DataTemplate? ArtistTemplate { get; set; }

    public override DataTemplate? SelectTemplate(object item, DependencyObject container) => item switch
    {
        TrackRow => TrackTemplate,
        PlaylistRow => PlaylistTemplate,
        ArtistRow => ArtistTemplate,
        _ => base.SelectTemplate(item, container)
    };
}

/// <summary>
/// Track rows need RowItem (the container paints their hover / selection);
/// playlist and artist rows are Buttons with their own hover and get a bare
/// container, so the two washes never stack.
/// </summary>
public sealed class RowContainerStyleSelector : StyleSelector
{
    public Style? TrackStyle { get; set; }
    public Style? OtherStyle { get; set; }

    public override Style? SelectStyle(object item, DependencyObject container) =>
        item is TrackRow ? TrackStyle : OtherStyle;
}
