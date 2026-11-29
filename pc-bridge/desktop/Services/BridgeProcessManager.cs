using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using AntigravityBridge.Native;

namespace AntigravityBridge.Services;

public sealed record LogEntry(long Id, string Time, string Level, string Source, string Text);

public sealed class BridgeProcessManager : IDisposable
{
    private static readonly Regex AnsiRegex = new(@"\x1B\[[0-9;?]*[ -/]*[@-~]", RegexOptions.Compiled);
    private const int MaxLogEntries = 1000;

    private readonly ProcessJobObject _job = new();
    private readonly HttpClient _http = new() { Timeout = TimeSpan.FromSeconds(15) };
    private readonly SemaphoreSlim _lifecycleLock = new(1, 1);
    private readonly object _stateLock = new();
    private readonly object _logLock = new();
    private readonly Queue<LogEntry> _logs = new();

    private Process? _process;
    private CancellationTokenSource? _pollCts;
    private CancellationTokenSource? _startCts;
    private DesktopSettings _settings;
    private string _desktopToken = string.Empty;
    private string _status = "stopped"; // stopped | building | starting | running | stopping | error
    private string? _lastError;
    private JsonElement? _lastBridgeState;
    private long _logSeq;
    private int _runningPort;
    private bool _disposed;

    public event Action<string, object?>? EventEmitted;

    public DesktopSettings Settings => _settings;
    public string Status { get { lock (_stateLock) return _status; } }
    public string? LastError { get { lock (_stateLock) return _lastError; } }
    public int RunningPort { get { lock (_stateLock) return _runningPort > 0 ? _runningPort : _settings.Port; } }
    public JsonElement? LastBridgeState { get { lock (_stateLock) return _lastBridgeState; } }

    public BridgeProcessManager(DesktopSettings settings)
    {
        _settings = settings;
        _runningPort = settings.Port;
    }

    public object GetHostSnapshot()
    {
        var bridgeDir = SettingsStore.ResolveBridgeDir(_settings.BridgeDirOverride);
        var nodePath = SettingsStore.ResolveNodeExecutable(_settings.NodePathOverride);
        string status;
        string? lastError;
        int port;
        int? pid;
        JsonElement? bridgeState;
        lock (_stateLock)
        {
            status = _status;
            lastError = _lastError;
            port = _runningPort > 0 ? _runningPort : _settings.Port;
            pid = _process is { HasExited: false } p ? p.Id : (int?)null;
            bridgeState = _lastBridgeState;
        }
        return new
        {
            status,
            lastError,
            port,
            pid,
            bridgeDir,
            nodePath,
            stateDir = SettingsStore.StateDir,
            settings = _settings,
            bridgeState
        };
    }

    public List<LogEntry> GetLogs()
    {
        lock (_logLock)
        {
            return _logs.ToList();
        }
    }

    public void ClearLogs()
    {
        lock (_logLock)
        {
            _logs.Clear();
        }
        Emit("logsCleared", null);
    }

    public void UpdateSettings(DesktopSettings next)
    {
        _settings = SettingsStore.Save(next);
        Emit("hostSnapshot", GetHostSnapshot());
    }

    public void SetQrChannel(string channel)
    {
        if (channel is "auto" or "cloudflared" or "tailscale")
        {
            _settings.QrChannel = channel;
            SettingsStore.Save(_settings);
            _ = RefreshBridgeStateOnceAsync();
        }
    }

    private void CancelPendingStart()
    {
        CancellationTokenSource? cts;
        lock (_stateLock)
        {
            cts = _startCts;
        }
        try { cts?.Cancel(); } catch { }
    }

