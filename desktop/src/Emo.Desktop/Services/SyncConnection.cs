using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Threading.Channels;
using System.Windows.Threading;
using Emo.Core.Sync;
using Emo.Core.Util;

namespace Emo.Desktop.Services;

/// <summary>
/// One TCP connection of the LAN sync protocol (sections 3–5). Socket I/O runs
/// on background tasks; every received line is handled on the UI dispatcher,
/// so protocol state, the player and bindable models are touched from one
/// thread only. Outgoing frames are signed and enqueued on that same thread,
/// which keeps seq order equal to wire order.
/// </summary>
internal sealed class SyncConnection
{
    private const string Tag = "SyncConn";

    public enum PairRole { None, Requester, Responder }

    private readonly SyncService _svc;
    private readonly TcpClient _tcp;
    private readonly Dispatcher _ui;
    private readonly ILog _log;
    private readonly Channel<string> _out = System.Threading.Channels.Channel.CreateUnbounded<string>(new UnboundedChannelOptions { SingleReader = true });
    private readonly CancellationTokenSource _cts = new();
    private readonly Dictionary<string, TaskCompletionSource<ResultMsg>> _pending = new();
    private NetworkStream? _stream;
    private bool _sentAuth, _recvAuth;
    private int _cmdCounter;

    public SyncConnection(SyncService svc, TcpClient tcp, bool isClient, string? targetId, bool? pair)
    {
        _svc = svc;
        _tcp = tcp;
        _ui = svc.Dispatcher;
        _log = svc.Log;
        IsClient = isClient;
        TargetId = targetId;
        WantPair = pair;
        OpenedAt = SyncClock.NowMs;
        LastReceivedAt = OpenedAt;
        Remote = tcp.Client.RemoteEndPoint as IPEndPoint;
        // Dual-mode sockets report "::ffff:192.168.1.5"; keep the plain IPv4 form for display and reconnects.
        if (Remote != null && Remote.Address.IsIPv4MappedToIPv6) Remote = new IPEndPoint(Remote.Address.MapToIPv4(), Remote.Port);
    }

    public bool IsClient { get; }

    /// <summary>Client side: who we dialled (known before the peer's hello).</summary>
    public string? TargetId { get; }

    /// <summary>true = start pairing as requester; null = pair only if no key is held (manual IP connect); false = never.</summary>
    public bool? WantPair { get; }

    public IPEndPoint? Remote { get; }
    public long OpenedAt { get; }
    public long LastReceivedAt { get; private set; }
    public string MyNonce { get; } = SyncCrypto.RandomHex();
    public HelloMsg? PeerHello { get; private set; }
    public string? PeerId => PeerHello?.DeviceId;
    public string PeerName => SyncLogic.TrimName(PeerHello?.Name);
    public string? Sid { get; private set; }
    public SecureChannel? Channel { get; private set; }
    public bool IsReady { get; private set; }
    public bool IsClosed { get; private set; }
    public ClockSync Clock { get; } = new();

    /// <summary>ms of the peer clock minus ours.</summary>
    public long Offset => Clock.OffsetMs;

    /// <summary>The client's deviceId, used by the duplicate tie-break (3.2).</summary>
    public string? ClientDeviceId => IsClient ? _svc.MyId : PeerId;

    // Session state driven by the peer.
    public bool PeerSubscribed { get; set; }
    public bool PeerFollows { get; set; }
    public StateMsg? RemoteState { get; set; }
    public long RemoteStateAt { get; set; }
    public long NextPingAt { get; set; }

    // Pairing.
    public PairRole Pairing { get; private set; }
    public PairingResponder? Responder { get; private set; }
    public string? RequesterNonce { get; private set; }
    public string? ResponderNonce { get; private set; }
    private byte[]? _requesterKey;

    public void Start()
    {
        try
        {
            _tcp.NoDelay = true;
            _stream = _tcp.GetStream();
        }
        catch (Exception e)
        {
            _log.W(Tag, $"stream failed: {e.GetType().Name}");
            Close(null, sendBye: false);
            return;
        }
        _ = Task.Run(WriteLoopAsync);
        _ = Task.Run(ReadLoopAsync);
        // Both sides send hello first, without waiting for the other one.
        SendPlain(new HelloMsg
        {
            DeviceId = _svc.MyId,
            Name = _svc.MyName,
            AppVersion = _svc.AppVersion,
            Nonce = MyNonce,
            Paired = TargetId != null && _svc.Store.IsPaired(TargetId),
            Ts = SyncClock.NowMs
        });
    }

