using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;

namespace Emo.Desktop.Views.Parts;

/// <summary>
/// Desktop InfiniteScrollEffect: runs <c>Command</c> when a list's own
/// ScrollViewer gets within <c>Threshold</c> pixels of the end. It re-checks on
/// every extent change too, so a page that lands while the user is still at
/// the bottom pulls the next one (same as the mobile effect re-firing on the
/// new item count). <c>IsPaused</c> is bound to the "failed" flag: a failed
/// page must not spin retrying in a loop — the footer button (or scrolling
/// away and back after the flag clears) retries instead.
/// </summary>
public static class InfiniteScroll
{
    public static readonly DependencyProperty CommandProperty = DependencyProperty.RegisterAttached(
        "Command", typeof(ICommand), typeof(InfiniteScroll), new PropertyMetadata(null, OnCommandChanged));

    public static readonly DependencyProperty IsPausedProperty = DependencyProperty.RegisterAttached(
        "IsPaused", typeof(bool), typeof(InfiniteScroll), new PropertyMetadata(false, OnIsPausedChanged));

    /// <summary>Distance from the end, in DIPs, that counts as "near the end" (~10 track rows).</summary>
    public static readonly DependencyProperty ThresholdProperty = DependencyProperty.RegisterAttached(
        "Threshold", typeof(double), typeof(InfiniteScroll), new PropertyMetadata(700.0));

    public static ICommand? GetCommand(DependencyObject d) => (ICommand?)d.GetValue(CommandProperty);
    public static void SetCommand(DependencyObject d, ICommand? v) => d.SetValue(CommandProperty, v);
    public static bool GetIsPaused(DependencyObject d) => (bool)d.GetValue(IsPausedProperty);
    public static void SetIsPaused(DependencyObject d, bool v) => d.SetValue(IsPausedProperty, v);
    public static double GetThreshold(DependencyObject d) => (double)d.GetValue(ThresholdProperty);
    public static void SetThreshold(DependencyObject d, double v) => d.SetValue(ThresholdProperty, v);

    private static readonly ScrollChangedEventHandler Handler = OnScrollChanged;

    private static void OnCommandChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is not UIElement el) return;
        el.RemoveHandler(ScrollViewer.ScrollChangedEvent, Handler);
        if (e.NewValue != null) el.AddHandler(ScrollViewer.ScrollChangedEvent, Handler);
    }

    /// <summary>
    /// Un-pausing (first page finished loading, failure cleared) re-checks once
    /// the layout has settled: a first page shorter than the viewport produces
    /// no further scroll events, and would otherwise never pull page two.
    /// </summary>
    private static void OnIsPausedChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (e.NewValue is true || d is not FrameworkElement host || GetCommand(host) == null) return;
        host.Dispatcher.InvokeAsync(() =>
        {
            if (!host.IsLoaded || GetIsPaused(host)) return;
            if (FindOwnViewer(host) is { } sv) TryLoad(host, sv);
        }, DispatcherPriority.Background);
    }

    private static ScrollViewer? FindOwnViewer(DependencyObject host)
    {
        if (host is ScrollViewer self) return self;
        var n = VisualTreeHelper.GetChildrenCount(host);
        for (var i = 0; i < n; i++)
        {
            var child = VisualTreeHelper.GetChild(host, i);
            if (child is ScrollViewer sv && ReferenceEquals(sv.TemplatedParent, host)) return sv;
            if (child is not ItemsPresenter && FindOwnViewer(child) is { } found && ReferenceEquals(found.TemplatedParent, host)) return found;
        }
        return null;
    }

    private static void TryLoad(DependencyObject host, ScrollViewer sv)
    {
        if (GetIsPaused(host) || sv.ExtentHeight <= 0) return;
        if (sv.ScrollableHeight - sv.VerticalOffset > GetThreshold(host)) return;
        var cmd = GetCommand(host);
        if (cmd != null && cmd.CanExecute(null)) cmd.Execute(null);
    }

    private static void OnScrollChanged(object sender, ScrollChangedEventArgs e)
    {
        if (sender is not DependencyObject host || e.OriginalSource is not ScrollViewer sv) return;
        // Only the list's own viewer counts; a nested horizontal row scrolling
        // sideways says nothing about the end of the list.
        if (!ReferenceEquals(sv.TemplatedParent, host) && !ReferenceEquals(sv, host)) return;
        if (e.VerticalChange == 0 && e.ExtentHeightChange == 0 && e.ViewportHeightChange == 0) return;
        TryLoad(host, sv);
    }
}
