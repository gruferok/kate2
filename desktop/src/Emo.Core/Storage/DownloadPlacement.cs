using Emo.Core.Hls;
using Emo.Core.Models;

namespace Emo.Core.Storage;

public static class DownloadPlacement
{
    /// <summary>
    /// Suffix of the staging file Place writes inside the music folder. Distinct
    /// from a bare ".part" so the startup sweep can't delete a browser's
    /// in-progress download when the user points EMO at their Downloads folder.
    /// </summary>
    public const string StagingSuffix = ".emo.part";

    /// <summary>
    /// Moves a finished temp download into the visible music folder as
    /// "Artist - Title.ext" (unique), tagging MP3s.
    ///
    /// The temp file may live on another volume (app data vs. a music folder on
    /// D:), where File.Move degrades to copy+delete — so the bytes are first
    /// staged under a private name INSIDE the music folder and only then
    /// renamed. The rename is same-volume and atomic: a crash or a full disk
    /// never leaves a truncated file under the real name.
    /// </summary>
    public static string Place(string tempPath, string musicDir, Track track, AudioCodec codec)
    {
        Directory.CreateDirectory(musicDir);
        var ext = codec.FileExtension();
        var baseName = FileNames.BaseName(track.Artist, track.Title);
        var final = FileNames.UniquePath(musicDir, baseName, ext);
        // Random token: two same-titled tracks placed at once must not share a staging file.
        var part = $"{final}.{Guid.NewGuid().ToString("N")[..8]}{StagingSuffix}";
        try
        {
            if (codec == AudioCodec.Mp3 && !StartsWithId3(tempPath))
            {
                var tag = Id3Tag.Build(track.Title, track.Artist);
                using (var dst = new FileStream(part, FileMode.CreateNew, FileAccess.Write, FileShare.None, 81920))
                using (var src = new FileStream(tempPath, FileMode.Open, FileAccess.Read, FileShare.Read, 81920))
                {
                    dst.Write(tag);
                    src.CopyTo(dst);
                    dst.Flush(flushToDisk: true);
                }
                // Best effort: the caller's finally deletes the temp too, and a
                // locked temp must not fail an otherwise finished download.
                TryDelete(tempPath);
            }
            else
            {
                File.Move(tempPath, part);
            }

            // UniquePath is check-then-act: another download (or the user in
            // Explorer) may have taken the name since. The no-overwrite Move
            // fails instead of clobbering it; pick the next free "(n)" and retry.
            for (var attempt = 0; ; attempt++)
            {
                try
                {
                    File.Move(part, final);
                    return final;
                }
                catch (IOException) when (attempt < 50 && File.Exists(final))
                {
                    final = FileNames.UniquePath(musicDir, baseName, ext);
                }
            }
        }
        catch
        {
            TryDelete(part);
            throw;
        }
    }

    /// <summary>Staging files orphaned by a crash between copy and rename. Call at startup, before downloads run.</summary>
    public static void CleanStaging(string musicDir)
    {
        try
        {
            if (!Directory.Exists(musicDir)) return;
            foreach (var f in Directory.GetFiles(musicDir, "*" + StagingSuffix)) TryDelete(f);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
        {
        }
    }

    private static void TryDelete(string path)
    {
        try { if (File.Exists(path)) File.Delete(path); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    private static bool StartsWithId3(string path)
    {
        Span<byte> head = stackalloc byte[3];
        using var fs = File.OpenRead(path);
        return fs.Read(head) == 3 && head[0] == 'I' && head[1] == 'D' && head[2] == '3';
    }

    /// <summary>
    /// A downloaded file only counts when it exists and isn't trivially small —
    /// the mobile rule that stopped half-written files from "playing" as
    /// broken tracks (16 KiB floor).
    /// </summary>
    public static bool IsUsableFile(string? path)
    {
        if (string.IsNullOrEmpty(path)) return false;
        try
        {
            var fi = new FileInfo(path);
            return fi.Exists && fi.Length >= 16 * 1024;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
        {
            return false;
        }
    }
}