    // ── I/O ────────────────────────────────────────────────────────────────

    private async Task ReadLoopAsync()
    {
        var reader = new SyncLineReader(_stream!);
        try
        {
            while (!_cts.IsCancellationRequested)
            {
                var line = await reader.ReadLineAsync(_cts.Token).ConfigureAwait(false);
                if (line == null) break;
                var at = SyncClock.NowMs;
                if (line.Length == 0) continue;
                await _ui.InvokeAsync(() => HandleLine(line, at));
            }
        }
        catch (SyncFrameTooLargeException)
        {
            await _ui.InvokeAsync(() => Close(SyncErrors.FrameTooLarge));
            return;
        }
        catch (Exception e) when (e is IOException or SocketException or OperationCanceledException or ObjectDisposedException)
        {
        }
        catch (Exception e)
        {
            _log.W(Tag, "read loop failed", e);
        }
        _ = _ui.InvokeAsync(() => Close(null, sendBye: false));
    }

    private async Task WriteLoopAsync()
    {
        try
        {
            await foreach (var line in _out.Reader.ReadAllAsync().ConfigureAwait(false))
            {
                var bytes = Encoding.UTF8.GetBytes(line + "\n");
                await _stream!.WriteAsync(bytes).ConfigureAwait(false);
            }
        }
        catch (Exception e) when (e is IOException or SocketException or ObjectDisposedException or OperationCanceledException)
        {
        }
        finally
        {
            try { _tcp.Close(); } catch (Exception) { }
        }
    }

    // After Close the writer is completed and TryWrite is a silent no-op.
    private void Enqueue(string line) => _out.Writer.TryWrite(line);

    public void SendPlain(ISyncMessage msg) => Enqueue(SyncCodec.Serialize(msg));

    /// <summary>Signed when a channel exists (after the hellos / pairing), else plain.</summary>
    public void Send(ISyncMessage msg)
    {
        if (IsClosed) return;
        if (Channel == null)
        {
            SendPlain(msg);
            return;
        }
        var frame = Channel.Sign(SyncCodec.Serialize(msg), SyncClock.NowMs);
        Enqueue(SyncCodec.Serialize(frame));
    }

    /// <summary>UTF-8 length of the signed line <paramref name="msg"/> would become (for the 64 KB fit).</summary>
    public static int MeasureSigned(ISyncMessage msg)
    {
        // seq/ts/mac are fixed width enough: 20 + 13 + 64 digits plus field names.
        var inner = SyncCodec.Serialize(msg);
        var frame = new SignedFrame { Seq = long.MaxValue, Ts = long.MaxValue, P = inner, Mac = new string('0', 64) };
        return SyncCodec.Utf8Length(SyncCodec.Serialize(frame));
    }

    /// <summary>Sends a command with a fresh id and awaits its <c>result</c> (10 s timeout → null).</summary>
    public async Task<ResultMsg?> RequestAsync(Func<string, ISyncMessage> build, int timeoutMs = 10_000)
    {
        if (!IsReady || IsClosed) return null;
        var id = "w" + (++_cmdCounter).ToString(System.Globalization.CultureInfo.InvariantCulture);
        var tcs = new TaskCompletionSource<ResultMsg>(TaskCreationOptions.RunContinuationsAsynchronously);
        _pending[id] = tcs;
        Send(build(id));
        using var delayCts = new CancellationTokenSource();
        var delayTask = Task.Delay(timeoutMs, delayCts.Token);
        var done = await Task.WhenAny(tcs.Task, delayTask).ConfigureAwait(false);
        if (done == tcs.Task) delayCts.Cancel();
        _pending.Remove(id);
        return done == tcs.Task ? tcs.Task.Result : null;
    }

