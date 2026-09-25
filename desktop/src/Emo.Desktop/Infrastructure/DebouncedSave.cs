namespace Emo.Desktop.Infrastructure;

/// <summary>
/// Coalesces a burst of "state changed, save it" calls into one write.
/// The snapshot is captured on the UI thread when the delay elapses (so it
/// sees the final state and never reads collections the UI is mutating), the
/// write runs on the thread pool, and writes are chained so two never overlap
/// on the same file and the newest snapshot always lands last.
/// Schedule/WriteNow/CancelPending/Flush are UI-thread only.
/// </summary>
public sealed class DebouncedSave
{
    private readonly TimeSpan _delay;
    private readonly Func<Action?> _capture;
    private CancellationTokenSource? _pending;
    private Task _writing = Task.CompletedTask;

    /// <param name="capture">
    /// Runs on the UI thread; returns the write to perform off-thread, or null
    /// when there is nothing to save.
    /// </param>
    public DebouncedSave(TimeSpan delay, Func<Action?> capture)
    {
        _delay = delay;
        _capture = capture;
    }

    public void Schedule()
    {
        _pending?.Cancel();
        var cts = _pending = new CancellationTokenSource();
        _ = RunAfterDelayAsync(cts);
    }

    private async Task RunAfterDelayAsync(CancellationTokenSource cts)
    {
        try
        {
            // Resumes on the UI thread (captured dispatcher context).
            await Task.Delay(_delay, cts.Token);
        }
        catch (OperationCanceledException)
        {
            return;
        }
        if (_pending == cts) _pending = null;
        Enqueue(_capture());
    }

    /// <summary>Drops a pending debounced save and queues this write instead.</summary>
    public void WriteNow(Action write)
    {
        CancelPending();
        Enqueue(write);
    }

    public void CancelPending()
    {
        _pending?.Cancel();
        _pending = null;
    }

    private void Enqueue(Action? write)
    {
        if (write == null) return;
        var previous = _writing;
        _writing = Task.Run(async () =>
        {
            try
            {
                await previous.ConfigureAwait(false);
            }
            catch (Exception)
            {
                // A failed earlier write must not block the newer snapshot.
            }
            write();
        });
    }

    /// <summary>
    /// Shutdown / session end: drop the timer, let an in-flight write finish
    /// (bounded, so a stuck disk can't hang exit), then write the current state
    /// synchronously on the caller's thread.
    /// </summary>
    public void Flush(TimeSpan timeout)
    {
        CancelPending();
        try
        {
            _writing.Wait(timeout);
        }
        catch (Exception)
        {
        }
        _capture()?.Invoke();
    }
}
