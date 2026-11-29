using System.IO;
using System.Windows;
using System.Windows.Input;
using System.Windows.Media;
using System.Globalization;
using Wpf = System.Windows.Controls;
using Button = System.Windows.Controls.Button;
using Color = System.Windows.Media.Color;
using Point = System.Windows.Point;
using SystemColors = System.Windows.SystemColors;

namespace StreamHub.Host;

public partial class MainWindow
{
    private static readonly string[] MistTokens = ["GlassFill", "GlassSidebar", "InsetSurface", "GlassHover"];
    private AuroraAppearance Optics => (_uiPreferences.Optics ?? new()).Normalize();

    private void OpticsDetails_VisibilityChanged(object sender, DependencyPropertyChangedEventArgs e)
    {
        if (IsLoaded) RefreshSettingsAutomation();
    }

    private void LoadOpticsControls()
    {
        bool loading = _loadingAppearance;
        _loadingAppearance = true;
        var value = Optics;
        OpticsEnabled.IsChecked = value.Enabled;
        OpticsFlow.SelectedIndex = value.Flow;
        OpticsReveal.IsChecked = value.Reveal;
        OpticsFrost.SelectedIndex = value.Heavy ? 1 : 0;
        OpticsPalette.ItemsSource = AuroraAppearance.Palettes;
        OpticsPalette.SelectedIndex = value.Palette;
        OpticsLocation.ItemsSource = AuroraAppearance.Locations;
        OpticsLocation.SelectedIndex = value.LocationIndex;
        OpticsShimmer.IsChecked = value.Shimmer;
        OpticsIntensity.Value = value.Intensity;
        OpticsStrength.Value = value.Strength;
        OpticsSpeed.Value = value.Speed;
        RefreshOpticsControls();
        _loadingAppearance = loading;
    }

    private void RefreshOpticsControls()
    {
        var value = Optics;
        OpticsPreview.Configure(value, ((SolidColorBrush)FindResource("Canvas")).Color);
        var swatches = value.Swatches;
        Swatch(OpticsPrimary, "主光晕", swatches.Primary);
        Swatch(OpticsSecondary, "辅光晕", swatches.Secondary);
        Swatch(OpticsHighlight, "闪烁高光", swatches.Highlight);
        AppMotion.SetRevealed(OpticsPanel, value.Enabled);

        static void Swatch(Button button, string name, uint rgb) => button.Content = new System.Windows.Controls.StackPanel
        {
            Orientation = System.Windows.Controls.Orientation.Horizontal,
            Children =
            {
                new System.Windows.Controls.Border { Width = 14, Height = 14, CornerRadius = new(3), Margin = new(0,0,8,0),
                    Background = new SolidColorBrush(AuroraAppearance.Rgb(rgb)) },
                new System.Windows.Controls.TextBlock { Text = name }
            }
        };
    }

    private void ApplyMist(ResourceDictionary dictionary, AuroraAppearance optics, bool reduced)
    {
        foreach (string token in MistTokens)
        {
            Resources.Remove(token);
            if (SystemParameters.HighContrast || dictionary[token] is not SolidColorBrush source) continue;
            Color color = source.Color;
            if (!optics.Enabled || reduced) color.A = 255;
            else if (!optics.Heavy) color.A = (byte)Math.Max(172, color.A - 30);
            if (color != source.Color) Resources[token] = new SolidColorBrush(color);
        }
    }

    private void Optics_Changed(object sender, RoutedEventArgs e)
    {
        if (_loadingAppearance || OpticsPreview is null) return;
        var optics = Optics;
        ChangeOptics(optics.SelectPalette(OpticsPalette.SelectedIndex < 0 ? optics.Palette : OpticsPalette.SelectedIndex) with
        { Enabled = OpticsEnabled.IsChecked == true, Flow = OpticsFlow.SelectedIndex,
            Reveal = OpticsReveal.IsChecked == true, Heavy = OpticsFrost.SelectedIndex == 1,
            Location = OpticsLocation.SelectedIndex >= 0 ?
                AuroraAppearance.LocationAt(OpticsLocation.SelectedIndex) : Optics.Location, Shimmer = OpticsShimmer.IsChecked == true,
            Intensity = OpticsIntensity.Value, Strength = OpticsStrength.Value, Speed = OpticsSpeed.Value });
    }

