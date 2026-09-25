using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using Emo.Desktop.Services;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop.Views;

/// <summary>
/// Devices page. Remote positions tick only while this view is loaded
/// (SyncService.UiVisible), so a hidden page costs nothing.
/// </summary>
public partial class DevicesView : UserControl
{
    public DevicesView()
    {
        InitializeComponent();
    }

    private DevicesViewModel? Vm => DataContext as DevicesViewModel;

    private void OnLoaded(object sender, RoutedEventArgs e) => Vm?.SetVisible(true);

    private void OnUnloaded(object sender, RoutedEventArgs e) => Vm?.SetVisible(false);

    private void OnProgressClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement bar || bar.DataContext is not SyncDevice d || bar.ActualWidth <= 0) return;
        Vm?.SeekRemote(d, e.GetPosition(bar).X / bar.ActualWidth);
        e.Handled = true;
    }

    /// <summary>The PIN box appears when the other device answers: put the caret there.</summary>
    private void OnPinBoxVisibleChanged(object sender, DependencyPropertyChangedEventArgs e)
    {
        if (e.NewValue is true && sender is TextBox tb)
            Dispatcher.BeginInvoke(() =>
            {
                tb.Focus();
                Keyboard.Focus(tb);
            });
    }

    /// <summary>Digits and one optional space ("123 456") only.</summary>
    private void OnPinPreviewTextInput(object sender, TextCompositionEventArgs e)
    {
        foreach (var c in e.Text)
        {
            if (!char.IsAsciiDigit(c) && c != ' ')
            {
                e.Handled = true;
                return;
            }
        }
    }
}
