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
    private readonly Action<int> _onSelectMode;
    private readonly Action _onCycleMode;
    private bool _forceClosing;

    public MainWindow(Action<int> onSelectMode, Action onCycleMode, bool initialAwake, bool initialKeepScreenOn)
    {
        InitializeComponent();
        _onSelectMode = onSelectMode;
        _onCycleMode = onCycleMode;
        UpdateState(initialAwake, initialKeepScreenOn, false, null);
    }

    public void UpdateState(bool isAwake, bool keepScreenOn, bool isBusy, string? error)
    {
        int mode = !isAwake ? 0 : (keepScreenOn ? 2 : 1);

        var accent = mode == 2
            ? MediaColor.FromRgb(255, 212, 62)
            : mode == 1
                ? MediaColor.FromRgb(255, 171, 46)
                : MediaColor.FromArgb(145, 255, 255, 255);

        StatusText.Text = mode == 2
            ? "Kernel + Screen"
            : (mode == 1 ? "Kernel Awake" : "Sleep Enabled");
        StatusText.Foreground = new SolidColorBrush(accent);
        StatusDot.Fill = mode > 0
            ? new SolidColorBrush(accent)
            : new SolidColorBrush(MediaColor.FromArgb(75, 255, 255, 255));

        AmbientGlow.Opacity = mode == 2 ? 1.0 : (mode == 1 ? 0.85 : 0.0);
        MugImage.Opacity = isAwake ? 1.0 : 0.50;
        MugFrame.BorderBrush = mode == 2
            ? new SolidColorBrush(MediaColor.FromArgb(165, 255, 212, 62))
            : mode == 1
                ? new SolidColorBrush(MediaColor.FromArgb(120, 255, 173, 56))
                : new SolidColorBrush(MediaColor.FromArgb(30, 255, 255, 255));

        MugButton.IsEnabled = !isBusy;
        ModeOffButton.IsEnabled = !isBusy;
        ModeKernelButton.IsEnabled = !isBusy;
        ModeScreenButton.IsEnabled = !isBusy;
        ModeTrack.Opacity = isBusy ? 0.65 : 1.0;

        TaskbarToggleButton.Description = mode == 0
            ? "Kernel Awake"
            : (mode == 1 ? "Kernel + Screen" : "Allow Sleep");
        TaskbarToggleButton.IsEnabled = !isBusy;

        if (mode == 2)
        {
            ModeThumb.Background = new LinearGradientBrush(
                MediaColor.FromRgb(255, 214, 64),
                MediaColor.FromRgb(255, 165, 34),
                0
            );
        }
        else if (mode == 1)
        {
            ModeThumb.Background = new LinearGradientBrush(
                MediaColor.FromRgb(255, 171, 46),
                MediaColor.FromRgb(245, 107, 15),
                0
            );
        }
        else
        {
            ModeThumb.Background = new SolidColorBrush(MediaColor.FromArgb(40, 255, 255, 255));
        }

        double targetX = mode * 85.0;
        var anim = new DoubleAnimation(targetX, TimeSpan.FromMilliseconds(220))
        {
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
        };
        ModeThumbTransform.BeginAnimation(TranslateTransform.XProperty, anim);

        var darkInk = new SolidColorBrush(MediaColor.FromRgb(20, 15, 8));
        var activeWhite = new SolidColorBrush(MediaColor.FromRgb(255, 255, 255));
        var muted = new SolidColorBrush(MediaColor.FromArgb(155, 255, 255, 255));

        ModeOffLabel.Foreground = mode == 0 ? activeWhite : muted;
        ModeOffLabel.FontWeight = mode == 0 ? FontWeights.SemiBold : FontWeights.Medium;

        ModeKernelLabel.Foreground = mode == 1 ? darkInk : muted;
        ModeKernelLabel.FontWeight = mode == 1 ? FontWeights.SemiBold : FontWeights.Medium;

        ModeScreenLabel.Foreground = mode == 2 ? darkInk : muted;
        ModeScreenLabel.FontWeight = mode == 2 ? FontWeights.SemiBold : FontWeights.Medium;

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

    private void MugButton_Click(object sender, RoutedEventArgs e)
    {
        _onCycleMode();
    }

    private void ModeOffButton_Click(object sender, RoutedEventArgs e)
    {
        _onSelectMode(0);
    }

    private void ModeKernelButton_Click(object sender, RoutedEventArgs e)
    {
        _onSelectMode(1);
    }

    private void ModeScreenButton_Click(object sender, RoutedEventArgs e)
    {
        _onSelectMode(2);
    }

    private void TaskbarToggleButton_Click(object? sender, EventArgs e)
    {
        _onCycleMode();
    }
}