    private async void OpticsColor_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string index }) return;
        var value = Optics;
        var colors = value.Swatches;
        uint rgb = index == "0" ? colors.Primary : index == "1" ? colors.Secondary : colors.Highlight;
        AuroraAppearance Candidate(uint color) => value with { Palette = 4, Primary = index == "0" ? color : colors.Primary,
            Secondary = index == "1" ? color : colors.Secondary, Highlight = index == "2" ? color : colors.Highlight };
        var body = new Wpf.StackPanel();
        var preview = new AuroraAnchorPreview { Height = 70, IsHitTestVisible = false };
        var field = new AuroraColorField { Height = 132, Focusable = true, Margin = new(0, 10, 0, 6) };
        var hue = new Wpf.Slider { Minimum = 0, Maximum = 360, Height = 28, SmallChange = 2, LargeChange = 15 };
        var hex = new Wpf.TextBox { MaxLength = 7, Width = 124, HorizontalAlignment = System.Windows.HorizontalAlignment.Left };
        System.Windows.Automation.AutomationProperties.SetName(field, "饱和度与亮度");
        System.Windows.Automation.AutomationProperties.SetName(hue, "色相");
        System.Windows.Automation.AutomationProperties.SetName(hex, "十六进制颜色");
        var error = new Wpf.TextBlock { Visibility = Visibility.Collapsed, Text = "请输入六位十六进制颜色" };
        error.SetResourceReference(Wpf.TextBlock.ForegroundProperty, "DangerText");
        var swatches = new Wpf.WrapPanel { Margin = new(0, 4, 0, 8) };
        foreach (uint item in new uint[] { 0x529bff, 0x48d9bd, 0x9e83ff, 0xe983c2, 0xebb66c, 0x599dd1 })
        {
            var chip = new Button { Content = new Wpf.Border { Width = 18, Height = 16, CornerRadius = new(3),
                Background = new SolidColorBrush(AuroraAppearance.Rgb(item)) }, Margin = new(0, 0, 5, 0), MinWidth = 38 };
            System.Windows.Automation.AutomationProperties.SetName(chip, $"#{item:X6}");
            chip.Click += (_, _) => SetRgb(item);
            swatches.Children.Add(chip);
        }
        foreach (var child in new FrameworkElement[] { preview, field, hue, swatches, hex, error }) body.Children.Add(child);
        bool syncing = false;
        field.Changed += (_, _) => FromField();
        hue.ValueChanged += (_, _) => { field.Hue = hue.Value; field.InvalidateVisual(); FromField(); };
        hex.TextChanged += (_, _) =>
        {
            if (syncing) return;
            if (TryHex(out uint color)) SetRgb(color, rewriteHex: false);
            else error.Visibility = Visibility.Visible;
        };
        SetRgb(rgb);
        try
        {
            if (await ShowGlassDialogAsync("自定义极光颜色", body, "应用", valid: () => TryHex(out _)))
                ChangeOptics(Candidate(rgb));
        }
        finally { Aurora.Configure(Optics); LoadOpticsControls(); }

        bool TryHex(out uint color)
        {
            var text = hex.Text.Trim().TrimStart('#');
            color = 0;
            return text.Length == 6 && uint.TryParse(text, NumberStyles.HexNumber, CultureInfo.InvariantCulture, out color);
        }
        void SetRgb(uint color, bool rewriteHex = true)
        {
            syncing = true;
            field.SetColor(color);
            hue.Value = field.Hue;
            if (rewriteHex) hex.Text = $"#{color:X6}";
            syncing = false;
            Preview(color);
        }
        void FromField()
        {
            if (syncing) return;
            syncing = true;
            hex.Text = $"#{field.Rgb:X6}";
            syncing = false;
            Preview(field.Rgb);
        }
        void Preview(uint color)
        {
            rgb = color;
            error.Visibility = Visibility.Collapsed;
            var draft = Candidate(color);
            preview.Configure(draft, ((SolidColorBrush)FindResource("Canvas")).Color);
            Aurora.Configure(draft);
        }
    }

    private void OpticsAnchor_Changed(object? sender, EventArgs e)
    {
        if (_loadingAppearance) return;
        Point point = OpticsPreview.Anchor;
        var next = Optics with { Location = 6, X = point.X, Y = point.Y };
        if (OpticsLocation.SelectedIndex != next.LocationIndex)
        {
            _loadingAppearance = true;
            OpticsLocation.SelectedIndex = next.LocationIndex;
            _loadingAppearance = false;
        }
        ChangeOptics(next, refreshControls: false);
    }

    private void OpticsReset_Click(object sender, RoutedEventArgs e)
    {
        ChangeOptics(new());
        LoadOpticsControls();
    }

    private bool _opticsPending;
    private readonly System.Windows.Threading.DispatcherTimer _opticsSave = new() { Interval = TimeSpan.FromMilliseconds(350) };

    private void ChangeOptics(AuroraAppearance value, bool refreshControls = true)
    {
        value = value.Normalize();
        if (value == Optics) return;
        var before = Optics;
        _uiPreferences = _uiPreferences with { Optics = value };
        if (before.Enabled != value.Enabled || before.Heavy != value.Heavy) ApplyDesktopTheme();
        else Aurora.Configure(value);
        if (refreshControls) RefreshOpticsControls();
        if (!_opticsPending) _opticsSave.Tick += OpticsSave_Tick;
        _opticsPending = true;
        _opticsSave.Stop();
        _opticsSave.Start();
    }

    private void OpticsSave_Tick(object? sender, EventArgs e) => FlushOptics();

    private void FlushOptics()
    {
        if (!_opticsPending) return;
        _opticsPending = false;
        _opticsSave.Stop();
        _opticsSave.Tick -= OpticsSave_Tick;
        try { PersistUiPreferences(CaptureWindowGeometry(_uiPreferences)); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        { if (IsLoaded) ShowFeedback("外观设置未能保存", error: true); }
    }
}

