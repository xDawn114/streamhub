using System.Diagnostics;
using System.IO.Compression;
using System.Reflection;
using System.Security.Cryptography;
using System.ServiceProcess;
using System.Text;
using System.Text.Json;
using System.Xml.Linq;
using Microsoft.Win32;
using StreamHub.Host.Networking;

namespace StreamHub.Installer;

internal sealed partial class Deployment
{
    private const string ProductId = InstallationLocation.ProductId;
    private const string ServiceName = InstallationLocation.ServiceName;
    private const string UninstallKey = InstallationLocation.UninstallKey;
    private const string Marker = InstallationLocation.Marker;
    private readonly InstallOptions _options;
    private readonly Action<string> _progress;
    private readonly string _dataRoot = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "StreamHub");
    private readonly string _root;
    private readonly string _ownerSid = InstallationSecurity.InteractiveOwnerSid();
    private bool _dataProtected;

    internal Deployment(InstallOptions options, Action<string> progress)
    {
        _options = options;
        _progress = progress;
        _root = ValidateRoot(options.InstallRoot);
    }

    public void Install()
    {
        if (_root.Any(character => character > 127))
            throw new IOException("内置串流引擎需要英文安装路径，请使用 C:\\Program Files\\StreamHub 或其他英文文件夹。软件入口和界面仍为中文。");
        using var payload = Assembly.GetExecutingAssembly().GetManifestResourceStream("StreamHub.Payload.zip")
            ?? throw new InvalidOperationException("此文件为卸载程序，不包含安装资源。请运行“InPalm-Windows-Setup.exe”。");
        var location = InstallationLocation.Read();
        location.ValidateDestination(_root);
        var existing = location.CanRepair || InstallationLocation.HasProductMarker(_root);
        var complete = InstallationLocation.HasProductMarker(_root);
        ValidateServiceOwnership();
        EnsureProtectedData();
        var catalog = new RollbackCatalog(Path.Combine(_dataRoot, "installer"), _root);
        var transaction = catalog.CreateTransaction(ProductVersion.Name + "." + ProductVersion.Code);
        var work = Path.Combine(_dataRoot, "installer", transaction);
        var stage = Path.Combine(work, "stage");
        var backup = Path.Combine(work, "backup");
        // Preparation and the idle check can fail before replacement starts.
        using var stageCleanup = new StageCleanup(stage);
        Directory.CreateDirectory(stage);
        Log("正在验证和展开安装资源……");
        Extract(payload, stage);
        VerifyManifest(stage);
        Stage("payload-ready");
        using var maintenance = _options.RequireIdle ? AcquireMaintenance() : null;
        var serviceWasRunning = ServiceRunning();
        var startupWasEnabled = IsStartupRegistered();
        var committed = false;
        var filesTouched = false;
        var canRollback = false;
        var files = new InstallationFiles(_root, stage, backup);
        RollbackRecord? rollbackRecord = null;
        try
        {
            Log("正在更新InPalm程序……");
            Stage("stopping");
            StopOwnedProcesses();
            Stage("backup");
            files.Snapshot();
            canRollback = files.CanRollback;
            if (canRollback) rollbackRecord = catalog.Capture(transaction);
            filesTouched = true;
            Stage("replacing");
            files.Apply();
            File.WriteAllText(Path.Combine(_root, Marker), JsonSerializer.Serialize(new { productId = ProductId, version = ProductVersion.Name, versionCode = ProductVersion.Code, installedUtc = DateTimeOffset.UtcNow, root = _root }), Encoding.UTF8);
            RegisterService();
            ConfigureFirewall(true, captureUpgrade: existing);
            ConfigureStartup(_options.AutoStart);
            RegisterShortcuts();
            RegisterUninstall();
            if (_options.InstallDriver) EnsureDriver();
            Log("正在启动InPalm后台……");
            Stage("starting");
            using (var service = new ServiceController(ServiceName))
            {
                if (service.Status != ServiceControllerStatus.Running) service.Start();
                service.WaitForStatus(ServiceControllerStatus.Running, TimeSpan.FromSeconds(35));
            }
            if (rollbackRecord is not null) catalog.Commit(rollbackRecord);
            committed = true;
            WaitForEncoderPrewarm();
            Log("安装完成：" + _root);
            if (canRollback) Log("上个版本备份：" + backup);
            else if (existing) Log("缺失的程序文件已补齐，账号、绑定和设置已保留。");
        }
        catch
        {
            Log("安装未完成，正在恢复原状态……");
            try
            {
                StopOwnedProcesses();
                if (filesTouched) files.Restore();
                if (existing)
                {
                    if (complete && filesTouched)
                    {
                        RegisterService();
                        ConfigureStartup(startupWasEnabled);
                        RegisterShortcuts();
                        RegisterUninstall();
                    }
                    RestoreUpgradeFirewall();
                    if (serviceWasRunning && !ServiceRunning()) using (var service = new ServiceController(ServiceName)) service.Start();
                }
                else
                {
                    Run("sc.exe", ["delete", ServiceName], [0, 1060, 1072]);
                    ConfigureFirewall(false);
                    ConfigureStartup(false);
                    Registry.LocalMachine.DeleteSubKeyTree(UninstallKey, false);
                    DeleteShortcuts();
                }
            }
            catch (Exception rollback) { Log("自动恢复需要检查：" + rollback.Message); }
            throw;
        }
        finally
        {
            if (committed && !canRollback && Directory.Exists(work)) Directory.Delete(work, true);
        }
        if (committed) catalog.Prune(Log);
    }

    private sealed class StageCleanup(string path) : IDisposable
    {
        public void Dispose()
        {
            if (Directory.Exists(path)) Directory.Delete(path, true);
        }
    }

    public void Uninstall()
    {
        ValidateExisting(true);
        using (var registered = Registry.LocalMachine.OpenSubKey(UninstallKey))
            if (!string.Equals(registered?.GetValue("InstallLocation") as string, _root, StringComparison.OrdinalIgnoreCase))
                throw new IOException("此位置不是已登记的InPalm安装目录，卸载已停止。");
        ValidateServiceOwnership();
        Log("正在停止InPalm后台……");
        StopOwnedProcesses();
        RestoreLegacyNetwork();
        Run("sc.exe", ["delete", ServiceName], [0, 1060, 1072]);
        ConfigureFirewall(false);
        ConfigureStartup(false);
        DeleteShortcuts();
        Registry.LocalMachine.DeleteSubKeyTree(UninstallKey, false);
        var executable = Environment.ProcessPath ?? throw new InvalidOperationException("无法取得卸载程序路径。");
        if (Path.GetFullPath(executable).StartsWith(_root + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase))
        {
            var cleanupRoot = Path.Combine(Path.GetTempPath(), "StreamHubUninstall", Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(cleanupRoot);
            var cleanup = Path.Combine(cleanupRoot, "卸载清理.exe");
            File.Copy(executable, cleanup);
            Process.Start(CreateCleanupStartInfo(cleanup, Environment.ProcessId, _root));
        }
        else DeleteOwnedTree(_root);
        Log("程序已卸载；共享显示驱动、设备绑定和设置保留在原位置。");
    }

    internal void VerifyPackage()
    {
        using var payload = Assembly.GetExecutingAssembly().GetManifestResourceStream("StreamHub.Payload.zip")
            ?? throw new InvalidOperationException("此程序不包含安装资源。");
        var stage = Path.Combine(Path.GetTempPath(), "StreamHubVerify", Guid.NewGuid().ToString("N"));
        try { Directory.CreateDirectory(stage); Extract(payload, stage); VerifyManifest(stage); }
        finally { if (Directory.Exists(stage)) Directory.Delete(stage, true); }
    }

    private void ValidateExisting(bool mustExist)
    {
        var marker = Path.Combine(_root, Marker);
        if (File.Exists(marker))
        {
            using var json = JsonDocument.Parse(File.ReadAllText(marker));
            if (json.RootElement.GetProperty("productId").GetString() != ProductId) throw new IOException("此文件夹不属于InPalm，操作已停止。");
        }
        else if (mustExist || (Directory.Exists(_root) && Directory.EnumerateFileSystemEntries(_root).Any()))
            throw new IOException("请选择空文件夹或原安装目录。当前选择：" + _root);
    }

    internal static string ValidateRoot(string root)
    {
        if (string.IsNullOrWhiteSpace(root) || !Path.IsPathFullyQualified(root)) throw new IOException("请选择完整的安装路径。");
        var full = Path.GetFullPath(root).TrimEnd(Path.DirectorySeparatorChar);
        var forbidden = new[] { Path.GetPathRoot(full), Environment.GetFolderPath(Environment.SpecialFolder.Windows), Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86), Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData) };
        if (forbidden.Any(p => string.Equals(p?.TrimEnd(Path.DirectorySeparatorChar), full, StringComparison.OrdinalIgnoreCase))) throw new IOException("安装位置必须是专用子文件夹，不能选择磁盘或系统文件夹本身。");
        for (var p = new DirectoryInfo(full); p is not null; p = p.Parent)
            if (p.Exists && p.Attributes.HasFlag(FileAttributes.ReparsePoint)) throw new IOException("安装位置不能经过目录链接。");
        return full;
    }

    private void ValidateServiceOwnership()
    {
        using var key = Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Services\" + ServiceName);
        if (key is null) return;
        var serviceRoot = InstallationLocation.ServiceRoot(key.GetValue("ImagePath") as string);
        if (serviceRoot is null) throw new IOException("无法识别现有后台服务的位置，请先修复原安装。");
        if (!InstallationLocation.Same(serviceRoot, _root))
            throw new IOException("后台服务位于：" + serviceRoot + "\r\n请使用原位置更新或修复。");
    }

    private void RegisterService()
    {
        var exe = ProductExecutable("service/InPalm.Service.exe", "service/串流中心后台.exe");
        if (!File.Exists(exe)) throw new FileNotFoundException("安装资源缺少后台服务。", exe);
        using var key = Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Services\" + ServiceName);
        var command = "\"" + exe + "\" --root \"" + _root + "\" --data \"" + _dataRoot + "\"";
        Run("sc.exe", [key is null ? "create" : "config", ServiceName, "binPath=", command, "start=", "auto", "DisplayName=", "InPalm后台"]);
        Run("sc.exe", ["description", ServiceName, "管理内置串流、远程连接与平板副屏；关闭界面后继续待机。"]);
        Run("sc.exe", ["failure", ServiceName, "reset=", "86400", "actions=", "restart/5000/restart/15000/restart/60000"]);
    }

    private string DesktopExecutable => ProductExecutable("InPalm.exe", "我控制.exe");
    private string UninstallExecutable => ProductExecutable("InPalm.Uninstall.exe", "卸载串流中心.exe");
    private string ProductExecutable(string current, string legacy)
    {
        var path = Path.GetFullPath(Path.Combine(_root, current));
        var fallback = Path.GetFullPath(Path.Combine(_root, legacy));
        return File.Exists(path) || !File.Exists(fallback) ? path : fallback;
    }

    private bool ServiceRunning()
    {
        try { using var service = new ServiceController(ServiceName); return service.Status == ServiceControllerStatus.Running; }
        catch { return false; }
    }

    private void StopOwnedProcesses()
    {
        try
        {
            using var service = new ServiceController(ServiceName);
            if (service.Status != ServiceControllerStatus.Stopped)
            {
                service.Stop();
                service.WaitForStatus(ServiceControllerStatus.Stopped, TimeSpan.FromSeconds(35));
            }
        }
        catch (InvalidOperationException) { }
        var ownedExecutables = new[]
        {
            Path.Combine(_root, "InPalm.exe"),
            Path.Combine(_root, "我控制.exe"),
            Path.Combine(_root, "梨子控制.exe"),
            Path.Combine(_root, "串流中心.exe"),
            // Keep recognizing the old layout while upgrading so a stale worker
            // cannot survive the switch to isolated per-profile directories.
            Path.Combine(_root, "components", "streaming", "sunshine.exe"),
            Path.Combine(_root, "components", "streaming", "remote", "sunshine.exe"),
            Path.Combine(_root, "components", "streaming", "tablet", "sunshine.exe"),
            Path.Combine(_root, "components", "network", "tailscaled.exe")
        };
        foreach (var process in Process.GetProcesses())
        {
            using (process)
            {
                try
                {
                    if (process.Id != Environment.ProcessId && ownedExecutables.Contains(process.MainModule?.FileName, StringComparer.OrdinalIgnoreCase))
                    { process.Kill(true); process.WaitForExit(10000); }
                }
                catch (System.ComponentModel.Win32Exception) { }
                catch (InvalidOperationException) { }
            }
        }
    }

    private static readonly string[] StartupNames = ["InPalm", "我控制", "梨子控制", "串流中心", "StreamHub"];
    private bool IsStartupRegistered()
    {
        using var key = Registry.Users.OpenSubKey(_ownerSid + @"\SOFTWARE\Microsoft\Windows\CurrentVersion\Run");
        return StartupNames.Any(name => key?.GetValue(name) is string);
    }

    private void ConfigureStartup(bool enabled)
    {
        using (var machine = Registry.LocalMachine.OpenSubKey(@"SOFTWARE\Microsoft\Windows\CurrentVersion\Run", true))
        {
            foreach (var name in StartupNames) machine?.DeleteValue(name, false);
        }
        using var registered = Registry.LocalMachine.OpenSubKey(UninstallKey);
        var previousSid = registered?.GetValue("StartupUserSid") as string;
        foreach (var sid in new[] { _ownerSid, previousSid }.Where(s => !string.IsNullOrEmpty(s)).Distinct())
        {
            using var run = Registry.Users.OpenSubKey(sid + @"\SOFTWARE\Microsoft\Windows\CurrentVersion\Run", true);
            foreach (var name in StartupNames) run?.DeleteValue(name, false);
        }
        if (enabled)
        {
            using var key = Registry.Users.CreateSubKey(_ownerSid + @"\SOFTWARE\Microsoft\Windows\CurrentVersion\Run");
            key.SetValue(Path.GetFileNameWithoutExtension(DesktopExecutable), "\"" + DesktopExecutable + "\" --background");
        }
    }

    private FirewallUpgradeRollback? _upgradeFirewall;

    private void ConfigureFirewall(bool enabled, bool captureUpgrade = false)
    {
        using var firewall = new WindowsProductFirewallAdapter();
        if (!enabled)
        {
            // Match both product names and product executable paths. Never remove independent
            // Sunshine/Tailscale rules, even if another installation reused a rule name.
            ProductFirewallTransaction.Apply(firewall, _root, [], []);
            return;
        }
        EnsureProtectedData();
        var store = new ProtectedNetworkAccessStore(_dataRoot);
        if (captureUpgrade) _upgradeFirewall = FirewallUpgradeRollback.Capture(_root, firewall, store);
        var manager = new NetworkAccessManager(_root, store, firewall);
        // The old service/daemon is stopped during install. The new service admits VPN traffic
        // only after its own protected LocalAPI self IPs match the current interface inventory.
        var state = manager.Refresh([], allowLegacyMigration: true);
        if (state.ConfigurationValid) _upgradeFirewall?.PolicyApplied();
        Log(state.Message);
        if (!state.ConfigurationValid || !state.FirewallApplied || state.LastError is not null)
            throw new IOException("网络访问策略没有安全完成：" + state.LastError);
    }

    private void RestoreUpgradeFirewall()
    {
        if (_upgradeFirewall is null) return; // Failure before firewall mutation requires no restoration.
        using var firewall = new WindowsProductFirewallAdapter();
        Log(_upgradeFirewall.Restore(firewall, new ProtectedNetworkAccessStore(_dataRoot)));
    }

    private void RegisterShortcuts()
    {
        DeleteShortcuts();
        var folder = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonPrograms), "InPalm");
        Directory.CreateDirectory(folder);
        dynamic shell = Activator.CreateInstance(Type.GetTypeFromProgID("WScript.Shell")!)!;
        dynamic shortcut = shell.CreateShortcut(Path.Combine(folder, "InPalm.lnk"));
        shortcut.TargetPath = DesktopExecutable;
        shortcut.WorkingDirectory = _root;
        shortcut.Description = "远程控制、串流与平板副屏";
        shortcut.Save();
        var desktop = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory);
        dynamic desktopShortcut = shell.CreateShortcut(Path.Combine(desktop, "InPalm.lnk"));
        desktopShortcut.TargetPath = DesktopExecutable;
        desktopShortcut.WorkingDirectory = _root;
        desktopShortcut.IconLocation = DesktopExecutable + ",0";
        desktopShortcut.Description = "远程控制、串流与平板副屏";
        desktopShortcut.Save();
        dynamic uninstall = shell.CreateShortcut(Path.Combine(folder, "卸载InPalm.lnk"));
        uninstall.TargetPath = UninstallExecutable;
        uninstall.Arguments = "--uninstall --install-dir \"" + _root + "\"";
        uninstall.Save();
    }

    private static void DeleteShortcuts()
    {
        foreach (var folderName in new[] { "InPalm", "我控制", "串流中心", "梨子控制" })
        {
            var folder = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonPrograms), folderName);
            foreach (var file in new[] { "InPalm.lnk", "卸载InPalm.lnk", "我控制.lnk", "卸载我控制.lnk", "串流中心.lnk", "卸载串流中心.lnk", "梨子控制.lnk", "卸载梨子控制.lnk" })
            { var path = Path.Combine(folder, file); if (File.Exists(path)) File.Delete(path); }
            if (Directory.Exists(folder) && !Directory.EnumerateFileSystemEntries(folder).Any()) Directory.Delete(folder);
        }
        var desktop = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory);
        foreach (var file in new[] { "InPalm.lnk", "我控制.lnk", "梨子控制.lnk", "串流中心.lnk" })
        {
            var path = Path.Combine(desktop, file);
            if (File.Exists(path)) File.Delete(path);
        }
    }

    private void RegisterUninstall()
    {
        using var key = Registry.LocalMachine.CreateSubKey(UninstallKey);
        key.SetValue("DisplayName", "InPalm");
        using var installed = JsonDocument.Parse(File.ReadAllText(Path.Combine(_root, Marker)));
        key.SetValue("DisplayVersion", installed.RootElement.GetProperty("version").GetString() ?? ProductVersion.Name);
        key.SetValue("Publisher", "InPalm");
        key.SetValue("InstallLocation", _root);
        key.SetValue("StartupUserSid", _ownerSid);
        key.SetValue("DisplayIcon", DesktopExecutable);
        key.SetValue("UninstallString", "\"" + UninstallExecutable + "\" --uninstall --install-dir \"" + _root + "\"");
        key.SetValue("QuietUninstallString", "\"" + UninstallExecutable + "\" --quiet --uninstall --install-dir \"" + _root + "\"");
        key.SetValue("NoModify", 1, RegistryValueKind.DWord);
        key.SetValue("NoRepair", 1, RegistryValueKind.DWord);
        key.SetValue("EstimatedSize", (int)(Directory.EnumerateFiles(_root, "*", SearchOption.AllDirectories).Sum(f => new FileInfo(f).Length) / 1024), RegistryValueKind.DWord);
    }

    private string DisplayPackage => Path.Combine(_root, "components", "display", "VDD");
    private static string DisplaySettings => Path.Combine(Path.GetPathRoot(Environment.SystemDirectory)!, "VirtualDisplayDriver");
    private bool _driverReboot;

    private void EnsureDriver()
    {
        var state = DriverInstaller.Inspect();
        if (state.Kind != DriverHealth.Absent)
        {
            Log(state.Description);
            return;
        }
        CopyDriverDefaults(DisplayPackage, DisplaySettings);
        Log("正在安装原厂签名副屏驱动；请处理 Windows 出现的驱动确认。");
        _driverReboot = DriverInstaller.Install(Path.Combine(DisplayPackage, "MttVDD.inf"));
        Log(_driverReboot ? DriverState.Reboot.Description : DriverInstaller.WaitForDisplay().Description);
    }

    internal DriverState CheckDriver() => _driverReboot ? DriverState.Reboot : DriverInstaller.Inspect();

    internal DriverState RepairDriver(DriverState approved)
    {
        var result = DriverInstaller.Repair(approved, DisplayPackage, () => CopyDriverDefaults(DisplayPackage, DisplaySettings));
        Log(result.Description);
        return result;
    }

    internal enum PanelChange { AddSizes, ReduceRates, RestoreStock }

    private const string StockProfileHash = "5AE84FE0CB8CC7AF5D0F36BF0727920AF4F1C17139DD91A8282923FB79D83023";

    private static byte[]? ReadDisplayProfile(string path)
    {
        var info = new FileInfo(path);
        if (!info.Exists || info.Length > 65536 || info.Attributes.HasFlag(FileAttributes.ReparsePoint)) return null;
        return File.ReadAllBytes(path);
    }

    private static void CopyDriverDefaults(string source, string shared)
    {
        if (Directory.Exists(shared)) return;
        CopyTree(source, shared);
        var path = Path.Combine(shared, "vdd_settings.xml");
        if (ReadDisplayProfile(path) is { } bytes && Convert.ToHexString(SHA256.HashData(bytes)) == StockProfileHash)
            File.WriteAllBytes(path, CreatePanelProfile(bytes));
    }

    internal string? OfferPanelModes(DriverState state, Func<PanelChange, bool> confirm) =>
        state.Kind is DriverHealth.Ready or DriverHealth.MissingOutput
            ? UpdatePanelProfile(DisplayPackage, DisplaySettings, state.Kind == DriverHealth.MissingOutput,
                confirm, () => CheckDriver() == state)
            : null;

    // Existing profiles are shared with other applications. Only replace byte-exact templates after consent.
    internal static string? UpdatePanelProfile(string package, string shared, bool missingOutput,
        Func<PanelChange, bool> confirm, Func<bool> deviceUnchanged)
    {
        var path = Path.Combine(shared, "vdd_settings.xml");
        byte[]? ReadCurrent()
        {
            var folder = new DirectoryInfo(shared);
            if (!folder.Exists || folder.Attributes.HasFlag(FileAttributes.ReparsePoint)) return null;
            var dll = new FileInfo(Path.Combine(shared, "MttVDD.dll"));
            if (!dll.Exists || dll.Length != 251640 || dll.Attributes.HasFlag(FileAttributes.ReparsePoint)) return null;
            using var input = dll.OpenRead();
            return Convert.ToHexString(SHA256.HashData(input)) == "C9CA837F57A98FBD43BC416A7F535A95843626E7759EAF85CF0CD7CE334DBB05"
                ? ReadDisplayProfile(path) : null;
        }
        var profile = ReadCurrent();
        if (profile is null) return null;
        var stock = ReadDisplayProfile(Path.Combine(package, "vdd_settings.xml"));
        if (stock is null || Convert.ToHexString(SHA256.HashData(stock)) != StockProfileHash) return null;
        var compact = CreatePanelProfile(stock);
        var change = Convert.ToHexString(SHA256.HashData(profile)) switch
        {
            // Original six sizes, or the original template with just 1600x720 added.
            StockProfileHash or "94A1FAD84D4F3FAAE492265C75B945494B3313AD1CAD540E7CC43A176C58AA1A"
                when !missingOutput => PanelChange.AddSizes,
            // The two 56-size templates shipped before 197 differ in the position of 1600x720.
            "EA5B5903AC524FACF62C78D4874474902B139CF1F8EDA5ADACF05B4B611D2605" or
            "1EB21F950B4E2D7312C8C6EC74B8F82F3B18FA066AABCFF48270920CF66559D7"
                when missingOutput => PanelChange.ReduceRates,
            _ when missingOutput && profile.SequenceEqual(compact) => PanelChange.RestoreStock,
            _ => (PanelChange?)null
        };
        if (change is null || !confirm(change.Value)) return null;
        var id = Guid.NewGuid().ToString("N");
        var staged = path + "." + id + ".tmp";
        var backup = path + ".inpalm-" + id + ".bak";
        void RequireUnchanged()
        {
            if (!deviceUnchanged() || ReadCurrent() is not { } current || !profile.SequenceEqual(current))
                throw new IOException("副屏设备或配置已变化，已停止修改。");
        }
        RequireUnchanged();
        bool created = false;
        try
        {
            using (var output = new FileStream(staged, FileMode.CreateNew, FileAccess.Write, FileShare.None))
            {
                created = true;
                output.Write(change == PanelChange.RestoreStock ? stock : compact);
                output.Flush(true);
            }
            RequireUnchanged();
            File.Replace(staged, path, backup);
            created = false;
            return backup;
        }
        finally { if (created) File.Delete(staged); }
    }

    private static byte[] CreatePanelProfile(byte[] stock)
    {
        var settings = XDocument.Load(new MemoryStream(stock));
        // MTT adds every global rate to every size. Specify rates per size instead of producing 392 modes.
        var root = settings.Root!;
        root.Element("global")!.Elements("g_refresh_rate").Remove();
        var resolutions = root.Element("resolutions")!;
        resolutions.RemoveNodes();
        void Add(int width, int height, params int[] extraRates) =>
            resolutions.Add(new XElement("resolution", new XElement("width", width), new XElement("height", height),
                new XElement("refresh_rate", 60), extraRates.Select(hz => new XElement("refresh_rate", hz))));

        // Keep all 56 landscape sizes. Rotation is negotiated by the display controller.
        Add(800, 600); Add(1366, 768); Add(1920, 1080, 90); Add(2560, 1440); Add(3840, 2160); Add(3096, 2064);
        Add(1200, 800, 90); Add(1248, 832, 30); Add(1728, 1152); Add(1920, 1280, 90); Add(2400, 1600, 90);
        Add(1280, 800, 90); Add(1600, 1000, 90); Add(1920, 1200, 90); Add(2560, 1600, 90);
        Add(1280, 960); Add(1600, 1200); Add(1920, 1440, 90); Add(2560, 1920);
        Add(1680, 1200); Add(1904, 1360, 90); Add(2520, 1800);
        Add(1280, 768, 90); Add(1920, 1152, 90); Add(1280, 720); Add(1600, 900);
        Add(1800, 1152, 90); Add(1820, 1196, 90); Add(2380, 1564); Add(1920, 1320, 90);
        Add(1872, 1324, 90); Add(2480, 1752);
        Add(1440, 1440, 90); Add(1552, 1440, 90); Add(1600, 1440); Add(1624, 1440, 90);
        Add(1664, 1456, 90); Add(1680, 1440, 90); Add(1680, 1400, 90); Add(1600, 1280, 90);
        Add(1440, 720, 90); Add(1920, 960, 90); Add(1776, 864, 90); Add(1900, 900, 90);
        Add(1872, 864, 90); Add(2496, 1152); Add(1848, 840, 90); Add(2464, 1120);
        Add(1600, 720, 90, 30); Add(1920, 864, 90); Add(2560, 1152);
        Add(1640, 720, 90); Add(1904, 816, 90); Add(1760, 720, 90); Add(1840, 720, 90); Add(1872, 688, 90);
        using var output = new MemoryStream();
        settings.Save(output);
        return output.ToArray();
    }

    private static void Extract(Stream stream, string destination)
    {
        using var installer = File.OpenRead(Environment.ProcessPath ?? throw new IOException("无法取得安装程序路径。"));
        using var container = StreamHub.Packaging.PayloadContainer.Open(stream, installer);
        StreamHub.Packaging.PayloadArchive.Open(container.Archive).Extract(destination);
    }

    private static void VerifyManifest(string stage)
    {
        var manifestPath = Path.Combine(stage, "组件清单.json");
        using var json = JsonDocument.Parse(File.ReadAllText(manifestPath));
        if (!json.RootElement.TryGetProperty("streamingLayout", out var layout) || layout.GetString() != "isolated-v2")
            throw new IOException("安装资源未使用独立主屏与副屏引擎布局。");
        if (File.Exists(Path.Combine(stage, "components", "streaming", "sunshine.exe")))
            throw new IOException("安装资源中不应保留共享串流引擎。");
        using var buildRecord = Assembly.GetExecutingAssembly().GetManifestResourceStream("StreamHub.Sunshine.build.json")
            ?? throw new IOException("安装器缺少固定的原生引擎构建记录。");
        var engineHash = StreamHub.Packaging.EngineIntegrity.ExpectedHash(buildRecord);
        foreach (var profile in new[] { "remote", "tablet" })
        {
            var directory = Path.Combine(stage, "components", "streaming", profile);
            using var engine = File.OpenRead(Path.Combine(directory, "sunshine.exe"));
            StreamHub.Packaging.EngineIntegrity.Verify(engine, engineHash, profile);
            if (!File.Exists(Path.Combine(directory, "zlib1.dll")) || !Directory.Exists(Path.Combine(directory, "assets")))
                throw new IOException("内置串流组件资源不完整：" + profile);
        }
        foreach (var item in json.RootElement.GetProperty("files").EnumerateArray())
        {
            var relative = item.GetProperty("path").GetString()!;
            var file = Path.GetFullPath(Path.Combine(stage, relative));
            if (!file.StartsWith(Path.GetFullPath(stage) + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase)) throw new IOException("清单包含无效路径。");
            using var content = File.OpenRead(file);
            if (content.Length != item.GetProperty("size").GetInt64()) throw new IOException("安装资源大小不符：" + relative);
            var actual = Convert.ToHexString(SHA256.HashData(content));
            if (!actual.Equals(item.GetProperty("sha256").GetString(), StringComparison.OrdinalIgnoreCase)) throw new IOException("安装资源校验失败：" + relative);
        }
    }

    private static void CopyTree(string source, string destination)
    {
        Directory.CreateDirectory(destination);
        foreach (var file in Directory.EnumerateFiles(source))
        {
            if (File.GetAttributes(file).HasFlag(FileAttributes.ReparsePoint)) throw new IOException("安装目录包含文件链接，已停止操作。");
            File.Copy(file, Path.Combine(destination, Path.GetFileName(file)), true);
        }
        foreach (var directory in Directory.EnumerateDirectories(source))
        {
            if (File.GetAttributes(directory).HasFlag(FileAttributes.ReparsePoint)) throw new IOException("安装目录包含目录链接，已停止操作。");
            CopyTree(directory, Path.Combine(destination, Path.GetFileName(directory)));
        }
    }

    private static void DeleteOwnedTree(string root)
    {
        if (!Directory.Exists(root)) return;
        VerifyNoLinks(root);
        Directory.Delete(root, true);
    }

    private static void VerifyNoLinks(string root)
    {
        if (File.GetAttributes(root).HasFlag(FileAttributes.ReparsePoint)) throw new IOException("安装目录包含链接，自动清理已停止。");
        foreach (var entry in Directory.EnumerateFileSystemEntries(root))
        {
            var attributes = File.GetAttributes(entry);
            if (attributes.HasFlag(FileAttributes.ReparsePoint)) throw new IOException("安装目录包含链接，自动清理已停止。");
            if (attributes.HasFlag(FileAttributes.Directory)) VerifyNoLinks(entry);
        }
    }

    private string Run(string file, string[] arguments, int[]? expected = null)
    {
        var start = new ProcessStartInfo(file) { UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true, RedirectStandardError = true };
        foreach (var arg in arguments) start.ArgumentList.Add(arg);
        using var process = Process.Start(start) ?? throw new IOException("无法运行安装步骤：" + file);
        var output = process.StandardOutput.ReadToEndAsync();
        var error = process.StandardError.ReadToEndAsync();
        if (!process.WaitForExit(120000)) { process.Kill(true); throw new System.TimeoutException("安装步骤等待超时：" + Path.GetFileName(file)); }
        var text = output.GetAwaiter().GetResult() + error.GetAwaiter().GetResult();
        if (!(expected ?? [0]).Contains(process.ExitCode)) throw new IOException(Path.GetFileName(file) + " 返回 " + process.ExitCode + "：" + text.Trim());
        return text;
    }

    private void Log(string message)
    {
        _progress(message);
        EnsureProtectedData();
        Directory.CreateDirectory(Path.Combine(_dataRoot, "logs"));
        File.AppendAllText(Path.Combine(_dataRoot, "logs", "安装.log"), DateTimeOffset.Now.ToString("O") + " " + message + Environment.NewLine, Encoding.UTF8);
    }

    private void EnsureProtectedData()
    {
        if (_dataProtected || _options.DataProtected) return;
        InstallationSecurity.ProtectData(_dataRoot, _ownerSid);
        _dataProtected = true;
        _options.DataProtected = true;
    }

    private void RestoreLegacyNetwork()
    {
        var handover = new NetworkHandover(_dataRoot);
        if (!handover.IsHandedOver) return;
        using var original = Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Services\Tailscale");
        if (original is null) { Log("原独立组网已被卸载，保留登录数据，不恢复已移除的服务。"); return; }
        Log("正在恢复接管前的原组网启动方式……");
        handover.RollbackAsync(_ => Task.CompletedTask).GetAwaiter().GetResult();
    }

    internal static void WriteFailure(InstallOptions options, Exception exception)
    {
        if (!options.OwnsTransaction) return;
        try { var deployment = new Deployment(options, _ => { }); deployment.Stage("failed", 1); deployment.Log(exception.ToString()); } catch { }
    }

    internal static int Cleanup(InstallOptions options)
    {
        try
        {
            var deployment = new Deployment(options, _ => { });
            deployment.ValidateExisting(true);
            try { using var parent = Process.GetProcessById(options.CleanupParent); parent.WaitForExit(60000); } catch (ArgumentException) { }
            DeleteOwnedTree(deployment._root);
            return 0;
        }
        catch { return 1; }
    }

    internal static ProcessStartInfo CreateCleanupStartInfo(string cleanup, int parentId, string installRoot)
    {
        // The helper must not keep the installation directory open as its current directory.
        var start = new ProcessStartInfo(cleanup)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            WorkingDirectory = Path.GetDirectoryName(Path.GetFullPath(cleanup))!
        };
        foreach (var arg in new[] { "--quiet", "--cleanup-parent", parentId.ToString(), "--install-dir", installRoot })
            start.ArgumentList.Add(arg);
        return start;
    }
}
