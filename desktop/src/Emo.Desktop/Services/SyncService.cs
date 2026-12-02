using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Text.Json;
using System.Windows;
using System.Windows.Threading;
using Emo.Core.Models;
using Emo.Core.Sync;
using Emo.Core.Util;
using Emo.Desktop.Infrastructure;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop.Services;

/// <summary>
/// PC side of phone&lt;-&gt;PC LAN playback sync (docs/lan-sync-protocol.md v1):
/// UDP discovery, TCP sessions, pairing, now-playing push, remote commands,
/// handoff and "Слушать вместе". One per process; all mutable state lives on
/// the UI thread (network loops only read sockets and post to the dispatcher).
/// Never sends VK tokens, stream URLs or file paths — only VK track ids and
/// display metadata.
/// </summary>
public sealed class SyncService : ObservableObject, IDisposable
{
    private const string Tag = "Sync";

    public static SyncService? Instance { get; private set; }

    /// <summary>Idempotent. Call once after the main view model is initialised so the phone can find the PC right away.</summary>
    public static SyncService Start(MainViewModel main)
    {
        if (Instance != null) return Instance;
        var s = new SyncService(main);
        Instance = s;
        s.StartNetworking();
        return s;
    }

    private readonly MainViewModel _main;
    private readonly PlayerService _player;
    private readonly List<SyncConnection> _conns = new();
    private readonly Dictionary<string, SyncDevice> _byId = new(StringComparer.Ordinal);
    private readonly CancellationTokenSource _cts = new();
    private readonly object _nicGate = new();
    private List<(UdpClient Client, IPAddress Broadcast)> _nicSockets = new();
    private volatile bool _nicDirty = true;
    private long _nicRefreshedAt;
    private UdpClient? _udp;
    private TcpListener? _listener;
    private volatile bool _hasWork;
    private bool _disposed;

    // Local now-playing push bookkeeping.
    private bool _changeQueued;
    private long _lastPushAt;
    private long _lastPushPos;
    private bool _lastPushPlaying;
    private string? _lastPushTrack;

    // Follow mode (we are the follower).
    private string? _followingId;
    private FollowSync? _follow;
    private bool _localBlockedShown;

    // Seek to apply once a remotely requested track actually opens.
    private sealed record PendingStart(string TrackId, long StartMs, long CreatedAt, bool Live, bool Play);
    private PendingStart? _pendingStart;

    private SyncPrompt? _prompt;
    private string _listenStatus = "";
    private bool _uiVisible;
    private readonly ExitEventHandler _exitHandler;
    private readonly NetworkAddressChangedEventHandler _netChangeHandler;

    private SyncService(MainViewModel main)
    {
        _main = main;
        _player = main.Services.Player;
        Dispatcher = Application.Current?.Dispatcher ?? Dispatcher.CurrentDispatcher;
        Log = main.Services.Log;
        Store = new SyncDeviceStore(main.Services.Paths.DataDir, Log);
        MyId = Store.DeviceId;
        MyName = SyncLogic.TrimName(Environment.MachineName);
        AppVersion = Assembly.GetExecutingAssembly().GetName().Version?.ToString(3) ?? "0.1.0";

        foreach (var p in Store.All())
        {
            var d = GetOrAdd(p.DeviceId, p.Name, p.Platform);
            d.IsPaired = true;
            d.Address = p.LastHost;
            d.Port = p.LastPort > 0 ? p.LastPort : SyncProtocol.TcpPort;
        }
        RecomputeWork();

        _exitHandler = (_, _) => Dispose();
        _netChangeHandler = (_, _) => _nicDirty = true;
        _main.PropertyChanged += OnMainPropertyChanged;
        _main.Queue.Changed += ScheduleChange;
        _player.StateChanged += OnLocalPlayerState;
        _player.Opened += OnPlayerOpened;
        if (Application.Current != null) Application.Current.Exit += _exitHandler;
        NetworkChange.NetworkAddressChanged += _netChangeHandler;
    }

    internal Dispatcher Dispatcher { get; }
    internal ILog Log { get; }
    internal SyncDeviceStore Store { get; }
    internal string MyId { get; }
    public string MyName { get; }
    internal string AppVersion { get; }
    public int ListenPort { get; private set; }

    /// <summary>Discovered and paired devices, UI thread only.</summary>
    public ObservableCollection<SyncDevice> Devices { get; } = new();

    public bool HasDevices => Devices.Count > 0;

    /// <summary>Current pairing dialog (code shown or code entry), null when none.</summary>
    public SyncPrompt? Prompt
    {
        get => _prompt;
        private set
        {
            if (Set(ref _prompt, value)) RecomputeWork();
        }
    }

    /// <summary>"Видно в сети…" / an error when the ports could not be opened.</summary>
    public string ListenStatus { get => _listenStatus; private set => Set(ref _listenStatus, value); }

    /// <summary>The devices page is on screen: refresh remote positions once a second.</summary>
    public bool UiVisible
    {
        get => _uiVisible;
        set
        {
            if (Set(ref _uiVisible, value)) RecomputeWork();
        }
    }

    public string? FollowingId => _followingId;

    // ── Networking lifecycle ──────────────────────────────────────────────

    private void StartNetworking()
    {
        var problems = new List<string>();
        try
        {
            _listener = new TcpListener(IPAddress.Any, SyncProtocol.TcpPort);
            _listener.Start();
        }
        catch (SocketException)
        {
            // Port taken: any ephemeral port works, it is announced in the beacon.
            try
            {
                _listener = new TcpListener(IPAddress.Any, 0);
                _listener.Start();
            }
            catch (Exception e)
            {
                _listener = null;
                problems.Add("TCP");
                Log.W(Tag, $"tcp listen failed: {e.GetType().Name}");
            }
        }
        ListenPort = _listener != null ? ((IPEndPoint)_listener.LocalEndpoint).Port : 0;

        try
        {
            var udp = new UdpClient(AddressFamily.InterNetwork);
            udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            udp.EnableBroadcast = true;
            udp.Client.Bind(new IPEndPoint(IPAddress.Any, SyncProtocol.DiscoveryPort));
            _udp = udp;
        }
        catch (Exception e)
        {
            _udp = null;
            problems.Add("UDP");
            Log.W(Tag, $"udp bind failed: {e.GetType().Name}");
        }

        ListenStatus = problems.Count == 0
            ? $"Видно в сети как «{MyName}» · порт {ListenPort}"
            : "Не удалось открыть сетевой порт (" + string.Join(", ", problems) + ") — поиск устройств может не работать";

        var ct = _cts.Token;
        if (_listener != null) _ = Task.Run(() => AcceptLoopAsync(ct));
        if (_udp != null) _ = Task.Run(() => ReceiveBeaconsAsync(ct));
        _ = Task.Run(() => BeaconLoopAsync(ct));
        _ = Task.Run(() => TickLoopAsync(ct));
        Log.I(Tag, $"sync started tcp={ListenPort} udp={(_udp != null)}");
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _main.PropertyChanged -= OnMainPropertyChanged;
        _main.Queue.Changed -= ScheduleChange;
        _player.StateChanged -= OnLocalPlayerState;
        _player.Opened -= OnPlayerOpened;
        if (Application.Current != null) Application.Current.Exit -= _exitHandler;
        NetworkChange.NetworkAddressChanged -= _netChangeHandler;
        try
        {
            foreach (var c in _conns.ToList()) c.Close(null, sendBye: true);
            _cts.Cancel();
            _listener?.Stop();
            _udp?.Dispose();
            lock (_nicGate)
            {
                foreach (var (client, _) in _nicSockets) client.Dispose();
                _nicSockets.Clear();
            }
        }
        catch (Exception)
        {
            // Shutting down: nothing useful to do with a socket error here.
        }
    }

