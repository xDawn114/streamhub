using System.IO;
using System.Reflection;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Data;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using StreamHub.Host;
using StreamHub.Host.Runtime;

internal static class Program
{
    // Activate only this thread's fixture, even on a non-input desktop.
    [System.Runtime.InteropServices.DllImport("user32.dll")]
    private static extern nint SetActiveWindow(nint window);

    private static void ActivateFixture(Window window) =>
        SetActiveWindow(new System.Windows.Interop.WindowInteropHelper(window).Handle);

    [STAThread]
    private static void Main(string[] args)
    {
        string output = Path.GetFullPath(args.Single());
        Directory.CreateDirectory(output);
        var app = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
        var status = new RuntimeStatus("preview", "Preview PC",
            new("remote", true, true, null, 48989, true, "Idle"),
            new("tablet", false, false, null, 49089, false, "Idle"),
            new(false, false, null, "Idle"), "preview", output, DateTimeOffset.UtcNow);
        var runtime = new RuntimeClient((_, _) => Task.FromResult(new RuntimeResponse(true, "fixture", status)));
        var window = new MainWindow(runtime, Path.Combine(output, "preferences.json"))
        { Left = -20000, Top = -20000, ShowActivated = false, ShowInTaskbar = false };
        try
        {
            window.Show();
            var combo = (ComboBox)window.FindName("ThemeChoice");
            var texture = (ComboBox)window.FindName("TextureChoice");
            var motion = (CheckBox)window.FindName("ReduceMotionCheck");
            var pages = (TabControl)window.FindName("Pages");
            var backdrop = (AuroraBackdrop)window.FindName("Aurora");
            var card = (Border)window.FindName("HomeDeviceCard");
            var animated = typeof(AuroraBackdrop).GetProperty("IsAnimating", BindingFlags.NonPublic | BindingFlags.Instance)!;
            Check(texture.SelectedIndex == 0, "a first-run profile selects the pure background texture");
            Check(!((CheckBox)window.FindName("OpticsEnabled")).IsChecked.GetValueOrDefault() &&
                !backdrop.IsVisible && !(bool)animated.GetValue(backdrop)!,
                "the first-run background is solid and schedules no animation");
            pages.SelectedItem = window.FindName("SettingsPage");
            ((TabControl)window.FindName("SettingsCategories")).SelectedItem = window.FindName("AppearanceSettingsCategory");
            Pump();
            DismissFixtureNotice(window);
            Save(window, Path.Combine(output, "default-settings.png"));
            foreach (string theme in new[] { "light", "dark" })
            {
                combo.SelectedIndex = theme == "light" ? 1 : 2;
                Pump();
                Check(texture.SelectedIndex == 0 && !backdrop.IsVisible && !(bool)animated.GetValue(backdrop)!,
                    $"{theme}: changing theme keeps the clean texture inactive");
                Check(!((Expander)window.FindName("AppearanceAdvanced")).IsExpanded, "advanced appearance is opt-in");
                Save(window, Path.Combine(output, $"{theme}-pure.png"));
                texture.SelectedIndex = 1;
                Pump();
                Check(!(bool)animated.GetValue(backdrop)!, $"{theme}: soft texture never requests a frame");
                Save(window, Path.Combine(output, $"{theme}-soft.png"));
                texture.SelectedIndex = 0;
            }
            foreach (string state in new[] { "light", "dark", "high-contrast", "reduced" })
            {
                texture.SelectedIndex = 2;
                combo.SelectedIndex = state == "dark" ? 2 : 1;
                motion.IsChecked = state == "reduced";
                motion.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
                if (state == "high-contrast") window.Resources.MergedDictionaries[0] = new ResourceDictionary
                { Source = new Uri($"/{typeof(MainWindow).Assembly.GetName().Name};component/Theme.HighContrast.xaml", UriKind.Relative) };
                bool effects = state is "light" or "dark" && AppMotionAvailable();
                pages.SelectedItem = window.FindName("HomePage");
                Pump();
                if (!window.IsActive || !effects)
                    Check(!(bool)animated.GetValue(backdrop)!, $"{state}: inactive or reduced window schedules no frame timer");
                var fill = (SolidColorBrush)card.Background;
                Check((fill.Color.A < 255) == effects, $"{state}: card has the correct solid/glass fallback");
                if (state == "reduced") Check(backdrop.Visibility == Visibility.Collapsed && ScrollActivity.GetReduceMotion(window),
                    "reduce-motion preference hides the ambient layer and reaches controls");
                var viewport = (Border)pages.Template.FindName("PageViewport", pages);
                Check(((SolidColorBrush)viewport.Background).Color == ((SolidColorBrush)window.FindResource("Canvas")).Color,
                    $"{state}: viewport keeps the canvas semantic color");
                if (effects)
                {
                    Color ResourceColor(string key) => ((SolidColorBrush)window.FindResource(key)).Color;
                    foreach (var (key, peak) in new[] { ("Accent", 4), ("AccentHover", 9), ("AccentPressed", 9) })
                    {
                        var colors = window.FindResource(key) is LinearGradientBrush fillBrush
                            ? fillBrush.GradientStops.Select(s => s.Color) : new[] { ResourceColor(key) };
                        foreach (var rgb in colors)
                        for (byte alpha = 0; alpha <= peak; alpha++)
                        {
                            var glow = Color.FromArgb(alpha, 244, 251, 255);
                            Check(Contrast(Composite(glow, ResourceColor("OnAccent")), Composite(glow, rgb)) >= 4.5,
                                $"{state}: primary text contrast on {key} at glow alpha {alpha}");
                        }
                    }
                    var palette = (LinearGradientBrush)backdrop.Appearance!;
                    Color basis = palette.GradientStops[0].Color;
                    double weight = state == "dark" ? .37 : .46;
                    byte Extreme(byte channel, byte tint) => (byte)Math.Round(channel + (tint - channel) * weight);
                    Color Bound(byte tint) => Color.FromRgb(Extreme(basis.R, tint), Extreme(basis.G, tint), Extreme(basis.B, tint));
                    foreach (string surface in new[] { "GlassFill", "GlassSidebar", "InsetSurface" })
                    foreach (Color underlying in new[] { Bound(0), Bound(255), Colors.Black, Colors.White })
                    foreach (string token in new[] { "TextPrimary", "Muted" })
                    {
                        Color tint = ((SolidColorBrush)window.FindResource(surface)).Color;
                        Color text = ((SolidColorBrush)window.FindResource(token)).Color;
                        Check(Contrast(text, Composite(tint, underlying)) >= 4.5,
                            $"{state}: {token} stays readable on {surface} over {underlying}");
                    }
                    foreach (var stop in palette.GradientStops)
                    {
                        Color glass = Composite(fill.Color, stop.Color);
                        foreach (string token in new[] { "TextPrimary", "Muted" })
                        {
                            Color text = ((SolidColorBrush)window.FindResource(token)).Color;
                            Check(Contrast(text, glass) >= 4.5 && Contrast(text, stop.Color) >= 4.5,
                                $"{state} {token} contrast on the backdrop and the glass");
                        }
                    }
                    VerifyFieldPixels(window, basis, fill.Color, ResourceColor("Muted"), ResourceColor("TextPrimary"));
                }
                Save(window, Path.Combine(output, $"{state}-home.png"));
                pages.SelectedItem = window.FindName("SettingsPage");
                Pump();
                Save(window, Path.Combine(output, $"{state}-settings.png"));
            }
            VerifySettledMotion(window, pages, motion, combo);
            VerifyPopupMotion(window);
            VerifyRevealMotion(window);
            VerifyOptics(window, pages, backdrop, output);
            VerifyRevealBoundaries(window, backdrop);
            VerifyColorPicker(window, pages);
            VerifyModalAndRenderer(window, motion, backdrop, () => status = status with
            { Remote = status.Remote with { Streaming = true, BackendBusy = true } });
            window.Hide();
            Check(!(bool)animated.GetValue(backdrop)!, "hidden window schedules no frame timer");
            VerifyLegacySettings(runtime, output);
            VerifyPopupTeardown(app, window);
            Console.WriteLine("Aurora theme, card contrast and inactive rendering checks passed.");
        }
        finally { window.DisposeWindow(); window.Close(); app.Shutdown(); }
    }

