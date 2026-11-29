using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Effects;
using System.Windows.Threading;
using System.Runtime.InteropServices;
using Brush = System.Windows.Media.Brush;
using Color = System.Windows.Media.Color;
using Point = System.Windows.Point;

namespace StreamHub.Host;

public sealed class AuroraBackdrop : FrameworkElement
{
    public static readonly DependencyProperty AppearanceProperty = DependencyProperty.Register(
        nameof(Appearance), typeof(Brush), typeof(AuroraBackdrop),
        new FrameworkPropertyMetadata(null, FrameworkPropertyMetadataOptions.AffectsRender));
    private readonly DispatcherTimer _frames;
    private static readonly TimeSpan ActivityWindow = TimeSpan.FromSeconds(2.8);
    private long _lastActivity;
    private long _lastFrame;
    private readonly DrawingGroup _scene = new();
    private readonly DrawingVisual _clouds = new()
    {
        Effect = new BlurEffect { Radius = 9, RenderingBias = RenderingBias.Performance }
    };
    private static readonly Rect SampleBounds = new(0, 0, 320, 180);
    private static readonly TimeSpan PointerLifetime = TimeSpan.FromMilliseconds(520);
    private Point? _cursor;
    private Point _lightTarget, _lightPosition;
    private long _lastPointer;
    private double _lightOpacity;
    private bool _scrollPending, _trackingNonClient;
    private Window? _window;
    private bool _allowed;
    private double _phase;
    private double _breath;
    private AuroraAppearance _settings = new();
    private readonly AuroraReveal _reveal = new();
    private System.Windows.Interop.HwndSource? _powerSource;
    private nint _powerNotification;

    public AuroraBackdrop()
    {
        _frames = new DispatcherTimer(DispatcherPriority.Render, Dispatcher)
            { Interval = TimeSpan.FromSeconds(1d / 60) };
        _frames.Tick += (_, _) => Advance();
        Loaded += (_, _) => Attach(Window.GetWindow(this));
        Unloaded += (_, _) => Attach(null);
        IsVisibleChanged += (_, _) => UpdateFrames();
    }

    public Brush? Appearance { get => (Brush?)GetValue(AppearanceProperty); set => SetValue(AppearanceProperty, value); }
    internal bool IsAnimating => _frames.IsEnabled;
    internal long RenderedSteps { get; private set; }
    internal AuroraReveal Reveal => _reveal;
    internal bool CanReveal => _settings.Reveal && CanMove();

    internal void Configure(AuroraAppearance settings)
    {
        _settings = settings.Normalize();
        ResetPointerLight();
        _frames.Interval = TimeSpan.FromSeconds(_settings.Flow == 0 ? 1d / 30 : 1d / 60);
        _lastActivity = System.Diagnostics.Stopwatch.GetTimestamp();
        UpdateFrames();
        PaintScene();
        if (_window?.Content is FrameworkElement root) RefreshGlass(root);
    }