    private void RecomputeWork() => _hasWork = _conns.Count > 0 || Devices.Count > 0 || _prompt != null || _uiVisible;

    private async Task TickLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                await Task.Delay(500, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return;
            }
            // Idle (nothing discovered, no sessions): never wake the UI thread.
            if (!_hasWork) continue;
            await Dispatcher.InvokeAsync(Tick, DispatcherPriority.Background);
        }
    }

    // ── Discovery (section 2) ─────────────────────────────────────────────

    private byte[] BeaconBytes(bool probe) => Encoding.UTF8.GetBytes(SyncCodec.Serialize(new BeaconMsg
    {
        DeviceId = MyId,
        Name = MyName,
        TcpPort = ListenPort > 0 ? ListenPort : SyncProtocol.TcpPort,
        Probe = probe
    }));

    private async Task BeaconLoopAsync(CancellationToken ct)
    {
        SendBeacons(probe: true);
        while (!ct.IsCancellationRequested)
        {
            try
            {
                await Task.Delay(SyncProtocol.BeaconIntervalMs, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return;
            }
            SendBeacons(probe: false);
        }
    }

    /// <summary>
    /// 255.255.255.255 leaves through one interface only on Windows, so each
    /// real IPv4 NIC gets its own socket bound to its address, sending both the
    /// limited and the directed subnet broadcast.
    /// </summary>
    private void SendBeacons(bool probe)
    {
        var bytes = BeaconBytes(probe);
        var now = Environment.TickCount64;
        List<(UdpClient Client, IPAddress Broadcast)> sockets;
        lock (_nicGate)
        {
            if (_nicDirty || now - _nicRefreshedAt > 30_000) RefreshNicSockets(now);
            sockets = _nicSockets;
        }
        var limited = new IPEndPoint(IPAddress.Broadcast, SyncProtocol.DiscoveryPort);
        if (sockets.Count == 0 && _udp != null)
        {
            TrySend(_udp, bytes, limited);
            return;
        }
        foreach (var (client, bcast) in sockets)
        {
            TrySend(client, bytes, limited);
            TrySend(client, bytes, new IPEndPoint(bcast, SyncProtocol.DiscoveryPort));
        }
    }

    private void TrySend(UdpClient client, byte[] bytes, IPEndPoint to)
    {
        try
        {
            client.Send(bytes, bytes.Length, to);
        }
        catch (Exception e) when (e is SocketException or ObjectDisposedException)
        {
            _nicDirty = true;
        }
    }

    private void RefreshNicSockets(long now)
    {
        foreach (var (client, _) in _nicSockets) client.Dispose();
        var list = new List<(UdpClient, IPAddress)>();
        foreach (var (ip, bcast) in UsableIPv4Interfaces())
        {
            try
            {
                var c = new UdpClient(new IPEndPoint(ip, 0)) { EnableBroadcast = true };
                list.Add((c, bcast));
            }
            catch (SocketException)
            {
            }
        }
        _nicSockets = list;
        _nicDirty = false;
        _nicRefreshedAt = now;
    }

    private static readonly string[] VirtualHints =
    {
        "virtual", "hyper-v", "vmware", "virtualbox", "vbox", "vethernet", "wsl", "docker", "tap-", "tap ", "tunnel",
        "vpn", "npcap", "loopback", "bluetooth", "zerotier", "tailscale", "wireguard", "hamachi", "teredo", "isatap"
    };

    private static IEnumerable<(IPAddress Ip, IPAddress Broadcast)> UsableIPv4Interfaces()
    {
        NetworkInterface[] nics;
        try
        {
            nics = NetworkInterface.GetAllNetworkInterfaces();
        }
        catch (NetworkInformationException)
        {
            yield break;
        }
        foreach (var nic in nics)
        {
            if (nic.OperationalStatus != OperationalStatus.Up) continue;
            if (nic.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel or NetworkInterfaceType.Ppp) continue;
            var label = (nic.Name + " " + nic.Description).ToLowerInvariant();
            if (VirtualHints.Any(label.Contains)) continue;
            IPInterfaceProperties props;
            try
            {
                props = nic.GetIPProperties();
            }
            catch (NetworkInformationException)
            {
                continue;
            }
            foreach (var ua in props.UnicastAddresses)
            {
                if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                var ip = ua.Address.GetAddressBytes();
                if (ip[0] == 169 && ip[1] == 254) continue; // link-local: no DHCP, not a home LAN
                if (IPAddress.IsLoopback(ua.Address)) continue;
                var mask = ua.IPv4Mask?.GetAddressBytes();
                if (mask == null || mask.Length != 4) continue;
                var b = new byte[4];
                for (var i = 0; i < 4; i++) b[i] = (byte)(ip[i] | ~mask[i]);
                yield return (ua.Address, new IPAddress(b));
            }
        }
    }

    private async Task ReceiveBeaconsAsync(CancellationToken ct)
    {
        var udp = _udp!;
        while (!ct.IsCancellationRequested)
        {
            UdpReceiveResult r;
            try
            {
                r = await udp.ReceiveAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return;
            }
            catch (ObjectDisposedException)
            {
                return;
            }
            catch (SocketException)
            {
                // ICMP port-unreachable from a unicast probe reply surfaces here on Windows.
                continue;
            }
            if (r.Buffer.Length > SyncProtocol.MaxDatagramBytes) continue;
            BeaconMsg? b;
            try
            {
                var text = Encoding.UTF8.GetString(r.Buffer);
                if (!SyncCodec.TryParseObject(text, out var obj) || SyncCodec.TypeOf(obj) != SyncTypes.Beacon) continue;
                b = SyncCodec.To<BeaconMsg>(obj);
            }
            catch (Exception)
            {
                continue;
            }
            if (b == null || b.App != SyncProtocol.App || b.V != SyncProtocol.Version) continue;
            if (!SyncCrypto.IsDeviceId(b.DeviceId) || b.DeviceId == MyId) continue;
            var from = r.RemoteEndPoint.Address;
            if (from.IsIPv4MappedToIPv6) from = from.MapToIPv4();
            if (b.Probe)
            {
                // Unicast answer so the prober sees us without waiting 3 s.
                try
                {
                    var bytes = BeaconBytes(false);
                    await udp.SendAsync(bytes, bytes.Length, new IPEndPoint(from, SyncProtocol.DiscoveryPort)).ConfigureAwait(false);
                }
                catch (Exception e) when (e is SocketException or ObjectDisposedException)
                {
                }
            }
            var beacon = b;
            _ = Dispatcher.InvokeAsync(() => OnBeacon(beacon, from));
        }
    }

    private void OnBeacon(BeaconMsg b, IPAddress from)
    {
        var d = GetOrAdd(b.DeviceId, b.Name, b.Platform);
        d.Name = SyncLogic.TrimName(b.Name);
        d.Platform = b.Platform;
        d.Address = from.ToString();
        d.Port = b.TcpPort is > 0 and < 65536 ? b.TcpPort : SyncProtocol.TcpPort;
        d.LastSeen = SyncClock.NowMs;
        d.IsOnline = true;
        if (d.IsPaired)
        {
            Store.Touch(d.DeviceId, d.Name, d.Address, d.Port);
            MaybeAutoConnect(d);
        }
    }

    private void MaybeAutoConnect(SyncDevice d)
    {
        if (_disposed || d.IsConnected || d.IsConnecting || d.Address == null) return;
        if (_conns.Any(c => !c.IsClosed && (c.PeerId == d.DeviceId || c.TargetId == d.DeviceId))) return;
        var now = SyncClock.NowMs;
        if (now < d.NextAttemptAt) return;
        d.NextAttemptAt = now + 10_000;
        d.IsConnecting = true;
        // Random 0–1500 ms so two devices don't dial each other at the same instant (3.2).
        var delay = Random.Shared.Next(SyncProtocol.AutoConnectMaxDelayMs + 1);
        _ = Task.Delay(delay).ContinueWith(_ => Dispatcher.InvokeAsync(async () =>
        {
            if (d.IsConnected || _conns.Any(c => !c.IsClosed && c.PeerId == d.DeviceId))
            {
                d.IsConnecting = false;
                return;
            }
            await ConnectAsync(d.Address!, d.Port, d.DeviceId, pair: false, manual: false);
        }), TaskScheduler.Default);
    }

    // ── TCP ───────────────────────────────────────────────────────────────

    private async Task AcceptLoopAsync(CancellationToken ct)
    {
        var listener = _listener!;
        while (!ct.IsCancellationRequested)
        {
            TcpClient tcp;
            try
            {
                tcp = await listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return;
            }
            catch (ObjectDisposedException)
            {
                return;
            }
            catch (SocketException)
            {
                continue;
            }
            _ = Dispatcher.InvokeAsync(() =>
            {
                if (_disposed || _conns.Count(c => !c.IsReady && !c.IsClosed) >= SyncProtocol.MaxUnauthConnections)
                {
                    tcp.Close();
                    return;
                }
                var conn = new SyncConnection(this, tcp, isClient: false, targetId: null, pair: false);
                _conns.Add(conn);
                RecomputeWork();
                conn.Start();
            });
        }
    }

    private async Task<SyncConnection?> ConnectAsync(string host, int port, string? targetId, bool? pair, bool manual)
    {
        var device = targetId != null && _byId.TryGetValue(targetId, out var dv) ? dv : null;
        if (device != null) device.IsConnecting = true;
        var tcp = new TcpClient();
        try
        {
            using var timeout = new CancellationTokenSource(5_000);
            await tcp.ConnectAsync(host, port, timeout.Token);
        }
        catch (Exception e)
        {
            tcp.Dispose();
            Log.I(Tag, $"connect failed: {e.GetType().Name}");
            if (device != null)
            {
                device.IsConnecting = false;
                device.NextAttemptAt = SyncClock.NowMs + 10_000;
            }
            if (manual) _main.Toast($"Не удалось подключиться к {host}:{port}");
            return null;
        }
        if (_disposed)
        {
            tcp.Dispose();
            return null;
        }
        var conn = new SyncConnection(this, tcp, isClient: true, targetId, pair);
        _conns.Add(conn);
        RecomputeWork();
        conn.Start();
        return conn;
    }

    internal void OnHello(SyncConnection c)
    {
        var h = c.PeerHello!;
        var d = GetOrAdd(h.DeviceId, h.Name, h.Platform);
        d.Name = SyncLogic.TrimName(h.Name);
        d.Platform = h.Platform;
        if (c.IsClient && c.Remote != null)
        {
            d.Address ??= c.Remote.Address.ToString();
        }
    }

    internal void OnReady(SyncConnection c)
    {
        var peer = c.PeerId!;
        // 3.2: at most one ready connection per peer; smaller client id wins, ties keep the older one.
        var other = _conns.FirstOrDefault(o => o != c && o.IsReady && !o.IsClosed && o.PeerId == peer);
        if (other != null)
        {
            var cmp = string.CompareOrdinal(c.ClientDeviceId, other.ClientDeviceId);
            var loser = cmp < 0 ? other : c;
            loser.Close(SyncErrors.DuplicateConnection);
            if (loser == c) return;
        }
        var d = GetOrAdd(peer, c.PeerName, c.PeerHello!.Platform);
        d.IsConnecting = false;
        d.IsConnected = true;
        d.IsOnline = true;
        d.LastSeen = SyncClock.NowMs;
        if (c.IsClient && c.Remote != null) Store.Touch(peer, c.PeerName, c.Remote.Address.ToString(), c.Remote.Port);
        else Store.Touch(peer, c.PeerName, null, 0);
        Log.I(Tag, $"ready peer={peer[..8]} client={c.IsClient}");

        c.Send(new SubscribeMsg { On = true });
        c.NextPingAt = SyncClock.NowMs + SyncProtocol.PingIdleIntervalMs;
        _ = PingBurstAsync(c);
    }

    private async Task PingBurstAsync(SyncConnection c)
    {
        for (var i = 0; i < SyncProtocol.PingBurstCount && c.IsReady; i++)
        {
            c.Send(new PingMsg { T0 = SyncClock.NowMs });
            await Task.Delay(SyncProtocol.PingBurstSpacingMs);
        }
    }

    internal void OnClosed(SyncConnection c)
    {
        _conns.Remove(c);
        RecomputeWork();
        if (Prompt?.Connection == c) Prompt = null;
        var peer = c.PeerId ?? c.TargetId;
        if (peer == null || !_byId.TryGetValue(peer, out var d)) return;
        var still = _conns.FirstOrDefault(o => o.IsReady && o.PeerId == peer);
        d.IsConnecting = _conns.Any(o => !o.IsClosed && !o.IsReady && (o.PeerId == peer || o.TargetId == peer));
        if (still != null) return;
        var wasConnected = d.IsConnected;
        d.IsConnected = false;
        d.FollowsUs = false;
        d.SetRemoteState(null, 0, 0);
        d.NextAttemptAt = SyncClock.NowMs + 5_000;
        if (_followingId == peer)
        {
            EndFollow(sendOff: false);
            _main.Toast("Совместное прослушивание завершено");
        }
        if (wasConnected) Log.I(Tag, $"closed peer={peer[..Math.Min(8, peer.Length)]}");
        if (!d.IsPaired && !d.IsOnline) RemoveDevice(d);
    }

    internal void OnPeerError(SyncConnection c, string? code)
    {
        if (code == SyncErrors.DuplicateConnection) return;
        // not_paired is unauthenticated: tell the user, but never delete our key because of it.
        _main.Toast(SyncErrors.Describe(code));
    }

    private void Tick()
    {
        var now = SyncClock.NowMs;

        foreach (var d in Devices.ToList())
        {
            if (d.IsOnline && !d.IsConnected && now - d.LastSeen > SyncProtocol.DiscoveryExpiryMs)
            {
                d.IsOnline = false;
                if (!d.IsPaired && !d.IsConnecting) RemoveDevice(d);
            }
        }

        foreach (var c in _conns.ToList())
        {
            if (c.IsClosed) continue;
            if (c.PeerHello == null)
            {
                if (now - c.OpenedAt > SyncProtocol.HelloTimeoutMs) c.Close(null, sendBye: false);
                continue;
            }
            if (c.PinExpired(now))
            {
                OnPairingFailed(c, SyncErrors.PairExpired, closed: true);
                c.Close(SyncErrors.PairExpired);
                continue;
            }
            if (!c.IsReady)
            {
                if (now - c.OpenedAt > SyncProtocol.UnauthTimeoutMs) c.Close(null, sendBye: true);
                continue;
            }
            if (now - c.LastReceivedAt > SyncProtocol.ReadyIdleTimeoutMs)
            {
                c.Close(null, sendBye: false);
                continue;
            }
            if (now >= c.NextPingAt)
            {
                c.Send(new PingMsg { T0 = now });
                var followSession = c.PeerFollows || c.PeerId == _followingId;
                c.NextPingAt = now + (followSession ? SyncProtocol.PingFollowIntervalMs : SyncProtocol.PingIdleIntervalMs);
            }
        }

        if (_conns.Any(c => c.IsReady && c.PeerSubscribed))
        {
            var playing = _player.IsPlaying;
            var pos = LocalPositionMs();
            var trackId = _main.NowPlaying?.Id;
            var predicted = _lastPushPos + (_lastPushPlaying ? now - _lastPushAt : 0);
            if (trackId == _lastPushTrack && Math.Abs(pos - predicted) > 1_500) PushState(SyncReasons.Seek);
            else if (playing && now - _lastPushAt >= SyncProtocol.HeartbeatMs - 250) PushState(SyncReasons.Heartbeat);
        }

        if (_pendingStart != null && now - _pendingStart.CreatedAt > 30_000) _pendingStart = null;

        if (_uiVisible)
            foreach (var d in Devices)
                if (d.IsConnected) d.RefreshPosition(now);
    }

    // ── Local state push (6.5) ────────────────────────────────────────────

    private void OnMainPropertyChanged(object? sender, PropertyChangedEventArgs e)
    {
        switch (e.PropertyName)
        {
            case nameof(MainViewModel.NowPlaying):
            case nameof(MainViewModel.IsPlaying):
            case nameof(MainViewModel.Shuffle):
            case nameof(MainViewModel.Repeat):
                ScheduleChange();
                break;
            case nameof(MainViewModel.IsBuffering):
                if (!_main.IsBuffering && _followingId != null) RunFollow();
                break;
        }
    }

    private void OnLocalPlayerState()
    {
        ScheduleChange();
        if (_followingId != null && !_player.IsBusy) RunFollow();
    }

    /// <summary>Coalesces the burst of property changes one track switch produces into one push.</summary>
    private void ScheduleChange()
    {
        if (_changeQueued || _disposed) return;
        _changeQueued = true;
        Dispatcher.BeginInvoke(DispatcherPriority.Background, () =>
        {
            _changeQueued = false;
            // Nothing observable changed (e.g. buffering flicker while paused): nothing to send.
            var playing = _player.IsPlaying;
            var id = _main.NowPlaying?.Id;
            if (playing == _lastPushPlaying && id == _lastPushTrack && _main.Queue.Count == _lastQueueLen && _main.Queue.Index == _lastQueueIdx
                && _main.Shuffle == _lastShuffle && _main.Repeat == _lastRepeat) return;
            PushState(SyncReasons.Change);
        });
    }

    private int _lastQueueLen = -1, _lastQueueIdx = -1;
    private bool _lastShuffle;
    private RepeatMode _lastRepeat;

    private long LocalPositionMs()
    {
        if (_player.HasSource && _main.NowPlaying != null && _pendingStart == null) return Math.Max(0, (long)_player.Position.TotalMilliseconds);
        return Math.Max(0, (long)(_main.Position * 1000));
    }

    private StateMsg BuildState(string reason)
    {
        var track = _main.NowPlaying?.Track;
        var st = new StateMsg
        {
            Reason = reason,
            Playing = _player.IsPlaying,
            PositionMs = LocalPositionMs(),
            AtMs = SyncClock.NowMs,
            QueueIndex = Math.Max(0, _main.Queue.Index),
            QueueLength = _main.Queue.Count,
            Repeat = SyncLogic.RepeatToWire(_main.Repeat),
            Shuffle = _main.Shuffle
        };
        if (track != null)
        {
            st.Track = TrackDto.From(track);
            st.LocalTrack = !track.IsVkTrack;
        }
        return st;
    }

    private void PushState(string reason)
    {
        var st = BuildState(reason);
        _lastPushAt = st.AtMs;
        _lastPushPos = st.PositionMs;
        _lastPushPlaying = st.Playing;
        _lastPushTrack = _main.NowPlaying?.Id;
        _lastQueueLen = _main.Queue.Count;
        _lastQueueIdx = _main.Queue.Index;
        _lastShuffle = _main.Shuffle;
        _lastRepeat = _main.Repeat;
        foreach (var c in _conns)
            if (c.IsReady && c.PeerSubscribed) c.Send(st);
    }

    // ── Inbound messages (section 6) ──────────────────────────────────────

    /// <returns>false for an unknown type (the connection answers unknown_type).</returns>
    internal bool HandleMessage(SyncConnection c, string? t, JsonElement inner, long receivedAt)
    {
        switch (t)
        {
            case SyncTypes.Subscribe:
                var sub = SyncCodec.To<SubscribeMsg>(inner);
                c.PeerSubscribed = sub?.On == true;
                if (c.PeerSubscribed) c.Send(BuildState(SyncReasons.Reply));
                return true;

            case SyncTypes.Follow:
                var f = SyncCodec.To<FollowMsg>(inner);
                var on = f?.On == true;
                c.PeerFollows = on;
                if (on) c.PeerSubscribed = true;
                if (_byId.TryGetValue(c.PeerId!, out var fd)) fd.FollowsUs = on;
                if (on)
                {
                    _main.Toast($"«{c.PeerName}» слушает вместе");
                    c.Send(BuildState(SyncReasons.Reply));
                    c.NextPingAt = Math.Min(c.NextPingAt, SyncClock.NowMs + SyncProtocol.PingFollowIntervalMs);
                }
                return true;

            case SyncTypes.State:
                var st = SyncCodec.To<StateMsg>(inner);
                if (st == null) return true;
                c.RemoteState = st;
                c.RemoteStateAt = receivedAt;
                if (_byId.TryGetValue(c.PeerId!, out var sd)) sd.SetRemoteState(st, c.Offset, SyncClock.NowMs);
                if (_followingId == c.PeerId) RunFollow();
                return true;

            case SyncTypes.Cmd:
                var cmd = SyncCodec.To<CmdMsg>(inner);
                var (ok, code) = cmd == null ? (false, SyncErrors.BadRequest) : ApplyCommand(cmd);
                if (cmd?.Id != null) c.Send(new ResultMsg { Ref = cmd.Id, Ok = ok, Code = ok ? null : code });
                return true;

            case SyncTypes.PlayQueue:
                var pq = SyncCodec.To<PlayQueueMsg>(inner);
                var r = pq == null ? (false, SyncErrors.BadRequest) : ApplyPlayQueue(c, pq);
                if (pq?.Id != null)
                    c.Send(new ResultMsg
                    {
                        Ref = pq.Id, Ok = r.Item1, Code = r.Item1 ? null : r.Item2,
                        Message = r.Item2 == SyncErrors.LocalTrack ? SyncErrors.Describe(SyncErrors.LocalTrack) : null
                    });
                return true;

            case SyncTypes.HandoffPull:
                var pull = SyncCodec.To<HandoffPullMsg>(inner);
                var (pok, pcode) = HandlePull(c);
                if (pull?.Id != null) c.Send(new ResultMsg { Ref = pull.Id, Ok = pok, Code = pok ? null : pcode });
                return true;
        }
        return false;
    }

    /// <summary>Remote control: the same paths as our own transport buttons.</summary>
    private (bool Ok, string? Code) ApplyCommand(CmdMsg cmd)
    {
        switch (cmd.Action)
        {
            case SyncActions.Play:
                if (!_player.IsPlaying) _main.PlayPauseCommand.Execute(null);
                return (true, null);
            case SyncActions.Pause:
                if (_player.IsPlaying) _player.Pause();
                return (true, null);
            case SyncActions.Toggle:
                _main.PlayPauseCommand.Execute(null);
                return (true, null);
            case SyncActions.Next:
                _main.NextCommand.Execute(null);
                return (true, null);
            case SyncActions.Prev:
                _main.PreviousCommand.Execute(null);
                return (true, null);
            case SyncActions.Seek:
                if (cmd.PositionMs is not { } ms || ms < 0) return (false, SyncErrors.BadRequest);
                _main.SeekTo(ms / 1000.0);
                ScheduleSeekPush();
                return (true, null);
            default:
                return (false, SyncErrors.BadRequest);
        }
    }

    private void ScheduleSeekPush() =>
        Dispatcher.BeginInvoke(DispatcherPriority.Background, () => PushState(SyncReasons.Seek));

    private (bool, string?) ApplyPlayQueue(SyncConnection c, PlayQueueMsg m)
    {
        var clean = SyncLogic.SanitizeQueue(m.Tracks, m.Index);
        if (clean == null) return (false, SyncErrors.LocalTrack);
        var (dtos, idx) = clean.Value;
        var now = SyncClock.NowMs;
        var start = SyncLogic.PlayQueueStart(m, dtos[idx], now, c.Offset);
        // A queue pushed at us wins over following someone.
        if (_followingId != null && _followingId != c.PeerId) EndFollow(sendOff: true);
        StartQueueAt(Enrich(dtos), idx, start, play: true, live: m.Live);
        _main.Toast(m.Reason == SyncReasons.Handoff ? $"Продолжаем с «{c.PeerName}»" : $"«{c.PeerName}»: воспроизведение");
        return (true, null);
    }

    private (bool, string?) HandlePull(SyncConnection c)
    {
        var track = _main.NowPlaying?.Track;
        if (track == null) return (false, SyncErrors.NothingPlaying);
        if (!track.IsVkTrack) return (false, SyncErrors.LocalTrack);
        var msg = BuildHandoffQueue(null);
        if (msg == null) return (false, SyncErrors.NothingPlaying);
        _player.Pause();
        c.Send(msg);
        _main.Toast($"Воспроизведение продолжается на «{c.PeerName}»");
        return (true, null);
    }

    private PlayQueueMsg? BuildHandoffQueue(string? id)
    {
        var track = _main.NowPlaying?.Track;
        if (track == null) return null;
        IReadOnlyList<Track> queue = _main.Queue.Tracks;
        var index = _main.Queue.Index;
        if (index < 0 || index >= queue.Count || queue[index].Id != track.Id)
        {
            queue = new[] { track };
            index = 0;
        }
        return SyncLogic.BuildPlayQueue(queue, index, LocalPositionMs(), SyncClock.NowMs, live: false, SyncReasons.Handoff,
            id ?? "w0000000", SyncConnection.MeasureSigned) is { } m
            ? Fix(m, id)
            : null;

        static PlayQueueMsg Fix(PlayQueueMsg m, string? id)
        {
            m.Id = id;
            return m;
        }
    }

    /// <summary>
    /// The DTOs carry no stream URL or access key; the same track in our own
    /// library/liked list does (access_key matters for some audio.getById calls).
    /// </summary>
    private List<Track> Enrich(IReadOnlyList<TrackDto> dtos)
    {
        var known = new Dictionary<string, Track>(StringComparer.Ordinal);
        foreach (var t in _main.LibraryPage.AllTracks) known.TryAdd(t.Id, t);
        foreach (var t in _main.LikedPage.AllTracks) known.TryAdd(t.Id, t);
        foreach (var t in _main.Queue.Tracks) known.TryAdd(t.Id, t);
        return dtos.Select(d => known.TryGetValue(d.Id, out var k) ? k : d.ToTrack()).ToList();
    }

    /// <summary>
    /// MainViewModel has no public "play at position" entry point, so start the
    /// queue normally and seek once the new source reports Opened.
    /// TODO(shell): a public MainViewModel.PlayQueueAt(tracks, index, startAt, autoplay) would avoid the brief start-from-0.
    /// </summary>
    private void StartQueueAt(IReadOnlyList<Track> tracks, int index, long startMs, bool play, bool live)
    {
        _pendingStart = new PendingStart(tracks[index].Id, startMs, SyncClock.NowMs, live, play);
        _main.PlayList(tracks, index, shuffle: false);
    }

    private void OnPlayerOpened()
    {
        var p = _pendingStart;
        if (p == null) return;
        if (_main.Queue.Current?.Id != p.TrackId) return;
        _pendingStart = null;
        var now = SyncClock.NowMs;
        var target = p.StartMs + (p.Live && p.Play ? now - p.CreatedAt : 0);
        if (target > 500) _main.SeekTo(target / 1000.0);
        if (!p.Play) _player.Pause();
        if (_followingId != null) RunFollow();
    }

    // ── Follow mode (6.9) ─────────────────────────────────────────────────

    private void RunFollow()
    {
        if (_followingId == null || _follow == null) return;
        var c = ReadyConn(_followingId);
        var st = c?.RemoteState;
        if (c == null || st == null) return;
        var now = SyncClock.NowMs;
        var local = new FollowSync.Local(
            _main.NowPlaying?.Id,
            _player.IsPlaying,
            _main.IsBuffering || _player.IsBusy || _pendingStart != null,
            LocalPositionMs());
        var d = _follow.Decide(FollowSync.Leader.From(st), local, now, c.Offset);
        if (d.IsNoop) return;
        if (d.LocalTrackBlocked)
        {
            if (!_localBlockedShown) _main.Toast(SyncErrors.Describe(SyncErrors.LocalTrack));
            _localBlockedShown = true;
        }
        else
        {
            _localBlockedShown = false;
        }
        if (d.SwitchTrack != null)
        {
            StartQueueAt(Enrich(new[] { d.SwitchTrack }), 0, d.SeekTo ?? 0, play: d.SetPlaying ?? st.Playing, live: st.Playing);
            return;
        }
        if (d.SetPlaying == true && !_player.IsPlaying) _main.PlayPauseCommand.Execute(null);
        else if (d.SetPlaying == false && _player.IsPlaying) _player.Pause();
        if (d.SeekTo is { } s) _main.SeekTo(s / 1000.0);
    }

    private void EndFollow(bool sendOff)
    {
        var id = _followingId;
        _followingId = null;
        _follow = null;
        _localBlockedShown = false;
        if (id != null && _byId.TryGetValue(id, out var d)) d.SetWeFollowSilently(false);
        if (sendOff && id != null) ReadyConn(id)?.Send(new FollowMsg { On = false });
        OnPropertyChanged(nameof(FollowingId));
    }

    /// <summary>
    /// While following, our own transport buttons must steer the leader instead
    /// of the local player (6.9).
    /// TODO(shell): MainViewModel's PlayPause/Next/Previous/SeekTo should call this first and return when it answers true.
    /// </summary>
    public bool TryRouteTransport(string action, long? positionMs = null)
    {
        if (_followingId == null) return false;
        var c = ReadyConn(_followingId);
        if (c == null) return false;
        _ = SendCommandAsync(c, action, positionMs);
        return true;
    }

    // ── UI actions ────────────────────────────────────────────────────────

    private SyncConnection? ReadyConn(string deviceId) => _conns.FirstOrDefault(c => c.IsReady && !c.IsClosed && c.PeerId == deviceId);

    public async Task PairAsync(SyncDevice d)
    {
        if (d.Address == null)
        {
            _main.Toast("Устройство не в сети");
            return;
        }
        if (_conns.Any(c => c.Pairing != SyncConnection.PairRole.None && !c.IsClosed))
        {
            _main.Toast("Сопряжение уже идёт");
            return;
        }
        Prompt = new SyncPrompt(this, null, d.Name, SyncPromptMode.Waiting);
        var conn = await ConnectAsync(d.Address, d.Port, d.DeviceId, pair: true, manual: true);
        if (conn == null) Prompt = null;
        else if (Prompt != null && Prompt.Connection == null) Prompt.Connection = conn;
    }

    public async Task ConnectManualAsync(string input)
    {
        if (!SyncLogic.TryParseHostPort(input, out var host, out var port))
        {
            _main.Toast("Введите адрес в виде 192.168.1.10 или 192.168.1.10:47802");
            return;
        }
        // null = authenticate with a stored key, else start pairing right away.
        await ConnectAsync(host, port, null, pair: null, manual: true);
    }

    public async Task ReconnectAsync(SyncDevice d)
    {
        if (d.Address == null)
        {
            _main.Toast("Адрес устройства неизвестен — откройте EMO на телефоне");
            return;
        }
        d.NextAttemptAt = 0;
        await ConnectAsync(d.Address, d.Port, d.DeviceId, pair: false, manual: true);
    }

    public void Forget(SyncDevice d)
    {
        if (!Dialogs.Confirm("Забыть устройство?", $"«{d.Name}» придётся сопрячь заново.", "Забыть")) return;
        if (_followingId == d.DeviceId) EndFollow(sendOff: true);
        Store.Remove(d.DeviceId);
        d.IsPaired = false;
        foreach (var c in _conns.Where(c => c.PeerId == d.DeviceId).ToList()) c.Close(null, sendBye: true);
        if (!d.IsOnline) RemoveDevice(d);
    }

    public Task SendCommandAsync(SyncDevice d, string action, long? positionMs = null)
    {
        var c = ReadyConn(d.DeviceId);
        if (c == null)
        {
            _main.Toast("Устройство не подключено");
            return Task.CompletedTask;
        }
        return SendCommandAsync(c, action, positionMs);
    }

    private async Task SendCommandAsync(SyncConnection c, string action, long? positionMs)
    {
        var r = await c.RequestAsync(id => new CmdMsg { Id = id, Action = action, PositionMs = positionMs });
        if (r == null) _main.Toast("Устройство не ответило");
        else if (!r.Ok) _main.Toast(r.Message ?? SyncErrors.Describe(r.Code));
    }

    /// <summary>"Продолжить здесь": the phone pauses and sends us its queue.</summary>
    public async Task PullHereAsync(SyncDevice d)
    {
        var c = ReadyConn(d.DeviceId);
        if (c == null)
        {
            _main.Toast("Устройство не подключено");
            return;
        }
        if (_followingId == d.DeviceId) EndFollow(sendOff: true);
        var r = await c.RequestAsync(id => new HandoffPullMsg { Id = id });
        if (r == null) _main.Toast("Устройство не ответило");
        else if (!r.Ok) _main.Toast(r.Message ?? SyncErrors.Describe(r.Code));
    }

    /// <summary>"Отправить туда": pause here, hand the queue window and position over.</summary>
    public async Task PushThereAsync(SyncDevice d)
    {
        var c = ReadyConn(d.DeviceId);
        if (c == null)
        {
            _main.Toast("Устройство не подключено");
            return;
        }
        var track = _main.NowPlaying?.Track;
        if (track == null)
        {
            _main.Toast("Сейчас ничего не играет");
            return;
        }
        if (!track.IsVkTrack)
        {
            _main.Toast(SyncErrors.Describe(SyncErrors.LocalTrack));
            return;
        }
        if (_player.IsPlaying) _player.Pause();
        var template = BuildHandoffQueue("w0000000");
        if (template == null)
        {
            _main.Toast("Нечего отправить");
            return;
        }
        var r = await c.RequestAsync(id =>
        {
            template.Id = id;
            return template;
        }, timeoutMs: 15_000);
        if (r == null) _main.Toast("Устройство не ответило");
        else if (!r.Ok) _main.Toast(r.Message ?? SyncErrors.Describe(r.Code));
        else _main.Toast($"Отправлено на «{d.Name}»");
    }

    /// <summary>"Слушать вместе" toggle from the device card.</summary>
    internal void SetFollow(SyncDevice d, bool on)
    {
        if (!on)
        {
            if (_followingId == d.DeviceId) EndFollow(sendOff: true);
            d.SetWeFollowSilently(false);
            return;
        }
        var c = ReadyConn(d.DeviceId);
        if (c == null)
        {
            _main.Toast("Устройство не подключено");
            d.SetWeFollowSilently(false);
            return;
        }
        if (_followingId != null && _followingId != d.DeviceId) EndFollow(sendOff: true);
        _followingId = d.DeviceId;
        _follow = new FollowSync();
        _localBlockedShown = false;
        d.SetWeFollowSilently(true);
        c.Send(new FollowMsg { On = true });
        c.NextPingAt = Math.Min(c.NextPingAt, SyncClock.NowMs + SyncProtocol.PingFollowIntervalMs);
        OnPropertyChanged(nameof(FollowingId));
        RunFollow();
        _main.Toast($"Слушаем вместе с «{d.Name}»");
    }

    // ── Pairing callbacks from connections ────────────────────────────────

    internal bool IsPairingBusy(SyncConnection c) => _conns.Any(o => o != c && !o.IsClosed && o.Pairing != SyncConnection.PairRole.None);

    internal bool CanAcceptPairing(SyncConnection c) => !_disposed && !IsPairingBusy(c);

    internal void OnPairingStarted(SyncConnection c)
    {
        if (c.Pairing == SyncConnection.PairRole.Responder && c.Responder != null)
        {
            Prompt = new SyncPrompt(this, c, c.PeerName, SyncPromptMode.ShowPin) { Pin = c.Responder.Code };
            BringDevicesToFront();
        }
        else if (c.Pairing == SyncConnection.PairRole.Requester)
        {
            if (Prompt == null || (Prompt.Connection != null && Prompt.Connection != c))
                Prompt = new SyncPrompt(this, c, c.PeerName, SyncPromptMode.Waiting);
            Prompt.Connection = c;
            Prompt.PeerName = c.PeerName;
        }
    }

    internal void OnPinRequired(SyncConnection c)
    {
        if (Prompt == null || Prompt.Connection != c) Prompt = new SyncPrompt(this, c, c.PeerName, SyncPromptMode.EnterPin);
        Prompt.Mode = SyncPromptMode.EnterPin;
        Prompt.Error = null;
    }

    internal void OnPairingFailed(SyncConnection c, string? code, bool closed)
    {
        if (!closed && Prompt?.Connection == c)
        {
            Prompt.Mode = SyncPromptMode.EnterPin;
            Prompt.PinInput = "";
            Prompt.Error = "Неверный код — проверьте код на телефоне и попробуйте ещё раз";
            return;
        }
        if (Prompt?.Connection == c) Prompt = null;
        _main.Toast(SyncErrors.Describe(code));
    }

    internal void OnPaired(SyncConnection c, byte[] key)
    {
        var peer = c.PeerId!;
        var host = c.IsClient ? c.Remote?.Address.ToString() : _byId.GetValueOrDefault(peer)?.Address;
        var port = c.IsClient ? c.Remote?.Port ?? SyncProtocol.TcpPort : _byId.GetValueOrDefault(peer)?.Port ?? SyncProtocol.TcpPort;
        Store.Put(peer, c.PeerName, c.PeerHello!.Platform, key, host, port);
        var d = GetOrAdd(peer, c.PeerName, c.PeerHello.Platform);
        d.IsPaired = true;
        if (Prompt?.Connection == c) Prompt = null;
        // K-27: show the key fingerprint — the phone displays the same six
        // digits; a mismatch means the beacon was spoofed, forget the device.
        var fp = SyncCrypto.PairFingerprint(key, MyId, peer);
        _main.Toast($"Сопряжено: «{c.PeerName}». Код сверки: {fp[..3]} {fp[3..]} — он должен совпадать с кодом на телефоне.");
    }

    internal async Task SubmitPinAsync(SyncPrompt p)
    {
        // Normalize before any KDF: trim, drop '-'/' ', uppercase, validate the
        // 8-char alphabet without 0/1/I/O (docs section 4).
        var pin = SyncCrypto.NormalizePairCode(p.PinInput ?? "");
        if (pin == null)
        {
            p.Error = "Код — 8 символов из алфавита без 0/1/I/O (XXXX-XXXX)";
            return;
        }
        if (p.Connection == null || p.Connection.IsClosed)
        {
            Prompt = null;
            return;
        }
        p.Mode = SyncPromptMode.Waiting;
        p.Error = null;
        await p.Connection.SubmitPinAsync(pin);
    }

    internal void CancelPrompt(SyncPrompt p)
    {
        p.Connection?.CancelPairing();
        if (Prompt == p) Prompt = null;
    }

    private void BringDevicesToFront()
    {
        try
        {
            if (_main.CurrentPage is not DevicesViewModel) _main.Navigate(new DevicesViewModel(_main));
            var w = Application.Current?.MainWindow;
            if (w == null) return;
            if (w.WindowState == WindowState.Minimized) w.WindowState = WindowState.Normal;
            w.Show();
            w.Activate();
        }
        catch (Exception e)
        {
            Log.D(Tag, $"bring to front failed: {e.GetType().Name}");
        }
    }

    // ── Device list ───────────────────────────────────────────────────────

    private SyncDevice GetOrAdd(string id, string? name, string? platform)
    {
        if (_byId.TryGetValue(id, out var d)) return d;
        d = new SyncDevice(this, id) { Name = SyncLogic.TrimName(name), Platform = platform ?? "" };
        _byId[id] = d;
        // Paired first, then by name — stable enough for a handful of devices.
        var at = 0;
        while (at < Devices.Count && string.Compare(Devices[at].Name, d.Name, StringComparison.CurrentCultureIgnoreCase) <= 0) at++;
        Devices.Insert(at, d);
        OnPropertyChanged(nameof(HasDevices));
        RecomputeWork();
        return d;
    }

    private void RemoveDevice(SyncDevice d)
    {
        _byId.Remove(d.DeviceId);
        Devices.Remove(d);
        OnPropertyChanged(nameof(HasDevices));
        RecomputeWork();
    }
}