    public async Task StartAsync(bool forceRebuild = false)
    {
        await _lifecycleLock.WaitAsync();
        using var startCts = new CancellationTokenSource();
        lock (_stateLock)
        {
            _startCts = startCts;
        }
        try
        {
            if (_disposed) return;
            lock (_stateLock)
            {
                if (_process is { HasExited: false })
                {
                    return;
                }
                _lastError = null;
            }

            var ct = startCts.Token;
            var bridgeDir = SettingsStore.ResolveBridgeDir(_settings.BridgeDirOverride);
            if (bridgeDir == null)
            {
                SetStatus("error", "未找到 pc-bridge 目录，请在「应用设置」中指定 pc-bridge 所在路径。");
                AppendLog("error", "system", LastError!);
                return;
            }

            var nodePath = SettingsStore.ResolveNodeExecutable(_settings.NodePathOverride);
            if (nodePath == null)
            {
                SetStatus("error", "未检测到 Node.js (需要 Node.js 22+)，请安装 Node.js 或在设置中指定 node.exe 路径。");
                AppendLog("error", "system", LastError!);
                return;
            }

            if (forceRebuild || NeedsInstallOrBuild(bridgeDir))
            {
                SetStatus("building");
                var ok = await EnsureBuiltAsync(bridgeDir, forceRebuild, ct);
                if (!ok)
                {
                    SetStatus("error", "pc-bridge 依赖安装或 TypeScript 编译失败，请查看实时日志。");
                    return;
                }
            }

            ct.ThrowIfCancellationRequested();

            var distEntry = Path.Combine(bridgeDir, "dist", "index.js");
            if (!File.Exists(distEntry))
            {
                SetStatus("error", $"找不到编译产物: {distEntry}");
                AppendLog("error", "system", LastError!);
                return;
            }

            var port = _settings.Port;
            lock (_stateLock)
            {
                _desktopToken = Convert.ToHexString(RandomNumberGenerator.GetBytes(24)).ToLowerInvariant();
                _runningPort = port;
            }
            SetStatus("starting");

            var args = new List<string>
            {
                "--no-warnings",
                distEntry,
                $"--port={port}"
            };
            if (_settings.AutoStartCloudflared)
            {
                args.Add("--cloudflared");
            }

            var psi = new ProcessStartInfo
            {
                FileName = nodePath,
                WorkingDirectory = bridgeDir,
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                StandardOutputEncoding = Encoding.UTF8,
                StandardErrorEncoding = Encoding.UTF8
            };
            foreach (var a in args) psi.ArgumentList.Add(a);
            psi.Environment["AGY_BRIDGE_DESKTOP_TOKEN"] = _desktopToken;
            psi.Environment["AGY_BRIDGE_PORT"] = port.ToString();
            psi.Environment["NO_COLOR"] = "1";

            AppendLog("system", "system", $"正在启动 pc-bridge (端口 {port})...");

            var proc = new Process { StartInfo = psi, EnableRaisingEvents = true };
            proc.OutputDataReceived += (_, e) =>
            {
                if (e.Data != null) HandleChildLogLine(e.Data, isError: false);
            };
            proc.ErrorDataReceived += (_, e) =>
            {
                if (e.Data != null) HandleChildLogLine(e.Data, isError: true);
            };
            proc.Exited += (_, _) =>
            {
                var exitCode = -1;
                try { exitCode = proc.ExitCode; } catch { }
                bool wasActive;
                bool wasStopping;
                lock (_stateLock)
                {
                    wasActive = ReferenceEquals(_process, proc);
                    wasStopping = _status == "stopping";
                    if (wasActive)
                    {
                        _process = null;
                        _lastBridgeState = null;
                    }
                }
                if (wasActive)
                {
                    StopPolling();
                    if (!wasStopping)
                    {
                        var err = exitCode == 0 ? null : $"pc-bridge 进程意外退出 (退出码 {exitCode})";
                        SetStatus(exitCode == 0 ? "stopped" : "error", err);
                        AppendLog(exitCode == 0 ? "system" : "error", "system",
                            exitCode == 0 ? "pc-bridge 已停止。" : err!);
                    }
                    else
                    {
                        SetStatus("stopped");
                        AppendLog("system", "system", "pc-bridge 已安全停止。");
                    }
                }
            };

            if (!proc.Start())
            {
                SetStatus("error", "无法启动 node.exe 进程。");
                AppendLog("error", "system", LastError!);
                return;
            }

            _job.AddProcess(proc);
            lock (_stateLock)
            {
                _process = proc;
            }
            proc.BeginOutputReadLine();
            proc.BeginErrorReadLine();

            // Wait for local HTTP server readiness (up to 15s)
            var ready = await WaitForBridgeReadyAsync(proc, TimeSpan.FromSeconds(15), ct);
            if (ready && !proc.HasExited)
            {
                SetStatus("running");
                AppendLog("system", "system", $"pc-bridge 启动成功，本地控制台: http://127.0.0.1:{port}/pair");
                StartPolling();
            }
            else if (!proc.HasExited && !ct.IsCancellationRequested)
            {
                // Still keep polling in case slow startup finishes shortly
                SetStatus("starting", "服务仍在初始化中...");
                StartPolling();
            }
        }
        catch (OperationCanceledException)
        {
            SetStatus("stopped");
            AppendLog("system", "system", "已取消启动 pc-bridge。");
        }
        catch (Exception ex)
        {
            SetStatus("error", $"启动失败: {ex.Message}");
            AppendLog("error", "system", LastError!);
        }
        finally
        {
            lock (_stateLock)
            {
                if (ReferenceEquals(_startCts, startCts))
                {
                    _startCts = null;
                }
            }
            _lifecycleLock.Release();
        }
    }

