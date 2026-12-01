using System.Windows;
using System.Windows.Controls;

namespace Emo.Desktop.Views;

public partial class PlaylistsView : UserControl
{
    // Per-session choice; the page view is re-created on every navigation.
    private static bool _gridMode = true;

    public PlaylistsView()
    {
        InitializeComponent();
        if (_gridMode) gridMode.IsChecked = true;
        else listMode.IsChecked = true;
        Apply();
    }

    private void OnModeChanged(object sender, RoutedEventArgs e)
    {
        _gridMode = gridMode.IsChecked == true;
        Apply();
    }

    private void Apply()
    {
        // Only one of the two lists is ever live, so only one realizes rows.
        if (grid == null || list == null) return;
        grid.Visibility = _gridMode ? Visibility.Visible : Visibility.Collapsed;
        list.Visibility = _gridMode ? Visibility.Collapsed : Visibility.Visible;
    }
}
