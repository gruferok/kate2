using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using Emo.Desktop.Controls;

namespace Emo.Desktop.Views.Parts;

/// <summary>
/// LoadMoreFooter (DiscoveryComponents.kt): a 28px Pink spinner while the next
/// page loads, "Повторить" after a failed page, and an empty 28px slot while
/// more exists but hasn't started loading — reserving the space keeps the list
/// from jumping when the spinner appears. Collapsed when there is nothing more.
/// Built in code: it is one instance per list, placed as the list's last item.
/// </summary>
public sealed class LoadMoreFooter : Border
{
    public static readonly DependencyProperty IsLoadingProperty = DependencyProperty.Register(
        nameof(IsLoading), typeof(bool), typeof(LoadMoreFooter), new PropertyMetadata(false, (d, _) => ((LoadMoreFooter)d).Update()));

    public static readonly DependencyProperty IsFailedProperty = DependencyProperty.Register(
        nameof(IsFailed), typeof(bool), typeof(LoadMoreFooter), new PropertyMetadata(false, (d, _) => ((LoadMoreFooter)d).Update()));

    public static readonly DependencyProperty IsActiveProperty = DependencyProperty.Register(
        nameof(IsActive), typeof(bool), typeof(LoadMoreFooter), new PropertyMetadata(false, (d, _) => ((LoadMoreFooter)d).Update()));

    public static readonly DependencyProperty RetryCommandProperty = DependencyProperty.Register(
        nameof(RetryCommand), typeof(ICommand), typeof(LoadMoreFooter), new PropertyMetadata(null, (d, e) => ((LoadMoreFooter)d)._retry.Command = (ICommand?)e.NewValue));

    private readonly Spinner _spinner;
    private readonly Button _retry;
    private readonly FrameworkElement _slot;

    public LoadMoreFooter()
    {
        Padding = new Thickness(0, 16, 0, 16);
        Background = Brushes.Transparent;
        var grid = new Grid { HorizontalAlignment = HorizontalAlignment.Center, MinHeight = 28 };
        _spinner = new Spinner { Width = 28, Height = 28, Visibility = Visibility.Collapsed };
        _spinner.SetResourceReference(Spinner.StrokeProperty, "PinkBrush");

        var label = new StackPanel { Orientation = Orientation.Horizontal };
        var glyph = new TextBlock { Text = "", FontSize = 14, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 0, 8, 0) };
        glyph.SetResourceReference(TextBlock.FontFamilyProperty, "IconFont");
        label.Children.Add(glyph);
        label.Children.Add(new TextBlock { Text = "Повторить", VerticalAlignment = VerticalAlignment.Center });
        _retry = new Button { Content = label, Visibility = Visibility.Collapsed };
        _retry.SetResourceReference(StyleProperty, "OutlinedButton");

        _slot = new Border { Height = 28 };
        grid.Children.Add(_slot);
        grid.Children.Add(_spinner);
        grid.Children.Add(_retry);
        Child = grid;
        Update();
    }

    public bool IsLoading { get => (bool)GetValue(IsLoadingProperty); set => SetValue(IsLoadingProperty, value); }
    public bool IsFailed { get => (bool)GetValue(IsFailedProperty); set => SetValue(IsFailedProperty, value); }
    public bool IsActive { get => (bool)GetValue(IsActiveProperty); set => SetValue(IsActiveProperty, value); }
    public ICommand? RetryCommand { get => (ICommand?)GetValue(RetryCommandProperty); set => SetValue(RetryCommandProperty, value); }

    private void Update()
    {
        var loading = IsLoading;
        var failed = !loading && IsFailed;
        _spinner.Visibility = loading ? Visibility.Visible : Visibility.Collapsed;
        _retry.Visibility = failed ? Visibility.Visible : Visibility.Collapsed;
        Visibility = loading || failed || IsActive ? Visibility.Visible : Visibility.Collapsed;
    }
}