    public void Close(string? errorCode, bool sendBye = true, string? message = null)
    {
        if (IsClosed) return;
        if (errorCode != null)
        {
            var err = new ErrorMsg { Code = errorCode, Message = message };
            // Errors after auth are signed when possible; MAC failures and pre-auth go plain.
            if (IsReady && Channel != null && errorCode is not (SyncErrors.BadMac or SyncErrors.BadFrame or SyncErrors.Replay)) Send(err);
            else SendPlain(err);
        }
        else if (sendBye)
        {
            Send(new ByeMsg());
        }
        IsClosed = true;
        IsReady = false;
        // K-26: any pairing secrets this link still holds die with it — a
        // closed/cancelled/expired pairing can never be continued or replayed;
        // the next attempt needs a fresh code and fresh nonces.
        Responder?.Burn();
        Responder = null;
        if (_requesterKey != null) { CryptographicOperations.ZeroMemory(_requesterKey); _requesterKey = null; }
        _out.Writer.TryComplete();
        foreach (var p in _pending.Values) p.TrySetResult(new ResultMsg { Ok = false, Code = "closed" });
        _pending.Clear();
        // Give the writer a moment to flush the goodbye, then drop the socket.
        _ = Task.Delay(1500).ContinueWith(_ =>
        {
            _cts.Cancel();
            try { _tcp.Close(); } catch (Exception) { }
        }, TaskScheduler.Default);
        _svc.OnClosed(this);
    }

    // ── Inbound ────────────────────────────────────────────────────────────

    private void HandleLine(string line, long receivedAt)
    {
        if (IsClosed) return;
        LastReceivedAt = receivedAt;
        if (!SyncCodec.TryParseObject(line, out var obj))
        {
            Close(SyncErrors.BadJson);
            return;
        }

        if (PeerHello == null)
        {
            var t0 = SyncCodec.TypeOf(obj);
            if (t0 == SyncTypes.Error) { OnPlainError(obj); return; }
            if (t0 == SyncTypes.Bye) { Close(null, sendBye: false); return; }
            if (t0 != SyncTypes.Hello) { Close(SyncErrors.NotPaired); return; }
            OnHello(obj, receivedAt);
            return;
        }

        if (SyncCodec.LooksSigned(obj))
        {
            OnSignedFrame(obj, receivedAt);
            return;
        }

        var t = SyncCodec.TypeOf(obj);
        switch (t)
        {
            case SyncTypes.Error:
                OnPlainError(obj);
                return;
            case SyncTypes.Bye:
                Close(null, sendBye: false);
                return;
            case SyncTypes.PairRequest:
                OnPairRequest(obj);
                return;
            case SyncTypes.PairChallenge:
                OnPairChallenge(obj);
                return;
            case SyncTypes.PairConfirm:
                OnPairConfirm(obj);
                return;
            case SyncTypes.PairOk:
                OnPairOk(obj);
                return;
        }
        // Anything else plain: before auth that's "not paired"; after auth every line must be signed.
        Close(IsReady ? SyncErrors.BadFrame : SyncErrors.NotPaired);
    }

    private void OnHello(JsonElement obj, long receivedAt)
    {
        var hello = SyncCodec.To<HelloMsg>(obj);
        if (hello == null || hello.V != SyncProtocol.Version)
        {
            Close(SyncErrors.UnsupportedVersion);
            return;
        }
        if (!SyncCrypto.IsDeviceId(hello.DeviceId) || !SyncCrypto.IsHex(hello.Nonce, 32) || hello.DeviceId == _svc.MyId)
        {
            Close(null, sendBye: true);
            return;
        }
        PeerHello = hello;
        Sid = IsClient ? MyNonce + hello.Nonce : hello.Nonce + MyNonce;
        Clock.Seed(hello.Ts - receivedAt);
        _svc.OnHello(this);

        var key = _svc.Store.GetKey(hello.DeviceId);
        var pair = WantPair == true || (WantPair == null && key == null);
        if (pair && IsClient)
        {
            StartPairAsRequester();
            return;
        }
        if (key != null) BeginAuth(key);
        // else: stay unauthenticated (pairing may come from the peer).
    }

    private void BeginAuth(byte[] key)
    {
        Channel = new SecureChannel(key, Sid!, _svc.MyId, PeerId!);
        _sentAuth = true;
        _recvAuth = false;
        Send(new AuthMsg());
    }

