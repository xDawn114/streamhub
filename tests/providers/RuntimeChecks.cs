using System.Diagnostics;
using System.Reflection;
using System.Runtime.CompilerServices;
using StreamHub.Host.Networking;
using StreamHub.Host.Runtime;

// Exercise the compiled production command, without construction or access to
// installed service, network process, profile, binding, account or desktop.
if (args is ["--idle-child"]) { Console.ReadLine(); return; }
var type = typeof(RuntimeRequest).Assembly.GetType("StreamHub.Service.HostRuntime", true)!;
var runtime = RuntimeHelpers.GetUninitializedObject(type);
using var gate = new SemaphoreSlim(0, 1);
void Set(string name, object? value) => type.GetField(name, BindingFlags.Instance | BindingFlags.NonPublic)!.SetValue(runtime, value);
Set("_gate", gate);
Set("_maintenance",new MaintenanceWindow());
using var networkGate = new SemaphoreSlim(1, 1);
Set("_networkGate", networkGate);
var handle = type.GetMethod("HandleAsync", BindingFlags.Instance | BindingFlags.NonPublic)!;
Task<RuntimeResponse> Send(string command = "network-provider", CancellationToken token = default) =>
    (Task<RuntimeResponse>)handle.Invoke(runtime, [new RuntimeRequest(command, Provider: "lan"), token])!;
var checks = 0;
void Check(bool value, string reason) { if (!value) throw new Exception(reason); checks++; Console.WriteLine("PASS " + reason); }
foreach (var command in new[] { "network-provider", "NETWORK-PROVIDER" })
{
    var watch = Stopwatch.StartNew();
    var response = await Send(command).WaitAsync(TimeSpan.FromSeconds(1));
    Check(response.ErrorStatus == 409 && !response.Success, "busy runtime rejects provider change");
    Check(watch.Elapsed < TimeSpan.FromSeconds(1) && gate.CurrentCount == 0, "provider does not wait for or release another request's gate");
}
using (var cancelled = new CancellationTokenSource())
{
    cancelled.Cancel();
    try { await Send(token: cancelled.Token); throw new Exception("Expected cancellation"); }
    catch (OperationCanceledException) { Check(gate.CurrentCount == 0, "cancelled provider admission does not affect runtime gate"); }
}
gate.Release();
var remote = new LiveSessionState(); remote.Prepare("fixture-lease", "fixture-client", DateTimeOffset.UtcNow);
Set("_remoteSession", remote);
var result = await Send();
Check(!result.Success && result.ErrorStatus == 409, "active main-screen lease blocks provider mutation before touching daemon");
Check(gate.CurrentCount == 1, "rejected active main-screen change releases owned gate");
remote.Reset(); Set("_tabletLeaseId", "fixture-tablet-lease");
result = await Send();
Check(!result.Success && result.ErrorStatus == 409 && gate.CurrentCount == 1, "active secondary-display lease blocks provider mutation");
Set("_tabletLeaseId", null);
var root = Path.GetFullPath(args.Single());
var allowed = Path.GetFullPath(Path.Combine(Path.GetTempPath(), "inpalm-host-tests")).TrimEnd(Path.DirectorySeparatorChar) + Path.DirectorySeparatorChar;
if (!System.Text.RegularExpressions.Regex.IsMatch(root,"^" + System.Text.RegularExpressions.Regex.Escape(allowed) + @"stage\d+-tests[\\/]providers(?:[\\/]|$)",System.Text.RegularExpressions.RegexOptions.IgnoreCase) || root.Replace('/', '\\').Contains("\\product-source", StringComparison.OrdinalIgnoreCase)) throw new Exception("Unexpected fixture root");
if (Directory.Exists(root)) throw new IOException("Choose a fresh fixture directory.");
var vault = new FileTransferVault(Path.Combine(root, "queue"), throttle: false);
var key = new string('a', 64);
Directory.CreateDirectory(Path.Combine(root, "received"));
vault.Register("fixture-device", "fixture", key); vault.Configure(true, Path.Combine(root, "received")); vault.Grant("fixture-device", true);
vault.CreateUpload("fixture-device", key, "fixture-empty.bin", 0, new string('0', 64));
Set("_files", vault);
result = await Send();
Check(!result.Success && result.ErrorStatus == 409 && gate.CurrentCount == 1, "unfinished file task blocks provider mutation");
// A stalled network operation must not own media admission, and a media
// operation must not block independent network preference reads.
await networkGate.WaitAsync();
var mediaResponse = await ((Task<RuntimeResponse>)handle.Invoke(runtime,
    [new RuntimeRequest("media-identity", Profile: "remote", ClientCertificate: "bad"), CancellationToken.None])!).WaitAsync(TimeSpan.FromSeconds(1));
