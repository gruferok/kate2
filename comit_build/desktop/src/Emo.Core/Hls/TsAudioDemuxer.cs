namespace Emo.Core.Hls;

public enum AudioCodec { Unknown, Aac, Mp3 }

public static class AudioCodecExtensions
{
    /// <summary>File extension Media Foundation opens natively on Windows 10.</summary>
    public static string FileExtension(this AudioCodec c) => c switch
    {
        AudioCodec.Aac => "aac",
        _ => "mp3"
    };
}

/// <summary>
/// Streaming MPEG-TS → elementary audio stream extractor.
///
/// VK's HLS segments are MPEG-TS carrying either ADTS AAC (stream_type 0x0F)
/// or MPEG-1/2 audio (0x03/0x04, in practice MP3 — the mobile client learned
/// this when remuxing "AAC" produced files that died after two seconds).
/// Both elementary streams are self-framing, so concatenating the PES
/// payloads of the audio PID yields a valid .aac (ADTS) or .mp3 file with no
/// re-encode — nothing to decode, near-zero CPU.
///
/// Feed() accepts arbitrary chunk boundaries (a TS packet may straddle two
/// Feed calls) and resynchronises on the 0x47 sync byte after garbage.
/// Between HLS segments call EndSegment(): segments are self-contained TS
/// files, so nothing may carry over from one into the next.
/// </summary>
public sealed class TsAudioDemuxer
{
    private const int PacketSize = 188;

    private readonly Stream _output;
    private readonly byte[] _carry = new byte[PacketSize];
    private int _carryLen;

    private int _pmtPid = -1;
    private int _audioPid = -1;
    private bool _codecFromPmt;
    // continuity_counter of the last payload packet on the audio PID, -1 = unknown.
    private int _lastAudioCc = -1;

    // PES reassembly state for the audio PID.
    private enum PesState { Idle, Header, Payload, Skip }
    private PesState _pes = PesState.Idle;
    private readonly byte[] _pesHeader = new byte[9 + 255];
    private int _pesHeaderLen;
    private int _pesHeaderNeed;

    // Codec sniffing when there is no PMT to tell us.
    private readonly byte[] _sniff = new byte[4];
    private int _sniffLen;

    public TsAudioDemuxer(Stream output) => _output = output;

    public AudioCodec Codec { get; private set; } = AudioCodec.Unknown;
    public long BytesWritten { get; private set; }
    public long PacketsProcessed { get; private set; }
    public long BytesSkippedForSync { get; private set; }
    public long DuplicatePacketsSkipped { get; private set; }
    public int AudioPid => _audioPid;

    public void Feed(ReadOnlySpan<byte> data)
    {
        var i = 0;
        if (_carryLen > 0)
        {
            var take = Math.Min(PacketSize - _carryLen, data.Length);
            data[..take].CopyTo(_carry.AsSpan(_carryLen));
            _carryLen += take;
            i = take;
            if (_carryLen < PacketSize) return;
            ProcessPacket(_carry);
            _carryLen = 0;
        }
        while (i < data.Length)
        {
            if (data[i] != HlsCrypto.TsSync)
            {
                i++;
                BytesSkippedForSync++;
                continue;
            }
            if (data.Length - i < PacketSize)
            {
                data[i..].CopyTo(_carry);
                _carryLen = data.Length - i;
                break;
            }
            ProcessPacket(data.Slice(i, PacketSize));
            i += PacketSize;
        }
    }

    /// <summary>
    /// Call after each HLS segment's bytes have been fed. Every segment starts
    /// on a packet boundary, so a partial packet left at the end of one
    /// (truncated segment, padding that wasn't stripped) is garbage: carried
    /// over, it would swallow the first bytes of the next segment and with them
    /// its first packet — usually the PAT or a PES start. The continuity
    /// counter is forgotten too: packagers that mux segments independently
    /// restart it, and a coincidental match across the boundary must not drop
    /// a real packet as a "duplicate".
    /// </summary>
    public void EndSegment()
    {
        _carryLen = 0;
        _lastAudioCc = -1;
    }

