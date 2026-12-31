using System.Drawing;
using System.IO;
using System.Reflection;
using System.Threading;
using System.Windows;
using System.Windows.Controls.Primitives;
using System.Windows.Shell;
using System.Windows.Threading;
using Forms = System.Windows.Forms;

namespace RedEye;

public partial class App : System.Windows.Application
{
    private const string MutexName = "Global\\com.iolmoapp.redeye.mutex";
    private const string ShowEventName = "Global\\com.iolmoapp.redeye.show";
    private const string ToggleEventName = "Global\\com.iolmoapp.redeye.toggle";
    private const string CycleEventName = "Global\\com.iolmoapp.redeye.cycle";
    private const string ToggleScreenEventName = "Global\\com.iolmoapp.redeye.togglescreen";
    private const string ToggleWidgetEventName = "Global\\com.iolmoapp.redeye.togglewidget";

    private Mutex? _instanceMutex;
    private EventWaitHandle? _showEvent;
    private EventWaitHandle? _toggleEvent;
    private EventWaitHandle? _cycleEvent;
    private EventWaitHandle? _toggleScreenEvent;
    private EventWaitHandle? _toggleWidgetEvent;
    private Forms.NotifyIcon? _trayIcon;
    private Forms.ContextMenuStrip? _trayMenu;
    private Forms.ToolStripMenuItem? _menuStatusItem;
    private Forms.ToolStripMenuItem? _menuToggleItem;
    private Forms.ToolStripMenuItem? _menuKeepScreenOnItem;
    private Forms.ToolStripMenuItem? _menuDesktopWidgetItem;
    private Forms.ToolStripMenuItem? _menuLoginItem;
    private Icon? _awakeIcon;
    private Icon? _normalIcon;
    private MainWindow? _dashboard;
    private MiniWidgetWindow? _miniWidget;
    private DispatcherTimer? _pollTimer;

    private readonly SleepController _controller = new();
    private bool _isSleepDisabled;
    private bool _keepScreenOn;
    private bool _showDesktopWidget;
    private bool _hasInitializedState;
    private bool _isBusy;
    private int _stateGeneration;
    private string? _lastMessage;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        // Elevated one-shot helper modes (invoked via UAC only if power scheme writes return ACCESS_DENIED)
        if (e.Args.Any(a => a.Equals("--apply-awake", StringComparison.OrdinalIgnoreCase)) ||
            e.Args.Any(a => a.Equals("--apply-normal", StringComparison.OrdinalIgnoreCase)))
        {
            bool targetAwake = e.Args.Any(a => a.Equals("--apply-awake", StringComparison.OrdinalIgnoreCase));
            var statePath = GetArgValue(e.Args, "--state-path");
            var elevatedController = new SleepController(statePath);
            var (ok, _, _) = elevatedController.SetSleepDisabled(targetAwake, allowElevate: false);
            Environment.Exit(ok ? 0 : 1);
            return;
        }

