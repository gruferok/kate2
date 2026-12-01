using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop.Views;

/// <summary>
/// View for <see cref="ArtistPageViewModel"/>: spinner until the page is in,
/// a centered error with "Повторить" if it never arrives, else the scrolling
/// header + blocks (an inline message when VK returned no blocks).
/// </summary>
public partial class ArtistView : UserControl
{
    private ArtistPageViewModel? _vm;

    public ArtistView()
    {
        InitializeComponent();
        Loaded += (_, _) => Attach(DataContext as ArtistPageViewModel);
        Unloaded += (_, _) => Attach(null);
        DataContextChanged += (_, _) =>
        {
            if (IsLoaded) Attach(DataContext as ArtistPageViewModel);
        };
    }

    private void Attach(ArtistPageViewModel? vm)
    {
        if (ReferenceEquals(_vm, vm)) return;
        if (_vm != null) _vm.PropertyChanged -= OnVmChanged;
        _vm = vm;
        if (vm != null)
        {
            vm.PropertyChanged += OnVmChanged;
            Scroller.ScrollToTop();
        }
        UpdateState();
    }

    private void OnVmChanged(object? sender, PropertyChangedEventArgs e) => UpdateState();

    private void UpdateState()
    {
        var vm = _vm;
        if (vm == null) return;
        var loaded = vm.Header != null;
        var busy = vm.IsBusy;
        var hasMessage = !string.IsNullOrEmpty(vm.Message);

        Scroller.Visibility = loaded ? Visibility.Visible : Visibility.Collapsed;
        CenterSpinner.Visibility = !loaded && busy ? Visibility.Visible : Visibility.Collapsed;
        BusySpinner.Visibility = loaded && busy ? Visibility.Visible : Visibility.Collapsed;
        RefreshButton.Visibility = busy ? Visibility.Collapsed : Visibility.Visible;
        // Not loaded and not loading: either the VM reported why, or LoadAsync threw
        // (already toasted by the page base) and left no message at all.
        var failed = !loaded && !busy;
        ErrorPanel.Visibility = failed ? Visibility.Visible : Visibility.Collapsed;
        if (failed) ErrorText.Content = hasMessage ? vm.Message : "Не удалось загрузить исполнителя";
        InlineMessage.Visibility = loaded && hasMessage ? Visibility.Visible : Visibility.Collapsed;
        // "Слушать" plays the first track block; hide it when there is none.
        HeaderActions.Visibility = loaded && vm.Blocks.Any(b => b.HasTracks) ? Visibility.Visible : Visibility.Collapsed;
    }

    /// <summary>
    /// The tile rows are horizontal ScrollViewers, and a ScrollViewer marks every
    /// wheel event handled even when it can't scroll that way — hovering a row
    /// of albums would freeze the page. The outer viewer sees the tunneling
    /// preview first, so it scrolls the page itself; Shift+wheel scrolls the
    /// tile row under the pointer sideways instead.
    /// </summary>
    private void OnPreviewMouseWheel(object sender, MouseWheelEventArgs e)
    {
        if ((Keyboard.Modifiers & ModifierKeys.Shift) != 0)
        {
            if (FindHorizontalViewer(e.OriginalSource as DependencyObject) is { } row)
            {
                row.ScrollToHorizontalOffset(row.HorizontalOffset - e.Delta);
                e.Handled = true;
            }
            return;
        }
        Scroller.ScrollToVerticalOffset(Scroller.VerticalOffset - e.Delta);
        e.Handled = true;
    }

    private ScrollViewer? FindHorizontalViewer(DependencyObject? d)
    {
        while (d != null && !ReferenceEquals(d, Scroller))
        {
            if (d is ScrollViewer sv && sv.ScrollableWidth > 0) return sv;
            d = d is Visual ? VisualTreeHelper.GetParent(d) : LogicalTreeHelper.GetParent(d);
        }
        return null;
    }
}
