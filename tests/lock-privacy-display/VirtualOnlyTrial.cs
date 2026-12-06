using System.Diagnostics;
using System.IO.Pipes;
using System.Security.Principal;
using System.Text.Json;

namespace StreamHub.Host.Display;

public static partial class DisplayController
{
    internal static bool ValidateVirtualOnlyTrial(TextWriter output) => PlanVirtualOnlyTrial(output).Validated;

    private static (ConfigSnapshot Original, ConfigSnapshot Trial, string Monitor, bool Validated) PlanVirtualOnlyTrial(TextWriter output)
    {
        var target = FindTarget(false);
        var monitor = target.Tablet.Monitors.Single().Id;
        var original = ReadConfig();
        var active = original.Paths.Where(path => (path.Flags & 1) != 0).ToArray();
        var baseline = SetDisplayConfig((uint)active.Length, active, (uint)original.Modes.Length, original.Modes,
            SdcUseSuppliedDisplayConfig | SdcValidate);
        output.WriteLine($"Current layout validation: {baseline}.");
        var candidates = original.Paths.Where(path => path.Target.Available != 0 &&
            string.Equals(TargetName(path), monitor, StringComparison.OrdinalIgnoreCase) &&
            string.Equals(SourceName(path), target.Tablet.Device.Name, StringComparison.OrdinalIgnoreCase)).ToArray();
        if (candidates.Length != 1)
            throw new InvalidOperationException("Could not identify one available MTT display path.");
        var path = candidates[0];

        ConfigMode mode;
        if ((path.Flags & 1) != 0)
        {
            if (path.Source.ModeIndex >= original.Modes.Length)
                throw new InvalidOperationException("The active MTT path has no source mode.");
            mode = original.Modes[path.Source.ModeIndex];
        }
        else
        {
            var preferred = FindPreferred(target.Tablet.Device.Name);
            mode = new ConfigMode { Type = 1, Id = path.Source.Id, Adapter = path.Source.Adapter,
                Width = preferred.Width, Height = preferred.Height, PixelFormat = 4 };
            path.Flags = 1;
            path.Target.ModeIndex = uint.MaxValue;
            path.Target.Rotation = path.Target.Scaling = path.Target.ScanLine = 1;
            path.Target.Refresh = new() { Numerator = preferred.Frequency, Denominator = 1 };
        }
        mode.X = mode.Y = 0;
        var modes = new List<ConfigMode> { mode };
        path.Source.ModeIndex = 0;
        if (path.Target.ModeIndex < original.Modes.Length)
        {
            modes.Add(original.Modes[path.Target.ModeIndex]);
            path.Target.ModeIndex = 1;
        }
        else if (path.Target.ModeIndex != uint.MaxValue)
            throw new InvalidOperationException("The active MTT path has an invalid target mode index.");
        var trial = new ConfigSnapshot(new[] { path }, modes.ToArray());
        var result = SetDisplayConfig(1, trial.Paths, (uint)trial.Modes.Length, trial.Modes, SdcUseSuppliedDisplayConfig | SdcValidate);
        VerifyPreservedConfig(original, active.Length);
        output.WriteLine($"Virtual-only validation: {result}; original active paths unchanged: {active.Length}.");
        if (result == 0) output.WriteLine($"Validated: {mode.Width} x {mode.Height}, virtual-only at (0, 0).");
        return (new(active, original.Modes), trial, monitor, baseline == 0 && result == 0);
    }

    internal static void RunVirtualOnlyTrial(Process owner, TextWriter output)
    {
        VerifyStreamIdle();
        var (original, trial, monitor, validated) = PlanVirtualOnlyTrial(output);
        if (!validated || original.Paths.Length != 1 ||
            string.Equals(TargetName(original.Paths[0]), monitor, StringComparison.OrdinalIgnoreCase))
            throw new InvalidOperationException("Trial requires one active physical output, an inactive MTT output and successful validation.");

        var tag = Guid.NewGuid().ToString("N");
        using var ready = NewTrialEvent(tag, "ready");
        using var armed = NewTrialEvent(tag, "armed");
        using var restored = NewTrialEvent(tag, "restored");
        var start = new ProcessStartInfo(Environment.ProcessPath!) { UseShellExecute = false, CreateNoWindow = true };
        foreach (var arg in new[] { "--watch", tag, owner.Id.ToString(), owner.StartTime.ToFileTimeUtc().ToString() })
            start.ArgumentList.Add(arg);
        using var watcher = Process.Start(start) ?? throw new InvalidOperationException("Could not start the independent restore process.");
        if (!ready.WaitOne(TimeSpan.FromSeconds(3)) || watcher.HasExited)
            throw new InvalidOperationException("Restore process not ready; no display was changed.");
        VerifyPreservedConfig(original, original.Paths.Length);
        VerifyStreamIdle();

        armed.Set();
        try
        {
            output.WriteLine("Recovery armed. Applying temporary topology without saving it.");
            ApplyConfig(trial.Paths, trial.Modes);
            WaitForVirtualOnly(monitor);
            output.WriteLine("Live readback: only VDD by MTT is active; physical output is not routed.");
            Thread.Sleep(5000);
            WaitForVirtualOnly(monitor);
            output.WriteLine("Live readback after 5 seconds: the physical output is still not routed.");
        }
        finally
        {
            RestoreTrialLayout(original, output);
            restored.Set();
        }
        if (!watcher.WaitForExit(3000) || watcher.ExitCode != 0)
            throw new InvalidOperationException("Original display modes were restored, but the restore process did not confirm.");
    }

