using System.Windows.Input;
using Emo.Core.Sync;
using Emo.Desktop.Infrastructure;
using Emo.Desktop.Services;

namespace Emo.Desktop.ViewModels;

/// <summary>
/// "Устройства": LAN sync with the phone — discovery, pairing (PIN shown or
/// typed), the paired phone's now playing with remote controls, handoff both
/// ways and "Слушать вместе". State lives in <see cref="SyncService"/>, which
/// outlives this page (the shell navigates to a fresh instance every time).
/// </summary>
public sealed class DevicesViewModel : PageViewModel
{
    private string _manualAddress = "";

    public DevicesViewModel(MainViewModel main) : base(main)
    {
        Sync = SyncService.Start(main);
        Subtitle = "Синхронизация с телефоном по Wi‑Fi";

        PairCommand = new AsyncCommand(p => p is SyncDevice d ? Sync.PairAsync(d) : Task.CompletedTask);
        ReconnectCommand = new AsyncCommand(p => p is SyncDevice d ? Sync.ReconnectAsync(d) : Task.CompletedTask);
        ForgetCommand = new RelayCommand(p => { if (p is SyncDevice d) Sync.Forget(d); });
        PullHereCommand = new AsyncCommand(p => p is SyncDevice d ? Sync.PullHereAsync(d) : Task.CompletedTask);
        PushThereCommand = new AsyncCommand(p => p is SyncDevice d ? Sync.PushThereAsync(d) : Task.CompletedTask);
        // Transport buttons must stay clickable while a previous command is in
        // flight, so these are plain relay commands firing async sends.
        RemotePlayPauseCommand = new RelayCommand(p => { if (p is SyncDevice d) _ = Sync.SendCommandAsync(d, SyncActions.Toggle); });
        RemoteNextCommand = new RelayCommand(p => { if (p is SyncDevice d) _ = Sync.SendCommandAsync(d, SyncActions.Next); });
        RemotePrevCommand = new RelayCommand(p => { if (p is SyncDevice d) _ = Sync.SendCommandAsync(d, SyncActions.Prev); });
        ConnectManualCommand = new AsyncCommand(() => Sync.ConnectManualAsync(ManualAddress));
    }

    public override string Title => "Устройства";

    public SyncService Sync { get; }

    public string ManualAddress { get => _manualAddress; set => Set(ref _manualAddress, value ?? ""); }

    public string EmptyText => "Устройства не найдены.\nОткройте EMO на телефоне в той же сети Wi‑Fi — он появится здесь.";

    public string FirewallHint =>
        "Если Windows спросит о доступе к сети — разрешите EMO доступ в частных сетях. Иначе телефон не увидит компьютер. " +
        "Нужны порты UDP 47801 и TCP 47802.";

    public ICommand PairCommand { get; }
    public ICommand ReconnectCommand { get; }
    public ICommand ForgetCommand { get; }
    public ICommand PullHereCommand { get; }
    public ICommand PushThereCommand { get; }
    public ICommand RemotePlayPauseCommand { get; }
    public ICommand RemoteNextCommand { get; }
    public ICommand RemotePrevCommand { get; }
    public ICommand ConnectManualCommand { get; }

    /// <summary>From the view's Loaded/Unloaded: remote positions only tick while the page is on screen.</summary>
    public void SetVisible(bool visible) => Sync.UiVisible = visible;

    /// <summary>Seek on the remote device from the card's progress bar (0..1).</summary>
    public void SeekRemote(SyncDevice d, double fraction)
    {
        if (d.DurationMs <= 0) return;
        _ = Sync.SendCommandAsync(d, SyncActions.Seek, (long)(Math.Clamp(fraction, 0, 1) * d.DurationMs));
    }
}
