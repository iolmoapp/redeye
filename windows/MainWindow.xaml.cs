using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using MediaColor = System.Windows.Media.Color;

namespace RedEye;

public partial class MainWindow : Window
{
    private readonly Action _onToggle;
    private readonly Action _onToggleKeepScreenOn;
    private bool _forceClosing;
    private bool _isAwake;
    private bool _keepScreenOn;

    public MainWindow(Action onToggle, Action onToggleKeepScreenOn, bool initialAwake, bool initialKeepScreenOn)
    {
        InitializeComponent();
        _onToggle = onToggle;
        _onToggleKeepScreenOn = onToggleKeepScreenOn;
        UpdateState(initialAwake, initialKeepScreenOn, false, null);
    }

    public void UpdateState(bool isAwake, bool keepScreenOn, bool isBusy, string? error)
    {
        _isAwake = isAwake;
        _keepScreenOn = keepScreenOn;

        StatusText.Text = isAwake
            ? (keepScreenOn ? "Staying Awake · Screen On" : "Staying Awake")
            : "Sleep Enabled";
        StatusText.Foreground = isAwake
            ? new SolidColorBrush(MediaColor.FromRgb(255, 171, 46))
            : new SolidColorBrush(MediaColor.FromArgb(145, 255, 255, 255));
        StatusDot.Fill = isAwake
            ? new SolidColorBrush(MediaColor.FromRgb(255, 171, 46))
            : new SolidColorBrush(MediaColor.FromArgb(75, 255, 255, 255));

        AmbientGlow.Opacity = isAwake ? 1.0 : 0.0;
        MugImage.Opacity = isAwake ? 1.0 : 0.50;
        MugFrame.BorderBrush = isAwake
            ? new SolidColorBrush(MediaColor.FromArgb(120, 255, 173, 56))
            : new SolidColorBrush(MediaColor.FromArgb(30, 255, 255, 255));

        ToggleButton.IsEnabled = !isBusy;
        MugButton.IsEnabled = !isBusy;
        ToggleTrack.Opacity = isBusy ? 0.65 : 1.0;
        TaskbarToggleButton.Description = isAwake ? "Allow Sleep" : "Keep Awake";
        TaskbarToggleButton.IsEnabled = !isBusy;

        if (isAwake)
        {
            ToggleTrack.Background = new LinearGradientBrush(
                MediaColor.FromRgb(255, 171, 46),
                MediaColor.FromRgb(245, 107, 15),
                0
            );
        }
        else
        {
            ToggleTrack.Background = new SolidColorBrush(MediaColor.FromRgb(43, 46, 56));
        }

        var anim = new DoubleAnimation(isAwake ? 50 : 0, TimeSpan.FromMilliseconds(220))
        {
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
        };
        ThumbTransform.BeginAnimation(TranslateTransform.XProperty, anim);

        if (keepScreenOn)
        {
            KeepScreenOnTrack.Background = new LinearGradientBrush(
                MediaColor.FromRgb(255, 171, 46),
                MediaColor.FromRgb(245, 107, 15),
                0
            );
        }
        else
        {
            KeepScreenOnTrack.Background = new SolidColorBrush(MediaColor.FromRgb(48, 51, 64));
        }

        var screenAnim = new DoubleAnimation(keepScreenOn ? 18 : 0, TimeSpan.FromMilliseconds(180))
        {
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
        };
        KeepScreenOnThumbTransform.BeginAnimation(TranslateTransform.XProperty, screenAnim);

        if (!string.IsNullOrWhiteSpace(error))
        {
            ErrorText.Text = error;
            ErrorText.Visibility = Visibility.Visible;
        }
        else
        {
            ErrorText.Visibility = Visibility.Collapsed;
        }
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
            Hide();
            return;
        }
        base.OnClosing(e);
    }

    private void Background_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
    {
        // Only drag when clicking background areas; Button controls handle their own clicks
        if (e.ChangedButton == MouseButton.Left && e.ButtonState == MouseButtonState.Pressed && !IsInsideButton(e.OriginalSource as DependencyObject))
        {
            DragMove();
        }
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

    private void CloseButton_Click(object sender, RoutedEventArgs e)
    {
        Hide();
    }

    private void ToggleButton_Click(object sender, RoutedEventArgs e)
    {
        _onToggle();
    }

    private void KeepScreenOnButton_Click(object sender, RoutedEventArgs e)
    {
        _onToggleKeepScreenOn();
    }

    private void TaskbarToggleButton_Click(object? sender, EventArgs e)
    {
        _onToggle();
    }
}
