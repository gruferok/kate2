using System.Text;

namespace Emo.Core.Storage;

/// <summary>
/// Minimal ID3v2.3 tag (title + artist) prepended to downloaded MP3s, so
/// Explorer, the Win10 media overlay and other players show proper metadata
/// for files demuxed from HLS (the TS stream carries none).
/// </summary>
public static class Id3Tag
{
    public static byte[] Build(string? title, string? artist)
    {
        using var frames = new MemoryStream();
        WriteTextFrame(frames, "TIT2", title);
        WriteTextFrame(frames, "TPE1", artist);
        var body = frames.ToArray();
        var tag = new byte[10 + body.Length];
        tag[0] = (byte)'I'; tag[1] = (byte)'D'; tag[2] = (byte)'3';
        tag[3] = 3; // v2.3
        tag[4] = 0;
        tag[5] = 0; // flags
        WriteSyncSafe(tag.AsSpan(6, 4), body.Length);
        body.CopyTo(tag, 10);
        return tag;
    }

    private static void WriteTextFrame(Stream s, string id, string? text)
    {
        if (string.IsNullOrEmpty(text)) return;
        // Encoding 1 = UTF-16 with BOM: the v2.3 way to carry Cyrillic safely.
        var payload = new List<byte> { 1 };
        payload.AddRange(Encoding.Unicode.GetPreamble());
        payload.AddRange(Encoding.Unicode.GetBytes(text));
        var header = new byte[10];
        Encoding.ASCII.GetBytes(id).CopyTo(header, 0);
        // v2.3 frame sizes are plain big-endian (not sync-safe).
        header[4] = (byte)(payload.Count >> 24);
        header[5] = (byte)(payload.Count >> 16);
        header[6] = (byte)(payload.Count >> 8);
        header[7] = (byte)payload.Count;
        s.Write(header);
        s.Write(payload.ToArray());
    }

    private static void WriteSyncSafe(Span<byte> dst, int value)
    {
        dst[0] = (byte)((value >> 21) & 0x7F);
        dst[1] = (byte)((value >> 14) & 0x7F);
        dst[2] = (byte)((value >> 7) & 0x7F);
        dst[3] = (byte)(value & 0x7F);
    }

    public static int ReadSyncSafe(ReadOnlySpan<byte> src) =>
        (src[0] << 21) | (src[1] << 14) | (src[2] << 7) | src[3];
}
