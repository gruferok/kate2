using System.Threading;
using System.Windows;
using System.Windows.Threading;
using Emo.Core.Util;
using Emo.Desktop.Infrastructure;
using Emo.Desktop.Services;
using Emo.Desktop.ViewModels;

namespace Emo.Desktop;

public partial class App : Application
{
    private const string InstanceMutexName = @"Local\EMO.Desktop.SingleInstance";
    private const string ActivateEventName = @"Local\EMO.Desktop.Activate";

    private Mutex? _instanceMutex;
    private EventWaitHandle? _activateEvent;
    private AppServices? _services;

    protected override void OnStartup(StartupEventArgs e)
    {
        // One player per user: a second launch just brings the first window forward.
        _instanceMutex = new Mutex(true, InstanceMutexName, out var first);
        if (!first)
        {
            try
            {
                using var ev = EventWaitHandle.OpenExisting(ActivateEventName);
                // We hold the foreground right (the user just launched us); the
                // first instance doesn't, so hand it over before waking it.
                NativeMethods.AllowAnyProcessToTakeForeground();
                ev.Set();
            }
            catch (Exception)
            {
            }
            Shutdown();
            return;
        }
        _activateEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ActivateEventName);
        // A registered wait costs no dedicated thread.
        ThreadPool.RegisterWaitForSingleObject(_activateEvent, (_, _) => Dispatcher.InvokeAsync(ActivateMainWindow), null, Timeout.Infinite, false);

        base.OnStartup(e);
        NativeMethods.SetAppId("EMO.Desktop");

        _services = new AppServices(Dispatcher);
        Cover.Cache = _services.Images;
        var services = _services;
        DispatcherUnhandledException += OnDispatcherUnhandledException;
        TaskScheduler.UnobservedTaskException += (_, args) =>
        {
            services.Log.W("App", "unobserved task exception", args.Exception);
            services.Log.Flush();
            args.SetObserved();
        };
        // Exceptions on non-UI threads kill the process with no Closed event:
        // at least leave the reason in the log file.
        AppDomain.CurrentDomain.UnhandledException += (_, args) =>
        {
            services.Log.E("App", $"fatal unhandled exception (terminating={args.IsTerminating})", args.ExceptionObject as Exception);
            services.Log.Flush();
        };

        var vm = new MainViewModel(_services, Dispatcher);
        // Logoff/shutdown/update-restart may never deliver Closed. Save state
        // but don't dispose: another app can still veto the logoff and we'd
        // keep running with a dead player.
        SessionEnding += (_, _) =>
        {
            vm.SaveState();
            services.Log.Flush();
        };
        var window = new MainWindow(vm);
        MainWindow = window;
        window.Show();
        vm.Initialize();
    }

    private void ActivateMainWindow()
    {
        if (MainWindow == null) return;
        if (MainWindow.WindowState == WindowState.Minimized) MainWindow.WindowState = WindowState.Normal;
        MainWindow.Show();
        MainWindow.Activate();
    }

    private void OnDispatcherUnhandledException(object sender, DispatcherUnhandledExceptionEventArgs e)
    {
        _services?.Log.E("App", "unhandled UI exception", e.Exception);
        // Keep the player alive: surface the problem instead of dying mid-song.
        MainViewModel.Instance?.Toast("Ошибка: " + e.Exception.Message);
        e.Handled = true;
    }

    protected override void OnExit(ExitEventArgs e)
    {
        _activateEvent?.Dispose();
        _instanceMutex?.Dispose();
        base.OnExit(e);
    }
}
