using System.Net;
using System.Reflection;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Http;
using StreamHub.Host.Display;
using StreamHub.Host.Runtime;
using StreamHub.Service;

internal static class WireChecks
{
    internal sealed class ServerInfo : HttpMessageHandler
    {
        public HttpStatusCode HttpStatus = HttpStatusCode.OK;
        public HttpContent? Body;
        public int Code = 200;
        public string Probe = "";
        public const string Free = "<state>SUNSHINE_SERVER_FREE</state><currentgame>0</currentgame>";
        public string State = Free;
        public Action? OnRead;
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken token)
        {
            OnRead?.Invoke();
            return Task.FromResult(new HttpResponseMessage(HttpStatus) { Content = Body ?? new StringContent(
                $"<root status_code=\"{Code}\">{State}<streamhub_probe_cache>ready</streamhub_probe_cache>{Probe}</root>") });
        }
    }

    private sealed class HeldResponse : HttpMessageHandler
    {
        public readonly TaskCompletionSource<HttpResponseMessage> Reply = new(TaskCreationOptions.RunContinuationsAsynchronously);
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken token) =>
            Reply.Task.WaitAsync(token);
    }

    private sealed class BlockedBody : HttpContent
    {
        public readonly TaskCompletionSource Entered = new(TaskCreationOptions.RunContinuationsAsynchronously);
        protected override bool TryComputeLength(out long length) { length = 0; return false; }
        protected override Task SerializeToStreamAsync(Stream stream, TransportContext? context) =>
            throw new InvalidOperationException("Body read requires a cancellation token.");
        protected override Task SerializeToStreamAsync(Stream stream, TransportContext? context, CancellationToken token)
        {
            Entered.SetResult();
            return Task.Delay(Timeout.Infinite, token);
        }
    }

    internal static async Task CaptureTimingAsync(string root, Action<bool, string> check)
    {
        // Only the status reader runs. Neither the service constructor nor its supervisor, pipes or helpers run.
        var runtime = (HostRuntime)System.Runtime.CompilerServices.RuntimeHelpers.GetUninitializedObject(typeof(HostRuntime));
        const BindingFlags flags = BindingFlags.Instance | BindingFlags.NonPublic;
        void Set(string field, object? value) => typeof(HostRuntime).GetField(field, flags)!.SetValue(runtime, value);
        using var process = new OwnedProcess(System.Diagnostics.Process.GetCurrentProcess(), 1, IntPtr.Zero);
        var tablet = new Engine("tablet", true) { Process = process };
        var remote = new Engine("remote", true) { Process = process };
        var info = new ServerInfo { HttpStatus = HttpStatusCode.ServiceUnavailable };
        using var http = new HttpClient(info);
        Set("_probe", http);
        Set("_data", root);
        Set("_interactive", true);
        Set("_tablet", tablet);
        Set("_remote", remote);
        Set("_remoteBackendRelease", new RemoteBackendRelease());
        var mode = new TabletDisplayMode(1920, 1080, 60, 0);
        var display = new TabletDisplayNegotiation(mode, [mode], Guid.NewGuid());
        Set("_tabletLeaseId", Fixture.Lease);
        Set("_tabletDisplay", display);
        Set("_tabletEngineOutput", display.Output);
        var read = typeof(HostRuntime).GetMethod("GetEngineStatusAsync", flags)!;
        Task<EngineStatus> Read(Engine engine, CancellationToken token = default) =>
            (Task<EngineStatus>)read.Invoke(runtime, [engine, token])!;
        var entered = new TaskCompletionSource<long>(TaskCreationOptions.RunContinuationsAsynchronously);
        var pending = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        int verifies = 0;
        Task<bool> Verify(TabletDisplayNegotiation expected, CancellationToken token)
        {
            if (expected != display) throw new Exception("unexpected display");
            if (++verifies != 1) return Task.FromResult(verifies == 2);
            entered.SetResult(TimeProvider.System.GetTimestamp());
            return pending.Task.WaitAsync(token);
        }
        Set("_verifyTabletMode", (Func<TabletDisplayNegotiation, CancellationToken, Task<bool>>)Verify);
        tablet.BeginCapture();
        var initial = await Read(tablet);
        check(initial is { Healthy: false, CaptureTiming.FirstServerInfo200Timestamp: null } && verifies == 0,
            "HTTP 503 with XML status 200 does not produce a timing or invoke verification");

        info.HttpStatus = HttpStatusCode.OK;
        using var cancel = new CancellationTokenSource();
        var before = TimeProvider.System.GetTimestamp();
        var blocked = Read(tablet, cancel.Token);
        var verifying = await entered.Task.WaitAsync(TimeSpan.FromSeconds(2));
        var first = tablet.CaptureTiming!.FirstServerInfo200Timestamp;
        check(!blocked.IsCompleted && first >= before && first <= verifying,
            "HTTP 200 is recorded while the exact display check is still blocked");
        cancel.Cancel();
        try { check(!(await blocked.WaitAsync(TimeSpan.FromSeconds(2))).Healthy, "cancelled verification is not ready"); }
        catch (OperationCanceledException) { check(blocked.IsCanceled, "cancelled verification cannot publish readiness"); }
        var retry = await Read(tablet);
        var wire = JsonSerializer.Serialize(retry, RuntimeProtocol.JsonOptions);
        var received = JsonSerializer.Deserialize<EngineStatus>(wire, RuntimeProtocol.JsonOptions)!;
        check(received.Healthy && verifies == 2 && received.CaptureTiming == initial.CaptureTiming! with { FirstServerInfo200Timestamp = first },
            "retry re-verifies and preserves the cancelled poll's first 200 across IPC serialization");

        tablet.BeginCapture();
        Set("_tabletTargetVerified", null);
        info.Code = 503;
        var invalid = await Read(tablet);
        check(!invalid.Healthy && verifies == 2 && invalid.CaptureTiming!.FirstServerInfo200Timestamp >= invalid.CaptureTiming.StartedTimestamp &&
            invalid.CaptureTiming.StartedTimestamp > first, "same-engine preparation starts fresh; HTTP 200 with invalid XML status stays unhealthy");
        info.Code = 200;
        var failed = await Read(tablet);
        check(failed is { Healthy: false, TabletCaptureUnavailable: true } && verifies == 3 && failed.CaptureTiming == invalid.CaptureTiming,
            "a later display rejection remains terminal and cannot replace the first HTTP 200");
        tablet.BeginCapture();
        Set("_tabletTargetVerified", null);
        info.Probe = "<streamhub_encoder_probe>failed</streamhub_encoder_probe>";
        var encoderFailed = await Read(tablet);
        check(encoderFailed is { Healthy: false, TabletCaptureUnavailable: true, CaptureTiming.FirstServerInfo200Timestamp: not null } && verifies == 3,
            "HTTP 200 does not override an encoder probe failure");
        info.Probe = "";
        remote.BeginCapture();
        info.HttpStatus = HttpStatusCode.Accepted;
        var accepted = await Read(remote);
        check(accepted.Healthy && accepted.CaptureTiming!.FirstServerInfo200Timestamp is null,
            "HTTP 202 with valid XML retains the existing remote health rule without fabricating HTTP 200");
        info.HttpStatus = HttpStatusCode.OK;
        var ready = await Read(remote);
        check(ready.Healthy && ready.CaptureTiming!.FirstServerInfo200Timestamp >= ready.CaptureTiming.StartedTimestamp && verifies == 3,
            "remote captures its own HTTP response without invoking tablet verification");
        foreach (var reason in new[] { "cancel", "timeout" })
        {
            var body = new BlockedBody();
            var handler = new ServerInfo { Body = body };
            using var probe = new HttpClient(handler) { Timeout = TimeSpan.FromMilliseconds(reason == "cancel" ? 5000 : 300) };
            Set("_probe", probe);
            remote.BeginCapture();
            using var caller = new CancellationTokenSource();
            var reading = Read(remote, caller.Token);
            await body.Entered.Task.WaitAsync(TimeSpan.FromSeconds(2));
            var observed = remote.CaptureTiming;
            check(!reading.IsCompleted && observed?.FirstServerInfo200Timestamp is not null,
                "headers record the first HTTP 200 before the body completes: " + reason);
            if (reason == "cancel") caller.Cancel();
            try { check(!(await reading.WaitAsync(TimeSpan.FromSeconds(2))).Healthy, "blocked body is not ready: " + reason); }
            catch (OperationCanceledException) when (caller.IsCancellationRequested)
            { check(reading.IsCanceled, "caller cancellation interrupts a blocked body"); }
            handler.Body = null;
            var recovered = await Read(remote);
            check(recovered.Healthy && recovered.CaptureTiming == observed, "body retry retains the first 200 after " + reason);
        }

        var held = new HeldResponse();
        using var cold = new HttpClient(held);
        remote.ReadinessWatch = System.Diagnostics.Stopwatch.StartNew();
        Set("_startupProbe", cold);
        Set("_probe", http);
        Set("_tabletTargetVerified", true);
        var tabletRead = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        info.OnRead = () => tabletRead.TrySetResult();
        info.Probe = "<streamhub_encoder_probe>ready</streamhub_encoder_probe>";
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        var readBoth = typeof(HostRuntime).GetMethod("GetEngineStatusesAsync", flags)!;
        var pair = (Task<(EngineStatus Remote, EngineStatus Tablet)>)readBoth.Invoke(runtime, [deadline.Token])!;
        await tabletRead.Task.WaitAsync(TimeSpan.FromSeconds(2));
        check(!pair.IsCompleted, "tablet read starts while remote is pending; the snapshot still waits for both");
        held.Reply.SetResult(new HttpResponseMessage(HttpStatusCode.ServiceUnavailable));
        var snapshot = await pair.WaitAsync(deadline.Token);
        check(!snapshot.Remote.Healthy && snapshot.Tablet.Healthy, "a failed remote probe cannot hide or swap a healthy tablet response");
    }

    internal static async Task<int> RunAsync(string root)
    {
        int checks = 0;
        void Check(bool ok, string label) { if (!ok) throw new Exception(label); checks++; Console.WriteLine("PASS " + label); }
        var requests = new List<RuntimeRequest>();
        var devices = new ControlDeviceRegistry();
        var owner = devices.Issue("cleanup-client-owner", "fixture device");
        var other = devices.Issue("other-device-client", "other fixture");
        var status = new RuntimeStatus("fixture-pc", "fixture", new("remote", true, true, 42, 48989, true, "pending", BackendReleasePending:true),
            new("tablet", false, false, null, 49089, false, "stopped"), new(false, false, null, "stopped"), "fixture", "fixture", DateTimeOffset.UtcNow);
        const string staleLease = "previous-tablet-lease";
        const string staleMessage = "副屏连接标识已失效，请重新连接。";
        int releaseStatus = 200;
        bool obsolete = false;
        var mode = new TabletDisplayMode(1080, 1920, 60, 90, Degraded: true);
        var ipc = new RuntimeClient((request, _) =>
        {
            requests.Add(request);
            if (request.Command == "tablet-heartbeat")
                return Task.FromResult(new RuntimeResponse(true, "renewed"));
            if (request.Command == "tablet-release")
                return Task.FromResult(request.LeaseId == staleLease
                    ? new RuntimeResponse(false, staleMessage)
                    : new RuntimeResponse(true, "released"));
            if (request.Command == "tablet-prepare")
                return Task.FromResult(new RuntimeResponse(true, "prepared", status, JsonSerializer.Serialize(mode, RuntimeProtocol.JsonOptions)));
            return Task.FromResult(request.EndBackend == true
                ? new RuntimeResponse(releaseStatus == 200, "fixture result", PayloadJson: JsonSerializer.Serialize(new {
                    leaseId=request.LeaseId,clientId=request.ClientId,completed=!obsolete,obsolete,alreadyCompleted=!obsolete }), ErrorStatus:releaseStatus)
                : new RuntimeResponse(true, "fixture result", status));
        });
        await using var api = new ControlApiServer(ipc, (_, _, _) => throw new Exception("Desktop forbidden"),
            new ControlApiIdentity([], []), X509KeyStorageFlags.EphemeralKeySet, deviceRegistry:devices);
        var flags = BindingFlags.Instance | BindingFlags.NonPublic;
        typeof(ControlApiServer).GetField("_token", flags)!.SetValue(api, RandomNumberGenerator.GetBytes(32));
        var handle = typeof(ControlApiServer).GetMethod("HandleAsync", flags)!;
        async Task<(int Status, string Body)> Send(string path, object? body, byte[]? credential = null)
        {
            var context = new DefaultHttpContext();
            context.Connection.RemoteIpAddress = IPAddress.Parse("192.0.2.129");
            context.Request.Method = body is null ? "GET" : "POST";
            context.Request.Path = path;
            context.Request.Headers.Authorization = "Bearer " + Convert.ToHexString(credential ?? owner.Token);
            if (body is not null)
            {
                var bytes = JsonSerializer.SerializeToUtf8Bytes(body);
                context.Request.ContentType = "application/json";
                context.Request.ContentLength = bytes.Length;
                context.Request.Body = new MemoryStream(bytes);
            }
            context.Response.Body = new MemoryStream();
            await (Task)handle.Invoke(api, [context])!;
            return (context.Response.StatusCode, Encoding.UTF8.GetString(((MemoryStream)context.Response.Body).ToArray()));
        }
        var info = await Send("/v1/info", null);
        using (var json = JsonDocument.Parse(info.Body))
            Check(info.Status == 200 && json.RootElement.GetProperty("capabilities").GetProperty("remoteBackendRelease").GetBoolean() &&
                json.RootElement.GetProperty("remote").GetProperty("backendReleasePending").GetBoolean(), "info negotiates capability and exposes pending state");
        var idleTablet = status.Tablet;
        foreach (var (pending, cloned) in new[] { (false, false), (true, false), (true, true) })
        {
            status = status with { Tablet = idleTablet with { DesktopCleanupPending = pending, TabletDisplayCloned = cloned } };
            var response = await Send("/v1/info", null);
            using var json = JsonDocument.Parse(response.Body);
            var infoTablet = json.RootElement.GetProperty("tablet");
            Check(response.Status == 200 && infoTablet.GetProperty("desktopCleanupPending").GetBoolean() == pending &&
                infoTablet.GetProperty("tabletDisplayCloned").GetBoolean() == cloned, $"info reports pending={pending} tablet.tabletDisplayCloned={cloned}");
        }
        status = status with { Tablet = idleTablet };
        requests.Clear();
        var body = new {mode="remote",leaseId=Fixture.Lease,clientId=Fixture.Client,endBackend=true};
        var ended = await Send("/v1/session/end", body);
        using (var json = JsonDocument.Parse(ended.Body))
        {
            var receipt = json.RootElement.GetProperty("backendRelease");
            Check(ended.Status == 200 && receipt.GetProperty("leaseId").GetString() == Fixture.Lease &&
                receipt.GetProperty("clientId").GetString() == Fixture.Client && receipt.GetProperty("completed").GetBoolean() &&
                !receipt.GetProperty("obsolete").GetBoolean(),
                "HTTP end returns exact completion receipt without a current-idle claim");
        }
        Check(requests.Single().EndBackend == true && requests[0].ControllerCredentialId == owner.Principal.Id,
            "flagged end forwards authenticated device identity");
        requests.Clear();
        obsolete = true;
        var old = await Send("/v1/session/end", body);
        using (var json = JsonDocument.Parse(old.Body))
        {
            var receipt = json.RootElement.GetProperty("backendRelease");
            Check(old.Status == 200 && receipt.GetProperty("leaseId").GetString() == Fixture.Lease &&
                receipt.GetProperty("clientId").GetString() == Fixture.Client && !receipt.GetProperty("completed").GetBoolean() &&
                receipt.GetProperty("obsolete").GetBoolean(), "HTTP carries exact boolean obsolete/completed alternatives");
            Check(!json.RootElement.TryGetProperty("remote", out _) && !json.RootElement.TryGetProperty("status", out _),
                "obsolete response contains no current backend idle claim");
        }
        obsolete = false;
        requests.Clear();
        foreach (var invalid in new[] {
            ("/v1/session/heartbeat", "remote", true), ("/v1/session/heartbeat", "remote", false),
            ("/v1/session/end", "tablet", true), ("/v1/session/end", "tablet", false) })
            Check((await Send(invalid.Item1, new {mode=invalid.Item2,leaseId=Fixture.Lease,clientId=Fixture.Client,endBackend=invalid.Item3})).Status == 400,
                "endBackend is restricted to remote session/end");
        Check(requests.Count == 0, "invalid flags never reach runtime");
        Check((await Send("/v1/session/end", body, other.Token)).Status == 403 && requests.Count == 0,
            "other credential cannot claim the original client");
        var legacy = await Send("/v1/session/end", new {mode="remote",leaseId=Fixture.Lease,clientId=Fixture.Client});
        Check(legacy.Status == 200 && requests.Single().EndBackend is null, "legacy/preparation cancellation remains unflagged");
        requests.Clear();
        var pulse = await Send("/v1/session/heartbeat", new {mode="tablet",leaseId=Fixture.Lease,clientId=Fixture.Client});
        using (var reply = JsonDocument.Parse(pulse.Body))
            Check(pulse.Status == 200 && reply.RootElement.GetProperty("success").GetBoolean() && requests.Single() is
                { Command:"tablet-heartbeat", Profile:"tablet", LeaseId:Fixture.Lease, ClientId:Fixture.Client } &&
                requests[0].ControllerCredentialId == owner.Principal.Id, "authenticated tablet heartbeat accepts a receipt without a status snapshot");
        requests.Clear();
        var staleEnd = await Send("/v1/session/end", new {mode="tablet",leaseId=staleLease,clientId=Fixture.Client});
        using (var reply = JsonDocument.Parse(staleEnd.Body))
            Check(staleEnd.Status == 409 && !reply.RootElement.GetProperty("success").GetBoolean() &&
                reply.RootElement.GetProperty("message").GetString() == staleMessage && requests.Single() is
                { Command:"tablet-release", Profile:"tablet", LeaseId:staleLease, ClientId:Fixture.Client, EndBackend:null } &&
                requests[0].ControllerCredentialId == owner.Principal.Id, "stale tablet end preserves the service error without a status snapshot");
        requests.Clear();
        var tabletEnd = await Send("/v1/session/end", new {mode="tablet",leaseId=Fixture.Lease,clientId=Fixture.Client});
        using (var reply = JsonDocument.Parse(tabletEnd.Body))
            Check(tabletEnd.Status == 200 && reply.RootElement.GetProperty("success").GetBoolean() &&
                !reply.RootElement.TryGetProperty("backendRelease", out _) && requests.Single() is
                { Command:"tablet-release", Profile:"tablet", LeaseId:Fixture.Lease, ClientId:Fixture.Client, EndBackend:null } &&
                requests[0].ControllerCredentialId == owner.Principal.Id, "normal tablet end accepts a receipt for only the authenticated lease");
        requests.Clear();
        releaseStatus = 504;
        Check((await Send("/v1/session/end", body)).Status == 504, "cleanup timeout status reaches Android truthfully");

        await using var runtime = new HostRuntime(root, root, interactive: true);
        var infoSource = new ServerInfo();
        var probe = typeof(HostRuntime).GetField("_probe", flags)!;
        ((HttpClient)probe.GetValue(runtime)!).Dispose();
        probe.SetValue(runtime, new HttpClient(infoSource));
        var startupProbe = typeof(HostRuntime).GetField("_startupProbe", flags)!;
        var startupClient = (HttpClient)startupProbe.GetValue(runtime)!;
        Check(startupClient.Timeout == TimeSpan.FromMilliseconds(900), "cold probe keeps the full engine response budget");
        startupClient.Dispose();
        int startupReads = 0;
        var startupInfo = new ServerInfo { Code = 503, OnRead = () => startupReads++ };
        startupProbe.SetValue(runtime, new HttpClient(startupInfo));
        var tablet = (Engine)typeof(HostRuntime).GetField("_tablet", flags)!.GetValue(runtime)!;
        using var live = new OwnedProcess(System.Diagnostics.Process.GetCurrentProcess(), 1, IntPtr.Zero);
        tablet.Process = live;
        tablet.Desired = true;
        typeof(HostRuntime).GetField("_tabletLeaseId", flags)!.SetValue(runtime, Fixture.Lease);
        typeof(HostRuntime).GetField("_tabletClientId", flags)!.SetValue(runtime, Fixture.Client);
        var display = new TabletDisplayNegotiation(mode, [mode], DisplayReplyChecks.Output);
        typeof(HostRuntime).GetField("_tabletDisplay", flags)!.SetValue(runtime, display);
        typeof(HostRuntime).GetField("_tabletEngineOutput", flags)!.SetValue(runtime, display.Output);
        typeof(HostRuntime).GetField("_tabletStreamingSeen", flags)!.SetValue(runtime, true);
        typeof(HostRuntime).GetField("_tabletHeartbeatExpiresAt", flags)!.SetValue(runtime, DateTimeOffset.UtcNow.AddSeconds(5));
        var read = typeof(HostRuntime).GetMethod("GetEngineStatusAsync", flags)!;
        Task<EngineStatus> Read() => (Task<EngineStatus>)read.Invoke(runtime, [tablet, CancellationToken.None])!;
        var dispatch = typeof(HostRuntime).GetMethod("HandleAsync", flags)!;
        Task<RuntimeResponse> Heartbeat() => (Task<RuntimeResponse>)dispatch.Invoke(runtime,
            [new RuntimeRequest("tablet-heartbeat", "tablet", LeaseId:Fixture.Lease, ClientId:Fixture.Client), CancellationToken.None])!;
        int reads = 0;
        bool active = false;
        Func<TabletDisplayNegotiation, CancellationToken, Task<bool>> verify = (expected, _) =>
        {
            reads++;
            if (expected != display) throw new Exception("Wrong negotiated mode");
            return Task.FromResult(active);
        };
        typeof(HostRuntime).GetField("_verifyTabletMode", flags)!.SetValue(runtime, verify);
        var starting = status.Tablet with { Running = true, Desired = true, Healthy = false, BackendBusy = false };
        Check(CaptureReadinessPolicy.NextPoll(starting, TimeSpan.Zero) == TimeSpan.FromMilliseconds(100) &&
            CaptureReadinessPolicy.NextPoll(starting, TimeSpan.FromSeconds(3)) == TimeSpan.FromMilliseconds(250) &&
            CaptureReadinessPolicy.NextPoll(null, TimeSpan.Zero) == TimeSpan.FromMilliseconds(250) &&
            CaptureReadinessPolicy.NextPoll(starting with { BackendBusy = true }, TimeSpan.Zero) == TimeSpan.FromMilliseconds(250) &&
            CaptureReadinessPolicy.NextPoll(starting with { Running = false }, TimeSpan.Zero) == TimeSpan.FromMilliseconds(250),
            "only a running idle engine gets brief fast polling, missing IPC and busy engines keep normal cadence");
        infoSource.Code = 503;
        Check(!(await Read()).Healthy && reads == 0 && startupReads == 0, "no tablet helper before serverinfo succeeds");
        infoSource.Code = 200;
        tablet.ReadinessWatch = System.Diagnostics.Stopwatch.StartNew();
        Check(!(await Read()).Healthy && startupReads == 1 && tablet.ReadinessWatch is not null && reads == 0,
            "cold probe retries without declaring a 503 ready or running the display helper");
        startupInfo.Code = 200;

        status = status with { Tablet = await Read() };
        Check(startupReads == 2 && tablet.ReadinessWatch is not null, "failed display verification keeps the readiness watch");
        Check(!status.Tablet.Healthy && status.Tablet.EncoderCacheState == "ready",
            "serverinfo 200 and a ready encoder cache cannot authorize a detached tablet");
        requests.Clear();
        var prepare = new { mode="tablet", leaseId=Fixture.Lease, clientId=Fixture.Client, width=2064, height=3096, refreshRate=90, orientation=90 };
        var rejected = await Send("/v1/prepare", prepare).WaitAsync(TimeSpan.FromSeconds(3));
        Check(rejected.Status == 409 && requests.Last() is { Command:"tablet-release", LeaseId:Fixture.Lease, ClientId:Fixture.Client } &&
            requests.Count(x => x.Command == "tablet-release") == 1, "failed tablet verification rejects prepare and releases only that lease");
        Check(status.Tablet.TabletCaptureUnavailable && !(await Read()).Healthy && reads == 1,
            "failed prepare stays unavailable without repeated desktop queries");
        requests.Clear();
        var submitted = await Send("/v1/prepare-jobs", prepare);
        using var job = JsonDocument.Parse(submitted.Body);
        var jobId = job.RootElement.GetProperty("jobId").GetString();
        async Task<JsonElement> CompletedJob()
        {
            for (int poll = 0; poll < 20; poll++)
            {
                var reply = await Send("/v1/jobs/" + jobId, null);
                using var snapshot = JsonDocument.Parse(reply.Body);
                if (snapshot.RootElement.GetProperty("state").GetString() is not ("queued" or "running")) return snapshot.RootElement.Clone();
                await Task.Delay(50);
            }
            throw new Exception("prepare job did not stop after losing the target");
        }
        var failed = await CompletedJob();
        Check(failed.GetProperty("state").GetString() == "failed" && failed.GetProperty("stage").GetString() == "failed" &&
            requests.Single(x => x.Command == "tablet-release") is { LeaseId:Fixture.Lease, ClientId:Fixture.Client },
            "async prepare job fails instead of returning a ready session");
        active = true;
        typeof(HostRuntime).GetField("_tabletTargetVerified", flags)!.SetValue(runtime, null);
        status = status with { Tablet = await Read() };
        var countAtReady = startupReads;
        Check(tablet.ReadinessWatch is null && status.Tablet.Healthy && !status.Tablet.TabletCaptureUnavailable &&
            (await Read()).Healthy && reads == 2 && startupReads == countAtReady,
            "first healthy sample verifies the negotiated mode once; heartbeats do not run the helper");
        active = false;
        var verifyEntered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var finishVerify = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        Func<TabletDisplayNegotiation, CancellationToken, Task<bool>> slowVerify = async (expected, token) =>
        {
            reads++;
            if (expected != display) throw new Exception("Wrong negotiated mode");
            verifyEntered.SetResult();
            return await finishVerify.Task.WaitAsync(token);
        };
        typeof(HostRuntime).GetField("_verifyTabletMode", flags)!.SetValue(runtime, slowVerify);
        var refresh = typeof(HostRuntime).GetMethod("RefreshTabletTargetAsync", flags)!;
        var refreshing = (Task)refresh.Invoke(runtime, [CancellationToken.None])!;
        await verifyEntered.Task.WaitAsync(TimeSpan.FromSeconds(2));
        var previousExpiry = (DateTimeOffset)typeof(HostRuntime).GetField("_tabletHeartbeatExpiresAt", flags)!.GetValue(runtime)!;
        var duringRefresh = await Heartbeat().WaitAsync(TimeSpan.FromSeconds(2));
        var renewedExpiry = (DateTimeOffset)typeof(HostRuntime).GetField("_tabletHeartbeatExpiresAt", flags)!.GetValue(runtime)!;
        Check(duringRefresh.Success && renewedExpiry > previousExpiry && reads == 3,
            "a slow display recheck does not hold the runtime gate or delay heartbeats");
        finishVerify.SetResult(false);
        await refreshing;
        var withdrawn = await Read();
        status = status with { Tablet = withdrawn };
        Check(!withdrawn.Healthy && withdrawn.TabletCaptureUnavailable && reads == 3,
            "a previously verified tablet becomes unavailable when its active path is withdrawn");
        var expiryAfterFailure = (DateTimeOffset)typeof(HostRuntime).GetField("_tabletHeartbeatExpiresAt", flags)!.GetValue(runtime)!;
        Check(!(await Heartbeat()).Success &&
            (DateTimeOffset)typeof(HostRuntime).GetField("_tabletHeartbeatExpiresAt", flags)!.GetValue(runtime)! == expiryAfterFailure,
            "a confirmed missing display path rejects heartbeat renewal without extending the lease");
        requests.Clear();
        var unavailablePrepare = await Send("/v1/prepare", prepare);
        Check(unavailablePrepare.Status == 409 && requests.Single(x => x.Command == "tablet-release") is
            { LeaseId:Fixture.Lease, ClientId:Fixture.Client },
            "same-lease prepare does not report readiness after its display path is withdrawn");
        active = true;
        typeof(HostRuntime).GetField("_verifyTabletMode", flags)!.SetValue(runtime, verify);
        typeof(HostRuntime).GetField("_tabletTargetVerified", flags)!.SetValue(runtime, null);
        status = status with { Tablet = await Read() };
        Check(status.Tablet.Healthy && !status.Tablet.TabletCaptureUnavailable && reads == 4,
            "a fresh display check restores tablet readiness");
        requests.Clear();
        var accepted = await Send("/v1/prepare", prepare);
        using var ready = JsonDocument.Parse(accepted.Body);
        Check(accepted.Status == 200 && ready.RootElement.GetProperty("width").GetInt32() == 1080 &&
            ready.RootElement.GetProperty("degraded").GetBoolean() && !requests.Any(x => x.Command == "tablet-release"),
            "negotiated portrait fallback stays connectable and does not release the lease");
        infoSource.Probe = "<streamhub_encoder_probe>failed</streamhub_encoder_probe>";
        status = status with { Tablet = await Read() };
        Check(!status.Tablet.Healthy && status.Tablet.EncoderCacheState == "ready" && reads == 4,
            "failed encoder probe overrides an active desktop and a ready cache without launching another helper");
        var expiryBeforeEncoderFailure = (DateTimeOffset)typeof(HostRuntime).GetField("_tabletHeartbeatExpiresAt", flags)!.GetValue(runtime)!;
        Check(!(await Heartbeat()).Success &&
            (DateTimeOffset)typeof(HostRuntime).GetField("_tabletHeartbeatExpiresAt", flags)!.GetValue(runtime)! == expiryBeforeEncoderFailure,
            "a confirmed encoder failure rejects heartbeat renewal without extending the lease");
        requests.Clear();
        var noEncoder = await Send("/v1/prepare", prepare).WaitAsync(TimeSpan.FromSeconds(3));
        Check(noEncoder.Status == 409 && requests.Single(x => x.Command == "tablet-release") is { LeaseId:Fixture.Lease, ClientId:Fixture.Client },
            "a confirmed failed encoder probe releases the failed lease without a 90 second wait");
        infoSource.Probe = "<streamhub_encoder_probe>ready</streamhub_encoder_probe>";
        active = true;
        Check((await Read()).Healthy && reads == 5, "successful reprobe verifies the desktop again and clears the failure");
        typeof(HostRuntime).GetField("_tabletHeartbeatExpiresAt", flags)!.SetValue(runtime, DateTimeOffset.UtcNow.AddMinutes(1));
        var misclassified = new List<string>();
        foreach (var (label, payload) in new (string, string)[] {
            ("missing state", "<currentgame>0</currentgame>"),
            ("missing game", "<state>SUNSHINE_SERVER_FREE</state>"),
            ("nonzero game", ServerInfo.Free.Replace(">0<", ">17<")),
            ("repeated game", ServerInfo.Free + "<currentgame>0</currentgame>"),
            ("repeated state", ServerInfo.Free + "<state>SUNSHINE_SERVER_FREE</state>"),
            ("unknown state", ServerInfo.Free.Replace("FREE", "STARTING")),
            ("nested game", ServerInfo.Free.Replace(">0<", "><id>0</id><")),
            ("busy zero", ServerInfo.Free.Replace("FREE", "BUSY")),
            ("busy nonnumeric", "<state>SUNSHINE_SERVER_BUSY</state><currentgame>abc</currentgame>"),
            ("busy substring", "<state>NOT_BUSY</state><currentgame>17</currentgame>"),
            ("contradictory states", ServerInfo.Free + "<state>SUNSHINE_SERVER_BUSY</state>")
        })
        {
            infoSource.State = payload;
            var sample = await Read();
            if (sample.Healthy || sample.Streaming || sample.BackendBusy) misclassified.Add(label);
        }
        Check(misclassified.Count == 0, "ambiguous serverinfo is never eligible for warm tablet detach; misclassified: " + string.Join(", ", misclassified));
        infoSource.State = "<state>SUNSHINE_SERVER_BUSY</state><currentgame>17</currentgame>";
        Check(await Read() is { Healthy: true, BackendBusy: true, Streaming: true }, "active tablet application stays busy");
        typeof(HostRuntime).GetField("_tabletHeartbeatExpiresAt", flags)!.SetValue(runtime, default(DateTimeOffset));
        Check(await Read() is { Healthy: true, BackendBusy: true, Streaming: false }, "expired heartbeat does not turn a busy engine into an idle one");
        infoSource.State = ServerInfo.Free;
        Check(await Read() is { Healthy: true, BackendBusy: false } && reads == 5,
            "exact idle response restores warm eligibility without repeating target verification");
        var remote = (Engine)typeof(HostRuntime).GetField("_remote", flags)!.GetValue(runtime)!;
        remote.Process = live;
        infoSource.State = "<state>SUNSHINE_SERVER_FREE</state>";
        infoSource.Probe = "<streamhub_encoder_probe>failed</streamhub_encoder_probe>";
        var remoteResult = await (Task<EngineStatus>)read.Invoke(runtime, [remote, CancellationToken.None])!;
        Check(remoteResult.Healthy && reads == 5, "tablet probe policy does not change remote preparation");
        var due = typeof(HostRuntime).GetField("_tabletTargetVerifyAfter", flags)!;
        var expires = typeof(HostRuntime).GetField("_tabletHeartbeatExpiresAt", flags)!;
        var seen = typeof(HostRuntime).GetField("_tabletStreamingSeen", flags)!;
        var rechecks = 0;
        var delayed = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        Task<bool> Recheck(TabletDisplayNegotiation expected, CancellationToken token)
        {
            if (expected != display) throw new Exception("recheck changed negotiated target");
            rechecks++;
            return rechecks == 5 ? delayed.Task.WaitAsync(token) : Task.FromResult(active);
        }
        Task Tick(bool force = true)
        {
            if (force) due.SetValue(runtime, default(DateTimeOffset));
            return (Task)refresh.Invoke(runtime, [CancellationToken.None])!;
        }
        typeof(HostRuntime).GetField("_verifyTabletMode", flags)!.SetValue(runtime,
            (Func<TabletDisplayNegotiation, CancellationToken, Task<bool>>)Recheck);
        infoSource.Probe = "<streamhub_encoder_probe>ready</streamhub_encoder_probe>";
        infoSource.State = "<state>SUNSHINE_SERVER_BUSY</state><currentgame>17</currentgame>";
        var deadline = DateTimeOffset.UtcNow.AddSeconds(15);
        expires.SetValue(runtime, deadline);
        active = false;
        await Tick();
        await Tick(false);
        Check(rechecks == 1 && (await Read()).TabletCaptureUnavailable && !(await Heartbeat()).Success,
            "failed tablet review rejects renewal and does not spin the helper");
        await Tick();
        Check(rechecks == 2 && !(await Heartbeat()).Success && (DateTimeOffset)expires.GetValue(runtime)! == deadline,
            "continued target loss is checked at the next interval without extending the lease");
        active = true;
        await Tick();
        Check(rechecks == 3 && await Read() is { Healthy: true, Streaming: true } &&
            (DateTimeOffset)expires.GetValue(runtime)! == deadline && (await Heartbeat()).Success,
            "only a fresh positive check of the same live tablet allows renewal after transient target loss");
        active = false;
        await Tick();
        seen.SetValue(runtime, false);
        await Tick();
        Check(rechecks == 4 && !(await Heartbeat()).Success, "an unverified preparation cannot self-recover");
        seen.SetValue(runtime, true);
        var pendingReview = Tick();
        expires.SetValue(runtime, default(DateTimeOffset));
        delayed.SetResult(true);
        await pendingReview;
        await Tick();
        Check(rechecks == 5 && (await Read()).TabletCaptureUnavailable && !(await Heartbeat()).Success,
            "a late successful review cannot restore or renew an expired tablet");
        Console.WriteLine($"tablet-recheck count={rechecks} recovered=True expiredRejected=True");
        infoSource.State = ServerInfo.Free;
        tablet.Desired = false;
        var cleaned = typeof(HostRuntime).GetField("_displayCleanupDone", flags)!;
        var retryAt = typeof(HostRuntime).GetField("_displayCleanupRetryAt", flags)!;
        cleaned.SetValue(runtime, true);
        var beforeCleanup = DateTimeOffset.UtcNow;
        var previousMessage = tablet.Message;
        await (Task)typeof(HostRuntime).GetMethod("TryCleanupDisplayAsync", flags)!.Invoke(runtime, [CancellationToken.None])!;
        Check(!(bool)cleaned.GetValue(runtime)! && (DateTimeOffset)retryAt.GetValue(runtime)! > beforeCleanup &&
            tablet.Process == live && tablet.Message == previousMessage && reads == 5,
            "a retained non-warm engine defers display detach even after an earlier successful cleanup");
        var snapshot = new DisplayController.Snapshot("MTT", 1080, 1920, 60, 1, 2252, 0, 32, 0, 0);
        Check(DisplayController.MatchesTabletMode(snapshot, mode) && !DisplayController.MatchesTabletMode(null, mode) &&
            !DisplayController.MatchesTabletMode(snapshot with { Width=1920 }, mode) &&
            !DisplayController.MatchesTabletMode(snapshot with { Height=1080 }, mode) &&
            !DisplayController.MatchesTabletMode(snapshot with { Frequency=90 }, mode) &&
            !DisplayController.MatchesTabletMode(snapshot with { Orientation=3 }, mode),
            "display checkpoint requires an exact active mode, including frequency and quarter turns");
        return checks;
    }
}
