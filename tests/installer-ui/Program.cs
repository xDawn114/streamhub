using System.Reflection;
using System.Text.Json;

internal static class Program
{
    [STAThread]
    private static void Main(string[] args)
    {
        if (args.Length != 2) throw new ArgumentException("Supply fixture and evidence directories.");
        Application.SetHighDpiMode(HighDpiMode.DpiUnaware);
        Application.EnableVisualStyles();
        var fixture = Path.GetFullPath(args[0]);
        var evidence = Path.GetFullPath(args[1]);
        var root = Path.Combine(fixture, "installed");
        Directory.CreateDirectory(root);
        Directory.CreateDirectory(evidence);
        File.WriteAllText(Path.Combine(root, ".streamhub-install.json"), "{\"productId\":\"StreamHub.PC.0b1e5f94\"}");
        var assembly = Assembly.Load("InPalm.Setup");
        CheckDriverHealth(assembly);
        var deploymentType = assembly.GetType("StreamHub.Installer.Deployment", true)!;
        var cleanupExecutable = Path.Combine(fixture, "cleanup", "helper.exe");
        var cleanupStart = (System.Diagnostics.ProcessStartInfo)deploymentType.GetMethod("CreateCleanupStartInfo",
            BindingFlags.Static | BindingFlags.NonPublic)!.Invoke(null, [cleanupExecutable, 123, root])!;
        Check(cleanupStart.WorkingDirectory == Path.GetDirectoryName(cleanupExecutable), "cleanup helper runs outside the installation directory");
        Check(!cleanupStart.UseShellExecute && cleanupStart.CreateNoWindow, "cleanup helper remains silent without a shell");
        Check(cleanupStart.ArgumentList.SequenceEqual(new[] { "--quiet", "--cleanup-parent", "123", "--install-dir", root }),
            "cleanup helper retains the exact parent and installation target");
        var optionsType = assembly.GetType("StreamHub.Installer.InstallOptions", true)!;
        var windowType = assembly.GetType("StreamHub.Installer.InstallWindow", true)!;
        var locationType = assembly.GetType("StreamHub.Installer.InstallationLocation", true)!;
        const BindingFlags fields = BindingFlags.Instance | BindingFlags.NonPublic;
        var parse = optionsType.GetMethod("Parse")!;
        foreach (var arg in new[] { "--skip-driver", "--quiet", "--rollback", "--uninstall" })
            Check(!(bool)optionsType.GetProperty("CheckDisplayAfterInstall", fields)!.GetValue(parse.Invoke(null, [new[] { arg }]))!,
                arg + " never offers device repair");
        var explicitOptions = parse.Invoke(null, [new[] { "--quiet", "--install-dir", @"D:\Explicit" }])!;
        Check((bool)optionsType.GetProperty("InstallRootExplicit")!.GetValue(explicitOptions)! &&
            (string)optionsType.GetProperty("InstallRoot")!.GetValue(explicitOptions)! == @"D:\Explicit", "explicit path preserved");
        var results = new List<object>();
        foreach (var scenario in new[] { "existing", "conflict", "fresh", "incomplete", "long-conflict", "relative", "scaled" })
        {
            var options = Activator.CreateInstance(optionsType, true)!;
            using var form = (Form)Activator.CreateInstance(windowType, [options])!;
            T Field<T>(string name) => (T)windowType.GetField(name, fields)!.GetValue(form)!;
            void Invoke(string name) => windowType.GetMethod(name, fields)!.Invoke(form, null);
            var directory = Field<TextBox>("_directory");
            var selected = scenario switch
            {
                "existing" or "incomplete" or "scaled" => root,
                "relative" => "D:Relative",
                _ => Path.Combine(fixture, "new-install")
            };
            string? existingRoot = scenario is "fresh" or "relative" ? null : root;
            string? error = null;
            if (scenario == "long-conflict") existingRoot = Path.Combine(fixture, string.Concat(Enumerable.Repeat("Original-", 18)));
            var location = Activator.CreateInstance(locationType, [existingRoot, error, scenario == "incomplete"]);
            if (scenario == "incomplete") File.Delete(Path.Combine(root, ".streamhub-install.json"));
            else File.WriteAllText(Path.Combine(root, ".streamhub-install.json"), "{\"productId\":\"StreamHub.PC.0b1e5f94\"}");
            windowType.GetField("_existing", fields)!.SetValue(form, location);
            directory.Text = selected;
            Invoke("RefreshDestination");
            if (scenario == "scaled") form.Scale(new SizeF(1.5f, 1.5f));
            form.PerformLayout();
            var execute = Field<Button>("_execute");
            var status = Field<Label>("_locationStatus");
            var log = Field<TextBox>("_log");
            var driver = Field<CheckBox>("_driver");
            Check(driver.Checked && driver.Text.Contains("修复前询问") && driver.Right < form.ClientSize.Width,
                scenario + " optional repair is disclosed without clipping");
            var link = Field<LinkLabel>("_useExisting");
            var showLink = Field<bool>("_showUseExisting");
            var expected = scenario is "existing" or "fresh" or "incomplete" or "scaled";
            Check(execute.Enabled == expected, scenario + " install eligibility");
            Check(log.Top >= driver.Bottom && log.Bottom <= execute.Top - 10, scenario + " content layout");
            Check(!showLink || Field<CheckBox>("_startup").Top >= link.Bottom + 8, scenario + " repair link layout");
            using var bitmap = new Bitmap(form.ClientSize.Width, form.ClientSize.Height);
            using (var graphics = Graphics.FromImage(bitmap)) graphics.Clear(form.BackColor);
            foreach (Control control in form.Controls)
            {
                if (control == link && !showLink || control.Width <= 0 || control.Height <= 0) continue;
                control.DrawToBitmap(bitmap, control.Bounds);
            }
            bitmap.Save(Path.Combine(evidence, scenario + ".png"));
            results.Add(new { scenario, path = selected, action = execute.Text, enabled = execute.Enabled, status = status.Text });
            if (scenario == "conflict")
            {
                windowType.GetMethod("UseExistingLocation", fields)!.Invoke(form, null);
                Check(execute.Enabled && directory.Text == root && execute.Text == "更新 / 修复", "repair action restores original path");
            }
            windowType.GetField("_busy", fields)!.SetValue(form, true);
            Invoke("UpdateControls");
            Check(!execute.Enabled && !directory.Enabled && !Field<Button>("_browse").Enabled && !Field<CheckBox>("_startup").Enabled,
                scenario + " locks controls during install");
        }
        File.WriteAllText(Path.Combine(evidence, "ui-checks.json"), JsonSerializer.Serialize(new
        {
            checkedAt = DateTimeOffset.Now, shownOnDesktop = false, installationAttempted = false,
            rendering = "offscreen Windows Forms controls", scenarios = results
        }, new JsonSerializerOptions { WriteIndented = true }));
        Console.WriteLine("Installer UI checks passed.");
    }