    private static void DismissFixtureNotice(MainWindow window)
    {
        var notice = (Border)window.FindName("FeedbackHost");
        if (!notice.IsVisible) return;
        var dismiss = ((Grid)notice.Child).Children.OfType<Button>().Single();
        dismiss.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        Pump();
    }

    private static void VerifyLegacySettings(RuntimeClient runtime, string output)
    {
        string path = Path.Combine(output, "legacy.json");
        const string legacy = """
            {"Theme":"dark","ReduceMotion":true,"Optics":{"Enabled":true,"Flow":0,"Palette":4,"Primary":1193046,
             "Secondary":11259375,"Highlight":16777215,"Shimmer":false,"Location":6,"X":0.73,"Y":0.19,"Intensity":0.61}}
            """;
        File.WriteAllText(path, legacy);
        var window = new MainWindow(runtime, path)
            { Left = -20000, Top = -20000, ShowActivated = false, ShowInTaskbar = false };
        try
        {
            window.Show();
            var texture = (ComboBox)window.FindName("TextureChoice");
            Check(File.ReadAllText(path) == legacy && texture.SelectedIndex == 2 &&
                ((ComboBox)window.FindName("OpticsPalette")).SelectedIndex == 4 &&
                ((CheckBox)window.FindName("OpticsReveal")).IsChecked == true,
                "partial legacy settings load without being rewritten or losing their previous defaults");
            texture.SelectedIndex = 0;
            texture.SelectedIndex = 2;
            Check(((ComboBox)window.FindName("OpticsFlow")).SelectedIndex == 0 &&
                ((AuroraBackdrop)window.FindName("Aurora")).Visibility == Visibility.Collapsed,
                "re-enabling preserves continuous flow while reduced motion keeps the renderer hidden");
            texture.SelectedIndex = 1;
            Pump(450);
            using var json = System.Text.Json.JsonDocument.Parse(File.ReadAllText(path));
            var saved = json.RootElement.GetProperty("Optics");
            Check(saved.GetProperty("Palette").GetInt32() == 4 && saved.GetProperty("Primary").GetUInt32() == 0x123456 &&
                saved.GetProperty("Secondary").GetUInt32() == 0xABCDEF && saved.GetProperty("Highlight").GetUInt32() == 0xFFFFFF &&
                saved.GetProperty("Intensity").GetDouble() == 0.61 && saved.GetProperty("Location").GetInt32() == 6 &&
                saved.GetProperty("X").GetDouble() == .73 && saved.GetProperty("Y").GetDouble() == .19 &&
                saved.GetProperty("Flow").GetInt32() == 2 && !saved.GetProperty("Reveal").GetBoolean() &&
                !saved.GetProperty("Shimmer").GetBoolean(), "soft mode preserves legacy custom swatches, intensity and anchor");
        }
        finally { window.DisposeWindow(); window.Close(); }
        Console.WriteLine("Legacy custom color and texture round-trip passed.");
    }

