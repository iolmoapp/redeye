using System.Drawing;
using System.IO;
using System.Reflection;
using System.Threading;
using System.Windows;
using System.Windows.Threading;
using Forms = System.Windows.Forms;

namespace RedEye;

public partial class App : System.Windows.Application
{
    private const string MutexName = "Global\\com.iolmoapp.redeye.mutex";
    private const string ShowEventName = "Global\\com.iolmoapp.redeye.show";

    private Mutex? _instanceMutex;
    private EventWaitHandle? _showEvent;
    private Forms.NotifyIcon? _trayIcon;
    private Forms.ContextMenuStrip? _trayMenu;
    private Forms.ToolStripMenuItem? _menuStatusItem;
    private Forms.ToolStripMenuItem? _menuToggleItem;
    private Forms.ToolStripMenuItem? _menuLoginItem;
    private Icon? _awakeIcon;
    private Icon? _normalIcon;
    private MainWindow? _dashboard;
    private DispatcherTimer? _pollTimer;

    private readonly SleepController _controller = new();
    private bool _isSleepDisabled;
    private bool _hasInitializedState;
    private bool _isBusy;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        // Headless CI / diagnostic self-check: verifies embedded icons & live powercfg query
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
            var outArg = e.Args.SkipWhile(a => !a.Equals("--check-out", StringComparison.OrdinalIgnoreCase)).Skip(1).FirstOrDefault();
            if (!string.IsNullOrEmpty(outArg))
            {
                File.WriteAllText(outArg, report);
            }
            Environment.Exit(0);
            return;
        }

        bool createdNew;
        _instanceMutex = new Mutex(true, MutexName, out createdNew);
        if (!createdNew)
        {
            try
            {
                using var ev = EventWaitHandle.OpenExisting(ShowEventName);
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

        _awakeIcon = LoadEmbeddedIcon("RedEye.tray-awake.ico");
        _normalIcon = LoadEmbeddedIcon("RedEye.tray-normal.ico");

        BuildPersistentContextMenu();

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
                Dispatcher.BeginInvoke(ToggleSleep);
            }
        };

        RefreshState(forceUpdate: true);

        _pollTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(10) };
        _pollTimer.Tick += (_, _) => RefreshState(forceUpdate: false);
        _pollTimer.Start();

        bool background = e.Args.Any(a => a.Equals("--background", StringComparison.OrdinalIgnoreCase));
        if (!background)
        {
            ShowDashboard();
        }
    }

    public void ShowDashboard()
    {
        RefreshState(forceUpdate: true);
        if (_dashboard == null)
        {
            _dashboard = new MainWindow(
                onToggle: ToggleSleep,
                initialAwake: _isSleepDisabled
            );
        }
        _dashboard.UpdateState(_isSleepDisabled, _isBusy, null);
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

    public async void ToggleSleep()
    {
        if (_isBusy) return;
        _isBusy = true;
        _dashboard?.UpdateState(_isSleepDisabled, true, null);

        bool target = !_isSleepDisabled;
        var (ok, actual, error) = await Task.Run(() => _controller.SetSleepDisabled(target));

        _isBusy = false;
        _isSleepDisabled = actual;
        _hasInitializedState = true;

        // Always update Win32 per-thread execution state on the persistent UI thread
        _controller.ApplyThreadExecutionState(_isSleepDisabled);

        UpdateTrayInPlace();
        _dashboard?.UpdateState(_isSleepDisabled, false, ok ? null : error);
        if (!ok && (_dashboard == null || !_dashboard.IsVisible))
        {
            ShowDashboard();
            _dashboard?.UpdateState(_isSleepDisabled, false, error);
        }
    }

    private async void RefreshState(bool forceUpdate)
    {
        bool disabled = await Task.Run(() => _controller.ReadSleepDisabled());
        bool changed = !_hasInitializedState || disabled != _isSleepDisabled;
        _hasInitializedState = true;
        _isSleepDisabled = disabled;

        // Keep Win32 per-thread execution state synchronized on the UI thread
        _controller.ApplyThreadExecutionState(_isSleepDisabled);

        if (changed || forceUpdate)
        {
            UpdateTrayInPlace();
            _dashboard?.UpdateState(_isSleepDisabled, _isBusy, null);
        }
    }

    private void BuildPersistentContextMenu()
    {
        _trayMenu = new Forms.ContextMenuStrip();
        _menuStatusItem = new Forms.ToolStripMenuItem("RedEye · Sleep Enabled") { Enabled = false };
        _menuToggleItem = new Forms.ToolStripMenuItem("Keep Awake", null, (_, _) => Dispatcher.BeginInvoke(ToggleSleep));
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
        _trayMenu.Items.Add(_menuLoginItem);
        _trayMenu.Items.Add(new Forms.ToolStripSeparator());
        _trayMenu.Items.Add("Quit RedEye", null, (_, _) => ShutdownApp());
    }

    private void UpdateTrayInPlace()
    {
        if (_trayIcon == null) return;
        _trayIcon.Icon = (_isSleepDisabled ? _awakeIcon : _normalIcon) ?? SystemIcons.Application;
        _trayIcon.Text = _isSleepDisabled
            ? "RedEye: Staying Awake (click to allow sleep)"
            : "RedEye: Sleep Enabled (click to keep awake)";

        if (_menuStatusItem != null)
        {
            _menuStatusItem.Text = _isSleepDisabled ? "RedEye · Staying Awake" : "RedEye · Sleep Enabled";
        }
        if (_menuToggleItem != null)
        {
            _menuToggleItem.Text = _isSleepDisabled ? "Allow Sleep" : "Keep Awake";
        }
        if (_menuLoginItem != null)
        {
            _menuLoginItem.Checked = _controller.IsLaunchAtLoginEnabled();
        }
    }

    private void ShutdownApp()
    {
        _pollTimer?.Stop();
        _controller.ApplyThreadExecutionState(false);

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

        _dashboard?.ForceClose();
        _showEvent?.Dispose();
        _instanceMutex?.ReleaseMutex();
        _instanceMutex?.Dispose();
        Shutdown();
    }

    private static Icon? LoadEmbeddedIcon(string resourceName)
    {
        using var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream(resourceName);
        return stream != null ? new Icon(stream) : null;
    }
}