Check(mediaResponse.ErrorStatus == 400 && gate.CurrentCount == 1 && networkGate.CurrentCount == 0,
    "network operation leaves media admission and certificate validation available");
networkGate.Release();
var settings = new StreamHub.Host.Networking.TransportSettingsStore(Path.Combine(root, "network-preferences"));
Set("_transportSettings", settings);
await gate.WaitAsync();
var configResponse = await Send("network-config").WaitAsync(TimeSpan.FromSeconds(1));
Check(configResponse.Success && gate.CurrentCount == 0 && networkGate.CurrentCount == 1,
    "occupied media gate does not block network configuration reads");
gate.Release();
// A delayed transition to Running must replace the startup-time login hint.
var api = new ReadyNetworkApi();
NetworkEngineStatus Snapshot() => (NetworkEngineStatus)type.GetField("_networkSnapshot", BindingFlags.Instance | BindingFlags.NonPublic)!.GetValue(runtime)!;
void Publish(bool periodic) => type.GetMethod("PublishNetworkStatus", BindingFlags.Instance | BindingFlags.NonPublic)!.Invoke(runtime, [periodic]);
static EmbeddedNetworkClient MemoryClient(HttpMessageHandler handler) => (EmbeddedNetworkClient)typeof(EmbeddedNetworkClient)
    .GetConstructor(BindingFlags.Instance | BindingFlags.NonPublic, null, [typeof(HttpClient)], null)!
    .Invoke([new HttpClient(handler) { BaseAddress = new Uri("http://memory/localapi/v0/") }]);
