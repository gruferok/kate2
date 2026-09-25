using System.Windows;
using System.Windows.Controls;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop.Views;

/// <summary>
/// One view for the root track lists (Моя музыка, Понравившиеся, Рекомендации).
/// The per-page differences are the empty-state glyph, the filter hint and the
/// library-only download banner; everything else comes from the TrackListPage.
/// </summary>
public partial class TrackCollectionView : UserControl
{
    public static readonly DependencyProperty EmptyGlyphProperty = DependencyProperty.Register(
        nameof(EmptyGlyph), typeof(string), typeof(TrackCollectionView), new PropertyMetadata(""));

    public static readonly DependencyProperty FilterHintProperty = DependencyProperty.Register(
        nameof(FilterHint), typeof(string), typeof(TrackCollectionView), new PropertyMetadata("Поиск"));

    public static readonly DependencyProperty ShowDownloadBannerProperty = DependencyProperty.Register(
        nameof(ShowDownloadBanner), typeof(bool), typeof(TrackCollectionView), new PropertyMetadata(false));

    public TrackCollectionView()
    {
        InitializeComponent();
    }

    public string EmptyGlyph { get => (string)GetValue(EmptyGlyphProperty); set => SetValue(EmptyGlyphProperty, value); }
    public string FilterHint { get => (string)GetValue(FilterHintProperty); set => SetValue(FilterHintProperty, value); }
    public bool ShowDownloadBanner { get => (bool)GetValue(ShowDownloadBannerProperty); set => SetValue(ShowDownloadBannerProperty, value); }

    private void OnClearFilter(object sender, RoutedEventArgs e)
    {
        if (DataContext is TrackListPage page) page.FilterText = "";
        filter.Focus();
    }
}
