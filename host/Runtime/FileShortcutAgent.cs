using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.Text;
using System.Text.Json;
using Microsoft.Win32.SafeHandles;

namespace StreamHub.Host.Runtime;

internal static partial class FileShortcutAgent
{
    private const string SelectFiles = "请将文件资源管理器切到前台，明确选中 1 到 64 个普通文件后重试。";
    private const string Ambiguous = "无法确认当前标签页，请在资源管理器中点选文件后重试。";
    private const string Unlock = "请登录并解锁已授权用户的普通桌面，关闭安全提示后重试。";
    private sealed class Rejected(string message, bool canCopyImage = false, bool pasteUnavailable = false) : Exception(message)
    {
        public FileShortcutReport Report => new(Error: Message, CanCopyImage: canCopyImage, PasteUnavailable: pasteUnavailable);
    }

    internal static Task<int> ExecuteAsync(RuntimeClient runtime, string id, CancellationToken token) =>
        ExecuteCoreAsync(runtime, id, token, new(OrdinaryWindow, () => DateTimeOffset.UtcNow, ParseShellItem,
            SHOpenFolderAndSelectItems, System.Windows.Clipboard.SetDataObject, PublishedSequence));

    private static async Task<int> ExecuteCoreAsync(RuntimeClient runtime, string id, CancellationToken token, PathDesktop desktop)
    {
        if (!Guid.TryParseExact(id, "N", out _)) return 1;
        var claim = await runtime.SendAsync(new("file-shortcut-claim", RequestId: id), token);
        if (!claim.Success || claim.PayloadJson is null) return 1;
        var job = JsonSerializer.Deserialize<FileShortcutJob>(claim.PayloadJson, RuntimeProtocol.JsonOptions);
        if (job is null) return 1;
        FileShortcutReport report;
        try
        {
            switch (job.Action)
            {
                case "reveal" or "copy-path":
                    await RunPathAsync(runtime, id, job, token, desktop);
                    report = new();
                    break;
                case var _ when job.ExpiresAt <= DateTimeOffset.UtcNow: return 1;
                case "selection": report = new(Paths: ReadSelection()); break;
                case "focus": report = new(Target: CurrentEditor().Identity); break;
                case "paste" or "copy-image" when job.Target is not null && job.PublishedPath is not null:
                    await PasteAsync(runtime, id, job, token);
                    report = new();
                    break;
                default: return 1;
            }
        }
        catch (Rejected error) { report = error.Report; }
        catch (Exception error) when (error is ExternalException or UnauthorizedAccessException or IOException or
            InvalidOperationException or ArgumentException or System.Windows.Automation.ElementNotAvailableException or
            Microsoft.CSharp.RuntimeBinder.RuntimeBinderException)
        {
            report = new(Error: job.Action switch
            {
                "selection" => SelectFiles,
                "reveal" => RevealFailed,
                "copy-path" => "无法将文件路径复制到电脑剪贴板，请解锁电脑并关闭占用剪贴板的应用后重试。",
                _ => Refocus
            });
        }
        var completed = await runtime.SendAsync(new("file-shortcut-complete", RequestId: id, ShortcutReport: report), token);
        return completed.Success ? 0 : 1;
    }

    private const string RevealFailed = "无法在电脑文件资源管理器中定位该文件，请检查接收目录后重试。";

    private static nint ParseShellItem(string path) => SHParseDisplayName(path, 0, out var item, 0, 0) == 0 ? item : 0;

    private static void RevealFile(string path, PathDesktop desktop, Action recheck)
    {
        const uint apartmentThreaded = 2;
        if (CoInitializeEx(0, apartmentThreaded) < 0) throw new Rejected(RevealFailed);
        nint item = 0;
        try
        {
            item = desktop.Parse(path);
            if (item == 0) throw new Rejected(RevealFailed);
            recheck();
            // With cidl = 0 the absolute file PIDL selects one item in its parent, with no verb or edit flags.
            if (desktop.Select(item, 0, 0, 0) != 0) throw new Rejected(RevealFailed);
        }
        finally
        {
            Marshal.FreeCoTaskMem(item);
            CoUninitialize();
        }
    }

