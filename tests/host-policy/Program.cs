using System.Net;
using System.Reflection;
using System.Security.Cryptography.X509Certificates;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Http;
using StreamHub.Host.Runtime;
using StreamHub.Service;

// Actual production API and service commands, synthetic in-memory transport/input/secret.
// No sockets, service connection, Windows input, lock operation or real password is used.
int checks = 0;
void Check(bool condition, string label) { if (!condition) throw new Exception(label); checks++; Console.WriteLine("PASS " + label); }
const string secret = "synthetic-host-policy-secret-never-log";
var flags = BindingFlags.Instance | BindingFlags.NonPublic;
var neverCreated = Path.Combine(AppContext.BaseDirectory, "policy-fixture-not-created");
var runtime = new HostRuntime(neverCreated, neverCreated, true);
void Set(string field, object? value) => typeof(HostRuntime).GetField(field, flags)!.SetValue(runtime, value);
T Get<T>(string field) => (T)typeof(HostRuntime).GetField(field, flags)!.GetValue(runtime)!;
Set("_controlDevices", new ControlDeviceRegistry()); // Same explicit legacy migration policy as the synthetic API.
async Task<RuntimeResponse> Send(RuntimeRequest request) => await (Task<RuntimeResponse>)typeof(HostRuntime)
    .GetMethod("HandleAsync", flags)!.Invoke(runtime, [request, CancellationToken.None])!;
var lease = Get<LiveSessionState>("_remoteSession");
void Ready()
{
    lease = new LiveSessionState(); Set("_remoteSession", lease);
    lease.Prepare("fixture-lease", "fixture-client", DateTimeOffset.UtcNow);
    lease.Heartbeat("fixture-lease", "fixture-client", true, DateTimeOffset.UtcNow);
    Get<HashSet<string>>("_loginInputUsed").Clear(); Set("_desktopInputReadAt", default(DateTimeOffset));
    Set("_loginPreparationLease", null);
}
Ready(); Set("_deviceId", "fixture-computer"); Set("_lockOnExitEnabled", true);
var secrets = new FakeSecrets(secret); Set("_hostLoginSecrets", secrets);
int fills = 0, observations = 0;
bool focused = true, locked = true, inputFailure = false, expireDuringProbe = false, fillNotReady = false;
runtime.DesktopInputRequest = (password, submit, token) =>
{
    if (password is null) { observations++; if (expireDuringProbe) lease.Reset(); }
    else
    {
        fills++;
        Check(password == secret, "only the computer-owned password reaches the input helper");
        if (inputFailure) throw new IOException(secret);
        if (fillNotReady) return Task.FromResult((new DesktopInputState(true, locked, false), new LoginInputResult("not-ready")));
    }
    return Task.FromResult((new DesktopInputState(true, locked, focused), new LoginInputResult(password is null ? "status" : "filled", password is not null, submit)));
};
RuntimeRequest Desktop(string action, string client = "fixture-client") => new("remote-desktop", "remote",
    LeaseId: "fixture-lease", ClientId: client, ClipboardAction: action);
