using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Documents;
using System.Windows.Media;
using Point = System.Windows.Point;
using Color = System.Windows.Media.Color;
using Pen = System.Windows.Media.Pen;
using Button = System.Windows.Controls.Button;
using ComboBox = System.Windows.Controls.ComboBox;
using TextBox = System.Windows.Controls.TextBox;
using RadioButton = System.Windows.Controls.RadioButton;
using CheckBox = System.Windows.Controls.CheckBox;

namespace StreamHub.Host;

internal sealed class AuroraReveal
{
    private const double Reach = 72;
    private readonly Dictionary<FrameworkElement, (AdornerLayer Layer, Rim Rim)> _active = new();
    private readonly List<FrameworkElement> _popups = [];
    internal long Updates { get; private set; }
    internal int Count => _active.Count;
    internal bool Contains(FrameworkElement target) => _active.ContainsKey(target);
    internal double Weight(FrameworkElement target) => _active.TryGetValue(target, out var item) ? item.Rim.Weight : 0;

    internal void PopupChanged(FrameworkElement popup, bool open)
    {
        _popups.Remove(popup);
        if (open) _popups.Add(popup);
        Clear();
    }

    internal void Move(FrameworkElement root, Point cursor)
    {
        var source = PresentationSource.FromVisual(root);
        if (source is null) { Clear(); return; }
        var popup = _popups.LastOrDefault(item => item.IsVisible && PresentationSource.FromVisual(item) != null);
        if (popup != null && source != PresentationSource.FromVisual(popup))
        { Clear(); return; }
        var retained = new HashSet<FrameworkElement>();
        var candidates = new List<(FrameworkElement Target, Rect Visible, Rect Frame, CornerRadius Corners, double Distance)>();
        var modal = LogicalTreeHelper.GetChildren(root).OfType<Grid>()
            .Where(grid => grid.IsVisible && MotionState.GetModal(grid)).OrderBy(System.Windows.Controls.Panel.GetZIndex).LastOrDefault();
        Visit(root, new Rect(root.RenderSize));
        var direct = candidates.Where(c => c.Target is not OpticalGlass && c.Visible.Contains(cursor))
            .OrderBy(c => c.Visible.Width * c.Visible.Height).FirstOrDefault().Target;
        foreach (var (target, visible, frame, corners, distance) in candidates)
        {
            bool hit = target == direct || direct == null && distance == 0;
            if (!hit && direct != null && IsCaption(direct) && !IsCaption(target)) continue;
            double weight = NearWeight(distance) * (target is OpticalGlass && !hit ? 0.46 : 1);
            if (AdornerLayer.GetAdornerLayer(target) is not { } layer) continue;
            if (!_active.TryGetValue(target, out var current) || current.Layer != layer)
            {
                if (_active.ContainsKey(target)) Remove(target);
                var rim = new Rim(target) { IsHitTestVisible = false };
                layer.Add(rim);
                _active[target] = current = (layer, rim);
            }
            retained.Add(target);
            Rect localClip = target == root ? visible : root.TransformToDescendant(target).TransformBounds(visible);
            if (current.Rim.Move(root.TranslatePoint(cursor, target), localClip, frame, corners, weight, hit)) Updates++;
        }
        foreach (var target in _active.Keys.Where(target => !retained.Contains(target)).ToArray()) Remove(target);

        void Visit(DependencyObject node, Rect clip)
        {
            if (node is AdornerLayer) return;
            if (node is FrameworkElement element)
            {
                if (!element.IsVisible || !element.IsEnabled || !element.IsHitTestVisible) return;
                Rect bounds = element == root ? new Rect(root.RenderSize) :
                    element.TransformToAncestor(root).TransformBounds(new Rect(element.RenderSize));
                if (element is ScrollContentPresenter || element.ClipToBounds) clip.Intersect(bounds);
                if (element.Clip is { } geometry)
                    clip.Intersect(element == root ? geometry.Bounds : element.TransformToAncestor(root).TransformBounds(geometry.Bounds));
                if (clip.IsEmpty) return;
                if (element is OpticalGlass { CornerRadius.TopLeft: > 0 } or Button or ComboBox or TextBox or PasswordBox or
                    CheckBox or Slider or TabItem or ListBoxItem or RadioButton or MenuItem or ComboBoxItem or
                    ToggleButton { TemplatedParent: Expander })
                {
                    var (frame, corners) = Shape(element);
                    if (!frame.IsEmpty)
                    {
                        var projected = element == root ? frame : element.TransformToAncestor(root).TransformBounds(frame);
                        var candidate = Rect.Intersect(projected, clip);
                        if (!candidate.IsEmpty && candidate.Width >= 6 && candidate.Height >= 6)
                        {
                            double dx = Math.Max(0, Math.Max(candidate.Left - cursor.X, cursor.X - candidate.Right));
                            double dy = Math.Max(0, Math.Max(candidate.Top - cursor.Y, cursor.Y - candidate.Bottom));
                            double distance = Math.Sqrt(dx * dx + dy * dy);
                            if (distance < Reach) candidates.Add((element, candidate, frame, corners, distance));
                        }
                    }
                }
            }
            if (node == root && modal != null) { Visit(modal, clip); return; }
            for (int i = 0; i < VisualTreeHelper.GetChildrenCount(node); i++) Visit(VisualTreeHelper.GetChild(node, i), clip);
        }
    }