    [DllImport("ole32.dll")] private static extern int CoInitializeEx(nint reserved, uint flags);
    [DllImport("ole32.dll")] private static extern void CoUninitialize();
    [DllImport("shell32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern int SHParseDisplayName(string path, nint context, out nint item, uint attributes, nint result);
    [DllImport("shell32.dll")] private static extern int SHOpenFolderAndSelectItems(nint item, uint count, nint children, uint flags);

    private static string[] ReadSelection()
    {
        var window = Foreground();
        using var process = Process.GetProcessById(window.Pid);
        if (ClassName(window.Handle) != "CabinetWClass" || !string.Equals(process.MainModule?.FileName,
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows), "explorer.exe"), StringComparison.OrdinalIgnoreCase))
            throw new Rejected(SelectFiles);
        object shell = Activator.CreateInstance(Type.GetTypeFromProgID("Shell.Application", throwOnError: true)!)!;
        return StableSelection(window, Foreground, () => FocusedTab(window),
            tab => SelectedItems((object)((dynamic)shell).Windows(), window.Handle, tab, BrowserTab));
    }

    // Win11 can report both the active and background ShellTabWindowClass as visible.
    private static nint FocusedTab((nint Handle, int Pid) window)
    {
        if (FindWindowEx(window.Handle, 0, "ShellTabWindowClass", null) == 0) return 0;
        var focus = FocusedWindow(window.Handle, window.Pid, Ambiguous).Handle;
        for (nint parent = GetAncestor(focus, 1); parent != 0; parent = GetAncestor(focus, 1))
        {
            if (parent == window.Handle)
            {
                if (ClassName(focus) == "ShellTabWindowClass") return focus;
                break;
            }
            focus = parent;
        }
        throw new Rejected(Ambiguous);
    }

