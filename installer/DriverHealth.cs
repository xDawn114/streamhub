using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;

namespace StreamHub.Installer;

internal enum DriverHealth
{
    Absent, Ready, Disabled, MissingOutput, Unbound, StartFailed, RestartRequired,
    Multiple, OtherOutput, Unknown, Problem
}

internal sealed record DriverState(DriverHealth Kind, string Instance = "", uint Code = 0, uint NodeId = 0, uint Parent = 0)
{
    internal static readonly DriverState Reboot = new(DriverHealth.RestartRequired);
    internal string Description => Kind switch
    {
        DriverHealth.Absent => "未检测到 MTT 设备，请勾选「安装副屏驱动」后重新安装。",
        DriverHealth.Ready => "已检测到 MTT 副屏驱动和一块虚拟显示器。",
        DriverHealth.Disabled => "Windows 已禁用 MTT 副屏设备（代码 22）。",
        DriverHealth.MissingOutput => "已找到 MTT 驱动，但 Windows 尚未识别到虚拟显示器。",
        DriverHealth.Unbound => $"MTT 设备的驱动安装未完成（代码 {Code}）。",
        DriverHealth.StartFailed => $"MTT 驱动未能启动（代码 {Code}）。",
        DriverHealth.RestartRequired => "Windows 需要重启电脑才能完成副屏驱动配置。",
        DriverHealth.Multiple => "检测到多个 MTT 设备，请检查虚拟显示设置，只保留一块虚拟副屏。",
        DriverHealth.OtherOutput => "虚拟显示器标识与 MTT 不匹配，请检查共享驱动的自定义显示配置。",
        DriverHealth.Problem => $"MTT 设备异常（代码 {Code}），请在设备管理器查看设备状态。",
        _ => "无法确认 MTT 设备状态，请在设备管理器检查 Virtual Display Driver。"
    };
    internal string? Action => Kind switch
    {
        DriverHealth.Disabled => "启用该设备",
        DriverHealth.MissingOutput or DriverHealth.StartFailed => "重启该虚拟显示设备",
        DriverHealth.Unbound => "为现有设备补装副屏驱动",
        _ => null
    };
}

internal static partial class DriverInstaller
{
    internal sealed record Node(uint Id, string Instance, uint Problem, bool Started, uint Parent = 0, bool Legacy = false);
    private const string MonitorPrefix = @"DISPLAY\MTT1337\";

    internal static DriverState Classify(Node[] adapters, Node[] monitors)
    {
        var outputs = monitors.Where(m => m.Instance.StartsWith(MonitorPrefix, StringComparison.OrdinalIgnoreCase)).ToArray();
        if (adapters.Length > 1 || outputs.Length > 1) return new(DriverHealth.Multiple);
        if (adapters.Length == 0) return new(outputs.Length == 0 ? DriverHealth.Absent : DriverHealth.Unknown);
        var adapter = adapters[0];
        if (monitors.Count(m => m.Parent == adapter.Id) != outputs.Length ||
            outputs.Any(m => m.Parent != adapter.Id)) return new(DriverHealth.OtherOutput);
        if (adapter.Problem == 14) return DriverState.Reboot;
        if (adapter.Problem == 22 && outputs.Length == 0)
            return new(DriverHealth.Disabled, adapter.Instance, 22, adapter.Id);
        if (adapter.Problem != 0)
        {
            var kind = adapter.Problem switch
            {
                1 or 18 or 28 when outputs.Length == 0 && !adapter.Legacy => DriverHealth.Unbound,
                10 or 31 or 43 when outputs.Length == 0 => DriverHealth.StartFailed,
                _ => DriverHealth.Problem
            };
            return new(kind, adapter.Instance, adapter.Problem, adapter.Id);
        }
        if (!adapter.Started) return new(DriverHealth.Unknown);
        if (outputs.Length == 0) return new(DriverHealth.MissingOutput, adapter.Instance, 0, adapter.Id);
        var monitor = outputs[0];
        return monitor.Problem switch
        {
            14 => DriverState.Reboot,
            22 => new(DriverHealth.Disabled, monitor.Instance, 22, monitor.Id, monitor.Parent),
            0 when monitor.Started => new(DriverHealth.Ready, monitor.Instance, 0, monitor.Id, monitor.Parent),
            0 => new(DriverHealth.Unknown),
            _ => new(DriverHealth.Problem, monitor.Instance, monitor.Problem)
        };
    }

    internal static DriverState Inspect()
    {
        try { return Classify(ReadPresent(null), ReadPresent("DISPLAY")); }
        catch (Win32Exception) { return new(DriverHealth.Unknown); }
    }

    internal static bool MatchesAdapter(string[] ids) =>
        ids.Contains(HardwareId, StringComparer.OrdinalIgnoreCase) || ids.Contains("MttVDD", StringComparer.OrdinalIgnoreCase);