    private static void RefreshGlass(DependencyObject root)
    {
        if (root is OpticalGlass { SampleBackdrop: true } glass) glass.InvalidateVisual();
        for (int i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
            RefreshGlass(VisualTreeHelper.GetChild(root, i));
    }

    internal Brush? Sample(FrameworkElement glass, MainWindow window)
    {
        if (!_settings.Enabled || Appearance is not LinearGradientBrush || ActualWidth <= 0 || ActualHeight <= 0 ||
            !IsVisible || !IsLoaded || !glass.IsLoaded || PresentationSource.FromVisual(glass) is null) return null;
        if (window.FindName("OpticalBackdropSource") is not FrameworkElement source ||
            PresentationSource.FromVisual(source) is null || source.IsAncestorOf(glass)) return null;
        var size = new System.Windows.Size(glass.ActualWidth, glass.ActualHeight);
        if (size.Width <= 0 || size.Height <= 0) return null;
        var origin = source.PointFromScreen(glass.PointToScreen(new System.Windows.Point()));
        double radius = _settings.Heavy ? 36 : 18;
        double overscan = radius + 4;
        Rect bounds = new(size);
        bounds.Inflate(overscan, overscan);
        var behind = new VisualBrush(source)
        {
            AutoLayoutContent = false,
            ViewboxUnits = BrushMappingMode.Absolute,
            Viewbox = new Rect(origin.X - overscan, origin.Y - overscan, bounds.Width, bounds.Height),
            Stretch = Stretch.Fill
        };
        // Sample only the layer under overlays. The overscan keeps blur from clearing the edges.
        var optical = new DrawingVisual { Effect = new BlurEffect { Radius = radius, RenderingBias = RenderingBias.Performance } };
        using (var drawing = optical.RenderOpen())
        {
            drawing.DrawRectangle((Brush)window.FindResource("Canvas"), null, bounds);
            drawing.DrawRectangle(behind, null, bounds);
            for (DependencyObject node = glass; VisualTreeHelper.GetParent(node) is DependencyObject parent; node = parent)
                if (parent is Grid grid && MotionState.GetModal(grid))
                {
                    drawing.DrawRectangle(grid.Background, null, bounds);
                    break;
                }
        }
        return new VisualBrush(optical)
        {
            ViewboxUnits = BrushMappingMode.Absolute, Viewbox = new Rect(size), Stretch = Stretch.Fill,
            Opacity = 1
        };
    }

    internal void SetMotionAllowed(bool allowed)
    {
        if (_allowed == allowed) return;
        _allowed = allowed;
        if (allowed) _lastActivity = System.Diagnostics.Stopwatch.GetTimestamp();
        UpdateFrames();
    }

    private void Attach(Window? window)
    {
        if (_window is not null)
        {
            _window.Activated -= WindowChanged;
            _window.Deactivated -= WindowChanged;
            _window.StateChanged -= WindowChanged;
            _window.PreviewMouseMove -= PointerActivity;
            _window.MouseLeave -= PointerLeft;
            _window.PreviewKeyDown -= KeyActivity;
            _window.PreviewMouseDown -= ClickActivity;
            _window.PreviewMouseWheel -= WheelActivity;
            _window.RemoveHandler(ScrollViewer.ScrollChangedEvent, new ScrollChangedEventHandler(ScrollMoved));
            Microsoft.Win32.SystemEvents.PowerModeChanged -= PowerChanged;
            SystemParameters.StaticPropertyChanged -= SystemAppearanceChanged;
        }
        if (_powerNotification != 0) UnregisterPowerSettingNotification(_powerNotification);
        _powerNotification = 0;
        _powerSource?.RemoveHook(PowerMessage);
        _powerSource = null;
        _trackingNonClient = false;
        _cursor = null;
        ResetPointerLight();
        _reveal.Clear();
        _window = window;
        if (window is not null)
        {
            window.Activated += WindowChanged;
            window.Deactivated += WindowChanged;
            window.StateChanged += WindowChanged;
            window.PreviewMouseMove += PointerActivity;
            window.MouseLeave += PointerLeft;
            window.PreviewKeyDown += KeyActivity;
            window.PreviewMouseDown += ClickActivity;
            window.PreviewMouseWheel += WheelActivity;
            window.AddHandler(ScrollViewer.ScrollChangedEvent, new ScrollChangedEventHandler(ScrollMoved), true);
            Microsoft.Win32.SystemEvents.PowerModeChanged += PowerChanged;
            SystemParameters.StaticPropertyChanged += SystemAppearanceChanged;
            _powerSource = PresentationSource.FromVisual(window) as System.Windows.Interop.HwndSource;
            if (_powerSource is not null)
            {
                var setting = new Guid("e00958c0-c213-4ace-ac77-fecced2eeea5");
                _powerSource.AddHook(PowerMessage);
                _powerNotification = RegisterPowerSettingNotification(_powerSource.Handle, in setting, 0);
            }
        }
        UpdateFrames();
    }

    private void WindowChanged(object? sender, EventArgs e) => NoteActivity();
    private void PointerActivity(object sender, System.Windows.Input.MouseEventArgs e)
    {
        if (_window?.Content is FrameworkElement root) TrackPointer(root, e.GetPosition(root));
    }
    private void PointerLeft(object sender, System.Windows.Input.MouseEventArgs e) => CheckPointerExit();
    private void KeyActivity(object sender, System.Windows.Input.KeyEventArgs e) => NoteActivity();
    private void ClickActivity(object sender, System.Windows.Input.MouseButtonEventArgs e) => NoteActivity();
    private void WheelActivity(object sender, System.Windows.Input.MouseWheelEventArgs e) => NoteActivity();
    private void ScrollMoved(object sender, ScrollChangedEventArgs e)
    {
        if (_scrollPending || _cursor is null || !CanReveal) return;
        _scrollPending = true;
        Dispatcher.BeginInvoke(DispatcherPriority.Loaded, new Action(() =>
        {
            _scrollPending = false;
            if (CanReveal && _cursor is Point cursor && _window?.Content is FrameworkElement root)
                _reveal.Move(root, cursor);
        }));
    }
    private void PowerChanged(object sender, Microsoft.Win32.PowerModeChangedEventArgs e) =>
        Dispatcher.BeginInvoke(new Action(UpdateFrames));
    private void SystemAppearanceChanged(object? sender, System.ComponentModel.PropertyChangedEventArgs e) => UpdateFrames();
    private nint PowerMessage(nint hwnd, int message, nint wParam, nint lParam, ref bool handled)
    {
        if (message == 0x0218 && wParam == 0x8013) UpdateFrames();
        if (message == 0x00A0 && _window?.Content is FrameworkElement root)
        {
            if (!_trackingNonClient)
            {
                var tracking = new MouseTracking { Size = (uint)Marshal.SizeOf<MouseTracking>(), Flags = 0x12, Window = hwnd };
                _trackingNonClient = TrackMouseEvent(ref tracking);
            }
            TrackPointer(root, root.PointFromScreen(ScreenPoint(lParam)));
        }
        else if (message == 0x02A2)
        {
            _trackingNonClient = false;
            CheckPointerExit();
        }
        return 0;
    }

    internal static Point ScreenPoint(nint packed) => new(unchecked((short)(long)packed), unchecked((short)((long)packed >> 16)));

    private void TrackPointer(FrameworkElement root, Point point)
    {
        bool moved = _cursor != point;
        _cursor = point;
        if (CanReveal)
        {
            _reveal.Move(root, point);
            if (moved && root.ActualWidth > 0 && root.ActualHeight > 0)
            {
                _lightTarget = new(AuroraAppearance.Unit(point.X / root.ActualWidth) * 320,
                    AuroraAppearance.Unit(point.Y / root.ActualHeight) * 180);
                if (_lightOpacity == 0) _lightPosition = _lightTarget;
                _lastPointer = System.Diagnostics.Stopwatch.GetTimestamp();
            }
        }
        if (moved) NoteActivity();
    }

    private void CheckPointerExit()
    {
        if (_window is { } window && GetCursorPos(out var screen) && PresentationSource.FromVisual(window) != null &&
            new Rect(window.RenderSize).Contains(window.PointFromScreen(new Point(screen.X, screen.Y)))) return;
        _cursor = null;
        _reveal.Clear();
    }

    private void ResetPointerLight()
    {
        _lastPointer = 0;
        _lightOpacity = 0;
    }

    internal void NoteActivity()
    {
        _lastActivity = System.Diagnostics.Stopwatch.GetTimestamp();
        if (!_frames.IsEnabled || _window?.IsActive != true || _window.WindowState == WindowState.Minimized) UpdateFrames();
    }

    private bool CanMove() => _settings.Enabled && _allowed && IsVisible && AppMotion.IsEnabled(false) &&
        _window is { IsActive: true, IsVisible: true } window && window.WindowState != WindowState.Minimized && !BatterySaver();

    private void UpdateFrames()
    {
        bool canMove = CanMove();
        if (!canMove || !_settings.Reveal)
        {
            _cursor = null;
            _reveal.Clear();
            if (_lastPointer != 0 || _lightOpacity != 0)
            {
                ResetPointerLight();
                PaintScene();
            }
        }
        long now = System.Diagnostics.Stopwatch.GetTimestamp();
        if (canMove && Appearance is LinearGradientBrush && (FieldMotion(now) > 0 || PointerMotion(now) > 0))
        {
            if (!_frames.IsEnabled) _lastFrame = System.Diagnostics.Stopwatch.GetTimestamp();
            _frames.Start();
        }
        else
            _frames.Stop();
    }

    private double FieldMotion(long now) => _settings.Flow switch
    {
        0 => 1,
        1 => Math.Max(0, 1 - System.Diagnostics.Stopwatch.GetElapsedTime(_lastActivity, now) / ActivityWindow),
        _ => 0
    };

    private double PointerMotion(long now) => _lastPointer == 0 ? 0 : Math.Max(0,
        1 - System.Diagnostics.Stopwatch.GetElapsedTime(_lastPointer, now) / PointerLifetime);

    private void Advance()
    {
        long now = System.Diagnostics.Stopwatch.GetTimestamp();
        double remaining = FieldMotion(now), trail = PointerMotion(now);
        if (!CanMove() || remaining == 0 && trail == 0 && _lightOpacity == 0) { UpdateFrames(); return; }
        double seconds = Math.Min(0.05, System.Diagnostics.Stopwatch.GetElapsedTime(_lastFrame, now).TotalSeconds);
        _lastFrame = now;
        _lightOpacity = trail * trail * (3 - 2 * trail);
        _lightPosition += (_lightTarget - _lightPosition) * (1 - Math.Exp(-seconds * 23));
        double travel = seconds * MotionEnvelope(remaining);
        _phase = (_phase + travel * PhaseRate(_settings.Speed)) % Math.Tau;
        _breath = (_breath + travel * (0.5 + _settings.Speed * 2)) % Math.Tau;
        RenderedSteps++;
        PaintScene();
        if (remaining == 0 && trail == 0) _frames.Stop();
    }

    internal static double PhaseRate(double speed) => 0.30 + 1.30 * speed;
    internal static double MotionEnvelope(double t) => t * t * (3 - 2 * t);

    [StructLayout(LayoutKind.Sequential)]
    private struct PowerStatus
    {
        public byte AcLine, BatteryFlag, BatteryPercent, Saver;
        public uint Lifetime, FullLifetime;
    }

    [DllImport("kernel32.dll")]
    private static extern bool GetSystemPowerStatus(out PowerStatus status);

    [DllImport("user32.dll")]
    private static extern nint RegisterPowerSettingNotification(nint recipient, in Guid setting, uint flags);
    [DllImport("user32.dll")]
    private static extern bool UnregisterPowerSettingNotification(nint registration);

    [StructLayout(LayoutKind.Sequential)]
    private struct MouseTracking { public uint Size, Flags; public nint Window; public uint HoverTime; }

    [StructLayout(LayoutKind.Sequential)]
    private struct ScreenPosition { public int X, Y; }

    [DllImport("user32.dll")]
    private static extern bool TrackMouseEvent(ref MouseTracking tracking);
    [DllImport("user32.dll")]
    private static extern bool GetCursorPos(out ScreenPosition point);

    private static bool BatterySaver() => GetSystemPowerStatus(out var status) && status.Saver != 0;

    protected override void OnPropertyChanged(DependencyPropertyChangedEventArgs e)
    {
        base.OnPropertyChanged(e);
        if (e.Property == AppearanceProperty && _frames is not null)
        {
            PaintScene();
            UpdateFrames();
        }
    }

    protected override void OnRender(DrawingContext context)
    {
        if (Appearance is not LinearGradientBrush || RenderSize.Width <= 0 || RenderSize.Height <= 0) return;
        context.PushTransform(new ScaleTransform(RenderSize.Width / 320, RenderSize.Height / 180));
        context.DrawDrawing(_scene);
        context.Pop();
    }

    private void PaintScene()
    {
        using var drawing = _scene.Open();
        if (Appearance is not LinearGradientBrush { GradientStops.Count: >= 4 } palette) return;
        Color basis = palette.GradientStops[0].Color;
        Rect bleed = SampleBounds;
        bleed.Inflate(20, 20);
        using (var clouds = _clouds.RenderOpen())
            DrawField(clouds, bleed, basis, _settings, _phase, _breath);
        drawing.DrawRectangle(new VisualBrush(_clouds)
        {
            ViewboxUnits = BrushMappingMode.Absolute, Viewbox = SampleBounds, Stretch = Stretch.Fill
        }, null, SampleBounds);
        if (_lightOpacity > 0)
        {
            var colors = _settings.Swatches;
            Color tint = AuroraAppearance.Mist(AuroraAppearance.Rgb(colors.Secondary),
                colors.Primary, 0.27);
            var bounded = AuroraAppearance.FieldTint(basis, (uint)(tint.R << 16 | tint.G << 8 | tint.B));
            DrawCloud(drawing, SampleBounds, bounded, (basis.R > 127 ? 0.24 : 0.44) * _lightOpacity, _lightPosition, 119, 77);
        }
    }

    internal static void DrawCurtains(DrawingContext drawing, Color basis, AuroraAppearance settings, double phase, double breath) =>
        DrawField(drawing, SampleBounds, basis, settings, phase, breath);

    private static void DrawField(DrawingContext drawing, Rect coverage, Color basis, AuroraAppearance settings, double phase, double breath)
    {
        drawing.DrawRectangle(new SolidColorBrush(basis), null, coverage);
        if (!settings.Enabled) return;
        var colors = settings.Swatches;
        bool light = basis.R > 127;
        double S(double offset, double harmonic = 1) => Math.Sin(phase * harmonic + offset);
        double gain = settings.Intensity;
        Cloud(colors.Primary, gain * (light ? 0.70 : 0.96) * (0.85 + 0.15 * S(0.6)),
            new(109 + 60 * S(0.35) + 13 * S(1.6, 2), 121 + 27 * S(1.1)),
            192 + 23 * S(0.4), 103 + 12 * S(2, 2), -16 + 14 * S(0.9));
        Cloud(colors.Secondary, gain * (light ? 0.61 : 0.88) * (0.84 + 0.16 * S(2.65)),
            new(223 + 54 * S(2.8) + 14 * S(0.2, 2), 67 + 31 * S(2.1)),
            178 + 27 * S(3), 103 + 13 * S(4, 2), 18 + 17 * S(2.2));
        Cloud(colors.Highlight, gain * (light ? 0.63 : 0.92) * (0.85 + 0.15 * S(4.7)),
            new(225 + 67 * S(4.4), 139 + 22 * S(5.3) + 11 * S(0.2, 2)),
            180 + 20 * S(5), 102 + 12 * S(3.5, 2), -9 + 21 * S(4.2));
        if (settings.Shimmer && settings.Strength > 0)
        {
            var anchor = settings.Anchor;
            double glow = settings.Strength * (light ? 0.18 : 0.31) * (0.8 + 0.2 * Math.Sin(breath));
            Cloud(colors.Highlight, glow, new(anchor.X * 320, anchor.Y * 180), 135, 88);
            if (settings.Location == 5) Cloud(colors.Highlight, glow, new(243, 135), 135, 88);
        }

        void Cloud(uint rgb, double alpha, Point center, double rx, double ry, double angle = 0) =>
            DrawCloud(drawing, coverage, AuroraAppearance.FieldTint(basis, rgb), alpha, center, rx, ry, angle);
    }

    private static void DrawCloud(DrawingContext drawing, Rect coverage, Color color, double opacity, Point center, double rx, double ry, double angle = 0)
    {
        var field = new RadialGradientBrush
        {
            MappingMode = BrushMappingMode.Absolute, Center = center, GradientOrigin = center,
            RadiusX = rx, RadiusY = ry, Transform = new RotateTransform(angle, center.X, center.Y)
        };
        Stop(0, 1); Stop(0.22, 0.89); Stop(0.42, 0.64); Stop(0.62, 0.34);
        Stop(0.78, 0.13); Stop(0.91, 0.026); Stop(1, 0);
        field.Freeze();
        drawing.DrawRectangle(field, null, coverage);
        void Stop(double at, double alpha) => field.GradientStops.Add(new GradientStop(
            Color.FromArgb((byte)Math.Round(255 * opacity * alpha), color.R, color.G, color.B), at));
    }
}

public sealed class OpticalGlass : Border
{
    private static readonly Brush LightSheen = Sheen(25);
    private static readonly Brush DarkSheen = Sheen(8);

