using System.Diagnostics;
using System.IO.Pipes;
using System.Reflection;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;
using System.Text.Json;
using StreamHub.Host.Runtime;
using StreamHub.Service;

internal static class PipeChecks
{
    internal static async Task RunAsync(string root, Action<bool, string> check)
    {
        var name = "InPalm-check-" + Guid.NewGuid().ToString("N");
        var logs = Directory.CreateDirectory(Path.Combine(root, name, "logs"));
        await using var runtime = new HostRuntime(root, Path.Combine(root, name), interactive: false);
        FieldInfo Field(string key) => typeof(HostRuntime).GetField(key, BindingFlags.NonPublic | BindingFlags.Instance)!;
        using var identity = WindowsIdentity.GetCurrent();
        Field("_ownerSid").SetValue(runtime, identity.User);
        var gate = (SemaphoreSlim)Field("_gate").GetValue(runtime)!;
        var session = (LiveSessionState)Field("_remoteSession").GetValue(runtime)!;
        session.Prepare(Fixture.Lease, Fixture.Client, DateTimeOffset.UtcNow);
        using var stop = new CancellationTokenSource(TimeSpan.FromSeconds(20));
        var security = new PipeSecurity();
        security.AddAccessRule(new PipeAccessRule(identity.User!, PipeAccessRights.FullControl, AccessControlType.Allow));
        var listener = runtime.ListenOnPipeAsync(name, security, stop.Token);
        async Task<NamedPipeClientStream> Send(RuntimeRequest request)
        {
            var pipe = new NamedPipeClientStream(".", name, PipeDirection.InOut, PipeOptions.Asynchronous,
                TokenImpersonationLevel.Impersonation);
            try
            {
                var connect = pipe.ConnectAsync(2500, stop.Token);
                if (await Task.WhenAny(listener, connect) == listener) await listener;
                await connect;
                var json = JsonSerializer.Serialize(request, RuntimeProtocol.JsonOptions);
                await pipe.WriteAsync(Encoding.UTF8.GetBytes(json + "\n"), stop.Token);
                return pipe;
            }
            catch { pipe.Dispose(); throw; }
        }
        async Task<bool> Succeeded(NamedPipeClientStream pipe)
        {
            using var reader = new StreamReader(pipe, leaveOpen: true);
            var line = await reader.ReadLineAsync(stop.Token);
            return line != null && JsonSerializer.Deserialize<RuntimeResponse>(line, RuntimeProtocol.JsonOptions)!.Success;
        }
        async Task<long?> ReadRemoteGeneration()
        {
            using var pipe = await Send(new("status"));
            using var reader = new StreamReader(pipe);
            using var response = JsonDocument.Parse((await reader.ReadLineAsync(stop.Token))!);
            var status = response.RootElement.GetProperty("status");
            return status.TryGetProperty("remoteLeaseGeneration", out var value) && value.ValueKind == JsonValueKind.Number
                ? value.GetInt64() : null;
        }
        check(await ReadRemoteGeneration() is null, "prepared lease has no live heartbeat yet");
        var heartbeat = new RuntimeRequest("remote-heartbeat", "remote", LeaseId: Fixture.Lease,
            ClientId: Fixture.Client, StreamReady: true);
        var desktop = new RuntimeRequest("remote-desktop", "remote", LeaseId: Fixture.Lease,
            ClientId: Fixture.Client, ClipboardAction: "status");
        var held = new List<NamedPipeClientStream>();
        await gate.WaitAsync(stop.Token);
        try
        {
            held.Add(await Send(new("status")));
            held.Add(await Send(new("receiver-list")));
            for (int i = 2; i < 8; i++) held.Add(await Send(new("status")));
            var next = Send(heartbeat);
            await Task.WhenAny(listener, next, Task.Delay(150));
            if (listener.IsCompleted) await listener;
            check(!next.IsCompleted, "eight slow queries apply backpressure without killing the listener");
            held[0].Dispose();
            using (var ninth = await next)
                check(await Succeeded(ninth) && session.IsStreaming(DateTimeOffset.UtcNow),
                    "abandoned status frees a slot for the waiting heartbeat while the runtime gate is still busy");
            held.Add(await Send(new("status")));
            held[1].Dispose();
            using (var another = await Send(heartbeat))
                check(await Succeeded(another), "abandoned receiver-list also releases its slot before the gate opens");
            gate.Release();
            foreach (var pipe in held.Skip(2)) check(await Succeeded(pipe), "live status request survives saturation");
            var generation = await ReadRemoteGeneration();
            check(generation == session.Generation, "local status reports a live generation after the authenticated heartbeat");
            var entered = new TaskCompletionSource<CancellationToken>(TaskCreationOptions.RunContinuationsAsynchronously);
            var finish = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            runtime.DesktopInputRequest = async (_, _, token) =>
            {
                entered.TrySetResult(token);
                await finish.Task.WaitAsync(token);
                return (new DesktopInputState(Known: true), new LoginInputResult("status"));
            };
            using var running = await Send(desktop);
            var runningToken = await entered.Task.WaitAsync(stop.Token);
            using var queued = await Send(desktop);
            var waiting = new List<NamedPipeClientStream>();
            for (int i = 0; i < 6; i++) waiting.Add(await Send(new("status")));
            held.AddRange(waiting);
            try
            {
                var pending = Send(heartbeat);
                await Task.WhenAny(listener, pending, Task.Delay(150));
                check(!pending.IsCompleted, "a running desktop probe and seven queued queries occupy all slots");
                queued.Dispose();
                using (var pulse = await pending)
                    check(await Succeeded(pulse), "abandoned queued desktop status frees a heartbeat slot during a slow probe");
                var waits = File.ReadLines(Path.Combine(logs.FullName, "service.log"))
                    .Where(line => line.Contains("[pipe-wait] ")).ToArray();
                check(waits.Any(line =>
                {
                    var slots = line.Split(" slots=").Last().Split(',');
                    return slots.Length == 8 && slots.Count(s => s == "desktop-status") == 2 && slots.Count(s => s == "status") == 6;
                }) && waits.All(line => !line.Contains(Fixture.Lease) && !line.Contains(Fixture.Client)),
                    "slow admission reports only the eight workload categories without session identifiers");
                running.Dispose();
                await Task.Delay(150, stop.Token);
                check(!runningToken.IsCancellationRequested && gate.CurrentCount == 0,
                    "disconnect does not cancel desktop work once admitted");
            }
            finally { finish.TrySetResult(); }
            foreach (var pipe in waiting) check(await Succeeded(pipe), "live query completes after desktop probe");
            using (var open = await Send(desktop))
                check(await Succeeded(open), "live desktop status still returns a response");
            async Task Exchange(int index)
            {
                using var request = await Send(index % 2 == 0 ? heartbeat : new("status"));
                if (!await Succeeded(request)) throw new Exception("failed request after pipe reuse");
            }
            for (int i = 0; i < 8; i++) await Task.WhenAll(Enumerable.Range(0, 12).Select(Exchange));
            check(!listener.IsCompleted, "96 mixed requests in bursts of 12 reuse slots on the same listener");
            check(await ReadRemoteGeneration() == generation, "repeated heartbeats preserve the observed generation");
            await CheckQueuedPreparesAsync();
            check(await ReadRemoteGeneration() is null, "released remote lease has no live generation");
            await CheckReleaseDuringDetachAsync(false);
            await CheckReleaseDuringDetachAsync(true);
            await CheckTabletHeartbeatsAsync();
            await gate.WaitAsync(stop.Token);
            for (int i = 0; i < 8; i++) held.Add(await Send(new("status")));
            stop.Cancel();
            try { await listener.WaitAsync(TimeSpan.FromSeconds(2)); }
            catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
            check(!listener.IsFaulted, "shutdown cancels a full listener without waiting for the request deadline");
        }
        finally
        {
            stop.Cancel();
            foreach (var pipe in held) pipe.Dispose();
        }

        async Task CheckQueuedPreparesAsync()
        {
            int configured = 0, detached = 0;
            Field("_configureTabletMode").SetValue(runtime, (Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>>)
                ((_, _) => { configured++; throw new InvalidOperationException("injected configuration failure"); }));
            Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)(_ => { detached++; return Task.CompletedTask; }));
            var tablet = new RuntimeRequest("tablet-prepare", "tablet", Width: 1280, Height: 720, RefreshRate: 60,
                Orientation: 0, LeaseId: "queued-tablet", ClientId: Fixture.Client, EncoderProbe: "sdr-h264");
            var remote = new RuntimeRequest("remote-prepare", "remote", LeaseId: "queued-remote", ClientId: Fixture.Client, EncoderProbe: "sdr-h264");
            var failures = new List<string>();
            foreach (var request in new[] { heartbeat with { Command = "remote-reconfigure", StreamReady = null }, tablet, remote })
            {
                await gate.WaitAsync(stop.Token);
                var queries = new List<NamedPipeClientStream>();
                for (int i = 0; i < 7; i++) queries.Add(await Send(new("status")));
                held.AddRange(queries);
                using var abandoned = await Send(request);
                var next = Send(heartbeat);
                await Task.WhenAny(next, Task.Delay(150, stop.Token));
                check(!next.IsCompleted, request.Command + " occupies the last slot while queued");
                abandoned.Dispose();
                var freed = await Task.WhenAny(next, Task.Delay(1200, stop.Token)) == next;
                if (freed) freed = await Succeeded(await next).WaitAsync(TimeSpan.FromSeconds(1));
                // The previous remote stream ends before a delayed prepare could claim its place.
                if (request == remote) session.End(Fixture.Lease, Fixture.Client);
                gate.Release();
                (await next).Dispose();
                foreach (var query in queries)
                    if (!await Succeeded(query)) throw new Exception("a live status failed during prepare cancellation");
                using var barrier = await Send(new("status"));
                check(await Succeeded(barrier), "status after " + request.Command + " cancellation");
                var claimed = session.OwnsLeaseForCleanup(remote.LeaseId!, Fixture.Client);
                Console.WriteLine($"prepare-queue command={request.Command} heartbeat={freed} configured={configured} detached={detached} claimed={claimed}");
                if (!freed || claimed || configured != 0 || detached != 0) failures.Add(request.Command);
            }
            check(failures.Count == 0, "abandoned prepares must release slots without changing desktop or lease: " + string.Join(", ", failures));
            using var liveRemote = await Send(remote);
            check(await Succeeded(liveRemote) && session.OwnsLeaseForCleanup(remote.LeaseId!, Fixture.Client),
                "live remote prepare can still reserve the lease");
            await gate.WaitAsync(stop.Token);
            using var ending = await Send(remote with { Command = "remote-release" });
            ending.WaitForPipeDrain();
            ending.Dispose();
            await Task.Delay(150, stop.Token);
            gate.Release();
            using var afterEnd = await Send(new("status"));
            check(await Succeeded(afterEnd) && !session.HasLease(DateTimeOffset.UtcNow),
                "queued release still ends the remote lease after caller disconnect");
            using var liveTablet = await Send(tablet);
            check(!await Succeeded(liveTablet) && configured == 1 && detached == 1,
                "live tablet prepare still reaches configuration and cleans up on failure");

