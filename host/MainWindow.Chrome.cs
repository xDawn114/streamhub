using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Shell;

namespace StreamHub.Host;

public partial class MainWindow
{
    private void ChromeSource_Initialized(object? sender, EventArgs args)
    {
        HwndSource.FromHwnd(new WindowInteropHelper(this).Handle)?.AddHook(ChromeMessage);
        SizeChanged += (_, _) => UpdateMaximizedLayout();
        DpiChanged += (_, _) => UpdateMaximizedLayout();
        UpdateMaximizedLayout();
        UpdateWindowCorners();
    }

    private nint ChromeMessage(nint hwnd, int message, nint wParam, nint lParam, ref bool handled)
    {
        // WPF skips LocationChanged when moving a maximized window between monitors.
        const int wmMove = 0x0003, wmSettingChange = 0x001A, wmDisplayChange = 0x007E;
        if (message is wmMove or wmSettingChange or wmDisplayChange) UpdateMaximizedLayout();
        return 0;
    }

    private void UpdateMaximizedLayout()
    {
        if (WindowState != WindowState.Maximized || PresentationSource.FromVisual(this) is not HwndSource source) return;
        var work = System.Windows.Forms.Screen.FromHandle(source.Handle).WorkingArea;
        FitMaximizedSurface(RenderSize, PointToScreen(default), work);
    }

    private void FitMaximizedSurface(System.Windows.Size client, System.Windows.Point origin, System.Drawing.Rectangle work)
    {
        // WindowChrome clips the maximized HWND to the monitor work area, but WPF still
        // lays out the entire client. Measure from the window, not the already inset grid.
        var dpi = VisualTreeHelper.GetDpi(this);
        WindowSurface.Margin = new Thickness(
            Math.Max(0, (work.Left - origin.X) / dpi.DpiScaleX),
            Math.Max(0, (work.Top - origin.Y) / dpi.DpiScaleY),
            Math.Max(0, client.Width - (work.Right - origin.X) / dpi.DpiScaleX),
            Math.Max(0, client.Height - (work.Bottom - origin.Y) / dpi.DpiScaleY));
    }

    private void ChromeSize_Changed(object sender, SizeChangedEventArgs args) => UpdateWindowCorners();

    private void UpdateWindowCorners()
    {
        if (WindowSurface is null) return;
        bool rounded = WindowState == WindowState.Normal;
        var chrome = WindowChrome.GetWindowChrome(this);
        const int radius = 8;
        if (chrome is not null) chrome.CornerRadius = new CornerRadius(rounded ? radius : 0);
        // The close-button hover reaches the top/right edge, then follows the
        // same client-surface corner as the restored window.
        WindowSurface.Clip = rounded ? new RectangleGeometry(
            new Rect(0, 0, WindowSurface.ActualWidth, WindowSurface.ActualHeight), radius, radius) : null;
        if (OperatingSystem.IsWindowsVersionAtLeast(10, 0, 22000))
        {
            int preference = rounded ? 2 : 1; // DWMWCP_ROUND / DWMWCP_DONOTROUND
            var handle = new WindowInteropHelper(this).Handle;
            if (handle != IntPtr.Zero) _ = DwmSetWindowAttribute(handle, 33, ref preference, sizeof(int));
        }
    }

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr window, int attribute, ref int value, int size);

    private void MinimizeWindow_Click(object sender, RoutedEventArgs args) => SystemCommands.MinimizeWindow(this);
    private void MaximizeWindow_Click(object sender, RoutedEventArgs args)
    {
        if (WindowState == WindowState.Maximized) SystemCommands.RestoreWindow(this);
        else SystemCommands.MaximizeWindow(this);
    }
    private void CloseWindow_Click(object sender, RoutedEventArgs args) => Close();
    private void ChromeState_Changed(object? sender, EventArgs args)
    {
        UpdateWindowCorners();
        if (MaximizeGlyph is null) return;
        bool maximized = WindowState == WindowState.Maximized;
        if (maximized) UpdateMaximizedLayout();
        else WindowSurface.Margin = default;
        MaximizeGlyph.Text = maximized ? "\uE923" : "\uE922";
        string label = maximized ? "还原窗口" : "最大化窗口";
        System.Windows.Automation.AutomationProperties.SetName(MaximizeWindowButton, label);
    }
}
