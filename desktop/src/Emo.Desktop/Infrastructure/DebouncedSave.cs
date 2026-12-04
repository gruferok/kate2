namespace Emo.Desktop.Infrastructure;

/// <summary>
/// Coalesces a burst of "state changed, save it" calls into one write.
/// Schedule/WriteNow/CancelPending/Flush are UI-thread only.
/// </summary>
public sealed class DebouncedSave
{
    private readonly TimeSpan _delay;
    private readonly Func<Action?> _capture;
    private CancellationTokenSource? _pending;
    private Task _writing = Task.CompletedTask;

    public DebouncedSave(TimeSpan delay, Func<Action?> capture)
    {
        _delay = delay;
        _capture = capture;
    }

    public void Schedule()
    {
        CancelPending();
        var cts = _pending = new CancellationTokenSource();
        _ = RunAfterDelayAsync(cts, cts.Token);
    }

    private async Task RunAfterDelayAsync(CancellationTokenSource cts, CancellationToken token)
    {
        try
        {
            await Task.Delay(_delay, token);
        }
        catch (OperationCanceledException)
        {
            cts.Dispose();
            return;
        }
        if (token.IsCancellationRequested)
        {
            cts.Dispose();
            return;
        }
        if (_pending == cts) _pending = null;
        cts.Dispose();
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
        var old = _pending;
        _pending = null;
        if (old != null)
        {
            try { old.Cancel(); } catch (ObjectDisposedException) { }
            old.Dispose();
        }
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
            }
            write();
        });
    }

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
