using System.IO;
using System.Text.Json;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Automation.Peers;
using System.Windows.Automation.Provider;
using System.Windows.Controls;
using System.Windows.Threading;
using StreamHub.Host;
using StreamHub.Host.Runtime;

internal static class Program
{
    [STAThread] static void Main(string[] args)
    {
        string root = Path.GetFullPath(args.Single());
        Directory.CreateDirectory(root);
        var app = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
        var checks = new List<string>();
        var snapshots = new List<object>();
        var now = DateTimeOffset.UtcNow;
        var runtime = new RuntimeClient((request, _) =>
        {
            string? payload = request.Command switch
            {
                "control-device-list" => JsonSerializer.Serialize(new ControlDeviceList(false, []), RuntimeProtocol.JsonOptions),
                "files-status" => JsonSerializer.Serialize(new TransferSnapshot(new(), [], []), RuntimeProtocol.JsonOptions),
                "network-config" => "{\"provider\":\"lan\",\"serverUrl\":\"\",\"manualAddresses\":\"\"}",
                "binding-status" => JsonSerializer.Serialize(new LocalBindingSnapshot(null, null, null), RuntimeProtocol.JsonOptions),
                _ => null
            };
            var status = new RuntimeStatus("fixture", "fixture", new("remote", false, true, null, 48989, false, "idle"),
                new("tablet", false, false, null, 49089, false, "idle"), new(false, false, null, "idle"), "fixture", root, now);
            return Task.FromResult(new RuntimeResponse(true, "fixture", status, payload));
        });
        var window = new MainWindow(runtime, Path.Combine(root, "preferences.json"))
            { Left = -20000, Top = -20000, ShowActivated = false, ShowInTaskbar = false };
        void Check(bool passed, string label)
        {
            if (!passed) throw new Exception(label);
            checks.Add(label);
        }
        window.Loaded += (_, _) => window.Dispatcher.BeginInvoke(DispatcherPriority.ApplicationIdle, new Action(() =>
        {
            try
            {
                var pages = (TabControl)window.FindName("Pages");
                var categories = (TabControl)window.FindName("SettingsCategories");
                var windowPeer = UIElementAutomationPeer.CreatePeerForElement(window)!;
                pages.SelectedItem = window.FindName("SettingsPage");
                window.UpdateLayout(); Pump();
                var peers = Walk(windowPeer).ToArray();
                Check(peers.Any(p => p.GetAutomationId() == "SettingsCategories"),
                    "Window automation tree reaches the settings categories through Pages");
                var pagesPeer = peers.Single(p => p.GetAutomationId() == "Pages");
                Check(pagesPeer.GetAutomationControlType() == AutomationControlType.Pane,
                    "Content-only page host has pane semantics instead of phantom tabs");
                var categoryPeer = peers.Single(p => p.GetAutomationId() == "SettingsCategories");
                var tabs = categoryPeer.GetChildren()!.Where(p => p.GetAutomationControlType() == AutomationControlType.TabItem).ToArray();
                Check(tabs.Length == 6 && tabs.All(p => p.IsControlElement() && !string.IsNullOrWhiteSpace(p.GetName())),
                    "All six settings tabs expose accessible names and control elements");
                string[] expectedIds = ["PreventSleepChoice", "ThemeChoice", "PrivacyModeCheck", "PublicLanAccessCheck", "OrientationBox", "CheckUpdateButton"];
                for (int i = 0; i < tabs.Length; i++)
                {
                    var selection = (ISelectionItemProvider)tabs[i].GetPattern(PatternInterface.SelectionItem)!;
                    selection.Select(); window.UpdateLayout(); Pump();
                    Check(categories.SelectedIndex == i && selection.IsSelected,
                        $"Settings tab {i} can be selected through its automation pattern");
                    var selectedPeers = Walk(windowPeer).ToArray();
                    if (expectedIds[i].Length > 0)
                    {
                        var expected = (FrameworkElement)window.FindName(expectedIds[i]);
                        string expectedName = AutomationProperties.GetName(expected);
                        Check(selectedPeers.Any(p => p.GetAutomationId() == expectedIds[i] ||
                            expectedName.Length > 0 && p.GetName() == expectedName),
                            $"Selected category {i} exposes its actual controls");
                    }
                    if (i != 1)
                        Check(!selectedPeers.Any(p => p.GetAutomationId() == "ThemeChoice"),
                            $"Category {i} does not expose stale appearance content");
                    else
                    {
                        bool Has(string id) => Walk(windowPeer).Any(p => p.GetAutomationId() == id && p.IsControlElement() && !p.IsOffscreen());
                        string[] basics = ["ThemeChoice", "TextureChoice"];
                        string[] tuning = ["OpticsPalette", "OpticsPrimary", "OpticsSecondary", "OpticsHighlight", "OpticsShimmer", "OpticsLocation", "OpticsPreview", "OpticsIntensity", "OpticsStrength", "OpticsSpeed"];
                        string[] advanced = ["ReduceMotionCheck", "OpticsEnabled", "OpticsFlow", "OpticsFrost", "OpticsReveal", "OpticsTune"];
                        Check(basics.All(Has), "Appearance exposes only theme and background texture on its first layer");
                        Check(!advanced.Any(Has) && !tuning.Any(Has), "Optional advanced appearance starts collapsed and hides all tuning controls");
                        var group = selectedPeers.Single(p => p.GetAutomationId() == "AppearanceAdvanced");
                        var expander = (IExpandCollapseProvider)group.GetPattern(PatternInterface.ExpandCollapse)!;
                        Check(group.GetName() == "高级外观（可选）" && expander.ExpandCollapseState == ExpandCollapseState.Collapsed,
                            "Optional appearance exposes its name and collapsed state");
                        expander.Expand(); window.UpdateLayout(); Pump();
                        Check(Has("ReduceMotionCheck") && Has("OpticsEnabled") && !Has("OpticsFlow"),
                            "Pure mode offers reduced motion without showing inactive effects");
                        var enable = (IToggleProvider)Walk(windowPeer).Single(p => p.GetAutomationId() == "OpticsEnabled").GetPattern(PatternInterface.Toggle)!;
                        enable.Toggle(); window.UpdateLayout(); Pump();
                        Check(advanced.All(Has), $"Opening advanced appearance exposes all existing controls; missing: {string.Join(", ", advanced.Where(id => !Has(id)))}");
                        Check(!tuning.Any(Has), "Default collapsed tuning does not expose hidden controls");
                        var toggle = (IToggleProvider)Walk(windowPeer).Single(p => p.GetAutomationId() == "OpticsTune").GetPattern(PatternInterface.Toggle)!;
                        toggle.Toggle(); window.UpdateLayout(); Pump();
                        Check(tuning.All(Has), $"Opening tuning exposes all of its controls; missing: {string.Join(", ", tuning.Where(id => !Has(id)))}");
                        toggle.Toggle(); window.UpdateLayout(); Pump();
                        Check(!tuning.Any(Has), "Closing tuning removes its controls from the automation tree again");
                        expander.Collapse(); window.UpdateLayout(); Pump(360);
                        Check(!advanced.Any(Has) && !tuning.Any(Has), "Closing advanced appearance hides its controls from the automation tree");
                    }
                    snapshots.Add(new { category = tabs[i].GetName(), controls = selectedPeers.Select(p =>
                        new { id = p.GetAutomationId(), name = p.GetName(), type = p.GetAutomationControlType().ToString() }).ToArray() });
                }
                foreach (string page in new[] { "HomePage", "FilesPage", "SettingsPage" })
                {
                    pages.SelectedItem = window.FindName(page); window.UpdateLayout(); Pump();
                    var current = Walk(windowPeer).ToArray();
                    Check(current.Any(p => p.GetAutomationId() == (page == "FilesPage" ? "SendFileButton" : page == "HomePage" ? "RefreshDeviceCardsButton" : "SettingsCategories")),
                        $"Navigation to {page} refreshes the reachable automation content");
                    if (page != "SettingsPage")
                        Check(!current.Any(p => p.GetAutomationId() == "SettingsCategories"),
                            $"Navigation to {page} removes the old settings subtree");
                }
                File.WriteAllText(Path.Combine(root, "result.json"), JsonSerializer.Serialize(new
                    { passed = true, checkedAt = DateTimeOffset.Now, count = checks.Count, checks, snapshots,
                      installedServiceCalls = 0, operatingSystemInputSent = false }, new JsonSerializerOptions { WriteIndented = true }));
                Console.WriteLine($"PASS {checks.Count} focused automation-peer checks.");
            }
            catch (Exception ex)
            {
                File.WriteAllText(Path.Combine(root, "result.json"), JsonSerializer.Serialize(new
                    { passed = false, checkedAt = DateTimeOffset.Now, checks, error = ex.ToString() }, new JsonSerializerOptions { WriteIndented = true }));
                Console.Error.WriteLine(ex); Environment.ExitCode = 1;
            }
            finally { window.DisposeWindow(); app.Shutdown(); }
        }));
        window.Show(); app.Run();
    }

    static IEnumerable<AutomationPeer> Walk(AutomationPeer peer)
    {
        yield return peer;
        foreach (var child in peer.GetChildren() ?? [])
            foreach (var descendant in Walk(child)) yield return descendant;
    }

    static void Pump(int milliseconds = 40)
    {
        var frame = new DispatcherFrame();
        var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(milliseconds) };
        timer.Tick += (_, _) => { timer.Stop(); frame.Continue = false; };
        timer.Start(); Dispatcher.PushFrame(frame);
    }
}
