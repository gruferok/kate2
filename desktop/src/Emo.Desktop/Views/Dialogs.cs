using System.IO;
using System.Text.Json;
using System.Windows;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.Wpf;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using Emo.Core.Models;
using Emo.Core.Util;
using Emo.Desktop.Services;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop;

/// <summary>
/// Modal sheets in the mobile bottom-sheet style (Surface, 16px rows, Border
/// dividers), built in code so there's one small class instead of five XAML
/// windows. All run on the UI thread.
/// </summary>
public static class Dialogs
{
    public const string NewPlaylistId = "__new__";

    private static Brush Res(string key) => (Brush)Application.Current.FindResource(key);

    private static Window CreateSheet(string title, UIElement body, double width = 420)
    {
        var owner = Application.Current.MainWindow;
        var root = new Border
        {
            Background = Res("SurfaceBrush"),
            BorderBrush = Res("BorderBrush"),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(12)
        };
        var stack = new DockPanel();
        var header = new TextBlock
        {
            Text = title,
            FontSize = 16,
            FontWeight = FontWeights.SemiBold,
            Foreground = Res("WhiteBrush"),
            Margin = new Thickness(16, 14, 16, 12)
        };
        DockPanel.SetDock(header, Dock.Top);
        stack.Children.Add(header);
        var divider = new Border { Height = 1, Background = Res("BorderBrush") };
        DockPanel.SetDock(divider, Dock.Top);
        stack.Children.Add(divider);
        stack.Children.Add(body);
        root.Child = stack;
        var w = new Window
        {
            Owner = owner != null && owner.IsVisible ? owner : null,
            WindowStyle = WindowStyle.None,
            ResizeMode = ResizeMode.NoResize,
            AllowsTransparency = true,
            Background = Brushes.Transparent,
            ShowInTaskbar = false,
            SizeToContent = SizeToContent.Height,
            Width = width,
            WindowStartupLocation = owner != null && owner.IsVisible ? WindowStartupLocation.CenterOwner : WindowStartupLocation.CenterScreen,
            Content = root,
            FontFamily = (FontFamily)Application.Current.FindResource("UiFont"),
            Foreground = Res("WhiteBrush")
        };
        w.PreviewKeyDown += (_, e) =>
        {
            if (e.Key == Key.Escape) w.Close();
        };
        root.MouseLeftButtonDown += (_, e) =>
        {
            if (e.ButtonState == MouseButtonState.Pressed && e.OriginalSource is Border or TextBlock) w.DragMove();
        };
        return w;
    }

