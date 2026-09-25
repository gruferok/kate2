using System.IO;
using Emo.Core.Util;
using Emo.Desktop.Infrastructure;

namespace Emo.Desktop.Services;

public sealed record DownloadMoveResult(int Total, int Moved, int Conflicts, int Busy, int Missing, int Failed, int LeftBehind, bool OutOfSpace)
{
    public string Summary()
    {
        if (Total == 0) return "Все скачанные треки уже в этой папке";
        var parts = new List<string> { $"Перенесено: {Moved} из {Total}" };
        if (Conflicts > 0) parts.Add($"с тем же именем уже есть: {Conflicts}");
        if (Busy > 0) parts.Add($"заняты плеером: {Busy}");
        if (Missing > 0) parts.Add($"не найдены: {Missing}");
        if (Failed > 0) parts.Add($"ошибки: {Failed}");
        if (LeftBehind > 0) parts.Add($"оригиналы не удалены: {LeftBehind}");
        if (OutOfSpace) parts.Add("не хватило места на диске");
        return string.Join(" · ", parts);
    }
}

/// <summary>Observable progress of the one move that can run at a time (the page may be left and reopened meanwhile).</summary>
public sealed class DownloadMoveState : ObservableObject
{
    private bool _isRunning;
    private int _done, _total;
    private string? _text;

    public bool IsRunning { get => _isRunning; internal set { if (Set(ref _isRunning, value)) OnPropertyChanged(nameof(IsIdle)); } }
    public bool IsIdle => !_isRunning;
    public int Done { get => _done; internal set { if (Set(ref _done, value)) OnPropertyChanged(nameof(Ratio)); } }
    public int Total { get => _total; internal set { if (Set(ref _total, value)) OnPropertyChanged(nameof(Ratio)); } }
    public double Ratio => _total == 0 ? 0 : (double)_done / _total;

    /// <summary>"Перенос: 12 из 340" while running, the result summary afterwards.</summary>
    public string? Text { get => _text; internal set => Set(ref _text, value); }
}

/// <summary>
/// "Перенести скачанные": gathers finished downloads into the current
/// download folder. Per file: exclusive open (skips the track the player
/// holds), copy under the same name (never overwriting — a name clash leaves
/// the track where it is), size check, index re-pointed. Originals are
/// deleted only in batches AFTER the saved index names their copies, so a
/// crash at any point leaves at worst a duplicate, never a lost download.
/// Runs on the UI thread between awaits; all disk work is on the pool.
/// </summary>
public static class DownloadRelocator
{
    private const string Tag = "Storage";
    private const int BatchSize = 20;
    // Headroom left on the target drive: filling it to the last byte breaks
    // the index save and everything else on that disk.
    private const long ReserveBytes = 64L * 1024 * 1024;

    private enum Outcome { Copied, Conflict, Busy, Missing, Failed, NoSpace }

    public static DownloadMoveState State { get; } = new();

    public static async Task<DownloadMoveResult> MoveAllAsync(DownloadService downloads, string targetDir, ILog log)
    {
        if (State.IsRunning) throw new InvalidOperationException("Перенос уже идёт");
        State.IsRunning = true;
        try
        {
            var target = StorageLocations.Normalize(targetDir);
            await Task.Run(() => Directory.CreateDirectory(target));
            var todo = downloads.Records.Where(r => !StorageLocations.IsDirectlyIn(r.Path, target)).ToList();
            State.Total = todo.Count;
            State.Done = 0;
            State.Text = $"Перенос: 0 из {todo.Count}";

            int moved = 0, conflicts = 0, busy = 0, missing = 0, failed = 0, leftBehind = 0;
            var outOfSpace = false;
            var pending = new List<string>();
            foreach (var rec in todo)
            {
                var source = rec.Path;
                var (outcome, copy) = await Task.Run(() => CopyOne(source, target));
                switch (outcome)
                {
                    case Outcome.Copied:
                        if (downloads.RelocateRecord(rec.TrackId, source, copy!))
                        {
                            pending.Add(source);
                            moved++;
                        }
                        else
                        {
                            // Deleted or re-downloaded while copying: the copy belongs to nobody.
                            await Task.Run(() => TryDelete(copy!));
                        }
                        break;
                    case Outcome.Conflict: conflicts++; break;
                    case Outcome.Busy: busy++; break;
                    case Outcome.Missing: missing++; break;
                    case Outcome.NoSpace: outOfSpace = true; break;
                    default: failed++; break;
                }
                State.Done++;
                State.Text = $"Перенос: {State.Done} из {todo.Count}";
                if (outOfSpace) break;
                if (pending.Count >= BatchSize) leftBehind += await CommitAsync(downloads, pending);
            }
            leftBehind += await CommitAsync(downloads, pending);

            var result = new DownloadMoveResult(todo.Count, moved, conflicts, busy, missing, failed, leftBehind, outOfSpace);
            log.I(Tag, $"move downloads: total={todo.Count} moved={moved} conflicts={conflicts} busy={busy} missing={missing} " +
                       $"failed={failed} leftBehind={leftBehind} outOfSpace={outOfSpace}");
            State.Text = result.Summary();
            return result;
        }
        catch (Exception e)
        {
            State.Text = "Перенос прерван: " + e.GetType().Name;
            log.W(Tag, $"move downloads aborted: {e.GetType().Name}");
            throw;
        }
        finally
        {
            State.IsRunning = false;
        }
    }