    internal static double NearWeight(double distance)
    {
        double t = Math.Clamp(1 - distance / Reach, 0, 1);
        return t * t * (3 - 2 * t);
    }

    internal static (Rect Bounds, CornerRadius Corners) Shape(FrameworkElement element)
    {
        var control = element as System.Windows.Controls.Control;
        if (control is Slider)
        {
            if (control.Template?.FindName("PART_Track", control) is not Track { Thumb: { } thumb })
                return (Rect.Empty, default);
            return (thumb.TransformToAncestor(element).TransformBounds(new Rect(thumb.RenderSize)),
                new CornerRadius(Math.Min(thumb.ActualWidth, thumb.ActualHeight) / 2));
        }
        if (control is CheckBox && control.Template?.FindName("Track", control) is Border track)
            return (track.TransformToAncestor(element).TransformBounds(new Rect(track.RenderSize)), track.CornerRadius);
        var frame = element as Border ?? (control?.Template?.FindName("HoverFrame", control) as Border) ??
            (control?.Template?.FindName("HeaderFrame", control) as Border) ??
            (control?.Template?.FindName("Frame", control) as Border) ??
            (control?.Template?.FindName("InputFrame", control) as Border) ??
            (control?.Template?.FindName("TabFrame", control) as Border);
        return (new Rect(element.RenderSize), frame?.CornerRadius ?? new CornerRadius(IsCaption(element) ? 0 : 6));
    }

    private static bool IsCaption(FrameworkElement target) => target is Button &&
        VisualTreeHelper.GetParent(target) is FrameworkElement { Name: "CaptionButtons" };

    private void Remove(FrameworkElement target)
    {
        var entry = _active[target];
        entry.Layer.Remove(entry.Rim);
        _active.Remove(target);
    }

    internal void Clear()
    {
        foreach (var entry in _active.Values) entry.Layer.Remove(entry.Rim);
        _active.Clear();
    }

    private sealed class Rim(FrameworkElement element) : Adorner(element)
    {
        private Point _pointer = new(double.NaN, double.NaN);
        private double _weight;
        private bool _hit;
        private Rect _clip, _frame;
        private CornerRadius _corners;
        internal double Weight => _weight;
        internal bool Move(Point position, Rect clip, Rect frame, CornerRadius corners, double weight, bool hit)
        {
            if (_pointer == position && _weight == weight && _clip == clip && _hit == hit && _frame == frame && _corners == corners) return false;
            _pointer = position;
            _weight = weight;
            _clip = clip;
            _frame = frame;
            _corners = corners;
            _hit = hit;
            InvalidateVisual();
            return true;
        }

