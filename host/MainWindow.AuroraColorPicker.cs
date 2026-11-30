using System.Globalization;
using System.Windows;
using System.Windows.Media;
using Wpf = System.Windows.Controls;
using Button = System.Windows.Controls.Button;

namespace StreamHub.Host;

public partial class MainWindow
{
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
}
