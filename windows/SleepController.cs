using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.Win32;

namespace RedEye;

public sealed class SavedPowerState
{
    public bool Active { get; set; }
    public bool HasLidSetting { get; set; } = true;
    public uint AcLidAction { get; set; } = 1;
    public uint DcLidAction { get; set; } = 1;
    public bool HasStandbySetting { get; set; } = true;
    public uint AcStandbySeconds { get; set; } = 900;
    public uint DcStandbySeconds { get; set; } = 300;
    public bool HasHibernateSetting { get; set; } = true;
    public uint AcHibernateSeconds { get; set; } = 0;
    public uint DcHibernateSeconds { get; set; } = 0;
}

public sealed class SleepController
{
    private const string SubButtons = "4f971e89-eebd-4455-a8de-9e59040e7347";
    private const string LidAction = "5ca83367-6e45-459f-a27b-476b1d01c936";
    private const string SubSleep = "238c9fa8-0aad-41ed-83f4-97be242c8f20";
    private const string StandbyIdle = "29f6c1db-86da-48c5-9f05-b04f29706a07";
    private const string HibernateIdle = "9d7815a6-7ee4-497e-8888-515a05f02364";

    private const uint EsContinuous = 0x80000000;
    private const uint EsSystemRequired = 0x00000001;

    private const string RunKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string AppRunName = "RedEye";

    private static readonly Regex HexValueRegex = new(@"0x([0-9a-fA-F]{8})", RegexOptions.Compiled);

    private readonly string _statePath;

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint SetThreadExecutionState(uint esFlags);