public enum SyncPromptMode { Waiting, ShowPin, EnterPin }

/// <summary>The pairing card: code shown (we are the responder) or code entry (we are the requester).</summary>
public sealed class SyncPrompt : ObservableObject
{
    private readonly SyncService _svc;
    private SyncPromptMode _mode;
    private string? _pin, _pinInput, _error;
    private string _peerName;

    internal SyncPrompt(SyncService svc, SyncConnection? conn, string peerName, SyncPromptMode mode)
    {
        _svc = svc;
        Connection = conn;
        _peerName = peerName;
        _mode = mode;
        SubmitCommand = new AsyncCommand(() => _svc.SubmitPinAsync(this));
        CancelCommand = new RelayCommand(() => _svc.CancelPrompt(this));
    }

    internal SyncConnection? Connection { get; set; }

    public SyncPromptMode Mode
    {
        get => _mode;
        set
        {
            if (!Set(ref _mode, value)) return;
            OnPropertyChanged(nameof(IsWaiting));
            OnPropertyChanged(nameof(IsShowPin));
            OnPropertyChanged(nameof(IsEnterPin));
            OnPropertyChanged(nameof(Title));
            OnPropertyChanged(nameof(Hint));
        }
    }

    public bool IsWaiting => _mode == SyncPromptMode.Waiting;
    public bool IsShowPin => _mode == SyncPromptMode.ShowPin;
    public bool IsEnterPin => _mode == SyncPromptMode.EnterPin;