    public async Task StopAsync()
    {
        CancelPendingStart();
        await _lifecycleLock.WaitAsync();
        try
        {
            await StopInternalAsync();
        }
        finally
        {
            _lifecycleLock.Release();
        }
    }

    public async Task RestartAsync(bool forceRebuild = false)
    {
        await StopAsync();
        await StartAsync(forceRebuild);
    }

    private async Task StopInternalAsync()
    {
        Process? proc;
        lock (_stateLock)
        {
            proc = _process;
        }
        StopPolling();

        if (proc == null || proc.HasExited)
        {
            lock (_stateLock)
            {
                _process = null;
                _lastBridgeState = null;
            }
            SetStatus("stopped");
            return;
        }

        SetStatus("stopping");
        AppendLog("system", "system", "正在优雅停止 pc-bridge 与隧道服务...");

        try
        {
            using var req = CreateLocalRequest(HttpMethod.Post, "/pair/api/shutdown");
            req.Content = new StringContent("{}", Encoding.UTF8, "application/json");
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(3));
            await _http.SendAsync(req, cts.Token);
        }
        catch
        {
            // Fallback to process kill if HTTP shutdown isn't reachable
        }

        try
        {
            using var waitCts = new CancellationTokenSource(TimeSpan.FromSeconds(4));
            await proc.WaitForExitAsync(waitCts.Token);
        }
        catch
        {
            try
            {
                if (!proc.HasExited)
                {
                    proc.Kill(entireProcessTree: true);
                    using var killWaitCts = new CancellationTokenSource(TimeSpan.FromSeconds(2));
                    await proc.WaitForExitAsync(killWaitCts.Token);
                }
            }
            catch { }
        }

