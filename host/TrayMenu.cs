using System.ComponentModel;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Windows.Forms;
using ResourceDictionary = System.Windows.ResourceDictionary;
using SolidColorBrush = System.Windows.Media.SolidColorBrush;

namespace StreamHub.Host;

internal sealed class TrayMenu : ContextMenuStrip
{
    private const string OpenLabel = "打开InPalm", ExitLabel = "完全退出…";

    public TrayMenu() => AccessibleName = "InPalm";

    protected override void OnOpening(CancelEventArgs e)
    {
        if (CurrentTheme() is { } theme) Renderer = new TrayRenderer(this, theme);
        else RenderMode = ToolStripRenderMode.System;
        UpdateMetrics();
        base.OnOpening(e);
    }

    private static ResourceDictionary? CurrentTheme()
    {
        if (SystemInformation.HighContrast || System.Windows.SystemParameters.HighContrast ||
            System.Windows.Application.Current is not { } app) return null;

        // --background leaves the window's initial light dictionary in place until Loaded.
        if (app.MainWindow is MainWindow { IsLoaded: false })
        {
            var (theme, _) = MainWindow.ReadNoticeAppearance();
            return MainWindow.ThemeDictionary(MainWindow.DesktopThemeResource(theme));
        }

        var resources = app.MainWindow?.Resources ?? app.Resources;
        if (resources.MergedDictionaries.Any(d =>
            d.Source?.OriginalString.EndsWith("Theme.HighContrast.xaml", StringComparison.OrdinalIgnoreCase) == true)) return null;
        return resources["Surface"] is SolidColorBrush ? resources : null;
    }

    // WinForms can keep the 96-DPI image column until the first monitor change.
    private int ExtraGutter
    {
        get
        {
            var padding = base.DefaultPadding;
            return Math.Max(0, LogicalToDeviceUnits(40) - Math.Max(padding.Left, padding.Right));
        }
    }

    protected override Padding DefaultPadding
    {
        get
        {
            var padding = base.DefaultPadding;
            if (RenderMode == ToolStripRenderMode.System) return padding;
            padding.Right += ExtraGutter;
            padding.Top = padding.Bottom = LogicalToDeviceUnits(4);
            return padding;
        }
    }

    protected override void OnItemAdded(ToolStripItemEventArgs e)
    {
        if (e.Item is { } item) SetSpacing(item);
        base.OnItemAdded(e);
    }

    protected override void RescaleConstantsForDpi(int deviceDpiOld, int deviceDpiNew)
    {
        base.RescaleConstantsForDpi(deviceDpiOld, deviceDpiNew);
        UpdateMetrics();
    }

    private void UpdateMetrics()
    {
        SuspendLayout();
        foreach (ToolStripItem item in Items) SetSpacing(item);
        ResumeLayout();
        UpdateCorners();
    }

    private void SetSpacing(ToolStripItem item)
    {
        if (RenderMode == ToolStripRenderMode.System)
        {
            item.ResetPadding();
            item.ResetMargin();
            return;
        }
        if (item is ToolStripMenuItem)
        {
            int y = LogicalToDeviceUnits(8);
            item.Padding = new Padding(0, y, ExtraGutter, y);
            if (item.Text == ExitLabel)
            {
                int gap = Items.Count > 1 && Items[^2] is not ToolStripSeparator ? LogicalToDeviceUnits(10) : 0;
                item.Margin = new Padding(0, gap, 0, 0);
            }
        }
        else if (item is ToolStripSeparator)
            item.Margin = new Padding(0, LogicalToDeviceUnits(2), 0, LogicalToDeviceUnits(2));
    }

    protected override void OnSizeChanged(EventArgs e)
    {
        base.OnSizeChanged(e);
        UpdateCorners();
    }

    private void UpdateCorners()
    {
        if (RenderMode != ToolStripRenderMode.Custom || ClientSize.Width < 2 || ClientSize.Height < 2)
        {
            Region = null;
            return;
        }
        using var path = Frame(0);
        Region = new Region(path);
    }