    public string PeerName
    {
        get => _peerName;
        set
        {
            if (!Set(ref _peerName, value)) return;
            OnPropertyChanged(nameof(Title));
            OnPropertyChanged(nameof(Hint));
        }
    }

    public string Title => $"Сопряжение с «{_peerName}»";

    public string Hint => _mode switch
    {
        SyncPromptMode.ShowPin => "Введите этот код на другом устройстве. Код действует 5 минут.",
        SyncPromptMode.EnterPin => $"Введите 8-значный код (XXXX-XXXX), который показан на «{_peerName}»",
        _ => $"Ожидаем ответ от «{_peerName}»… Откройте EMO на телефоне."
    };

    /// <summary>Raw 8-char code; <see cref="PinDisplay"/> is "XXXX-XXXX".</summary>
    public string? Pin
    {
        get => _pin;
        set
        {
            if (Set(ref _pin, value)) OnPropertyChanged(nameof(PinDisplay));
        }
    }

    public string PinDisplay => _pin == null ? "" : SyncCrypto.FormatPairCode(_pin);

    public string? PinInput { get => _pinInput; set => Set(ref _pinInput, value); }
    public string? Error { get => _error; set => Set(ref _error, value); }

    public System.Windows.Input.ICommand SubmitCommand { get; }
    public System.Windows.Input.ICommand CancelCommand { get; }
}

