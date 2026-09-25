using System.Security.Cryptography;
using Emo.Core.Hls;
using Emo.Core.Models;
using Emo.Core.Storage;

namespace Emo.Core.Tests;

/// <summary>Regression tests for the audited HLS / storage defects.</summary>
public class HlsCryptoPaddingTests
{
    private static byte[] WholePackets(int packets)
    {
        var plain = new byte[188 * packets];
        for (var i = 0; i < plain.Length; i += 188) plain[i] = 0x47;
        return plain;
    }

    [Fact]
    public void Unpadded_segment_ending_in_valid_looking_padding_keeps_its_tail()
    {
        var key = RandomNumberGenerator.GetBytes(16);
        var iv = RandomNumberGenerator.GetBytes(16);
        using var aes = Aes.Create();
        aes.Key = key;
        var plain = WholePackets(4); // 752 bytes = 47 AES blocks, needs no padding
        plain[^1] = 0x01; // what a PKCS#7-first decrypt would eat as a 1-byte pad
        Assert.Equal(plain, HlsCrypto.DecryptAes128Cbc(key, iv, aes.EncryptCbc(plain, iv, PaddingMode.None)));

        plain[^2] = 0x02;
        plain[^1] = 0x02;
        Assert.Equal(plain, HlsCrypto.DecryptAes128Cbc(key, iv, aes.EncryptCbc(plain, iv, PaddingMode.None)));
    }

    [Theory]
    [InlineData(3)] // 564 bytes → 12-byte pad
    [InlineData(4)] // 752 bytes → a whole 16-byte padding block
    public void Padded_segment_is_stripped_to_whole_packets(int packets)
    {
        var key = RandomNumberGenerator.GetBytes(16);
        var iv = RandomNumberGenerator.GetBytes(16);
        using var aes = Aes.Create();
        aes.Key = key;
        var plain = WholePackets(packets);
        plain[^1] = 0x01;
        Assert.Equal(plain, HlsCrypto.DecryptAes128Cbc(key, iv, aes.EncryptCbc(plain, iv, PaddingMode.PKCS7)));
    }
}

public class TsDemuxerRobustnessTests
{
    private const int P = 188;

    [Fact]
    public void Duplicate_ts_packet_is_written_once()
    {
        var es = TsBuilder.FakeAdts(20, 8);
        var ts = new TsBuilder().Pat().Pmt(0x0F).Pes(es).ToArray();
        // Packet 3 is the second audio packet (0 PAT, 1 PMT, 2 PES start); send
        // it twice in a row with the same CC, as ISO 13818-1 permits.
        var dup = ts[..(4 * P)].Concat(ts[(3 * P)..(4 * P)]).Concat(ts[(4 * P)..]).ToArray();
        var ms = new MemoryStream();
        var demux = new TsAudioDemuxer(ms);
        demux.Feed(dup);
        demux.Complete();
        Assert.Equal(es, ms.ToArray());
        Assert.Equal(1, demux.DuplicatePacketsSkipped);
    }

    [Fact]
    public void Segment_boundary_drops_partial_packet_and_resets_continuity()
    {
        // A one-packet PES in segment A → its only audio packet has CC 0. Segment B
        // was muxed independently, so its first audio packet has CC 0 as well and
        // must not be mistaken for a duplicate.
        var es1 = new byte[100];
        es1[0] = 0xFF;
        es1[1] = 0xF1;
        for (var i = 2; i < es1.Length; i++) es1[i] = (byte)i;
        var es2 = TsBuilder.FakeAdts(20, 8);
        var segA = new TsBuilder().Pat().Pmt(0x0F).Pes(es1)
            .Raw(0x47, 0x01, 0x01, 0x11) // truncated audio packet left at the end of the segment
            .ToArray();
        var segB = new TsBuilder().Pat().Pmt(0x0F).Pes(es2).ToArray();

        var ms = new MemoryStream();
        var demux = new TsAudioDemuxer(ms);
        demux.Feed(segA);
        demux.EndSegment();
        demux.Feed(segB);
        demux.EndSegment();
        demux.Complete();

        Assert.Equal(es1.Concat(es2).ToArray(), ms.ToArray());
        Assert.Equal(0, demux.DuplicatePacketsSkipped);
    }
}

