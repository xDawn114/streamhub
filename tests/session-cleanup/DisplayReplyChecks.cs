using System.IO.Pipes;
using StreamHub.Host.Display;
using StreamHub.Host.Runtime;
using StreamHub.Service;

internal static class DisplayReplyChecks
{
    internal static readonly Guid Output = new("f0b5053a-8039-5928-ab16-119acf535db8");
    private static readonly TabletDisplayMode Mode = new(3096, 2064, 60, 0);
    private static readonly TabletDisplayRequest Request = new(3096, 2064, 60, 0);
    internal const string Failure = "injected display failure";

    internal static async Task WriteAsync(string name, int parent, string scenario)
    {
        if (scenario.StartsWith("bad-", StringComparison.Ordinal))
        {
            using var pipe = new NamedPipeClientStream(".", name, PipeDirection.Out, PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly);
            await pipe.ConnectAsync(3000);
            if (scenario == "bad-no-header")
            {
                TabletDisplayProgress.Write(pipe, TabletDisplayStage.VerifyPath, Mode);
                Environment.ExitCode = 1;
                return;
            }
            TabletDisplayProgress.Write(pipe, TabletDisplayStage.TestMode, Mode);
            using var writer = new BinaryWriter(pipe);
            int[] header = [1, 0, 0, 0, 0, 0, 1];
            if (scenario is "bad-success" or "bad-short-id") header = [0, Mode.Width, Mode.Height, 60, 0, 0, 0];
            if (scenario == "bad-field") header[1] = Mode.Width;
            if (scenario == "bad-empty") header[6] = 0;
            if (scenario == "bad-length") header[6] = 2049;
            foreach (var value in header) writer.Write(value);
            if (header[6] == 1) writer.Write((byte)'x');
            if (scenario == "bad-short-id")
            {
                foreach (var value in new[] { 1, Mode.Width, Mode.Height, 60, 0 }) writer.Write(value);
                writer.Write(Output.ToByteArray(), 0, 15);
                return;
            }
            if (scenario != "bad-length") writer.Write(scenario == "bad-count" ? 129 : 0);
            if (scenario == "bad-success") writer.Write(Output.ToByteArray());
            Environment.ExitCode = scenario == "bad-exit" ? 0 : 1;
            return;
        }
        if (scenario is "config-io" or "config-access" or "test-io")
        {
            try
            {
                await DisplayModeProbe.WriteTabletAsync(name, parent, Request, (_, report) =>
                {
                    report(scenario == "test-io" ? TabletDisplayStage.TestMode : TabletDisplayStage.VerifyPath, Mode);
                    if (scenario == "config-access") throw new UnauthorizedAccessException(Failure);
                    throw new IOException(Failure);
                });
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            { Environment.ExitCode = 1; } // Match the helper entry point when configuration escapes the writer.
            return;
        }
        await DisplayModeProbe.WriteTabletAsync(name, parent, Request, (_, report) =>
        {
            if (scenario != "unmarked") report(TabletDisplayStage.Selected, Mode);
            TabletDisplayStage[] stages = scenario switch
            {
                "ok" or "missing" or "unusable" or "degraded" or "empty-id" => [TabletDisplayStage.ApplyConfig, TabletDisplayStage.SupportedModes, TabletDisplayStage.VerifyMode, TabletDisplayStage.VerifyPath],
                "validate" => [TabletDisplayStage.ValidateConfig],
                "test" => [TabletDisplayStage.TestMode],
                "before-mode" => [TabletDisplayStage.TestMode, TabletDisplayStage.VerifyBeforeMode, TabletDisplayStage.VerifyPathBeforeMode],
                "after-mode" => [TabletDisplayStage.ApplyMode, TabletDisplayStage.VerifyMode, TabletDisplayStage.VerifyPath],
                "apply" => [TabletDisplayStage.ApplyMode],
                "post-activation-test" => [TabletDisplayStage.ApplyConfig, TabletDisplayStage.VerifyActivation, TabletDisplayStage.TestMode],
                "unmarked" => [],
                "rollback" => [TabletDisplayStage.ApplyConfig, TabletDisplayStage.TestMode, TabletDisplayStage.Rollback],
                "no-change" => [TabletDisplayStage.VerifyMode, TabletDisplayStage.VerifyPath],
                _ => throw new ArgumentException(scenario)
            };
            foreach (var stage in stages) report(stage, Mode);
            var smaller = new TabletDisplayMode(1920, 1080, 60, 0);
            return scenario switch
            {
                "ok" => new(Mode, [Mode], Output),
                "empty-id" => new(Mode, [Mode], Guid.Empty),
                "degraded" => new(smaller with { Degraded = true }, [smaller], Output),
                "missing" => new(Mode, [smaller], Output),
                "unusable" => new(Mode, [Mode, smaller with { Width = 1919 }], Output),
                _ => throw new InvalidOperationException(Failure)
            };
        });
    }

    internal static async Task<TabletDisplayNegotiation> ReceiveAsync(string scenario, CancellationToken token, Action<string>? log = null)
    {
        var name = "StreamHub.TabletMode." + Guid.NewGuid().ToString("N");
        using var pipe = new NamedPipeServerStream(name, PipeDirection.In, 1, PipeTransmissionMode.Byte,
            PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly | PipeOptions.FirstPipeInstance);
        var executable = Environment.ProcessPath!;
        var args = new List<string>();
        if (Path.GetFileNameWithoutExtension(executable).Equals("dotnet", StringComparison.OrdinalIgnoreCase))
            args.Add(typeof(DisplayReplyChecks).Assembly.Location);
        args.AddRange(["--display-fixture-reply", name, Environment.ProcessId.ToString(), scenario]);
        using var helper = SessionLauncher.Start(executable, args, AppContext.BaseDirectory, interactive: true);
        try { return await DisplayModeProbe.ReceiveTabletAsync(pipe, Request, helper, token, log ?? Console.WriteLine); }
        finally
        {
            pipe.Dispose();
            await helper.Process.WaitForExitAsync(token);
            var expected = scenario is "ok" or "bad-exit" or "bad-short-id" or "empty-id" or "missing" or "unusable" or "degraded" ? 0 : 1;
            if (helper.ExitCode != expected || helper.Running) throw new Exception($"{scenario} unexpected helper exit {helper.ExitCode}");
        }
    }

    private static async Task<string> InterruptAsync(string scenario)
    {
        var name = "StreamHub.TabletMode." + Guid.NewGuid().ToString("N");
        using var server = new NamedPipeServerStream(name, PipeDirection.In, 1, PipeTransmissionMode.Byte,
            PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly | PipeOptions.FirstPipeInstance);
        using var client = new NamedPipeClientStream(".", name, PipeDirection.Out, PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly);
        // The writer and its process stay alive through cancellation, including after a full reply.
        using var helper = new OwnedProcess(System.Diagnostics.Process.GetCurrentProcess(), 0, IntPtr.Zero);
        using var budget = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        var lines = new List<string>();
        var receive = DisplayModeProbe.ReceiveTabletAsync(server, Request, helper, budget.Token, lines.Add);
        await client.ConnectAsync(budget.Token);
        TabletDisplayProgress.Write(client, TabletDisplayStage.ApplyConfig, Mode);
        if (scenario == "rollback") TabletDisplayProgress.Write(client, TabletDisplayStage.Rollback, Mode);
        if (scenario is "partial" or "complete")
        {
            TabletDisplayProgress.Write(client, TabletDisplayStage.VerifyActivation, Mode);
            TabletDisplayProgress.Write(client, TabletDisplayStage.VerifyPath, Mode);
            using var writer = new BinaryWriter(client, System.Text.Encoding.UTF8, leaveOpen: true);
            foreach (var value in new[] { 0, Mode.Width, Mode.Height, 60, 0, 0, 0, 1 }) writer.Write(value);
            if (scenario == "complete")
            {
                foreach (var value in new[] { Mode.Width, Mode.Height, 60, 0 }) writer.Write(value);
                writer.Write(Output.ToByteArray());
            }
        }
        budget.CancelAfter(500);
        try { await receive; throw new Exception("unfinished helper accepted"); }
        catch (OperationCanceledException ex) when (budget.IsCancellationRequested)
        {
            var line = lines.Single();
            Console.WriteLine($"display-interrupt scenario={scenario} {line}");
            return line.Replace(ex.GetType().Name, "cancelled");
        }
    }

    internal static async Task RunAsync(Action<bool, string> check, List<string> failures)
    {
        foreach (var (scenario, stage) in new[] { ("apply", "ApplyConfig"), ("rollback", "Rollback"), ("partial", "Result"), ("complete", "WaitForExit") })
        {
            var expected = $"[tablet-display] stage={stage} selected=3096x2064@60/0 error=cancelled";
            if (scenario == "rollback") expected += " beforeRollback=ApplyConfig";
            if (await InterruptAsync(scenario) == expected) check(true, $"interrupt {scenario} identifies {stage}");
            else failures.Add("interrupt-" + scenario);
        }
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        foreach (var (scenario, stage, reason, text) in new[] {
            ("config-io", "VerifyPath", "ConfigurationIO", "读写"),
            ("config-access", "VerifyPath", "ConfigurationAccessDenied", "权限"),
            ("test-io", "TestMode", "ConfigurationIO", "读写"),
            ("bad-no-header", "VerifyPath", "EndOfStreamException", "中断") })
        {
            var lines = new List<string>();
            try { await ReceiveAsync(scenario, timeout.Token, lines.Add); throw new Exception($"{scenario} accepted"); }
            catch (Exception ex) when (ex is InvalidOperationException or EndOfStreamException)
            {
                var expected = $"[tablet-display] stage={stage} selected=3096x2064@60/0 error={reason}";
                Console.WriteLine($"display-failure scenario={scenario} type={ex.GetType().Name} {lines.Single()}");
                if (ex is not TabletDisplayRejectedException && (ex is EndOfStreamException) == (scenario == "bad-no-header") &&
                    lines.Single() == expected && ex.Message.Contains(text) && !ex.Message.Contains(Failure))
                    check(true, $"{scenario} preserves failure category without retry or private details");
                else failures.Add(scenario);
            }
        }
        var timings = new List<string>();
        var success = await ReceiveAsync("ok", timeout.Token, timings.Add);
        check(timings.Count == 1 && timings[0].StartsWith("[tablet-display-timing] selected=3096x2064@60/0 configMs=")
            && timings[0].Contains(" ApplyConfig=") && !timings[0].Contains(Output.ToString()),
            "validated display success reports one bounded timing row without the output identity");
        check(success.Output == Output && success.Mode == Mode && success.SupportedModes.SequenceEqual([Mode]), "helper success, actual mode and list agree across processes");
        var degraded = await ReceiveAsync("degraded", timeout.Token);
        check(degraded.Output == Output && degraded.Mode.Degraded && degraded.SupportedModes.Single() == (degraded.Mode with { Degraded = false }),
            "helper supported mode matches degraded selection without its negotiation flag");
        try { await ReceiveAsync("bad-short-id", timeout.Token); throw new Exception("short output accepted"); }
        catch (EndOfStreamException) { check(true, "truncated capture id cannot commit a display or trigger retry"); }
        foreach (var scenario in new[] { "missing", "unusable", "empty-id" })
        {
            bool rejected = false;
            var rejectedLines = new List<string>();
            try { await ReceiveAsync(scenario, timeout.Token, rejectedLines.Add); }
            catch (InvalidOperationException ex) when (ex is not TabletDisplayRejectedException) { rejected = true; }
            check(rejected && rejectedLines.Count == 0, $"helper {scenario} catalog rejected without retry or success timing");
        }
        foreach (var scenario in new[] { "test", "validate", "before-mode", "after-mode", "apply", "rollback", "no-change", "post-activation-test", "unmarked",
            "bad-exit", "bad-success", "bad-field", "bad-empty", "bad-length", "bad-count" })
        {
            var lines = new List<string>();
            try { await ReceiveAsync(scenario, timeout.Token, line => { lines.Add(line); Console.WriteLine(line); }); throw new Exception($"{scenario} accepted"); }
            catch (InvalidOperationException ex)
            {
                if (scenario == "rollback")
                {
                    if (lines.Single() == "[tablet-display] stage=Rollback selected=3096x2064@60/0 error=ConfigurationFailed beforeRollback=TestMode")
                        check(true, "returned rollback preserves the failed rotation step");
                    else failures.Add("returned-rollback");
                }
                var retry = ex is TabletDisplayRejectedException;
                var original = ex.Message == Failure;
                Console.WriteLine($"display-child scenario={scenario} retry={retry} original={original}");
                if (retry == (scenario is "test" or "validate") && original == !scenario.StartsWith("bad-", StringComparison.Ordinal))
                    check(true, $"{scenario} helper reply classified after exit");
                else failures.Add(scenario);
            }
        }
    }
}
