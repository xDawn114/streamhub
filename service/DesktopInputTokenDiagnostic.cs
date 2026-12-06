using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

namespace StreamHub.Service;

// Read-only snapshots for the first input batch. Never apply a token or retain a descriptor in the log.
internal sealed class DesktopInputTokenDiagnostic
{
    private const uint TokenQuery = 0x0008, TokenDuplicate = 0x0002, ProcessQueryLimited = 0x1000;
    private const int NoToken = 1008, InsufficientBuffer = 122, Identification = 1;
    private const int TokenImpersonationLevel = 9, TokenIntegrityLevel = 25;
    private const uint ReadControl = 0x00020000, MaximumAllowed = 0x02000000;
    private const uint DesktopReadObjects = 0x0001, DesktopWriteObjects = 0x0080, DesktopSwitchDesktop = 0x0100;

    private string _threadToken = "unknown";
    private int? _impLevel, _threadIl, _targetIl;
    private uint? _desktopAccess;
    private string? _tokenErr, _targetErr, _daclErr;

    internal static DesktopInputTokenDiagnostic Read(uint? targetPid)
    {
        var result = new DesktopInputTokenDiagnostic();
        try { result.ReadCaller(); }
        catch (Exception ex) { result._tokenErr = DesktopInputProbe.ExceptionCode(ex); }
        try { result.ReadTarget(targetPid); }
        catch (Exception ex) { result._targetErr = DesktopInputProbe.ExceptionCode(ex); }
        return result;
    }

    private void ReadCaller()
    {
        bool hasThread = OpenThreadToken(GetCurrentThread(), TokenQuery, true, out var thread);
        int error = Marshal.GetLastWin32Error();
        using (thread)
        {
            if (hasThread)
            {
                _threadToken = "present";
                if (GetTokenInformationInt(thread, TokenImpersonationLevel, out int level, sizeof(int), out _))
                    _impLevel = level;
                else
                    _tokenErr = $"imp-level:{Marshal.GetLastWin32Error()}";
                _threadIl = ReadIntegrity(thread, ref _tokenErr);
                return;
            }
        }
        if (error != NoToken)
        {
            _threadToken = $"unavailable({error})";
            return;
        }
        _threadToken = "absent(1008)";
        _threadIl = ReadProcessIntegrity(GetCurrentProcess(), ref _tokenErr);
    }

    private void ReadTarget(uint? targetPid)
    {
        if (targetPid is null) { _targetErr = "foreground-changed"; return; }
        using var process = OpenProcess(ProcessQueryLimited, false, targetPid.Value);
        if (process.IsInvalid) { _targetErr = $"open-process:{Marshal.GetLastWin32Error()}"; return; }
        _targetIl = ReadProcessIntegrity(process.DangerousGetHandle(), ref _targetErr);
    }

    private static int? ReadProcessIntegrity(IntPtr process, ref string? error)
    {
        bool opened = OpenProcessToken(process, TokenQuery, out var token);
        int openError = Marshal.GetLastWin32Error();
        using (token)
        {
            if (opened) return ReadIntegrity(token, ref error);
            error = $"open-token:{openError}";
            return null;
        }
    }

    private static int? ReadIntegrity(SafeAccessTokenHandle token, ref string? error)
    {
        GetTokenInformation(token, TokenIntegrityLevel, IntPtr.Zero, 0, out int size);
        int sizeError = Marshal.GetLastWin32Error();
        if (sizeError != InsufficientBuffer || size < IntPtr.Size || size > 4096)
        { error ??= $"il-size:{sizeError}"; return null; }

        var buffer = Marshal.AllocHGlobal(size);
        try
        {
            if (!GetTokenInformation(token, TokenIntegrityLevel, buffer, size, out _))
            { error ??= $"il-read:{Marshal.GetLastWin32Error()}"; return null; }
            var sid = Marshal.ReadIntPtr(buffer);
            int count = Marshal.ReadByte(GetSidSubAuthorityCount(sid));
            if (count > 0) return Marshal.ReadInt32(GetSidSubAuthority(sid, (uint)(count - 1)));
            error ??= "il-rid";
            return null;
        }
        finally { Marshal.FreeHGlobal(buffer); }
    }

    internal void ReadDesktopDacl(string desktopName)
    {
        var desktop = OpenDesktop(desktopName, 0, false, ReadControl);
        if (desktop == IntPtr.Zero) { _daclErr = $"open-desktop:{Marshal.GetLastWin32Error()}"; return; }
        try
        {
            // AccessCheck needs owner/group as well as the DACL; none of the descriptor is logged.
            uint info = 7;
            GetUserObjectSecurity(desktop, ref info, IntPtr.Zero, 0, out int needed);
            int sizeError = Marshal.GetLastWin32Error();
            if (sizeError != InsufficientBuffer || needed <= 0 || needed > 128 * 1024)
            { _daclErr = $"sd-size:{sizeError}"; return; }
            var descriptor = Marshal.AllocHGlobal(needed);
            try
            {
                if (!GetUserObjectSecurity(desktop, ref info, descriptor, needed, out _))
                { _daclErr = $"sd-read:{Marshal.GetLastWin32Error()}"; return; }
                CheckCallerAccess(descriptor);
            }
            finally { Marshal.FreeHGlobal(descriptor); }
        }
        finally { CloseDesktop(desktop); }
    }