    private void OnSignedFrame(JsonElement obj, long receivedAt)
    {
        // Mid-pairing, signed frames from an old key are ignored until pairing completes.
        if (Pairing != PairRole.None) return;
        if (Channel == null)
        {
            Close(SyncErrors.NotPaired);
            return;
        }
        var frame = SyncCodec.TryFrame(obj);
        if (frame == null)
        {
            Close(SyncErrors.BadFrame);
            return;
        }
        switch (Channel.Verify(frame, receivedAt + Offset))
        {
            case FrameVerdict.BadMac:
                Close(_recvAuth ? SyncErrors.BadMac : SyncErrors.AuthFailed);
                return;
            case FrameVerdict.Replay:
                Close(SyncErrors.Replay);
                return;
            case FrameVerdict.Stale:
                _log.D(Tag, $"stale frame seq={frame.Seq} dropped");
                return;
        }
        if (!SyncCodec.TryParseObject(frame.P, out var inner))
        {
            Close(SyncErrors.BadJson);
            return;
        }
        var t = SyncCodec.TypeOf(inner);
        if (!_recvAuth)
        {
            if (t != SyncTypes.Auth) return;
            _recvAuth = true;
            if (_sentAuth) BecomeReady();
            return;
        }
        switch (t)
        {
            case SyncTypes.Auth:
                return;
            case SyncTypes.Bye:
                Close(null, sendBye: false);
                return;
            case SyncTypes.Error:
                OnPlainError(inner);
                return;
            case SyncTypes.Ping:
                var ping = SyncCodec.To<PingMsg>(inner);
                if (ping != null) Send(new PongMsg { T0 = ping.T0, T1 = receivedAt, T2 = SyncClock.NowMs });
                return;
            case SyncTypes.Pong:
                var pong = SyncCodec.To<PongMsg>(inner);
                if (pong != null) Clock.AddSample(pong.T0, pong.T1, pong.T2, receivedAt);
                return;
            case SyncTypes.Result:
                var res = SyncCodec.To<ResultMsg>(inner);
                if (res != null && _pending.Remove(res.Ref, out var tcs)) tcs.TrySetResult(res);
                return;
        }
        if (!_svc.HandleMessage(this, t, inner, receivedAt))
        {
            var id = SyncCodec.IdOf(inner);
            if (id != null) Send(new ResultMsg { Ref = id, Ok = false, Code = SyncErrors.UnknownType });
        }
    }

    private void BecomeReady()
    {
        IsReady = true;
        _svc.OnReady(this);
    }

    private void OnPlainError(JsonElement obj)
    {
        var err = SyncCodec.To<ErrorMsg>(obj);
        var code = err?.Code;
        _log.I(Tag, $"peer error {code}");
        if (code == SyncErrors.PairBadPin)
        {
            _svc.OnPairingFailed(this, code, closed: false);
            return;
        }
        if (Pairing != PairRole.None || code is SyncErrors.PairLocked or SyncErrors.PairExpired or SyncErrors.PairBusy or SyncErrors.PairRejected or SyncErrors.PairIncompatible)
            _svc.OnPairingFailed(this, code, closed: true);
        else
            _svc.OnPeerError(this, code);
        if (SyncErrors.Closes(code)) Close(null, sendBye: false);
    }

    // ── Pairing (section 4) ────────────────────────────────────────────────

    private void StartPairAsRequester()
    {
        Pairing = PairRole.Requester;
        Channel = null;
        RequesterNonce = SyncCrypto.RandomHex();
        SendPlain(new PairRequestMsg { Nonce = RequesterNonce, Pv = SyncProtocol.PairingVersion });
        _svc.OnPairingStarted(this);
    }

    private void OnPairRequest(JsonElement obj)
    {
        var req = SyncCodec.To<PairRequestMsg>(obj);
        if (req == null || !SyncCrypto.IsHex(req.Nonce, 32) || IsReady)
        {
            Close(SyncErrors.BadRequest);
            return;
        }
        // Pairing-handshake version gate (docs section 4): an old peer sends no
        // `pv`, a future one sends a different number — refuse cleanly instead of
        // failing proofs against an incompatible code format.
        if (req.Pv != SyncProtocol.PairingVersion)
        {
            Close(SyncErrors.PairIncompatible);
            return;
        }
        if (!_svc.CanAcceptPairing(this))
        {
            Close(_svc.IsPairingBusy(this) ? SyncErrors.PairBusy : SyncErrors.PairRejected);
            return;
        }
        // Abandon our own pending auth attempt: the peer wants to (re-)pair.
        Channel = null;
        _sentAuth = _recvAuth = false;
        Pairing = PairRole.Responder;
        RequesterNonce = req.Nonce;
        var responder = new PairingResponder(_svc.MyId, PeerId!, req.Nonce, SyncClock.NowMs);
        Responder = responder;
        ResponderNonce = responder.ResponderNonce;
        _ = Task.Run(responder.DeriveKey).ContinueWith(_ => _ui.InvokeAsync(() =>
        {
            if (IsClosed || Responder != responder) return;
            SendPlain(new PairChallengeMsg { Nonce = responder.ResponderNonce, Pv = SyncProtocol.PairingVersion });
            _svc.OnPairingStarted(this);
        }), TaskScheduler.Default);
    }