    public static readonly DependencyProperty SampleBackdropProperty = DependencyProperty.Register(
        nameof(SampleBackdrop), typeof(bool), typeof(OpticalGlass),
        new FrameworkPropertyMetadata(false, FrameworkPropertyMetadataOptions.AffectsRender));
    public bool SampleBackdrop { get => (bool)GetValue(SampleBackdropProperty); set => SetValue(SampleBackdropProperty, value); }

    protected override void OnPreviewMouseMove(System.Windows.Input.MouseEventArgs e)
    {
        base.OnPreviewMouseMove(e);
        if (SampleBackdrop && PresentationSource.FromVisual(this)?.RootVisual !=
            PresentationSource.FromVisual(System.Windows.Application.Current?.MainWindow)?.RootVisual &&
            System.Windows.Application.Current?.MainWindow is MainWindow window &&
            window.FindName("Aurora") is AuroraBackdrop { CanReveal: true } aurora)
        {
            aurora.NoteActivity();
            aurora.Reveal.Move(this, e.GetPosition(this));
        }
    }

    protected override void OnMouseLeave(System.Windows.Input.MouseEventArgs e)
    {
        base.OnMouseLeave(e);
        if (SampleBackdrop && PresentationSource.FromVisual(this)?.RootVisual !=
            PresentationSource.FromVisual(System.Windows.Application.Current?.MainWindow)?.RootVisual &&
            System.Windows.Application.Current?.MainWindow is MainWindow window &&
            window.FindName("Aurora") is AuroraBackdrop aurora) aurora.Reveal.Clear();
    }

