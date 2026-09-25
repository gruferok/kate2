using System.Windows.Input;
using Emo.Desktop.Infrastructure;

namespace Emo.Desktop.ViewModels;

/// <summary>
/// The full-screen player (mobile MusicPlayerScreen) as a pushed page, so the
/// shell's ContentControl picks <c>Views/NowPlayingView</c> through the same
/// implicit DataTemplate mechanism as every other page. All state it shows
/// lives on <see cref="MainViewModel"/>; this class is only a navigation token.
/// </summary>
public sealed class NowPlayingPage : PageViewModel
{
    public NowPlayingPage(MainViewModel main) : base(main) { }

    public override string Title => "Сейчас играет";

    /// <summary>
    /// Mini-player / cover click: opens the player, or closes it when it is
    /// already the current page (the same tap toggles, like the mobile sheet).
    /// </summary>
    public static ICommand ToggleCommand { get; } = new RelayCommand(() =>
    {
        var main = MainViewModel.Instance;
        if (main == null) return;
        if (main.CurrentPage is NowPlayingPage)
        {
            if (main.CanGoBack) main.GoBackCommand.Execute(null);
            else main.NavigateRoot(main.Section == NavSection.None ? NavSection.Library : main.Section);
            return;
        }
        if (!main.HasTrack) return;
        // The player has its own queue panel; leaving the shell drawer open
        // would show two queues side by side.
        main.QueueOpen = false;
        main.Navigate(new NowPlayingPage(main));
    });
}