using (var networkClient = MemoryClient(api))
{
    var waiting = new NetworkEngineStatus(true, true, 1234, "组网已启动，等待账号登录");
    Set("_networkClient", networkClient); Set("_networkMessage", waiting.Message);
    Set("_networkSnapshot", waiting);
    await gate.WaitAsync();
    var response = await Send("network-status").WaitAsync(TimeSpan.FromSeconds(1));
    Check(response.Success && response.PayloadJson is not null, "running snapshot admits a live status read");
    var observed = System.Text.Json.JsonSerializer.Deserialize<StreamHub.Host.Networking.NetworkStatus>(response.PayloadJson!, RuntimeProtocol.JsonOptions)!;
    Check(response.Success && observed.LoggedIn && response.Message == observed.StateText,
        "a live logged-in status replaces the earlier startup login message");
    Check(Snapshot() == (waiting with { Message = observed.StateText }),
        "ordinary runtime snapshot receives the same observed network message");
    Check(gate.CurrentCount == 0 && networkGate.CurrentCount == 1,
        "network status publication does not acquire or release media admission");
    gate.Release();
    Publish(true);
    Check(Snapshot().Message == observed.StateText, "supervisor publication retains the observed message");
    var stopped = Snapshot();
    Publish(true);
    Check(ReferenceEquals(stopped, Snapshot()), "an unchanged periodic tick preserves the snapshot generation");
    Publish(false);
    Check(!ReferenceEquals(stopped, Snapshot()), "a command invalidates observations even for identical status values");
    var calls = api.Calls;
    response = await Send("network-status").WaitAsync(TimeSpan.FromSeconds(1));
    Check(response.Success && response.PayloadJson is null && api.Calls == calls, "stopped account engine skips LocalAPI");

    Set("_networkMessage", waiting.Message);
    Set("_networkSnapshot", waiting);
    await networkGate.WaitAsync();
    response = await Send("network-status").WaitAsync(TimeSpan.FromSeconds(1));
    Check(response.Message == observed.StateText && networkGate.CurrentCount == 0 && ReferenceEquals(waiting, Snapshot()),
        "busy network operation does not block live reads or accept a concurrent publication");
    networkGate.Release();
    api.BeforeStatus = () => { Set("_networkMessage", "已暂停"); Publish(false); };
    response = await Send("network-status").WaitAsync(TimeSpan.FromSeconds(1));
    Check(response.Message == observed.StateText && !Snapshot().Running && Snapshot().Message == "已暂停",
        "late login observation cannot overwrite a concurrent stop");
    Publish(true);
    Check(Snapshot().Message == "已暂停" && networkGate.CurrentCount == 1, "late response leaves the supervisor message and gate intact");
    Set("_networkSnapshot", waiting);
    api.BeforeStatus = () => Set("_networkSnapshot", waiting with { });
    await Send("network-status").WaitAsync(TimeSpan.FromSeconds(1));
    Check(Snapshot() == waiting && !ReferenceEquals(waiting, Snapshot()), "late response cannot overwrite an equal-valued new generation");
    api.BeforeStatus = null;
    api.FailStatus = true;
    response = await Send("network-status").WaitAsync(TimeSpan.FromSeconds(1));
    Check(response.PayloadJson is not null && Snapshot() == waiting, "failed LocalAPI read preserves the last published message");
    calls = api.Calls;
    settings.Save(new("lan"));
    response = await Send("network-status").WaitAsync(TimeSpan.FromSeconds(1));
    Check(response.Success && response.Message.Contains("无需云账号") && Snapshot() == waiting && api.Calls == calls,
        "local status neither queries nor rewrites the account engine");
}
// Rejection returns a full runtime snapshot. Construct idle engines, but never run the service.
var data = Path.Combine(root, "provider-switch");
Directory.CreateDirectory(Path.Combine(data, "logs"));
var store = new TransportSettingsStore(data);
store.Save(new("tailscale"));
runtime = Activator.CreateInstance(type, root, data, true)!;
await using (var isolated = (IAsyncDisposable)runtime)
{
    object Field(string name) => type.GetField(name, BindingFlags.Instance | BindingFlags.NonPublic)!.GetValue(runtime)!;
    var localApi = new ReadyNetworkApi { RejectPause = true };
    ((EmbeddedNetworkClient)Field("_networkClient")).Dispose();
    Set("_networkClient", MemoryClient(localApi));
    Set("_networkDesired", true);
    // A borrowed process supplies Running only, with no job and no start/stop commands.
    var owned = type.Assembly.GetType("StreamHub.Service.OwnedProcess", true)!;
    using var sentinel = (IDisposable)Activator.CreateInstance(owned, Process.GetCurrentProcess(), 1u, IntPtr.Zero)!;
    Set("_network", sentinel);
    try
    {
        var rejected = await Send().WaitAsync(TimeSpan.FromSeconds(3));
        Check(!rejected.Success && rejected.Message.Contains("400") && localApi.Calls == 1,
            "provider command surfaces a single rejected LocalAPI pause");
        Check(rejected.Status?.Network is { Running: true, Desired: true } && store.Load().Provider == "tailscale" &&
            !File.Exists(Path.Combine(data, "desired.json")), "rejected pause preserves provider and desired state");
        var log = File.ReadAllText(Path.Combine(data, "logs", "service.log"));
        Check(log.Contains("network-provider target=lan PATCH /localapi/v0/prefs body=pause status=400 reason=other") &&
            !log.Contains("fixture-private") && !rejected.Message.Contains("fixture-private"),
            "service records the rejected step but never echoes unknown response text");
        Check(((SemaphoreSlim)Field("_networkGate")).CurrentCount == 1 && ((SemaphoreSlim)Field("_gate")).CurrentCount == 1,
            "provider rejection releases both command gates");
        using var child = Process.Start(new ProcessStartInfo("dotnet")
        {
            ArgumentList = { Assembly.GetExecutingAssembly().Location, "--idle-child" },
            UseShellExecute = false, CreateNoWindow = true, RedirectStandardInput = true
        })!;
        using var childOwner = (IDisposable)Activator.CreateInstance(owned, Process.GetProcessById(child.Id), 1u, IntPtr.Zero)!;
        Set("_network", childOwner);
        try
        {
            localApi.BackgroundProfile = true;
            var writes = localApi.Writes;
            foreach (var policy in new string?[]
            {
                """{"Settings":{"AlwaysOn.Enabled":{"Value":true}}}""",
                """{"Settings":{"AlwaysOn.Enabled":{"Value":true},"AlwaysOn.OverrideWithReason":{"Value":true}}}""",
                """{"Settings":{"AlwaysOn.Enabled":{"Error":"unavailable"}}}""",
                """{"Settings":{"AlwaysOn.Enabled":{"Value":"false"}}}""",
                """{"Settings":null}""", """{"Error":"unavailable"}""", """{"settings":{}}""", "[]", null
            })
            {
                localApi.Policy = policy;
                var denied = await Send().WaitAsync(TimeSpan.FromSeconds(3));
                Check(!denied.Success && !child.HasExited && Snapshot() is { Running: true, Desired: true } &&
                    localApi.Writes == writes && store.Load().Provider == "tailscale" && !File.Exists(Path.Combine(data, "desired.json")),
                    "mandatory or unreadable network policy preserves the running process, provider, and desired state");
            }
            localApi.Policy = "{}";
            var local = await Send().WaitAsync(TimeSpan.FromSeconds(8));
            Check(local.Success && child.HasExited && !Snapshot().Running && !Snapshot().Desired && store.Load().Provider == "lan",
                "local selection retires the unassigned background process before saving LAN");
            Check(localApi.Writes == writes, "background stop leaves account preferences intact");
        }
        finally
        {
            if (!child.HasExited) { child.StandardInput.Close(); await child.WaitForExitAsync().WaitAsync(TimeSpan.FromSeconds(4)); }
            Set("_network", sentinel);
        }
        localApi.BackgroundProfile = false;
        store.Save(new("tailscale"));
        Set("_networkDesired", true);
        localApi.RejectPause = false;
        var retry = await Send().WaitAsync(TimeSpan.FromSeconds(3));
        Check(retry.Success && localApi.Calls == 2 && store.Load().Provider == "lan" && !Snapshot().Desired,
            "same provider command commits LAN and pauses desired network after a successful retry");
    }
    finally { Set("_network", null); }
}
Console.WriteLine($"{checks} provider runtime checks passed; memory HTTP and isolated fixture directory only.");

