using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace Emo.Core.Sync;

/// <summary>
/// System.Text.Json codec for the line protocol. Output is compact, camelCase,
/// and uses the relaxed encoder so quotes inside <c>p</c> come out as <c>\"</c>
/// and Cyrillic stays UTF-8 (the default encoder would write <c>"</c> and
/// <c>Г</c>, tripling the size of a 150-track queue against the 64 KB cap).
/// Unknown fields are ignored on read.
/// </summary>
public static class SyncCodec
{
    public static readonly JsonSerializerOptions Options = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
        Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
        NumberHandling = JsonNumberHandling.AllowReadingFromString,
        WriteIndented = false
    };

    public static string Serialize(ISyncMessage msg) => JsonSerializer.Serialize(msg, msg.GetType(), Options);

    public static string Serialize(SignedFrame frame) => JsonSerializer.Serialize(frame, Options);

    public static int Utf8Length(string s) => Encoding.UTF8.GetByteCount(s);

    /// <summary>Parses one line; false for anything that is not a JSON object.</summary>
    public static bool TryParseObject(string line, out JsonElement root)
    {
        root = default;
        try
        {
            using var doc = JsonDocument.Parse(line);
            if (doc.RootElement.ValueKind != JsonValueKind.Object) return false;
            root = doc.RootElement.Clone();
            return true;
        }
        catch (JsonException)
        {
            return false;
        }
    }

    public static string? TypeOf(JsonElement obj) =>
        obj.ValueKind == JsonValueKind.Object && obj.TryGetProperty("t", out var t) && t.ValueKind == JsonValueKind.String ? t.GetString() : null;

    public static string? IdOf(JsonElement obj) =>
        obj.ValueKind == JsonValueKind.Object && obj.TryGetProperty("id", out var t) && t.ValueKind == JsonValueKind.String ? t.GetString() : null;

    /// <summary>Typed view of an already-parsed object; null when the shape doesn't bind.</summary>
    public static T? To<T>(JsonElement obj) where T : class
    {
        try
        {
            return obj.Deserialize<T>(Options);
        }
        catch (Exception e) when (e is JsonException or InvalidOperationException or NotSupportedException)
        {
            return null;
        }
    }

    public static T? Parse<T>(string json) where T : class =>
        TryParseObject(json, out var root) ? To<T>(root) : null;

    /// <summary>A signed frame needs integer seq/ts and string p/mac; anything else is <c>bad_frame</c>.</summary>
    public static SignedFrame? TryFrame(JsonElement obj)
    {
        if (obj.ValueKind != JsonValueKind.Object) return null;
        if (!obj.TryGetProperty("seq", out var seq) || seq.ValueKind != JsonValueKind.Number || !seq.TryGetInt64(out var seqV)) return null;
        if (!obj.TryGetProperty("ts", out var ts) || ts.ValueKind != JsonValueKind.Number || !ts.TryGetInt64(out var tsV)) return null;
        if (!obj.TryGetProperty("p", out var p) || p.ValueKind != JsonValueKind.String) return null;
        if (!obj.TryGetProperty("mac", out var mac) || mac.ValueKind != JsonValueKind.String) return null;
        return new SignedFrame { Seq = seqV, Ts = tsV, P = p.GetString()!, Mac = mac.GetString()! };
    }

    /// <summary>Looks like a signed frame (has any frame field and no <c>t</c>) — decides plain vs signed routing.</summary>
    public static bool LooksSigned(JsonElement obj) =>
        obj.ValueKind == JsonValueKind.Object && TypeOf(obj) == null &&
        (obj.TryGetProperty("mac", out _) || obj.TryGetProperty("p", out _) || obj.TryGetProperty("seq", out _));
}

public sealed class SyncFrameTooLargeException() : Exception("line exceeds " + SyncProtocol.MaxLineBytes + " bytes");

/// <summary>
/// Reads '\n'-terminated UTF-8 lines with the protocol's 64 KB cap, tolerating
/// (and stripping) a trailing '\r'. Never buffers more than cap + one read.
/// </summary>
public sealed class SyncLineReader
{
    private readonly Stream _stream;
    private readonly int _max;
    private byte[] _buf = new byte[8192];
    private int _start, _end;

    public SyncLineReader(Stream stream, int maxLineBytes = SyncProtocol.MaxLineBytes)
    {
        _stream = stream;
        _max = maxLineBytes;
    }

    /// <returns>the next line, or null at end of stream (a partial last line is dropped).</returns>
    public async Task<string?> ReadLineAsync(CancellationToken ct = default)
    {
        var scanFrom = _start;
        while (true)
        {
            var nl = Array.IndexOf(_buf, (byte)'\n', scanFrom, _end - scanFrom);
            if (nl >= 0)
            {
                var len = nl - _start;
                if (len > 0 && _buf[nl - 1] == (byte)'\r') len--;
                if (len > _max) throw new SyncFrameTooLargeException();
                var line = Encoding.UTF8.GetString(_buf, _start, len);
                _start = nl + 1;
                if (_start == _end) _start = _end = 0;
                return line;
            }
            // +1 leaves room for a '\r' that would be stripped.
            if (_end - _start > _max + 1) throw new SyncFrameTooLargeException();
            scanFrom = _end;
            if (_end == _buf.Length)
            {
                var pending = _end - _start;
                if (_start > 0 && pending < _buf.Length / 2)
                {
                    Buffer.BlockCopy(_buf, _start, _buf, 0, pending);
                }
                else
                {
                    var bigger = new byte[Math.Min(_buf.Length * 2, _max + 2 + 8192)];
                    Buffer.BlockCopy(_buf, _start, bigger, 0, pending);
                    _buf = bigger;
                }
                scanFrom -= _start;
                _start = 0;
                _end = pending;
            }
            var n = await _stream.ReadAsync(_buf.AsMemory(_end, _buf.Length - _end), ct).ConfigureAwait(false);
            if (n <= 0) return null;
            _end += n;
        }
    }
}
