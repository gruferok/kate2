using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Shapes;

namespace Emo.Desktop.Controls;

/// <summary>
/// The mobile CircularProgressIndicator in Pink: a 3/4 arc that rotates.
/// The animation only exists while the spinner is visible — a collapsed
/// spinner with a running clock would keep the render loop awake for nothing.
/// </summary>
public sealed class Spinner : FrameworkElement
{
    private readonly Path _arc;
    private readonly RotateTransform _rotate = new();

    public static readonly DependencyProperty StrokeProperty = DependencyProperty.Register(
        nameof(Stroke), typeof(Brush), typeof(Spinner), new PropertyMetadata(Brushes.HotPink, (d, e) => ((Spinner)d)._arc.Stroke = (Brush)e.NewValue));

    public Spinner()
    {
        _arc = new Path
        {
            StrokeThickness = 3,
            StrokeStartLineCap = PenLineCap.Round,
            StrokeEndLineCap = PenLineCap.Round,
            Stroke = Stroke,
            RenderTransform = _rotate,
            RenderTransformOrigin = new Point(0.5, 0.5)
        };
        AddVisualChild(_arc);
        AddLogicalChild(_arc);
        Width = Height = 36;
        IsVisibleChanged += (_, _) => UpdateAnimation();
        Loaded += (_, _) => UpdateAnimation();
        Unloaded += (_, _) => _rotate.BeginAnimation(RotateTransform.AngleProperty, null);
    }

    public Brush Stroke { get => (Brush)GetValue(StrokeProperty); set => SetValue(StrokeProperty, value); }

    protected override int VisualChildrenCount => 1;
    protected override Visual GetVisualChild(int index) => _arc;

    protected override Size MeasureOverride(Size availableSize) => new(Width, Height);

    protected override Size ArrangeOverride(Size finalSize)
    {
        var s = Math.Min(finalSize.Width, finalSize.Height);
        var r = s / 2 - 2;
        var c = new Point(finalSize.Width / 2, finalSize.Height / 2);
        var start = new Point(c.X, c.Y - r);
        var end = new Point(c.X - r, c.Y);
        var fig = new PathFigure { StartPoint = start, IsClosed = false };
        fig.Segments.Add(new ArcSegment(end, new Size(r, r), 0, isLargeArc: true, SweepDirection.Clockwise, isStroked: true));
        var geo = new PathGeometry();
        geo.Figures.Add(fig);
        geo.Freeze();
        _arc.Data = geo;
        _arc.Arrange(new Rect(finalSize));
        return finalSize;
    }

    private void UpdateAnimation()
    {
        if (IsVisible && IsLoaded)
        {
            var anim = new DoubleAnimation(0, 360, TimeSpan.FromSeconds(0.9)) { RepeatBehavior = RepeatBehavior.Forever };
            // Half the display rate is plenty for a spinner and halves its cost.
            Timeline.SetDesiredFrameRate(anim, 30);
            _rotate.BeginAnimation(RotateTransform.AngleProperty, anim);
        }
        else
        {
            _rotate.BeginAnimation(RotateTransform.AngleProperty, null);
        }
    }
}
