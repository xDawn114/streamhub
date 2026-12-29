using System.Diagnostics;
using StreamHub.Host.Runtime;
using StreamHub.Service;

internal static class TabletVerifierChecks
{
    private static string Signal(int serverId, TabletDisplayMode mode, Guid output) =>
        $"SessionCleanupChecks.Verify.{serverId}.{mode.Width}.{mode.Height}.{mode.RefreshRate}.{mode.Orientation}.{output:N}";

    private static string Reused(int serverId) => $"SessionCleanupChecks.Reused.{serverId}";
    private static string Started(int serverId) => $"SessionCleanupChecks.Started.{serverId}";

    internal static async Task ServeAsync(string pipeName, int serverId, Guid output)
    {
        using var reused = EventWaitHandle.OpenExisting(Reused(serverId));
        using var started = EventWaitHandle.OpenExisting(Started(serverId));
        started.Set();
        TabletDisplayMode? previous = null;
        await DisplayModeProbe.ServeVerifierAsync(pipeName, serverId, mode =>
        {
            using var entered = EventWaitHandle.OpenExisting(Signal(serverId, mode, output));
            if (previous is not null) reused.Set();
            entered.Set();
            if (mode != previous) { previous = mode; return true; }
            if (mode.Orientation == 90) Thread.Sleep(8000);
            return false;
        });
    }

    internal static async Task RunAsync(string root, Action<bool, string> check)
    {
        if (string.Equals(Path.GetFileNameWithoutExtension(Environment.ProcessPath), "dotnet", StringComparison.OrdinalIgnoreCase))
        {
            using var suite = SessionLauncher.Start(Path.Combine(AppContext.BaseDirectory, "SessionCleanupChecks.exe"),
                ["--tablet-verifier-checks", root], root, interactive: true);
            await suite.Process.WaitForExitAsync();
            check(suite.ExitCode == 0, "tablet verifier checks passed in test apphost");
            return;
        }

        var mode = new TabletDisplayMode(3096, 2064, 60, 0);
        var portrait = new TabletDisplayMode(2064, 3096, 60, 90);
        var display = new TabletDisplayNegotiation(mode, [mode, portrait], DisplayReplyChecks.Output);
        var rotated = display with { Mode = portrait };
        var moved = rotated with { Output = Guid.NewGuid() };
        static EventWaitHandle Listen(TabletDisplayNegotiation d) =>
            new(false, EventResetMode.AutoReset, Signal(Environment.ProcessId, d.Mode, d.Output));
        using var original = Listen(display);
        using var changedMode = Listen(rotated);
        using var changedOutput = Listen(moved);
        using var reused = new EventWaitHandle(false, EventResetMode.AutoReset, Reused(Environment.ProcessId));
        using var started = new EventWaitHandle(false, EventResetMode.AutoReset, Started(Environment.ProcessId));
        var verifier = new DisplayModeProbe.TabletVerifier(root, interactive: true);
        try
        {
            verifier.Prestart(display.Output);
            check(started.WaitOne(2000) && !original.WaitOne(0), "prestart launches a worker without checking a mode");
            check(await verifier.VerifyAsync(rotated, default) && changedMode.WaitOne(0) && !original.WaitOne(0) &&
                !started.WaitOne(0), "first authenticated request checks the current mode, without relaunching");
            verifier.Reset();
            verifier.Prestart(display.Output);
            check(started.WaitOne(2000), "prestart before reset");
            verifier.Reset();
            check(await verifier.VerifyAsync(display, default) && original.WaitOne(0) && started.WaitOne(0),
                "lease reset retires an unused worker even for the same output");
            verifier.Reset();
            verifier.Prestart(display.Output);
            check(started.WaitOne(2000), "prestart before output change");
            check(await verifier.VerifyAsync(moved, default) && changedOutput.WaitOne(0) && started.WaitOne(0),
                "changed output never borrows the prestarted worker");
            var obsolete = verifier.VerifyAsync(moved, default);
            check(changedOutput.WaitOne(2000) && reused.WaitOne(0), "pending old-generation check reached the callback");
            verifier.Reset();
            check(!await obsolete.WaitAsync(TimeSpan.FromSeconds(5)), "obsolete request cannot publish readiness");
            verifier.Reset();
            check(await verifier.VerifyAsync(display, default) && original.WaitOne(0), "first verification starts a helper");
            check(!await verifier.VerifyAsync(display, default) && original.WaitOne(0) && reused.WaitOne(0), "same helper checks again and returns false");
            check(await verifier.VerifyAsync(display, default) && original.WaitOne(0), "failed verification retires the helper");
            verifier.Reset();
            check(await verifier.VerifyAsync(display, default) && original.WaitOne(0), "reset replaces the helper for the same target");
            check(await verifier.VerifyAsync(rotated, default) && changedMode.WaitOne(0) && reused.WaitOne(0),
                "rotation reuses the same helper and checks the portrait dimensions");
            var reverse = rotated with { Mode = portrait with { Orientation = 270, RefreshRate = 120 } };
            using var refreshed = Listen(reverse);
            check(await verifier.VerifyAsync(reverse, default) && refreshed.WaitOne(0) && reused.WaitOne(0),
                "same dimensions still verify the current orientation and refresh rate");
            check(await verifier.VerifyAsync(display, default) && original.WaitOne(0) && reused.WaitOne(0),
                "return to landscape rechecks the original mode");
            check(await verifier.VerifyAsync(moved, default) && changedOutput.WaitOne(0) && !reused.WaitOne(0),
                "output GUID change replaces the helper");

            var watch = Stopwatch.StartNew();
            check(!await verifier.VerifyAsync(moved, default).WaitAsync(TimeSpan.FromSeconds(5)) &&
                changedOutput.WaitOne(0) && watch.ElapsedMilliseconds is >= 2800 and < 4000,
                $"blocked verification times out after three seconds ({watch.ElapsedMilliseconds} ms)");
            check(await verifier.VerifyAsync(moved, default) && changedOutput.WaitOne(0), "timeout replaces the helper");

            using var cancel = new CancellationTokenSource();
            var pending = verifier.VerifyAsync(moved, cancel.Token);
            check(changedOutput.WaitOne(1500) && !pending.IsCompleted, "verification is blocked inside the helper");
            cancel.Cancel();
            try { await pending.WaitAsync(TimeSpan.FromSeconds(2)); throw new Exception("verification ignored cancellation"); }
            catch (OperationCanceledException) { check(pending.IsCanceled, "caller cancellation propagates before timeout"); }
            check(await verifier.VerifyAsync(moved, default) && changedOutput.WaitOne(0), "cancellation replaces the helper");
        }
        finally { verifier.Reset(); }
    }
}