/// <summary>A cover source for the remote now-playing card (identity-keyed like every VK cover).</summary>
public sealed record SyncCover(string? CoverUrl, string CoverKey) : ICoverSource;

/// <summary>One discovered and/or paired device as the devices page shows it.</summary>
public sealed class SyncDevice : ObservableObject
{
    private readonly SyncService _svc;
    private string _name = "";
    private string _platform = "";
    private string? _address;
    private bool _isPaired, _isOnline, _isConnected, _isConnecting, _followsUs, _weFollow;
    private StateMsg? _state;
    private long _offset;
    private string? _title, _artist, _positionText, _durationText;
    private double _progress;
    private SyncCover? _cover;

    internal SyncDevice(SyncService svc, string id)
    {
        _svc = svc;
        DeviceId = id;
    }

    public string DeviceId { get; }
    public int Port { get; set; } = SyncProtocol.TcpPort;
    internal long LastSeen { get; set; }
    internal long NextAttemptAt { get; set; }

    public string Name
    {
        get => _name;
        set { if (Set(ref _name, value)) OnPropertyChanged(nameof(StatusText)); }
    }

    public string Platform
    {
        get => _platform;
        set
        {
            if (!Set(ref _platform, value)) return;
            OnPropertyChanged(nameof(Glyph));
            OnPropertyChanged(nameof(PlatformText));
        }
    }

