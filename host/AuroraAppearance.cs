using System.Windows;
using System.Windows.Media;
using Color = System.Windows.Media.Color;
using Point = System.Windows.Point;

namespace StreamHub.Host;

internal sealed record AuroraAppearance(bool Enabled = true, int Flow = 1, bool Reveal = true, bool Heavy = true,
    int Palette = 0, uint Primary = 0x357AFF, uint Secondary = 0x23D6CF, uint Highlight = 0xC965FA,
    bool Shimmer = true, double Strength = 0.4, double Speed = 0.45, int Location = 0, double X = 0.2, double Y = 0.2,
    double Intensity = 0.78)
{
    internal static readonly string[] Palettes = ["深空霓虹", "极光冰薄荷", "星云暮紫", "琥珀晨光", "自定义"];
    internal static readonly string[] Locations = ["中心柔光", "右上角", "左下角", "右下角", "对角双星", "自定义", "左上柔光"];
    private static readonly int[] LocationValues = [0, 2, 3, 4, 5, 6, 7];
    private static readonly (uint Primary, uint Secondary, uint Highlight)[] Colors =
    [ (0x357AFF, 0x23D6CF, 0xC965FA), (0x59BBE2, 0x63C8A0, 0x95E8D8),
      (0x9287EB, 0xC180BD, 0xACB7FF), (0xF5AB64, 0xE88793, 0xFFD19B) ];

    internal AuroraAppearance Normalize() => this with
    {
        Flow = Math.Clamp(Flow, 0, 2), Palette = Math.Clamp(Palette, 0, 4), Location = Location == 1 ? 0 : Math.Clamp(Location, 0, 7),
        Primary = Primary & 0xffffff, Secondary = Secondary & 0xffffff, Highlight = Highlight & 0xffffff,
        X = Unit(X), Y = Unit(Y), Strength = Unit(Strength), Speed = Unit(Speed), Intensity = Unit(Intensity)
    };

    internal Point Anchor => Location switch
    {
        2 => new(0.8, 0.2), 3 => new(0.2, 0.8), 4 => new(0.8, 0.8), 5 => new(0.24, 0.26),
        6 => new(X, Y), 7 => new(0.25, 0.25), _ => new(0.5, 0.5)
    };

    internal (uint Primary, uint Secondary, uint Highlight) Swatches => Palette == 4
        ? (Primary, Secondary, Highlight) : Colors[Palette];

    internal AuroraAppearance SelectPalette(int palette) => palette == 4 && Palette != 4
        ? this with { Palette = 4, Primary = Swatches.Primary, Secondary = Swatches.Secondary, Highlight = Swatches.Highlight }
        : this with { Palette = palette };

    internal static double Unit(double value) => double.IsFinite(value) ? Math.Clamp(value, 0, 1) : 0.5;
    internal int LocationIndex => Array.IndexOf(LocationValues, Location);
    internal static int LocationAt(int index) => LocationValues[index];
    internal static Color Rgb(uint rgb) => Color.FromRgb((byte)(rgb >> 16), (byte)(rgb >> 8), (byte)rgb);

    internal static Color FieldTint(Color basis, uint rgb)
    {
        var color = Rgb(rgb);
        const double r = 0.2126, g = 0.7152, b = 0.0722;
        if (basis.R > 127)
        {
            double basisY = basis.R * r + basis.G * g + basis.B * b;
            double tintY = color.R * r + color.G * g + color.B * b;
            return Mist(basis, rgb, Math.Min(0.48, (basisY - 204) / Math.Max(1, basisY - tintY)));
        }
        // Bound the luminance of even full-strength custom swatches without desaturating them.
        double low = 0, high = 1;
        for (int i = 0; i < 10; i++)
        {
            double scale = (low + high) / 2;
            double luminance = r * Linear(color.R * scale) + g * Linear(color.G * scale) + b * Linear(color.B * scale);
            if (luminance <= 0.086) low = scale;
            else high = scale;
        }
        return Color.FromRgb((byte)(color.R * low), (byte)(color.G * low), (byte)(color.B * low));

        static double Linear(double component) => component <= 10.31475 ? component / 3294.6 :
            Math.Pow((component / 255 + 0.055) / 1.055, 2.4);
    }

    internal static Color Mist(Color basis, uint rgb, double weight)
    {
        Color tint = Rgb(rgb);
        byte Blend(byte a, byte b) => (byte)Math.Round(a + (b - a) * weight);
        return Color.FromRgb(Blend(basis.R, tint.R), Blend(basis.G, tint.G), Blend(basis.B, tint.B));
    }
}
