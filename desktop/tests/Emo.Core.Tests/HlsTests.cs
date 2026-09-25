using System.Net;
using System.Security.Cryptography;
using System.Text;
using Emo.Core.Hls;
using Emo.Core.Util;

namespace Emo.Core.Tests;

public class M3u8ParserTests
{
    private static readonly Uri Base = new("https://cs1.vkuseraudio.net/s/v1/ac/abc/index.m3u8?siren=1");

    [Fact]
    public void Media_playlist_tracks_key_per_segment_and_sequence()
    {
        const string text = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-TARGETDURATION:25
        #EXT-X-MEDIA-SEQUENCE:7
        #EXT-X-KEY:METHOD=AES-128,URI="https://cs1.vkuseraudio.net/s/v1/ac/abc/key.pub"
        #EXTINF:2.000,
        seg-1-a1.ts?extra=1
        #EXT-X-KEY:METHOD=NONE
        #EXTINF:4.5,
        seg-2-a1.ts
        #EXT-X-KEY:METHOD=AES-128,URI="key2.pub",IV=0x0102
        #EXTINF:10.000,
        /abs/seg-3.ts
        #EXTINF:10.000,
        https://other.host/seg-4.ts
        #EXT-X-ENDLIST
        """;
        var pl = M3u8Parser.Parse(text, Base);
        Assert.False(pl.IsMaster);
        Assert.False(pl.HasUnsupportedLayout);
        Assert.Equal(4, pl.Segments.Count);
        Assert.Equal(26.5, pl.TotalDurationSec, 3);

        var s0 = pl.Segments[0];
        Assert.Equal(7, s0.SequenceNumber);
        Assert.Equal("https://cs1.vkuseraudio.net/s/v1/ac/abc/seg-1-a1.ts?extra=1", s0.Uri.ToString());
        Assert.Equal(HlsKeyMethod.Aes128, s0.Key!.Method);
        Assert.Equal("https://cs1.vkuseraudio.net/s/v1/ac/abc/key.pub", s0.Key.KeyUri!.ToString());
        Assert.Null(s0.Key.Iv);

        Assert.Null(pl.Segments[1].Key); // METHOD=NONE clears the key
        Assert.Equal(8, pl.Segments[1].SequenceNumber);

        var s2 = pl.Segments[2];
        Assert.Equal("https://cs1.vkuseraudio.net/abs/seg-3.ts", s2.Uri.ToString());
        Assert.Equal("https://cs1.vkuseraudio.net/s/v1/ac/abc/key2.pub", s2.Key!.KeyUri!.ToString());
        Assert.Equal(16, s2.Key.Iv!.Length);
        Assert.Equal(0x01, s2.Key.Iv[14]);
        Assert.Equal(0x02, s2.Key.Iv[15]);

        Assert.Equal("https://other.host/seg-4.ts", pl.Segments[3].Uri.ToString());
        Assert.Same(s2.Key, pl.Segments[3].Key); // key stays in force
    }

    [Fact]
    public void Master_playlist_picks_highest_bandwidth()
    {
        const string text = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS="mp4a.40.2,mp4a.40.5"
        low/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=320000,CODECS="mp4a.40.2"
        high/index.m3u8
        """;
        var pl = M3u8Parser.Parse(text, Base);
        Assert.True(pl.IsMaster);
        Assert.Equal(2, pl.Variants.Count);
        Assert.Equal("https://cs1.vkuseraudio.net/s/v1/ac/abc/high/index.m3u8", pl.BestVariant()!.Uri.ToString());
    }

    [Fact]
    public void Attribute_values_may_contain_commas_inside_quotes()
    {
        var a = M3u8Parser.ParseAttributes("METHOD=AES-128,URI=\"https://k/?a=1,b=2\",IV=0xFF");
        Assert.Equal("AES-128", a["METHOD"]);
        Assert.Equal("https://k/?a=1,b=2", a["URI"]);
        Assert.Equal("0xFF", a["IV"]);
    }