    public string? Address { get => _address; set => Set(ref _address, value); }

    /// <summary>Phone / PC glyph (Segoe MDL2: CellPhone, PC1).</summary>
    public string Glyph => _platform == "windows" ? "" : "";

    public string PlatformText => _platform switch
    {
        "android" => "Телефон",
        "windows" => "Компьютер",
        _ => "Устройство"
    };

    public bool IsPaired
    {
        get => _isPaired;
        set { if (Set(ref _isPaired, value)) Changed(); }
    }

    public bool IsOnline
    {
        get => _isOnline;
        set { if (Set(ref _isOnline, value)) Changed(); }
    }

    public bool IsConnected
    {
        get => _isConnected;
        set { if (Set(ref _isConnected, value)) Changed(); }
    }

    public bool IsConnecting
    {
        get => _isConnecting;
        set { if (Set(ref _isConnecting, value)) Changed(); }
    }

    public bool FollowsUs
    {
        get => _followsUs;
        set { if (Set(ref _followsUs, value)) Changed(); }
    }

    /// <summary>Two-way bound to the "Слушать вместе" toggle.</summary>
    public bool WeFollow
    {
        get => _weFollow;
        set
        {
            if (_weFollow == value) return;
            _svc.SetFollow(this, value);
        }
    }

    internal void SetWeFollowSilently(bool v)
    {
        _weFollow = v;
        OnPropertyChanged(nameof(WeFollow));
        OnPropertyChanged(nameof(StatusText));
    }

