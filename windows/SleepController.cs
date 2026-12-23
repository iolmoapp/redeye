using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text.Json;
using Microsoft.Win32;

namespace RedEye;

public sealed class SavedPowerState
{
    public bool Active { get; set; }
    public bool ManagedByPowerScheme { get; set; }
    public bool KeepScreenOn { get; set; }
    public bool ShowDesktopWidget { get; set; }
    public double? DesktopWidgetLeft { get; set; }
    public double? DesktopWidgetTop { get; set; }
    public bool HasLidSetting { get; set; }
    public uint AcLidAction { get; set; } = 1;
    public uint DcLidAction { get; set; } = 1;
    public bool HasStandbySetting { get; set; }
    public uint AcStandbySeconds { get; set; } = 900;
    public uint DcStandbySeconds { get; set; } = 300;
    public bool HasHibernateSetting { get; set; }
    public uint AcHibernateSeconds { get; set; } = 0;
    public uint DcHibernateSeconds { get; set; } = 0;
}

public sealed class SleepController
{
    private static Guid SubButtons = new("4f971e89-eebd-4455-a8de-9e59040e7347");
    private static Guid LidAction = new("5ca83367-6e45-459f-a27b-476b1d01c936");
    private static Guid SubSleep = new("238c9fa8-0aad-41ed-83f4-97be242c8f20");
    private static Guid StandbyIdle = new("29f6c1db-86da-48c5-9f05-b04f29706a07");
    private static Guid HibernateIdle = new("9d7815a6-7ee4-497e-8888-515a05f02364");

    private const uint ErrorSuccess = 0;
    private const uint ErrorAccessDenied = 5;

    private const uint EsContinuous = 0x80000000;
    private const uint EsSystemRequired = 0x00000001;
    private const uint EsDisplayRequired = 0x00000002;

    private const string RunKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string AppRunName = "RedEye";

    private readonly string _statePath;

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint SetThreadExecutionState(uint esFlags);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr LocalFree(IntPtr hMem);

    [DllImport("powrprof.dll", SetLastError = true)]
    private static extern uint PowerGetActiveScheme(IntPtr userRootPowerKey, out IntPtr activePolicyGuid);

    [DllImport("powrprof.dll", SetLastError = true)]
    private static extern uint PowerSetActiveScheme(IntPtr userRootPowerKey, ref Guid schemeGuid);

    [DllImport("powrprof.dll", SetLastError = true)]
    private static extern uint PowerReadACValueIndex(
        IntPtr rootPowerKey,
        ref Guid schemeGuid,
        ref Guid subGroupGuid,
        ref Guid powerSettingGuid,
        out uint acValueIndex);

    [DllImport("powrprof.dll", SetLastError = true)]
    private static extern uint PowerReadDCValueIndex(
        IntPtr rootPowerKey,
        ref Guid schemeGuid,
        ref Guid subGroupGuid,
        ref Guid powerSettingGuid,
        out uint dcValueIndex);

    [DllImport("powrprof.dll", SetLastError = true)]
    private static extern uint PowerWriteACValueIndex(
        IntPtr rootPowerKey,
        ref Guid schemeGuid,
        ref Guid subGroupGuid,
        ref Guid powerSettingGuid,
        uint acValueIndex);

    [DllImport("powrprof.dll", SetLastError = true)]
    private static extern uint PowerWriteDCValueIndex(
        IntPtr rootPowerKey,
        ref Guid schemeGuid,
        ref Guid subGroupGuid,
        ref Guid powerSettingGuid,
        uint dcValueIndex);