    /// <summary>Call after the last Feed. A trailing partial packet is discarded (it can't be complete).</summary>
    public void Complete()
    {
        _carryLen = 0;
        _output.Flush();
    }

    private void ProcessPacket(ReadOnlySpan<byte> p)
    {
        PacketsProcessed++;
        var tei = (p[1] & 0x80) != 0;
        if (tei) return;
        var pusi = (p[1] & 0x40) != 0;
        var pid = ((p[1] & 0x1F) << 8) | p[2];
        var afc = (p[3] >> 4) & 0x3;
        if (afc == 0 || afc == 2) return; // reserved / adaptation field only
        var offset = 4;
        if (afc == 3)
        {
            offset += 1 + p[4];
            if (offset >= PacketSize) return;
        }
        var payload = p[offset..];

        if (pid == 0)
        {
            if (pusi) ParsePat(payload);
            return;
        }
        if (pid == _pmtPid)
        {
            if (pusi) ParsePmt(payload);
            return;
        }
        if (pid == 0x1FFF) return; // null packet

        if (_audioPid < 0)
        {
            // No PMT (yet): adopt the first PID that starts an audio PES.
            if (pusi && payload.Length >= 4 && payload[0] == 0 && payload[1] == 0 && payload[2] == 1 &&
                payload[3] is >= 0xC0 and <= 0xDF)
            {
                _audioPid = pid;
            }
            else return;
        }
        if (pid != _audioPid) return;

        // ISO 13818-1 allows a packet to be sent twice in a row with the same
        // continuity_counter; without this check its payload would be written
        // twice and corrupt the frame it lands in. Only payload-bearing packets
        // reach here (afc 1/3), which are exactly the ones that advance the CC.
        // A set discontinuity_indicator legitimately resets the counter.
        var cc = p[3] & 0x0F;
        var discontinuity = afc == 3 && p[4] > 0 && (p[5] & 0x80) != 0;
        if (cc == _lastAudioCc && !discontinuity)
        {
            DuplicatePacketsSkipped++;
            return;
        }
        _lastAudioCc = cc;
        HandleAudioPayload(payload, pusi);
    }

    private static ReadOnlySpan<byte> SectionAfterPointer(ReadOnlySpan<byte> payload)
    {
        if (payload.Length < 1) return ReadOnlySpan<byte>.Empty;
        var pointer = payload[0];
        return 1 + pointer < payload.Length ? payload[(1 + pointer)..] : ReadOnlySpan<byte>.Empty;
    }

    private void ParsePat(ReadOnlySpan<byte> payload)
    {
        var s = SectionAfterPointer(payload);
        if (s.Length < 8 || s[0] != 0x00) return;
        var sectionLength = ((s[1] & 0x0F) << 8) | s[2];
        var end = Math.Min(3 + sectionLength - 4, s.Length); // minus CRC32
        for (var i = 8; i + 4 <= end; i += 4)
        {
            var program = (s[i] << 8) | s[i + 1];
            var pid = ((s[i + 2] & 0x1F) << 8) | s[i + 3];
            if (program != 0)
            {
                _pmtPid = pid;
                return;
            }
        }
    }

