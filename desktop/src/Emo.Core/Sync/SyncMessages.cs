using System.Text.Json.Serialization;
using Emo.Core.Models;

namespace Emo.Core.Sync;

/// <summary>
/// Wire DTOs. Property declaration order is the serialization order, and the
/// codec names them camelCase (T -> "t", T0 -> "t0", DeviceId -> "deviceId").
/// <c>t</c> is a get-only constant so it is written but never read back.
/// Optional fields are nullable and omitted when null ("missing = default").
/// </summary>
public interface ISyncMessage
{
    string T { get; }
}

/// <summary>Section 6.3. <see cref="Id"/> is "&lt;owner&gt;_&lt;audio&gt;" or "" for a local track shown in state.</summary>
public sealed class TrackDto
{
    public string Id { get; set; } = "";
    public string? Title { get; set; }
    public string? Artist { get; set; }
    public long DurationMs { get; set; }
    public string? CoverUrl { get; set; }

    /// <summary>A VK id another device can resolve itself (never <c>local:</c>).</summary>
    [JsonIgnore]
    public bool IsPlayable => VkIds.IsTrackId(Id);

    public static TrackDto From(Track t) => new()
    {
        Id = VkIds.IsTrackId(t.Id) ? t.Id : "",
        Title = t.Title,
        Artist = t.Artist,
        DurationMs = Math.Max(0, t.DurationSec) * 1000L,
        // Only a plain https URL leaves the device: never a stream URL, token or file path.
        CoverUrl = t.CoverUrl != null && t.CoverUrl.StartsWith("https://", StringComparison.OrdinalIgnoreCase) ? t.CoverUrl : ""
    };

    /// <summary>
    /// The receiving side resolves the stream itself (audio.getById), so no
    /// stream URL is carried — and none must ever be sent.
    /// </summary>
    public Track ToTrack() => new(
        Id,
        string.IsNullOrEmpty(Title) ? "Без названия" : Title!,
        Artist ?? "",
        (int)Math.Clamp(DurationMs / 1000, 0, int.MaxValue),
        string.IsNullOrEmpty(CoverUrl) ? null : CoverUrl,
        StreamUrl: null);
}

public sealed class BeaconMsg : ISyncMessage
{
    public string T => SyncTypes.Beacon;
    public int V { get; set; } = SyncProtocol.Version;
    public string App { get; set; } = SyncProtocol.App;
    public string DeviceId { get; set; } = "";
    public string Name { get; set; } = "";
    public string Platform { get; set; } = SyncProtocol.Platform;
    public int TcpPort { get; set; } = SyncProtocol.TcpPort;
    public bool Probe { get; set; }
}

public sealed class HelloMsg : ISyncMessage
{
    public string T => SyncTypes.Hello;
    public int V { get; set; } = SyncProtocol.Version;
    public string DeviceId { get; set; } = "";
    public string Name { get; set; } = "";
    public string Platform { get; set; } = SyncProtocol.Platform;
    public string? AppVersion { get; set; }
    public string Nonce { get; set; } = "";
    public bool Paired { get; set; }
    public long Ts { get; set; }
}

public sealed class PairRequestMsg : ISyncMessage
{
    public string T => SyncTypes.PairRequest;
    public string Nonce { get; set; } = "";
    /// <summary>Pairing handshake version (docs section 4). Null when absent — an old peer.</summary>
    public int? Pv { get; set; }
}

public sealed class PairChallengeMsg : ISyncMessage
{
    public string T => SyncTypes.PairChallenge;
    public string Nonce { get; set; } = "";
    /// <summary>Pairing handshake version (docs section 4). Null when absent — an old peer.</summary>
    public int? Pv { get; set; }
}

public sealed class PairConfirmMsg : ISyncMessage
{
    public string T => SyncTypes.PairConfirm;
    public string Proof { get; set; } = "";
}

public sealed class PairOkMsg : ISyncMessage
{
    public string T => SyncTypes.PairOk;
    public string Proof { get; set; } = "";
}

public sealed class AuthMsg : ISyncMessage
{
    public string T => SyncTypes.Auth;
}

public sealed class ByeMsg : ISyncMessage
{
    public string T => SyncTypes.Bye;
}

public sealed class ErrorMsg : ISyncMessage
{
    public string T => SyncTypes.Error;
    public string Code { get; set; } = "";
    public string? Message { get; set; }
}

public sealed class ResultMsg : ISyncMessage
{
    public string T => SyncTypes.Result;
    public string Ref { get; set; } = "";
    public bool Ok { get; set; }
    public string? Code { get; set; }
    public string? Message { get; set; }
}

public sealed class PingMsg : ISyncMessage
{
    public string T => SyncTypes.Ping;
    public long T0 { get; set; }
}

public sealed class PongMsg : ISyncMessage
{
    public string T => SyncTypes.Pong;
    public long T0 { get; set; }
    public long T1 { get; set; }
    public long T2 { get; set; }
}

public sealed class SubscribeMsg : ISyncMessage
{
    public string T => SyncTypes.Subscribe;
    public bool On { get; set; }
}

public sealed class FollowMsg : ISyncMessage
{
    public string T => SyncTypes.Follow;
    public bool On { get; set; }
}

public sealed class StateMsg : ISyncMessage
{
    public string T => SyncTypes.State;
    public string Reason { get; set; } = SyncReasons.Change;

    /// <summary>null = nothing loaded; always written so the peer sees an explicit null.</summary>
    [JsonIgnore(Condition = JsonIgnoreCondition.Never)]
    public TrackDto? Track { get; set; }

    public bool Playing { get; set; }
    public long PositionMs { get; set; }
    public long AtMs { get; set; }
    public int QueueIndex { get; set; }
    public int QueueLength { get; set; }

    /// <summary>0 off, 1 all, 2 one (NOT the same numbering as <see cref="RepeatMode"/>).</summary>
    public int Repeat { get; set; }

    public bool Shuffle { get; set; }
    public bool LocalTrack { get; set; }
}

public sealed class CmdMsg : ISyncMessage
{
    public string T => SyncTypes.Cmd;
    public string? Id { get; set; }
    public string Action { get; set; } = "";
    public long? PositionMs { get; set; }
}

public sealed class PlayQueueMsg : ISyncMessage
{
    public string T => SyncTypes.PlayQueue;
    public string? Id { get; set; }
    public string Reason { get; set; } = SyncReasons.Remote;
    public List<TrackDto> Tracks { get; set; } = new();
    public int Index { get; set; }
    public long PositionMs { get; set; }
    public long AtMs { get; set; }
    public bool Live { get; set; }
}

public sealed class HandoffPullMsg : ISyncMessage
{
    public string T => SyncTypes.HandoffPull;
    public string? Id { get; set; }
}

/// <summary>Section 5 outer frame. <see cref="P"/> is the inner JSON as a string; the MAC covers exactly it.</summary>
public sealed class SignedFrame
{
    public long Seq { get; set; }
    public long Ts { get; set; }
    public string P { get; set; } = "";
    public string Mac { get; set; } = "";
}
