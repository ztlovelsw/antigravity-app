using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;
using Microsoft.Win32;

namespace AntigravityBridge.Services;

public sealed class DesktopSettings
{
    public int Port { get; set; } = 18765;
    public bool AutoStartBridge { get; set; } = true;
    public bool AutoStartCloudflared { get; set; } = false;
    public bool MinimizeToTrayOnClose { get; set; } = true;
    public bool LaunchAtWindowsStartup { get; set; } = false;
    public string Theme { get; set; } = "system"; // system | light | dark
    public string? BridgeDirOverride { get; set; }
    public string? NodePathOverride { get; set; }
    public string QrChannel { get; set; } = "auto";
}

public static class SettingsStore
{
    private const string StartupRunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string StartupValueName = "AntigravityRemotePCBridge";

    private static readonly JsonSerializerOptions JsonOpts = new()
    {
        WriteIndented = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull
    };

    public static string StateDir => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
        ".antigravity-remote");

    public static string SettingsFilePath => Path.Combine(StateDir, "desktop-gui.json");

    public static DesktopSettings Load()
    {
        DesktopSettings settings;
        try
        {
            if (File.Exists(SettingsFilePath))
            {
                var json = File.ReadAllText(SettingsFilePath);
                settings = JsonSerializer.Deserialize<DesktopSettings>(json, JsonOpts) ?? new DesktopSettings();
            }
            else
            {
                settings = new DesktopSettings();
            }
        }
        catch
        {
            settings = new DesktopSettings();
        }

        Sanitize(settings);
        settings.LaunchAtWindowsStartup = IsWindowsStartupEnabled();
        return settings;
    }

    public static DesktopSettings Save(DesktopSettings settings)
    {
        Sanitize(settings);
        Directory.CreateDirectory(StateDir);
        File.WriteAllText(SettingsFilePath, JsonSerializer.Serialize(settings, JsonOpts));
        ApplyWindowsStartup(settings.LaunchAtWindowsStartup);
        return settings;
    }

    private static void Sanitize(DesktopSettings s)
    {
        if (s.Port < 1024 || s.Port > 65535) s.Port = 18765;
        var theme = (s.Theme ?? "system").Trim().ToLowerInvariant();
        s.Theme = theme is "light" or "dark" ? theme : "system";
        var qr = (s.QrChannel ?? "auto").Trim().ToLowerInvariant();
        s.QrChannel = qr is "cloudflared" or "tailscale" ? qr : "auto";
        if (string.IsNullOrWhiteSpace(s.BridgeDirOverride)) s.BridgeDirOverride = null;
        if (string.IsNullOrWhiteSpace(s.NodePathOverride)) s.NodePathOverride = null;
    }

    public static string? ResolveBridgeDir(string? overrideDir = null)
    {
        var candidates = new List<string>();
        if (!string.IsNullOrWhiteSpace(overrideDir))
        {
            candidates.Add(overrideDir.Trim());
        }

        var exeDir = AppContext.BaseDirectory.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
        var processDir = Path.GetDirectoryName(Environment.ProcessPath ?? string.Empty);

        foreach (var root in new[] { processDir, exeDir, Environment.CurrentDirectory }.Where(p => !string.IsNullOrWhiteSpace(p)))
        {
            var cur = new DirectoryInfo(root!);
            for (int depth = 0; depth < 6 && cur != null; depth++)
            {
                candidates.Add(cur.FullName);
                candidates.Add(Path.Combine(cur.FullName, "pc-bridge"));
                cur = cur.Parent;
            }
        }

        foreach (var candidate in candidates.Distinct(StringComparer.OrdinalIgnoreCase))
        {
            if (IsValidBridgeDir(candidate))
            {
                return Path.GetFullPath(candidate);
            }
        }
        return null;
    }

    public static bool IsValidBridgeDir(string? dir)
    {
        if (string.IsNullOrWhiteSpace(dir) || !Directory.Exists(dir)) return false;
        var pkg = Path.Combine(dir, "package.json");
        var hasSrc = File.Exists(Path.Combine(dir, "src", "index.ts"));
        var hasDist = File.Exists(Path.Combine(dir, "dist", "index.js"));
        return File.Exists(pkg) && (hasSrc || hasDist);
    }

    public static string? ResolveNodeExecutable(string? overridePath = null)
    {
        if (!string.IsNullOrWhiteSpace(overridePath) && File.Exists(overridePath.Trim()))
        {
            return overridePath.Trim();
        }

        var pathEnv = Environment.GetEnvironmentVariable("PATH") ?? string.Empty;
        foreach (var dir in pathEnv.Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
        {
            try
            {
                var candidate = Path.Combine(dir.Trim().Trim('"'), "node.exe");
                if (File.Exists(candidate)) return candidate;
            }
            catch { }
        }

        var fallbacks = new[]
        {
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "nodejs", "node.exe"),
            @"C:\Program Files\nodejs\node.exe",
            @"D:\nodejs\node.exe"
        };

        return fallbacks.FirstOrDefault(File.Exists);
    }

    public static bool IsWindowsStartupEnabled()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(StartupRunKey, false);
            return key?.GetValue(StartupValueName) is string s && !string.IsNullOrWhiteSpace(s);
        }
        catch
        {
            return false;
        }
    }

    public static void ApplyWindowsStartup(bool enabled)
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(StartupRunKey, true);
            if (key == null) return;
            if (enabled)
            {
                var exePath = Environment.ProcessPath;
                if (!string.IsNullOrWhiteSpace(exePath))
                {
                    key.SetValue(StartupValueName, $"\"{exePath}\" --minimized");
                }
            }
            else
            {
                key.DeleteValue(StartupValueName, false);
            }
        }
        catch
        {
            // Ignore registry permission errors
        }
    }
}