    private static StackPanel Buttons(params Button[] buttons)
    {
        var p = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(12, 4, 12, 12) };
        foreach (var b in buttons) p.Children.Add(b);
        return p;
    }

    private static Button TextButton(string text, bool gray, Action onClick)
    {
        var b = new Button
        {
            Content = text,
            Style = (Style)Application.Current.FindResource("TextButton"),
            Foreground = gray ? Res("GrayBrush") : Res("BlushBrush"),
            Margin = new Thickness(4, 0, 0, 0)
        };
        b.Click += (_, _) => onClick();
        return b;
    }

    /// <summary>One row: optional cover/avatar tile, title, subtitle.</summary>
    private static Button Row(string title, string? subtitle, ICoverSource? cover, bool round, string glyph, Action onClick)
    {
        var grid = new Grid();
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(44) });
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(12) });
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        var radius = new CornerRadius(round ? 22 : 6);
        grid.Children.Add(new Border { Width = 44, Height = 44, CornerRadius = radius, Background = Res("LayerBrush") });
        grid.Children.Add(new TextBlock
        {
            Text = glyph,
            FontFamily = (FontFamily)Application.Current.FindResource("IconFont"),
            FontSize = 18,
            Foreground = Res(round ? "GrayBrush" : "PinkBrush"),
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center
        });
        if (cover != null)
        {
            var img = new Border { Width = 44, Height = 44, CornerRadius = radius };
            Cover.SetSize(img, 44);
            Cover.SetSource(img, cover);
            grid.Children.Add(img);
        }
        var text = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
        Grid.SetColumn(text, 2);
        text.Children.Add(new TextBlock { Text = title, FontSize = 15, Foreground = Res("WhiteBrush"), TextTrimming = TextTrimming.CharacterEllipsis });
        if (!string.IsNullOrEmpty(subtitle))
            text.Children.Add(new TextBlock { Text = subtitle, FontSize = 12, Foreground = Res("GrayBrush"), TextTrimming = TextTrimming.CharacterEllipsis });
        grid.Children.Add(text);
        var b = new Button { Content = grid, Style = (Style)Application.Current.FindResource("RowButton"), Padding = new Thickness(16, 8, 16, 8) };
        b.Click += (_, _) => onClick();
        return b;
    }

    private static T? Pick<T>(string title, IEnumerable<(string Title, string? Sub, ICoverSource? Cover, bool Round, string Glyph, T Value)> items) where T : class
    {
        T? result = null;
        var list = new StackPanel();
        var scroll = new ScrollViewer { Content = list, MaxHeight = 480, VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
        var body = new DockPanel();
        Window? w = null;
        foreach (var it in items)
        {
            var value = it.Value;
            list.Children.Add(Row(it.Title, it.Sub, it.Cover, it.Round, it.Glyph, () =>
            {
                result = value;
                w?.Close();
            }));
        }
        var buttons = Buttons(TextButton("Отмена", gray: true, () => w?.Close()));
        DockPanel.SetDock(buttons, Dock.Bottom);
        body.Children.Add(buttons);
        body.Children.Add(scroll);
        w = CreateSheet(title, body);
        w.ShowDialog();
        return result;
    }

    public static Playlist? PickPlaylist(IReadOnlyList<Playlist> playlists)
    {
        var items = new List<(string, string?, ICoverSource?, bool, string, Playlist)>
        {
            ("Новый плейлист", "Создать в вашем VK", null, false, "", new Playlist(NewPlaylistId, "", "", null, null, 0))
        };
        items.AddRange(playlists.Select(p => (p.Title, (string?)PlaylistRow.TrackCountText(p.TrackCount), (ICoverSource?)new PlaylistRow(p), false, "", p)));
        return Pick("Добавить в плейлист", items);
    }

    public static VkArtist? PickArtist(IReadOnlyList<VkArtist> artists) =>
        Pick("Выберите исполнителя", artists.Select(a => (a.Name, (string?)null, (ICoverSource?)new ArtistRow(a), true, "", a)));

    public static bool Confirm(string title, string text, string okText)
    {
        var ok = false;
        Window? w = null;
        var body = new StackPanel();
        body.Children.Add(new TextBlock
        {
            Text = text,
            FontSize = 14,
            Foreground = Res("GrayBrush"),
            TextWrapping = TextWrapping.Wrap,
            Margin = new Thickness(16, 12, 16, 8)
        });
        body.Children.Add(Buttons(
            TextButton("Отмена", gray: true, () => w?.Close()),
            TextButton(okText, gray: false, () => { ok = true; w?.Close(); })));
        w = CreateSheet(title, body, 380);
        w.ShowDialog();
        return ok;
    }

    public static string? Prompt(string title, string hint, string okText)
    {
        string? result = null;
        Window? w = null;
        var box = new TextBox { Tag = hint, Margin = new Thickness(16, 14, 16, 8) };
        var body = new StackPanel();
        body.Children.Add(box);
        void Accept()
        {
            if (string.IsNullOrWhiteSpace(box.Text)) return;
            result = box.Text.Trim();
            w?.Close();
        }
        box.KeyDown += (_, e) =>
        {
            if (e.Key == Key.Enter) Accept();
        };
        body.Children.Add(Buttons(TextButton("Отмена", gray: true, () => w?.Close()), TextButton(okText, gray: false, Accept)));
        w = CreateSheet(title, body, 400);
        w.Loaded += (_, _) => box.Focus();
        w.ShowDialog();
        return result;
    }

    /// <summary>Captcha for an API call (error 14): image + answer; null = give up.</summary>
    public static async Task<string?> Captcha(string imgUrl, AppServices services)
    {
        string? result = null;
        Window? w = null;
        var image = new Image { Height = 70, Stretch = Stretch.Uniform };
        var imageHost = new Border
        {
            Background = Brushes.White,
            CornerRadius = new CornerRadius(8),
            Padding = new Thickness(8),
            Margin = new Thickness(16, 14, 16, 8),
            Child = image
        };
        var box = new TextBox { Tag = "Что на картинке", Margin = new Thickness(16, 4, 16, 8) };
        void Accept()
        {
            if (string.IsNullOrWhiteSpace(box.Text)) return;
            result = box.Text.Trim();
            w?.Close();
        }
        box.KeyDown += (_, e) =>
        {
            if (e.Key == Key.Enter) Accept();
        };
        var body = new StackPanel();
        body.Children.Add(imageHost);
        body.Children.Add(box);
        body.Children.Add(Buttons(TextButton("Отмена", gray: true, () => w?.Close()), TextButton("Продолжить", gray: false, Accept)));
        w = CreateSheet("VK хочет убедиться, что вы — человек", body, 400);
        w.Loaded += async (_, _) =>
        {
            box.Focus();
            image.Source = await LoginViewModel.LoadCaptchaAsync(MainViewModel.Instance, imgUrl);
        };
        await Task.Yield();
        w.ShowDialog();
        return result;
    }

    /// <summary>
    /// Interactive `id.vk.com/not_robot_captcha` WebView2 dialog returning
    /// VK's `success_token` (or null on cancel / missing WebView2 runtime).
    /// </summary>
    public static async Task<string?> WebCaptchaAsync(string redirectUri, AppServices services)
    {
        if (string.IsNullOrWhiteSpace(redirectUri)) return null;

        string? result = null;
        Window? w = null;
        var host = new Border
        {
            Height = 520,
            Background = Brushes.White,
            Margin = new Thickness(0)
        };
        var statusText = new TextBlock
        {
            Text = "Загрузка проверки VK ID…",
            Foreground = Brushes.Gray,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center
        };
        host.Child = statusText;

        var body = new DockPanel();
        var buttons = Buttons(TextButton("Отмена", gray: true, () => w?.Close()));
        DockPanel.SetDock(buttons, Dock.Bottom);
        body.Children.Add(buttons);
        body.Children.Add(host);

        w = CreateSheet("Проверка VK ID", body, 460);
        WebView2? webView = null;

        static string? ExtractTokenFromQuery(string? uri)
        {
            if (string.IsNullOrWhiteSpace(uri) || !Uri.TryCreate(uri, UriKind.Absolute, out var u))
                return null;
            var query = u.Query;
            if (string.IsNullOrEmpty(query) || query.Length < 2) return null;
            foreach (var part in query[1..].Split('&', StringSplitOptions.RemoveEmptyEntries))
            {
                var eq = part.IndexOf('=');
                if (eq <= 0) continue;
                var key = Uri.UnescapeDataString(part[..eq]);
                if (key == "success_token")
                    return Uri.UnescapeDataString(part[(eq + 1)..]);
            }
            return null;
        }

        static string? ExtractTokenFromBridgeJson(string json)
        {
            if (string.IsNullOrWhiteSpace(json)) return null;
            try
            {
                using var doc = JsonDocument.Parse(json);
                if (doc.RootElement.ValueKind == JsonValueKind.Object &&
                    doc.RootElement.TryGetProperty("token", out var tok) &&
                    tok.ValueKind == JsonValueKind.String)
                {
                    return tok.GetString();
                }
            }
            catch (JsonException)
            {
            }
            return null;
        }

        w.Loaded += async (_, _) =>
        {
            try
            {
                webView = new WebView2();
                host.Child = webView;
                var userDataDir = Path.Combine(services.Paths.DataDir, "webview2");
                var env = await CoreWebView2Environment.CreateAsync(null, userDataDir);
                await webView.EnsureCoreWebView2Async(env);
                var core = webView.CoreWebView2;
                core.Settings.UserAgent = services.Device.UserAgent;
                core.Settings.IsStatusBarEnabled = false;
                core.Settings.AreDefaultContextMenusEnabled = false;

                await core.AddScriptToExecuteOnDocumentCreatedAsync(@"
                    (function() {
                        if (window.AndroidBridge) return;
                        window.AndroidBridge = {
                            VKCaptchaGetResult: function(payload) {
                                try {
                                    var raw = typeof payload === 'string' ? payload : JSON.stringify(payload || {});
                                    window.chrome.webview.postMessage('result:' + raw);
                                } catch (e) {}
                            },
                            VKCaptchaCloseCaptcha: function(payload) {
                                try {
                                    var raw = typeof payload === 'string' ? payload : JSON.stringify(payload || {});
                                    window.chrome.webview.postMessage('close:' + raw);
                                } catch (e) {}
                            }
                        };
                    })();
                ");

                core.WebMessageReceived += (_, args) =>
                {
                    var msg = args.TryGetWebMessageAsString();
                    if (string.IsNullOrEmpty(msg)) return;
                    if (msg.StartsWith("result:", StringComparison.Ordinal))
                    {
                        var tok = ExtractTokenFromBridgeJson(msg["result:".Length..]);
                        if (!string.IsNullOrWhiteSpace(tok))
                        {
                            result = tok;
                            w.Close();
                        }
                    }
                    else if (msg.StartsWith("close:", StringComparison.Ordinal))
                    {
                        var tok = ExtractTokenFromBridgeJson(msg["close:".Length..]);
                        if (!string.IsNullOrWhiteSpace(tok)) result = tok;
                        w.Close();
                    }
                };

                core.NavigationStarting += (_, args) =>
                {
                    var tok = ExtractTokenFromQuery(args.Uri);
                    if (!string.IsNullOrWhiteSpace(tok))
                    {
                        args.Cancel = true;
                        result = tok;
                        w.Close();
                    }
                };

                core.Navigate(redirectUri);
            }
            catch (Exception ex)
            {
                services.Log.W("WebCaptcha", $"WebView2 failed: {ex.GetType().Name}");
                w.Close();
            }
        };

        w.Closed += (_, _) =>
        {
            try
            {
                webView?.Dispose();
                webView = null;
            }
            catch (Exception)
            {
            }
        };

        await Task.Yield();
        w.ShowDialog();
        return result;
    }

}