foreach (bool legacy in new[] { false, true })
{
    var configured = await Send(Desktop("configure") with { LockOnExit = legacy });
    Check(configured.Success && Get<bool>("_lockOnExitEnabled"), "legacy Android lock flag cannot disable host exit-lock policy");
}
Set("_lockOnExitEnabled", false);
Check((await Send(Desktop("configure") with { LockOnExit = true })).Success && !Get<bool>("_lockOnExitEnabled"), "legacy flag cannot enable host exit-lock policy");
foreach (bool enabled in new[] { false, true })
{
    Set("_privacyScreenEnabled", enabled);
    var denied = await Send(new("remote-privacy", "remote", LeaseId: "fixture-lease", ClientId: "fixture-client", PrivacyEnabled: !enabled));
    Check(!denied.Success && Get<bool>("_privacyScreenEnabled") == enabled, "remote privacy mutation cannot override host policy");
}
Set("_privacyScreenEnabled", false);
var deniedSecret = await Send(Desktop("login-fill") with { LoginSecret = secret });
Check(!deniedSecret.Success && fills == 0 && secrets.Reads == 0 && !deniedSecret.Message.Contains(secret), "service rejects remote password without reading host secret or logging supplied content");
Set("_automaticLoginEnabled", false);
Check((await Send(Desktop("status"))).Success && fills == 0 && secrets.Reads == 0, "disabled host auto-login leaves Windows input and password untouched");
Check((await Send(Desktop("login-fill"))).Message.Contains("电脑未开启自动填写"), "explicit fill reports the reason the host did not fill");
Set("_hostLoginSecrets", null);
Check((await Send(Desktop("login-fill"))).Message.Contains("保存 Windows 密码或 PIN"), "missing credential is distinguished from disabled auto-fill");
Set("_hostLoginSecrets", secrets);
Set("_automaticLoginEnabled", true); focused = false; Set("_desktopInputReadAt", default(DateTimeOffset));
foreach (var action in new[] { "status", "status", "login-fill" })
{
    var waiting = await Send(Desktop(action));
    using var body = JsonDocument.Parse(waiting.PayloadJson!);
    Check(body.RootElement.GetProperty("login").GetProperty("state").GetString() == "not-ready" && fills == 0 && secrets.Reads == 0,
        "an unfocused lock screen only waits for the user; it neither wakes the prompt nor reads credentials");
}
focused = true; locked = false; Set("_desktopInputReadAt", default(DateTimeOffset));
await Send(Desktop("status")); Check(fills == 0 && secrets.Reads == 0, "unlocked desktop blocks secret access");
locked = true; Set("_desktopInputReadAt", default(DateTimeOffset));
var wrongLease = await Send(Desktop("status", "foreign-client"));
Check(!wrongLease.Success && fills == 0 && secrets.Reads == 0, "foreign live-lease identity is denied before the input helper");
expireDuringProbe = true; var expired = await Send(Desktop("status")); expireDuringProbe = false;
Check(!expired.Success && fills == 0 && secrets.Reads == 0, "lease ending during desktop observation blocks password access");
Ready(); var filled = await Send(Desktop("status"));
await Send(Desktop("status")); await Send(Desktop("login-fill"));
Check(filled.Success && fills == 1 && secrets.Reads == 1, "status and fill requests share one attempt for the live lease");
Check(!filled.PayloadJson!.Contains(secret) && !filled.Message.Contains(secret), "desktop response contains state but never the stored password");
Ready(); fillNotReady = true; int beforeNotReady = fills;
await Send(Desktop("status")); await Send(Desktop("status"));
Check(fills == beforeNotReady + 1, "pre-input focus loss does not immediately repeat a credential read");
fillNotReady = false; Set("_loginRetryAt", default(DateTimeOffset)); Set("_desktopInputReadAt", default(DateTimeOffset));
await Send(Desktop("status")); await Send(Desktop("status"));
Check(fills == beforeNotReady + 2, "verified focus recovery after no keys were sent permits one fill");
Ready(); inputFailure = true; int before = fills;
var uncertain = await Send(Desktop("status")); await Send(Desktop("status")); inputFailure = false;
Check(fills == before + 1 && !uncertain.PayloadJson!.Contains(secret), "uncertain input failure stays consumed and suppresses credential-bearing exception text");
Check(!Directory.Exists(neverCreated), "production boundary checks created no state/log directory");
int locks = 0; runtime.LockDesktopRequest = _ => { locks++; return Task.CompletedTask; };
foreach (bool hostLock in new[] { false, true })
foreach (bool clientLock in new[] { false, true })
{
    Ready(); Set("_lockOnExitEnabled",hostLock); int priorLocks = locks;
    await Send(new("remote-release","remote",LeaseId:"fixture-lease",ClientId:"fixture-client",ExitReason:"user",LockOnExit:clientLock));
    Check(locks == priorLocks + (hostLock ? 1 : 0), "actual end-session lock decision follows the computer policy regardless of old Android flag");
}
Ready(); int internalLocks=locks;
await Send(new("remote-release","remote",LeaseId:"fixture-lease",ClientId:"fixture-client",ExitReason:"internal",LockOnExit:true));
Check(locks==internalLocks,"rotation and resolution reconnect cannot trigger host exit-lock policy");

byte[] bearer = RandomNumberGenerator.GetBytes(32);
var forwarded = new List<RuntimeRequest>();
var api = new ControlApiServer(new RuntimeClient(async (request, token) => { forwarded.Add(request); return await Send(request); }),
    (_, _, _) => throw new Exception("unexpected display operation"), new ControlApiIdentity([], []), X509KeyStorageFlags.EphemeralKeySet);
