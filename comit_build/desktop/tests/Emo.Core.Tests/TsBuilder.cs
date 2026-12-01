namespace Emo.Core.Tests;

/// <summary>
/// Synthesises MPEG-TS the way a muxer would: PAT → PMT → PES packets split
/// across 188-byte TS packets, the last one padded with adaptation-field
/// stuffing. Lets the demuxer be tested without any real media.
/// </summary>
internal sealed class TsBuilder
{
    public const int PmtPid = 0x1000;
    public const int AudioPid = 0x101;
    public const int Id3Pid = 0x102;

    private readonly MemoryStream _out = new();
    private readonly Dictionary<int, int> _cc = new();

    public byte[] ToArray() => _out.ToArray();

    private int NextCc(int pid)
    {
        _cc.TryGetValue(pid, out var c);
        _cc[pid] = (c + 1) & 0xF;
        return c;
    }

    /// <summary>Writes one packet; payload shorter than 184 bytes is padded via adaptation-field stuffing.</summary>
    private void Packet(int pid, bool pusi, ReadOnlySpan<byte> payload)
    {
        if (payload.Length > 184) throw new ArgumentException("payload too long");
        var p = new byte[188];
        p[0] = 0x47;
        p[1] = (byte)((pusi ? 0x40 : 0) | ((pid >> 8) & 0x1F));
        p[2] = (byte)(pid & 0xFF);
        var stuffing = 184 - payload.Length;
        var cc = NextCc(pid);
        if (stuffing == 0)
        {
            p[3] = (byte)(0x10 | cc);
            payload.CopyTo(p.AsSpan(4));
        }
        else
        {
            p[3] = (byte)(0x30 | cc);
            var afLen = stuffing - 1; // the length byte itself takes one
            p[4] = (byte)afLen;
            if (afLen > 0)
            {
                p[5] = 0x00; // flags
                for (var i = 6; i < 5 + afLen; i++) p[i] = 0xFF;
            }
            payload.CopyTo(p.AsSpan(5 + afLen));
        }
        _out.Write(p);
    }

    public TsBuilder Pat()
    {
        var s = new List<byte> { 0x00 /*pointer*/, 0x00 /*table*/, 0xB0, 0x0D, 0x00, 0x01, 0xC1, 0x00, 0x00,
            0x00, 0x01, (byte)(0xE0 | (PmtPid >> 8)), (byte)(PmtPid & 0xFF), 0xDE, 0xAD, 0xBE, 0xEF };
        Packet(0, true, s.ToArray());
        return this;
    }

    /// <param name="streamType">0x0F = ADTS AAC, 0x03/0x04 = MPEG audio.</param>
    /// <param name="withId3First">list a timed-ID3 stream (0x15) before the audio, as HLS packagers do.</param>
    public TsBuilder Pmt(byte streamType, bool withId3First = false)
    {
        var es = new List<byte>();
        if (withId3First) es.AddRange(new byte[] { 0x15, (byte)(0xE0 | (Id3Pid >> 8)), Id3Pid & 0xFF, 0xF0, 0x00 });
        es.AddRange(new byte[] { streamType, (byte)(0xE0 | (AudioPid >> 8)), AudioPid & 0xFF, 0xF0, 0x00 });
        var sectionLength = 9 + es.Count + 4;
        var s = new List<byte> { 0x00, 0x02, (byte)(0xB0 | (sectionLength >> 8)), (byte)sectionLength,
            0x00, 0x01, 0xC1, 0x00, 0x00, (byte)(0xE0 | (AudioPid >> 8)), AudioPid & 0xFF, 0xF0, 0x00 };
        s.AddRange(es);
        s.AddRange(new byte[] { 0xDE, 0xAD, 0xBE, 0xEF });
        Packet(PmtPid, true, s.ToArray());
        return this;
    }

    /// <summary>One PES (with a PTS header) carrying <paramref name="es"/>, split across packets.</summary>
    public TsBuilder Pes(byte[] es, int pid = AudioPid, byte streamId = 0xC0)
    {
        var header = new byte[] { 0x00, 0x00, 0x01, streamId, 0x00, 0x00, 0x80, 0x80, 0x05, 0x21, 0x00, 0x01, 0x00, 0x01 };
        var pes = new byte[header.Length + es.Length];
        header.CopyTo(pes, 0);
        es.CopyTo(pes, header.Length);
        var len = pes.Length - 6;
        if (len <= 0xFFFF)
        {
            pes[4] = (byte)(len >> 8);
            pes[5] = (byte)len;
        }
        var off = 0;
        var first = true;
        while (off < pes.Length)
        {
            var n = Math.Min(184, pes.Length - off);
            Packet(pid, first, pes.AsSpan(off, n));
            first = false;
            off += n;
        }
        return this;
    }

    public TsBuilder Raw(params byte[] bytes)
    {
        _out.Write(bytes);
        return this;
    }

    /// <summary>Deterministic fake ADTS frames (sync 0xFFF1) of varying size.</summary>
    public static byte[] FakeAdts(int frames, int seed)
    {
        var rnd = new Random(seed);
        var ms = new MemoryStream();
        for (var f = 0; f < frames; f++)
        {
            var size = 7 + rnd.Next(50, 600);
            var frame = new byte[size];
            rnd.NextBytes(frame);
            frame[0] = 0xFF;
            frame[1] = 0xF1;
            ms.Write(frame);
        }
        return ms.ToArray();
    }

    /// <summary>Deterministic fake MPEG-1 Layer III frames (sync 0xFFFB).</summary>
    public static byte[] FakeMp3(int frames, int seed)
    {
        var rnd = new Random(seed);
        var ms = new MemoryStream();
        for (var f = 0; f < frames; f++)
        {
            var frame = new byte[417];
            rnd.NextBytes(frame);
            frame[0] = 0xFF;
            frame[1] = 0xFB;
            ms.Write(frame);
        }
        return ms.ToArray();
    }
}