    internal static void WatchVirtualOnlyTrial(string tag, int pid, long started, TextWriter output)
    {
        using var owner = Process.GetProcessById(pid);
        using var self = Process.GetCurrentProcess();
        if (self.Id == pid || owner.SessionId != self.SessionId || owner.StartTime.ToFileTimeUtc() != started ||
            !string.Equals(owner.MainModule?.FileName, Environment.ProcessPath, StringComparison.OrdinalIgnoreCase))
            throw new InvalidOperationException("Trial process identity does not match.");
        using var ready = EventWaitHandle.OpenExisting(TrialEventName(tag, "ready"));
        using var armed = EventWaitHandle.OpenExisting(TrialEventName(tag, "armed"));
        using var restored = EventWaitHandle.OpenExisting(TrialEventName(tag, "restored"));
        var current = ReadConfig();
        var original = new ConfigSnapshot(current.Paths.Where(path => (path.Flags & 1) != 0).ToArray(), current.Modes);
        ValidateConfig(original.Paths, original.Modes);
        output.WriteLine("Original display paths captured; recovery timeout is 14 seconds.");
        ready.Set();
        var timer = Stopwatch.StartNew();
        while (!restored.WaitOne(100) && !owner.HasExited && timer.ElapsedMilliseconds < 14000) { }
        if (!armed.WaitOne(0)) return;
        if (restored.WaitOne(0))
        {
            VerifyPreservedConfig(original, original.Paths.Length);
            output.WriteLine("Verified original display layout independently.");
            return;
        }
        // Stop a stuck writer before restoring to prevent it from applying a late switch.
        if (!owner.HasExited)
        {
            try { owner.Kill(); }
            catch (InvalidOperationException) when (owner.HasExited) { }
            owner.WaitForExit();
        }
        RestoreTrialLayout(original, output);
    }

    private static string TrialEventName(string tag, string stage) => $@"Local\InPalm.DisplayTrial.{tag}.{stage}";
    private static EventWaitHandle NewTrialEvent(string tag, string stage) => new(false, EventResetMode.ManualReset, TrialEventName(tag, stage));

    private static void RestoreTrialLayout(ConfigSnapshot original, TextWriter output)
    {
        for (var attempt = 0; ; attempt++)
        {
            try
            {
                ApplyConfig(original.Paths, original.Modes);
                VerifyPreservedConfig(original, original.Paths.Length);
                output.WriteLine("Original active paths and display modes restored and verified.");
                return;
            }
            catch (InvalidOperationException) when (attempt < 4) { Thread.Sleep(300); }
        }
    }

    private static void WaitForVirtualOnly(string monitor)
    {
        var timer = Stopwatch.StartNew();
        do
        {
            var active = ReadConfig().Paths.Where(path => (path.Flags & 1) != 0).ToArray();
            if (active.Length == 1 && string.Equals(TargetName(active[0]), monitor, StringComparison.OrdinalIgnoreCase)) return;
            Thread.Sleep(100);
        } while (timer.ElapsedMilliseconds < 2000);
        throw new InvalidOperationException("The active topology did not settle to the MTT-only path.");
    }

    private static void VerifyStreamIdle()
    {
        using var pipe = new NamedPipeClientStream(".", "StreamHub.Host.v1", PipeDirection.InOut, PipeOptions.Asynchronous, TokenImpersonationLevel.Impersonation);
        using var limit = new CancellationTokenSource(TimeSpan.FromSeconds(3));
        pipe.ConnectAsync(limit.Token).GetAwaiter().GetResult();
        using var reader = new StreamReader(pipe);
        using var writer = new StreamWriter(pipe) { AutoFlush = true };
        writer.WriteLine("{\"command\":\"status\"}");
        var line = reader.ReadLineAsync(limit.Token).AsTask().GetAwaiter().GetResult();
        using var reply = JsonDocument.Parse(line ?? "{}");
        if (!reply.RootElement.TryGetProperty("status", out var status) ||
            !Idle(status, "remote") || !Idle(status, "tablet"))
            throw new InvalidOperationException("Both InPalm streams must be confirmed idle before switching displays.");

        static bool Idle(JsonElement status, string name) => status.TryGetProperty(name, out var engine) &&
            engine.TryGetProperty("streaming", out var streaming) && streaming.ValueKind == JsonValueKind.False;
    }
}
