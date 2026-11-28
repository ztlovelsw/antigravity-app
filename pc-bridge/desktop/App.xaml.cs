using System.Windows;
using AntigravityBridge.Native;

namespace AntigravityBridge;

public partial class App : System.Windows.Application
{
    private SingleInstanceGuard? _instanceGuard;
    private MainWindow? _mainWindow;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        _instanceGuard = new SingleInstanceGuard("AntigravityRemote_PCBridge_Desktop_SingleInstance");
        if (!_instanceGuard.IsFirstInstance)
        {
            _instanceGuard.SignalFirstInstance();
            Shutdown(0);
            return;
        }

        var startMinimized = e.Args.Any(a =>
            string.Equals(a, "--minimized", StringComparison.OrdinalIgnoreCase) ||
            string.Equals(a, "--tray", StringComparison.OrdinalIgnoreCase));

        _mainWindow = new MainWindow(startMinimized);
        MainWindow = _mainWindow;

        _instanceGuard.StartListening(() =>
        {
            Dispatcher.BeginInvoke(() => _mainWindow?.RestoreFromTray());
        });

        if (!startMinimized)
        {
            _mainWindow.Show();
        }
    }

    protected override void OnExit(ExitEventArgs e)
    {
        _instanceGuard?.Dispose();
        base.OnExit(e);
    }
}