        // Headless CI / diagnostic self-check: verifies embedded icons, live powrprof.dll toggle round-trip & WPF click wiring
        if (e.Args.Any(a => a.Equals("--check", StringComparison.OrdinalIgnoreCase)))
        {
            using var awake = LoadEmbeddedIcon("RedEye.tray-awake.ico");
            using var normal = LoadEmbeddedIcon("RedEye.tray-normal.ico");
            if (awake == null || normal == null)
            {
                Environment.Exit(2);
                return;
            }

            var report = _controller.RunSelfCheck();
            var outArg = GetArgValue(e.Args, "--check-out");

            if (e.Args.Any(a => a.Equals("--check-toggle", StringComparison.OrdinalIgnoreCase)))
            {
                var (toggleOk, toggleReport) = _controller.RunToggleRoundTripTest();

                // Verify WPF MainWindow 3-step selector & MiniWidgetWindow click handlers fire cleanly
                var selectedModes = new List<int>();
                int cycleClicks = 0;
                var testWin = new MainWindow(
                    onSelectMode: mode => selectedModes.Add(mode),
                    onCycleMode: () => cycleClicks++,
                    initialAwake: false,
                    initialKeepScreenOn: false
                );
                testWin.ModeKernelButton.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
                testWin.ModeScreenButton.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
                testWin.ModeOffButton.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
                testWin.MugButton.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
                testWin.UpdateState(true, false, false, null);
                bool winKernelOk = testWin.StatusText.Text == "Kernel Awake";
                testWin.UpdateState(true, true, false, null);
                bool winScreenOk = testWin.StatusText.Text == "Kernel + Screen";
                testWin.UpdateState(false, false, false, null);
                bool winOffOk = testWin.StatusText.Text == "Sleep Enabled";

                int widgetClickCount = 0;
                var testMini = new MiniWidgetWindow(
                    onToggle: () => widgetClickCount++,
                    onOpenDashboard: () => { },
                    onHideWidget: () => { },
                    onPositionChanged: (_, _) => { },
                    initialAwake: false,
                    initialKeepScreenOn: false,
                    savedLeft: null,
                    savedTop: null
                );
                testMini.WidgetToggleButton.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
                testMini.UpdateState(true, false, false);
                bool kernelLabelOk = testMini.WidgetStatusText.Text == "Kernel Awake";
                testMini.UpdateState(true, true, false);
                bool widgetOk = widgetClickCount == 1 && kernelLabelOk && testMini.WidgetStatusText.Text == "Kernel + Screen";
                testMini.ForceClose();

                bool modesOk = selectedModes.SequenceEqual(new[] { 1, 2, 0 });
                bool uiOk = modesOk && cycleClicks == 1 && winKernelOk && winScreenOk && winOffOk && widgetOk;
                testWin.ForceClose();

                report = $"{{\"selfCheck\":{report},\"toggleTest\":{toggleReport},\"modesOk\":{(modesOk ? "true" : "false")},\"cycleClicks\":{cycleClicks},\"widgetClicks\":{widgetClickCount},\"widgetOk\":{(widgetOk ? "true" : "false")},\"uiOk\":{(uiOk ? "true" : "false")}}}";
                if (!string.IsNullOrEmpty(outArg)) File.WriteAllText(outArg, report);
                Environment.Exit(toggleOk && uiOk ? 0 : 3);
                return;
            }

            if (!string.IsNullOrEmpty(outArg)) File.WriteAllText(outArg, report);
            Environment.Exit(0);
            return;
        }

        bool argToggle = e.Args.Any(a => a.Equals("--toggle", StringComparison.OrdinalIgnoreCase));
        bool argCycle = e.Args.Any(a => a.Equals("--cycle", StringComparison.OrdinalIgnoreCase));
        bool argToggleScreen = e.Args.Any(a => a.Equals("--toggle-screen", StringComparison.OrdinalIgnoreCase));
        bool argToggleWidget = e.Args.Any(a => a.Equals("--toggle-widget", StringComparison.OrdinalIgnoreCase));

        bool createdNew;
        _instanceMutex = new Mutex(true, MutexName, out createdNew);
        if (!createdNew)
        {
            string eventToSignal = argCycle ? CycleEventName
                : argToggle ? ToggleEventName
                : argToggleScreen ? ToggleScreenEventName
                : argToggleWidget ? ToggleWidgetEventName
                : ShowEventName;
            try
            {
                using var ev = EventWaitHandle.OpenExisting(eventToSignal);
                ev.Set();
            }
            catch { }
            Shutdown();
            return;
        }