    private GraphicsPath Frame(float inset) => Rounded(new RectangleF(inset, inset,
        ClientSize.Width - 2 * inset, ClientSize.Height - 2 * inset), LogicalToDeviceUnits(12) - inset);

    private static GraphicsPath Rounded(RectangleF bounds, float radius)
    {
        float d = Math.Min(radius * 2, Math.Min(bounds.Width, bounds.Height));
        var path = new GraphicsPath();
        path.AddArc(bounds.Left, bounds.Top, d, d, 180, 90);
        path.AddArc(bounds.Right - d, bounds.Top, d, d, 270, 90);
        path.AddArc(bounds.Right - d, bounds.Bottom - d, d, d, 0, 90);
        path.AddArc(bounds.Left, bounds.Bottom - d, d, d, 90, 90);
        path.CloseFigure();
        return path;
    }

    private sealed class TrayRenderer(TrayMenu menu, ResourceDictionary theme) : ToolStripRenderer
    {
        private readonly Color _surface = Read(theme, "Surface"), _border = Read(theme, "BorderDefault");
        private readonly Color _text = Read(theme, "TextPrimary"), _disabled = Read(theme, "DisabledText");
        private readonly Color _selection = Read(theme, "NavigationSelected"), _accent = Read(theme, "NavigationText");
        private readonly Color _icon = Read(theme, "Muted"), _divider = Read(theme, "Divider");

        private static Color Read(ResourceDictionary theme, string key)
        {
            var color = ((SolidColorBrush)theme[key]).Color;
            return Color.FromArgb(color.R, color.G, color.B);
        }

        private static bool Highlighted(ToolStripItem item) => item.Enabled && (item.Selected || item.Pressed);

        protected override void OnRenderToolStripBackground(ToolStripRenderEventArgs e)
        {
            using var brush = new SolidBrush(_surface);
            e.Graphics.FillRectangle(brush, e.AffectedBounds);
            if (menu.Items.Count > 0 && menu.Items[^1] is { Text: ExitLabel, Available: true } exit && exit.Margin.Top > 0)
                DrawDivider(e.Graphics, 0, exit.Bounds.Top - exit.Margin.Top / 2);
        }

        protected override void OnRenderToolStripBorder(ToolStripRenderEventArgs e)
        {
            using var pen = new Pen(_border, menu.LogicalToDeviceUnits(1));
            using var path = menu.Frame(pen.Width / 2);
            var state = e.Graphics.Save();
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            e.Graphics.DrawPath(pen, path);
            e.Graphics.Restore(state);
        }

        protected override void OnRenderSeparator(ToolStripSeparatorRenderEventArgs e) =>
            DrawDivider(e.Graphics, e.Item.Bounds.Left, e.Item.Height / 2);

        private void DrawDivider(Graphics g, int left, int center)
        {
            int inset = menu.LogicalToDeviceUnits(14), thickness = menu.LogicalToDeviceUnits(1);
            using var brush = new SolidBrush(_divider);
            g.FillRectangle(brush, inset - left, center - thickness / 2, menu.Width - inset * 2, thickness);
        }

        protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs e)
        {
            var color = !e.Item.Enabled ? _disabled : Highlighted(e.Item) ? _accent : _text;
            var rect = e.TextRectangle;
            rect.X += e.Item.RightToLeft == RightToLeft.Yes ? -menu.ExtraGutter : menu.ExtraGutter;
            rect.Y = 0;
            rect.Height = e.Item.Height;
            // The base renderer forces SystemColors.GrayText on disabled items, even on a dark surface.
            TextRenderer.DrawText(e.Graphics, e.Text, e.TextFont, rect, color, e.TextFormat | TextFormatFlags.SingleLine);
        }

