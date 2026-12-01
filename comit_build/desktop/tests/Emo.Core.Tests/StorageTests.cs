using System.Text;
using Emo.Core.Hls;
using Emo.Core.Models;
using Emo.Core.Storage;
using Emo.Core.Util;
using Emo.Core.Vk;

namespace Emo.Core.Tests;

public class FileNamesTests
{
    [Theory]
    [InlineData("AC/DC - T.N.T", "AC_DC - T.N.T")]
    [InlineData("a:b*c", "a_b_c")]
    [InlineData("   ", "untitled")]
    [InlineData("a\tb\n  c", "a_b_ c")] // control chars → "_", then runs of spaces collapse (mobile rule)
    [InlineData("What?<>|\"", "What_____")]
    [InlineData("Intro...", "Intro")]
    [InlineData("CON", "_CON")]
    [InlineData("nul.txt", "_nul.txt")]
    [InlineData("Console", "Console")]
    public void Sanitize_follows_windows_rules(string input, string expected) =>
        Assert.Equal(expected, FileNames.Sanitize(input));

    [Fact]
    public void Base_name_is_artist_dash_title_and_capped()
    {
        Assert.Equal("Земфира - Искала", FileNames.BaseName("Земфира", "Искала"));
        Assert.Equal("Земфира - Искала.mp3", FileNames.FileName("Земфира", "Искала", "mp3"));
        Assert.True(FileNames.Sanitize(new string('x', 500)).Length <= FileNames.MaxBaseLength);
    }

    [Fact]
    public void Unique_path_appends_counter()
    {
        var taken = new HashSet<string> { Path.Combine("d", "A - B.mp3"), Path.Combine("d", "A - B (2).mp3") };
        Assert.Equal(Path.Combine("d", "A - B (3).mp3"), FileNames.UniquePath("d", "A - B", "mp3", p => !taken.Contains(p)));
    }

    [Fact]
    public void Codec_extensions_are_media_foundation_friendly()
    {
        Assert.Equal("aac", AudioCodec.Aac.FileExtension());
        Assert.Equal("mp3", AudioCodec.Mp3.FileExtension());
    }
}

public class PlacementAndTagTests
{
    [Fact]
    public void Mp3_gets_id3_tag_with_cyrillic_title()
    {
        var dir = Path.Combine(Path.GetTempPath(), "emo-place-" + Guid.NewGuid().ToString("N"));
        try
        {
            Directory.CreateDirectory(dir);
            var tmp = Path.Combine(dir, "x.part");
            var body = TsBuilder.FakeMp3(10, 2);
            File.WriteAllBytes(tmp, body);
            var track = new Track("1_2", "Искала", "Земфира", 100, null, null);
            var final = DownloadPlacement.Place(tmp, dir, track, AudioCodec.Mp3);
            Assert.Equal("Земфира - Искала.mp3", Path.GetFileName(final));
            Assert.False(File.Exists(tmp));
            var bytes = File.ReadAllBytes(final);
            Assert.Equal((byte)'I', bytes[0]);
            var tagSize = Id3Tag.ReadSyncSafe(bytes.AsSpan(6, 4));
            Assert.Equal(body, bytes[(10 + tagSize)..]);
            var needle = Encoding.Unicode.GetBytes("Искала");
            Assert.True(bytes.AsSpan(10, tagSize).IndexOf(needle) > 0);

            // Second download of a same-named track must not overwrite the first.
            File.WriteAllBytes(tmp, body);
            var second = DownloadPlacement.Place(tmp, dir, track with { Id = "1_3" }, AudioCodec.Mp3);
            Assert.Equal("Земфира - Искала (2).mp3", Path.GetFileName(second));
        }
        finally
        {
            Directory.Delete(dir, true);
        }
    }

    [Fact]
    public void Usable_file_requires_16k()
    {
        var p = Path.GetTempFileName();
        try
        {
            File.WriteAllBytes(p, new byte[1000]);
            Assert.False(DownloadPlacement.IsUsableFile(p));
            File.WriteAllBytes(p, new byte[16 * 1024]);
            Assert.True(DownloadPlacement.IsUsableFile(p));
            Assert.False(DownloadPlacement.IsUsableFile(p + ".missing"));
            Assert.False(DownloadPlacement.IsUsableFile(null));
        }
        finally
        {
            File.Delete(p);
        }
    }
}