    public SleepController()
    {
        var dir = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "RedEye"
        );
        Directory.CreateDirectory(dir);
        _statePath = Path.Combine(dir, "state.json");
    }

    /// Must be called on a single persistent thread (the WPF UI thread) because Win32 execution state is per-thread.
    public void ApplyThreadExecutionState(bool keepAwake)
    {
        SetThreadExecutionState(keepAwake ? (EsContinuous | EsSystemRequired) : EsContinuous);
    }

    public bool IsLaunchAtLoginEnabled()
    {
        using var key = Registry.CurrentUser.OpenSubKey(RunKeyPath, writable: false);
        return key?.GetValue(AppRunName) is string val && !string.IsNullOrWhiteSpace(val);
    }

    public void SetLaunchAtLogin(bool enabled)
    {
        using var key = Registry.CurrentUser.OpenSubKey(RunKeyPath, writable: true);
        if (key == null) return;
        if (enabled)
        {
            var exePath = Environment.ProcessPath;
            if (!string.IsNullOrEmpty(exePath))
            {
                key.SetValue(AppRunName, $"\"{exePath}\" --background");
            }
        }
        else
        {
            key.DeleteValue(AppRunName, throwOnMissingValue: false);
        }
    }

    public bool ReadSleepDisabled()
    {
        var saved = LoadState();
        var standby = QueryAcDc(SubSleep, StandbyIdle);
        var lid = QueryAcDc(SubButtons, LidAction);

        if (standby.HasValue)
        {
            bool standbyZero = standby.Value.ac == 0 && standby.Value.dc == 0;
            bool lidZeroOrAbsent = !lid.HasValue || (lid.Value.ac == 0 && lid.Value.dc == 0);
            bool allZero = standbyZero && lidZeroOrAbsent;

            if (allZero) return true;
            if (saved?.Active == true)
            {
                saved.Active = false;
                SaveState(saved);
            }
            return false;
        }
        return saved?.Active ?? false;
    }

    public (bool ok, bool isDisabled, string? error) SetSleepDisabled(bool disable)
    {
        try
        {
            if (disable)
            {
                var existing = LoadState();
                var backup = existing is { Active: true } ? existing : CaptureCurrentBackup();
                backup.Active = true;
                SaveState(backup);

                // Disable idle sleep on AC & DC (fallback to /change on systems without S3 STANDBYIDLE)
                if (backup.HasStandbySetting)
                {
                    RunPowerCfgOrThrow($"/setacvalueindex SCHEME_CURRENT {SubSleep} {StandbyIdle} 0");
                    RunPowerCfgOrThrow($"/setdcvalueindex SCHEME_CURRENT {SubSleep} {StandbyIdle} 0");
                }
                else
                {
                    TryRunPowerCfg("/change standby-timeout-ac 0");
                    TryRunPowerCfg("/change standby-timeout-dc 0");
                }

                // Best-effort: desktops may lack lid-close setting, and hibernation may be disabled via `powercfg /h off`
                if (backup.HasLidSetting)
                {
                    TryRunPowerCfg($"/setacvalueindex SCHEME_CURRENT {SubButtons} {LidAction} 0");
                    TryRunPowerCfg($"/setdcvalueindex SCHEME_CURRENT {SubButtons} {LidAction} 0");
                }
                if (backup.HasHibernateSetting)
                {
                    TryRunPowerCfg($"/setacvalueindex SCHEME_CURRENT {SubSleep} {HibernateIdle} 0");
                    TryRunPowerCfg($"/setdcvalueindex SCHEME_CURRENT {SubSleep} {HibernateIdle} 0");
                }

                RunPowerCfgOrThrow("/setactive SCHEME_CURRENT");
                return (true, true, null);
            }
            else
            {
                var backup = LoadState() ?? new SavedPowerState();
                uint acLid = backup.AcLidAction == 0 && backup.DcLidAction == 0 ? 1u : backup.AcLidAction;
                uint dcLid = backup.AcLidAction == 0 && backup.DcLidAction == 0 ? 1u : backup.DcLidAction;
                uint acStandby = backup.AcStandbySeconds == 0 && backup.DcStandbySeconds == 0 ? 900u : backup.AcStandbySeconds;
                uint dcStandby = backup.AcStandbySeconds == 0 && backup.DcStandbySeconds == 0 ? 300u : backup.DcStandbySeconds;

                if (backup.HasStandbySetting)
                {
                    RunPowerCfgOrThrow($"/setacvalueindex SCHEME_CURRENT {SubSleep} {StandbyIdle} {acStandby}");
                    RunPowerCfgOrThrow($"/setdcvalueindex SCHEME_CURRENT {SubSleep} {StandbyIdle} {dcStandby}");
                }
                else
                {
                    TryRunPowerCfg($"/change standby-timeout-ac {acStandby / 60}");
                    TryRunPowerCfg($"/change standby-timeout-dc {dcStandby / 60}");
                }

                if (backup.HasLidSetting)
                {
                    TryRunPowerCfg($"/setacvalueindex SCHEME_CURRENT {SubButtons} {LidAction} {acLid}");
                    TryRunPowerCfg($"/setdcvalueindex SCHEME_CURRENT {SubButtons} {LidAction} {dcLid}");
                }
                if (backup.HasHibernateSetting)
                {
                    TryRunPowerCfg($"/setacvalueindex SCHEME_CURRENT {SubSleep} {HibernateIdle} {backup.AcHibernateSeconds}");
                    TryRunPowerCfg($"/setdcvalueindex SCHEME_CURRENT {SubSleep} {HibernateIdle} {backup.DcHibernateSeconds}");
                }

                RunPowerCfgOrThrow("/setactive SCHEME_CURRENT");

                backup.Active = false;
                SaveState(backup);
                return (true, false, null);
            }
        }
        catch (Exception ex)
        {
            return (false, ReadSleepDisabled(), ex.Message);
        }
    }

    public string RunSelfCheck()
    {
        var standby = QueryAcDc(SubSleep, StandbyIdle);
        var lid = QueryAcDc(SubButtons, LidAction);
        var hibernate = QueryAcDc(SubSleep, HibernateIdle);
        bool disabled = ReadSleepDisabled();
        return JsonSerializer.Serialize(new
        {
            platform = "windows",
            sleepDisabled = disabled,
            hasStandby = standby.HasValue,
            hasLid = lid.HasValue,
            hasHibernate = hibernate.HasValue
        });
    }

    private SavedPowerState CaptureCurrentBackup()
    {
        var lid = QueryAcDc(SubButtons, LidAction);
        var standby = QueryAcDc(SubSleep, StandbyIdle);
        var hibernate = QueryAcDc(SubSleep, HibernateIdle);

        return new SavedPowerState
        {
            Active = false,
            HasLidSetting = lid.HasValue,
            AcLidAction = lid?.ac ?? 1,
            DcLidAction = lid?.dc ?? 1,
            HasStandbySetting = standby.HasValue,
            AcStandbySeconds = standby?.ac ?? 900,
            DcStandbySeconds = standby?.dc ?? 300,
            HasHibernateSetting = hibernate.HasValue,
            AcHibernateSeconds = hibernate?.ac ?? 0,
            DcHibernateSeconds = hibernate?.dc ?? 0
        };
    }

    private static (uint ac, uint dc)? QueryAcDc(string subGroup, string setting)
    {
        var (exit, stdout, _) = RunPowerCfg($"/q SCHEME_CURRENT {subGroup} {setting}");
        if (exit != 0 || string.IsNullOrWhiteSpace(stdout)) return null;

        // Locale-independent: last two 8-digit hex values in `powercfg /q` are Current AC and Current DC.
        var matches = HexValueRegex.Matches(stdout);
        if (matches.Count < 2) return null;

        var acHex = matches[^2].Groups[1].Value;
        var dcHex = matches[^1].Groups[1].Value;
        if (uint.TryParse(acHex, System.Globalization.NumberStyles.HexNumber, null, out uint ac) &&
            uint.TryParse(dcHex, System.Globalization.NumberStyles.HexNumber, null, out uint dc))
        {
            return (ac, dc);
        }
        return null;
    }

    private static bool TryRunPowerCfg(string arguments)
    {
        var (exit, _, _) = RunPowerCfg(arguments);
        return exit == 0;
    }

    private static void RunPowerCfgOrThrow(string arguments)
    {
        var (exit, stdout, stderr) = RunPowerCfg(arguments);
        if (exit != 0)
        {
            var detail = !string.IsNullOrWhiteSpace(stderr) ? stderr : stdout;
            throw new InvalidOperationException(
                string.IsNullOrWhiteSpace(detail) ? $"powercfg exited with code {exit}" : detail.Trim()
            );
        }
    }

    private static (int exitCode, string stdout, string stderr) RunPowerCfg(string arguments)
    {
        using var proc = new Process();
        proc.StartInfo = new ProcessStartInfo
        {
            FileName = Path.Combine(Environment.SystemDirectory, "powercfg.exe"),
            Arguments = arguments,
            UseShellExecute = false,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            CreateNoWindow = true
        };
        proc.Start();
        var stdout = proc.StandardOutput.ReadToEnd();
        var stderr = proc.StandardError.ReadToEnd();
        proc.WaitForExit();
        return (proc.ExitCode, stdout, stderr);
    }

    private SavedPowerState? LoadState()
    {
        try
        {
            if (!File.Exists(_statePath)) return null;
            var json = File.ReadAllText(_statePath);
            return JsonSerializer.Deserialize<SavedPowerState>(json);
        }
        catch
        {
            return null;
        }
    }

    private void SaveState(SavedPowerState state)
    {
        try
        {
            var json = JsonSerializer.Serialize(state, new JsonSerializerOptions { WriteIndented = true });
            File.WriteAllText(_statePath, json);
        }
        catch
        {
            // Non-fatal
        }
    }
}