    [Fact]
    public void Fmp4_is_flagged_and_non_playlists_rejected()
    {
        var pl = M3u8Parser.Parse("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:1,\na.m4s\n", Base);
        Assert.True(pl.HasUnsupportedLayout);
        Assert.Throws<FormatException>(() => M3u8Parser.Parse("<html>", Base));
    }

    [Fact]
    public void Sequence_iv_is_big_endian_128_bit()
    {
        var iv = M3u8Parser.SequenceIv(0x0102030405060708);
        Assert.Equal(new byte[] { 0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8 }, iv);
    }
}

public class HlsCryptoTests
{
    [Fact]
    public void Decrypts_pkcs7_and_unpadded_cbc()
    {
        var key = RandomNumberGenerator.GetBytes(16);
        var iv = RandomNumberGenerator.GetBytes(16);
        using var aes = Aes.Create();
        aes.Key = key;
        // Padding is only stripped when that leaves whole 188-byte TS packets
        // (see HlsStorageFixesTests for the unpadded-0x01 case).
        var plain = new TsBuilder().Pat().Pmt(0x0F).ToArray(); // 376 bytes
        Assert.Equal(plain, HlsCrypto.DecryptAes128Cbc(key, iv, aes.EncryptCbc(plain, iv, PaddingMode.PKCS7)));

        var exact = RandomNumberGenerator.GetBytes(64);
        Assert.Equal(exact, HlsCrypto.DecryptAes128Cbc(key, iv, aes.EncryptCbc(exact, iv, PaddingMode.None)));
    }

    [Fact]
    public void Plain_ts_detection()
    {
        var ts = new TsBuilder().Pat().Pmt(0x0F).ToArray(); // 376 bytes, two sync bytes
        Assert.True(HlsCrypto.LooksLikePlainTs(ts));
        var cipher = new byte[384];
        cipher[0] = 0x47; // lucky first byte but no second sync
        cipher[188] = 0x12;
        Assert.False(HlsCrypto.LooksLikePlainTs(cipher));
        Assert.True(HlsCrypto.LooksLikePlainTs(new byte[190])); // not a multiple of 16 → can't be CBC
    }
}

public class TsAudioDemuxerTests
{
    private static (byte[] Ts, byte[] Es) BuildStream(byte streamType, byte[] es, bool id3 = false, int pesChunk = 3000)
    {
        var b = new TsBuilder().Pat().Pmt(streamType, id3);
        if (id3) b.Pes(Encoding.ASCII.GetBytes("ID3-timed-metadata"), TsBuilder.Id3Pid, 0xBD);
        for (var off = 0; off < es.Length; off += pesChunk)
        {
            var n = Math.Min(pesChunk, es.Length - off);
            b.Pes(es.AsSpan(off, n).ToArray());
        }
        return (b.ToArray(), es);
    }

    private static (byte[] Out, TsAudioDemuxer Demux) Run(byte[] ts, int seed = 1, bool randomChunks = true)
    {
        var ms = new MemoryStream();
        var demux = new TsAudioDemuxer(ms);
        var rnd = new Random(seed);
        var pos = 0;
        while (pos < ts.Length)
        {
            var n = randomChunks ? Math.Min(rnd.Next(1, 700), ts.Length - pos) : ts.Length - pos;
            demux.Feed(ts.AsSpan(pos, n));
            pos += n;
        }
        demux.Complete();
        return (ms.ToArray(), demux);
    }

    [Fact]
    public void Extracts_adts_aac_across_arbitrary_chunk_boundaries()
    {
        var (ts, es) = BuildStream(0x0F, TsBuilder.FakeAdts(200, 42));
        var (output, demux) = Run(ts);
        Assert.Equal(AudioCodec.Aac, demux.Codec);
        Assert.Equal(es, output);
        Assert.Equal(0, demux.BytesSkippedForSync);
    }