public sealed class AuroraAnchorPreview : FrameworkElement
{
    private AuroraAppearance _value = new();
    private Color _basis = Color.FromRgb(21, 21, 23);
    public event EventHandler? AnchorChanged;
    internal Point Anchor { get; private set; } = new(0.2, 0.2);

    protected override System.Windows.Automation.Peers.AutomationPeer OnCreateAutomationPeer() =>
        new System.Windows.Automation.Peers.FrameworkElementAutomationPeer(this);

    internal void Configure(AuroraAppearance value, Color basis)
    {
        _value = value;
        _basis = basis;
        Anchor = value.Anchor;
        InvalidateVisual();
    }

    private void SetPoint(Point point)
    {
        Anchor = new(AuroraAppearance.Unit(point.X), AuroraAppearance.Unit(point.Y));
        _value = _value with { Location = 6, X = Anchor.X, Y = Anchor.Y };
        InvalidateVisual();
        AnchorChanged?.Invoke(this, EventArgs.Empty);
    }

    protected override void OnMouseLeftButtonDown(MouseButtonEventArgs e)
    {
        base.OnMouseLeftButtonDown(e);
        Focus();
        CaptureMouse();
        Move(e);
    }

    protected override void OnMouseMove(System.Windows.Input.MouseEventArgs e)
    {
        base.OnMouseMove(e);
        if (IsMouseCaptured && e.LeftButton == MouseButtonState.Pressed) Move(e);
    }

    protected override void OnMouseLeftButtonUp(MouseButtonEventArgs e) => ReleaseMouseCapture();
    private void Move(System.Windows.Input.MouseEventArgs e)
    {
        Point p = e.GetPosition(this);
        SetPoint(new((p.X - 9) / Math.Max(1, ActualWidth - 18), (p.Y - 9) / Math.Max(1, ActualHeight - 18)));
        e.Handled = true;
    }

    protected override void OnKeyDown(System.Windows.Input.KeyEventArgs e)
    {
        var delta = e.Key switch { Key.Left => new Vector(-0.05, 0), Key.Right => new Vector(0.05, 0),
            Key.Up => new Vector(0, -0.05), Key.Down => new Vector(0, 0.05), _ => new Vector() };
        if (delta.LengthSquared == 0) return;
        SetPoint(Anchor + delta);
        e.Handled = true;
    }

    protected override void OnRender(DrawingContext dc)
    {
        var colors = _value.Swatches;
        var bounds = new Rect(RenderSize);
        if (bounds.Width < 2 || bounds.Height < 2) return;
        bounds.Inflate(-0.5,-0.5);
        bool high = SystemParameters.HighContrast;
        if (!high)
        {
            dc.PushClip(new RectangleGeometry(bounds, 8, 8));
            dc.PushTransform(new ScaleTransform(ActualWidth / 320, ActualHeight / 180));
            AuroraBackdrop.DrawCurtains(dc, _basis, _value, 0, 0.9);
            dc.Pop(); dc.Pop();
        }
        var outline = IsKeyboardFocused ? TryFindResource("Focus") as System.Windows.Media.Brush ?? SystemColors.HighlightBrush :
            TryFindResource("GlassEdge") as System.Windows.Media.Brush ?? SystemColors.WindowTextBrush;
        dc.DrawRoundedRectangle(high ? SystemColors.WindowBrush : null,
            new System.Windows.Media.Pen(outline, IsKeyboardFocused ? 2 : 1), bounds, 8, 8);
        Dot(Anchor);
        if (_value.Location == 5) Dot(new(0.76,0.75));
        void Dot(Point p) => dc.DrawEllipse(high ? SystemColors.HighlightBrush : new SolidColorBrush(AuroraAppearance.Rgb(colors.Highlight)),
            new System.Windows.Media.Pen(high ? SystemColors.WindowTextBrush : System.Windows.Media.Brushes.White, 2),
            new Point(9 + p.X * Math.Max(0, ActualWidth - 18), 9 + p.Y * Math.Max(0, ActualHeight - 18)), 6, 6);
    }
}
