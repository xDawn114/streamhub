using System.Windows;
using System.Windows.Input;
using System.Windows.Media;
using Color = System.Windows.Media.Color;
using Point = System.Windows.Point;
using Pen = System.Windows.Media.Pen;
using Brushes = System.Windows.Media.Brushes;

namespace StreamHub.Host;

internal sealed class AuroraColorField : FrameworkElement
{
    internal event EventHandler? Changed;
    internal double Hue { get; set; }
    private double _saturation, _value;
    internal uint Rgb { get { Color c = Hsv(Hue, _saturation, _value); return (uint)(c.R << 16 | c.G << 8 | c.B); } }

    internal void SetColor(uint rgb)
    {
        var color = System.Drawing.Color.FromArgb(unchecked((int)(0xff000000 | rgb)));
        Hue = color.GetHue();
        _value = Math.Max(color.R, Math.Max(color.G, color.B)) / 255d;
        _saturation = _value == 0 ? 0 : 1 - Math.Min(color.R, Math.Min(color.G, color.B)) / (255 * _value);
        InvalidateVisual();
    }

    protected override void OnMouseLeftButtonDown(MouseButtonEventArgs e) { Focus(); CaptureMouse(); Move(e.GetPosition(this)); e.Handled = true; }
    protected override void OnMouseLeftButtonUp(MouseButtonEventArgs e) => ReleaseMouseCapture();
    protected override void OnMouseMove(System.Windows.Input.MouseEventArgs e)
    { if (IsMouseCaptured && e.LeftButton == MouseButtonState.Pressed) Move(e.GetPosition(this)); }
    protected override void OnKeyDown(System.Windows.Input.KeyEventArgs e)
    {
        var (x, y) = e.Key switch { Key.Left => (-.04, 0d), Key.Right => (.04, 0d), Key.Up => (0d, -.04), Key.Down => (0d, .04), _ => (0d, 0d) };
        if (x == 0 && y == 0) return;
        Move(new((_saturation + x) * ActualWidth, (1 - _value + y) * ActualHeight));
        e.Handled = true;
    }
    private void Move(Point point)
    {
        _saturation = Math.Clamp(point.X / Math.Max(1, ActualWidth), 0, 1);
        _value = 1 - Math.Clamp(point.Y / Math.Max(1, ActualHeight), 0, 1);
        InvalidateVisual();
        Changed?.Invoke(this, EventArgs.Empty);
    }
    protected override void OnRender(DrawingContext dc)
    {
        Rect area = new(RenderSize);
        dc.PushClip(new RectangleGeometry(area, 8, 8));
        dc.DrawRectangle(new LinearGradientBrush(Colors.White, Hsv(Hue, 1, 1), 0), null, area);
        dc.DrawRectangle(new LinearGradientBrush(Colors.Transparent, Colors.Black, 90), null, area);
        var center = new Point(5 + _saturation * Math.Max(0, ActualWidth - 10), 5 + (1 - _value) * Math.Max(0, ActualHeight - 10));
        dc.DrawEllipse(null, new Pen(Brushes.Black, 4), center, 5, 5);
        dc.DrawEllipse(null, new Pen(Brushes.White, 2), center, 5, 5);
        dc.Pop();
    }
    private static Color Hsv(double hue, double saturation, double value)
    {
        double c = value * saturation, h = hue % 360 / 60, x = c * (1 - Math.Abs(h % 2 - 1));
        var (r, g, b) = (int)h switch { 0 => (c, x, 0d), 1 => (x, c, 0d), 2 => (0d, c, x),
            3 => (0d, x, c), 4 => (x, 0d, c), _ => (c, 0d, x) };
        byte Channel(double n) => (byte)Math.Round((n + value - c) * 255);
        return Color.FromRgb(Channel(r), Channel(g), Channel(b));
    }
}