    private void OnPairChallenge(JsonElement obj)
    {
        var ch = SyncCodec.To<PairChallengeMsg>(obj);
        if (Pairing != PairRole.Requester || ch == null || !SyncCrypto.IsHex(ch.Nonce, 32))
        {
            Close(SyncErrors.BadRequest);
            return;
        }
        if (ch.Pv != SyncProtocol.PairingVersion)
        {
            _svc.OnPairingFailed(this, SyncErrors.PairIncompatible, closed: true);
            Close(SyncErrors.PairIncompatible);
            return;
        }
        ResponderNonce = ch.Nonce;
        _svc.OnPinRequired(this);
    }

    /// <summary>Requester: the user typed the code shown on the other device.</summary>
    public async Task SubmitPinAsync(string input)
    {
        if (Pairing != PairRole.Requester || ResponderNonce == null || IsClosed) return;
        var code = SyncCrypto.NormalizePairCode(input);
        if (code == null) return;
        var myId = _svc.MyId;
        var peer = PeerId!;
        var nr = RequesterNonce!;
        var ns = ResponderNonce;
        var key = await Task.Run(() => SyncCrypto.DeriveKey(code, myId, peer, nr, ns));
        if (IsClosed) return;
        if (_requesterKey != null) CryptographicOperations.ZeroMemory(_requesterKey);
        _requesterKey = key;
        SendPlain(new PairConfirmMsg { Proof = SyncCrypto.ConfirmProof(key, myId) });
    }

    private void OnPairConfirm(JsonElement obj)
    {
        var c = SyncCodec.To<PairConfirmMsg>(obj);
        if (Pairing != PairRole.Responder || Responder == null || c == null)
        {
            Close(SyncErrors.BadRequest);
            return;
        }
        switch (Responder.Check(c.Proof, SyncClock.NowMs))
        {
            case PinCheck.Ok:
                // Check() already burned the code (1 success = code spent); the
                // key survives — it becomes THE pairing key.
                SendPlain(new PairOkMsg { Proof = Responder.OkProof() });
                var key = Responder.Key!;
                Pairing = PairRole.None;
                Responder = null;
                _svc.OnPaired(this, key);
                BeginAuth(key);
                return;
            case PinCheck.BadCode:
                SendPlain(new ErrorMsg { Code = SyncErrors.PairBadPin });
                return;
            case PinCheck.Locked:
                // 3rd wrong proof: Check() burned code AND key (K-26).
                Pairing = PairRole.None;
                Responder = null;
                _svc.OnPairingFailed(this, SyncErrors.PairLocked, closed: true);
                Close(SyncErrors.PairLocked);
                return;
            default:
                Pairing = PairRole.None;
                Responder = null;
                _svc.OnPairingFailed(this, SyncErrors.PairExpired, closed: true);
                Close(SyncErrors.PairExpired);
                return;
        }
    }

    private void OnPairOk(JsonElement obj)
    {
        var ok = SyncCodec.To<PairOkMsg>(obj);
        if (Pairing != PairRole.Requester || _requesterKey == null || ok == null)
        {
            Close(SyncErrors.BadRequest);
            return;
        }
        var expected = SyncCrypto.OkProof(_requesterKey, PeerId!);
        if (!SyncCrypto.ConstantTimeEquals(expected, (ok.Proof ?? "").ToLowerInvariant()))
        {
            // The responder didn't prove the same key: never store it.
            _svc.OnPairingFailed(this, SyncErrors.AuthFailed, closed: true);
            Close(SyncErrors.AuthFailed);
            return;
        }
        var key = _requesterKey;
        _requesterKey = null;
        Pairing = PairRole.None;
        _svc.OnPaired(this, key);
        BeginAuth(key);
    }

    /// <summary>User cancelled on this side: bye and close.</summary>
    public void CancelPairing()
    {
        if (Pairing == PairRole.None) return;
        Pairing = PairRole.None;
        Responder = null;
        Close(null, sendBye: true);
    }

    public bool PinExpired(long now) => Responder?.IsExpired(now) == true;
}