public class StorageFixesTests
{
    private static string NewDir()
    {
        var dir = Path.Combine(Path.GetTempPath(), "emo-fix-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        return dir;
    }

    [Fact]
    public void Truncation_never_splits_a_surrogate_pair()
    {
        var split = FileNames.Sanitize(new string('a', FileNames.MaxBaseLength - 1) + "\U0001F600tail");
        Assert.Equal(new string('a', FileNames.MaxBaseLength - 1), split);

        var fits = FileNames.Sanitize(new string('a', FileNames.MaxBaseLength - 2) + "\U0001F600tail");
        Assert.Equal(new string('a', FileNames.MaxBaseLength - 2) + "\U0001F600", fits);
    }

    [Fact]
    public void Place_stages_inside_music_dir_and_leaves_no_staging_files()
    {
        var root = NewDir();
        try
        {
            var tempDir = Path.Combine(root, "tmp");
            var musicDir = Path.Combine(root, "music");
            Directory.CreateDirectory(tempDir);
            var tmp = Path.Combine(tempDir, "x.part");
            var track = new Track("1_2", "Title", "Artist", 100, null, null);

            var aac = TsBuilder.FakeAdts(10, 3);
            File.WriteAllBytes(tmp, aac);
            var final = DownloadPlacement.Place(tmp, musicDir, track, AudioCodec.Aac);
            Assert.Equal("Artist - Title.aac", Path.GetFileName(final));
            Assert.Equal(aac, File.ReadAllBytes(final));
            Assert.False(File.Exists(tmp));

            File.WriteAllBytes(tmp, TsBuilder.FakeMp3(5, 1));
            var mp3 = DownloadPlacement.Place(tmp, musicDir, track, AudioCodec.Mp3);
            Assert.Equal("Artist - Title.mp3", Path.GetFileName(mp3));
            Assert.False(File.Exists(tmp));

            Assert.Empty(Directory.GetFiles(musicDir, "*" + DownloadPlacement.StagingSuffix));
        }
        finally
        {
            Directory.Delete(root, true);
        }
    }

    [Fact]
    public void Failed_place_leaves_nothing_in_music_dir()
    {
        var root = NewDir();
        try
        {
            var musicDir = Path.Combine(root, "music");
            var track = new Track("1_2", "Title", "Artist", 100, null, null);
            Assert.ThrowsAny<IOException>(() =>
                DownloadPlacement.Place(Path.Combine(root, "missing.part"), musicDir, track, AudioCodec.Aac));
            Assert.Empty(Directory.GetFiles(musicDir));
        }
        finally
        {
            Directory.Delete(root, true);
        }
    }

    [Fact]
    public void Staging_sweep_only_touches_emo_parts()
    {
        var dir = NewDir();
        try
        {
            var ours = Path.Combine(dir, "Artist - Title.mp3.0123abcd" + DownloadPlacement.StagingSuffix);
            var browsers = Path.Combine(dir, "setup.exe.part");
            File.WriteAllBytes(ours, new byte[10]);
            File.WriteAllBytes(browsers, new byte[10]);
            DownloadPlacement.CleanStaging(dir);
            Assert.False(File.Exists(ours));
            Assert.True(File.Exists(browsers));
        }
        finally
        {
            Directory.Delete(dir, true);
        }
    }

    [Fact]
    public void Corrupt_json_is_moved_aside_instead_of_being_overwritten_later()
    {
        var dir = NewDir();
        try
        {
            var path = Path.Combine(dir, "library.json");
            File.WriteAllText(path, "{broken");
            Assert.Null(JsonFile.Load(path, EmoJsonContext.Default.ListTrack));
            Assert.False(File.Exists(path));
            Assert.Equal("{broken", File.ReadAllText(path + ".corrupt"));
        }
        finally
        {
            Directory.Delete(dir, true);
        }
    }

    [Fact]
    public async Task Saves_round_trip_and_leave_no_temp_files()
    {
        var dir = NewDir();
        try
        {
            var path = Path.Combine(dir, "playback.json");
            var a = new List<Track> { new("1_2", "a", "b", 1, null, null) };
            var b = new List<Track> { new("3_4", "c", "d", 2, null, null) };
            JsonFile.Save(path, a, EmoJsonContext.Default.ListTrack);
            Assert.Equal(a, JsonFile.Load(path, EmoJsonContext.Default.ListTrack));
            await JsonFile.SaveAsync(path, b, EmoJsonContext.Default.ListTrack);
            Assert.Equal(b, JsonFile.Load(path, EmoJsonContext.Default.ListTrack));
            Assert.Empty(Directory.GetFiles(dir, "*.tmp"));
        }
        finally
        {
            Directory.Delete(dir, true);
        }
    }
}