typeof(ControlApiServer).GetField("_token", flags)!.SetValue(api, bearer);
async Task<(int Status, string Body)> Http(string path, object? body = null)
{
    var context = new DefaultHttpContext(); context.Connection.RemoteIpAddress = IPAddress.Parse("192.168.23.2");
    context.Request.Path = path; context.Request.Method = body is null ? "GET" : "POST";
    context.Request.Headers.Authorization = "Bearer " + Convert.ToHexString(bearer);
    if (body is not null) { var bytes = JsonSerializer.SerializeToUtf8Bytes(body); context.Request.Body = new MemoryStream(bytes); context.Request.ContentLength = bytes.Length; context.Request.ContentType = "application/json"; }
    context.Response.Body = new MemoryStream();
    await (Task)typeof(ControlApiServer).GetMethod("HandleAsync", flags)!.Invoke(api, [context])!;
    return (context.Response.StatusCode, Encoding.UTF8.GetString(((MemoryStream)context.Response.Body).ToArray()));
}
Ready(); Set("_automaticLoginEnabled", false);
foreach (var payload in new object[] {
    new { leaseId="fixture-lease",clientId="fixture-client",action="login-fill",password=secret },
    new { leaseId="fixture-lease",clientId="fixture-client",action="status",password=secret },
    new { leaseId="fixture-lease",clientId="fixture-client",action="configure",submit=true },
    new { leaseId="fixture-lease",clientId="fixture-client",action="lock",submit=true } })
{
    forwarded.Clear(); var answer = await Http("/v1/session/desktop", payload);
    Check(answer.Status == 403 && forwarded.Count == 0 && !answer.Body.Contains(secret), "HTTP refuses remote password/submit fields before forwarding any runtime command");
}
forwarded.Clear(); await Http("/v1/session/desktop", new { leaseId="fixture-lease",clientId="fixture-client",action="configure",enabled=true,password=(string?)null,submit=false });
Check(forwarded.Count == 1 && forwarded[0].LoginSecret is null && forwarded[0].LoginSubmit is null && forwarded[0].LockOnExit is null,
    "explicit null password/false submit and legacy flags are never forwarded as host policy");
Set("_lockOnExitEnabled", true); forwarded.Clear();
await Http("/v1/session/end", new {leaseId="stale-lease",clientId="fixture-client",mode="remote",exitReason="user",lockOnExit=false});
Check(forwarded.Count == 1 && forwarded[0].LockOnExit is null && Get<bool>("_lockOnExitEnabled"), "legacy end payload cannot overwrite computer lock policy");
forwarded.Clear(); Check((await Http("/v1/session/privacy", new {leaseId="fixture-lease",clientId="fixture-client",enabled=true})).Status == 403 && forwarded.Count == 0,
    "HTTP cannot enable persistent privacy via Bearer credential");
Set("_privacyScreenEnabled", true);
var recovery = await Http("/v1/session/privacy", new {leaseId="fixture-lease",clientId="fixture-client",enabled=false});
Check(recovery.Status == 200 && Get<bool>("_privacyScreenEnabled") && Get<string>("_privacySuppressedLease") == "fixture-lease",
    "instant remote recovery restores only this lease and preserves persistent privacy setting");
var policy = await Http("/v1/policy");
Check(policy.Status == 200 && !policy.Body.Contains(secret) && !policy.Body.Contains("loginSecret", StringComparison.OrdinalIgnoreCase), "read-only policy endpoint contains no password");
Check((await Http("/v1/policy", new {lockOnExit=false})).Status == 404 && Get<bool>("_lockOnExitEnabled"), "Bearer policy writes have no route");
foreach (bool sameUser in new[] { true, false })
    Check(DesktopInputPolicy.CanFill(sameUser, true, true, true, true, true) == sameUser, "Windows input helper independently gates owner identity");
Check(!DesktopInputPolicy.CanFill(true,true,false,true,true,true) && !DesktopInputPolicy.CanFill(true,true,true,false,true,true), "normal desktop and untrusted LogonUI cannot receive automatic password");
Check(!Directory.Exists(neverCreated), "all HTTP/service checks used no installed or persisted state");
if (!System.Security.Principal.WindowsIdentity.GetCurrent().IsSystem)
{
    var localStore = new HostLoginSecretStore(neverCreated, System.Security.Principal.WindowsIdentity.GetCurrent().User!.Value);
    bool rejected = false; try { localStore.Save(secret); } catch (InvalidOperationException) { rejected = true; }
    Check(rejected && !Directory.Exists(neverCreated), "an owner/admin process cannot save a machine-DPAPI credential outside the service boundary");
}