    public bool CanPair => !_isPaired && _isOnline && !_isConnecting;
    public bool CanReconnect => _isPaired && !_isConnected && !_isConnecting;
    public bool ShowRemote => _isConnected;

    public string StatusText
    {
        get
        {
            if (_isConnected)
            {
                if (_weFollow) return "Подключено · слушаем вместе";
                return _followsUs ? "Подключено · слушает вместе" : "Подключено";
            }
            if (_isConnecting) return "Подключение…";
            if (_isPaired) return _isOnline ? "Сопряжено · в сети" : "Сопряжено · не в сети";
            return _isOnline ? "Не сопряжено" : "Не в сети";
        }
    }

    // Remote now playing.

    public bool HasTrack => _state?.Track != null;
    public bool IsRemotePlaying => _state?.Playing == true;
    public bool IsLocalTrack => _state?.LocalTrack == true;
    public string PlayGlyph => IsRemotePlaying ? "" : "";
    public string? TrackTitle { get => _title; private set => Set(ref _title, value); }
    public string? TrackArtist { get => _artist; private set => Set(ref _artist, value); }
    public SyncCover? Cover { get => _cover; private set => Set(ref _cover, value); }
    public string? PositionText { get => _positionText; private set => Set(ref _positionText, value); }
    public string? DurationText { get => _durationText; private set => Set(ref _durationText, value); }
    public double Progress { get => _progress; private set => Set(ref _progress, value); }
    public long DurationMs => _state?.Track?.DurationMs ?? 0;