    [Fact]
    public void Extracts_mp3_and_ignores_timed_id3_stream()
    {
        var (ts, es) = BuildStream(0x03, TsBuilder.FakeMp3(120, 7), id3: true);
        var (output, demux) = Run(ts, seed: 9);
        Assert.Equal(AudioCodec.Mp3, demux.Codec);
        Assert.Equal(TsBuilder.AudioPid, demux.AudioPid);
        Assert.Equal(es, output);
    }

    [Fact]
    public void Without_pat_pmt_adopts_audio_pes_and_sniffs_codec()
    {
        var aac = TsBuilder.FakeAdts(30, 3);
        var ts = new TsBuilder().Pes(aac).ToArray();
        var (output, demux) = Run(ts, randomChunks: false);
        Assert.Equal(AudioCodec.Aac, demux.Codec);
        Assert.Equal(aac, output);

        var mp3 = TsBuilder.FakeMp3(30, 4);
        var (output2, demux2) = Run(new TsBuilder().Pes(mp3).ToArray());
        Assert.Equal(AudioCodec.Mp3, demux2.Codec);
        Assert.Equal(mp3, output2);
    }

    [Fact]
    public void Resyncs_after_garbage_between_packets()
    {
        var es = TsBuilder.FakeAdts(40, 5);
        var half = es.Length / 2;
        var ts = new TsBuilder().Pat().Pmt(0x0F)
            .Pes(es[..half])
            .Raw(0x00, 0x13, 0x37, 0xAB) // junk a broken concatenation could leave
            .Pes(es[half..])
            .ToArray();
        var (output, demux) = Run(ts, seed: 11);
        Assert.Equal(es, output);
        Assert.Equal(4, demux.BytesSkippedForSync);
    }

    [Fact]
    public void Truncated_trailing_packet_is_dropped_not_misparsed()
    {
        var es = TsBuilder.FakeAdts(10, 6);
        var ts = new TsBuilder().Pat().Pmt(0x0F).Pes(es).ToArray();
        var truncated = ts.Concat(new byte[] { 0x47, 0x41, 0x01 }).ToArray();
        var (output, _) = Run(truncated, randomChunks: false);
        Assert.Equal(es, output);
    }
}

public class HlsDownloaderTests
{
    private const string Host = "https://cs9.vkuseraudio.net";

