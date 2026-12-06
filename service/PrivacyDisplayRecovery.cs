using System.Diagnostics;
using System.Globalization;
using System.Runtime.InteropServices;
using System.Security.Principal;
using StreamHub.Host.Display;

namespace StreamHub.Service;

internal static class PrivacyDisplayRecovery
{
    private const string RecoveryFence = @"Global\StreamHub.PrivacyDisplay.Recovery";
    internal const int StartupFailed = 13;

    internal static bool IsHeld()
    {
        if (!EventWaitHandle.TryOpenExisting(RecoveryFence, out var handle)) return false;
        handle.Dispose();
        return true;
    }

    internal static int Run(string[] args)
    {
        using var identity = WindowsIdentity.GetCurrent();
        if (!identity.IsSystem || !PrivacyScreenLifetime.IsValidName(args[1])) return StartupFailed;
        using var self = Process.GetCurrentProcess();
        var session = (uint)self.SessionId;
        if (session == 0 || session != SessionLauncher.ActiveSession) return StartupFailed;
        if (!IsProcessInJob(self.Handle, IntPtr.Zero, out var inJob) || inJob) return StartupFailed;
        using var fence = new EventWaitHandle(false, EventResetMode.ManualReset, RecoveryFence, out var created);
        if (!created) return StartupFailed;
        using var stop = PrivacyScreenLifetime.Open(args[1]);
        using var ready = PrivacyScreenLifetime.OpenReady(args[1]);
        using var normal = PrivacyScreenLifetime.OpenHeartbeat(args[1]);
        using var fast = PrivacyScreenLifetime.OpenNegotiatedHeartbeat(args[1], false);
        using var bounded = PrivacyScreenLifetime.OpenNegotiatedHeartbeat(args[1], true);
        using var guard = PrivacyScreenGuard.Open(
            int.Parse(args[2], CultureInfo.InvariantCulture), long.Parse(args[3], CultureInfo.InvariantCulture),
            int.Parse(args[4], CultureInfo.InvariantCulture), long.Parse(args[5], CultureInfo.InvariantCulture),
            25000, Environment.TickCount64 + 25000, session,
            Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "..", "components", "streaming", "remote", "sunshine.exe")));

        var layout = DisplayController.PrivacyOutput.Prepare();
        if (!PrivacyScreenWindow.RegisterThreadRecoveryHotkey()) return PrivacyScreenWindow.HotkeyUnavailable;
        var switchAttempted = false;
        try
        {
            if (stop.WaitOne(0) || guard.NeedsRecovery(false, SessionLauncher.ActiveSession)) return StartupFailed;
            switchAttempted = true;
            layout.Apply();
            var settle = Stopwatch.StartNew();
            while (!layout.IsVirtualOnly())
            {
                if (settle.ElapsedMilliseconds >= 2000 || stop.WaitOne(100) ||
                    guard.NeedsRecovery(false, SessionLauncher.ActiveSession)) return StartupFailed;
            }
            if (stop.WaitOne(0) || guard.NeedsRecovery(false, SessionLauncher.ActiveSession)) return StartupFailed;
            ready.Set();
            WaitHandle[] signals = [stop, bounded, fast, normal];
            while (true)
            {
                var signal = WaitHandle.WaitAny(signals, PrivacyScreenGuard.PollMs);
                if (signal == 0 || PrivacyScreenWindow.PollThreadRecoveryHotkey()) return 0;
                int? timeout = signal switch { 1 => 6000, 2 => 12000, 3 => 25000, _ => null };
                if (guard.NeedsRecovery(timeout is not null, SessionLauncher.ActiveSession, timeout) || !layout.IsVirtualOnly())
                    return PrivacyScreenGuard.Recovered;
            }
        }
        finally
        {
            ready.Reset();
            if (switchAttempted)
            {
                // Hold the fence through rollback even if the service died or restarted.
                while (!guard.EndRemoteBeforeReveal()) Thread.Sleep(PrivacyScreenGuard.PollMs);
                while (true)
                {
                    try { layout.Restore(); break; }
                    catch (InvalidOperationException) { Thread.Sleep(500); }
                }
            }
            PrivacyScreenWindow.UnregisterThreadRecoveryHotkey();
        }
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool IsProcessInJob(IntPtr process, IntPtr job, [MarshalAs(UnmanagedType.Bool)] out bool result);
}
