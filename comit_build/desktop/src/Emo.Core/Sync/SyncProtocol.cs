namespace Emo.Core.Sync;

/// <summary>
/// Constants of the EMO LAN sync protocol v1 (docs/lan-sync-protocol.md).
/// Both platforms must agree on every value here byte-for-byte.
/// </summary>
public static class SyncProtocol
{
    public const int Version = 1;
    public const string App = "emo-sync";
    public const string Platform = "windows";

    public const int DiscoveryPort = 47801;
    public const int TcpPort = 47802;

    public const int BeaconIntervalMs = 3_000;
    public const int DiscoveryExpiryMs = 10_000;
    public const int MaxDatagramBytes = 2048;

    /// <summary>Max line length excluding the trailing '\n'.</summary>
    public const int MaxLineBytes = 65536;

    public const int HelloTimeoutMs = 10_000;
    public const int ReadyIdleTimeoutMs = 60_000;
    public const int UnauthTimeoutMs = 180_000;
    public const int MaxUnauthConnections = 8;
    public const int AutoConnectMaxDelayMs = 1_500;

    /// <summary>Pairing code TTL: 5 minutes from generation (docs section 4).</summary>
    public const int PairCodeTtlMs = 300_000;
    public const int MaxPairAttempts = 3;
    /// <summary>Pairing handshake version carried in `pv` (pair_request/pair_challenge).</summary>
    public const int PairingVersion = 2;

    public const long TsWindowMs = 120_000;

    public const int HeartbeatMs = 2_000;
    public const int PingBurstCount = 4;
    public const int PingBurstSpacingMs = 250;
    public const int PingFollowIntervalMs = 10_000;
    public const int PingIdleIntervalMs = 20_000;

    public const int MaxQueueTracks = 150;
    public const int MaxQueueBefore = 50;

    public const int MaxNameLength = 64;
}

/// <summary>Section 7 error codes.</summary>
public static class SyncErrors
{
    public const string BadJson = "bad_json";
    public const string FrameTooLarge = "frame_too_large";
    public const string UnsupportedVersion = "unsupported_version";
    public const string NotPaired = "not_paired";
    public const string AuthFailed = "auth_failed";
    public const string BadFrame = "bad_frame";
    public const string BadMac = "bad_mac";
    public const string Replay = "replay";
    public const string DuplicateConnection = "duplicate_connection";
    public const string PairBadPin = "pair_bad_pin";
    public const string PairLocked = "pair_locked";
    public const string PairExpired = "pair_expired";
    public const string PairBusy = "pair_busy";
    public const string PairRejected = "pair_rejected";
    public const string PairIncompatible = "pair_incompatible";
    public const string UnknownType = "unknown_type";
    public const string BadRequest = "bad_request";
    public const string NotReady = "not_ready";
    public const string LocalTrack = "local_track";
    public const string NothingPlaying = "nothing_playing";

    /// <summary>Codes after which the sender closes the connection (table in section 7).</summary>
    public static bool Closes(string? code) => code switch
    {
        PairBadPin or UnknownType or BadRequest or NotReady or LocalTrack or NothingPlaying => false,
        _ => true
    };

    /// <summary>Russian text for the UI.</summary>
    public static string Describe(string? code) => code switch
    {
        NotPaired => "Устройство забыло сопряжение, сопрягите заново",
        AuthFailed or BadMac => "Ключ сопряжения не подошёл — сопрягите устройства заново",
        UnsupportedVersion => "Версии приложений несовместимы — обновите EMO",
        DuplicateConnection => "Повторное подключение закрыто",
        PairBadPin => "Неверный код сопряжения",
        PairLocked => "Слишком много неверных попыток — начните сопряжение заново",
        PairExpired => "Код сопряжения устарел — начните сопряжение заново",
        PairBusy => "На устройстве уже идёт другое сопряжение",
        PairRejected => "Откройте EMO на телефоне и повторите сопряжение",
        PairIncompatible => "Версия сопряжения не совпадает — обновите EMO на обоих устройствах",
        NotReady => "Плеер на устройстве сейчас недоступен — откройте EMO",
        LocalTrack => "Локальный трек недоступен на другом устройстве",
        NothingPlaying => "На устройстве ничего не играет",
        FrameTooLarge => "Слишком большое сообщение",
        "closed" => "Соединение с устройством прервано",
        _ => "Ошибка синхронизации" + (string.IsNullOrEmpty(code) ? "" : $" ({code})")
    };
}

/// <summary>Inner message <c>t</c> values.</summary>
public static class SyncTypes
{
    public const string Beacon = "beacon";
    public const string Hello = "hello";
    public const string PairRequest = "pair_request";
    public const string PairChallenge = "pair_challenge";
    public const string PairConfirm = "pair_confirm";
    public const string PairOk = "pair_ok";
    public const string Auth = "auth";
    public const string Bye = "bye";
    public const string Error = "error";
    public const string Result = "result";
    public const string Ping = "ping";
    public const string Pong = "pong";
    public const string Subscribe = "subscribe";
    public const string State = "state";
    public const string Cmd = "cmd";
    public const string PlayQueue = "play_queue";
    public const string HandoffPull = "handoff_pull";
    public const string Follow = "follow";

    /// <summary>Plain (unsigned) lines allowed on an unauthenticated connection (3.1).</summary>
    public static bool AllowedUnauthenticated(string? t) =>
        t is PairRequest or PairChallenge or PairConfirm or PairOk or Error or Bye;
}

public static class SyncActions
{
    public const string Play = "play";
    public const string Pause = "pause";
    public const string Toggle = "toggle";
    public const string Next = "next";
    public const string Prev = "prev";
    public const string Seek = "seek";

    public static bool IsKnown(string? a) => a is Play or Pause or Toggle or Next or Prev or Seek;
}

public static class SyncReasons
{
    public const string Change = "change";
    public const string Seek = "seek";
    public const string Heartbeat = "heartbeat";
    public const string Reply = "reply";
    public const string Remote = "remote";
    public const string Handoff = "handoff";
}