    /// <summary>
    /// Builds a 3-segment VK-style stream: seg 0 AES-128 with the IV derived
    /// from the media sequence, seg 1 in the clear (METHOD=NONE), seg 2
    /// AES-128 with an explicit IV — then checks the demuxed file is byte-exact.
    /// </summary>
    private static (Dictionary<string, byte[]> Routes, byte[] Es) BuildVkStream(bool master)
    {
        var es = TsBuilder.FakeAdts(300, 99);
        var parts = new[] { es[..30000], es[30000..60000], es[60000..] };
        var segTs = parts.Select(p => new TsBuilder().Pat().Pmt(0x0F).Pes(p).ToArray()).ToArray();
        var key = Enumerable.Range(1, 16).Select(i => (byte)i).ToArray();
        var explicitIv = Hashing.HexToBytes("000102030405060708090A0B0C0D0E0F");
        using var aes = Aes.Create();
        aes.Key = key;
        var seg0 = aes.EncryptCbc(segTs[0], M3u8Parser.SequenceIv(5), PaddingMode.PKCS7);
        var seg2 = aes.EncryptCbc(segTs[2], explicitIv, PaddingMode.PKCS7);
        var media = $"""
        #EXTM3U
        #EXT-X-TARGETDURATION:10
        #EXT-X-MEDIA-SEQUENCE:5
        #EXT-X-KEY:METHOD=AES-128,URI="key.pub"
        #EXTINF:10.0,
        seg-1.ts
        #EXT-X-KEY:METHOD=NONE
        #EXTINF:10.0,
        seg-2.ts
        #EXT-X-KEY:METHOD=AES-128,URI="{Host}/p/a/key.pub",IV=0x000102030405060708090A0B0C0D0E0F
        #EXTINF:10.0,
        seg-3.ts
        #EXT-X-ENDLIST
        """;
        var routes = new Dictionary<string, byte[]>
        {
            [$"{Host}/p/a/index.m3u8"] = Encoding.UTF8.GetBytes(media),
            [$"{Host}/p/a/key.pub"] = key,
            [$"{Host}/p/a/seg-1.ts"] = seg0,
            [$"{Host}/p/a/seg-2.ts"] = segTs[1],
            [$"{Host}/p/a/seg-3.ts"] = seg2
        };
        if (master)
        {
            routes[$"{Host}/master.m3u8?extra=x"] = Encoding.UTF8.GetBytes(
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\n/p/low/index.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=320000\n/p/a/index.m3u8\n");
        }
        return (routes, es);
    }

    private static HttpClient ClientFor(Dictionary<string, byte[]> routes, List<string>? log = null) =>
        new(new FakeHandler((req, _) =>
        {
            var url = req.RequestUri!.ToString();
            log?.Add(url);
            return routes.TryGetValue(url, out var bytes)
                ? FakeHandler.Bytes(bytes)
                : new HttpResponseMessage(HttpStatusCode.NotFound);
        }));

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Downloads_decrypts_and_demuxes_vk_hls(bool viaMaster)
    {
        var (routes, es) = BuildVkStream(viaMaster);
        var requested = new List<string>();
        var dl = new HlsDownloader(ClientFor(routes, requested), NullLog.Instance);
        var outPath = Path.Combine(Path.GetTempPath(), $"emo-test-{Guid.NewGuid():N}.part");
        var reports = new List<double>();
        try
        {
            var url = viaMaster ? $"{Host}/master.m3u8?extra=x" : $"{Host}/p/a/index.m3u8";
            var result = await dl.DownloadAsync(url, outPath, new SyncProgress(reports), default);
            Assert.Equal(AudioCodec.Aac, result.Codec);
            Assert.Equal(es, await File.ReadAllBytesAsync(outPath));
            Assert.Equal(1.0, reports[^1], 3);
            // The key is fetched once even though two segments reference it.
            Assert.Equal(1, requested.Count(u => u.EndsWith("key.pub")));
        }
        finally
        {
            File.Delete(outPath);
        }
    }

    [Fact]
    public async Task Expired_segment_surfaces_as_url_expired_and_leaves_no_file()
    {
        var (routes, _) = BuildVkStream(false);
        routes.Remove($"{Host}/p/a/seg-2.ts");
        var dl = new HlsDownloader(ClientFor(routes), NullLog.Instance);
        var outPath = Path.Combine(Path.GetTempPath(), $"emo-test-{Guid.NewGuid():N}.part");
        await Assert.ThrowsAsync<UrlExpiredException>(() => dl.DownloadAsync($"{Host}/p/a/index.m3u8", outPath, null, default));
        Assert.False(File.Exists(outPath));
    }

    [Fact]
    public async Task Progressive_mp3_is_copied_verbatim()
    {
        var mp3 = TsBuilder.FakeMp3(20, 1);
        var routes = new Dictionary<string, byte[]> { [$"{Host}/c/track.mp3?extra=1"] = mp3 };
        var dl = new HlsDownloader(ClientFor(routes), NullLog.Instance);
        var outPath = Path.Combine(Path.GetTempPath(), $"emo-test-{Guid.NewGuid():N}.part");
        try
        {
            var r = await dl.DownloadAsync($"{Host}/c/track.mp3?extra=1", outPath, null, default);
            Assert.Equal(AudioCodec.Mp3, r.Codec);
            Assert.Equal(mp3, await File.ReadAllBytesAsync(outPath));
        }
        finally
        {
            File.Delete(outPath);
        }
    }

    /// <summary>Progress&lt;T&gt; posts to the thread pool; tests need synchronous reports.</summary>
    private sealed class SyncProgress(List<double> sink) : IProgress<double>
    {
        public void Report(double value) { lock (sink) sink.Add(value); }
    }
}