    protected override void OnRender(DrawingContext dc)
    {
        bool glass = Background is SolidColorBrush { Color.A: < 255 } && AppMotion.IsEnabled(ScrollActivity.GetReduceMotion(this));
        double radius = CornerRadius.TopLeft;
        var bounds = new Rect(RenderSize);
        if (glass && SampleBackdrop && (Window.GetWindow(this) ?? System.Windows.Application.Current?.MainWindow) is MainWindow window &&
            window.FindName("Aurora") is AuroraBackdrop aurora && aurora.Sample(this, window) is { } sample)
            dc.DrawRoundedRectangle(sample, null, bounds, radius, radius);
        base.OnRender(dc);
        if (!glass || bounds.Width < 4 || bounds.Height < 4) return;
        var fill = (SolidColorBrush)Background;
        dc.DrawRoundedRectangle(fill.Color.R > 127 ? LightSheen : DarkSheen, null, bounds, radius, radius);
    }

    private static Brush Sheen(byte alpha)
    {
        var brush = new LinearGradientBrush(Color.FromArgb(alpha, 236, 250, 255), Color.FromArgb(0, 236, 250, 255), 90);
        brush.GradientStops[1].Offset = 0.75;
        brush.Freeze();
        return brush;
    }
}

public sealed class AuroraViewport : Border
{
    protected override void OnRender(DrawingContext dc)
    {
        // Keep the canvas resource available to consumers; the parent paints it once.
        if (Window.GetWindow(this) is not MainWindow) base.OnRender(dc);
    }
}