sealed class ReadyNetworkApi : HttpMessageHandler
{
    public int Calls { get; private set; }
    public Action? BeforeStatus { get; set; }
    public bool FailStatus { get; set; }
    public bool RejectPause { get; set; }
    public bool BackgroundProfile { get; set; }
    public string? Policy { get; set; } = "{}";
    public int Writes { get; private set; }

    protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        if (request.RequestUri!.AbsolutePath == "/localapi/v0/profiles/current" && request.Method == HttpMethod.Get)
            return Task.FromResult(new HttpResponseMessage(System.Net.HttpStatusCode.OK)
                { Content = new StringContent(BackgroundProfile ? "{\"ID\":\"saved\",\"Key\":\"fixture\",\"LocalUserID\":\"\"}" : "{\"ID\":\"saved\",\"Key\":\"fixture\",\"LocalUserID\":\"other\"}") });
        if (request.RequestUri.AbsolutePath == "/localapi/v0/policy/" && request.Method == HttpMethod.Get)
            return Task.FromResult(Policy is null ? new HttpResponseMessage(System.Net.HttpStatusCode.Forbidden) :
                new HttpResponseMessage(System.Net.HttpStatusCode.OK) { Content = new StringContent(Policy) });
        if (request.Method != HttpMethod.Get) Writes++;
        Calls++;
        if (RejectPause && request.Method == HttpMethod.Patch && request.RequestUri!.AbsolutePath == "/localapi/v0/prefs")
            return Task.FromResult(new HttpResponseMessage(System.Net.HttpStatusCode.BadRequest)
                { Content = new StringContent("{\"error\":\"fixture-private\"}") });
        if (request.RequestUri!.AbsolutePath.EndsWith("/status"))
        {
            BeforeStatus?.Invoke();
            if (FailStatus) return Task.FromResult(new HttpResponseMessage(System.Net.HttpStatusCode.ServiceUnavailable));
        }
        var body = request.RequestUri!.AbsolutePath.EndsWith("/prefs") ? "{\"ControlURL\":\"https://controlplane.tailscale.com\"}" :
            "{\"BackendState\":\"Running\",\"TailscaleIPs\":[\"100.70.1.2\"],\"Self\":{\"UserID\":123},\"Peer\":{}}";
        return Task.FromResult(new HttpResponseMessage(System.Net.HttpStatusCode.OK) { Content = new StringContent(body) });
    }
}