    private static void VerifyPopupTeardown(Application app, MainWindow window)
    {
        var glass = new OpticalGlass { SampleBackdrop = true };
        var leave = new System.Windows.Input.MouseEventArgs(System.Windows.Input.Mouse.PrimaryDevice, 0)
        { RoutedEvent = System.Windows.Input.Mouse.MouseLeaveEvent };
        app.MainWindow = null;
        try { glass.RaiseEvent(leave); }
        finally { app.MainWindow = window; }
        Console.WriteLine("Popup mouse leave tolerates a cleared main window.");
    }

    private static void VerifyFieldPixels(MainWindow window, Color basis, Color glass, Color muted, Color text)
    {
        var render = typeof(AuroraBackdrop).GetMethod("DrawCurtains", BindingFlags.Static | BindingFlags.NonPublic)!;
        var settingsType = render.GetParameters()[2].ParameterType;
        byte[] Pixels(double phase, string colors)
        {
            var settings = System.Text.Json.JsonSerializer.Deserialize(colors, settingsType)!;
            var visual = new DrawingVisual();
            using (var dc = visual.RenderOpen()) render.Invoke(null, [dc, basis, settings, phase, phase]);
            var bitmap = new RenderTargetBitmap(320, 180, 96, 96, PixelFormats.Pbgra32);
            bitmap.Render(visual);
            byte[] pixels = new byte[320 * 180 * 4];
            bitmap.CopyPixels(pixels, 320 * 4, 0);
            return pixels;
        }
        const string normal = "{\"Intensity\":1,\"Strength\":1}";
        const string extremes = "{\"Palette\":4,\"Primary\":16777215,\"Secondary\":65280,\"Highlight\":16711935,\"Intensity\":1,\"Strength\":1}";
        var start = Pixels(0, normal);
        var end = Pixels(Math.Tau, normal);
        Check(start.Zip(end).All(value => Math.Abs(value.First - value.Second) <= 1), "field phase wraps without a visible seam");
        int changes = start.Zip(Pixels(1.4, normal)).Count(value => Math.Abs(value.First - value.Second) > 7);
        Check(changes > 1000, $"independent wide clouds visibly change between phase samples ({changes} channels on {basis})");
        foreach (string settings in new[] { normal, extremes })
        for (int phase = 0; phase < 7; phase++)
        {
            byte[] pixels = Pixels(phase, settings);
            for (int i = 0; i < pixels.Length; i += 24)
            {
                Color pixel = Color.FromRgb(pixels[i + 2], pixels[i + 1], pixels[i]);
                Color frost = Composite(glass, pixel);
                Check(Contrast(muted, pixel) >= 4.5 && Contrast(text, pixel) >= 4.5 &&
                      Contrast(muted, frost) >= 4.5 && Contrast(text, frost) >= 4.5,
                      $"actual field/glass pixel contrast at phase {phase}, color {pixel}");
            }
        }
        var rate = typeof(AuroraBackdrop).GetMethod("PhaseRate", BindingFlags.Static | BindingFlags.NonPublic)!;
        Check((double)rate.Invoke(null, [1d])! > 4 * (double)rate.Invoke(null, [0d])!, "speed changes the main field phase rate");
    }