    private static Node[] ReadPresent(string? enumerator)
    {
        const uint presentAllClasses = 0x02 | 0x04;
        var set = SetupDiGetClassDevsW(IntPtr.Zero, enumerator, IntPtr.Zero, presentAllClasses);
        if (set == new IntPtr(-1)) throw new Win32Exception();
        try
        {
            var list = new List<Node>();
            var ids = new byte[65536];
            var instance = new StringBuilder(200);
            for (uint i = 0; ; i++)
            {
                var device = new DeviceInfoData { Size = (uint)Marshal.SizeOf<DeviceInfoData>() };
                if (!SetupDiEnumDeviceInfo(set, i, ref device))
                {
                    if (Marshal.GetLastWin32Error() == 259) break;
                    throw new Win32Exception();
                }
                uint parent = 0;
                bool legacy = false;
                if (enumerator == null)
                {
                    // An unbound device may have no Display class. Never match its localized label or a partial ID.
                    if (!SetupDiGetDeviceRegistryPropertyW(set, ref device, 1, out var type, ids, (uint)ids.Length, out var length))
                    {
                        if (Marshal.GetLastWin32Error() == 13) continue;
                        throw new Win32Exception();
                    }
                    if (type != 7 || length % 2 != 0) throw new Win32Exception(13);
                    var hardware = Encoding.Unicode.GetString(ids, 0, (int)length).Split('\0');
                    if (!MatchesAdapter(hardware)) continue;
                    legacy = !hardware.Contains(HardwareId, StringComparer.OrdinalIgnoreCase);
                }
                else if (CM_Get_Parent(out parent, device.DeviceInstance, 0) != 0) throw new Win32Exception(13);

                if (!SetupDiGetDeviceInstanceIdW(set, ref device, instance, (uint)instance.Capacity, out _)) throw new Win32Exception();
                if (CM_Get_DevNode_Status(out var status, out var problem, device.DeviceInstance, 0) != 0) throw new Win32Exception(13);
                list.Add(new(device.DeviceInstance, instance.ToString(), (status & 0x400) != 0 ? problem : 0,
                    (status & 8) != 0, parent, legacy));
            }
            return list.ToArray();
        }
        finally { SetupDiDestroyDeviceInfoList(set); }
    }

    internal static DriverState WaitForDisplay()
    {
        var state = Inspect();
        for (int i = 0; i < 16 && state.Kind is not (DriverHealth.Ready or DriverHealth.RestartRequired); i++)
        {
            Thread.Sleep(250);
            state = Inspect();
        }
        return state;
    }

    internal static bool CanRepair(DriverState approved, DriverState current) =>
        approved.Action != null && approved.Instance.Length != 0 && current == approved;

    internal static DriverState Repair(DriverState approved, string package, Action ensureDefaults)
    {
        var current = Inspect();
        if (!CanRepair(approved, current)) return current;
        if (current.Kind == DriverHealth.Unbound)
        {
            ensureDefaults();
            if (BindDriver(Path.Combine(package, "MttVDD.inf"), newDevice: false)) return DriverState.Reboot;
        }
        else
        {
            var start = new ProcessStartInfo(Path.Combine(Environment.SystemDirectory, "pnputil.exe"))
            {
                UseShellExecute = false, CreateNoWindow = true,
                ArgumentList = { current.Kind == DriverHealth.Disabled ? "/enable-device" : "/restart-device", current.Instance }
            };
            using var process = Process.Start(start) ?? throw new IOException("无法启动 Windows 设备管理工具。");
            if (!process.WaitForExit(30000)) throw new TimeoutException("Windows 仍在处理设备，请稍后检查设备状态。");
            if (process.ExitCode == 3010) return DriverState.Reboot;
            if (process.ExitCode != 0) throw new Win32Exception(process.ExitCode);
        }
        return WaitForDisplay();
    }

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, ExactSpelling = true, SetLastError = true)]
    private static extern IntPtr SetupDiGetClassDevsW(IntPtr guid, string? enumerator, IntPtr window, uint flags);
    [DllImport("setupapi.dll", SetLastError = true)]
    private static extern bool SetupDiEnumDeviceInfo(IntPtr set, uint index, ref DeviceInfoData device);
    [DllImport("setupapi.dll", ExactSpelling = true, SetLastError = true)]
    private static extern bool SetupDiGetDeviceRegistryPropertyW(IntPtr set, ref DeviceInfoData device, uint property,
        out uint type, [Out] byte[] bytes, uint size, out uint required);
    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, ExactSpelling = true, SetLastError = true)]
    private static extern bool SetupDiGetDeviceInstanceIdW(IntPtr set, ref DeviceInfoData device, StringBuilder instance, uint size, out uint required);
    [DllImport("cfgmgr32.dll")]
    private static extern uint CM_Get_DevNode_Status(out uint status, out uint problem, uint node, uint flags);
    [DllImport("cfgmgr32.dll")]
    private static extern uint CM_Get_Parent(out uint parent, uint node, uint flags);
}
