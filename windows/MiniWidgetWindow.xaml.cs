using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using MediaColor = System.Windows.Media.Color;

namespace RedEye;

public partial class MiniWidgetWindow : Window
{
    private readonly Action _onToggle;
    private readonly Action _onOpenDashboard;
    private readonly Action _onHideWidget;
    private readonly Action<double, double> _onPositionChanged;
    private bool _forceClosing;

    public MiniWidgetWindow(
        Action onToggle,
        Action onOpenDashboard,
        Action onHideWidget,
        Action<double, double> onPositionChanged,
        bool initialAwake,
        bool initialKeepScreenOn,
        double? savedLeft,
        double? savedTop)
    {
        InitializeComponent();
        _onToggle = onToggle;
        _onOpenDashboard = onOpenDashboard;
        _onHideWidget = onHideWidget;
        _onPositionChanged = onPositionChanged;

        var area = SystemParameters.WorkArea;
        if (savedLeft.HasValue && savedTop.HasValue &&
            savedLeft.Value >= area.Left - 40 && savedLeft.Value <= area.Right - 40 &&
            savedTop.Value >= area.Top - 20 && savedTop.Value <= area.Bottom - 20)
        {
            Left = savedLeft.Value;
            Top = savedTop.Value;
        }
        else
        {
            Left = area.Right - Width - 20;
            Top = area.Bottom - Height - 20;
        }

        UpdateState(initialAwake, initialKeepScreenOn, false);
    }

    public void UpdateState(bool isAwake, bool keepScreenOn, bool isBusy)
    {
        bool screenMode = isAwake && keepScreenOn;
        WidgetStatusText.Text = screenMode
            ? "Kernel + Screen"
            : (isAwake ? "Kernel Awake" : "Sleep");
        WidgetStatusText.Foreground = screenMode
            ? new SolidColorBrush(MediaColor.FromRgb(255, 208, 54))
            : isAwake
                ? new SolidColorBrush(MediaColor.FromRgb(255, 171, 46))
                : new SolidColorBrush(MediaColor.FromArgb(155, 255, 255, 255));

        WidgetMugImage.Opacity = isAwake ? 1.0 : 0.50;
        WidgetBorder.BorderBrush = screenMode
            ? new SolidColorBrush(MediaColor.FromArgb(160, 255, 208, 54))
            : isAwake
                ? new SolidColorBrush(MediaColor.FromArgb(128, 255, 171, 46))
                : new SolidColorBrush(MediaColor.FromArgb(38, 255, 255, 255));

        WidgetToggleButton.IsEnabled = !isBusy;
        WidgetSwitchTrack.Opacity = isBusy ? 0.65 : 1.0;

        if (screenMode)
        {
            WidgetSwitchTrack.Background = new LinearGradientBrush(
                MediaColor.FromRgb(255, 212, 62),
                MediaColor.FromRgb(255, 168, 36),
                0
            );
        }
        else if (isAwake)
        {
            WidgetSwitchTrack.Background = new LinearGradientBrush(
                MediaColor.FromRgb(255, 171, 46),
                MediaColor.FromRgb(245, 107, 15),
                0
            );
        }
        else
        {
            WidgetSwitchTrack.Background = new SolidColorBrush(MediaColor.FromRgb(48, 51, 64));
        }

        // 3-position thumb: 0 = Off, 10 = Kernel Awake (center), 20 = Kernel + Screen (right).
        double targetX = screenMode ? 20 : (isAwake ? 10 : 0);
        var anim = new DoubleAnimation(targetX, TimeSpan.FromMilliseconds(180))
        {
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
        };
        WidgetThumbTransform.BeginAnimation(TranslateTransform.XProperty, anim);
    }

    public void ForceClose()
    {
        _forceClosing = true;
        Close();
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        if (!_forceClosing)
        {
            e.Cancel = true;
            _onHideWidget();
            return;
        }
        base.OnClosing(e);
    }

    private void WidgetToggleButton_Click(object sender, RoutedEventArgs e)
    {
        _onToggle();
    }

    private void Widget_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton == MouseButton.Left &&
            e.ButtonState == MouseButtonState.Pressed &&
            !IsInsideButton(e.OriginalSource as DependencyObject))
        {
            DragMove();
            _onPositionChanged(Left, Top);
        }
    }

    private void Widget_MouseRightButtonUp(object sender, MouseButtonEventArgs e)
    {
        var menu = new ContextMenu();
        var openItem = new MenuItem { Header = "Open Dashboard" };
        openItem.Click += (_, _) => _onOpenDashboard();
        var hideItem = new MenuItem { Header = "Hide Desktop Widget" };
        hideItem.Click += (_, _) => _onHideWidget();
        menu.Items.Add(openItem);
        menu.Items.Add(hideItem);
        menu.IsOpen = true;
    }

    private static bool IsInsideButton(DependencyObject? source)
    {
        var current = source;
        while (current != null)
        {
            if (current is System.Windows.Controls.Primitives.ButtonBase) return true;
            current = VisualTreeHelper.GetParent(current);
        }
        return false;
    }
}