    [ComImport, Guid("6D5140C1-7436-11CE-8034-00AA006009FA"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IShellProvider
    {
        [PreserveSig] int QueryService(in Guid service, in Guid iid, [MarshalAs(UnmanagedType.Interface)] out IOleWindow browser);
    }

    [ComImport, Guid("00000114-0000-0000-C000-000000000046"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IOleWindow
    {
        [PreserveSig] int GetWindow(out nint hwnd);
    }

    private static nint BrowserTab(object view)
    {
        var topLevelBrowser = new Guid("4C96BE40-915C-11CF-99D3-00AA004AE837");
        var shellBrowser = new Guid("000214E2-0000-0000-C000-000000000046");
        if (view is not IShellProvider provider || provider.QueryService(in topLevelBrowser, in shellBrowser, out var browser) != 0 ||
            browser is null || browser.GetWindow(out var tab) != 0 || tab == 0) throw new Rejected(Ambiguous);
        return tab;
    }

    private static string[] StableSelection((nint Handle, int Pid) expected, Func<(nint, int)> foreground,
        Func<nint> activeTab, Func<nint, string[]> snapshot)
    {
        nint CurrentTab() => foreground() == expected ? activeTab() : throw new Rejected(Ambiguous);
        var tab = CurrentTab();
        var paths = snapshot(tab);
        if (CurrentTab() != tab) throw new Rejected(Ambiguous);
        // Explorer can enumerate the same selection in a different order. Keep the first view's order.
        var again = snapshot(tab);
        if (CurrentTab() != tab || paths.Length != again.Length || !paths.ToHashSet(StringComparer.Ordinal).SetEquals(again))
            throw new Rejected(Ambiguous);
        return paths;
    }

    private static string[] SelectedItems(dynamic windows, nint foreground, nint tab, Func<object, nint> browserTab)
    {
        int count = windows.Count;
        object? match = null;
        for (int i = 0; i < count; i++)
        {
            dynamic browser = windows.Item(i);
            if (browser is null) throw new Rejected(Ambiguous);
            if ((long)browser.HWND != foreground.ToInt64() || tab != 0 && browserTab((object)browser) != tab) continue;
            if (match is not null) throw new Rejected(Ambiguous);
            match = browser;
        }
        if (match is null || count != (int)windows.Count) throw new Rejected(Ambiguous);
        dynamic items = ((dynamic)match).Document.SelectedItems();
        int selected = items.Count;
        if (selected is < 1 or > 64) throw new Rejected(SelectFiles);
        var paths = new string[selected];
        for (int i = 0; i < selected; i++)
        {
            dynamic item = items.Item(i);
            if (item is null || !(bool)item.IsFileSystem || (bool)item.IsFolder || (bool)item.IsLink ||
                item.Path is not string path || string.IsNullOrWhiteSpace(path))
                throw new Rejected(SelectFiles);
            paths[i] = path;
        }
        if (selected != (int)items.Count || count != (int)windows.Count || (long)((dynamic)match).HWND != foreground.ToInt64() ||
            tab != 0 && browserTab(match) != tab || paths.Distinct(StringComparer.OrdinalIgnoreCase).Count() != selected) throw new Rejected(Ambiguous);
        return paths;
    }

    private static (nint Handle, int Pid) Foreground()
    {
        using var self = Process.GetCurrentProcess();
        if (self.SessionId != WTSGetActiveConsoleSessionId() || !Unlocked(self.SessionId)) throw new Rejected(Unlock);
        var desktop = OpenInputDesktop(0, false, 1);
        if (desktop == 0) throw new Rejected(Unlock);
        try
        {
            var name = new StringBuilder(64);
            if (!GetUserObjectInformation(desktop, 2, name, name.Capacity * 2, out _) ||
                !name.ToString().Equals("Default", StringComparison.OrdinalIgnoreCase)) throw new Rejected(Unlock);
        }
        finally { CloseDesktop(desktop); }
        var handle = GetForegroundWindow();
        if (handle == 0 || !IsWindowVisible(handle) || GetWindowThreadProcessId(handle, out int pid) == 0) throw new Rejected(Unlock);
        CheckProcess(pid, self.SessionId);
        return (handle, pid);
    }

    private static void CheckProcess(int pid, int session)
    {
        using var target = OpenProcess(0x1000, false, pid);
        if (target.IsInvalid || !ProcessIdToSessionId(pid, out int actual) || session != actual ||
            !OpenProcessToken(target, 8, out var token)) throw new Rejected(Unlock);
        using (token)
        using (var user = WindowsIdentity.GetCurrent())
        using (var identity = new WindowsIdentity(token.DangerousGetHandle()))
        {
            if (user.User is null || user.User != identity.User || !OrdinaryToken(user.AccessToken) || !OrdinaryToken(token))
                throw new Rejected(Unlock);
        }
    }

    private static bool OrdinaryToken(SafeAccessTokenHandle token)
    {
        var buffer = Marshal.AllocHGlobal(256);
        try
        {
            // TokenIntegrityLevel must be ordinary medium; reject UIAccess even at the same user SID.
            return GetTokenInformation(token, 25, buffer, 256, out _) &&
                new SecurityIdentifier(Marshal.ReadIntPtr(buffer)).Value == "S-1-16-8192" &&
                GetTokenInformation(token, 26, buffer, 256, out _) && Marshal.ReadInt32(buffer) == 0;
        }
        finally { Marshal.FreeHGlobal(buffer); }
    }

    private static bool Unlocked(int session)
    {
        // WTSInfoEx level 1: session ID, connection state and lock flag precede the variable user data.
        if (!WTSQuerySessionInformation(0, session, 25, out var data, out int size)) return false;
        try
        {
            return size >= 20 && Marshal.ReadInt32(data) == 1 && Marshal.ReadInt32(data, 8) == session &&
                Marshal.ReadInt32(data, 12) == 0 && Marshal.ReadInt32(data, 16) == 1;
        }
        finally { WTSFreeMemory(data); }
    }

    private static string ClassName(nint handle)
    {
        var value = new StringBuilder(256);
        return GetClassName(handle, value, value.Capacity) > 0 ? value.ToString() : "";
    }

    [DllImport("user32.dll")] private static extern nint GetForegroundWindow();
    [DllImport("user32.dll")] private static extern bool IsWindowVisible(nint handle);
    [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(nint handle, out int pid);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern int GetClassName(nint handle, StringBuilder value, int size);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern nint FindWindowEx(nint parent, nint after, string className, string? title);
    [DllImport("user32.dll")] private static extern nint OpenInputDesktop(int flags, bool inherit, int access);
    [DllImport("user32.dll")] private static extern bool CloseDesktop(nint desktop);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern bool GetUserObjectInformation(nint handle, int index, StringBuilder value, int size, out int needed);
    [DllImport("kernel32.dll")] private static extern int WTSGetActiveConsoleSessionId();
    [DllImport("wtsapi32.dll", CharSet = CharSet.Unicode)] private static extern bool WTSQuerySessionInformation(nint server, int session, int query, out nint data, out int size);
    [DllImport("wtsapi32.dll")] private static extern void WTSFreeMemory(nint data);
    [DllImport("kernel32.dll")] private static extern SafeProcessHandle OpenProcess(int access, bool inherit, int pid);
    [DllImport("kernel32.dll")] private static extern bool ProcessIdToSessionId(int pid, out int session);
    [DllImport("advapi32.dll")] private static extern bool OpenProcessToken(SafeProcessHandle process, int access, out SafeAccessTokenHandle token);
    [DllImport("advapi32.dll")] private static extern bool GetTokenInformation(SafeAccessTokenHandle token, int type, nint value, int size, out int needed);
}
