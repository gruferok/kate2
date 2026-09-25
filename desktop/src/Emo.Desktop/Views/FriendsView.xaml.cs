using System.Globalization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Data;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop.Views;

public partial class FriendsView : UserControl
{
    /// <summary>Visible when a non-empty filter left zero rows and nothing is loading.</summary>
    public static IMultiValueConverter NoMatchConverter { get; } = new NoMatch();

    public FriendsView()
    {
        InitializeComponent();
    }

    private void OnClearFilter(object sender, RoutedEventArgs e)
    {
        if (DataContext is FriendsPage page) page.FilterText = "";
        filter.Focus();
    }

    private sealed class NoMatch : IMultiValueConverter
    {
        public object Convert(object[] values, Type targetType, object? parameter, CultureInfo culture)
        {
            var count = values.Length > 0 && values[0] is int c ? c : 0;
            var filter = values.Length > 1 ? values[1] as string : null;
            var busy = values.Length > 2 && values[2] is true;
            return count == 0 && !busy && !string.IsNullOrWhiteSpace(filter) ? Visibility.Visible : Visibility.Collapsed;
        }

        public object[] ConvertBack(object value, Type[] targetTypes, object? parameter, CultureInfo culture) =>
            throw new NotSupportedException();
    }
}