        _showEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ShowEventName);
        ThreadPool.RegisterWaitForSingleObject(
            _showEvent,
            (_, _) => Dispatcher.BeginInvoke(ShowDashboard),
            null,
            Timeout.Infinite,
            executeOnlyOnce: false
        );

        _toggleEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ToggleEventName);
        ThreadPool.RegisterWaitForSingleObject(
            _toggleEvent,
            (_, _) => Dispatcher.BeginInvoke(ToggleSleep),
            null,
            Timeout.Infinite,
            executeOnlyOnce: false
        );

        _cycleEvent = new EventWaitHandle(false, EventResetMode.AutoReset, CycleEventName);
        ThreadPool.RegisterWaitForSingleObject(
            _cycleEvent,
            (_, _) => Dispatcher.BeginInvoke(CycleMode),
            null,
            Timeout.Infinite,
            executeOnlyOnce: false
        );

        _toggleScreenEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ToggleScreenEventName);
        ThreadPool.RegisterWaitForSingleObject(
            _toggleScreenEvent,
            (_, _) => Dispatcher.BeginInvoke(ToggleKeepScreenOn),
            null,
            Timeout.Infinite,
            executeOnlyOnce: false
        );

        _toggleWidgetEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ToggleWidgetEventName);
        ThreadPool.RegisterWaitForSingleObject(
            _toggleWidgetEvent,
            (_, _) => Dispatcher.BeginInvoke(ToggleDesktopWidget),
            null,
            Timeout.Infinite,
            executeOnlyOnce: false
        );

        _keepScreenOn = _controller.IsKeepScreenOnEnabled();
        _showDesktopWidget = _controller.IsDesktopWidgetEnabled();
        _awakeIcon = LoadEmbeddedIcon("RedEye.tray-awake.ico");
        _normalIcon = LoadEmbeddedIcon("RedEye.tray-normal.ico");

        BuildPersistentContextMenu();
        ConfigureJumpList();

        _trayIcon = new Forms.NotifyIcon
        {
            Visible = true,
            Icon = _normalIcon ?? SystemIcons.Application,
            Text = "RedEye",
            ContextMenuStrip = _trayMenu
        };
        _trayIcon.MouseClick += (_, args) =>
        {
            if (args.Button == Forms.MouseButtons.Left)
            {
                Dispatcher.BeginInvoke(CycleMode);
            }
        };

        RefreshState(forceUpdate: true);
        if (_showDesktopWidget)
        {
            ShowMiniWidget();
        }

        _pollTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(10) };
        _pollTimer.Tick += (_, _) => RefreshState(forceUpdate: false);
        _pollTimer.Start();

        if (argCycle)
        {
            Dispatcher.BeginInvoke(CycleMode);
        }
        else if (argToggle)
        {
            Dispatcher.BeginInvoke(ToggleSleep);
        }
        if (argToggleScreen)
        {
            Dispatcher.BeginInvoke(ToggleKeepScreenOn);
        }
        if (argToggleWidget)
        {
            Dispatcher.BeginInvoke(ToggleDesktopWidget);
        }

        bool background = e.Args.Any(a => a.Equals("--background", StringComparison.OrdinalIgnoreCase))
            || argCycle || argToggle || argToggleScreen || argToggleWidget;
        if (!background)
        {
            ShowDashboard();
        }
    }

    private static void ConfigureJumpList()
    {
        try
        {
            var exe = Environment.ProcessPath;
            if (string.IsNullOrEmpty(exe)) return;

            var jumpList = new JumpList();
            jumpList.JumpItems.Add(new JumpTask
            {
                Title = "Cycle Mode (Off / Kernel / Screen)",
                Description = "Step through Off, Kernel Awake, and Kernel + Screen",
                ApplicationPath = exe,
                Arguments = "--cycle",
                IconResourcePath = exe,
                CustomCategory = "Quick Switches"
            });
            jumpList.JumpItems.Add(new JumpTask
            {
                Title = "Toggle Keep Awake",
                Description = "Switch RedEye sleep lock on or off",
                ApplicationPath = exe,
                Arguments = "--toggle",
                IconResourcePath = exe,
                CustomCategory = "Quick Switches"
            });
            jumpList.JumpItems.Add(new JumpTask
            {
                Title = "Toggle Keep Screen On",
                Description = "Prevent or allow display sleep while RedEye is active",
                ApplicationPath = exe,
                Arguments = "--toggle-screen",
                IconResourcePath = exe,
                CustomCategory = "Quick Switches"
            });
            jumpList.JumpItems.Add(new JumpTask
            {
                Title = "Toggle Desktop Switch Widget",
                Description = "Show or hide the compact desktop toggle switch",
                ApplicationPath = exe,
                Arguments = "--toggle-widget",
                IconResourcePath = exe,
                CustomCategory = "Quick Switches"
            });
            jumpList.Apply();
            JumpList.SetJumpList(Current, jumpList);
        }
        catch
        {
            // Non-fatal in restricted or headless shell sessions.
        }
    }

    public void ShowDashboard()
    {
        RefreshState(forceUpdate: true);
        if (_dashboard == null)
        {
            _dashboard = new MainWindow(
                onSelectMode: SetMode,
                onCycleMode: CycleMode,
                initialAwake: _isSleepDisabled,
                initialKeepScreenOn: _keepScreenOn
            );
        }
        _dashboard.UpdateState(_isSleepDisabled, _keepScreenOn, _isBusy, null);
        if (!_dashboard.IsVisible)
        {
            _dashboard.Show();
        }
        if (_dashboard.WindowState == WindowState.Minimized)
        {
            _dashboard.WindowState = WindowState.Normal;
        }
        _dashboard.Activate();
    }

    public void SetMode(int mode)
    {
        if (_isBusy) return;
        bool targetAwake = mode > 0;
        bool targetScreen = mode == 2;
        _keepScreenOn = targetScreen;
        _controller.SetKeepScreenOnEnabled(targetScreen);
        if (_isSleepDisabled != targetAwake)
        {
            ApplySleepTarget(targetAwake);
        }
        else
        {
            _controller.ApplyThreadExecutionState(_isSleepDisabled, _keepScreenOn);
            UpdateTrayInPlace();
            _dashboard?.UpdateState(_isSleepDisabled, _keepScreenOn, _isBusy, _lastMessage);
            _miniWidget?.UpdateState(_isSleepDisabled, _keepScreenOn, _isBusy);
        }
    }

    public void CycleMode()
    {
        if (_isBusy) return;
        int current = !_isSleepDisabled ? 0 : (_keepScreenOn ? 2 : 1);
        SetMode((current + 1) % 3);
    }

    public void ToggleSleep()
    {
        ApplySleepTarget(!_isSleepDisabled);
    }

    private async void ApplySleepTarget(bool target)
    {
        if (_isBusy) return;
        _isBusy = true;
        _stateGeneration++;
        _lastMessage = null;
        _dashboard?.UpdateState(_isSleepDisabled, _keepScreenOn, true, null);
        _miniWidget?.UpdateState(_isSleepDisabled, _keepScreenOn, true);

        var (ok, actual, error) = await Task.Run(() => _controller.SetSleepDisabled(target));

        _isBusy = false;
        _stateGeneration++;
        _isSleepDisabled = actual;
        _hasInitializedState = true;
        _lastMessage = error;

        // Always update Win32 per-thread execution state on the persistent UI thread
        _controller.ApplyThreadExecutionState(_isSleepDisabled, _keepScreenOn);

        UpdateTrayInPlace();
        _dashboard?.UpdateState(_isSleepDisabled, _keepScreenOn, false, _lastMessage);
        _miniWidget?.UpdateState(_isSleepDisabled, _keepScreenOn, false);
        if (!ok && (_dashboard == null || !_dashboard.IsVisible))
        {
            ShowDashboard();
            _dashboard?.UpdateState(_isSleepDisabled, _keepScreenOn, false, _lastMessage);
        }
    }

    public void ToggleKeepScreenOn()
    {
        _keepScreenOn = !_keepScreenOn;
        _controller.SetKeepScreenOnEnabled(_keepScreenOn);
        _controller.ApplyThreadExecutionState(_isSleepDisabled, _keepScreenOn);
        UpdateTrayInPlace();
        _dashboard?.UpdateState(_isSleepDisabled, _keepScreenOn, _isBusy, _lastMessage);
        _miniWidget?.UpdateState(_isSleepDisabled, _keepScreenOn, _isBusy);
    }

    public void ToggleDesktopWidget()
    {
        SetDesktopWidgetVisible(!_showDesktopWidget);
    }

    private void SetDesktopWidgetVisible(bool visible)
    {
        _showDesktopWidget = visible;
        _controller.SetDesktopWidgetEnabled(visible);
        if (visible)
        {
            ShowMiniWidget();
        }
        else
        {
            _miniWidget?.Hide();
        }
        UpdateTrayInPlace();
    }

    private void ShowMiniWidget()
    {
        if (_miniWidget == null)
        {
            var (left, top) = _controller.GetDesktopWidgetPosition();
            _miniWidget = new MiniWidgetWindow(
                onToggle: CycleMode,
                onOpenDashboard: ShowDashboard,
                onHideWidget: () => SetDesktopWidgetVisible(false),
                onPositionChanged: (x, y) => _controller.SetDesktopWidgetPosition(x, y),
                initialAwake: _isSleepDisabled,
                initialKeepScreenOn: _keepScreenOn,
                savedLeft: left,
                savedTop: top
            );
        }
        _miniWidget.UpdateState(_isSleepDisabled, _keepScreenOn, _isBusy);
        if (!_miniWidget.IsVisible)
        {
            _miniWidget.Show();
        }
    }

    private async void RefreshState(bool forceUpdate)
    {
        if (_isBusy) return;
        int gen = _stateGeneration;

        bool disabled = await Task.Run(() => _controller.ReadSleepDisabled());

        // Discard stale poll result if a user toggle started or finished while reading
        if (_isBusy || gen != _stateGeneration) return;

        bool changed = !_hasInitializedState || disabled != _isSleepDisabled;
        _hasInitializedState = true;
        _isSleepDisabled = disabled;

        // Keep Win32 per-thread execution state synchronized on the UI thread
        _controller.ApplyThreadExecutionState(_isSleepDisabled, _keepScreenOn);

        if (changed || forceUpdate)
        {
            UpdateTrayInPlace();
            _dashboard?.UpdateState(_isSleepDisabled, _keepScreenOn, _isBusy, _lastMessage);
            _miniWidget?.UpdateState(_isSleepDisabled, _keepScreenOn, _isBusy);
        }
    }

    private void BuildPersistentContextMenu()
    {
        _trayMenu = new Forms.ContextMenuStrip();
        _menuStatusItem = new Forms.ToolStripMenuItem("RedEye · Sleep Enabled") { Enabled = false };
        _menuToggleItem = new Forms.ToolStripMenuItem("Keep Awake", null, (_, _) => Dispatcher.BeginInvoke(ToggleSleep));
        _menuKeepScreenOnItem = new Forms.ToolStripMenuItem("Keep Screen On")
        {
            Checked = _keepScreenOn
        };
        _menuKeepScreenOnItem.Click += (_, _) => Dispatcher.BeginInvoke(ToggleKeepScreenOn);

        _menuDesktopWidgetItem = new Forms.ToolStripMenuItem("Show Desktop Switch Widget")
        {
            Checked = _showDesktopWidget
        };
        _menuDesktopWidgetItem.Click += (_, _) => Dispatcher.BeginInvoke(ToggleDesktopWidget);

        _menuLoginItem = new Forms.ToolStripMenuItem("Launch at Login")
        {
            Checked = _controller.IsLaunchAtLoginEnabled()
        };
        _menuLoginItem.Click += (_, _) =>
        {
            _controller.SetLaunchAtLogin(!_controller.IsLaunchAtLoginEnabled());
            if (_menuLoginItem != null)
            {
                _menuLoginItem.Checked = _controller.IsLaunchAtLoginEnabled();
            }
        };

        _trayMenu.Items.Add(_menuStatusItem);
        _trayMenu.Items.Add(new Forms.ToolStripSeparator());
        _trayMenu.Items.Add("Open Dashboard", null, (_, _) => Dispatcher.BeginInvoke(ShowDashboard));
        _trayMenu.Items.Add(_menuToggleItem);
        _trayMenu.Items.Add(new Forms.ToolStripSeparator());
        _trayMenu.Items.Add(_menuKeepScreenOnItem);
        _trayMenu.Items.Add(_menuDesktopWidgetItem);
        _trayMenu.Items.Add(_menuLoginItem);
        _trayMenu.Items.Add(new Forms.ToolStripSeparator());
        _trayMenu.Items.Add("Quit RedEye", null, (_, _) => ShutdownApp());
    }

    private void UpdateTrayInPlace()
    {
        if (_trayIcon == null) return;
        _trayIcon.Icon = (_isSleepDisabled ? _awakeIcon : _normalIcon) ?? SystemIcons.Application;
        _trayIcon.Text = _isSleepDisabled
            ? (_keepScreenOn ? "RedEye: Staying Awake · Screen On" : "RedEye: Staying Awake (click to allow sleep)")
            : "RedEye: Sleep Enabled (click to keep awake)";

        if (_menuStatusItem != null)
        {
            _menuStatusItem.Text = _isSleepDisabled
                ? (_keepScreenOn ? "RedEye · Staying Awake (Screen On)" : "RedEye · Staying Awake")
                : "RedEye · Sleep Enabled";
        }
        if (_menuToggleItem != null)
        {
            _menuToggleItem.Text = _isSleepDisabled ? "Allow Sleep" : "Keep Awake";
        }
        if (_menuKeepScreenOnItem != null)
        {
            _menuKeepScreenOnItem.Checked = _keepScreenOn;
        }
        if (_menuDesktopWidgetItem != null)
        {
            _menuDesktopWidgetItem.Checked = _showDesktopWidget;
        }
        if (_menuLoginItem != null)
        {
            _menuLoginItem.Checked = _controller.IsLaunchAtLoginEnabled();
        }
    }

    private void ShutdownApp()
    {
        _pollTimer?.Stop();
        _controller.ApplyThreadExecutionState(false, false);

        if (_trayIcon != null)
        {
            _trayIcon.Visible = false;
            _trayIcon.Dispose();
            _trayIcon = null;
        }
        _trayMenu?.Dispose();
        _trayMenu = null;
        _awakeIcon?.Dispose();
        _normalIcon?.Dispose();

        _miniWidget?.ForceClose();
        _dashboard?.ForceClose();
        _showEvent?.Dispose();
        _toggleEvent?.Dispose();
        _cycleEvent?.Dispose();
        _toggleScreenEvent?.Dispose();
        _toggleWidgetEvent?.Dispose();
        _instanceMutex?.ReleaseMutex();
        _instanceMutex?.Dispose();
        Shutdown();
    }

    private static string? GetArgValue(string[] args, string flag)
    {
        for (int i = 0; i < args.Length - 1; i++)
        {
            if (args[i].Equals(flag, StringComparison.OrdinalIgnoreCase))
            {
                return args[i + 1];
            }
        }
        return null;
    }

    private static Icon? LoadEmbeddedIcon(string resourceName)
    {
        using var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream(resourceName);
        return stream != null ? new Icon(stream) : null;
    }
}
