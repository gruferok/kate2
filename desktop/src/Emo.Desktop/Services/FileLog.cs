using System.Diagnostics;
using System.IO;
using System.Text;
using Emo.Core.Util;

namespace Emo.Desktop.Services;

/// <summary>
/// Plain append-only log in %LOCALAPPDATA%\EMO\logs. Volume is tiny (no
/// per-frame logging anywhere), so a lock + direct write is cheaper than a
/// background writer thread. Everything passes through the redactor.
/// </summary>
public sealed class FileLog : ILog, IDisposable
{
    private const long MaxBytes = 2 * 1024 * 1024;
    private readonly object _gate = new();
    private readonly StreamWriter? _writer;
    private readonly LogLevel _min;

    public FileLog(string dir)
    {
#if DEBUG
        _min = LogLevel.Debug;
#else
        _min = LogLevel.Info;
#endif
        try
        {
            var path = Path.Combine(dir, "emo.log");
            if (File.Exists(path) && new FileInfo(path).Length > MaxBytes)
                File.Move(path, Path.Combine(dir, "emo.1.log"), overwrite: true);
            var fs = new FileStream(path, FileMode.Append, FileAccess.Write, FileShare.ReadWrite | FileShare.Delete);
            _writer = new StreamWriter(fs, new UTF8Encoding(false)) { AutoFlush = false };
        }
        catch (Exception)
        {
            // Logging must never take the app down (read-only profile, AV lock).
            _writer = null;
        }
    }

    public void Write(LogLevel level, string tag, string message, Exception? error = null)
    {
        if (level < _min) return;
        var line = $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} {level.ToString()[0]} {tag}: {Redactor.Scrub(message)}";
        if (error != null) line += $" | {error.GetType().Name}: {Redactor.Scrub(error.Message)}";
        Debug.WriteLine(line);
        if (_writer == null) return;
        lock (_gate)
        {
            try
            {
                _writer.WriteLine(line);
                if (level >= LogLevel.Warn) _writer.Flush();
            }
            catch (Exception)
            {
            }
        }
    }

    /// <summary>Push buffered Info/Debug lines to disk (crash handlers, session end).</summary>
    public void Flush()
    {
        if (_writer == null) return;
        lock (_gate)
        {
            try { _writer.Flush(); } catch (Exception) { }
        }
    }

    public void Dispose()
    {
        lock (_gate)
        {
            try { _writer?.Flush(); _writer?.Dispose(); } catch (Exception) { }
        }
    }
}