    public SleepController(string? statePathOverride = null)
    {
        if (!string.IsNullOrWhiteSpace(statePathOverride))
        {
            var parent = Path.GetDirectoryName(statePathOverride);
            if (!string.IsNullOrEmpty(parent)) Directory.CreateDirectory(parent);
            _statePath = statePathOverride;
        }
        else
        {
            var dir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "RedEye"
            );
            Directory.CreateDirectory(dir);
            _statePath = Path.Combine(dir, "state.json");
        }
    }

    /// Must be called on a single persistent thread (the WPF UI thread) because Win32 execution state is per-thread.
    public void ApplyThreadExecutionState(bool keepAwake, bool keepScreenOn = false)
    {
        uint flags = EsContinuous;
        if (keepAwake)
        {
            flags |= EsSystemRequired;
            if (keepScreenOn)
            {
                flags |= EsDisplayRequired;
            }
        }
        SetThreadExecutionState(flags);
    }

    public bool IsKeepScreenOnEnabled()
    {
        return LoadState()?.KeepScreenOn ?? false;
    }

    public void SetKeepScreenOnEnabled(bool enabled)
    {
        var state = LoadState() ?? new SavedPowerState();
        state.KeepScreenOn = enabled;
        SaveState(state);
    }

    public bool IsDesktopWidgetEnabled()
    {
        return LoadState()?.ShowDesktopWidget ?? false;
    }

    public void SetDesktopWidgetEnabled(bool enabled)
    {
        var state = LoadState() ?? new SavedPowerState();
        state.ShowDesktopWidget = enabled;
        SaveState(state);
    }

    public (double? left, double? top) GetDesktopWidgetPosition()
    {
        var state = LoadState();
        return (state?.DesktopWidgetLeft, state?.DesktopWidgetTop);
    }

    public void SetDesktopWidgetPosition(double left, double top)
    {
        var state = LoadState() ?? new SavedPowerState();
        state.DesktopWidgetLeft = left;
        state.DesktopWidgetTop = top;
        SaveState(state);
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

        // If user toggled awake in execution-state-only fallback mode, trust saved state
        if (saved is { Active: true, ManagedByPowerScheme: false })
        {
            return true;
        }

        if (TryGetActiveScheme(out Guid scheme))
        {
            var standby = ReadAcDc(ref scheme, ref SubSleep, ref StandbyIdle);
            var lid = ReadAcDc(ref scheme, ref SubButtons, ref LidAction);

            if (standby.HasValue)
            {
                bool standbyZero = standby.Value.ac == 0 && standby.Value.dc == 0;
                bool lidZeroOrAbsent = !lid.HasValue || (lid.Value.ac == 0 && lid.Value.dc == 0);
                if (standbyZero && lidZeroOrAbsent)
                {
                    return true;
                }
                if (saved is { Active: true, ManagedByPowerScheme: true })
                {
                    saved.Active = false;
                    SaveState(saved);
                }
                return false;
            }
        }

        return saved?.Active ?? false;
    }

    /// Runs directly in the current process (or inside an elevated helper when allowElevate == false).
    public (bool ok, bool isDisabled, string? error) SetSleepDisabled(bool disable, bool allowElevate = true)
    {
        try
        {
            var existing = LoadState();
            bool keepScreenOn = existing?.KeepScreenOn ?? false;

            if (!TryGetActiveScheme(out Guid scheme))
            {
                // No readable power scheme (rare VM/policy): still honor via SetThreadExecutionState
                var fallback = existing ?? new SavedPowerState();
                fallback.Active = disable;
                fallback.ManagedByPowerScheme = false;
                fallback.KeepScreenOn = keepScreenOn;
                SaveState(fallback);
                return (true, disable, null);
            }

            if (disable)
            {
                var backup = existing is { Active: true } ? existing : CaptureCurrentBackup(ref scheme, keepScreenOn);
                backup.KeepScreenOn = keepScreenOn;
                if (existing != null)
                {
                    backup.ShowDesktopWidget = existing.ShowDesktopWidget;
                    backup.DesktopWidgetLeft = existing.DesktopWidgetLeft;
                    backup.DesktopWidgetTop = existing.DesktopWidgetTop;
                }
                var writeRes = ApplyAwakeScheme(ref scheme, backup);

                if (writeRes == ErrorAccessDenied && allowElevate)
                {
                    // Persist backup first so the elevated helper restores the same state file
                    SaveState(backup);
                    var (elevOk, elevErr) = RunElevatedApply(disable: true, _statePath);
                    if (elevOk)
                    {
                        backup.Active = true;
                        backup.ManagedByPowerScheme = true;
                        SaveState(backup);
                        return (true, true, null);
                    }
                    // Even if UAC was declined, idle sleep lock still works via SetThreadExecutionState
                    backup.Active = true;
                    backup.ManagedByPowerScheme = false;
                    SaveState(backup);
                    return (true, true, elevErr ?? "Awake for idle sleep only (admin denied for lid-close setting).");
                }

                if (writeRes != ErrorSuccess)
                {
                    // Fallback to SetThreadExecutionState so the switch still keeps the PC awake while open
                    backup.Active = true;
                    backup.ManagedByPowerScheme = false;
                    SaveState(backup);
                    return (true, true, $"Partial awake mode (power scheme error {writeRes}).");
                }

                backup.Active = true;
                backup.ManagedByPowerScheme = true;
                SaveState(backup);
                return (true, true, null);
            }
            else
            {
                var backup = existing ?? new SavedPowerState();
                backup.KeepScreenOn = keepScreenOn;
                if (backup.ManagedByPowerScheme)
                {
                    var writeRes = RestoreNormalScheme(ref scheme, backup);
                    if (writeRes == ErrorAccessDenied && allowElevate)
                    {
                        var (elevOk, elevErr) = RunElevatedApply(disable: false, _statePath);
                        if (!elevOk)
                        {
                            return (false, ReadSleepDisabled(), elevErr ?? "Administrator permission required to restore power settings.");
                        }
                    }
                    else if (writeRes != ErrorSuccess)
                    {
                        return (false, ReadSleepDisabled(), $"Could not restore Windows power scheme (error {writeRes}).");
                    }
                }

                backup.Active = false;
                backup.ManagedByPowerScheme = false;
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
        bool hasScheme = TryGetActiveScheme(out Guid scheme);
        (uint ac, uint dc)? standby = hasScheme ? ReadAcDc(ref scheme, ref SubSleep, ref StandbyIdle) : null;
        (uint ac, uint dc)? lid = hasScheme ? ReadAcDc(ref scheme, ref SubButtons, ref LidAction) : null;
        (uint ac, uint dc)? hibernate = hasScheme ? ReadAcDc(ref scheme, ref SubSleep, ref HibernateIdle) : null;
        bool disabled = ReadSleepDisabled();
        bool keepScreenOn = IsKeepScreenOnEnabled();
        return JsonSerializer.Serialize(new
        {
            platform = "windows",
            hasActiveScheme = hasScheme,
            sleepDisabled = disabled,
            keepScreenOn,
            hasStandby = standby.HasValue,
            hasLid = lid.HasValue,
            hasHibernate = hibernate.HasValue
        });
    }

    public (bool ok, string report) RunToggleRoundTripTest()
    {
        bool initial = ReadSleepDisabled();
        bool initialKeepScreenOn = IsKeepScreenOnEnabled();

        SetKeepScreenOnEnabled(true);
        bool keepOnSaved = IsKeepScreenOnEnabled();
        var (okOn, stateOn, errOn) = SetSleepDisabled(true, allowElevate: false);
        bool readOn = ReadSleepDisabled();
        bool keepOnPreservedDuringToggle = IsKeepScreenOnEnabled();
        var (okOff, stateOff, errOff) = SetSleepDisabled(initial, allowElevate: false);
        bool readOff = ReadSleepDisabled();
        SetKeepScreenOnEnabled(initialKeepScreenOn);
        bool keepOnRestored = IsKeepScreenOnEnabled() == initialKeepScreenOn;

        bool passed = okOn && stateOn && readOn && okOff && (stateOff == initial) && (readOff == initial) &&
                      keepOnSaved && keepOnPreservedDuringToggle && keepOnRestored;
        string report = JsonSerializer.Serialize(new
        {
            passed,
            initial,
            okOn,
            stateOn,
            readOn,
            errOn,
            okOff,
            stateOff,
            readOff,
            errOff,
            keepOnSaved,
            keepOnPreservedDuringToggle,
            keepOnRestored
        });
        return (passed, report);
    }

    private uint ApplyAwakeScheme(ref Guid scheme, SavedPowerState backup)
    {
        uint firstErr = ErrorSuccess;

        if (backup.HasStandbySetting)
        {
            uint r1 = PowerWriteACValueIndex(IntPtr.Zero, ref scheme, ref SubSleep, ref StandbyIdle, 0);
            uint r2 = PowerWriteDCValueIndex(IntPtr.Zero, ref scheme, ref SubSleep, ref StandbyIdle, 0);
            if (r1 == ErrorAccessDenied || r2 == ErrorAccessDenied) return ErrorAccessDenied;
            if (r1 != ErrorSuccess) firstErr = r1;
            else if (r2 != ErrorSuccess) firstErr = r2;
        }

        if (backup.HasLidSetting)
        {
            uint r1 = PowerWriteACValueIndex(IntPtr.Zero, ref scheme, ref SubButtons, ref LidAction, 0);
            uint r2 = PowerWriteDCValueIndex(IntPtr.Zero, ref scheme, ref SubButtons, ref LidAction, 0);
            if (r1 == ErrorAccessDenied || r2 == ErrorAccessDenied) return ErrorAccessDenied;
        }

        if (backup.HasHibernateSetting)
        {
            uint r1 = PowerWriteACValueIndex(IntPtr.Zero, ref scheme, ref SubSleep, ref HibernateIdle, 0);
            uint r2 = PowerWriteDCValueIndex(IntPtr.Zero, ref scheme, ref SubSleep, ref HibernateIdle, 0);
            if (r1 == ErrorAccessDenied || r2 == ErrorAccessDenied) return ErrorAccessDenied;
        }

        uint apply = PowerSetActiveScheme(IntPtr.Zero, ref scheme);
        if (apply == ErrorAccessDenied) return ErrorAccessDenied;
        return firstErr != ErrorSuccess ? firstErr : apply;
    }

    private uint RestoreNormalScheme(ref Guid scheme, SavedPowerState backup)
    {
        uint acLid = backup.AcLidAction == 0 && backup.DcLidAction == 0 ? 1u : backup.AcLidAction;
        uint dcLid = backup.AcLidAction == 0 && backup.DcLidAction == 0 ? 1u : backup.DcLidAction;
        uint acStandby = backup.AcStandbySeconds == 0 && backup.DcStandbySeconds == 0 ? 900u : backup.AcStandbySeconds;
        uint dcStandby = backup.AcStandbySeconds == 0 && backup.DcStandbySeconds == 0 ? 300u : backup.DcStandbySeconds;

        uint firstErr = ErrorSuccess;

        if (backup.HasStandbySetting)
        {
            uint r1 = PowerWriteACValueIndex(IntPtr.Zero, ref scheme, ref SubSleep, ref StandbyIdle, acStandby);
            uint r2 = PowerWriteDCValueIndex(IntPtr.Zero, ref scheme, ref SubSleep, ref StandbyIdle, dcStandby);
            if (r1 == ErrorAccessDenied || r2 == ErrorAccessDenied) return ErrorAccessDenied;
            if (r1 != ErrorSuccess) firstErr = r1;
            else if (r2 != ErrorSuccess) firstErr = r2;
        }

        if (backup.HasLidSetting)
        {
            uint r1 = PowerWriteACValueIndex(IntPtr.Zero, ref scheme, ref SubButtons, ref LidAction, acLid);
            uint r2 = PowerWriteDCValueIndex(IntPtr.Zero, ref scheme, ref SubButtons, ref LidAction, dcLid);
            if (r1 == ErrorAccessDenied || r2 == ErrorAccessDenied) return ErrorAccessDenied;
        }

        if (backup.HasHibernateSetting)
        {
            uint r1 = PowerWriteACValueIndex(IntPtr.Zero, ref scheme, ref SubSleep, ref HibernateIdle, backup.AcHibernateSeconds);
            uint r2 = PowerWriteDCValueIndex(IntPtr.Zero, ref scheme, ref SubSleep, ref HibernateIdle, backup.DcHibernateSeconds);
            if (r1 == ErrorAccessDenied || r2 == ErrorAccessDenied) return ErrorAccessDenied;
        }

        uint apply = PowerSetActiveScheme(IntPtr.Zero, ref scheme);
        if (apply == ErrorAccessDenied) return ErrorAccessDenied;
        return firstErr != ErrorSuccess ? firstErr : apply;
    }

    private static (bool ok, string? error) RunElevatedApply(bool disable, string statePath)
    {
        var exe = Environment.ProcessPath;
        if (string.IsNullOrEmpty(exe)) return (false, "Could not locate RedEye executable.");

        try
        {
            var flag = disable ? "--apply-awake" : "--apply-normal";
            using var proc = Process.Start(new ProcessStartInfo
            {
                FileName = exe,
                Arguments = $"{flag} --state-path \"{statePath}\"",
                UseShellExecute = true,
                Verb = "runas"
            });
            if (proc == null) return (false, "Failed to start elevated helper.");
            proc.WaitForExit();
            return proc.ExitCode == 0 ? (true, null) : (false, $"Elevated apply failed (exit {proc.ExitCode}).");
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            return (false, "Administrator prompt was cancelled.");
        }
        catch (Exception ex)
        {
            return (false, ex.Message);
        }
    }

    private SavedPowerState CaptureCurrentBackup(ref Guid scheme, bool keepScreenOn)
    {
        var lid = ReadAcDc(ref scheme, ref SubButtons, ref LidAction);
        var standby = ReadAcDc(ref scheme, ref SubSleep, ref StandbyIdle);
        var hibernate = ReadAcDc(ref scheme, ref SubSleep, ref HibernateIdle);

        return new SavedPowerState
        {
            Active = false,
            ManagedByPowerScheme = false,
            KeepScreenOn = keepScreenOn,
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

    private static bool TryGetActiveScheme(out Guid scheme)
    {
        scheme = Guid.Empty;
        IntPtr ptr = IntPtr.Zero;
        if (PowerGetActiveScheme(IntPtr.Zero, out ptr) != ErrorSuccess || ptr == IntPtr.Zero)
        {
            return false;
        }
        try
        {
            scheme = Marshal.PtrToStructure<Guid>(ptr);
            return true;
        }
        finally
        {
            LocalFree(ptr);
        }
    }

    private static (uint ac, uint dc)? ReadAcDc(ref Guid scheme, ref Guid subGroup, ref Guid setting)
    {
        uint r1 = PowerReadACValueIndex(IntPtr.Zero, ref scheme, ref subGroup, ref setting, out uint ac);
        uint r2 = PowerReadDCValueIndex(IntPtr.Zero, ref scheme, ref subGroup, ref setting, out uint dc);
        if (r1 == ErrorSuccess && r2 == ErrorSuccess)
        {
            return (ac, dc);
        }
        return null;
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
