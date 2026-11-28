using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Reflection;
using System.Text.Json;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using AntigravityBridge.Native;
using AntigravityBridge.Services;
using Microsoft.Web.WebView2.Core;
using WinForms = System.Windows.Forms;

namespace AntigravityBridge;

public partial class MainWindow : Window
{
    private static readonly JsonSerializerOptions JsonOpts = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true
    };

    private readonly BridgeProcessManager _manager;
    private readonly bool _startMinimized;
    private WinForms.NotifyIcon? _trayIcon;
    private WinForms.ToolStripMenuItem? _trayStatusItem;
    private WinForms.ToolStripMenuItem? _trayToggleItem;
    private WinForms.ToolStripMenuItem? _trayCopyCodeItem;
    private WinForms.ToolStripMenuItem? _trayCopyTunnelItem;
    private bool _webViewReady;
    private bool _isExiting;
    private bool _shownTrayBalloon;

    public MainWindow(bool startMinimized = false)
    {
        _startMinimized = startMinimized;
        InitializeComponent();

        var settings = SettingsStore.Load();
        _manager = new BridgeProcessManager(settings);
        _manager.EventEmitted += OnManagerEvent;

        LoadWindowIcon();
        SetupTrayIcon();
        ApplyTheme(settings.Theme);

        SourceInitialized += (_, _) => ApplyTheme(_manager.Settings.Theme);
        Loaded += MainWindow_Loaded;
        Closing += MainWindow_Closing;

        if (_startMinimized)
        {
            _ = InitializeBackgroundAsync();
        }
    }

    private async Task InitializeBackgroundAsync()
    {
        if (_manager.Settings.AutoStartBridge)
        {
            await _manager.StartAsync();
        }
    }

    private async void MainWindow_Loaded(object sender, RoutedEventArgs e)
    {
        await InitializeWebViewAsync();
        if (_manager.Settings.AutoStartBridge && _manager.Status == "stopped")
        {
            _ = _manager.StartAsync();
        }
    }

    private async Task InitializeWebViewAsync()
    {
        try
        {
            FallbackOverlay.Visibility = Visibility.Collapsed;
            var userDataDir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "AntigravityBridge",
                "WebView2");
            Directory.CreateDirectory(userDataDir);

            var env = await CoreWebView2Environment.CreateAsync(null, userDataDir);
            await WebView.EnsureCoreWebView2Async(env);

            var s = WebView.CoreWebView2.Settings;
            s.AreDefaultContextMenusEnabled = false;
            s.AreDevToolsEnabled = false;
            s.IsStatusBarEnabled = false;
            s.IsZoomControlEnabled = false;

            WebView.CoreWebView2.WebMessageReceived += CoreWebView2_WebMessageReceived;
            WebView.CoreWebView2.NewWindowRequested += (_, args) =>
            {
                args.Handled = true;
                OpenExternalUrl(args.Uri);
            };
            WebView.CoreWebView2.NavigationStarting += (_, args) =>
            {
                if (args.Uri.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
                    args.Uri.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
                {
                    args.Cancel = true;
                    OpenExternalUrl(args.Uri);
                }
            };

            var html = LoadEmbeddedHtml();
            _webViewReady = true;
            WebView.NavigateToString(html);
        }
        catch (Exception ex)
        {
            FallbackMessage.Text = $"WebView2 界面初始化失败：{ex.Message}\n\nPC Bridge 后台服务仍可运行，您可以先在浏览器中打开控制台。";
            FallbackOverlay.Visibility = Visibility.Visible;
        }
    }

    private static string LoadEmbeddedHtml()
    {
        var asm = Assembly.GetExecutingAssembly();
        using var stream = asm.GetManifestResourceStream("AntigravityBridge.UI.index.html")
            ?? throw new FileNotFoundException("Embedded UI resource not found.");
        using var reader = new StreamReader(stream);
        return reader.ReadToEnd();
    }

    private void LoadWindowIcon()
    {
        try
        {
            var asm = Assembly.GetExecutingAssembly();
            using var stream = asm.GetManifestResourceStream("AntigravityBridge.Assets.app.ico");
            if (stream != null)
            {
                var ms = new MemoryStream();
                stream.CopyTo(ms);
                ms.Position = 0;
                Icon = BitmapFrame.Create(ms, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnLoad);
            }
        }
        catch { }
    }

    private Icon LoadDrawingIcon()
    {
        try
        {
            var asm = Assembly.GetExecutingAssembly();
            using var stream = asm.GetManifestResourceStream("AntigravityBridge.Assets.app.ico");
            if (stream != null)
            {
                return new Icon(stream);
            }
        }
        catch { }
        return SystemIcons.Application;
    }

    private void SetupTrayIcon()
    {
        var menu = new WinForms.ContextMenuStrip();

        _trayStatusItem = new WinForms.ToolStripMenuItem("状态: 未启动") { Enabled = false };
        var showItem = new WinForms.ToolStripMenuItem("显示主窗口", null, (_, _) => Dispatcher.BeginInvoke(RestoreFromTray));
        _trayToggleItem = new WinForms.ToolStripMenuItem("启动 Bridge", null, async (_, _) =>
        {
            if (_manager.Status is "running" or "starting")
                await _manager.StopAsync();
            else
                await _manager.StartAsync();
        });
        _trayCopyCodeItem = new WinForms.ToolStripMenuItem("复制 6 位配对码", null, (_, _) => CopyPairingCodeFromTray()) { Enabled = false };
        _trayCopyTunnelItem = new WinForms.ToolStripMenuItem("复制 Cloudflared 地址", null, (_, _) => CopyTunnelUrlFromTray()) { Enabled = false };
        var browserItem = new WinForms.ToolStripMenuItem("在浏览器打开 /pair", null, (_, _) =>
            OpenExternalUrl($"http://127.0.0.1:{_manager.RunningPort}/pair"));
        var exitItem = new WinForms.ToolStripMenuItem("退出并停止服务", null, (_, _) => Dispatcher.BeginInvoke(() => _ = ExitApplicationAsync()));

        menu.Items.Add(_trayStatusItem);
        menu.Items.Add(new WinForms.ToolStripSeparator());
        menu.Items.Add(showItem);
        menu.Items.Add(_trayToggleItem);
        menu.Items.Add(new WinForms.ToolStripSeparator());
        menu.Items.Add(_trayCopyCodeItem);
        menu.Items.Add(_trayCopyTunnelItem);
        menu.Items.Add(browserItem);
        menu.Items.Add(new WinForms.ToolStripSeparator());
        menu.Items.Add(exitItem);

        _trayIcon = new WinForms.NotifyIcon
        {
            Icon = LoadDrawingIcon(),
            Text = "Antigravity Remote — PC Bridge",
            Visible = true,
            ContextMenuStrip = menu
        };
        _trayIcon.DoubleClick += (_, _) => Dispatcher.BeginInvoke(RestoreFromTray);
    }

    private void UpdateTrayMenu()
    {
        if (_trayIcon == null) return;
        Dispatcher.BeginInvoke(() =>
        {
            var st = _manager.Status;
            var statusLabel = st switch
            {
                "running" => $"运行中 · 端口 {_manager.RunningPort}",
                "starting" => "正在启动...",
                "building" => "正在编译...",
                "stopping" => "正在停止...",
                "error" => "异常",
                _ => "已停止"
            };

            if (_trayStatusItem != null) _trayStatusItem.Text = $"状态: {statusLabel}";
            if (_trayToggleItem != null)
            {
                _trayToggleItem.Text = st is "running" or "starting" ? "停止 Bridge" : "启动 Bridge";
                _trayToggleItem.Enabled = st is not "building" and not "stopping";
            }

            string? code = null;
            string? tunnelUrl = null;
            if (_manager.LastBridgeState is JsonElement el)
            {
                if (el.TryGetProperty("pairing", out var p) && p.TryGetProperty("code", out var c))
                    code = c.GetString();
                if (el.TryGetProperty("cloudflared", out var cf) && cf.TryGetProperty("publicUrl", out var u))
                    tunnelUrl = u.GetString();
            }

            if (_trayCopyCodeItem != null)
            {
                _trayCopyCodeItem.Enabled = !string.IsNullOrEmpty(code);
                _trayCopyCodeItem.Text = string.IsNullOrEmpty(code) ? "复制 6 位配对码" : $"复制配对码 ({code})";
            }
            if (_trayCopyTunnelItem != null)
            {
                _trayCopyTunnelItem.Enabled = !string.IsNullOrEmpty(tunnelUrl);
            }

            var tip = $"Antigravity Bridge ({statusLabel})";
            _trayIcon.Text = tip.Length > 63 ? tip[..63] : tip;
        });
    }

    private void CopyPairingCodeFromTray()
    {
        if (_manager.LastBridgeState is JsonElement el &&
            el.TryGetProperty("pairing", out var p) &&
            p.TryGetProperty("code", out var c))
        {
            var code = c.GetString();
            if (!string.IsNullOrEmpty(code))
            {
                Dispatcher.BeginInvoke(() =>
                {
                    System.Windows.Clipboard.SetText(code);
                    _trayIcon?.ShowBalloonTip(1800, "Antigravity Bridge", $"已复制配对码：{code}", WinForms.ToolTipIcon.Info);
                });
            }
        }
    }

    private void CopyTunnelUrlFromTray()
    {
        if (_manager.LastBridgeState is JsonElement el &&
            el.TryGetProperty("cloudflared", out var cf) &&
            cf.TryGetProperty("publicUrl", out var u))
        {
            var url = u.GetString();
            if (!string.IsNullOrEmpty(url))
            {
                Dispatcher.BeginInvoke(() =>
                {
                    System.Windows.Clipboard.SetText(url);
                    _trayIcon?.ShowBalloonTip(1800, "Antigravity Bridge", $"已复制隧道地址：{url}", WinForms.ToolTipIcon.Info);
                });
            }
        }
    }

    public void RestoreFromTray()
    {
        if (!IsVisible) Show();
        if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal;
        Activate();
        Topmost = true;
        Topmost = false;
        Focus();

        if (!_webViewReady)
        {
            _ = InitializeWebViewAsync();
        }
    }

    private void HideToTray(bool showTip = false)
    {
        Hide();
        if (showTip && !_shownTrayBalloon)
        {
            _shownTrayBalloon = true;
            _trayIcon?.ShowBalloonTip(
                2200,
                "Antigravity Bridge 仍在后台运行",
                "点击右下角系统托盘图标可重新打开窗口，右键可完全退出。",
                WinForms.ToolTipIcon.Info);
        }
    }

    private void ApplyTheme(string themePreference)
    {
        bool dark = WindowTheme.ResolveDarkMode(themePreference);
        Background = new SolidColorBrush(dark
            ? System.Windows.Media.Color.FromRgb(18, 20, 24)
            : System.Windows.Media.Color.FromRgb(248, 250, 253));
        WindowTheme.ApplyTitleBarTheme(this, dark);
    }

    private void OnManagerEvent(string type, object? payload)
    {
        if (type == "hostSnapshot")
        {
            UpdateTrayMenu();
        }
        PostToWeb(new { kind = "event", type, payload });
    }

    private void PostToWeb(object message)
    {
        if (!_webViewReady) return;
        var json = JsonSerializer.Serialize(message, JsonOpts);
        Dispatcher.BeginInvoke(() =>
        {
            try
            {
                WebView.CoreWebView2?.PostWebMessageAsJson(json);
            }
            catch { }
        });
    }

    private async void CoreWebView2_WebMessageReceived(object? sender, CoreWebView2WebMessageReceivedEventArgs e)
    {
        string? reqId = null;
        try
        {
            using var doc = JsonDocument.Parse(e.WebMessageAsJson);
            var root = doc.RootElement;
            reqId = root.TryGetProperty("id", out var idEl) ? idEl.GetString() : null;
            var method = root.TryGetProperty("method", out var mEl) ? mEl.GetString() ?? "" : "";
            var hasParams = root.TryGetProperty("params", out var paramsEl);

            object? result = await HandleRpcAsync(method, hasParams ? paramsEl : default);

            if (reqId != null)
            {
                PostToWeb(new { kind = "response", id = reqId, ok = true, data = result });
            }
        }
        catch (Exception ex)
        {
            if (reqId != null)
            {
                PostToWeb(new { kind = "response", id = reqId, ok = false, error = ex.Message });
            }
        }
    }

    private async Task<object?> HandleRpcAsync(string method, JsonElement p)
    {
        switch (method)
        {
            case "init":
                UpdateTrayMenu();
                return new
                {
                    host = _manager.GetHostSnapshot(),
                    logs = _manager.GetLogs(),
                    resolvedDark = WindowTheme.ResolveDarkMode(_manager.Settings.Theme),
                    appVersion = "1.0.0"
                };

            case "bridge.start":
            {
                bool rebuild = p.ValueKind == JsonValueKind.Object &&
                               p.TryGetProperty("forceRebuild", out var fr) && fr.GetBoolean();
                await _manager.StartAsync(rebuild);
                return _manager.GetHostSnapshot();
            }

            case "bridge.stop":
                await _manager.StopAsync();
                return _manager.GetHostSnapshot();

            case "bridge.restart":
            {
                bool rebuild = p.ValueKind == JsonValueKind.Object &&
                               p.TryGetProperty("forceRebuild", out var fr) && fr.GetBoolean();
                await _manager.RestartAsync(rebuild);
                return _manager.GetHostSnapshot();
            }

            case "bridge.refresh":
                await _manager.RefreshBridgeStateOnceAsync();
                return _manager.GetHostSnapshot();

            case "bridge.setQrChannel":
            {
                var ch = p.ValueKind == JsonValueKind.Object && p.TryGetProperty("channel", out var c)
                    ? c.GetString() ?? "auto"
                    : "auto";
                _manager.SetQrChannel(ch);
                return new { ok = true };
            }

            case "pair.refreshCode":
                return await _manager.ProxyPostAsync("/pair/api/pair/refresh-code");

            case "security.update":
                return await _manager.ProxyPostAsync("/pair/api/security", p.ValueKind == JsonValueKind.Object ? p.GetRawText() : "{}");

            case "devices.revoke":
            {
                var devId = p.ValueKind == JsonValueKind.Object && p.TryGetProperty("id", out var id)
                    ? id.GetString() ?? ""
                    : "";
                return await _manager.ProxyPostAsync($"/pair/api/devices/{Uri.EscapeDataString(devId)}/revoke");
            }

            case "devices.revokeLegacy":
                return await _manager.ProxyPostAsync("/pair/api/devices/revoke-legacy");

            case "cf.start":
                return await _manager.ProxyPostAsync("/pair/api/cloudflared/start", p.ValueKind == JsonValueKind.Object ? p.GetRawText() : "{}");

            case "cf.stop":
                return await _manager.ProxyPostAsync("/pair/api/cloudflared/stop");

            case "cf.saveConfig":
                return await _manager.ProxyPostAsync("/pair/api/cloudflared/config", p.ValueKind == JsonValueKind.Object ? p.GetRawText() : "{}");

            case "cf.install":
                return await _manager.ProxyPostAsync("/pair/api/cloudflared/install");

            case "logs.clear":
                _manager.ClearLogs();
                return new { ok = true };

            case "settings.save":
            {
                var next = JsonSerializer.Deserialize<DesktopSettings>(p.GetRawText(), JsonOpts) ?? new DesktopSettings();
                _manager.UpdateSettings(next);
                var resolvedDark = WindowTheme.ResolveDarkMode(_manager.Settings.Theme);
                Dispatcher.Invoke(() => ApplyTheme(_manager.Settings.Theme));
                return new { host = _manager.GetHostSnapshot(), resolvedDark };
            }

            case "dialog.browseBridgeDir":
            {
                string? selected = null;
                Dispatcher.Invoke(() =>
                {
                    using var dlg = new WinForms.FolderBrowserDialog
                    {
                        Description = "选择 pc-bridge 目录（包含 package.json）",
                        UseDescriptionForTitle = true,
                        InitialDirectory = SettingsStore.ResolveBridgeDir(_manager.Settings.BridgeDirOverride) ?? Environment.CurrentDirectory
                    };
                    if (dlg.ShowDialog() == WinForms.DialogResult.OK)
                    {
                        selected = dlg.SelectedPath;
                    }
                });
                return new { path = selected };
            }

            case "system.copyText":
            {
                var text = p.ValueKind == JsonValueKind.Object && p.TryGetProperty("text", out var t)
                    ? t.GetString() ?? ""
                    : "";
                if (!string.IsNullOrEmpty(text))
                {
                    Dispatcher.Invoke(() => System.Windows.Clipboard.SetText(text));
                }
                return new { ok = true };
            }

            case "system.openExternal":
            {
                var url = p.ValueKind == JsonValueKind.Object && p.TryGetProperty("url", out var u)
                    ? u.GetString() ?? ""
                    : "";
                OpenExternalUrl(url);
                return new { ok = true };
            }

            case "system.openStateDir":
                Directory.CreateDirectory(SettingsStore.StateDir);
                OpenExternalUrl(SettingsStore.StateDir);
                return new { ok = true };

            case "system.hideToTray":
                Dispatcher.BeginInvoke(() => HideToTray(false));
                return new { ok = true };

            case "system.exitApp":
                Dispatcher.BeginInvoke(() => _ = ExitApplicationAsync());
                return new { ok = true };

            default:
                throw new InvalidOperationException($"Unknown desktop RPC method: {method}");
        }
    }

    private static void OpenExternalUrl(string? target)
    {
        if (string.IsNullOrWhiteSpace(target)) return;
        try
        {
            Process.Start(new ProcessStartInfo
            {
                FileName = target,
                UseShellExecute = true
            });
        }
        catch { }
    }

    private void MainWindow_Closing(object? sender, CancelEventArgs e)
    {
        if (!_isExiting && _manager.Settings.MinimizeToTrayOnClose)
        {
            e.Cancel = true;
            HideToTray(showTip: true);
            return;
        }

        if (!_isExiting)
        {
            e.Cancel = true;
            _ = ExitApplicationAsync();
        }
    }

    private async Task ExitApplicationAsync()
    {
        if (_isExiting) return;
        _isExiting = true;

        try
        {
            Hide();
            if (_trayIcon != null)
            {
                _trayIcon.Visible = false;
                _trayIcon.Dispose();
                _trayIcon = null;
            }
            await _manager.StopAsync();
            _manager.Dispose();
        }
        finally
        {
            System.Windows.Application.Current.Shutdown();
        }
    }

    private void OpenBrowserFallback_Click(object sender, RoutedEventArgs e)
    {
        OpenExternalUrl($"http://127.0.0.1:{_manager.RunningPort}/pair");
    }

    private async void RetryWebView_Click(object sender, RoutedEventArgs e)
    {
        await InitializeWebViewAsync();
    }
}