    private static void CheckDriverHealth(Assembly assembly)
    {
        const BindingFlags methods = BindingFlags.Static | BindingFlags.NonPublic;
        var installer = assembly.GetType("StreamHub.Installer.DriverInstaller", true)!;
        var node = installer.GetNestedType("Node", BindingFlags.NonPublic)!;
        bool Matches(params string[] ids) => (bool)installer.GetMethod("MatchesAdapter", methods)!.Invoke(null, [ids])!;
        Check(Matches("other", @"ROOT\MTTVDD") && Matches("MttVDD") && !Matches(@"ROOT\MTTVDD2", "Virtual Display Driver"),
            "exact INF hardware IDs, not substrings or labels");
        const string root = @"ROOT\DISPLAY\0001", screen = @"DISPLAY\MTT1337\ABC";
        object Device(uint id, string instance, uint code = 0, uint parent = 0, bool started = true, bool legacy = false) =>
            Activator.CreateInstance(node, [id, instance, code, started, parent, legacy])!;
        Array Nodes(object[] items)
        {
            var array = Array.CreateInstance(node, items.Length);
            Array.Copy(items, array, items.Length);
            return array;
        }
        bool Allowed(object approved, object current) =>
            (bool)installer.GetMethod("CanRepair", methods)!.Invoke(null, [approved, current])!;
        object Verify(string expected, object[] adapters, object[] monitors, string? target = null)
        {
            var result = installer.GetMethod("Classify", methods)!.Invoke(null, [Nodes(adapters), Nodes(monitors)])!;
            var type = result.GetType();
            Check(type.GetProperty("Kind")!.GetValue(result)!.ToString() == expected &&
                Allowed(result, result) == (target != null) &&
                (target == null || type.GetProperty("Instance")!.GetValue(result)!.Equals(target)), "driver " + expected);
            return result;
        }
        var adapter = Device(1, root);
        var monitor = Device(2, screen, parent: 1);
        Verify("Absent", [], []);
        var ready = Verify("Ready", [adapter], [monitor, Device(3, @"DISPLAY\LCD\1", parent: 4)]);
        var changed = Verify("Ready", [adapter], [Device(5, screen, parent: 1)]);
        Check(!ready.Equals(changed), "a replacement monitor invalidates pending display settings consent");
        Verify("MissingOutput", [adapter], [], root);
        Verify("Unknown", [], [monitor]);
        Verify("Unknown", [Device(1, root, started: false)], []);
        Verify("OtherOutput", [adapter], [Device(2, screen, parent: 4)]);
        Verify("OtherOutput", [adapter], [Device(2, @"DISPLAY\MTT13370\1", parent: 1)]);
        Verify("Multiple", [adapter, Device(3, @"ROOT\DISPLAY\0002")], []);
        Verify("Multiple", [adapter], [monitor, Device(3, screen + "2", parent: 1)]);
        Verify("RestartRequired", [Device(1, root, 14)], []);
        Verify("Problem", [Device(1, root, 52)], []);
        Verify("Problem", [Device(1, root, 28, legacy: true)], []);
        Verify("Problem", [Device(1, root, 10)], [monitor]);
        foreach (uint code in new uint[] { 1, 18, 28 }) Verify("Unbound", [Device(1, root, code)], [], root);
        foreach (uint code in new uint[] { 10, 31, 43 }) Verify("StartFailed", [Device(1, root, code)], [], root);
        var disabled = Verify("Disabled", [Device(1, root, 22)], [], root);
        var child = Verify("Disabled", [adapter], [Device(2, screen, 22, 1)], screen);
        var replaced = Verify("Disabled", [Device(3, root, 22)], [], root);
        Check(!Allowed(disabled, replaced) && !Allowed(disabled, child), "approval cannot follow another device or instance");
    }

    private static void Check(bool condition, string name)
    {
        if (!condition) throw new Exception(name);
        Console.WriteLine("PASS " + name);
    }
}