public class PersistenceTests
{
    /// <summary>Stand-in for DPAPI that visibly transforms the bytes.</summary>
    private sealed class XorProtector : IDataProtector
    {
        public byte[] Protect(byte[] plain) => plain.Select(b => (byte)(b ^ 0x5A)).ToArray();
        public byte[] Unprotect(byte[] cipher) => Protect(cipher);
    }

    [Fact]
    public void Session_round_trips_encrypted_and_never_in_plaintext()
    {
        var path = Path.Combine(Path.GetTempPath(), $"emo-session-{Guid.NewGuid():N}.bin");
        try
        {
            var store = new ProtectedSessionStore(path, new XorProtector(), NullLog.Instance);
            store.Update(s => { s.AccessToken = "vk1.a.SECRET_TOKEN"; s.UserId = "42"; s.ExchangeToken = "EXCH"; });
            Assert.DoesNotContain("SECRET_TOKEN", Encoding.UTF8.GetString(File.ReadAllBytes(path)));
            var reloaded = new ProtectedSessionStore(path, new XorProtector(), NullLog.Instance);
            Assert.Equal("vk1.a.SECRET_TOKEN", reloaded.Current.AccessToken);
            Assert.Equal("EXCH", reloaded.Current.ExchangeToken);
            reloaded.Clear();
            Assert.False(File.Exists(path));
        }
        finally
        {
            File.Delete(path);
        }
    }

    [Fact]
    public void Undecryptable_session_starts_logged_out()
    {
        var path = Path.Combine(Path.GetTempPath(), $"emo-session-{Guid.NewGuid():N}.bin");
        try
        {
            File.WriteAllBytes(path, new byte[] { 1, 2, 3 });
            Assert.False(new ProtectedSessionStore(path, new XorProtector(), NullLog.Instance).Current.HasToken);
        }
        finally
        {
            File.Delete(path);
        }
    }

    [Fact]
    public void Json_file_round_trips_tracks_and_tolerates_corruption()
    {
        var path = Path.Combine(Path.GetTempPath(), $"emo-lib-{Guid.NewGuid():N}.json");
        try
        {
            var tracks = new List<Track> { new("-1_2", "Т", "А", 61, "c", "u", "ak"), new("3_4", "x", "y", 0, null, null) };
            JsonFile.Save(path, tracks, EmoJsonContext.Default.ListTrack);
            var back = JsonFile.Load(path, EmoJsonContext.Default.ListTrack)!;
            Assert.Equal(tracks, back);
            Assert.DoesNotContain("IsUnavailable", File.ReadAllText(path));
            File.WriteAllText(path, "{broken");
            Assert.Null(JsonFile.Load(path, EmoJsonContext.Default.ListTrack));
        }
        finally
        {
            File.Delete(path);
        }
    }
}

public class RedactorTests
{
    [Fact]
    public void Scrubs_tokens_from_urls_and_json_but_keeps_error_codes()
    {
        var s = Redactor.Scrub("POST https://api.vk.com/method/x?access_token=vk1.a.abc&v=5.131 error_code=5 {\"access_token\":\"zzz\"} password=hunter2");
        Assert.DoesNotContain("vk1.a.abc", s);
        Assert.DoesNotContain("zzz", s);
        Assert.DoesNotContain("hunter2", s);
        Assert.Contains("error_code=5", s);
        Assert.Contains("v=5.131", s);
    }
}

public class ModelTests
{
    [Theory]
    [InlineData("123_456", true)]
    [InlineData("-123_456", true)]
    [InlineData("local:abc", false)]
    [InlineData("123_456_key", false)]
    [InlineData("_1", false)]
    [InlineData("1_", false)]
    [InlineData("https://x/seg-1.ts", false)]
    public void Vk_track_id_rule(string id, bool expected) => Assert.Equal(expected, VkIds.IsTrackId(id));

    [Theory]
    [InlineData(0, "")]
    [InlineData(59, "0:59")]
    [InlineData(215, "3:35")]
    [InlineData(3725, "1:02:05")]
    public void Duration_format(int sec, string expected) => Assert.Equal(expected, Track.FormatDuration(sec));

    [Fact]
    public void Search_sort_maps_to_audio_search_sort_param()
    {
        Assert.Null(TrackSearchSort.Vk.ApiSort());
        Assert.Equal(2, TrackSearchSort.Popular.ApiSort());
        Assert.Equal(0, TrackSearchSort.Newest.ApiSort());
        Assert.Equal(1, TrackSearchSort.Duration.ApiSort());
    }
}
