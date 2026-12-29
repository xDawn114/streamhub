using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.ServiceProcess;
using Microsoft.Win32;
using StreamHub.Host.Runtime;

namespace StreamHub.Host;

internal static class TrayService
{
    internal static bool OwnsRegistration(string? command, string root)
    {
        string executable = Path.Combine(root, "service", "InPalm.Service.exe");
        return command?.StartsWith($"\"{executable}\" --root \"{Path.TrimEndingDirectorySeparator(root)}\" --data \"",
            StringComparison.OrdinalIgnoreCase) == true;
    }

    private static bool InstalledHere() => OwnsRegistration(
        Registry.GetValue(@"HKEY_LOCAL_MACHINE\SYSTEM\CurrentControlSet\Services\" + RuntimeProtocol.ServiceName,
            "ImagePath", null) as string, AppContext.BaseDirectory);

    internal static bool IsStopped()
    {
        try
        {
            using var service = new ServiceController(RuntimeProtocol.ServiceName);
            return InstalledHere() && service.Status == ServiceControllerStatus.Stopped;
        }
        catch (Exception ex) when (ex is Win32Exception or InvalidOperationException or IOException
            or UnauthorizedAccessException or System.Security.SecurityException) { return false; }
    }

    // SCM shutdown drains the service-owned sessions and jobs. The runtime's "stop"
    // and "network-restore" commands would also change persistent user preferences.
    internal static async Task<string?> Change(bool start)
    {
        string action = start ? "启动" : "停止";
        try
        {
            if (!InstalledHere()) return "未能核实此安装的后台服务，请在原位置修复 InPalm。";
            using var service = new ServiceController(RuntimeProtocol.ServiceName);
            var target = start ? ServiceControllerStatus.Running : ServiceControllerStatus.Stopped;
            var pending = start ? ServiceControllerStatus.StartPending : ServiceControllerStatus.StopPending;
            var state = service.Status;
            if (state == target) return null;
            RuntimeStatus? before = !start && state == ServiceControllerStatus.Running
                ? (await new RuntimeClient().GetStatusAsync()).Status : null;
            if (state != pending)
            {
                using var control = Process.Start(Command(start));
                if (control is null) return "无法打开 Windows 服务控制程序。";
                await control.WaitForExitAsync().WaitAsync(TimeSpan.FromSeconds(40));
                service.Refresh();
                if (control.ExitCode != 0 && service.Status != target && service.Status != pending)
                    return $"Windows 未能{action} InPalm 后台服务（{control.ExitCode}），请检查服务状态后重试。";
            }
            service.WaitForStatus(target, TimeSpan.FromSeconds(40));
            if (start) return null;
            for (int i = 0; i < 20; i++)
            {
                var remaining = Remaining(before, IsRunning);
                if (remaining.Length == 0) break;
                if (i == 19) return remaining + "仍在运行，请稍后重试。";
                await Task.Delay(100);
            }
            service.Refresh();
            return service.Status == target ? null : "后台服务已重新启动，请检查服务状态后重试。";
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223) { return "已取消管理员确认，界面将保留。"; }
        catch (Exception ex) when (ex is System.TimeoutException or System.ServiceProcess.TimeoutException)
        { return $"等待 InPalm 后台服务{action}超时，请稍后重试。"; }
        catch (Exception ex) when (ex is Win32Exception or InvalidOperationException or IOException
            or UnauthorizedAccessException or System.Security.SecurityException)
        { return $"未能确认 InPalm 后台服务已{action}：{ex.Message}"; }
    }

    internal static ProcessStartInfo Command(bool start) => new(Path.Combine(Environment.SystemDirectory, "sc.exe"))
    {
        UseShellExecute = true, Verb = "runas", WindowStyle = ProcessWindowStyle.Hidden,
        ArgumentList = { start ? "start" : "stop", RuntimeProtocol.ServiceName }
    };

    internal static string Remaining(RuntimeStatus? status, Func<int, bool> running)
    {
        var items = new List<string>();
        if (status?.Remote.ProcessId is int remote && running(remote)) items.Add("远程桌面");
        if (status?.Tablet.ProcessId is int tablet && running(tablet)) items.Add("副屏");
        if (status?.Network.ProcessId is int network && running(network)) items.Add("内置组网");
        return string.Join("、", items);
    }

    private static bool IsRunning(int id)
    {
        try { using var process = Process.GetProcessById(id); return !process.HasExited; }
        catch (ArgumentException) { return false; } // Already gone from the process table.
    }
}
