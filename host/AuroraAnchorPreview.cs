using System.Windows;
using System.Windows.Input;
using System.Windows.Media;
using Color = System.Windows.Media.Color;
using Point = System.Windows.Point;
using SystemColors = System.Windows.SystemColors;

namespace StreamHub.Host;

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
