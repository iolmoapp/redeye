using System.Drawing;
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
    private Icon? _awakeIcon;
    private Icon? _normalIcon;
    private MainWindow? _dashboard;
    private DispatcherTimer? _pollTimer;

    private readonly SleepController _controller = new();
    private bool _isSleepDisabled;
    private bool _isBusy;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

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

        _trayIcon = new Forms.NotifyIcon
        {
            Visible = true,
            Icon = _normalIcon ?? SystemIcons.Application,
            Text = "RedEye"
        };
        _trayIcon.MouseClick += (_, args) =>
        {
            if (args.Button == Forms.MouseButtons.Left)
            {
                Dispatcher.BeginInvoke(ToggleSleep);
            }
        };
        _trayIcon.ContextMenuStrip = BuildContextMenu();

        RefreshState();

        _pollTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(10) };
        _pollTimer.Tick += (_, _) => RefreshState();
        _pollTimer.Start();

        bool background = e.Args.Any(a => a.Equals("--background", StringComparison.OrdinalIgnoreCase));
        if (!background)
        {
            ShowDashboard();
        }
    }

    public void ShowDashboard()
    {
        RefreshState();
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
        UpdateTray();
        _dashboard?.UpdateState(_isSleepDisabled, false, ok ? null : error);
        if (!ok && (_dashboard == null || !_dashboard.IsVisible))
        {
            ShowDashboard();
            _dashboard?.UpdateState(_isSleepDisabled, false, error);
        }
    }

    private async void RefreshState()
    {
        bool disabled = await Task.Run(() => _controller.ReadSleepDisabled());
        _isSleepDisabled = disabled;
        UpdateTray();
        _dashboard?.UpdateState(_isSleepDisabled, _isBusy, null);
    }

    private void UpdateTray()
    {
        if (_trayIcon == null) return;
        _trayIcon.Icon = (_isSleepDisabled ? _awakeIcon : _normalIcon) ?? SystemIcons.Application;
        _trayIcon.Text = _isSleepDisabled
            ? "RedEye: Staying Awake (click to allow sleep)"
            : "RedEye: Sleep Enabled (click to keep awake)";
        _trayIcon.ContextMenuStrip = BuildContextMenu();
    }

    private Forms.ContextMenuStrip BuildContextMenu()
    {
        var menu = new Forms.ContextMenuStrip();
        var status = new Forms.ToolStripMenuItem(_isSleepDisabled ? "RedEye · Staying Awake" : "RedEye · Sleep Enabled")
        {
            Enabled = false
        };
        menu.Items.Add(status);
        menu.Items.Add(new Forms.ToolStripSeparator());

        menu.Items.Add("Open Dashboard", null, (_, _) => Dispatcher.BeginInvoke(ShowDashboard));
        menu.Items.Add(_isSleepDisabled ? "Allow Sleep" : "Keep Awake", null, (_, _) => Dispatcher.BeginInvoke(ToggleSleep));
        menu.Items.Add(new Forms.ToolStripSeparator());

        var loginItem = new Forms.ToolStripMenuItem("Launch at Login")
        {
            Checked = _controller.IsLaunchAtLoginEnabled()
        };
        loginItem.Click += (_, _) =>
        {
            _controller.SetLaunchAtLogin(!_controller.IsLaunchAtLoginEnabled());
            UpdateTray();
        };
        menu.Items.Add(loginItem);
        menu.Items.Add(new Forms.ToolStripSeparator());
        menu.Items.Add("Quit RedEye", null, (_, _) => ShutdownApp());
        return menu;
    }

    private void ShutdownApp()
    {
        _pollTimer?.Stop();
        if (_trayIcon != null)
        {
            _trayIcon.Visible = false;
            _trayIcon.Dispose();
            _trayIcon = null;
        }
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