        lock (_stateLock)
        {
            if (ReferenceEquals(_process, proc))
            {
                _process = null;
            }
            _lastBridgeState = null;
        }
        SetStatus("stopped");
    }

    public async Task<JsonElement> ProxyPostAsync(string relativePath, string? jsonBody = null)
    {
        Process? proc;
        lock (_stateLock)
        {
            proc = _process;
        }
        if (proc == null || proc.HasExited)
        {
            throw new InvalidOperationException("pc-bridge 当前未运行，请先启动服务。");
        }

        using var req = CreateLocalRequest(HttpMethod.Post, relativePath);
        req.Content = new StringContent(string.IsNullOrWhiteSpace(jsonBody) ? "{}" : jsonBody, Encoding.UTF8, "application/json");

        using var res = await _http.SendAsync(req);
        var text = await res.Content.ReadAsStringAsync();

        if (!res.IsSuccessStatusCode)
        {
            var errMsg = $"请求失败 (HTTP {(int)res.StatusCode})";
            try
            {
                using var doc = JsonDocument.Parse(text);
                if (doc.RootElement.TryGetProperty("error", out var e))
                {
                    errMsg = e.GetString() ?? errMsg;
                }
            }
            catch { }
            throw new InvalidOperationException(errMsg);
        }

        await RefreshBridgeStateOnceAsync();
        using var okDoc = JsonDocument.Parse(string.IsNullOrWhiteSpace(text) ? "{}" : text);
        return okDoc.RootElement.Clone();
    }

    public async Task RefreshBridgeStateOnceAsync()
    {
        Process? proc;
        lock (_stateLock)
        {
            proc = _process;
        }
        if (proc == null || proc.HasExited) return;
        try
        {
            var path = $"/pair/api/state?qrChannel={Uri.EscapeDataString(_settings.QrChannel)}";
            using var req = CreateLocalRequest(HttpMethod.Get, path);
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            using var res = await _http.SendAsync(req, cts.Token);
            if (!res.IsSuccessStatusCode) return;

            var json = await res.Content.ReadAsStringAsync(cts.Token);
            using var doc = JsonDocument.Parse(json);
            if (!IsManagedChildResponse(doc.RootElement, proc)) return;

            bool updated = false;
            lock (_stateLock)
            {
                if (!_disposed && ReferenceEquals(_process, proc) && !proc.HasExited && _status != "stopping")
                {
                    _lastBridgeState = doc.RootElement.Clone();
                    if (_status == "starting")
                    {
                        _status = "running";
                        _lastError = null;
                    }
                    updated = true;
                }
            }
            if (updated)
            {
                Emit("hostSnapshot", GetHostSnapshot());
            }
        }
        catch
        {
            // Transient poll failure ignored
        }
    }

    private static bool IsManagedChildResponse(JsonElement root, Process proc)
    {
        if (root.TryGetProperty("pid", out var pidEl) && pidEl.TryGetInt32(out var pid) && pid != proc.Id)
        {
            return false;
        }
        if (root.TryGetProperty("desktopManaged", out var dmEl) && dmEl.ValueKind is JsonValueKind.True or JsonValueKind.False && !dmEl.GetBoolean())
        {
            return false;
        }
        return true;
    }

    private HttpRequestMessage CreateLocalRequest(HttpMethod method, string relativePath)
    {
        var uri = $"http://127.0.0.1:{RunningPort}{relativePath}";
        var req = new HttpRequestMessage(method, uri);
        if (!string.IsNullOrEmpty(_desktopToken))
        {
            req.Headers.Add("X-Bridge-Desktop-Token", _desktopToken);
        }
        return req;
    }

    private async Task<bool> WaitForBridgeReadyAsync(Process proc, TimeSpan timeout, CancellationToken ct)
    {
        var deadline = DateTime.UtcNow + timeout;
        while (DateTime.UtcNow < deadline && !proc.HasExited && !ct.IsCancellationRequested)
        {
            try
            {
                using var req = CreateLocalRequest(HttpMethod.Get, $"/pair/api/state?qrChannel={Uri.EscapeDataString(_settings.QrChannel)}");
                using var timeoutCts = new CancellationTokenSource(TimeSpan.FromSeconds(2));
                using var linkedCts = CancellationTokenSource.CreateLinkedTokenSource(ct, timeoutCts.Token);
                using var res = await _http.SendAsync(req, linkedCts.Token);
                if (res.IsSuccessStatusCode)
                {
                    var json = await res.Content.ReadAsStringAsync(linkedCts.Token);
                    using var doc = JsonDocument.Parse(json);
                    if (IsManagedChildResponse(doc.RootElement, proc))
                    {
                        lock (_stateLock)
                        {
                            _lastBridgeState = doc.RootElement.Clone();
                        }
                        return true;
                    }
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch
            {
                // Keep retrying until ready
            }
            await Task.Delay(350, ct);
        }
        return false;
    }

    private void StartPolling()
    {
        StopPolling();
        _pollCts = new CancellationTokenSource();
        var token = _pollCts.Token;

        _ = Task.Run(async () =>
        {
            while (!token.IsCancellationRequested)
            {
                await RefreshBridgeStateOnceAsync();
                try
                {
                    await Task.Delay(2500, token);
                }
                catch (OperationCanceledException)
                {
                    break;
                }
            }
        }, token);
    }

    private void StopPolling()
    {
        try { _pollCts?.Cancel(); } catch { }
        _pollCts?.Dispose();
        _pollCts = null;
    }

    private static string? ComputeFileSha256Hex(string filePath)
    {
        if (!File.Exists(filePath)) return null;
        using var stream = File.OpenRead(filePath);
        var hash = SHA256.HashData(stream);
        return Convert.ToHexString(hash);
    }

    private static bool NeedsDependencyInstall(string bridgeDir)
    {
        var nodeModules = Path.Combine(bridgeDir, "node_modules");
        if (!Directory.Exists(nodeModules)) return true;

        var lockFile = Path.Combine(bridgeDir, "package-lock.json");
        if (!File.Exists(lockFile)) return false;

        var lockStamp = Path.Combine(nodeModules, ".lock-hash");
        var currentHash = ComputeFileSha256Hex(lockFile);
        var savedHash = File.Exists(lockStamp) ? File.ReadAllText(lockStamp).Trim() : string.Empty;
        return !string.Equals(currentHash, savedHash, StringComparison.OrdinalIgnoreCase);
    }

    private static bool NeedsInstallOrBuild(string bridgeDir)
    {
        if (NeedsDependencyInstall(bridgeDir)) return true;

        var distEntry = Path.Combine(bridgeDir, "dist", "index.js");
        if (!File.Exists(distEntry)) return true;

        var distTime = File.GetLastWriteTimeUtc(distEntry);
        var srcDir = Path.Combine(bridgeDir, "src");
        if (Directory.Exists(srcDir))
        {
            foreach (var file in Directory.EnumerateFiles(srcDir, "*", SearchOption.AllDirectories))
            {
                if (File.GetLastWriteTimeUtc(file) > distTime) return true;
            }
        }
        foreach (var cfg in new[] { "package.json", "package-lock.json", "tsconfig.json" })
        {
            var p = Path.Combine(bridgeDir, cfg);
            if (File.Exists(p) && File.GetLastWriteTimeUtc(p) > distTime) return true;
        }
        return false;
    }

    private async Task<bool> EnsureBuiltAsync(string bridgeDir, bool forceRebuild, CancellationToken ct)
    {
        var npmCmd = ResolveNpmCmd();
        if (npmCmd == null)
        {
            AppendLog("error", "build", "未找到 npm.cmd，无法自动安装依赖或编译 TypeScript。");
            return false;
        }

        if (NeedsDependencyInstall(bridgeDir))
        {
            var lockFile = Path.Combine(bridgeDir, "package-lock.json");
            var hasLock = File.Exists(lockFile);
            AppendLog("system", "build", hasLock ? "正在同步 pc-bridge 依赖 (npm ci)..." : "正在安装 pc-bridge 依赖 (npm install)...");
            var installArg = hasLock ? "ci" : "install";
            var installCode = await RunHelperCommandAsync(npmCmd, installArg, bridgeDir, "build", ct);
            if (installCode != 0)
            {
                AppendLog("error", "build", $"依赖安装失败 (退出码 {installCode})。");
                return false;
            }
            var nodeModules = Path.Combine(bridgeDir, "node_modules");
            if (hasLock && Directory.Exists(nodeModules))
            {
                var currentHash = ComputeFileSha256Hex(lockFile);
                if (!string.IsNullOrEmpty(currentHash))
                {
                    File.WriteAllText(Path.Combine(nodeModules, ".lock-hash"), currentHash);
                }
            }
        }

        if (forceRebuild || !File.Exists(Path.Combine(bridgeDir, "dist", "index.js")) || NeedsInstallOrBuild(bridgeDir))
        {
            AppendLog("system", "build", "正在编译 pc-bridge TypeScript (npm run build)...");
            var buildCode = await RunHelperCommandAsync(npmCmd, "run build", bridgeDir, "build", ct);
            if (buildCode != 0)
            {
                AppendLog("error", "build", $"TypeScript 编译失败 (退出码 {buildCode})。");
                return false;
            }
            AppendLog("system", "build", "TypeScript 编译完成。");
        }
        return true;
    }

    private string? ResolveNpmCmd()
    {
        var nodePath = SettingsStore.ResolveNodeExecutable(_settings.NodePathOverride);
        if (nodePath != null)
        {
            var beside = Path.Combine(Path.GetDirectoryName(nodePath)!, "npm.cmd");
            if (File.Exists(beside)) return beside;
        }
        var pathEnv = Environment.GetEnvironmentVariable("PATH") ?? string.Empty;
        foreach (var dir in pathEnv.Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
        {
            var candidate = Path.Combine(dir.Trim().Trim('"'), "npm.cmd");
            if (File.Exists(candidate)) return candidate;
        }
        return null;
    }

    private async Task<int> RunHelperCommandAsync(string fileName, string arguments, string workingDir, string source, CancellationToken ct)
    {
        var psi = new ProcessStartInfo
        {
            FileName = fileName,
            Arguments = arguments,
            WorkingDirectory = workingDir,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8
        };

        using var proc = new Process { StartInfo = psi };
        proc.OutputDataReceived += (_, e) => { if (!string.IsNullOrWhiteSpace(e.Data)) AppendLog("info", source, StripAnsi(e.Data)); };
        proc.ErrorDataReceived += (_, e) => { if (!string.IsNullOrWhiteSpace(e.Data)) AppendLog("warn", source, StripAnsi(e.Data)); };
        proc.Start();
        _job.AddProcess(proc);
        proc.BeginOutputReadLine();
        proc.BeginErrorReadLine();

        using var timeoutCts = new CancellationTokenSource(TimeSpan.FromMinutes(5));
        using var linkedCts = CancellationTokenSource.CreateLinkedTokenSource(ct, timeoutCts.Token);
        try
        {
            await proc.WaitForExitAsync(linkedCts.Token);
            return proc.ExitCode;
        }
        catch (OperationCanceledException)
        {
            try
            {
                if (!proc.HasExited)
                {
                    proc.Kill(entireProcessTree: true);
                }
            }
            catch { }
            if (ct.IsCancellationRequested) throw;
            AppendLog("error", source, $"命令执行超时: {arguments}");
            return -1;
        }
    }

    private void HandleChildLogLine(string raw, bool isError)
    {
        var clean = StripAnsi(raw);
        // Skip noisy ASCII terminal QR block lines from console output (GUI shows crisp PNG QR)
        if (string.IsNullOrWhiteSpace(clean)) return;
        if (clean.Contains('\u2588') || clean.Contains('\u2584') || clean.Contains('\u2580')) return;

        var source = "bridge";
        var level = isError ? "error" : "info";
        if (clean.Contains("[Cloudflared]", StringComparison.OrdinalIgnoreCase))
        {
            source = "cloudflared";
        }
        else if (clean.Contains("[Audit]", StringComparison.OrdinalIgnoreCase))
        {
            source = "audit";
            if (clean.Contains("[DENY]", StringComparison.OrdinalIgnoreCase)) level = "warn";
        }
        else if (clean.Contains("error", StringComparison.OrdinalIgnoreCase) || clean.Contains("EADDRINUSE", StringComparison.OrdinalIgnoreCase))
        {
            level = "error";
        }
        else if (clean.Contains("warn", StringComparison.OrdinalIgnoreCase))
        {
            level = "warn";
        }

        AppendLog(level, source, clean);
    }

    private static string StripAnsi(string s) => AnsiRegex.Replace(s, string.Empty);

    private void AppendLog(string level, string source, string text)
    {
        var entry = new LogEntry(
            Interlocked.Increment(ref _logSeq),
            DateTime.Now.ToString("HH:mm:ss"),
            level,
            source,
            text);

        lock (_logLock)
        {
            _logs.Enqueue(entry);
            while (_logs.Count > MaxLogEntries)
            {
                _logs.Dequeue();
            }
        }
        Emit("log", entry);
    }

    private void SetStatus(string status, string? error = null)
    {
        lock (_stateLock)
        {
            _status = status;
            _lastError = error;
        }
        Emit("hostSnapshot", GetHostSnapshot());
    }

    private void Emit(string type, object? payload)
    {
        if (!_disposed)
        {
            EventEmitted?.Invoke(type, payload);
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        CancelPendingStart();
        StopPolling();
        var lockAcquired = false;
        try
        {
            lockAcquired = _lifecycleLock.Wait(TimeSpan.FromSeconds(5));
            StopInternalAsync().GetAwaiter().GetResult();
        }
        catch { }
        finally
        {
            if (lockAcquired)
            {
                try { _lifecycleLock.Release(); } catch { }
            }
        }
        _job.Dispose();
        _http.Dispose();
        _lifecycleLock.Dispose();
    }
}