    private void CheckCallerAccess(IntPtr descriptor)
    {
        bool hasThread = OpenThreadToken(GetCurrentThread(), TokenQuery, true, out var thread);
        int threadError = Marshal.GetLastWin32Error();
        using (thread)
        {
            if (hasThread) { CheckAccess(descriptor, thread); return; }
        }
        if (threadError != NoToken) { _daclErr = $"open-thread-token:{threadError}"; return; }

        bool opened = OpenProcessToken(GetCurrentProcess(), TokenDuplicate, out var primary);
        int processError = Marshal.GetLastWin32Error();
        using (primary)
        {
            if (!opened) { _daclErr = $"open-process-token:{processError}"; return; }
            // Duplicate a query-only impersonation token for AccessCheck, without applying it to the thread.
            bool copied = DuplicateToken(primary, Identification, out var local);
            int copyError = Marshal.GetLastWin32Error();
            using (local)
            {
                if (copied) CheckAccess(descriptor, local);
                else _daclErr = $"duplicate-token:{copyError}";
            }
        }
    }

    private void CheckAccess(IntPtr descriptor, SafeAccessTokenHandle caller)
    {
        var mapping = new GenericMapping { Read = 0x00020041, Write = 0x000200BE, Execute = 0x00020100, All = 0x000F01FF };
        var privileges = new byte[256];
        uint length = (uint)privileges.Length;
        if (AccessCheck(descriptor, caller, MaximumAllowed, ref mapping, privileges, ref length, out uint granted, out bool allowed))
            _desktopAccess = allowed ? granted : 0;
        else
            _daclErr = $"access-check:{Marshal.GetLastWin32Error()}";
    }

    private string AccessFlag(uint mask) => _desktopAccess is uint access ? ((access & mask) != 0 ? "true" : "false") : "-";
    private static string Hex(int? value) => value is int rid ? $"0x{rid:X}" : "-";

    internal string Format() => $" threadToken={_threadToken} impLevel={_impLevel?.ToString() ?? "-"} threadIl={Hex(_threadIl)} targetIl={Hex(_targetIl)}" +
        $" tokenErr={_tokenErr ?? "-"} targetIlErr={_targetErr ?? "-"}" +
        $" daclReadObjects={AccessFlag(DesktopReadObjects)} daclWriteObjects={AccessFlag(DesktopWriteObjects)}" +
        $" daclSwitchDesktop={AccessFlag(DesktopSwitchDesktop)} daclErr={_daclErr ?? "-"}";

    [StructLayout(LayoutKind.Sequential)] private struct GenericMapping { public uint Read, Write, Execute, All; }
    [DllImport("kernel32.dll")] private static extern IntPtr GetCurrentThread();
    [DllImport("kernel32.dll")] private static extern IntPtr GetCurrentProcess();
    [DllImport("kernel32.dll", SetLastError = true)] private static extern SafeProcessHandle OpenProcess(uint access, bool inherit, uint id);
    [DllImport("advapi32.dll", SetLastError = true)] private static extern bool OpenThreadToken(IntPtr thread, uint access, bool openAsSelf, out SafeAccessTokenHandle token);
    [DllImport("advapi32.dll", SetLastError = true)] private static extern bool OpenProcessToken(IntPtr process, uint access, out SafeAccessTokenHandle token);
    [DllImport("advapi32.dll", SetLastError = true)] private static extern bool DuplicateToken(SafeAccessTokenHandle token, int level, out SafeAccessTokenHandle copy);
    [DllImport("advapi32.dll", SetLastError = true)] private static extern bool GetTokenInformation(SafeAccessTokenHandle token, int kind, IntPtr buffer, int size, out int needed);
    [DllImport("advapi32.dll", EntryPoint = "GetTokenInformation", SetLastError = true)] private static extern bool GetTokenInformationInt(SafeAccessTokenHandle token, int kind, out int value, int size, out int needed);
    [DllImport("advapi32.dll")] private static extern IntPtr GetSidSubAuthorityCount(IntPtr sid);
    [DllImport("advapi32.dll")] private static extern IntPtr GetSidSubAuthority(IntPtr sid, uint index);
    [DllImport("user32.dll", EntryPoint = "OpenDesktopW", CharSet = CharSet.Unicode, SetLastError = true)] private static extern IntPtr OpenDesktop(string name, uint flags, bool inherit, uint access);
    [DllImport("user32.dll")] private static extern bool CloseDesktop(IntPtr desktop);
    [DllImport("user32.dll", SetLastError = true)] private static extern bool GetUserObjectSecurity(IntPtr desktop, ref uint info, IntPtr descriptor, int size, out int needed);
    [DllImport("advapi32.dll", SetLastError = true)] private static extern bool AccessCheck(IntPtr descriptor, SafeAccessTokenHandle token, uint access, ref GenericMapping mapping,
        [Out] byte[] privileges, ref uint length, out uint granted, [MarshalAs(UnmanagedType.Bool)] out bool allowed);
}
