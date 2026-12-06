using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Security.Principal;
using StreamHub.Host.Display;

var watch = args.Length == 4 && args[0] == "--watch" && Guid.TryParseExact(args[1], "N", out _) &&
    int.TryParse(args[2], out _) && long.TryParse(args[3], out _);
var trial = args.Length == 1 && args[0] == "--trial";
var locked = args.Length == 1 && args[0] == "--locked-report";
if (!watch && !trial && !locked && args.Length != 0 && (args.Length != 1 || args[0] != "--report"))
{
    Console.Error.WriteLine("Usage: LockPrivacyDisplayProbe [--report | --locked-report | --trial]. Only --trial temporarily switches displays.");
    return 2;
}

var log = watch ? "lock-privacy-restore.log" : trial ? "lock-privacy-trial.log" :
    locked ? "lock-privacy-locked-validation.log" : "lock-privacy-display.log";
using var report = args.Length > 0 ? File.CreateText(Path.Combine(AppContext.BaseDirectory, log)) : null;
if (report is not null) report.AutoFlush = true;
TextWriter output = report is null ? Console.Out : report;
using var process = Process.GetCurrentProcess();
using var user = WindowsIdentity.GetCurrent();
var elevated = new WindowsPrincipal(user).IsInRole(WindowsBuiltInRole.Administrator);
var session = WTSGetActiveConsoleSessionId();
output.WriteLine($"Process session: {process.SessionId}; active console: {session}; elevated: {elevated}.");
try
{
    if (locked)
    {
        if (!elevated || process.SessionId != session)
            throw new InvalidOperationException("Locked validation requires elevation in the active console session.");
        var limit = TimeSpan.FromMinutes(10);
        output.WriteLine($"Waiting until {DateTimeOffset.Now.Add(limit):HH:mm:ss zzz} for the user to lock the console.");
        var timer = Stopwatch.StartNew();
        while (!IsLocked(session) && timer.Elapsed < limit) Thread.Sleep(250);
        if (!IsLocked(session) || WTSGetActiveConsoleSessionId() != session)
            throw new InvalidOperationException("No confirmed lock in the same session; no validation was run.");
        output.WriteLine("Console locked. Validating without applying any topology changes.");
        bool accepted = DisplayController.ValidateVirtualOnlyTrial(output);
        bool stillLocked = WTSGetActiveConsoleSessionId() == session && IsLocked(session);
        output.WriteLine($"Console still locked after validation: {stillLocked}.");
        return accepted && stillLocked ? 0 : 1;
    }
    if (watch || trial)
    {
        if (!elevated || process.SessionId != session)
            throw new InvalidOperationException("The temporary trial requires elevation in the active console session.");
        if (watch) DisplayController.WatchVirtualOnlyTrial(args[1], int.Parse(args[2]), long.Parse(args[3]), output);
        else DisplayController.RunVirtualOnlyTrial(process, output);
        return 0;
    }
    return DisplayController.ValidateVirtualOnlyTrial(output) ? 0 : 1;
}
catch (Exception ex) when (ex is InvalidOperationException or ArgumentException or IOException or OperationCanceledException or System.ComponentModel.Win32Exception)
{
    output.WriteLine(ex.Message);
    return 1;
}

[DllImport("kernel32.dll")]
static extern uint WTSGetActiveConsoleSessionId();

static bool IsLocked(uint session)
{
    if (!WTSQuerySessionInformation(IntPtr.Zero, session, 25, out var data, out var size)) return false;
    try
    {
        return size >= 20 && Marshal.ReadInt32(data) == 1 && (uint)Marshal.ReadInt32(data, 8) == session &&
            Marshal.ReadInt32(data, 12) == 0 && Marshal.ReadInt32(data, 16) == 0;
    }
    finally { WTSFreeMemory(data); }
}

[DllImport("wtsapi32.dll", SetLastError = true)]
[return: MarshalAs(UnmanagedType.Bool)]
static extern bool WTSQuerySessionInformation(IntPtr server, uint session, int kind, out IntPtr data, out uint size);

[DllImport("wtsapi32.dll")]
static extern void WTSFreeMemory(IntPtr data);
