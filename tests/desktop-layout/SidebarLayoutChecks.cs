using System.IO;
using System.Reflection;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Media;
using StreamHub.Host;
using StreamHub.Host.Runtime;
using Rectangle = System.Drawing.Rectangle;

internal static class SidebarLayoutChecks
{
    public static void Run()
    {
        var runtime = new RuntimeClient((_, _) => throw new InvalidOperationException("Unexpected runtime call"));
        var window = new MainWindow(runtime, Path.Combine(AppContext.BaseDirectory, "sidebar-test.json"));
        window.Resources.MergedDictionaries[0] = new ResourceDictionary
            { Source = new Uri("/InPalm;component/Theme.Dark.xaml", UriKind.Relative) };
        var surface = (Grid)window.Content;
        var pages = (TabControl)window.FindName("Pages");
        var settings = (RadioButton)window.FindName("SettingsNavigation");
        const BindingFlags flags = BindingFlags.Instance | BindingFlags.NonPublic;
        var fit = typeof(MainWindow).GetMethod("FitMaximizedSurface", flags)!
            .CreateDelegate<Action<Size, Point, Rectangle>>(window);
        var stateChanged = typeof(Window).GetMethod("OnStateChanged", flags)!.CreateDelegate<Action<EventArgs>>(window);

        Check("FilesPage", 1, new(0, 0, 940, 660));
        Check("FilesPage", 1.5, new(0, 0, 2560, 1600), new(0, 0, 2560, 1528));
        Check("FilesPage", 1.5, new(-12, -12, 2584, 1624), new(0, 0, 2560, 1528));
        Check("FilesPage", 1.5, new(-2572, -12, 2584, 1624), new(-2560, 0, 2560, 1600));
        Check("FilesPage", 1.5, new(120, 96, 1620, 1140));
        Check("HomePage", 1.25, new(-1930, -250, 1940, 1220), new(-1860, -240, 1860, 1200));
        Check("SettingsPage", 2, new(0, 0, 3840, 2160), new(0, 96, 3840, 2064));
        Check("FilesPage", 1.5, new(0, 0, 1920, 1008), new(0, 0, 1920, 1008));
        Check("FilesPage", 1.25, new(0, 0, 1366, 825), new(0, 0, 1366, 708));
        Check("FilesPage", 1, new(0, 0, 1080, 760));
        if (new WindowInteropHelper(window).Handle != IntPtr.Zero || window.IsLoaded)
            throw new InvalidOperationException("Sidebar checks must not show a window");
        window.DisposeWindow();

        void Check(string page, double scale, Rectangle client, Rectangle? work = null)
        {
            // Supply the native geometry and state notification without creating an HWND.
            var dpi = new DpiScale(scale, scale);
            VisualTreeHelper.SetRootDpi(window, dpi);
            VisualTreeHelper.SetRootDpi(surface, dpi);
            var tab = (TabItem)window.FindName(page);
            pages.SelectedItem = tab;
            var state = work.HasValue ? WindowState.Maximized : WindowState.Normal;
            if (window.WindowState != state)
            {
                window.WindowState = state;
                stateChanged(EventArgs.Empty);
            }
            var size = new Size(client.Width / scale, client.Height / scale);
            if (work is { } area) fit(size, new Point(client.X, client.Y), area);
            surface.Measure(size);
            surface.Arrange(new Rect(size));
            surface.UpdateLayout();

            var visible = work.HasValue ? Rectangle.Intersect(client, work.Value) : client;
            var offset = VisualTreeHelper.GetOffset(surface);
            var x = client.X + offset.X * scale;
            var y = client.Y + offset.Y * scale;
            var center = settings.TranslatePoint(new Point(settings.ActualWidth / 2, settings.ActualHeight / 2), surface);
            var hit = VisualTreeHelper.HitTest(surface, center)?.VisualHit;
            var bottom = y + (center.Y + settings.ActualHeight / 2) * scale;
            string label = $"{page} {state} {scale:P0} client={client} visible={visible} settings bottom={bottom:F1}";
            if (!surface.IsAncestorOf((FrameworkElement)tab.Content) ||
                (work.HasValue ? surface.Clip is not null : surface.Clip is not RectangleGeometry { RadiusX: 8, RadiusY: 8 }))
                throw new InvalidOperationException($"Wrong page or window clip: {label}");
            if (Math.Abs(x - visible.Left) > .5 || Math.Abs(y - visible.Top) > .5 ||
                Math.Abs(x + surface.ActualWidth * scale - visible.Right) > .5 ||
                Math.Abs(y + surface.ActualHeight * scale - visible.Bottom) > .5)
                throw new InvalidOperationException($"Surface outside work area: {label}");
            if (Math.Abs(visible.Bottom - bottom - settings.Margin.Bottom * scale) > .5 ||
                settings.ActualHeight < 44 || settings.Visibility != Visibility.Visible ||
                !settings.IsEnabled || !settings.IsHitTestVisible ||
                hit is null || (hit != settings && !settings.IsAncestorOf(hit)))
                throw new InvalidOperationException($"Settings not reachable at bottom: {label}");
            Console.WriteLine("PASS " + label);
        }
    }
}
