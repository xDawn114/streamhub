using System.Diagnostics;
using System.IO.Pipes;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography.X509Certificates;
using System.Text.Json;
using StreamHub.Host.Display;
using StreamHub.Host.Runtime;
using StreamHub.Service;

internal static class DisplayWaitChecks
{
    private static readonly Guid Output = DisplayReplyChecks.Output;
    private const BindingFlags Flags = BindingFlags.Instance | BindingFlags.NonPublic;
    private static FieldInfo Field(string name) => typeof(HostRuntime).GetField(name, Flags)!;

    internal static async Task RunAsync(string root, Action<bool, string> check)
    {
        await CheckIdentityDuringStatusAsync(root, check);
        await CheckIdentityDuringCleanupAsync(root, check);
        await CheckProgressAsync(check);
        await CheckNativeExitAsync(check);
        await CheckEngineExitAsync(root, check);
        var data = Path.Combine(root, "blocked-display");
        Directory.CreateDirectory(Path.Combine(data, "logs"));
        await using var runtime = new HostRuntime(root, data, interactive: true);
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(12));
        Task<RuntimeResponse> Send(RuntimeRequest request, CancellationToken token) =>
            (Task<RuntimeResponse>)typeof(HostRuntime).GetMethod("HandleAsync", Flags)!.Invoke(runtime, [request, token])!;
        static TaskCompletionSource Signal() => new(TaskCreationOptions.RunContinuationsAsynchronously);
        var display = Signal();
        var fail = Signal();
        var detach = Signal();
        var finish = Signal();
        async Task<TabletDisplayNegotiation> Configure(TabletDisplayRequest request, CancellationToken token)
        {
            display.SetResult();
            await fail.Task.WaitAsync(token);
            throw new InvalidOperationException("injected display timeout");
        }
        async Task Disable(CancellationToken token)
        {
            detach.SetResult();
            await finish.Task.WaitAsync(token);
        }
        Field("_configureTabletMode").SetValue(runtime, (Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>>)Configure);
        Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)Disable);
        var request = new RuntimeRequest("tablet-prepare", "tablet", Width: 3096, Height: 2064, RefreshRate: 60,
            Orientation: 0, LeaseId: Fixture.Lease, ClientId: Fixture.Client, EncoderProbe: "sdr-h264");
        var prepare = Send(request, deadline.Token);
        async Task<bool> Query(string stage)
        {
            using var budget = new CancellationTokenSource(1500);
            var watch = Stopwatch.StartNew();
            try
            {
                var status = await Send(new("status"), budget.Token);
                var receivers = await Send(new("receiver-list"), budget.Token);
                // No identity in this fixture, so the receiver API must report unavailable without starting a listener.
                return status is { Success: true, Status.Tablet.Healthy: false } &&
                    (stage != "detach" || status.Status.Tablet.DesktopCleanupPending) &&
                    !receivers.Success && receivers.Message.Contains("尚未就绪");
            }
            catch (OperationCanceledException) when (budget.IsCancellationRequested) { return false; }
            finally { Console.WriteLine($"display-wait {stage} queriesMs={watch.ElapsedMilliseconds} timeout={budget.IsCancellationRequested}"); }
        }
        try
        {
            await Task.WhenAny(display.Task, prepare).WaitAsync(deadline.Token);
            if (!display.Task.IsCompleted) throw new Exception((await prepare).Message);
            var configuring = await Query("configure");
            fail.SetResult();
            await detach.Task.WaitAsync(deadline.Token);
            var detaching = await Query("detach");
            foreach (var command in new[] { "media-identity", "network-provider" })
                check((await Send(new(command), deadline.Token)).ErrorStatus == 409, command + " respects the reserved display operation");
            using var cancel = new CancellationTokenSource();
            var abandoned = Send(new("tablet-release", "tablet", LeaseId: "other-lease", ClientId: Fixture.Client), cancel.Token);
            cancel.Cancel();
            try { await abandoned; throw new Exception("queued release ignored cancellation"); }
            catch (OperationCanceledException) { check(await Query("detach"), "cancelled mutation leaves queries accessible"); }
            var release = Send(request with { Command = "tablet-release" }, deadline.Token);
            check(!release.IsCompleted, "release cannot overtake a pending display detach");
            finish.SetResult();
            var result = await prepare;
            check(!result.Success && result.Message == "injected display timeout" &&
                result.Status?.Tablet.DesktopCleanupPending == false && (await release).Success,
                "failed preparation returns its original error and confirmed cleanup releases queued mutations");
            check(configuring && detaching, "status and receiver-list finish during both blocked display phases");
        }
        finally
        {
            fail.TrySetResult();
            finish.TrySetResult();
            await prepare;
        }

        var attempts = 0;
        Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)(_ => { attempts++; return Task.CompletedTask; }));
        var gate = (SemaphoreSlim)Field("_gate").GetValue(runtime)!;
        async Task Retry()
        {
            await gate.WaitAsync(deadline.Token);
            try { await (Task)typeof(HostRuntime).GetMethod("TryCleanupDisplayAsync", Flags)!.Invoke(runtime, [deadline.Token])!; }
            finally { gate.Release(); }
        }
        using var exited = new EventWaitHandle(false, EventResetMode.ManualReset);
        var helper = await ExitedProcessWithPendingHandle(exited);
        Task<TabletDisplayNegotiation> TimedOut(TabletDisplayRequest _, CancellationToken token)
        {
            typeof(HostRuntime).GetMethod("FinishDisplayHelper", Flags)!.Invoke(runtime, [helper]);
            throw new InvalidOperationException("injected helper timeout");
        }
        Field("_configureTabletMode").SetValue(runtime, (Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>>)TimedOut);
        var timeout = await Send(request with { LeaseId = "retiring-helper" }, deadline.Token);
        check(!timeout.Success && timeout.Status?.Tablet.DesktopCleanupPending == true && helper.Process.HasExited && helper.Running,
            "managed process exit cannot confirm a pending native display operation");
        for (int retry = 0; retry < 5; retry++) await Retry();
        check(attempts == 0 && (DateTimeOffset)Field("_displayCleanupRetryAt").GetValue(runtime)! > DateTimeOffset.UtcNow,
            "five retries defer detach while the original display helper is still terminating");
        foreach (var command in new[] { "tablet-prepare", "tablet-configure", "start", "restart" })
            check((await Send(request with { LeaseId = "other-display", Command = command }, deadline.Token)).ErrorStatus == 409,
                "pending display termination blocks " + command);
        var remote = await Send(new("remote-prepare", "remote", LeaseId: "remote-after-display", ClientId: Fixture.Client,
            EncoderProbe: "sdr-h264"), deadline.Token);
        check(remote.Success && remote.Status?.Tablet.DesktopCleanupPending == true,
            "pending tablet helper does not block ordinary remote preparation");
        exited.Set();
        await Retry();
        var recovered = await Send(new("status"), deadline.Token);
        check(attempts == 1 && recovered.Status?.Tablet.DesktopCleanupPending == false && Field("_retiringDisplayHelper").GetValue(runtime) is null,
            "native exit allows exactly one successful cleanup and releases the original handle");

        using var detachExited = new EventWaitHandle(false, EventResetMode.ManualReset);
        var detachingHelper = await ExitedProcessWithPendingHandle(detachExited);
        Task DetachPending(CancellationToken token)
        {
            if (++attempts == 2) typeof(HostRuntime).GetMethod("FinishDisplayHelper", Flags)!.Invoke(runtime, [detachingHelper]);
            return Task.CompletedTask;
        }
        Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)DetachPending);
        await Retry();
        await Retry();
        check(attempts == 2 && (await Send(new("status"), deadline.Token)).Status?.Tablet.DesktopCleanupPending == true,
            "pending detach cannot report cleanup or start a duplicate helper");
        detachExited.Set();
        await Retry();
        check(attempts == 3 && (await Send(new("status"), deadline.Token)).Status?.Tablet.DesktopCleanupPending == false,
            "detach retries once the prior detach handle is signaled");

        using var successExited = new EventWaitHandle(false, EventResetMode.ManualReset);
        var lateHelper = await ExitedProcessWithPendingHandle(successExited);
        Task<TabletDisplayNegotiation> LateExit(TabletDisplayRequest mode, CancellationToken token)
        {
            typeof(HostRuntime).GetMethod("FinishDisplayHelper", Flags)!.Invoke(runtime, [lateHelper]);
            return Task.FromResult(new TabletDisplayNegotiation(new(mode.Width, mode.Height, mode.RefreshRate, mode.Orientation), [], Output));
        }
        Field("_configureTabletMode").SetValue(runtime, (Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>>)LateExit);
        var late = await Send(request with { LeaseId = "late-success" }, deadline.Token);
        check(!late.Success && late.Message.Contains("配置助手仍在退出") && late.Status?.Tablet.DesktopCleanupPending == true && attempts == 3,
            "a successful reply without native exit cannot commit the display mode");
        successExited.Set();
        await Retry();
        var delayed = DelayedReplyAsync();
        var failures = new List<string>();
        await DisplayReplyChecks.RunAsync(check, failures);
        foreach (var scenario in new[] { "deadline", "race-then-deadline", "lost-reply", "persist", "bad-checkpoint", "path-before-mode", "path-after-mode", "path-rollback",
            "path-config-io", "path-config-access", "path-test-io", "path-bad-no-header" })
        {
            var passed = await HotFailureAsync(root, request, scenario);
            if (passed) check(true, scenario + " keeps the original failure and cleans up without replaying display changes");
            else failures.Add(scenario);
        }
        await CheckHotSuccessAsync(root, request, check);
        await CheckTabletBudgetAsync(root, request, check);
        await CheckWarmDetachAsync(root, request, check);
        await CheckOutputReplacementAsync(root, request, check);
        if (await delayed) check(true, "a slow display result reaches the pipe before the server deadline");
        else failures.Add("delayed-reply");
        check(failures.Count == 0, "display delivery failures: " + string.Join(", ", failures));
        await CheckLateVerificationAsync(root, request, check);
        CheckOutputId(check);
        await CheckExpiredPrepareAsync(root, request, check);
        await CheckTabletCloneAsync(root, request, check);
        await CheckOutputConfigAsync(root, check);
    }

    private static async Task CheckTabletCloneAsync(string root, RuntimeRequest request, Action<bool, string> check)
    {
        var source = (1, 2u, 3u);
        var mtt = (source, @"\\?\DISPLAY#mtt1337#A");
        const string panel = @"\\?\DISPLAY#PANEL#B";
        check(DisplayController.HasTabletClone([mtt, (source, panel), ((1, 2, 4), @"\\?\DISPLAY#OTHER#C")]),
            "one active MTT shares a CCD source with a non-MTT even with another extended display");
        check(!DisplayController.HasTabletClone([mtt]) &&
            !DisplayController.HasTabletClone([mtt, ((1, 2, 4), panel)]) &&
            !DisplayController.HasTabletClone([mtt, ((1, 3, 3), panel)]) &&
            !DisplayController.HasTabletClone([mtt, ((2, 2, 3), panel)]),
            "primary MTT alone, different source id and either differing adapter half are not clones");
        check(!DisplayController.HasTabletClone([mtt, (source, panel), ((1, 2, 4), @"\\?\DISPLAY#MTT1337#D")]) &&
            !DisplayController.HasTabletClone([mtt, (source, "")]) &&
            !DisplayController.HasTabletClone([(source, panel), (source, @"\\?\DISPLAY#OTHER#C")]),
            "ambiguous or missing MTT and unknown target identities keep the original refusal");

        const string hint = "副屏处于复制模式，连接时会尝试自动切换为扩展。";
        const string repair = "副屏处于复制模式，请在电脑显示设置中断开虚拟屏后重试。";
        var data = Path.Combine(root, "cloned-display");
        Directory.CreateDirectory(Path.Combine(data, "logs"));
        await using var runtime = new HostRuntime(root, data, interactive: true);
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        var gate = (SemaphoreSlim)Field("_gate").GetValue(runtime)!;
        var exitCode = 3;
        int attempts = 0, configurations = 0;
        TaskCompletionSource? hold = null;
        async Task Disable(CancellationToken token)
        {
            attempts++;
            if (hold is not null) await hold.Task.WaitAsync(token);
            HostRuntime.CheckDisplayDisableExit(exitCode);
        }
        Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)Disable);
        Field("_configureTabletMode").SetValue(runtime, (Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>>)
            ((_, _) => { configurations++; throw new TabletDisplayClonedException(); }));
        Task<RuntimeResponse> Send(RuntimeRequest command) =>
            (Task<RuntimeResponse>)typeof(HostRuntime).GetMethod("HandleAsync", Flags)!.Invoke(runtime, [command, deadline.Token])!;
        async Task Retry()
        {
            await gate.WaitAsync(deadline.Token);
            try { await (Task)typeof(HostRuntime).GetMethod("TryCleanupDisplayAsync", Flags)!.Invoke(runtime, [deadline.Token])!; }
            finally { gate.Release(); }
        }
        int Logs() => File.ReadLines(Path.Combine(data, "logs", "service.log")).Count(line => line.Contains("副屏显示区域未能回收"));
        await Retry();
        var idle = await Send(new("status"));
        check(configurations == 0 && attempts == 1 &&
            idle.Status?.Tablet is { DesktopCleanupPending: true, TabletDisplayCloned: true, Message: hint } &&
            !idle.Status.Remote.TabletDisplayCloned, "clone exit code 3 diagnoses the tablet without reconfiguring an idle desktop");

        var client = new RuntimeClient((_, _) => throw new Exception("unexpected IPC"));
        await using var api = new ControlApiServer(client, (_, _, _) => throw new Exception("unexpected desktop operation"),
            new ControlApiIdentity([], []), X509KeyStorageFlags.EphemeralKeySet);
        var receivers = (TabletRequestRegistry)typeof(ControlApiServer).GetField("_receivers", Flags)!.GetValue(api)!;
        receivers.Poll(new(Fixture.Client, "fixture", 1920, 1080, 60, [0], DateTimeOffset.UtcNow));
        typeof(ControlApiServer).GetProperty(nameof(ControlApiServer.IsRunning))!.SetValue(api, true);
        Field("_controlApi").SetValue(runtime, api);
        var invite = new RuntimeRequest("tablet-request", ClientId: Fixture.Client);
        var invited = await Send(invite);
        var waiting = receivers.Snapshot().Request;
        check(invited.Success && waiting?.State == "waiting" && configurations == 0 && attempts == 1,
            "a cached clone allows PC invitation, but no desktop change before consent");
        receivers.Cancel(waiting!.Id);
        var invalid = await Send(request with { Width = 0 });
        check(!invalid.Success && configurations == 0, "invalid tablet preparation never attempts clone repair");
        hold = new(TaskCreationOptions.RunContinuationsAsynchronously);
        var recheck = Retry();
        try
        {
            check(!recheck.IsCompleted && (await Send(new("status"))).Status?.Tablet is
                { DesktopCleanupPending: true, TabletDisplayCloned: true, Message: hint }, "clone hint survives an in-flight recheck");
        }
        finally { hold.SetResult(); await recheck; }
        check(attempts == 2 && Logs() == 1 && (DateTimeOffset)Field("_displayCleanupRetryAt").GetValue(runtime)! > DateTimeOffset.UtcNow,
            "repeated clone failures schedule another check without duplicate logging");
        exitCode = 1;
        await Retry();
        await Retry();
        check((await Send(new("status"))).Status?.Tablet is { DesktopCleanupPending: true, TabletDisplayCloned: false, Message: not hint }
            && Logs() == 2, "ordinary failure clears the clone hint and logs the changed failure once");
        exitCode = 3;
        await Retry();
        var blocked = await Send(request);
        check(!blocked.Success && blocked.Message == repair && configurations == 1 && attempts == 6 &&
            blocked.Status?.Tablet is { DesktopCleanupPending: true, TabletDisplayCloned: true, Message: hint },
            "tablet prepare rechecks the live layout once and reports a refused split without retrying the write");
        check(!(await Send(request)).Success && configurations == 1, "a released tablet lease cannot replay clone repair");
        exitCode = 0;
        await Retry();
        check((await Send(new("status"))).Status?.Tablet is { DesktopCleanupPending: false, TabletDisplayCloned: false, Message: not hint }
            && attempts == 7 && Logs() == 3, "successful recheck clears the clone hint and pending state");
        check((await Send(invite)).Success && receivers.Snapshot().Request?.State == "waiting",
            "PC invitation becomes available again after cleanup");
    }

    private static async Task CheckOutputConfigAsync(string root, Action<bool, string> check)
    {
        const string output = "{aaaa1111-2222-3333-4444-555555555555}";
        const string replacement = "{bbbb1111-2222-3333-4444-555555555555}";
        var profiles = new ProfileStore(root, Path.Combine(root, "output-config"));
        var directory = Directory.CreateDirectory(profiles.DirectoryFor("tablet")).FullName;
        File.WriteAllText(Path.Combine(directory, "state.json"), "{\"username\":\"fixture\"}");
        var config = profiles.ConfigFor("tablet");
        var failures = new List<string>();
        foreach (var (name, key, change) in new[] { ("normal", "output_name", false), ("mixed", "Output_Name", false),
            ("upper", "OUTPUT_NAME", false), ("replace", "OUTPUT_NAME", true) })
        {
            File.WriteAllText(config, $"{key} = {output}\r\n");
            await profiles.ConfigureTabletAsync(0, null, change ? replacement : null, default, 1366, 768, 30);
            File.Copy(config, Path.Combine(directory, name + ".conf"));
            var canonical = File.ReadAllLines(config).Contains("output_name = " + (change ? replacement : output));
            var accepted = profiles.HasTabletOutput(new(change ? replacement : output));
            Console.WriteLine($"tablet-output name={name} accepted={accepted} canonical={canonical}");
            if (!accepted || !canonical) failures.Add(name);
        }
        foreach (var (name, text) in new[] { ("short", "output_name = {"), ("empty", "output_name = " + Guid.Empty.ToString("B")),
            ("suffix", "output_name = " + output + "xyz"), ("case", "Output_Name = " + output),
            ("duplicate", $"output_name = {replacement}\r\noutput_name = {output}") })
        {
            File.WriteAllText(config, text);
            if (profiles.HasTabletOutput(new(output))) failures.Add(name);
        }
        File.WriteAllText(config, "output_name = " + output);
        try { await profiles.ConfigureTabletAsync(null, null, Guid.Empty.ToString("B"), default); failures.Add("zero-write"); }
        catch (ArgumentException) { }
        check(failures.Count == 0, "tablet output must match the native key and a single nonempty GUID: " + string.Join(", ", failures));
        check(File.ReadAllText(config) == "output_name = " + output, "invalid output update preserves the selected display");
        foreach (var (name, value) in new[] { ("saved-id", (string?)null), ("new-id", replacement.ToUpperInvariant()) })
        {
            File.WriteAllText(config, "output_name = " + output.ToUpperInvariant());
            if (profiles.HasTabletOutput(new(output))) failures.Add(name + "-raw");
            await profiles.ConfigureTabletAsync(0, null, value, default, 1366, 768, 30);
            File.Copy(config, Path.Combine(directory, name + ".conf"));
            var canonical = File.ReadAllLines(config).Contains("output_name = " + (value is null ? output : replacement));
            Console.WriteLine($"tablet-id name={name} canonical={canonical}");
            if (!profiles.HasTabletOutput(new(value ?? output)) || !canonical) failures.Add(name);
        }
        check(!profiles.HasTabletOutput(new(output)), "a canonical GUID for a different display is rejected");
        var duplicate = $"output_name = {output}\r\nOutput_Name = {replacement}\r\nport = 49000";
        foreach (var value in new[] { null, replacement })
        {
            File.WriteAllText(config, duplicate);
            try { await profiles.ConfigureTabletAsync(0, null, value, default); }
            catch (ArgumentException) { failures.Add("duplicate-write"); continue; }
            var saved = File.ReadAllLines(config);
            var targets = saved.Where(line => line.StartsWith("output_name", StringComparison.OrdinalIgnoreCase));
            var expected = value is null ? Array.Empty<string>() : ["output_name = " + value];
            if (!saved.Contains("port = 49000") || !targets.SequenceEqual(expected) || profiles.HasTabletOutput(new(replacement)) != (value is not null))
                failures.Add("duplicate-choice");
        }
        check(failures.Count == 0, "tablet IDs use native spelling and conflicting outputs require a fresh selection: " + string.Join(", ", failures));
    }

    private sealed class DelayedStatus : HttpMessageHandler
    {
        internal readonly TaskCompletionSource Entered = new(TaskCreationOptions.RunContinuationsAsynchronously);
        internal readonly TaskCompletionSource Finish = new(TaskCreationOptions.RunContinuationsAsynchronously);

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken token)
        {
            Entered.TrySetResult();
            await Finish.Task.WaitAsync(token);
            return new HttpResponseMessage { Content = new StringContent($"<root status_code=\"200\">{WireChecks.ServerInfo.Free}</root>") };
        }
    }

    private static async Task CheckIdentityDuringCleanupAsync(string root, Action<bool, string> check)
    {
        var data = Directory.CreateDirectory(Path.Combine(root, "cleanup-admission")).FullName;
        await using var runtime = new HostRuntime(root, data, interactive: true);
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        var gate = (SemaphoreSlim)Field("_gate").GetValue(runtime)!;
        var finish = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)(token => finish.Task.WaitAsync(token)));
        Task<RuntimeResponse> Send(RuntimeRequest request, CancellationToken token) =>
            (Task<RuntimeResponse>)typeof(HostRuntime).GetMethod("HandleAsync", Flags)!.Invoke(runtime, [request, token])!;
        var identity = new RuntimeRequest("media-identity", Profile: "remote", ClientCertificate: "invalid");
        await gate.WaitAsync(deadline.Token);
        var cleanup = (Task)typeof(HostRuntime).GetMethod("TryCleanupDisplayAsync", Flags)!.Invoke(runtime, [deadline.Token])!;
        Task<RuntimeResponse> waiting;
        try
        {
            check(!cleanup.IsCompleted && gate.CurrentCount == 1, "background detach released the command gate");
            waiting = Send(identity, deadline.Token);
            await Task.Delay(120, deadline.Token);
            Console.WriteLine($"detach-admission earlyResult={(waiting.IsCompletedSuccessfully ? waiting.Result.ErrorStatus : null)}");
            check(!waiting.IsCompleted, "media identity waits for a short background display cleanup");
            var provider = Send(new("network-provider"), deadline.Token);
            check(provider.IsCompletedSuccessfully && (await provider).ErrorStatus == 409, "provider still refuses a reserved display immediately");
            using var cancel = new CancellationTokenSource();
            var abandoned = Send(identity, cancel.Token);
            cancel.Cancel();
            try { await abandoned; throw new Exception("cancelled display waiter still admitted"); }
            catch (OperationCanceledException) { check(gate.CurrentCount == 1, "cancelling identity does not own the display gate"); }
        }
        finally
        {
            finish.TrySetResult();
            await cleanup;
            gate.Release();
        }
        var response = await waiting.WaitAsync(deadline.Token);
        check(response.ErrorStatus == 400 && gate.CurrentCount == 1,
            "short display cleanup allows normal media identity validation without skipping it");
    }

    private static async Task CheckIdentityDuringStatusAsync(string root, Action<bool, string> check)
    {
        var data = Directory.CreateDirectory(Path.Combine(root, "status-admission")).FullName;
        await using var runtime = new HostRuntime(root, data, interactive: true);
        using var exited = new EventWaitHandle(false, EventResetMode.ManualReset);
        using var engine = await ExitedProcessWithPendingHandle(exited);
        ((Engine)Field("_remote").GetValue(runtime)!).Process = engine;
        using var budget = new CancellationTokenSource(TimeSpan.FromSeconds(6));
        var gate = (SemaphoreSlim)Field("_gate").GetValue(runtime)!;
        Task<RuntimeResponse> Send(RuntimeRequest request, CancellationToken token) =>
            (Task<RuntimeResponse>)typeof(HostRuntime).GetMethod("HandleAsync", Flags)!.Invoke(runtime, [request, token])!;
        // Deliberately invalid input proves admission without invoking a real media backend.
        var request = new RuntimeRequest("media-identity", Profile: "remote", ClientCertificate: "invalid");
        foreach (var healthy in new[] { true, false })
        {
            var delay = new DelayedStatus();
            var probe = (HttpClient)Field("_probe").GetValue(runtime)!;
            Field("_probe").SetValue(runtime, new HttpClient(delay) { Timeout = probe.Timeout });
            probe.Dispose();
            var status = Send(new("status"), budget.Token);
            await delay.Entered.Task.WaitAsync(budget.Token);
            var watch = Stopwatch.StartNew();
            var identity = Send(request, budget.Token);
            if (healthy)
            {
                await Task.Delay(750, budget.Token);
                delay.Finish.SetResult();
            }
            var result = await identity;
            watch.Stop();
            var snapshot = await status;
            Console.WriteLine($"status-admission elapsedMs={watch.ElapsedMilliseconds} healthy={snapshot.Status?.Remote.Healthy} result={result.ErrorStatus}");
            check(snapshot.Status?.Remote.Healthy == healthy && result.ErrorStatus == 400 && gate.CurrentCount == 1,
                healthy ? "one slow but healthy status probe allows media identity validation"
                        : "one timed out status probe allows media identity validation");
        }
        await gate.WaitAsync(budget.Token);
        try
        {
            using var cancel = new CancellationTokenSource();
            var pending = Send(request, cancel.Token);
            cancel.Cancel();
            try { await pending; throw new Exception("cancelled identity remained queued"); }
            catch (OperationCanceledException) { check(gate.CurrentCount == 0, "cancelled identity leaves the existing owner in control"); }
            var provider = Send(new("network-provider"), budget.Token);
            check(provider.IsCompletedSuccessfully && (await provider).ErrorStatus == 409 && gate.CurrentCount == 0,
                "network provider change still rejects contention immediately");
            var busy = await Send(request, budget.Token).WaitAsync(TimeSpan.FromSeconds(2));
            check(busy.ErrorStatus == 409 && gate.CurrentCount == 0, "prolonged contention rejects media identity without taking ownership");
        }
        finally { gate.Release(); }
    }

    private static async Task CheckLateVerificationAsync(string root, RuntimeRequest request, Action<bool, string> check)
    {
        var data = Path.Combine(root, "late-verify");
        Directory.CreateDirectory(Path.Combine(data, "logs"));
        await using var runtime = new HostRuntime(root, data, interactive: true);
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(8));
        using var exited = new EventWaitHandle(false, EventResetMode.ManualReset);
        using var engine = await ExitedProcessWithPendingHandle(exited);
        var info = new WireChecks.ServerInfo();
        ((HttpClient)Field("_probe").GetValue(runtime)!).Dispose();
        Field("_probe").SetValue(runtime, new HttpClient(info));
        var tablet = (Engine)Field("_tablet").GetValue(runtime)!;
        tablet.Process = engine;
        tablet.Desired = true;
        var mode = new TabletDisplayMode(3096, 2064, 60, 0);
        Field("_tabletDisplay").SetValue(runtime, new TabletDisplayNegotiation(mode, [mode], Output));
        Field("_tabletEngineOutput").SetValue(runtime, Output);
        Field("_tabletRequestedMode").SetValue(runtime, mode);
        Field("_tabletLeaseId").SetValue(runtime, request.LeaseId);
        Field("_tabletClientId").SetValue(runtime, request.ClientId);
        Field("_tabletTargetVerified").SetValue(runtime, true);
        Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)(_ => Task.CompletedTask));
        Field("_configureTabletMode").SetValue(runtime, (Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>>)
            ((_, _) => throw new Exception("same mode must not change the topology")));
        Task<RuntimeResponse> Send(RuntimeRequest command) =>
            (Task<RuntimeResponse>)typeof(HostRuntime).GetMethod("HandleAsync", Flags)!.Invoke(runtime, [command, deadline.Token])!;
        var failures = new List<string>();
        foreach (var path in new[] { "prepare", "encoder-recovery" })
        {
            Field("_tabletTargetVerifyAfter").SetValue(runtime, default(DateTimeOffset));
            Field("_tabletTargetVerified").SetValue(runtime, true);
            var started = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            var late = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            int calls = 0;
            Task<bool> Verify(TabletDisplayNegotiation expected, CancellationToken token)
            {
                if (expected.Mode != mode || expected.Output != Output) throw new Exception("unexpected mode");
                if (++calls > 1) return Task.FromResult(true);
                started.SetResult();
                return late.Task.WaitAsync(token);
            }
            Field("_verifyTabletMode").SetValue(runtime, (Func<TabletDisplayNegotiation, CancellationToken, Task<bool>>)Verify);
            var refresh = (Task)typeof(HostRuntime).GetMethod("RefreshTabletTargetAsync", Flags)!.Invoke(runtime, [deadline.Token])!;
            await started.Task.WaitAsync(deadline.Token);
            RuntimeResponse fresh;
            try
            {
                if (path == "prepare") fresh = await Send(request);
                else
                {
                    info.Probe = "<streamhub_encoder_probe>failed</streamhub_encoder_probe>";
                    check((await Send(new("status"))).Status?.Tablet.TabletCaptureUnavailable == true, "probe failure invalidates the old verification");
                    info.Probe = "<streamhub_encoder_probe>ready</streamhub_encoder_probe>";
                    fresh = await Send(new("status"));
                }
            }
            finally { late.SetResult(false); await refresh; }
            check(fresh.Success && fresh.Status?.Tablet.Healthy == true && calls == 2, path + " verified the same target again");
            var beat = await Send(request with { Command = "tablet-heartbeat" });
            Console.WriteLine($"late-verify path={path} fresh={fresh.Status?.Tablet.Healthy} heartbeat={beat.Success} checks={calls}");
            if (!beat.Success || (await Send(new("status"))).Status?.Tablet.Healthy != true || calls != 2) failures.Add(path);
        }
        check(failures.Count == 0, "late verification cannot withdraw a newly verified target: " + string.Join(", ", failures));
    }

    private static void CheckOutputId(Action<bool, string> check)
    {
        const string instance = @"DISPLAY\MTT1337\1&23323a80&0&UID256";
        var edid = Convert.FromHexString(
            "00FFFFFFFFFFFF0036943713E71EE71E1C22010380321F7807EE95A3544C99260F505400000001010101010101010101010101010101023A801871382D40582C" +
            "450063C810000006000000FD0017F00FFF37000A202020202020000000100000000000000000000000000000000000FC00564444206279204D54540A202001C2");
        check(DisplayController.TabletOutputId(instance, edid) == Output, "Win10 MTT identity matches native enumeration including instance case and NUL");
        check(DisplayController.TabletOutputId(instance.Replace("&0&", "&9&"), edid) == Output, "driver counter does not change capture identity");
        check(DisplayController.TabletOutputId(instance.Replace("UID256", "UID257"), edid) != Output, "another target must not reuse the old capture id");
        check(DisplayController.TabletOutputId(instance, [..edid, ..edid]) != Output, "full EDID contributes to the capture id");
        try { DisplayController.TabletOutputId("invalid", edid); throw new Exception("bad instance accepted"); }
        catch (InvalidOperationException) { check(true, "incomplete instance cannot select a display"); }
    }

    private static async Task<bool> DelayedReplyAsync()
    {
        var name = "StreamHub.TabletMode." + Guid.NewGuid().ToString("N");
        using var server = new NamedPipeServerStream(name, PipeDirection.In, 1, PipeTransmissionMode.Byte,
            PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly | PipeOptions.FirstPipeInstance);
        using var budget = new CancellationTokenSource(TimeSpan.FromSeconds(15));
        var watch = Stopwatch.StartNew();
        var mode = new TabletDisplayMode(3096, 2064, 60, 0);
        var writer = Task.Run(() => DisplayModeProbe.WriteTabletAsync(name, Environment.ProcessId,
            new(mode.Width, mode.Height, mode.RefreshRate, mode.Orientation), (_, progress) =>
            {
                progress(TabletDisplayStage.ApplyConfig, mode);
                Thread.Sleep(13250);
                progress(TabletDisplayStage.SupportedModes, mode);
                progress(TabletDisplayStage.VerifyMode, mode);
                progress(TabletDisplayStage.VerifyPath, mode);
                progress(TabletDisplayStage.ReadOutput, mode);
                return new(mode, [mode], Output);
            }));
        var reader = new TabletDisplayProgress();
        await server.WaitForConnectionAsync(budget.Token);
        try
        {
            var header = await reader.ReadHeaderAsync(server, budget.Token);
            var modes = new byte[36];
            await server.ReadExactlyAsync(modes, budget.Token);
            await writer.WaitAsync(budget.Token);
            int[] values = [mode.Width, mode.Height, mode.RefreshRate, mode.Orientation];
            int[] expectedHeader = [0, ..values, 0, 0];
            int[] expectedModes = [1, ..values];
            return !budget.IsCancellationRequested && reader.Stage == "Result" &&
                header.SequenceEqual(expectedHeader.SelectMany(BitConverter.GetBytes)) &&
                modes.SequenceEqual(expectedModes.SelectMany(BitConverter.GetBytes).Concat(Output.ToByteArray()));
        }
        catch (EndOfStreamException) when (!budget.IsCancellationRequested)
        {
            try { await writer; }
            catch (OperationCanceledException) { return false; }
            throw;
        }
        finally
        {
            Console.WriteLine($"display-reply stage={reader.Stage} elapsedMs={watch.ElapsedMilliseconds} writer={writer.Status} serverExpired={budget.IsCancellationRequested}");
        }
    }

    private static async Task CheckOutputReplacementAsync(string root, RuntimeRequest request, Action<bool, string> check)
    {
        var folder = Directory.CreateDirectory(Path.Combine(root, "target-replaced")).FullName;
        var bin = Directory.CreateDirectory(Path.Combine(folder, "components", "streaming", "tablet")).FullName;
        foreach (var name in new[] { "SessionCleanupChecks.exe", "SessionCleanupChecks.dll", "SessionCleanupChecks.deps.json",
            "SessionCleanupChecks.runtimeconfig.json", "InPalm.Service.dll" })
            File.Copy(Path.Combine(AppContext.BaseDirectory, name), Path.Combine(bin, name.EndsWith(".exe") ? "sunshine.exe" : name));
        var profile = Directory.CreateDirectory(Path.Combine(folder, "profiles", "tablet")).FullName;
        File.WriteAllText(Path.Combine(profile, "state.json"), "{\"username\":\"fixture\"}");
        var config = Path.Combine(profile, "sunshine.conf");
        var old = new Guid("3dcaef10-fef0-5326-b438-34b549775df9");
        File.WriteAllText(config, $"output_name = {old:B}");
        await using var runtime = new HostRuntime(folder, folder, interactive: true);
        foreach (var name in new[] { "_probe", "_startupProbe" })
        {
            ((HttpClient)Field(name).GetValue(runtime)!).Dispose();
            Field(name).SetValue(runtime, new HttpClient(new WireChecks.ServerInfo()));
        }
        Field("_controlDevices").SetValue(runtime, new ControlDeviceRegistry());
        var tablet = (Engine)Field("_tablet").GetValue(runtime)!;
        var previous = new TabletDisplayMode(2064, 3096, 60, 90);
        var actual = new TabletDisplayMode(3096, 2064, 60, 0);
        Field("_tabletDisplay").SetValue(runtime, new TabletDisplayNegotiation(previous, [previous], old));
        Field("_tabletEngineOutput").SetValue(runtime, old);
        Field("_tabletRequestedMode").SetValue(runtime, previous);
        Field("_tabletLeaseId").SetValue(runtime, request.LeaseId);
        Field("_tabletClientId").SetValue(runtime, request.ClientId);
        Field("_tabletTargetVerified").SetValue(runtime, true);
        using var exited = new EventWaitHandle(false, EventResetMode.ManualReset);
        tablet.Process = await ExitedProcessWithPendingHandle(exited);
        tablet.Desired = true;
        int changes = 0, cleanup = 0;
        Task<TabletDisplayNegotiation> Configure(TabletDisplayRequest mode, CancellationToken token)
        {
            changes++;
            exited.Set();
            return Task.FromResult(new TabletDisplayNegotiation(actual, [actual], Output));
        }
        Field("_configureTabletMode").SetValue(runtime, (Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>>)Configure);
        Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)(_ => { cleanup++; return Task.CompletedTask; }));
        Field("_verifyTabletMode").SetValue(runtime, (Func<TabletDisplayNegotiation, CancellationToken, Task<bool>>)
            ((display, _) => Task.FromResult(display.Mode == actual && display.Output == Output)));
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        var result = await (Task<RuntimeResponse>)typeof(HostRuntime).GetMethod("HandleAsync", Flags)!.Invoke(runtime, [request, deadline.Token])!;
        check(result.Success && result.Status?.Tablet.Healthy == true && changes == 1 && cleanup == 0 &&
            result.TimingsMs!.ContainsKey("stop-engine") && result.TimingsMs.ContainsKey("engine-start"),
            $"changed output replaces only the engine after a single display change ({result.Message})");
        await tablet.Process!.WaitForExitAsync(deadline.Token);
        var received = File.ReadAllLines(Path.Combine(bin, "received.txt"));
        check(received.SequenceEqual([config, $"output_name={Output:B}"]) && File.ReadAllLines(config).Contains($"output_name = {Output:B}"),
            "the child process receives the negotiated capture target independently of the file");
    }

    private static async Task CheckWarmDetachAsync(string root, RuntimeRequest request, Action<bool, string> check)
    {
        foreach (bool failed in new[] { false, true })
        {
            var data = Path.Combine(root, failed ? "detach-failed" : "detach-confirmed");
            Directory.CreateDirectory(Path.Combine(data, "logs"));
            await using var runtime = new HostRuntime(root, data, interactive: true);
            ((HttpClient)Field("_probe").GetValue(runtime)!).Dispose();
            var reads = 0;
            Field("_probe").SetValue(runtime, new HttpClient(new WireChecks.ServerInfo { OnRead = () => reads++ }));
            var tablet = (Engine)Field("_tablet").GetValue(runtime)!;
            var mode = new TabletDisplayMode(1920, 1280, 60, 0);
            Field("_tabletDisplay").SetValue(runtime, new TabletDisplayNegotiation(mode, [mode], Output));
            Field("_tabletRequestedMode").SetValue(runtime, mode);
            Field("_tabletEngineOutput").SetValue(runtime, Output);
            Field("_tabletTargetVerified").SetValue(runtime, true);
            Field("_tabletLeaseId").SetValue(runtime, request.LeaseId);
            Field("_tabletClientId").SetValue(runtime, request.ClientId);
            Field("_tabletStreamingSeen").SetValue(runtime, true);
            using var exited = new EventWaitHandle(false, EventResetMode.ManualReset);
            using var engine = await ExitedProcessWithPendingHandle(exited);
            tablet.Process = engine;
            tablet.Desired = true;
            int attempts = 0;
            Task Detach(CancellationToken token)
            {
                // The idle engine exits while the helper is returning its first result.
                exited.Set();
                if (++attempts == 1 && failed) throw new InvalidOperationException("injected detach failure");
                return Task.CompletedTask;
            }
            Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)Detach);
            using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            Task<RuntimeResponse> Send(RuntimeRequest command) =>
                (Task<RuntimeResponse>)typeof(HostRuntime).GetMethod("HandleAsync", Flags)!.Invoke(runtime, [command, deadline.Token])!;
            var release = request with { Command = "tablet-release" };
            var end = await Send(release);
            var retryAt = (DateTimeOffset)Field("_displayCleanupRetryAt").GetValue(runtime)!;
            var status = (await Send(new("status"))).Status!.Tablet;
            Console.WriteLine($"warm-detach failed={failed} attempts={attempts} pending={status.DesktopCleanupPending} reads={reads}");
            check(end.Success && reads == 2 && !status.Desired && !status.Running && tablet.Process is null &&
                status.DesktopCleanupPending == failed && attempts == (failed ? 1 : 2), failed
                    ? "failed detach leaves the scheduled retry to the supervisor"
                    : "confirmed detach still rechecks the desktop after unexpected engine exit");
            if (!failed) continue;
            check(retryAt > DateTimeOffset.UtcNow && end.Message.Contains("正在回收") && (await Send(release)).Success &&
                attempts == 1 && Field("_tabletDisplay").GetValue(runtime) is null, "a repeated end keeps the pending cleanup intact");
            var remote = await Send(new("remote-prepare", "remote", LeaseId: "remote-after-failed-detach", ClientId: Fixture.Client,
                EncoderProbe: "sdr-h264"));
            check(remote.Success && remote.Status?.Tablet.DesktopCleanupPending == true && attempts == 1,
                "remote preparation is admitted before retrying the failed detach");
            var gate = (SemaphoreSlim)Field("_gate").GetValue(runtime)!;
            await gate.WaitAsync(deadline.Token);
            try { await (Task)typeof(HostRuntime).GetMethod("TryCleanupDisplayAsync", Flags)!.Invoke(runtime, [deadline.Token])!; }
            finally { gate.Release(); }
            check(attempts == 2 && (await Send(new("status"))).Status?.Tablet.DesktopCleanupPending == false,
                "a successful later detach clears the pending cleanup");
        }
    }

    private static async Task CheckTabletBudgetAsync(string root, RuntimeRequest request, Action<bool, string> check)
    {
        foreach (var limited in new[] { true, false })
        {
            var data = Path.Combine(root, limited ? "budget-1080" : "budget-native");
            var profile = Directory.CreateDirectory(Path.Combine(data, "profiles", "tablet")).FullName;
            File.WriteAllText(Path.Combine(profile, "state.json"), "{\"username\":\"fixture\"}");
            var config = Path.Combine(profile, "sunshine.conf");
            File.WriteAllText(config, "dd_manual_resolution = 3096x2064");
            await using var runtime = new HostRuntime(root, data, interactive: true);
            ((HttpClient)Field("_probe").GetValue(runtime)!).Dispose();
            Field("_probe").SetValue(runtime, new HttpClient(new WireChecks.ServerInfo()));
            var tablet = (Engine)Field("_tablet").GetValue(runtime)!;
            using var exited = new EventWaitHandle(false, EventResetMode.ManualReset);
            using var engine = await ExitedProcessWithPendingHandle(exited);
            tablet.Process = engine;
            tablet.Desired = true;
            var previous = new TabletDisplayMode(1366, 768, 60, 0);
            Field("_tabletDisplay").SetValue(runtime, new TabletDisplayNegotiation(previous, [previous], Output));
            Field("_tabletRequestedMode").SetValue(runtime, previous);
            Field("_tabletEngineOutput").SetValue(runtime, Output);
            Field("_tabletLeaseId").SetValue(runtime, request.LeaseId);
            Field("_tabletClientId").SetValue(runtime, request.ClientId);
            Field("_tabletTargetVerified").SetValue(runtime, true);
            var changes = 0;
            var expected = previous;
            Task<TabletDisplayNegotiation> Configure(TabletDisplayRequest mode, CancellationToken token)
            {
                changes++;
                TabletDisplayMode Rotate(int w, int h) => mode.Orientation is 90 or 270
                    ? new(h, w, 60, mode.Orientation) : new(w, h, 60, mode.Orientation);
                // The fake display helper supplies the catalog left after the VMware memory check.
                TabletDisplayMode[] catalog = limited ? [Rotate(1366, 768), Rotate(1920, 1080)]
                    : [Rotate(1366, 768), Rotate(1920, 1080), Rotate(3096, 2064)];
                var selected = TabletModeSelection.Select(mode, catalog, exceedsBudget: limited);
                return Task.FromResult(new TabletDisplayNegotiation(selected, catalog, Output));
            }
            Field("_configureTabletMode").SetValue(runtime, (Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>>)Configure);
            Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)(_ => throw new Exception("unexpected detach")));
            Field("_verifyTabletMode").SetValue(runtime, (Func<TabletDisplayNegotiation, CancellationToken, Task<bool>>)
                ((mode, _) => Task.FromResult(mode.Mode == expected && mode.Output == Output)));
            var dispatch = typeof(HostRuntime).GetMethod("HandleAsync", Flags)!;
            var client = new RuntimeClient((command, token) => (Task<RuntimeResponse>)dispatch.Invoke(runtime, [command, token])!);
            await using var api = new ControlApiServer(client, (_, _, _) => throw new Exception("unexpected desktop operation"),
                new ControlApiIdentity([], []), X509KeyStorageFlags.EphemeralKeySet);
            var prepare = typeof(ControlApiServer).GetMethod("PrepareAsync", Flags)!;
            var options = RuntimeProtocol.JsonOptions;
            using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(10));
            var count = 0;
            foreach (int angle in new[] { 0, 90, 180, 270 })
            {
                count++;
                var (width, height) = angle is 90 or 270 ? (2064, 3096) : (3096, 2064);
                var (w, h) = limited ? (angle is 90 or 270 ? (1080, 1920) : (1920, 1080)) : (width, height);
                expected = new(w, h, 60, angle, limited);
                var body = new { mode = "tablet", request.LeaseId, request.ClientId, width, height, orientation = angle, refreshRate = 60, request.EncoderProbe };
                var input = JsonSerializer.Deserialize(JsonSerializer.Serialize(body, options), prepare.GetParameters()[0].ParameterType, options);
                for (int repeat = 0; repeat < 2; repeat++)
                {
                    var reply = await (Task<object>)prepare.Invoke(api, [input, (Action<string, string>)((_, _) => { }), deadline.Token])!;
                    var ready = JsonSerializer.SerializeToElement(reply, options);
                    var actual = ready.GetProperty("actual");
                    var choices = ready.GetProperty("supportedModes").Deserialize<TabletDisplayMode[]>(options)!;
                    var settings = File.ReadAllLines(config);
                    var saved = JsonSerializer.Deserialize<TabletDisplayMode>(File.ReadAllText(Path.Combine(profile, "display-preferences.json")), options);
                    check(ready.GetProperty("width").GetInt32() == w && ready.GetProperty("height").GetInt32() == h &&
                        ready.GetProperty("orientation").GetInt32() == angle && ready.GetProperty("degraded").GetBoolean() == limited &&
                        actual.GetProperty("width").GetInt32() == w && actual.GetProperty("height").GetInt32() == h && actual.GetProperty("fps").GetInt32() == 60 &&
                        choices.All(m => m.Orientation == angle && m.Width * m.Height <= w * h) && choices.Contains(expected with { Degraded = false }) &&
                        saved == (expected with { Degraded = false }) && settings.Contains($"dd_manual_resolution = {w}x{h}") &&
                        settings.Contains($"output_name = {Output:B}") && settings.Contains("dd_configuration_option = disabled") &&
                        changes == count && ReferenceEquals(tablet.Process, engine) && engine.Running,
                        $"tablet budget limited={limited} angle={angle} repeat={repeat} requested={width}x{height} actual={w}x{h} changes={changes}");
                }
            }
        }
    }

    private static async Task CheckHotSuccessAsync(string root, RuntimeRequest request, Action<bool, string> check)
    {
        var data = Path.Combine(root, "hot-success");
        var profile = Directory.CreateDirectory(Path.Combine(data, "profiles", "tablet")).FullName;
        File.WriteAllText(Path.Combine(profile, "state.json"), "{\"username\":\"fixture\"}");
        var config = Path.Combine(profile, "sunshine.conf");
        const string output = "output_name = {f0b5053a-8039-5928-ab16-119acf535db8}";
        File.WriteAllText(config, "output_name = {3dcaef10-fef0-5326-b438-34b549775df9}");
        await using var runtime = new HostRuntime(root, data, interactive: true);
        ((HttpClient)Field("_probe").GetValue(runtime)!).Dispose();
        var info = new WireChecks.ServerInfo();
        Field("_probe").SetValue(runtime, new HttpClient(info));
        var tablet = (Engine)Field("_tablet").GetValue(runtime)!;
        var previous = new TabletDisplayMode(2064, 3096, 60, 90);
        var actual = new TabletDisplayMode(1920, 1280, 60, 0, Degraded: true);
        Field("_tabletDisplay").SetValue(runtime, new TabletDisplayNegotiation(previous, [previous], Output));
        Field("_tabletEngineOutput").SetValue(runtime, Output);
        Field("_tabletRequestedMode").SetValue(runtime, previous);
        Field("_tabletLeaseId").SetValue(runtime, request.LeaseId);
        Field("_tabletClientId").SetValue(runtime, request.ClientId);
        Field("_tabletTargetVerified").SetValue(runtime, true);
        using var exited = new EventWaitHandle(false, EventResetMode.ManualReset);
        using var engine = await ExitedProcessWithPendingHandle(exited);
        tablet.Process = engine;
        tablet.Desired = true;
        int calls = 0, cleanup = 0, verified = 0;
        Task<TabletDisplayNegotiation> Configure(TabletDisplayRequest mode, CancellationToken token)
        {
            if (++calls == 1) return DisplayReplyChecks.ReceiveAsync("test", token);
            return Task.FromResult(new TabletDisplayNegotiation(actual, [actual with { Degraded = false }], Output));
        }
        Field("_configureTabletMode").SetValue(runtime, (Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>>)Configure);
        Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)(_ => { cleanup++; return Task.CompletedTask; }));
        Field("_verifyTabletMode").SetValue(runtime, (Func<TabletDisplayNegotiation, CancellationToken, Task<bool>>)
            ((mode, _) => { verified++; return Task.FromResult(mode.Mode == actual && mode.Output == Output); }));
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(6));
        Task<RuntimeResponse> Send(RuntimeRequest command) =>
            (Task<RuntimeResponse>)typeof(HostRuntime).GetMethod("HandleAsync", Flags)!.Invoke(runtime, [command, deadline.Token])!;
        var result = await Send(request);
        var saved = File.ReadAllLines(config);
        Console.WriteLine($"hot-target healthy={result.Status?.Tablet.Healthy} saved={saved.SingleOrDefault(line => line.StartsWith("output_name"))}");
        check(result.Success && result.Status?.Tablet.Healthy == true && saved.Contains(output) &&
            saved.Contains("dd_manual_resolution = 1920x1280") && calls == 2 && verified == 1,
            "hot reconfiguration replaces a stale primary id with the negotiated MTT and saves the degraded mode");
        check(result.TimingsMs is { } timings && timings.GetValueOrDefault("virtual-screen") >= 400 &&
            !timings.ContainsKey("stop-engine"), "display timing includes the rejected first attempt and its 500 ms retry delay");
        var mismatch = await Send(request with { DisplayOutput = "{3dcaef10-fef0-5326-b438-34b549775df9}" });
        check(!mismatch.Success && mismatch.Message.Contains("采集目标") && ReferenceEquals(tablet.Process, engine),
            "an explicit primary target cannot replace the negotiated output during idempotent prepare");
        var repeated = await Send(request);
        var beat = await Send(request with { Command = "tablet-heartbeat" });
        Console.WriteLine($"hot-success configure={calls} cleanup={cleanup} checks={verified} heartbeat={beat.Success}");
        check(repeated.Success && repeated.Status?.Tablet.Healthy == true && beat.Success && verified == 2 &&
            calls == 2 && cleanup == 0 && ReferenceEquals(tablet.Process, engine) && engine.Running,
            "idempotent prepare rechecks the degraded mode without reconfiguration or engine replacement");

        Field("_tabletStreamingSeen").SetValue(runtime, true);
        var end = request with { Command = "tablet-release" };
        int reads = 0;
        info.OnRead = () => reads++;
        var timer = Stopwatch.StartNew();
        var idle = await Send(end);
        timer.Stop();
        Console.WriteLine($"tablet-release ms={timer.ElapsedMilliseconds} reads={reads} cleanup={cleanup} snapshot={idle.Status != null}");
        check(idle.Success && idle.Status is null && reads == 2 && cleanup == 1,
            "tablet end checks idle before detach and replies without probing again");
        var retry = await Send(end);
        check(retry.Success && retry.Status is null && retry.Message == idle.Message && reads == 2 && cleanup == 1,
            "duplicate tablet end neither probes nor detaches again");
        var live = await Send(new("status"));
        check(live.Success && reads == 3 && live.Status?.Tablet is { Running: true, Desired: false, Streaming: false,
            BackendBusy: false, DesktopCleanupPending: false } && cleanup == 1 && !(await Send(request)).Success && calls == 2,
            "idle end detaches once and refuses a late prepare on the released lease");
        var next = request with { LeaseId = "next-tablet-lease" };
        var reconnect = await Send(next);
        check(reconnect.Success && reconnect.Status?.Tablet.Healthy == true && calls == 3 && verified == 3 &&
            ReferenceEquals(tablet.Process, engine), "immediate reconnect verifies the detached output before reusing the idle engine");
        Field("_tabletStreamingSeen").SetValue(runtime, true);
        info.State = "<state>SUNSHINE_SERVER_BUSY</state><currentgame>17</currentgame>";
        var beforeStale = reads;
        var stale = await Send(end);
        check(!stale.Success && stale.Status is null && reads == beforeStale,
            "stale tablet end fails without probing the replacement engine");
        check((await Send(new("status"))).Status?.Tablet.Streaming == true && cleanup == 1 &&
            (await Send(next with { Command = "tablet-heartbeat" })).Success, "a late end cannot interrupt the replacement stream");
        // Model process exit during the busy reply, without launching a real signal helper.
        info.OnRead = () => exited.Set();
        var busy = await Send(next with { Command = "tablet-release" });
        check(busy.Success && busy.Status is null && (await Send(new("status"))).Status?.Tablet is
            { Running: false, Desired: false, Streaming: false,
            DesktopCleanupPending: false } && tablet.Process is null && cleanup == 2 &&
            !(await Send(next with { Command = "tablet-heartbeat" })).Success, "busy end retires the engine and stops accepting heartbeats");
    }

    private static async Task CheckExpiredPrepareAsync(string root, RuntimeRequest request, Action<bool, string> check)
    {
        var failed = new List<string>();
        foreach (var stage in new[] { "preparation", "heartbeat" })
        {
            var data = Path.Combine(root, "expired-" + stage);
            Directory.CreateDirectory(Path.Combine(data, "logs"));
            await using var runtime = new HostRuntime(root, data, interactive: true);
            var tablet = (Engine)Field("_tablet").GetValue(runtime)!;
            tablet.Desired = true;
            Field("_tabletLeaseId").SetValue(runtime, request.LeaseId);
            Field("_tabletClientId").SetValue(runtime, request.ClientId);
            Field("_tabletStreamingSeen").SetValue(runtime, stage == "heartbeat");
            Field("_tabletPreparationExpiresAt").SetValue(runtime, DateTimeOffset.UtcNow.AddMinutes(stage == "preparation" ? -1 : 1));
            Field("_tabletHeartbeatExpiresAt").SetValue(runtime, DateTimeOffset.UtcNow.AddMinutes(stage == "heartbeat" ? -1 : 1));
            int configure = 0, detach = 0;
            Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)(_ => { detach++; return Task.CompletedTask; }));
            Field("_configureTabletMode").SetValue(runtime, (Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>>)
                ((_, _) => { configure++; throw new InvalidOperationException("fixture reached display"); }));
            Task<RuntimeResponse> Send(RuntimeRequest command) =>
                (Task<RuntimeResponse>)typeof(HostRuntime).GetMethod("HandleAsync", Flags)!.Invoke(runtime, [command, CancellationToken.None])!;
            var late = await Send(request);
            var repeat = await Send(request);
            Console.WriteLine($"expired-prepare stage={stage} configure={configure} detach={detach} sameRejection={late.Message == repeat.Message}");
            if (late.Success || repeat.Success || late.Message != repeat.Message || configure != 0 || detach != 1 ||
                tablet.Desired || late.Status?.Tablet.DesktopCleanupPending != false) failed.Add(stage);
            var fresh = await Send(request with { LeaseId = "fresh-lease" });
            check(fresh.Message == "fixture reached display", stage + " expiry still admits a new request to the display helper");
        }
        check(failed.Count == 0, "expired prepare must not reconfigure the released display: " + string.Join(", ", failed));
    }

    private static async Task<bool> HotFailureAsync(string root, RuntimeRequest request, string scenario)
    {
        var transientFirst = scenario == "race-then-deadline";
        var data = Path.Combine(root, "hot-" + scenario);
        Directory.CreateDirectory(Path.Combine(data, "logs"));
        if (scenario == "persist") File.WriteAllText(Path.Combine(data, "profiles"), "not a directory");
        await using var runtime = new HostRuntime(root, data, interactive: true);
        ((HttpClient)Field("_probe").GetValue(runtime)!).Dispose();
        Field("_probe").SetValue(runtime, new HttpClient(new WireChecks.ServerInfo()));
        var tablet = (Engine)Field("_tablet").GetValue(runtime)!;
        var previous = new TabletDisplayMode(2064, 3096, 60, 90);
        Field("_tabletDisplay").SetValue(runtime, new TabletDisplayNegotiation(previous, [previous], Output));
        Field("_tabletEngineOutput").SetValue(runtime, Output);
        Field("_tabletRequestedMode").SetValue(runtime, previous);
        Field("_tabletLeaseId").SetValue(runtime, request.LeaseId);
        Field("_tabletClientId").SetValue(runtime, request.ClientId);
        Field("_tabletTargetVerified").SetValue(runtime, true);
        using var exited = new EventWaitHandle(false, EventResetMode.ManualReset);
        tablet.Process = await ExitedProcessWithPendingHandle(exited);
        tablet.Desired = true;
        int calls = 0, cleanup = 0;
        Task<TabletDisplayNegotiation> Configure(TabletDisplayRequest mode, CancellationToken token)
        {
            calls++;
            if (transientFirst && calls == 1) throw new TabletDisplayRejectedException("injected topology change");
            exited.Set();
            if (scenario.StartsWith("path-", StringComparison.Ordinal)) return DisplayReplyChecks.ReceiveAsync(scenario[5..], token);
            if (scenario == "lost-reply") throw new EndOfStreamException("injected lost reply");
            if (scenario == "bad-checkpoint") return MalformedReplyAsync(token);
            if (scenario == "persist") return Task.FromResult(new TabletDisplayNegotiation(
                new(mode.Width, mode.Height, mode.RefreshRate, mode.Orientation), [], Output));
            throw new TimeoutException("injected deadline");
        }
        static async Task<TabletDisplayNegotiation> MalformedReplyAsync(CancellationToken token)
        {
            using var pipe = new MemoryStream();
            TabletDisplayProgress.Write(pipe, (TabletDisplayStage)999, null);
            pipe.Position = 0;
            await new TabletDisplayProgress().ReadHeaderAsync(pipe, token);
            throw new Exception("invalid checkpoint accepted");
        }
        Field("_configureTabletMode").SetValue(runtime, (Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>>)Configure);
        Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)(_ => { cleanup++; return Task.CompletedTask; }));
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        var result = await (Task<RuntimeResponse>)typeof(HostRuntime).GetMethod("HandleAsync", Flags)!.Invoke(runtime, [request, deadline.Token])!;
        var original = scenario switch
        {
            "path-before-mode" or "path-after-mode" or "path-rollback" => result.Message == DisplayReplyChecks.Failure,
            "path-config-io" or "path-test-io" => result.Message.Contains("读写"),
            "path-config-access" => result.Message.Contains("权限"),
            "path-bad-no-header" => result.Message.Contains("中断"),
            "lost-reply" => result.Message == "injected lost reply",
            "bad-checkpoint" => result.Message.Contains("阶段无效"),
            "persist" => result.Message.Contains("profiles", StringComparison.OrdinalIgnoreCase),
            _ => result.Message == "injected deadline"
        };
        Console.WriteLine($"hot-display failure={scenario} configure={calls} cleanup={cleanup} original={original}");
        return !result.Success && original && calls == (transientFirst ? 2 : 1) && cleanup == 1 &&
            !tablet.Desired && result.Status?.Tablet.DesktopCleanupPending == false;
    }

    private static async Task CheckProgressAsync(Action<bool, string> check)
    {
        var mode = new TabletDisplayMode(2064, 3096, 60, 90);
        foreach (byte result in new byte[] { 0, 1 })
        {
            using var pipe = new MemoryStream();
            var header = new byte[28];
            header[0] = result;
            header[24] = result;
            if (result == 0)
            {
                TabletDisplayStage[] stages = [TabletDisplayStage.FindTarget, TabletDisplayStage.ReadDesktop,
                    TabletDisplayStage.EnumerateModes, TabletDisplayStage.Selected, TabletDisplayStage.PlanActivation,
                    TabletDisplayStage.ValidateConfig, TabletDisplayStage.VerifyBeforeApply, TabletDisplayStage.ApplyConfig,
                    TabletDisplayStage.VerifyActivation, TabletDisplayStage.TestMode, TabletDisplayStage.VerifyBeforeMode,
                    TabletDisplayStage.VerifyPathBeforeMode, TabletDisplayStage.ApplyMode, TabletDisplayStage.SupportedModes,
                    TabletDisplayStage.VerifyMode, TabletDisplayStage.VerifyPath, TabletDisplayStage.ReadOutput, TabletDisplayStage.WriteResult];
                foreach (var stage in stages) TabletDisplayProgress.Write(pipe, stage, stage < TabletDisplayStage.Selected ? null : mode);
            }
            pipe.Write(header);
            pipe.WriteByte(77);
            pipe.Position = 0;
            var progress = new TabletDisplayProgress();
            var read = await progress.ReadHeaderAsync(pipe, CancellationToken.None);
            check(read.SequenceEqual(header) && pipe.ReadByte() == 77 && progress.Stage == "Result",
                $"result {result} preserves header and payload after bounded checkpoints");
        }
        foreach (var stage in new[] { TabletDisplayStage.EnumerateModes, TabletDisplayStage.ApplyConfig,
            TabletDisplayStage.ReadOutput, TabletDisplayStage.WriteResult })
        {
            using var pipe = new MemoryStream();
            var selected = stage != TabletDisplayStage.EnumerateModes;
            TabletDisplayProgress.Write(pipe, stage, selected ? mode : null);
            pipe.Position = 0;
            var progress = new TabletDisplayProgress();
            try { await progress.ReadHeaderAsync(pipe, CancellationToken.None); throw new Exception("missing result accepted"); }
            catch (EndOfStreamException)
            {
                check(progress.Stage == stage.ToString() && progress.Selected == (selected ? "2064x3096@60/90" : "none"),
                    $"premature EOF preserves {stage} without inventing a selected mode");
            }
        }
        foreach (var finishedAt in new[] { 931, 700, 15001 })
        {
            using var pipe = new MemoryStream();
            TabletDisplayProgress.Write(pipe, TabletDisplayStage.ApplyConfig, mode, 8);
            TabletDisplayProgress.Write(pipe, TabletDisplayStage.VerifyActivation, mode, 809);
            TabletDisplayProgress.Write(pipe, TabletDisplayStage.ApplyMode, mode, 811);
            TabletDisplayProgress.Write(pipe, TabletDisplayStage.WriteResult, mode, finishedAt);
            pipe.Write(new byte[28]);
            pipe.Position = 0;
            var timing = new TabletDisplayProgress();
            var header = await timing.ReadHeaderAsync(pipe, CancellationToken.None);
            var log = new List<string>();
            timing.ReportSuccess(log.Add);
            check(header.All(value => value == 0) && (finishedAt == 931
                ? log.Single() == "[tablet-display-timing] selected=2064x3096@60/90 configMs=931 Start=8 ApplyConfig=801 VerifyActivation=2 ApplyMode=120"
                : log.Count == 0), $"helper interval {finishedAt} preserves the result without misattributing time");
        }
        foreach (var count in new[] { 1, 19 })
        {
            using var pipe = new MemoryStream();
            for (var i = 0; i < count; i++)
                TabletDisplayProgress.Write(pipe, count == 1 ? (TabletDisplayStage)999 : TabletDisplayStage.FindTarget, null);
            pipe.Position = 0;
            try { await new TabletDisplayProgress().ReadHeaderAsync(pipe, CancellationToken.None); throw new Exception("bad progress accepted"); }
            catch (InvalidOperationException) { check(true, count == 1 ? "unknown checkpoint rejected" : "excess checkpoints rejected"); }
        }
        using var observer = new NamedPipeClientStream(".", "InPalm-test-unused", PipeDirection.Out);
        TabletDisplayProgress.Write(observer, TabletDisplayStage.Rollback, mode);
        check(!observer.IsConnected, "rollback tolerates a disconnected observer");
    }

    private static async Task CheckNativeExitAsync(Action<bool, string> check)
    {
        using var signal = new EventWaitHandle(false, EventResetMode.ManualReset);
        using var helper = await ExitedProcessWithPendingHandle(signal);
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(2));
        using var cancel = new CancellationTokenSource();
        var first = helper.WaitForExitAsync(cancel.Token);
        var second = helper.WaitForExitAsync(timeout.Token);
        check(helper.Process.HasExited && helper.Running && !first.IsCompleted && !second.IsCompleted,
            "display waits stay pending after managed exit until the native handle signals");
        cancel.Cancel();
        try { await first.WaitAsync(timeout.Token); throw new Exception("display wait ignored cancellation"); }
        catch (OperationCanceledException ex) when (ex.CancellationToken == cancel.Token)
        {
            check(!second.IsCompleted && helper.Running, "cancelling one display wait preserves the other wait and handle");
        }
        signal.Set();
        await second.WaitAsync(timeout.Token);
        await helper.WaitForExitAsync(timeout.Token);
        check(!helper.Running, "late native exit releases pending and subsequent display waits");
    }

    private static async Task CheckEngineExitAsync(string root, Action<bool, string> check)
    {
        var data = Path.Combine(root, "engine-exit");
        Directory.CreateDirectory(Path.Combine(data, "logs"));
        var log = Path.Combine(data, "logs", "service.log");
        await using var runtime = new HostRuntime(root, data, interactive: true);
        var tablet = (Engine)Field("_tablet").GetValue(runtime)!;
        using var exited = new EventWaitHandle(false, EventResetMode.ManualReset);
        using var engine = await ExitedProcessWithPendingHandle(exited);
        tablet.Process = engine;
        tablet.ReadinessWatch = Stopwatch.StartNew();
        var stop = (Task)typeof(HostRuntime).GetMethod("StopEngineAsync", Flags)!
            .Invoke(runtime, [tablet, CancellationToken.None])!;
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(4));
        while (!stop.IsCompleted && (!File.Exists(log) || !File.ReadAllText(log).Contains("引擎停止信号")))
            await Task.Delay(10, deadline.Token);
        var pending = await Task.WhenAny(stop, Task.Delay(120)) != stop && engine.Running;
        exited.Set();
        await stop.WaitAsync(deadline.Token);
        var outcome = File.ReadAllText(log);
        check(pending && !outcome.Contains("强制结束") && outcome.Contains("引擎已优雅退出"),
            "engine grace waits for native exit after managed exit without forcing termination");
        check(tablet.Process is null && tablet.ReadinessWatch is null && tablet.Message == "已停止" && tablet.Failures == 0,
            "late engine teardown leaves no stale owner or retry after a requested stop");
    }

    private static async Task<OwnedProcess> ExitedProcessWithPendingHandle(EventWaitHandle exited)
    {
        var start = new ProcessStartInfo(Environment.ProcessPath!) { UseShellExecute = false, CreateNoWindow = true };
        if (Path.GetFileNameWithoutExtension(start.FileName).Equals("dotnet", StringComparison.OrdinalIgnoreCase))
            start.ArgumentList.Add(typeof(DisplayWaitChecks).Assembly.Location);
        start.ArgumentList.Add("--display-fixture-exit");
        var child = Process.Start(start)!;
        await child.WaitForExitAsync().WaitAsync(TimeSpan.FromSeconds(5));
        using var current = Process.GetCurrentProcess();
        if (!DuplicateHandle(current.Handle, exited.SafeWaitHandle.DangerousGetHandle(), current.Handle,
            out var lifetime, 0, false, 2)) throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error());
        return new(child, 0, IntPtr.Zero, lifetime);
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool DuplicateHandle(IntPtr sourceProcess, IntPtr sourceHandle, IntPtr targetProcess,
        out IntPtr targetHandle, uint access, bool inherit, uint options);
}