        protected override void OnRender(DrawingContext dc)
        {
            var bounds = _frame;
            if (bounds.Width <= 3 || bounds.Height <= 3) return;
            bool warm = element is Button { Tag: "close" } && _hit;
            bool primary = element is Button button && ReferenceEquals(button.Style, button.TryFindResource("Primary"));
            Color accent = warm ? Color.FromRgb(255, 181, 168) : primary ? Color.FromRgb(185, 239, 255) : Color.FromRgb(68, 157, 248);
            Color ice = Color.FromRgb(244, 251, 255);
            var edge = Glow(90, _weight, ice, 230, accent, 185);
            bounds.Inflate(-1, -1);
            var outline = Outline(bounds, _corners);
            dc.PushClip(new RectangleGeometry(_clip));
            if (_hit)
            {
                Color surface = primary || warm ? ice : accent;
                byte alpha = primary ? (byte)(element.IsMouseOver ? 9 : 4) : (byte)28;
                dc.DrawGeometry(Glow(54, _weight, surface, alpha, surface, (byte)(alpha / 2)), null, outline);
            }
            dc.DrawGeometry(null, new Pen(edge, IsCaption(element) ? 1 : 1.4), outline);
            dc.Pop();
        }

        private RadialGradientBrush Glow(double radius, double opacity, Color center, byte start, Color tint, byte mid)
        {
            var brush = new RadialGradientBrush
            {
                MappingMode = BrushMappingMode.Absolute, Center = _pointer, GradientOrigin = _pointer,
                RadiusX = radius, RadiusY = radius, Opacity = opacity
            };
            brush.GradientStops.Add(new GradientStop(Color.FromArgb(start, center.R, center.G, center.B), 0));
            brush.GradientStops.Add(new GradientStop(Color.FromArgb(mid, tint.R, tint.G, tint.B), 0.36));
            brush.GradientStops.Add(new GradientStop(Color.FromArgb(0, tint.R, tint.G, tint.B), 1));
            return brush;
        }

        private static Geometry Outline(Rect box, CornerRadius corners)
        {
            if (corners.TopLeft == corners.TopRight && corners.TopLeft == corners.BottomRight && corners.TopLeft == corners.BottomLeft)
                return new RectangleGeometry(box, Math.Max(0, corners.TopLeft - 1), Math.Max(0, corners.TopLeft - 1));
            var path = new StreamGeometry();
            using var context = path.Open();
            double Limit(double r) => Math.Min(Math.Max(0, r - 1), Math.Min(box.Width, box.Height) / 2);
            double tl = Limit(corners.TopLeft), tr = Limit(corners.TopRight);
            double br = Limit(corners.BottomRight), bl = Limit(corners.BottomLeft);
            context.BeginFigure(new Point(box.Left + tl, box.Top), true, true);
            context.LineTo(new Point(box.Right - tr, box.Top), true, false);
            Corner(new Point(box.Right, box.Top + tr), tr);
            context.LineTo(new Point(box.Right, box.Bottom - br), true, false);
            Corner(new Point(box.Right - br, box.Bottom), br);
            context.LineTo(new Point(box.Left + bl, box.Bottom), true, false);
            Corner(new Point(box.Left, box.Bottom - bl), bl);
            context.LineTo(new Point(box.Left, box.Top + tl), true, false);
            Corner(new Point(box.Left + tl, box.Top), tl);
            return path;

            void Corner(Point end, double radius)
            {
                if (radius > 0) context.ArcTo(end, new System.Windows.Size(radius, radius), 0, false, SweepDirection.Clockwise, true, false);
            }
        }
    }
}
