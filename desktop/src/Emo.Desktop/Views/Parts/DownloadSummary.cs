using System.Collections.Specialized;
using System.ComponentModel;
using System.Windows.Input;
using System.Windows.Threading;
using Emo.Desktop.Infrastructure;
using Emo.Desktop.Services;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop.Views.Parts;

/// <summary>
/// Aggregate of the download queue for the Library's DownloadProgressBar and
/// the Downloads header buttons (mobile DownloadProgressSection +
/// DownloadsScreen actions). Recomputes at most once per dispatcher pass: a
/// running download reports progress many times a second and every report
/// must not become a burst of PropertyChanged on the page.
/// </summary>
public sealed class DownloadSummary : ObservableObject
{
    private static DownloadSummary? _instance;

    private readonly DownloadService _service;
    private readonly HashSet<DownloadItem> _watched = new();
    private bool _scheduled;

    private int _total, _finished, _failed, _active;
    private double _ratio;
    private string? _currentTitle;
    private int _canceled;

    /// <summary>Lazily bound to the app's one DownloadService; safe from XAML via x:Static.</summary>
    public static DownloadSummary Instance => _instance ??= new DownloadSummary(MainViewModel.Instance.Services.Downloads);

    private DownloadSummary(DownloadService service)
    {
        _service = service;
        _service.Items.CollectionChanged += OnItemsChanged;
        foreach (var i in _service.Items) Watch(i);
        Recompute();

        PauseAllCommand = new RelayCommand(PauseAll);
        ResumeAllCommand = new RelayCommand(ResumeAll);
        RetryFailedCommand = new RelayCommand(RetryFailed);
        ClearFinishedCommand = new RelayCommand(() => _service.ClearFinished());
        CancelCommand = new RelayCommand(p => { if (p is DownloadItem i) _service.Cancel(i); });
        RetryCommand = new RelayCommand(p => { if (p is DownloadItem i) _service.Retry(i); });
    }

    public int Total { get => _total; private set => Set(ref _total, value); }
    public int Finished { get => _finished; private set => Set(ref _finished, value); }
    public int Failed { get => _failed; private set => Set(ref _failed, value); }
    public int Active { get => _active; private set => Set(ref _active, value); }

    /// <summary>0..1 over the whole batch, counting the running items' partial progress.</summary>
    public double Ratio { get => _ratio; private set => Set(ref _ratio, value); }

    public string? CurrentTitle { get => _currentTitle; private set => Set(ref _currentTitle, value); }

    /// <summary>Library banner: shown only while something is still pending (mobile rule).</summary>
    public bool HasPending => _active > 0;
    public bool HasFailed => _failed > 0;
    public bool HasFinished => _total - _active > 0;
    public bool HasItems => _total > 0;

    /// <summary>"Пауза" cancels the batch; "Возобновить" re-enqueues whatever is cancelled.</summary>
    public bool CanResume => _canceled > 0;

    public string BannerText => _currentTitle != null ? "Загрузка: " + _currentTitle : "Подготовка…";
    public string CountText => $"{_finished}/{_total}" + (_failed > 0 ? $"  ⚠{_failed}" : "");

    public ICommand PauseAllCommand { get; }
    public ICommand ResumeAllCommand { get; }
    public ICommand RetryFailedCommand { get; }
    public ICommand ClearFinishedCommand { get; }
    public ICommand CancelCommand { get; }
    public ICommand RetryCommand { get; }

    // TODO(shell): DownloadService has no real pause. Cancelling drops the
    // partial file, so "Возобновить" restarts those tracks from zero. A
    // Pause()/Resume() pair on the service (keeping the semaphore closed)
    // would make this lossless.
    private void PauseAll()
    {
        var running = _service.Items.Where(i => i.IsActive).ToList();
        if (running.Count == 0) return;
        foreach (var i in running) _service.Cancel(i);
    }

    private void ResumeAll()
    {
        foreach (var i in _service.Items.Where(i => i.State == DownloadState.Canceled).Reverse().ToList()) _service.Retry(i);
    }

    private void RetryFailed()
    {
        foreach (var i in _service.Items.Where(i => i.State == DownloadState.Failed).Reverse().ToList()) _service.Retry(i);
    }

    private void OnItemsChanged(object? sender, NotifyCollectionChangedEventArgs e)
    {
        if (e.Action == NotifyCollectionChangedAction.Reset)
        {
            foreach (var i in _watched) i.PropertyChanged -= OnItemChanged;
            _watched.Clear();
            foreach (var i in _service.Items) Watch(i);
        }
        else
        {
            if (e.OldItems != null)
                foreach (DownloadItem i in e.OldItems)
                    if (_watched.Remove(i)) i.PropertyChanged -= OnItemChanged;
            if (e.NewItems != null)
                foreach (DownloadItem i in e.NewItems) Watch(i);
        }
        Schedule();
    }

    private void Watch(DownloadItem i)
    {
        if (_watched.Add(i)) i.PropertyChanged += OnItemChanged;
    }

    private void OnItemChanged(object? sender, PropertyChangedEventArgs e) => Schedule();

    private void Schedule()
    {
        if (_scheduled) return;
        _scheduled = true;
        System.Windows.Application.Current.Dispatcher.BeginInvoke(DispatcherPriority.Background, () =>
        {
            _scheduled = false;
            Recompute();
        });
    }

    private void Recompute()
    {
        var items = _service.Items;
        int total = items.Count, finished = 0, failed = 0, active = 0, canceled = 0;
        double partial = 0;
        string? current = null;
        foreach (var i in items)
        {
            switch (i.State)
            {
                case DownloadState.Done: finished++; break;
                case DownloadState.Failed: failed++; break;
                case DownloadState.Running:
                    active++;
                    partial += Math.Clamp(i.Progress, 0, 1);
                    current ??= i.Title;
                    break;
                case DownloadState.Queued: active++; break;
                case DownloadState.Canceled: canceled++; break;
            }
        }
        Total = total;
        Finished = finished;
        Failed = failed;
        Active = active;
        CurrentTitle = current;
        Ratio = total == 0 ? 0 : Math.Clamp((finished + failed + partial) / total, 0, 1);
        _canceled = canceled;
        OnPropertyChanged(nameof(HasPending));
        OnPropertyChanged(nameof(HasFailed));
        OnPropertyChanged(nameof(HasFinished));
        OnPropertyChanged(nameof(HasItems));
        OnPropertyChanged(nameof(CanResume));
        OnPropertyChanged(nameof(BannerText));
        OnPropertyChanged(nameof(CountText));
    }
}