        protected override void OnRenderMenuItemBackground(ToolStripItemRenderEventArgs e)
        {
            var item = e.Item;
            var g = e.Graphics;
            var state = g.Save();
            using var surface = new SolidBrush(_surface);
            g.FillRectangle(surface, 0, 0, item.Width, item.Height);
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.PixelOffsetMode = PixelOffsetMode.Half;
            if (Highlighted(item))
            {
                var bounds = new Rectangle(Point.Empty, item.Size);
                bounds.Inflate(-menu.LogicalToDeviceUnits(5), -menu.LogicalToDeviceUnits(1));
                using var path = Rounded(bounds, menu.LogicalToDeviceUnits(8));
                using var fill = new SolidBrush(_selection);
                g.FillPath(fill, path);
            }

            if (item.Image is null && item is ToolStripMenuItem { Checked: false })
            {
                float scale = menu.DeviceDpi / 96f;
                float x = item.RightToLeft == RightToLeft.Yes ? item.Width - 32 * scale : 12 * scale;
                g.TranslateTransform(x, item.Height / 2f - 10 * scale);
                g.ScaleTransform(scale, scale);
                var color = !item.Enabled ? _disabled : Highlighted(item) || item.Text == OpenLabel ? _accent : _icon;
                DrawIcon(g, item.Text, color);
            }
            g.Restore(state);
        }

        private static void DrawIcon(Graphics g, string? text, Color color)
        {
            using var pen = new Pen(color, 1.6f) { StartCap = LineCap.Round, EndCap = LineCap.Round, LineJoin = LineJoin.Round };
            switch (text)
            {
                case OpenLabel:
                    using (var window = Rounded(new RectangleF(2, 3, 16, 14), 2.5f)) g.DrawPath(pen, window);
                    g.DrawLine(pen, 2, 7, 18, 7);
                    g.DrawLine(pen, 7, 7, 7, 17);
                    break;
                case "刷新状态":
                    g.DrawArc(pen, 3, 3, 14, 14, -34, -312);
                    g.DrawLines(pen, new Point[] { new(12, 6), new(16, 6), new(16, 2) });
                    break;
                case "启动后台服务…":
                    g.DrawEllipse(pen, 2, 2, 16, 16);
                    using (var fill = new SolidBrush(color)) g.FillPolygon(fill, new Point[] { new(8, 6), new(14, 10), new(8, 14) });
                    break;
                case "断开当前连接":
                    g.DrawArc(pen, 2, 6, 8, 8, 90, 180);
                    g.DrawArc(pen, 10, 6, 8, 8, 270, 180);
                    g.DrawLine(pen, 6, 14, 9, 14);
                    g.DrawLine(pen, 11, 6, 14, 6);
                    g.DrawLine(pen, 3, 3, 17, 17);
                    break;
                case "立即恢复本机屏幕":
                    using (var screen = Rounded(new RectangleF(2, 3, 16, 11), 2)) g.DrawPath(pen, screen);
                    g.DrawLine(pen, 10, 14, 10, 17);
                    g.DrawLine(pen, 6, 17, 14, 17);
                    break;
                case "停止所有远程服务…":
                    g.DrawEllipse(pen, 2, 2, 16, 16);
                    using (var fill = new SolidBrush(color)) g.FillRectangle(fill, 7, 7, 6, 6);
                    break;
                case "退出界面（服务继续运行）":
                    g.DrawLines(pen, new Point[] { new(8, 3), new(3, 3), new(3, 17), new(8, 17) });
                    g.DrawLine(pen, 8, 10, 18, 10);
                    g.DrawLines(pen, new Point[] { new(14, 6), new(18, 10), new(14, 14) });
                    break;
                case ExitLabel:
                    g.DrawArc(pen, 2.5f, 2.5f, 15, 15, -53, 286);
                    g.DrawLine(pen, 10, 2, 10, 9);
                    break;
                default:
                    // The connection status changes asynchronously while the menu is open.
                    g.DrawLines(pen, new Point[] { new(2, 10), new(6, 10), new(8, 4), new(12, 16), new(14, 10), new(18, 10) });
                    break;
            }
        }
    }
}