    /// <summary>
    /// Saves the index (now naming the copies), then deletes the originals.
    /// Returns how many originals are still on disk.
    /// </summary>
    private static async Task<int> CommitAsync(DownloadService downloads, List<string> sources)
    {
        if (sources.Count == 0) return 0;
        var batch = sources.ToList();
        sources.Clear();
        // Save failed: keep the originals. The in-memory index already points
        // at the copies and the next successful save persists that.
        if (!await downloads.FlushIndexAsync()) return batch.Count;
        return await Task.Run(() => batch.Count(s => !TryDelete(s)));
    }

    private static (Outcome, string?) CopyOne(string source, string targetDir)
    {
        string dest;
        try
        {
            dest = Path.Combine(targetDir, Path.GetFileName(source));
            if (!File.Exists(source)) return (Outcome.Missing, null);
        }
        catch (Exception)
        {
            return (Outcome.Failed, null);
        }
        // Never overwrite or rename on the fly: a same-named file there may be
        // another track or the user's own. The track simply stays put.
        if (File.Exists(dest)) return (Outcome.Conflict, null);

        FileStream input;
        try
        {
            // Exclusive open doubles as an "in use" check: the file the player
            // has open is skipped whole, never half-moved.
            input = new FileStream(source, FileMode.Open, FileAccess.Read, FileShare.None, 81920);
        }
        catch (Exception e) when (e is FileNotFoundException or DirectoryNotFoundException)
        {
            return (Outcome.Missing, null);
        }
        catch (IOException)
        {
            return (Outcome.Busy, null);
        }
        catch (Exception)
        {
            return (Outcome.Failed, null);
        }

        using (input)
        {
            long length;
            try
            {
                length = input.Length;
            }
            catch (Exception)
            {
                return (Outcome.Failed, null);
            }
            if (!HasRoom(targetDir, length)) return (Outcome.NoSpace, null);
            var created = false;
            try
            {
                using (var output = new FileStream(dest, FileMode.CreateNew, FileAccess.Write, FileShare.None, 81920))
                {
                    created = true;
                    input.CopyTo(output);
                    output.Flush(flushToDisk: true);
                }
                // Verify before the original may go: a short copy (full disk,
                // pulled USB stick) must never stand in for a complete file.
                if (new FileInfo(dest).Length != length)
                {
                    TryDelete(dest);
                    return (Outcome.Failed, null);
                }
                try { File.SetLastWriteTimeUtc(dest, File.GetLastWriteTimeUtc(source)); } catch (Exception) { }
                return (Outcome.Copied, dest);
            }
            catch (IOException) when (!created && File.Exists(dest))
            {
                // Lost a race for the name (a download finished into the folder meanwhile).
                return (Outcome.Conflict, null);
            }
            catch (Exception)
            {
                if (created) TryDelete(dest);
                return (Outcome.Failed, null);
            }
        }
    }

    private static bool HasRoom(string dir, long bytes)
    {
        try
        {
            var root = Path.GetPathRoot(dir);
            // UNC shares: DriveInfo can't answer; the size check after the copy still guards.
            if (string.IsNullOrEmpty(root) || root.StartsWith(@"\\", StringComparison.Ordinal)) return true;
            return new DriveInfo(root).AvailableFreeSpace > bytes + ReserveBytes;
        }
        catch (Exception)
        {
            return true;
        }
    }

    private static bool TryDelete(string path)
    {
        try
        {
            File.Delete(path);
            return true;
        }
        catch (Exception)
        {
            return false;
        }
    }
}