    private void ParsePmt(ReadOnlySpan<byte> payload)
    {
        var s = SectionAfterPointer(payload);
        if (s.Length < 12 || s[0] != 0x02) return;
        var sectionLength = ((s[1] & 0x0F) << 8) | s[2];
        var end = Math.Min(3 + sectionLength - 4, s.Length);
        var programInfoLength = ((s[10] & 0x0F) << 8) | s[11];
        var i = 12 + programInfoLength;
        while (i + 5 <= end)
        {
            var streamType = s[i];
            var pid = ((s[i + 1] & 0x1F) << 8) | s[i + 2];
            var esInfoLength = ((s[i + 3] & 0x0F) << 8) | s[i + 4];
            var codec = streamType switch
            {
                0x0F => AudioCodec.Aac,
                0x03 or 0x04 => AudioCodec.Mp3,
                _ => AudioCodec.Unknown
            };
            if (codec != AudioCodec.Unknown)
            {
                if (_audioPid != pid && BytesWritten == 0)
                {
                    _audioPid = pid;
                    _pes = PesState.Idle;
                    _lastAudioCc = -1;
                }
                if (pid == _audioPid)
                {
                    Codec = codec;
                    _codecFromPmt = true;
                }
                return;
            }
            i += 5 + esInfoLength;
        }
    }

    private void HandleAudioPayload(ReadOnlySpan<byte> payload, bool pusi)
    {
        if (pusi)
        {
            _pes = PesState.Header;
            _pesHeaderLen = 0;
            _pesHeaderNeed = 9;
        }
        if (_pes is PesState.Idle or PesState.Skip) return;

        if (_pes == PesState.Header)
        {
            // PES headers practically always fit one packet, but a stream cut at
            // an odd place may split them — so accumulate instead of assuming.
            while (payload.Length > 0 && _pesHeaderLen < _pesHeaderNeed)
            {
                var take = Math.Min(_pesHeaderNeed - _pesHeaderLen, payload.Length);
                payload[..take].CopyTo(_pesHeader.AsSpan(_pesHeaderLen));
                _pesHeaderLen += take;
                payload = payload[take..];
                if (_pesHeaderLen == 9 && _pesHeaderNeed == 9)
                {
                    if (_pesHeader[0] != 0 || _pesHeader[1] != 0 || _pesHeader[2] != 1)
                    {
                        _pes = PesState.Skip;
                        return;
                    }
                    var streamId = _pesHeader[3];
                    if (streamId is 0xBC or 0xBE or 0xBF or 0xF0 or 0xF1 or 0xF2 or 0xF8 or 0xFF)
                    {
                        // No optional header: payload began at byte 6, which we
                        // already consumed into the header buffer — replay it.
                        _pes = PesState.Payload;
                        WriteAudio(_pesHeader.AsSpan(6, 3));
                        break;
                    }
                    _pesHeaderNeed = 9 + _pesHeader[8];
                }
            }
            if (_pes == PesState.Header)
            {
                if (_pesHeaderLen < _pesHeaderNeed) return;
                _pes = PesState.Payload;
            }
        }
        if (_pes == PesState.Payload && payload.Length > 0) WriteAudio(payload);
    }

    private void WriteAudio(ReadOnlySpan<byte> es)
    {
        if (es.Length == 0) return;
        if (!_codecFromPmt && Codec == AudioCodec.Unknown) Sniff(es);
        _output.Write(es);
        BytesWritten += es.Length;
    }

    /// <summary>
    /// Without a PMT, tell ADTS from MPEG audio by the frame header: both start
    /// with a 0xFFF sync, but ADTS has layer bits 00 while MPEG audio layers
    /// are 01..11.
    /// </summary>
    private void Sniff(ReadOnlySpan<byte> es)
    {
        foreach (var b in es)
        {
            if (_sniffLen < _sniff.Length) _sniff[_sniffLen++] = b;
            if (_sniffLen < 2) continue;
            if (_sniff[0] == 0xFF && (_sniff[1] & 0xF0) == 0xF0)
            {
                Codec = (_sniff[1] & 0x06) == 0 ? AudioCodec.Aac : AudioCodec.Mp3;
                return;
            }
            if (_sniff[0] == 0xFF && (_sniff[1] & 0xE0) == 0xE0)
            {
                Codec = AudioCodec.Mp3; // MPEG-2.5 sync (0xFFE)
                return;
            }
            // Not at a frame boundary yet; slide the window.
            _sniff[0] = _sniff[1];
            _sniffLen = 1;
        }
    }
}