    private static void VerifyOptics(MainWindow window, TabControl pages, AuroraBackdrop backdrop, string output)
    {
        var settings = (TabItem)window.FindName("SettingsPage");
        var home = (TabItem)window.FindName("HomePage");
        var motion = (CheckBox)window.FindName("ReduceMotionCheck");
        var enabled = (CheckBox)window.FindName("OpticsEnabled");
        var reveal = (CheckBox)window.FindName("OpticsReveal");
        var flow = (ComboBox)window.FindName("OpticsFlow");
        var frost = (ComboBox)window.FindName("OpticsFrost");
        var palette = (ComboBox)window.FindName("OpticsPalette");
        var location = (ComboBox)window.FindName("OpticsLocation");
        var tune = (CheckBox)window.FindName("OpticsTune");
        var texture = (ComboBox)window.FindName("TextureChoice");
        var shimmer = (CheckBox)window.FindName("OpticsShimmer");
        var advanced = (Expander)window.FindName("AppearanceAdvanced");
        var card = (Border)window.FindName("HomeDeviceCard");
        var renderer = typeof(AuroraBackdrop).GetProperty("IsAnimating", BindingFlags.NonPublic | BindingFlags.Instance)!;
        var frames = typeof(AuroraBackdrop).GetProperty("RenderedSteps", BindingFlags.NonPublic | BindingFlags.Instance)!;
        var pointer = typeof(AuroraBackdrop).GetProperty("Reveal", BindingFlags.NonPublic | BindingFlags.Instance)!.GetValue(backdrop)!;
        var count = pointer.GetType().GetProperty("Count", BindingFlags.NonPublic | BindingFlags.Instance)!;
        var updates = pointer.GetType().GetProperty("Updates", BindingFlags.NonPublic | BindingFlags.Instance)!;
        var move = pointer.GetType().GetMethod("Move", BindingFlags.NonPublic | BindingFlags.Instance)!;
        void Hit(CheckBox box, bool value) { box.IsChecked = value; box.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent)); }

        ActivateFixture(window);
        Check(!advanced.IsExpanded && (string)((ComboBoxItem)texture.SelectedItem).Content == "动态",
            "advanced appearance starts collapsed after the chosen texture is applied");
        advanced.IsExpanded = true;
        Pump();
        pages.SelectedItem = settings;
        Hit(motion, false);
        Pump();
        Check(frost.SelectedIndex == 1 && ((SolidColorBrush)card.Background).Color.A >= 212, "heavy frost is the default");
        texture.SelectedIndex = 1;
        Check(enabled.IsChecked == true && flow.SelectedIndex == 2 && reveal.IsChecked == false && shimmer.IsChecked == false &&
            backdrop.IsVisible && !(bool)renderer.GetValue(backdrop)!, "soft texture is visible, static and free of pointer and shimmer effects");
        Hit(shimmer, true);
        Check(texture.SelectedIndex == 2, "shimmer alone makes a static field dynamic");
        Hit(shimmer, false);
        Check(texture.SelectedIndex == 1, "disabling the last effect restores soft texture");
        texture.SelectedIndex = 2;
        Check(flow.SelectedIndex == 1 && shimmer.IsChecked == false && reveal.IsChecked == false,
            "dynamic defaults to interaction motion, without forcing shimmer or reveal");
        Hit(reveal, true);
        frost.SelectedIndex = 0;
        Check(((SolidColorBrush)card.Background).Color.A < 212, "standard frost updates live");
        frost.SelectedIndex = 1;
        Hit(enabled, false);
        Check(texture.SelectedIndex == 0 && backdrop.Visibility == Visibility.Collapsed && ((SolidColorBrush)card.Background).Color.A == 255 &&
            !(bool)renderer.GetValue(backdrop)!, "master off yields solid and no timer");
        Hit(enabled, true);
        Check(location.SelectedIndex == 0 && (string)location.Items[0] == "中心柔光" &&
            (string)location.Items[4] == "对角双星" && (string)location.Items[5] == "自定义",
            "saved/default location zero is centered and the location menu excludes pointer settings");
        (string Name, uint Primary, uint Secondary, uint Highlight)[] presets =
        [
            ("石板蓝", 0x47749C, 0x658694, 0x9AB2C1), ("冷杉绿", 0x4D796D, 0x729083, 0xADBDB1),
            ("雾紫灰", 0x746F83, 0x968997, 0xC2B8C0), ("暖沙", 0xA57853, 0xB88B7D, 0xD7BCA1)
        ];
        Check(palette.Items.Count == 5 && (string)palette.Items[4] == "自定义", "custom colors retain index four");
        for (int i = 0; i < presets.Length; i++)
        {
            var preset = presets[i];
            Check((string)palette.Items[i] == preset.Name, $"preset {i} is {preset.Name}");
            palette.SelectedIndex = i;
            palette.SelectedIndex = 4;
            var optics = typeof(MainWindow).GetProperty("Optics", BindingFlags.NonPublic | BindingFlags.Instance)!.GetValue(window)!;
            uint Channel(string name) => (uint)optics.GetType().GetProperty(name)!.GetValue(optics)!;
            Check(Channel("Primary") == preset.Primary && Channel("Secondary") == preset.Secondary &&
                Channel("Highlight") == preset.Highlight, $"direct Custom selection inherits all three {preset.Name} colors");
        }
        palette.SelectedIndex = 3;
        location.SelectedIndex = 4;
        flow.SelectedIndex = 0;
        Pump(3100);
        var before = (long)frames.GetValue(backdrop)!;
        Pump();
        Check((long)frames.GetValue(backdrop)! > before, "continuous flow outlives the idle window");
        window.WindowState = WindowState.Minimized;
        Pump();
        Check(!(bool)renderer.GetValue(backdrop)!, "minimize stops continuous flow");
        window.WindowState = WindowState.Normal;
        window.Left = window.Top = -20000;
        ActivateFixture(window);
        flow.SelectedIndex = 2;
        Check(texture.SelectedIndex == 2 && reveal.IsChecked == true, "pointer alone keeps a static field classified as dynamic");
        Check(!(bool)renderer.GetValue(backdrop)!, "switching to static stops the renderer immediately");
        pages.SelectedItem = home;
        Pump(400);
        Check(!(bool)renderer.GetValue(backdrop)!, "static field schedules no frame timer");
        var root = (FrameworkElement)window.Content;
        var at = card.TranslatePoint(new Point(32, 7), root);
        move.Invoke(pointer, [root, at]);
        Check((int)count.GetValue(pointer)! > 0, "pointer updates the rim on visible targets");
        long pointerFrames = (long)updates.GetValue(pointer)!;
        Pump();
        Check((long)updates.GetValue(pointer)! == pointerFrames, "stationary pointer schedules no updates");
        Hit(reveal, false);
        Check((int)count.GetValue(pointer)! == 0 && texture.SelectedIndex == 1,
            $"pointer switch clears the current highlight (Reveal={reveal.IsChecked}, rims={count.GetValue(pointer)}, texture={texture.SelectedIndex})");
        Pump(450);
        using var preferences = System.Text.Json.JsonDocument.Parse(File.ReadAllText(Path.Combine(output, "preferences.json")));
        var saved = preferences.RootElement.GetProperty("Optics");
        Check(saved.GetProperty("Palette").GetInt32() == 3 && saved.GetProperty("Location").GetInt32() == 5 &&
            saved.GetProperty("Flow").GetInt32() == 2 && !saved.GetProperty("Reveal").GetBoolean(),
            "appearance choices persist in the existing file");
        pages.SelectedItem = settings;
        ((TabControl)window.FindName("SettingsCategories")).SelectedItem = window.FindName("AppearanceSettingsCategory");
        Check((string)((TabItem)window.FindName("AppearanceSettingsCategory")).Header == "外观", "appearance has a dedicated settings tab");
        typeof(MainWindow).GetMethod("OpenSecuritySettings_Click", BindingFlags.Instance | BindingFlags.NonPublic)!
            .Invoke(window, [window, new RoutedEventArgs()]);
        Check(((TabControl)window.FindName("SettingsCategories")).SelectedItem == window.FindName("SecuritySettingsCategory"),
            "security shortcut still opens security after appearance was inserted");
        ((TabControl)window.FindName("SettingsCategories")).SelectedItem = window.FindName("AppearanceSettingsCategory");
        window.Width = window.MinWidth;
        window.Height = window.MinHeight;
        Pump();
        var preview = (FrameworkElement)window.FindName("OpticsPreview");
        Check(tune.IsChecked != true && !preview.IsVisible && !preview.Focus(),
            "tuning starts collapsed and the preview cannot capture focus");
        Hit(tune, true);
        Pump();
        preview.BringIntoView();
        Pump();
        Check(preview.IsVisible && preview.ActualWidth >= 200 && preview.ActualHeight == 104,
            "the custom anchor remains available at the minimum window size");
        preview.GetType().GetMethod("SetPoint", BindingFlags.Instance | BindingFlags.NonPublic)!
            .Invoke(preview, [new Point(.73, .19)]);
        Check(location.SelectedIndex == 5, "editing the preview selects a custom location");
        var slider = (Slider)window.FindName("OpticsStrength");
        slider.BringIntoView(); Pump();
        var track = (System.Windows.Controls.Primitives.Track)slider.Template.FindName("PART_Track", slider);
        Check(slider.IsMoveToPointEnabled && slider.LargeChange == .05 && slider.SmallChange == .02 &&
            Math.Abs(track.ValueFromPoint(new Point(track.ActualWidth / 2, track.ActualHeight / 2)) - .5) < .01,
            "native move-to-point uses the center of the track, not an endpoint");
        var shape = pointer.GetType().GetMethod("Shape", BindingFlags.Static | BindingFlags.NonPublic)!;
        var (switchFrame, corners) = ((Rect, CornerRadius))shape.Invoke(null, [reveal])!;
        var (thumbFrame, thumbCorners) = ((Rect, CornerRadius))shape.Invoke(null, [slider])!;
        Check(switchFrame.Width == 36 && switchFrame.Height == 20 && switchFrame.X > 0 && corners.TopLeft == 10,
            "switch reveal follows the 36 by 20 capsule, not the hit area");
        Check(thumbFrame.Width == 18 && thumbFrame.Height == 18 && thumbCorners.TopLeft == 9,
            "slider reveal follows the round thumb instead of the full track");
        Pump(450);
        using var custom = System.Text.Json.JsonDocument.Parse(File.ReadAllText(Path.Combine(output, "preferences.json")));
        Check(custom.RootElement.GetProperty("Optics").GetProperty("X").GetDouble() == .73 &&
            custom.RootElement.GetProperty("Optics").GetProperty("Y").GetDouble() == .19,
            "custom preview coordinates are saved");
        Save(window, Path.Combine(output, "optics-minimum.png"));
        Hit(reveal, true);
        flow.SelectedIndex = 1;
        Console.WriteLine("Appearance persistence, frost, pointer, continuous and static modes passed.");
    }

    private static void VerifyRevealBoundaries(MainWindow window, AuroraBackdrop backdrop)
    {
        var pages = (TabControl)window.FindName("Pages");
        pages.SelectedItem = window.FindName("HomePage");
        var root = (Grid)window.Content;
        var card = (FrameworkElement)window.FindName("HomeDeviceCard");
        var reveal = typeof(AuroraBackdrop).GetProperty("Reveal", BindingFlags.Instance | BindingFlags.NonPublic)!.GetValue(backdrop)!;
        var move = reveal.GetType().GetMethod("Move", BindingFlags.Instance | BindingFlags.NonPublic)!;
        var contains = reveal.GetType().GetMethod("Contains", BindingFlags.Instance | BindingFlags.NonPublic)!;
        var weight = reveal.GetType().GetMethod("Weight", BindingFlags.Instance | BindingFlags.NonPublic)!;
        bool Active(FrameworkElement e) => (bool)contains.Invoke(reveal, [e])!;
        double Weight(FrameworkElement e) => (double)weight.Invoke(reveal, [e])!;
        void Move(FrameworkElement e) => move.Invoke(reveal, [root, e.TranslatePoint(new Point(8, 8), root)]);
        Pump();
        Move(card);
        Check(Active(card), "visible home card can glow");
        var modal = (Grid)window.FindName("HelpDialog");
        modal.Visibility = Visibility.Visible;
        Check(!Active(card), "opening a modal immediately clears pre-existing background highlights");
        Pump();
        Move(card);
        Check(!Active(card), "modal pointer tracking excludes the page under the scrim");
        modal.Visibility = Visibility.Collapsed;
        Pump();
        var captions = ((StackPanel)window.FindName("CaptionButtons")).Children.OfType<Button>().ToArray();
        var menu = ((FrameworkElement)window.FindName("AcceptanceButton")).Parent as StackPanel;
        foreach (var caption in captions)
        {
            Move(caption);
            Check(Weight(caption) == 1 && captions.Where(item => item != caption).All(item => Weight(item) < 1) &&
                menu!.Children.OfType<Button>().All(item => !Active(item)), "caption hit owns the surface; no neighboring menu lights up");
        }
        var near = reveal.GetType().GetMethod("NearWeight", BindingFlags.Static | BindingFlags.NonPublic)!;
        double At(double distance) => (double)near.Invoke(null, [distance])!;
        Check(At(10) > .9 && At(10) > At(30) && At(30) > At(50) && At(50) > At(71) &&
            At(71) > 0 && At(72) == 0 && Math.Abs(At(16.01) - At(15.99)) < .01,
            "the rim grows continuously across the 72 DIP proximity range");
        var decode = typeof(AuroraBackdrop).GetMethod("ScreenPoint", BindingFlags.Static | BindingFlags.NonPublic)!;
        Check((Point)decode.Invoke(null, [(nint)unchecked((int)0xFFF9FF85)])! == new Point(-123, -7),
            "native caption coordinates decode signed X and Y");
        var halo = typeof(AuroraBackdrop).GetField("_lightOpacity", BindingFlags.Instance | BindingFlags.NonPublic)!;
        var native = typeof(AuroraBackdrop).GetMethod("PowerMessage", BindingFlags.Instance | BindingFlags.NonPublic)!;
        var screen = root.PointToScreen(new Point(490, 5));
        nint packed = (nint)((int)screen.X & 0xffff | ((int)screen.Y & 0xffff) << 16);
        var input = new object[] { new System.Windows.Interop.WindowInteropHelper(window).Handle, 0x00A0, (nint)0, packed, false };
        native.Invoke(backdrop, input);
        Check(!(bool)input[4], "native pointer hook never handles the chrome message");
        Pump(90);
        Check((double)halo.GetValue(backdrop)! > 0, "tracking across the caption gap lights the background");
        Pump(470);
        Check((double)halo.GetValue(backdrop)! == 0, "pointer glow fades to zero without further input");

        var offscreen = new Button { Content = "Outside viewport", Width = 120, Height = 32 };
        var stack = new StackPanel();
        stack.Children.Add(new Border { Height = 140 });
        stack.Children.Add(offscreen);
        var scroller = new ScrollViewer { Height = 64, Width = 160, Content = stack,
            HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
        Panel.SetZIndex(scroller, 88); root.Children.Add(scroller);
        try
        {
            Pump(); Move(offscreen);
            Check(!Active(offscreen), "button outside the ScrollContentPresenter gets no adorner");
            scroller.ScrollToBottom(); Pump(); Move(offscreen);
            Check(Active(offscreen), "the same button gets a rim when scrolled into view");
        }
        finally { root.Children.Remove(scroller); }

        var confirm = typeof(MainWindow).GetMethod("ConfirmGlassAsync", BindingFlags.Instance | BindingFlags.NonPublic)!;
        var result = (Task<bool>)confirm.Invoke(window, ["测试确认", "测试操作", "确认"])!;
        Pump();
        var activeModal = root.Children.OfType<Grid>().Single(grid => grid.IsVisible && MotionState.GetModal(grid));
        var content = (StackPanel)((Border)activeModal.Children[0]).Child;
        var cancel = (Button)((WrapPanel)content.Children[^1]).Children[0];
        cancel.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
        Pump();
        Check(result.IsCompletedSuccessfully && !result.Result && !root.Children.Contains(activeModal),
            "glass confirmation cancels without returning approval and removes its overlay");
        Console.WriteLine("Modal, caption, pointer decay and scroll viewport reveal isolation passed.");
    }

    private static void VerifyColorPicker(MainWindow window, TabControl pages)
    {
        var root = (Grid)window.Content;
        pages.SelectedItem = window.FindName("SettingsPage");
        ((TabControl)window.FindName("SettingsCategories")).SelectedItem = window.FindName("AppearanceSettingsCategory");
        var swatch = (Button)window.FindName("OpticsPrimary");
        window.Dispatcher.InvokeAsync(() => swatch.RaiseEvent(
            new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent)));
        Pump();
        var modal = root.Children.OfType<Grid>().Single(grid => grid.IsVisible && MotionState.GetModal(grid));
        Check(AutomationProperties.GetName(modal) == "自定义极光颜色", "the swatch opens a WPF overlay instead of a native dialog");
        var content = (StackPanel)((Border)modal.Children[0]).Child;
        var picker = (StackPanel)content.Children[1];
        var hex = picker.Children.OfType<TextBox>().Single();
        var palette = (ComboBox)window.FindName("OpticsPalette");
        int savedPalette = palette.SelectedIndex;
        hex.Text = "#1625AC";
        Check(palette.SelectedIndex == savedPalette, "editing a color only previews the draft");
        var cancel = (Button)((WrapPanel)content.Children[^1]).Children[0];
        cancel.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
        Pump();
        Check(!root.Children.Contains(modal) && palette.SelectedIndex == savedPalette,
            "cancel closes the picker without committing the draft");
        Console.WriteLine("In-app color picker and draft cancellation passed.");
    }

    private static void VerifySettledMotion(MainWindow window, TabControl pages, CheckBox motion, ComboBox combo)
    {
        ActivateFixture(window);
        Pump();
        Check(window.IsActive && AppMotionAvailable(), "fixture is active with system animations enabled");
        motion.IsChecked = false;
        motion.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
        var names = new[] { "HomePage", "FilesPage", "SettingsPage" };
        var items = new[] { "HomeNavigation", "FilesNavigation", "SettingsNavigation" }
            .Select(name => (RadioButton)window.FindName(name)).ToArray();
        var sidebar = (Grid)window.FindName("SidebarNavigation");
        var indicator = (Border)window.FindName("SidebarIndicator");

        void CheckNavigation()
        {
            Check(items.Count(item => item.IsChecked == true) == 1, "exactly one sidebar item is checked");
            var active = items.Single(item => item.IsChecked == true);
            var center = active.TranslatePoint(new Point(0, active.ActualHeight / 2), sidebar).Y;
            var ink = indicator.TranslatePoint(new Point(0, indicator.ActualHeight / 2), sidebar).Y;
            Check(indicator.IsVisible && Math.Abs(center - ink) < 1, $"{active.Content}: the shared indicator settles at the selected row");
            Check(items.All(item => item.Template.FindName("Indicator", item) is null), "no per-item indicator can remain visible");
        }

        foreach (string name in names.Concat([names[0]]))
        {
            pages.SelectedItem = window.FindName(name);
            Pump();
            CheckNavigation();
        }
        foreach (string name in names.Reverse()) pages.SelectedItem = window.FindName(name);
        combo.SelectedIndex = 2;
        Pump();
        CheckNavigation();

        var toggle = new CheckBox { Style = (Style)window.FindResource("SettingSwitch") };
        var progress = new ProgressBar { Maximum = 100, Width = 80, Height = 6 };
        var progressInput = new Slider { Maximum = 100, Visibility = Visibility.Collapsed };
        var probes = new StackPanel { VerticalAlignment = VerticalAlignment.Top, IsHitTestVisible = false };
        probes.Children.Add(toggle); probes.Children.Add(progress); probes.Children.Add(progressInput);
        var root = (Grid)window.Content;
        root.Children.Add(probes);
        BindingOperations.SetBinding(progress, MotionState.ProgressProperty, new Binding(nameof(Slider.Value)) { Source = progressInput });
        Pump();
        toggle.IsChecked = true;
        progressInput.Value = 35;
        Pump();
        var tint = (Border)toggle.Template.FindName("TrackTint", toggle);
        Check(tint.Opacity == 1 && progress.Value == 35, "switch and progress reach active destinations");
        toggle.IsChecked = false;
        progressInput.Value = 72;
        Pump();
        Check(tint.Opacity == 0 && progress.Value == 72 && BindingOperations.IsDataBound(progress, MotionState.ProgressProperty),
            "switch tint and bound progress retain their destinations after the clocks stop");

        var other = new Window { Left = -20000, Top = -20000, Width = 80, Height = 80, ShowInTaskbar = false };
        try
        {
            other.Show(); ActivateFixture(other); Pump();
            Check(!window.IsActive, "fixture deactivates before the inactive checks");
            pages.SelectedItem = window.FindName(names[1]);
            toggle.IsChecked = true;
            progressInput.Value = 92;
            Pump();
            CheckNavigation();
            Check(tint.Opacity == 1 && progress.Value == 92, "inactive controls commit without animation");
        }
        finally { other.Close(); root.Children.Remove(probes); }

        motion.IsChecked = true;
        motion.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
        pages.SelectedItem = window.FindName(names[0]);
        Pump();
        CheckNavigation();
    }

    private static IEnumerable<DependencyObject> Descendants(DependencyObject node)
    {
        for (int i = 0; i < VisualTreeHelper.GetChildrenCount(node); i++)
        {
            var child = VisualTreeHelper.GetChild(node, i);
            yield return child;
            foreach (var descendant in Descendants(child)) yield return descendant;
        }
    }

    private static void VerifyPopupMotion(MainWindow window)
    {
        var button = (Button)window.FindName("HeaderMenuButton");
        var menu = button.ContextMenu!;
        menu.PlacementTarget = button;
        menu.IsOpen = true;
        Pump();
        var popup = (System.Windows.Controls.Primitives.Popup)LogicalTreeHelper.GetParent(menu);
        var surface = (FrameworkElement)menu.Template.FindName("MenuSurface", menu);
        var scale = (ScaleTransform)surface.RenderTransform;
        Check(popup.PopupAnimation == System.Windows.Controls.Primitives.PopupAnimation.Fade && scale.ScaleX == 1,
            "context menu settles with native exit fade enabled");
        menu.IsOpen = false;
        Pump(45);
        Check(scale.ScaleX < 1 && Math.Abs(scale.ScaleX - scale.ScaleY) < 0.001,
            "context menu scales down uniformly on exit");
        menu.IsOpen = true;
        Pump();
        scale = (ScaleTransform)surface.RenderTransform;
        Check(menu.IsOpen && scale.ScaleX == 1 && scale.ScaleY == 1, "rapid popup reopen resets scale on both axes");
        menu.IsOpen = false;
        Pump();
    }

    private static void VerifyRevealMotion(MainWindow window)
    {
        var motion = (CheckBox)window.FindName("ReduceMotionCheck");
        motion.IsChecked = false;
        motion.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
        ((ComboBox)window.FindName("OpticsFlow")).SelectedIndex = 1;
        ActivateFixture(window);
        var home = (TabControl)window.FindName("Pages");
        home.SelectedItem = window.FindName("HomePage");
        Pump();
        var host = (Panel)window.FindName("HomeContent");
        var button = new Button { Content = "Preview", Visibility = Visibility.Collapsed };
        MotionState.SetReveal(button, true);
        host.Children.Add(button);
        try
        {
            var set = typeof(MotionState).Assembly.GetType("StreamHub.Host.AppMotion")!
                .GetMethod("SetRevealed", BindingFlags.Static | BindingFlags.NonPublic)!;
            void Show(bool visible) => set.Invoke(null, [button, visible]);
            Show(true);
            Pump();
            Check(window.IsActive && button.IsLoaded && button.IsVisible && !ScrollActivity.GetReduceMotion(button),
                "the reveal fixture is active and motion is enabled before exit");
            Show(false);
            // A busy dispatcher can deliver a 45 ms timer after the entire 130 ms exit.
            var frame = new DispatcherFrame();
            var timeout = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
            void Sample(object? sender, EventArgs args)
            {
                if (button.Opacity < 1 || !button.IsVisible) frame.Continue = false;
            }
            timeout.Tick += (_, _) => frame.Continue = false;
            CompositionTarget.Rendering += Sample;
            timeout.Start();
            try { Dispatcher.PushFrame(frame); }
            finally { timeout.Stop(); CompositionTarget.Rendering -= Sample; }
            Check(button.IsVisible && !button.IsEnabled && !button.IsHitTestVisible && button.Opacity is > 0 and < 1,
                $"exit must fade with input disabled (visible={button.IsVisible}, enabled={button.IsEnabled}, hit test={button.IsHitTestVisible}, opacity={button.Opacity})");
            Show(true);
            Pump();
            Check(button.IsVisible && button.IsEnabled && button.IsHitTestVisible && button.Opacity == 1,
                $"reversing a reveal restores input and visibility (visible={button.IsVisible}, enabled={button.IsEnabled}, hit test={button.IsHitTestVisible}, opacity={button.Opacity})");
            Show(false);
            Pump();
            Check(button.Visibility == Visibility.Collapsed, "settled item releases its layout space");
        }
        finally { host.Children.Remove(button); }
    }

    private static void VerifyModalAndRenderer(MainWindow window, CheckBox motion, AuroraBackdrop backdrop, Action startStream)
    {
        motion.IsChecked = false;
        motion.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Primitives.ButtonBase.ClickEvent));
        ActivateFixture(window);
        Pump();
        var steps = typeof(AuroraBackdrop).GetProperty("RenderedSteps", BindingFlags.Instance | BindingFlags.NonPublic)!;
        long Count() => (long)steps.GetValue(backdrop)!;
        long before = Count();
        Pump();
        Check(Count() > before, "active idle window advances the renderer");
        Pump(3100);
        before = Count();
        Pump();
        long lastInput = (long)typeof(AuroraBackdrop).GetField("_lastActivity", BindingFlags.Instance | BindingFlags.NonPublic)!.GetValue(backdrop)!;
        Check(Count() == before, $"settled active window produces no additional aurora ticks (last input {System.Diagnostics.Stopwatch.GetElapsedTime(lastInput).TotalMilliseconds:F0} ms ago)");

        var dialog = (Grid)window.FindName("HelpDialog");
        var helper = typeof(MotionState).Assembly.GetType("StreamHub.Host.AppMotion")!
            .GetMethod("SetModalOpen", BindingFlags.Static | BindingFlags.NonPublic)!;
        void SetModal(bool open) => helper.Invoke(null, [dialog, open, false]);
        SetModal(true);
        Pump();
        Check(dialog.Visibility == Visibility.Visible && dialog.Opacity == 1, "modal entry settles at full opacity");
        SetModal(false);
        Check(dialog.Visibility == Visibility.Collapsed || !dialog.IsHitTestVisible, "closing surface cannot intercept clicks");
        SetModal(true);
        Pump();
        Check(dialog.Visibility == Visibility.Visible && dialog.IsHitTestVisible, "rapid reopening cancels the old exit");
        SetModal(false);
        Pump();
        Check(dialog.Visibility == Visibility.Collapsed, "modal exit releases the surface");

        ((ComboBox)window.FindName("OpticsFlow")).SelectedIndex = 0;
        Pump();
        before = Count();
        Pump();
        Check(Count() > before, "continuous flow is running immediately before the stream starts");
        startStream();
        window.RefreshStatusFromTray();
        Pump();
        before = Count();
        Pump();
        Check(Count() == before, "busy streaming status produces no renderer ticks");
        Console.WriteLine("Animated modal reversal and streaming renderer pause passed.");
    }

    private static bool AppMotionAvailable() => !SystemParameters.HighContrast &&
        SystemParameters.ClientAreaAnimation && SystemParameters.MenuAnimation;

    private static void Check(bool valid, string message)
    { if (!valid) throw new InvalidOperationException(message); }

    private static Color Composite(Color front, Color back)
    {
        byte Mix(byte a, byte b) => (byte)Math.Round((a * front.A + b * (255 - front.A)) / 255d);
        return Color.FromRgb(Mix(front.R, back.R), Mix(front.G, back.G), Mix(front.B, back.B));
    }

    private static double Contrast(Color a, Color b)
    {
        static double Channel(byte value)
        {
            double v = value / 255d;
            return v <= 0.04045 ? v / 12.92 : Math.Pow((v + 0.055) / 1.055, 2.4);
        }
        static double Light(Color c) => 0.2126 * Channel(c.R) + 0.7152 * Channel(c.G) + 0.0722 * Channel(c.B);
        return (Math.Max(Light(a), Light(b)) + 0.05) / (Math.Min(Light(a), Light(b)) + 0.05);
    }

    private static void Pump(int milliseconds = 225)
    {
        var frame = new DispatcherFrame();
        var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(milliseconds) };
        timer.Tick += (_, _) => { timer.Stop(); frame.Continue = false; };
        timer.Start();
        Dispatcher.PushFrame(frame);
    }

    private static void Save(Window window, string path)
    {
        window.UpdateLayout();
        var content = (FrameworkElement)window.Content;
        var bitmap = new RenderTargetBitmap((int)Math.Ceiling(content.ActualWidth),
            (int)Math.Ceiling(content.ActualHeight), 96, 96, PixelFormats.Pbgra32);
        bitmap.Render(content);
        var png = new PngBitmapEncoder();
        png.Frames.Add(BitmapFrame.Create(bitmap));
        using var output = File.Create(path);
        png.Save(output);
    }
}
