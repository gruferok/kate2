using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace Emo.Desktop.Services;

/// <summary>
/// Two colours for the now-playing backdrop, approximating what the mobile
/// DynamicBackground takes from androidx Palette: the dominant colour and a
/// dark-vibrant one. Runs on a ~64px decode off the UI thread — a few thousand
/// pixels, well under a millisecond.
/// </summary>
public static class CoverPalette
{
    public static (Color Dominant, Color DarkVibrant) Extract(BitmapSource source)
    {
        var bmp = source.Format == PixelFormats.Bgra32 || source.Format == PixelFormats.Bgr32
            ? source
            : new FormatConvertedBitmap(source, PixelFormats.Bgra32, null, 0);
        var w = bmp.PixelWidth;
        var h = bmp.PixelHeight;
        var stride = w * 4;
        var px = new byte[stride * h];
        bmp.CopyPixels(px, stride, 0);

        // 4 bits per channel histogram: coarse enough that JPEG noise
        // collapses into one bucket, fine enough to keep hues apart.
        var counts = new int[4096];
        var sums = new long[4096 * 3];
        for (var i = 0; i < px.Length; i += 4)
        {
            int b = px[i], g = px[i + 1], r = px[i + 2];
            var key = ((r >> 4) << 8) | ((g >> 4) << 4) | (b >> 4);
            counts[key]++;
            sums[key * 3] += r;
            sums[key * 3 + 1] += g;
            sums[key * 3 + 2] += b;
        }

        int bestDominant = -1, bestVibrant = -1;
        double vibrantScore = 0;
        for (var k = 0; k < counts.Length; k++)
        {
            var n = counts[k];
            if (n == 0) continue;
            if (bestDominant < 0 || n > counts[bestDominant]) bestDominant = k;
            var (hue, sat, lum) = Hsl(Avg(sums, k, n));
            _ = hue;
            // Palette's dark-vibrant target: saturated, luminance around 0.26.
            if (lum is > 0.08 and < 0.45 && sat > 0.35)
            {
                var score = n * sat * (1 - Math.Abs(lum - 0.26) * 2);
                if (score > vibrantScore)
                {
                    vibrantScore = score;
                    bestVibrant = k;
                }
            }
        }
        if (bestDominant < 0) return (Colors.Black, Colors.Black);
        var dominant = Avg(sums, bestDominant, counts[bestDominant]);
        var dark = bestVibrant >= 0
            ? Avg(sums, bestVibrant, counts[bestVibrant])
            : Color.FromRgb((byte)(dominant.R * 0.35), (byte)(dominant.G * 0.35), (byte)(dominant.B * 0.35));
        return (dominant, dark);
    }

    private static Color Avg(long[] sums, int k, int n) =>
        Color.FromRgb((byte)(sums[k * 3] / n), (byte)(sums[k * 3 + 1] / n), (byte)(sums[k * 3 + 2] / n));

    private static (double H, double S, double L) Hsl(Color c)
    {
        double r = c.R / 255.0, g = c.G / 255.0, b = c.B / 255.0;
        var max = Math.Max(r, Math.Max(g, b));
        var min = Math.Min(r, Math.Min(g, b));
        var l = (max + min) / 2;
        if (max - min < 1e-6) return (0, 0, l);
        var d = max - min;
        var s = l > 0.5 ? d / (2 - max - min) : d / (max + min);
        return (0, s, l);
    }

    /// <summary>The DynamicBackground brush: accent@0.6 → darkVibrant@0.95 → black.</summary>
    public static LinearGradientBrush Backdrop(Color dominant, Color dark)
    {
        var brush = new LinearGradientBrush { StartPoint = new(0.5, 0), EndPoint = new(0.5, 1) };
        brush.GradientStops.Add(new GradientStop(Color.FromArgb(153, dominant.R, dominant.G, dominant.B), 0));
        brush.GradientStops.Add(new GradientStop(Color.FromArgb(242, dark.R, dark.G, dark.B), 0.55));
        brush.GradientStops.Add(new GradientStop(Colors.Black, 1));
        brush.Freeze();
        return brush;
    }
}