            var started = new TaskCompletionSource<CancellationToken>(TaskCreationOptions.RunContinuationsAsynchronously);
            var resume = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            async Task<TabletDisplayNegotiation> Configure(TabletDisplayRequest request, CancellationToken token)
            {
                started.SetResult(token);
                await resume.Task.WaitAsync(token);
                throw new InvalidOperationException("injected failure after caller disconnect");
            }
            Field("_configureTabletMode").SetValue(runtime, (Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>>)Configure);
            using var admitted = await Send(tablet with { LeaseId = "admitted-tablet" });
            var token = await started.Task.WaitAsync(stop.Token);
            admitted.Dispose();
            await Task.Delay(150, stop.Token);
            resume.SetResult();
            using var release = await Send(tablet with { Command = "tablet-release", LeaseId = "admitted-tablet" });
            check(await Succeeded(release) && !token.IsCancellationRequested && detached == 2,
                "disconnect during admitted tablet configuration leaves its cleanup intact");
        }

        async Task CheckReleaseDuringDetachAsync(bool running)
        {
            var lease = running ? "detach-running" : "detach-remote";
            var request = new RuntimeRequest("remote-prepare", "remote", LeaseId: lease, ClientId: Fixture.Client, EncoderProbe: "sdr-h264");
            using var start = await Send(request);
            check(await Succeeded(start), "prepare before idle display reconciliation");
            using var pulse = await Send(request with { Command = "remote-heartbeat", StreamReady = true });
            check(await Succeeded(pulse) && session.IsStreaming(DateTimeOffset.UtcNow),
                "remote is active before idle tablet reconciliation");
            check(await ReadRemoteGeneration() == session.Generation && session.Generation > 1,
                "replacement remote lease has a distinct generation");
            var end = request with { Command = "remote-release", EndBackend = true, ExitReason = "user" };
            using var backend = new Fixture(root);
            using var live = new OwnedProcess(Process.GetCurrentProcess(), 1, IntPtr.Zero);
            var remote = (Engine)Field("_remote").GetValue(runtime)!;
            var originalBackend = Field("_backend").GetValue(runtime);
            var originalProbe = Field("_probe").GetValue(runtime);
            var info = new SlowEngineInfo { DelayMs = 0, BusyReads = 1 };
            using var probe = new HttpClient(info) { Timeout = TimeSpan.FromMilliseconds(900) };
            int locks = 0;
            if (running)
            {
                Field("_backend").SetValue(runtime, backend.Backend);
                Field("_probe").SetValue(runtime, probe);
                Field("_lockOnExitEnabled").SetValue(runtime, true);
                runtime.LockDesktopRequest = _ => { locks++; return Task.CompletedTask; };
                remote.Process = live;
            }
            var finish = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            int attempts = 0;
            Field("_disableDisplay").SetValue(runtime, (Func<CancellationToken, Task>)(token => { attempts++; return finish.Task.WaitAsync(token); }));
            await gate.WaitAsync(stop.Token);
            var detach = (Task)typeof(HostRuntime).GetMethod("TryCleanupDisplayAsync", BindingFlags.NonPublic | BindingFlags.Instance)!
                .Invoke(runtime, [stop.Token])!;
            try
            {
                using var ending = await Send(end);
                using var reader = new StreamReader(ending, leaveOpen: true);
                var watch = Stopwatch.StartNew();
                var line = await reader.ReadLineAsync(stop.Token);
                watch.Stop();
                var answered = line != null && watch.ElapsedMilliseconds < 8000;
                var retained = session.OwnsLeaseForCleanup(request.LeaseId!, Fixture.Client);
                Console.WriteLine($"detach-release ms={watch.ElapsedMilliseconds} answered={answered} retained={retained} detaching={!detach.IsCompleted} attempts={attempts}");
                check(answered && !retained && !detach.IsCompleted && attempts == 1,
                    "remote release completes within Android's end budget while display cleanup is blocked");
                var result = JsonSerializer.Deserialize<RuntimeResponse>(line!, RuntimeProtocol.JsonOptions)!;
                check(result.Success && result.PayloadJson!.Contains("\"completed\":true"), "exact remote release receipt during detach");
                using var retry = await Send(end);
                using var duplicate = new StreamReader(retry, leaveOpen: true);
                var receipt = JsonSerializer.Deserialize<RuntimeResponse>((await duplicate.ReadLineAsync(stop.Token))!, RuntimeProtocol.JsonOptions)!;
                check(receipt.Success && receipt.PayloadJson!.Contains("\"alreadyCompleted\":true"), "remote retry during detach returns the prior receipt");
                if (running)
                {
                    Console.WriteLine($"backend-release ms={watch.ElapsedMilliseconds} posts={backend.Posts} reads={info.Reads} locks={locks} snapshot={result.Status != null}");
                    check(backend.Posts == 1 && info.Reads == 2 && locks == 1 && result.Status == null && live.Running,
                        "one close, BUSY then FREE and one lock suffice for the first receipt and retry");
                    using var status = await Send(new("status"));
                    check(await Succeeded(status) && info.Reads == 3, "explicit status still reads the engine after release");
                }
                using var stale = await Send(request with { Command = "remote-heartbeat", StreamReady = true });
                check(!await Succeeded(stale) && !detach.IsCompleted, "old remote heartbeat stays rejected while detach is pending");
            }
            finally
            {
                finish.TrySetResult();
                await detach.WaitAsync(stop.Token);
                gate.Release();
            }
            var next = request with { LeaseId = lease + "-reconnected" };
            using var reconnect = await Send(next);
            check(await Succeeded(reconnect) && attempts == 1, "new remote lease after one successful tablet detach");
            using var old = await Send(end);
            check(await Succeeded(old) && session.OwnsLeaseForCleanup(next.LeaseId!, Fixture.Client), "late release of prior lease keeps the new connection");
            if (running)
            {
                check(live.Running && backend.Posts == 1 && locks == 1, "late close never stops or locks the replacement");
                remote.Process = null;
                runtime.LockDesktopRequest = null;
                Field("_lockOnExitEnabled").SetValue(runtime, false);
                Field("_backend").SetValue(runtime, originalBackend);
                Field("_probe").SetValue(runtime, originalProbe);
            }
            using var release = await Send(next with { Command = "remote-release" });
            check(await Succeeded(release), "release reconnected lease");
        }

        async Task CheckTabletHeartbeatsAsync()
        {
            var beat = new RuntimeRequest("tablet-heartbeat", "tablet", LeaseId: "tablet-pulse", ClientId: Fixture.Client);
            var expiry = Field("_tabletHeartbeatExpiresAt");
            var original = DateTimeOffset.UtcNow.AddSeconds(12);
            Field("_tabletLeaseId").SetValue(runtime, beat.LeaseId);
            Field("_tabletClientId").SetValue(runtime, beat.ClientId);
            Field("_tabletStreamingSeen").SetValue(runtime, true);
            Field("_tabletTargetVerified").SetValue(runtime, true);
            expiry.SetValue(runtime, original);

            // Hold the same reservation as a display operation. A live status should be able to pass it.
            await gate.WaitAsync(stop.Token);
            var resume = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            var wait = (Task)typeof(HostRuntime).GetMethod("WaitForDisplayAsync", BindingFlags.NonPublic | BindingFlags.Instance)!
                .Invoke(runtime, [resume.Task])!;
            var pulses = new List<NamedPipeClientStream>();
            for (int i = 0; i < 8; i++) pulses.Add(await Send(beat));
            held.AddRange(pulses);
            var query = Send(new("status"));
            await Task.WhenAny(query, Task.Delay(150, stop.Token));
            check(!query.IsCompleted, "eight pending tablet pulses fill the listener during a display change");
            foreach (var pulse in pulses) pulse.Dispose();
            bool freed = await Task.WhenAny(query, Task.Delay(1200, stop.Token)) == query;
            if (freed) freed = await Succeeded(await query).WaitAsync(TimeSpan.FromSeconds(1));
            resume.SetResult();
            await wait.WaitAsync(stop.Token);
            gate.Release();
            (await query).Dispose();
            using var barrier = await Send(new("status"));
            check(await Succeeded(barrier), "status works after the display reservation is released");
            bool renewed = (DateTimeOffset)expiry.GetValue(runtime)! != original;
            Console.WriteLine($"tablet-pulse queue freed={freed} staleRenewed={renewed}");

            var remote = (Engine)Field("_remote").GetValue(runtime)!;
            var tablet = (Engine)Field("_tablet").GetValue(runtime)!;
            using var live = new OwnedProcess(Process.GetCurrentProcess(), 1, IntPtr.Zero);
            var info = new SlowEngineInfo();
            ((HttpClient)Field("_probe").GetValue(runtime)!).Dispose();
            Field("_probe").SetValue(runtime, new HttpClient(info) { Timeout = TimeSpan.FromMilliseconds(900) });
            remote.Process = tablet.Process = live;
            try
            {
                expiry.SetValue(runtime, original);
                var watch = Stopwatch.StartNew();
                using var caller = await Send(beat);
                var ok = await Succeeded(caller);
                watch.Stop();
                int reads = info.Reads;
                var extended = (DateTimeOffset)expiry.GetValue(runtime)!;
                Console.WriteLine($"tablet-pulse live success={ok} probes={reads} elapsedMs={watch.ElapsedMilliseconds} renewed={extended > original}");
                info.DelayMs = 0;
                using var wrong = await Send(beat with { ClientId = "other-client" });
                var refused = !await Succeeded(wrong) && (DateTimeOffset)expiry.GetValue(runtime)! == extended;
                int rejectedReads = info.Reads - reads;
                Console.WriteLine($"tablet-pulse invalid refused={refused} probes={rejectedReads}");
                var expired = DateTimeOffset.UtcNow.AddSeconds(-1);
                expiry.SetValue(runtime, expired);
                using var late = await Send(beat);
                check(!await Succeeded(late) && (DateTimeOffset)expiry.GetValue(runtime)! == expired,
                    "a matching tablet heartbeat cannot revive an expired stream");
                var beforeStatus = info.Reads;
                using var status = await Send(new("status"));
                check(await Succeeded(status) && info.Reads == beforeStatus + 2,
                    "explicit status still probes both engines after a tablet heartbeat");
                check(freed && !renewed && ok && extended > original && watch.ElapsedMilliseconds < 1500 && refused && beforeStatus == 0,
                    "only a live matching tablet pulse renews its lease without waiting for engine snapshots");
            }
            finally { remote.Process = tablet.Process = null; }
        }
    }

    private sealed class SlowEngineInfo : HttpMessageHandler
    {
        public int DelayMs = 800;
        public int Reads, BusyReads;

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken token)
        {
            Reads++;
            await Task.Delay(DelayMs, token);
            var state = Reads <= BusyReads ? "<state>SUNSHINE_SERVER_BUSY</state><currentgame>1</currentgame>" : WireChecks.ServerInfo.Free;
            return new(System.Net.HttpStatusCode.OK) { Content = new StringContent($"<root status_code=\"200\">{state}</root>") };
        }
    }
}
