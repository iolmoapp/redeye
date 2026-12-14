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
    private bool _forceClosing;
    private bool _isAwake;

    public MainWindow(Action onToggle, bool initialAwake)
    {
        InitializeComponent();
        _onToggle = onToggle;
        UpdateState(initialAwake, false, null);
    }

    public void UpdateState(bool isAwake, bool isBusy, string? error)
    {
        _isAwake = isAwake;

        StatusText.Text = isAwake ? "Staying Awake" : "Sleep Enabled";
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

        ToggleTrack.IsEnabled = !isBusy;
        ToggleTrack.Opacity = isBusy ? 0.65 : 1.0;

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

        var anim = new DoubleAnimation(isAwake ? 54 : 4, TimeSpan.FromMilliseconds(220))
        {
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
        };
        ToggleThumb.BeginAnimation(Canvas.LeftProperty, anim);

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

    private void Window_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton == MouseButton.Left)
        {
            DragMove();
        }
    }

    private void CloseButton_Click(object sender, RoutedEventArgs e)
    {
        Hide();
    }

    private void ToggleTarget_Click(object sender, MouseButtonEventArgs e)
    {
        e.Handled = true;
        _onToggle();
    }
}
