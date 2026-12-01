using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;

namespace Emo.Desktop.Infrastructure;

internal static class NativeMethods
{
    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int value, int size);

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    private static extern int SetCurrentProcessExplicitAppUserModelID(string appId);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool AllowSetForegroundWindow(int processId);

    private const int ASFW_ANY = -1;

    /// <summary>
    /// Called by a second instance right before it signals the first one.
    /// Windows' foreground lock only lets the process the user just launched
    /// take focus; without handing that right over, the first instance's
    /// Activate() merely flashes its taskbar button.
    /// </summary>
    public static void AllowAnyProcessToTakeForeground()
    {
        try { AllowSetForegroundWindow(ASFW_ANY); }
        catch (Exception) { /* best effort: worst case the taskbar button flashes */ }
    }

    /// <summary>
    /// Dark native title bar so the standard (snap/resize-correct) window chrome
    /// matches the theme. Attribute 20 is Win10 20H1+; 19 is the pre-release id
    /// 1809–1909 used. Failure just leaves the light title bar.
    /// </summary>
    public static void UseDarkTitleBar(Window window)
    {
        try
        {
            var hwnd = new WindowInteropHelper(window).EnsureHandle();
            var on = 1;
            if (DwmSetWindowAttribute(hwnd, 20, ref on, sizeof(int)) != 0)
                DwmSetWindowAttribute(hwnd, 19, ref on, sizeof(int));
        }
        catch (Exception)
        {
            // Cosmetic only.
        }
    }

    /// <summary>Stable identity for taskbar grouping and the media overlay.</summary>
    public static void SetAppId(string id)
    {
        try { SetCurrentProcessExplicitAppUserModelID(id); }
        catch (Exception) { /* cosmetic */ }
    }
}