foreach (var (requested, sent, lost, expected) in new[]
{
    (false, false, false, "manual enter=not-requested"),
    (true, false, true, "auto enter=skipped-focus-lost"),
    (true, false, false, "auto enter=send-failed"),
    (true, true, false, "auto enter=sent")
})
{
    var detail = DesktopInputProbe.SubmitDiagnostic(new("filled", true, sent), requested, lost);
    Check(detail == $" submitMode={expected} loginResult=unknown", $"submit diagnostic: {expected}, no sign-in claim");
}
Check(DesktopInputProbe.SubmitDiagnostic(new("stopped"), true, true) == "" &&
    DesktopInputProbe.SubmitDiagnostic(new("status"), false, false) == "",
    "a partial fill or status poll never gets a submit diagnostic");

var policyDirectory = Directory.CreateDirectory(Path.Combine(AppContext.BaseDirectory, "login-policy-" + Guid.NewGuid().ToString("N")));
var logsPath = Path.Combine(policyDirectory.FullName, "logs");
var logFile = Path.Combine(logsPath, "service.log");
try
{
    var localRuntime = new HostRuntime(policyDirectory.FullName, policyDirectory.FullName, true);
    void SetLocal(string field, object? value) => typeof(HostRuntime).GetField(field, flags)!.SetValue(localRuntime, value);
    SetLocal("_hostLoginSecrets", secrets);
    SetLocal("_automaticLoginSubmit", true);
    Task<RuntimeResponse> Local(RuntimeRequest request) => (Task<RuntimeResponse>)typeof(HostRuntime)
        .GetMethod("HandleAsync", flags)!.Invoke(localRuntime, [request, CancellationToken.None])!;
    HostPolicySnapshot Decode(RuntimeResponse reply) => JsonSerializer.Deserialize<HostPolicySnapshot>(reply.PayloadJson!, RuntimeProtocol.JsonOptions)!;
    var current = Decode(await Local(new("host-policy-status")));
    Check(current.PasswordConfigured && !current.AutomaticLoginEnabled && !current.AutomaticLoginSubmit,
        "legacy submit flag is ineffective while auto-fill is off");
    var simultaneous = await Local(new("host-policy-save", AutomaticLoginEnabled: true, LoginSubmit: true, PolicyRevision: current.Revision));
    Check(!simultaneous.Success && !Decode(simultaneous).AutomaticLoginEnabled, "submit cannot be armed together with the initial auto-fill opt-in");
    var unrelated = await Local(new("host-policy-save", LockOnExit: true, PolicyRevision: current.Revision));
    current = Decode(unrelated);
    Check(unrelated.Success && current.LockOnExit && !current.AutomaticLoginEnabled && !current.AutomaticLoginSubmit,
        "changing exit lock does not enable auto-fill or submit");
    var enable = await Local(new("host-policy-save", AutomaticLoginEnabled: true, PolicyRevision: current.Revision));
    current = Decode(enable);
    Check(enable.Success && current.AutomaticLoginEnabled && !current.AutomaticLoginSubmit,
        "enabling auto-fill does not revive legacy submit preference");
    var submit = await Local(new("host-policy-save", LoginSubmit: true, PolicyRevision: current.Revision));
    current = Decode(submit);
    Check(submit.Success && current.AutomaticLoginEnabled && current.AutomaticLoginSubmit, "submit still works as a separate explicit opt-in");
    var disable = await Local(new("host-policy-save", AutomaticLoginEnabled: false, PolicyRevision: current.Revision));
    current = Decode(disable);
    Check(disable.Success && current.PasswordConfigured && !current.AutomaticLoginEnabled && !current.AutomaticLoginSubmit,
        "disabling auto-fill clears submit without touching saved credentials");

    var localLease = new LiveSessionState();
    localLease.Prepare("fixture-lease", "fixture-client", DateTimeOffset.UtcNow);
    localLease.Heartbeat("fixture-lease", "fixture-client", true, DateTimeOffset.UtcNow);
    SetLocal("_remoteSession", localLease);
    SetLocal("_controlDevices", new ControlDeviceRegistry());
    var failure = new IOException(secret);
    bool failStatus = false;
    var localDesktop = new DesktopInputState(true, true, false);
    var probeState = "status";
    localRuntime.DesktopInputRequest = (password, _, _) =>
    {
        if (failStatus || password is not null) throw failure;
        return Task.FromResult((localDesktop, new LoginInputResult(probeState)));
    };
    SetLocal("_automaticLoginEnabled", true);
    await Local(Desktop("status"));
    Check(!Directory.Exists(logsPath), "auto-login logging never creates a missing logs directory");
    Directory.CreateDirectory(logsPath);
    SetLocal("_desktopInputReadAt", DateTimeOffset.UtcNow);
    SetLocal("_desktopStatusDiagnostic", "action=status canFill=false elapsedMs=11 focusMs=5");
    var idle = await Local(Desktop("status"));
    SetLocal("_desktopStatusDiagnostic", "action=status canFill=false elapsedMs=17 focusMs=7");
    await Local(Desktop("status"));
    Check(idle.Success && File.ReadAllLines(logFile).Length == 1 && !idle.PayloadJson!.Contains("canFill"),
        "unchanged observations with different timing are throttled and helper diagnostics stay out of the response");
    SetLocal("_lastAutoLoginLogAt", DateTimeOffset.UtcNow.AddSeconds(-6));
    await Local(Desktop("status"));
    Check(File.ReadAllLines(logFile).Length == 2, "a stable locked observation is reported again after five seconds");

    var statusRequest = Desktop("status");
    async Task<int> Poll(DesktopInputState desktop, string observed, int ageSeconds = 0)
    {
        localDesktop = desktop;
        probeState = observed;
        SetLocal("_desktopInputReadAt", default(DateTimeOffset));
        if (ageSeconds > 0) SetLocal("_lastAutoLoginLogAt", DateTimeOffset.UtcNow.AddSeconds(-ageSeconds));
        var reply = await Local(statusRequest);
        if (!reply.Success) throw new Exception("synthetic status failed");
        return File.ReadAllLines(logFile).Length;
    }
    var unlocked = new DesktopInputState(true, false, false);
    int first = await Poll(unlocked, "unlocked");
    Check(first == 3 && await Poll(unlocked, "unlocked", 6) == first && await Poll(unlocked, "unlocked", 3600) == first,
        "known unlocked status logs the transition once, not a periodic heartbeat");
    Check(await Poll(new(), "unavailable") == first + 1 && await Poll(new(), "unavailable", 6) == first + 2,
        "unknown desktop is never treated as healthy unlocked status");
    Check(await Poll(unlocked, "unavailable", 6) == first + 3 && await Poll(unlocked, "unavailable", 6) == first + 4,
        "a failed desktop probe still reports periodically even with a known unlocked session");
    int recovered = await Poll(unlocked, "unlocked");
    Check(recovered == first + 5, "probe recovery is logged even when the lock bit did not change");
    localLease.Reset();
    localLease.Prepare("next-lease", "fixture-client", DateTimeOffset.UtcNow);
    localLease.Heartbeat("next-lease", "fixture-client", true, DateTimeOffset.UtcNow);
    statusRequest = statusRequest with { LeaseId = "next-lease" };
    Check(await Poll(unlocked, "unlocked") == recovered + 1 && !File.ReadAllText(logFile).Contains("next-lease"),
        "a new session reports its first unlocked observation without logging lease identifiers");
    Check(await Poll(new(true, true, false), "status") == recovered + 2, "relocking is visible immediately");
    localDesktop = new(true, true, true);
    SetLocal("_desktopInputReadAt", default(DateTimeOffset));
    var failedFill = await Local(statusRequest);
    string logged = File.ReadAllLines(logFile)[^1];
    Check(failedFill.Success && logged.Contains("state=unavailable") && logged.Contains("used=True") &&
        logged.Contains($"fill-ex=IOException:0x{failure.HResult:X8}") && !logged.Contains(secret) &&
        !failedFill.PayloadJson!.Contains(secret) && !failedFill.Message.Contains(secret),
        "fill exceptions log only type and HRESULT with the consumed flag, never the secret");
    failStatus = true;
    SetLocal("_desktopInputReadAt", default(DateTimeOffset));
    var failedStatus = await Local(statusRequest);
    Check(!failedStatus.Success && failedStatus.ErrorStatus == 409 && !failedStatus.Message.Contains(secret) &&
        File.ReadAllLines(logFile)[^1].Contains($"status-ex=IOException:0x{failure.HResult:X8}") && !File.ReadAllText(logFile).Contains(secret),
        "status exceptions retain the error response shape and never expose the raw message");
}
finally
{
    if (Directory.Exists(logsPath)) { File.Delete(logFile); Directory.Delete(logsPath); }
    File.Delete(Path.Combine(policyDirectory.FullName, "desired.json"));
    File.Delete(Path.Combine(policyDirectory.FullName, "desired.json.new"));
    policyDirectory.Delete();
}
Console.WriteLine($"{checks} host policy boundary checks passed; no installation, desktop action, real credential or service access.");

sealed class FakeSecrets(string value) : IHostLoginSecretStore
{
    public bool Configured => true;
    public int Reads { get; private set; }
    public string Read() { Reads++; return value; }
    public void Save(string password) => throw new Exception("not used");
    public void Clear() => throw new Exception("not used");
}
