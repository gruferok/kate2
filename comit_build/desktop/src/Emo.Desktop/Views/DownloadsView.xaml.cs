using System.Windows;
using System.Windows.Controls;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop.Views;

public partial class DownloadsView : UserControl
{
    public DownloadsView()
    {
        InitializeComponent();
    }

    private void OnClearFilter(object sender, RoutedEventArgs e)
    {
        if (DataContext is DownloadsPage page) page.FilterText = "";
        filter.Focus();
    }
}