    internal void SetRemoteState(StateMsg? st, long offset, long now)
    {
        var oldId = _state?.Track?.Id;
        _state = st;
        _offset = offset;
        var t = st?.Track;
        TrackTitle = t == null ? null : string.IsNullOrEmpty(t.Title) ? "Без названия" : t.Title;
        TrackArtist = t?.Artist;
        if (t == null) Cover = null;
        else if (oldId != t.Id || Cover == null || Cover.CoverUrl != t.CoverUrl)
            Cover = new SyncCover(string.IsNullOrEmpty(t.CoverUrl) ? null : t.CoverUrl, "vkart:" + (t.Id.Length > 0 ? t.Id : "local"));
        DurationText = t != null && t.DurationMs > 0 ? Track.FormatDuration((int)(t.DurationMs / 1000)) : "";
        OnPropertyChanged(nameof(HasTrack));
        OnPropertyChanged(nameof(IsRemotePlaying));
        OnPropertyChanged(nameof(IsLocalTrack));
        OnPropertyChanged(nameof(PlayGlyph));
        OnPropertyChanged(nameof(DurationMs));
        RefreshPosition(now);
    }

    internal void RefreshPosition(long now)
    {
        if (_state?.Track == null)
        {
            PositionText = "";
            Progress = 0;
            return;
        }
        var pos = SyncLogic.RemotePosition(_state, now, _offset);
        var s = (int)(pos / 1000);
        PositionText = s >= 3600 ? $"{s / 3600}:{s % 3600 / 60:00}:{s % 60:00}" : $"{s / 60}:{s % 60:00}";
        Progress = DurationMs > 0 ? Math.Clamp((double)pos / DurationMs, 0, 1) : 0;
    }

    private void Changed()
    {
        OnPropertyChanged(nameof(StatusText));
        OnPropertyChanged(nameof(CanPair));
        OnPropertyChanged(nameof(CanReconnect));
        OnPropertyChanged(nameof(ShowRemote));
    }
}
