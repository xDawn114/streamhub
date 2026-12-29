using System.IO;
using System.Windows;
using System.Windows.Media;
using Button = System.Windows.Controls.Button;
using Color = System.Windows.Media.Color;
using Point = System.Windows.Point;

namespace StreamHub.Host;

public partial class MainWindow
{
    private static readonly string[] MistTokens = ["GlassFill", "GlassSidebar", "InsetSurface", "GlassHover"];
    private AuroraAppearance Optics => (_uiPreferences.Optics ?? AuroraAppearance.Default).Normalize();

    private void OpticsDetails_VisibilityChanged(object sender, DependencyPropertyChangedEventArgs e)
    {
        if (sender == OpticsPanel)
        {
            AppMotion.CancelExit(OpticsPanel);
            AppMotion.CancelExit(OpticsDetails);
        }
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
        // The preset is a projection of the existing settings, never a second saved preference.
        TextureChoice.SelectedIndex = value.TextureIndex;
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

    private void TextureChoice_Changed(object sender, RoutedEventArgs e)
    {
        if (_loadingAppearance || TextureChoice.SelectedIndex < 0) return;
        var value = Optics;
        if (TextureChoice.SelectedIndex == value.TextureIndex) return;
        var next = TextureChoice.SelectedIndex switch
        {
            0 => value with { Enabled = false },
            1 => value with { Enabled = true, Flow = 2, Reveal = false, Shimmer = false },
            _ => value with { Enabled = true, Flow = value.Flow == 2 ? 1 : value.Flow }
        };
        ChangeOptics(next, refreshControls: false);
        LoadOpticsControls();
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
        ChangeOptics(AuroraAppearance.Default, refreshControls: false);
        OpticsTune.IsChecked = false;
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
        SaveCurrentAppearance("外观设置未能保存");
    }
}
