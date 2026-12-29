using System.Diagnostics;
using System.IO.Pipes;
using System.Net;
using System.Net.Http;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Xml.Linq;
using StreamHub.Host.Networking;
using StreamHub.Host.Runtime;

namespace StreamHub.Service;

internal sealed class Engine(string profile, bool desired)
{
    public string Profile { get; } = profile;
    public bool Desired { get; set; } = desired;
    public OwnedProcess? Process { get; set; }
    public string Message { get; set; } = "尚未启动";
    public int Failures { get; set; }
    public DateTimeOffset RetryAt { get; set; }
    public DateTimeOffset ProcessStartedAt { get; set; }
    public Stopwatch? ReadinessWatch;
    public CaptureTiming? CaptureTiming { get; private set; }

    // A reused engine still gets a new window before the command's first status snapshot.
    public void BeginCapture() => CaptureTiming = new(TimeProvider.System.GetTimestamp());

    public void ObserveServerInfo200()
    {
        if (CaptureTiming is { FirstServerInfo200Timestamp: null } timing)
            CaptureTiming = timing with { FirstServerInfo200Timestamp = TimeProvider.System.GetTimestamp() };
    }
}

internal sealed record DesiredState(bool Remote = true, bool Tablet = false, bool Network = false,
    bool PrivacyScreen = false, string PreventSleepMode = PowerAwakePolicy.Streaming,
    bool LockOnExit = false, bool AutomaticLoginEnabled = false, bool AutomaticLoginSubmit = false,
    long PolicyRevision = 0, bool ConnectionsPaused = false);
internal sealed record TabletPreparationResult(TabletDisplayMode Mode, Dictionary<string, long> TimingsMs, TabletDisplayMode[] SupportedModes);
internal sealed record TabletTargetCheck(OwnedProcess Process, int ProcessId, uint SessionId, string LeaseId, string? ClientId, TabletDisplayNegotiation Display, long Sequence);

internal sealed partial class HostRuntime : IAsyncDisposable
{
    private readonly string _root, _data;
    private readonly bool _interactive;
    private readonly ProfileStore _profiles;
    private readonly BackendApi _backend;
    private readonly Engine _remote = new("remote", true), _tablet = new("tablet", false);
    private readonly SemaphoreSlim _gate = new(1, 1);
    private TaskCompletionSource? _displayWait;
    private readonly SemaphoreSlim _networkGate = new(1, 1), _desiredGate = new(1, 1);
    private NetworkEngineStatus _networkSnapshot = new(false, false, null, "异地连接尚未启用");
    private readonly LiveSessionState _remoteSession = new();
    private readonly RemoteWarmupPolicy _remoteWarmup = new();
    private DateTimeOffset _remoteHealthNextCheck;
    private int _remoteWarmupFailures;
    private readonly FileTransferVault? _files;
    private readonly ClipboardBroker _clipboard = new();
    private readonly HashSet<string> _loginInputUsed = new();
    private DesktopInputState _desktopInputState = new();
    private DateTimeOffset _desktopInputReadAt;
    private readonly MaintenanceWindow _maintenance = new();
    private readonly EmbeddedNetworkClient _networkClient = new();
    private readonly NetworkConfiguration _networkConfiguration;
    private readonly TransportSettingsStore _transportSettings;
    private readonly NetworkHandover _handover;
    private readonly DateTimeOffset _startedAt = DateTimeOffset.Now;
    private OwnedProcess? _network;
    private OwnedProcess? _privacyScreen;
    private PrivacyScreenLifetime? _privacyScreenStop;
    private Task[] _networkDrains = [];
    private volatile bool _networkDesired;
    private bool _privacyScreenEnabled;
    private bool _connectionsPaused;
    private string _preventSleepMode = PowerAwakePolicy.Streaming;
    private readonly PowerAwakeGuard _powerAwake = new();
    private DateTimeOffset _privacyScreenRetryAt;
    private int _privacyScreenFailures;
    private string _privacyScreenMessage = "远控隐私保护已关闭";
    private static readonly TimeSpan PrivacyScreenGracefulStop = TimeSpan.FromSeconds(1);
    private bool _disposed;
    // BUSY alone is not a session lease: Sunshine may retain it after an
    // ungraceful receiver disconnect. Bound every new receiver session to a
    // heartbeat, while allowing enough grace for the initial RTSP handshake.
    private bool _tabletStreamingSeen;
    // A rotation briefly changes Sunshine from BUSY to READY while Android
    // recreates its video activity. Keep the healthy engine alive during that
    // gap; an actual dead receiver is still bounded by lease heartbeats.
    private DateTimeOffset _tabletStreamLostAt;
    private string? _tabletLeaseId, _tabletClientId;
    private DateTimeOffset _tabletPreparationExpiresAt, _tabletHeartbeatExpiresAt;
    private TabletDisplayMode? _tabletRequestedMode;
    private TabletDisplayNegotiation? _tabletDisplay;
    private Guid _tabletEngineOutput;
    private DateTimeOffset _tabletWarmExpiresAt;
    private static readonly TimeSpan TabletWarmGrace = TimeSpan.FromSeconds(20);
    private readonly Func<TabletDisplayRequest, CancellationToken, Task<TabletDisplayNegotiation>> _configureTabletMode;
    private readonly Func<CancellationToken, Task> _disableDisplay;
    private readonly Func<TabletDisplayNegotiation, CancellationToken, Task<bool>> _verifyTabletMode;
    private readonly DisplayModeProbe.TabletVerifier _tabletVerifier;
    private bool? _tabletTargetVerified;
    private long _tabletVerificationSequence;
    private bool _tabletEncoderProbeFailed;
    private DateTimeOffset _tabletTargetVerifyAfter;
    private static readonly TimeSpan TabletTargetVerifyInterval = TimeSpan.FromSeconds(5);
    private readonly Dictionary<(string? ClientId, string LeaseId), DateTimeOffset> _releasedTabletLeases = new();
    private static readonly TimeSpan TabletPreparationGrace = TimeSpan.FromSeconds(180);
    private static readonly TimeSpan TabletHeartbeatGrace = TimeSpan.FromSeconds(25);
    private DateTimeOffset _networkRetryAt;
    private string _networkMessage = "异地连接尚未启用";
    private string _deviceId = "";
    private SecurityIdentifier? _ownerSid;
    private ControlApiServer? _controlApi;
    private string? _controlApiError;
    private DateTimeOffset _controlApiRetryAt;
    private bool _displayCleanupDone;
    private (bool Cloned, string? Error) _displayCleanupFailure;
    private OwnedProcess? _retiringDisplayHelper;
    private DateTimeOffset _displayCleanupRetryAt;
    private bool TabletCleanupPending => !_tablet.Desired && _tabletLeaseId is null && !_displayCleanupDone;
    internal string? TabletCloneHint => TabletCleanupPending && _displayCleanupFailure.Cloned ? _displayCleanupFailure.Error : null;
    private string ControlIdentityDirectory => Path.Combine(_data, "control-api");
    private const int EngineProbeTimeoutMs = 900;
    private readonly HttpClient _probe = CreateEngineProbe(EngineProbeTimeoutMs);
    // A cold engine may not be listening yet. Shorten only loopback connect, never its response budget.
    private readonly HttpClient _startupProbe = CreateEngineProbe(125);
    private static HttpClient CreateEngineProbe(int connectMs) => new(new SocketsHttpHandler
    {
        UseProxy = false, AllowAutoRedirect = false, ConnectTimeout = TimeSpan.FromMilliseconds(connectMs)
    }) { Timeout = TimeSpan.FromMilliseconds(EngineProbeTimeoutMs) };

    public HostRuntime(string root, string data, bool interactive)
    {
        (_root, _data, _interactive) = (Path.GetFullPath(root), Path.GetFullPath(data), interactive);
        _remoteBackendRelease = new(Path.Combine(_data, "session-release-receipts.json"));
        _profiles = new(_root, _data);
        _configureTabletMode = (request, token) => DisplayModeProbe.ConfigureTabletAsync(_root, _interactive, request, token, FinishDisplayHelper, Log);
        _disableDisplay = DisableDisplayAsync;
        _tabletVerifier = new(_root, _interactive);
        _verifyTabletMode = _tabletVerifier.VerifyAsync;
        _backend = new(_profiles);
        _networkConfiguration = new(_root, _data);
        _transportSettings = new(_data);
        _handover = new(_data);
        try { _files = new(Path.Combine(_data, "file-transfer"), () => _remoteSession.IsStreaming(DateTimeOffset.UtcNow) ||
            _tabletLeaseId is not null && DateTimeOffset.UtcNow < _tabletHeartbeatExpiresAt);
            _files.UserFiles=new OwnerFileAccess(()=>_ownerSid?.Value,_interactive,_root);
            _files.DeviceFilePermission = clientId => (_controlDevices ?? throw new TransferError(503, "正在读取设备权限，请稍后重试。")).FilePermission(clientId); }
        catch { _files = null; } // A broken optional queue cannot stop remote control.
    }

    public async Task RunAsync(CancellationToken cancellationToken)
    {
        Directory.CreateDirectory(_data);
        Directory.CreateDirectory(Path.Combine(_data, "logs"));
        _ownerSid = ReadOwnerSid();
        InitializeAssistance();
        if (!_interactive && WindowsIdentity.GetCurrent().IsSystem)
            _hostLoginSecrets = new HostLoginSecretStore(_data, _ownerSid.Value);
        var identityPath = Path.Combine(_data, "device-id.txt");
        if (!File.Exists(identityPath)) await File.WriteAllTextAsync(identityPath, Guid.NewGuid().ToString("D"), cancellationToken);
        _deviceId = (await File.ReadAllTextAsync(identityPath, cancellationToken)).Trim();
        var desiredPath = Path.Combine(_data, "desired.json");
        if (File.Exists(desiredPath))
        {
            try
            {
                var desired = JsonSerializer.Deserialize<DesiredState>(await File.ReadAllTextAsync(desiredPath, cancellationToken));
                // A display session cannot survive a service restart. Restoring
                // Tablet=true would recreate an invisible desktop with no live
                // receiver, so only persistent remote/network intent is restored.
                if (desired is not null)
                {
                    (_remote.Desired, _networkDesired, _privacyScreenEnabled) =
                        (desired.Remote, desired.Network, desired.PrivacyScreen);
                    _preventSleepMode = PowerAwakePolicy.Normalize(desired.PreventSleepMode);
                    _lockOnExitEnabled = desired.LockOnExit;
                    _automaticLoginEnabled = desired.AutomaticLoginEnabled;
                    _automaticLoginSubmit = desired.AutomaticLoginEnabled && desired.AutomaticLoginSubmit;
                    _policyRevision = Math.Max(0, desired.PolicyRevision);
                    _connectionsPaused = desired.ConnectionsPaused;
                    if (_connectionsPaused) _remote.Desired = false;
                    _privacyScreenFailures = 0;
                    _privacyScreenMessage = PrivacyScreenPolicy.Message(_privacyScreenEnabled, false, false, false);
                }
            }
            catch (JsonException) { Log("期望状态配置损坏，按默认安全设置启动。"); }
        }
        await InitializeNetworkAccessAsync(cancellationToken);
        Log("后台服务已启动。");
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        var supervisor = SuperviseAsync(lifetime.Token);
        var listener = ListenAsync(lifetime.Token);
        var networkSupervisor = SuperviseNetworkAsync(lifetime.Token);
        var firewallSupervisor = SuperviseFirewallAsync(lifetime.Token);
        try
        {
            // WhenAll alone would wait forever for the pipe listener after a supervisor
            // fault, leaving SCM reporting a running host that can never recover engines.
            var completed = await Task.WhenAny(supervisor, listener, networkSupervisor, firewallSupervisor);
            await completed;
            if (!cancellationToken.IsCancellationRequested)
                throw new InvalidOperationException("后台监督任务意外结束，服务将自动重新启动。");
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { }
        finally
        {
            lifetime.Cancel();
            _powerAwake.Dispose();
            _sessionNotice?.Dispose(); _sessionNotice = null;
            // Cancel incoming API work before draining the engine/IPC supervisors.
            // API handlers use the same local IPC path as the owner UI, never a
            // nested call while this runtime holds _gate.
            if (_controlApi is not null)
            {
                await _controlApi.DisposeAsync();
                _controlApi = null;
            }
            try { await Task.WhenAll(supervisor, listener, networkSupervisor, firewallSupervisor); }
            catch (Exception) when (lifetime.IsCancellationRequested) { /* Preserve the first failure. */ }
            await EnterRuntimeAsync(CancellationToken.None);
            try
            {
                _assistance?.End("service-stopping");
                await ReconcileAssistanceAsync(CancellationToken.None);
                await StopEngineAsync(_assistanceEngine, CancellationToken.None);
                await StopEngineAsync(_tablet, CancellationToken.None);
                // A failed stop retains the engine until its native handle signals.
                try { await TryCleanupDisplayAsync(CancellationToken.None); }
                catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception or IOException)
                { Log("服务退出时停用副屏提示：" + ex.Message); }
                await StopPrivacyScreenAsync(CancellationToken.None);
                ResetRemoteSession();
                await StopEngineAsync(_remote, CancellationToken.None);
            }
            finally { _gate.Release(); }
            await _networkGate.WaitAsync(CancellationToken.None);
            try { await StopNetworkProcessAsync(CancellationToken.None); }
            finally { PublishNetworkStatus(); _networkGate.Release(); }
            Log("后台服务已停止。");
        }
    }

    private async Task<bool> CanDeduplicateMediaIdentityAsync(Engine engine, CancellationToken cancellationToken)
    {
        var now = DateTimeOffset.UtcNow;
        if (engine.Process?.Running != true || (engine == _remote ? _remoteSession.IsStreaming(now)
            : _tabletStreamingSeen && !TabletLeaseExpired(now))) return false;
        // Require a positively observed FREE state, not merely a missing BUSY flag.
        // This callback runs under _gate, again immediately before each API deletion.
        try
        {
            var xml = await _probe.GetStringAsync($"http://127.0.0.1:{ProfileStore.Port(engine.Profile)}/serverinfo", cancellationToken);
            var root = XDocument.Parse(xml).Root;
            var states = root?.Elements("state").ToArray();
            return root?.Name == "root" && root.Attribute("status_code")?.Value == "200" &&
                states is { Length: 1 } && states[0].Value == "SUNSHINE_SERVER_FREE";
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { throw; }
        catch (Exception error) when (error is HttpRequestException or TaskCanceledException or System.Xml.XmlException) { return false; }
    }

    private Engine GetEngine(string? profile) => profile?.ToLowerInvariant() switch
    {
        "remote" => _remote, "tablet" => _tablet, _ => throw new ArgumentException("请选择远程主屏或平板副屏。")
    };

    private async Task LockDesktopAsync(CancellationToken token)
    {
        if (LockDesktopRequest is not null) { await LockDesktopRequest(token); return; }
        var executable=Path.Combine(_root,"service","InPalm.Service.exe");
        using var helper=SessionLauncher.Start(executable,["--lock-desktop"],_root,_interactive,
            _ownerSid?.Value ?? throw new InvalidOperationException("授权的 Windows 用户不可用。"));
        await helper.Process.WaitForExitAsync(token).WaitAsync(TimeSpan.FromSeconds(4),token);
        if(helper.Process.ExitCode!=0)throw new InvalidOperationException("电脑锁屏未完成，请重试。");
    }

    private async Task ReconcilePrivacyScreenAsync(CancellationToken cancellationToken)
    {
        if (_privacyUsesVirtualOutput)
        {
            await ReconcilePrivacyDisplayAsync(cancellationToken);
            return;
        }
        if (PrivacyDisplayBusy()) return;
        if (!await StopExpiredPrivacyStreamAsync(cancellationToken)) return;
        var now = DateTimeOffset.UtcNow;
        var remoteRunning = _remote.Process?.Running == true;
        var authenticatedStream = _remoteSession.IsStreaming(now) ||
            _remoteBackendRelease.Pending && _privacyScreen?.Running == true;
        var shouldShow = PrivacyScreenPolicy.ShouldShow(_privacyScreenEnabled && _privacySuppressedLease is null, authenticatedStream, remoteRunning);

        if (_privacyScreen is { } exited && !exited.Running)
        {
            _privacyScreen = null;
            _privacyScreenStop?.Dispose();
            _privacyScreenStop = null;
            try
            {
                if (await HandlePrivacyScreenExitAsync(exited)) return;
            }
            finally { exited.Dispose(); }
            Log("远控隐私黑屏助手意外退出，将在短暂冷却后重试。");
            RecordPrivacyScreenFailure(now, "隐私黑屏助手已退出");
        }

        if (_privacyScreen is { } active && active.Running &&
            PrivacyScreenPolicy.RequiresSessionRestart(_interactive, active.SessionId, SessionLauncher.ActiveSession))
        {
            Log("电脑登录会话已切换，正在迁移远控隐私黑屏助手。");
            await StopPrivacyScreenAsync(cancellationToken);
            _privacyScreenRetryAt = now;
            _privacyScreenMessage = "电脑登录会话已切换，正在重新开启本机隐私黑屏";
        }

        if (!shouldShow)
        {
            await StopPrivacyScreenAsync(cancellationToken);
            _privacyScreenMessage = PrivacyScreenPolicy.Message(_privacyScreenEnabled, false, authenticatedStream, remoteRunning);
            return;
        }
        if (_privacyScreen?.Running == true)
        {
            _privacyScreenFailures = 0;
            _privacyScreenMessage = PrivacyScreenPolicy.Message(true, true, authenticatedStream, remoteRunning);
            return;
        }
        if (!PrivacyScreenPolicy.ShouldRetry(_privacyScreenFailures))
        {
            _privacyScreenMessage = PrivacyScreenPolicy.RetryLimitMessage();
            return;
        }
        if (now < _privacyScreenRetryAt) return;

        var executable = Environment.ProcessPath;
        if (string.IsNullOrWhiteSpace(executable) || !File.Exists(executable))
        {
            _privacyScreenRetryAt = now.AddSeconds(10);
            _privacyScreenMessage = "未找到隐私黑屏助手，等待后台修复";
            return;
        }

        OwnedProcess? helper = null;
        PrivacyScreenLifetime? lifetime = null;
        try
        {
            _privacyScreenMessage = "正在开启本机隐私黑屏";
            lifetime = PrivacyScreenLifetime.Create(_remoteSession.Generation);
            using var owner = Process.GetCurrentProcess();
            var remoteProcess = _remote.Process!.Process;
            helper = SessionLauncher.Start(executable, ["--privacy-screen", lifetime.Name,
                remoteProcess.Id.ToString(), remoteProcess.StartTime.ToFileTimeUtc().ToString(),
                _remoteSession.PrivacyTimeoutMs.ToString(), owner.Id.ToString(), owner.StartTime.ToFileTimeUtc().ToString(),
                _remoteSession.PrivacyDeadlineTick(DateTimeOffset.UtcNow).ToString()], _root, _interactive);
            if (!_interactive && helper.SessionId != SessionLauncher.ActiveSession)
                throw new InvalidOperationException("电脑登录会话已切换，请重新连接远控。");
            var startup = Stopwatch.StartNew();
            while (!lifetime.IsReady && helper.Running && startup.Elapsed < TimeSpan.FromSeconds(2))
                await Task.Delay(TimeSpan.FromMilliseconds(50), cancellationToken);
            if (!helper.Running)
            {
                if (await HandlePrivacyScreenExitAsync(helper)) return;
                throw new InvalidOperationException("隐私黑屏助手未能启动，请确认 Windows 版本支持捕获排除。");
            }
            if (!lifetime.IsReady) throw new InvalidOperationException("隐私黑屏助手启动超时，未显示黑屏。");
            _privacyScreen = helper;
            _privacyScreenStop = lifetime;
            helper = null;
            lifetime = null;
            _privacyScreenFailures = 0;
            _privacyScreenMessage = PrivacyScreenPolicy.Message(true, true, authenticatedStream, remoteRunning);
        }
        catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception or IOException or UnauthorizedAccessException)
        {
            RecordPrivacyScreenFailure(DateTimeOffset.UtcNow, "未能开启本机隐私黑屏");
            Log("远控隐私黑屏未能开启：" + ex.Message);
        }
        finally
        {
            if (helper is not null)
            {
                try { if (helper.Running) helper.Process.Kill(entireProcessTree: true); }
                catch (InvalidOperationException) { }
                helper.Dispose();
            }
            lifetime?.Dispose();
        }
    }

    // An expired control channel alone does not prove the media stream ended.
    // Keep the overlay until the owned engine has actually exited.
    private async Task<bool> StopExpiredPrivacyStreamAsync(CancellationToken cancellationToken)
    {
        if (_privacyUsesVirtualOutput) return true; // The independent helper ends the engine before rollback.
        if (_privacyScreen?.Running != true || !_remoteSession.PrivacyHeartbeatExpired(DateTimeOffset.UtcNow)) return true;
        var engine = _remote.Process;
        if (engine is not null && _remoteBackendRelease is { } release)
            release.TrackEngineExit(_remoteSession, () => engine.Running);
        if (engine?.Running == true)
        {
            try
            {
                engine.Process.Kill(entireProcessTree: true);
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
                timeout.CancelAfter(TimeSpan.FromMilliseconds(PrivacyScreenGuard.EngineExitBudgetMs));
                try { await engine.Process.WaitForExitAsync(timeout.Token); }
                catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested) { }
            }
            catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
            { Log("隐私会话超时后停止主屏引擎失败：" + ex.Message); }
            if (engine.Running)
            {
                _privacyScreenMessage = "正在安全结束失联的远控，隐私黑屏保持开启";
                return false;
            }
        }
        if (engine is not null)
        {
            _remoteBackendRelease?.ObserveEngineExit();
            _remote.Process = null;
            _remote.ReadinessWatch = null;
            engine.Dispose();
            _remote.Message = "隐私会话已结束，正在恢复待机";
        }
        ResetRemoteSession();
        Log("隐私会话心跳超时，主屏引擎已停止，准备恢复本机屏幕。");
        return true;
    }

    private async Task<bool> HandlePrivacyScreenExitAsync(OwnedProcess helper)
    {
        var exitCodeAvailable = helper.TryGetExitCode(out var exitCode);
        if (exitCodeAvailable && exitCode is not (PrivacyScreenWindow.EmergencyRecovery or PrivacyScreenWindow.HotkeyUnavailable or PrivacyScreenGuard.Recovered))
            return false;
        _privacyScreenEnabled = false;
        _privacyScreenFailures = 0;
        _privacyScreenRetryAt = default;
        _privacyScreenMessage = !exitCodeAvailable
            ? "隐私黑屏助手已退出但无法确认原因，为避免再次黑屏，远控隐私保护已关闭"
            : exitCode == PrivacyScreenGuard.Recovered
            ? "隐私连接失联或登录会话已切换，已安全结束远控并恢复本机屏幕；隐私保护已关闭"
            : exitCode == PrivacyScreenWindow.EmergencyRecovery
            ? "已通过 Ctrl+Alt+F12 恢复本机屏幕，远控隐私保护已关闭"
            : "无法注册恢复热键 Ctrl+Alt+F12（可能已被占用），未开启隐私黑屏";
        if (exitCode == PrivacyScreenGuard.Recovered) ResetRemoteSession();
        try { await SaveDesiredAsync(CancellationToken.None); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            _privacyScreenMessage += "；设置保存失败，请检查后台权限";
            Log("隐私保护关闭后保存设置失败：" + ex.Message);
        }
        Log(_privacyScreenMessage);
        return true;
    }

    private async Task StopPrivacyScreenAsync(CancellationToken cancellationToken)
    {
        if (_privacyUsesVirtualOutput)
        {
            await StopPrivacyDisplayAsync(cancellationToken);
            return;
        }
        var helper = _privacyScreen;
        var stop = _privacyScreenStop;
        _privacyScreen = null;
        _privacyScreenStop = null;
        if (helper is null) { stop?.Dispose(); return; }
        try
        {
            if (helper.Running)
            {
                stop?.RequestStop();
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
                timeout.CancelAfter(PrivacyScreenGracefulStop);
                try { await helper.Process.WaitForExitAsync(timeout.Token); }
                catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested) { }
                if (helper.Running)
                {
                    try { helper.Process.Kill(entireProcessTree: true); }
                    catch (InvalidOperationException) { }
                    using var forced = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
                    forced.CancelAfter(TimeSpan.FromSeconds(1));
                    try { await helper.Process.WaitForExitAsync(forced.Token); }
                    catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested) { }
                }
            }
        }
        finally { stop?.Dispose(); helper.Dispose(); }
    }

    private void RecordPrivacyScreenFailure(DateTimeOffset now, string prefix)
    {
        _privacyScreenFailures = Math.Min(_privacyScreenFailures + 1, PrivacyScreenPolicy.MaxConsecutiveFailures);
        _privacyScreenRetryAt = now.AddSeconds(5);
        _privacyScreenMessage = PrivacyScreenPolicy.ShouldRetry(_privacyScreenFailures)
            ? $"{prefix}，正在重试（{_privacyScreenFailures}/{PrivacyScreenPolicy.MaxConsecutiveFailures}）"
            : PrivacyScreenPolicy.RetryLimitMessage();
    }

    private async Task EnsureControlApiAsync(CancellationToken cancellationToken)
    {
        if (_controlApi?.IsRunning == true || DateTimeOffset.UtcNow < _controlApiRetryAt ||
            !File.Exists(ControlApiIdentity.PathFor(ControlIdentityDirectory))) return;
        if (_controlApi is not null) { await _controlApi.DisposeAsync(); _controlApi = null; }
        ControlApiIdentity? identity = null;
        try
        {
            identity = ControlApiIdentity.Read(ControlIdentityDirectory, DataProtectionScope.LocalMachine);
            _controlDevices ??= ControlDeviceStore.Open(_data);
            var server = new ControlApiServer(new RuntimeClient(), ConfigureDisplayAsync, identity,
                _interactive ? X509KeyStorageFlags.UserKeySet : X509KeyStorageFlags.MachineKeySet,
                token => DisplayModeProbe.ReadAsync(_root, _interactive, token), _files, RequestClipboardAsync,
                addresses => { try { var transport = _transportSettings.Load(); return transport.Transport.Addresses(addresses, transport); } catch { return []; } },
                discoveryDeviceId: _deviceId, maintenance: _maintenance, deviceRegistry: _controlDevices, fileShortcuts: this)
            {
                GetTabletCloneHint = () => TabletCloneHint
            };
            _controlApi = server;
            await server.StartAsync(cancellationToken);
            _controlApiError = null;
            Log("后台设备绑定接口已启动。");
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            // Never log migrated private keys, tokens, invitations, or caller data.
            _controlApiError = "后台设备接口未能启动，请检查 49199 端口或修复安装。已有设备绑定仍保留。";
            _controlApiRetryAt = DateTimeOffset.UtcNow.AddSeconds(15);
            Log("后台设备绑定接口启动失败，将自动重试。");
        }
        finally { identity?.Clear(); }
    }

    private async Task<RuntimeStatus> SnapshotAsync(CancellationToken cancellationToken)
    {
        var (remote, tablet) = await GetEngineStatusesAsync(cancellationToken);
        var privacyActive = _privacyScreen?.Running == true && (!_privacyUsesVirtualOutput ||
            _privacyScreenStop is { IsReady: true, IsStopping: false });
        ReconcilePowerAwake();
        return new(_deviceId, Environment.MachineName, remote, tablet, Volatile.Read(ref _networkSnapshot),
            ProductVersion.Name, _data, _startedAt, _privacyScreenEnabled, privacyActive,
            ReadPrivacyCoverageMessage(), _preventSleepMode, _powerAwake.Active,
            PowerAwakePolicy.Describe(_preventSleepMode, _powerAwake.Active, _powerAwake.Failed), HostPolicy(),
            remote.Streaming ? _remoteController : tablet.Streaming ? _tabletController : null, _connectionsPaused,
            AssistanceStatus(), _remoteSession.StreamingGeneration(DateTimeOffset.UtcNow));
    }

    private string ReadPrivacyCoverageMessage()
    {
        if (_privacyUsesVirtualOutput && _privacyScreen?.Running == true &&
            _privacyScreenStop is { IsReady: true, IsStopping: false })
            return "锁屏隐私已开启：本机物理屏无显示输出";
        if (_privacyUsesVirtualOutput) return _privacyScreenMessage;
        if (PrivacyDisplayBusy()) return "正在恢复上一次锁屏隐私的显示布局";
        if (_privacyScreen is not { Running: true } helper) return _privacyScreenMessage;
        bool? locked = helper.SessionId == SessionLauncher.ActiveSession
            ? DesktopInputProbe.ReadSessionLock(helper.SessionId) : null;
        return PrivacyScreenPolicy.CoverageMessage(locked);
    }

    private void ReconcilePowerAwake()
    {
        var now = DateTimeOffset.UtcNow;
        bool streaming = AssistanceStatus().State == "active" || _remote.Process?.Running == true && _remoteSession.IsStreaming(now) ||
            _tablet.Process?.Running == true && _tabletStreamingSeen && _tabletLeaseId is not null && now < _tabletHeartbeatExpiresAt;
        _powerAwake.Update(_preventSleepMode, streaming);
    }

    private async Task SaveDesiredAsync(CancellationToken cancellationToken)
    {
        await _desiredGate.WaitAsync(cancellationToken);
        try
        {
            var temporary = Path.Combine(_data, "desired.json.new");
            long revision = checked(_policyRevision + 1);
            await File.WriteAllTextAsync(temporary, JsonSerializer.Serialize(new DesiredState(_remote.Desired, _tablet.Desired,
                _networkDesired, _privacyScreenEnabled, _preventSleepMode, _lockOnExitEnabled,
                _automaticLoginEnabled, _automaticLoginSubmit, revision, _connectionsPaused)), cancellationToken);
            File.Move(temporary, Path.Combine(_data, "desired.json"), true);
            _policyRevision = revision;
        }
        finally { _desiredGate.Release(); }
    }

    private void Log(string message)
    {
        try
        {
            var path = Path.Combine(_data, "logs", "service.log");
            if (File.Exists(path) && new FileInfo(path).Length > 2 * 1024 * 1024) File.Move(path, path + ".1", true);
            File.AppendAllText(path, $"{DateTimeOffset.Now:O} {message}{Environment.NewLine}", new UTF8Encoding(false));
        }
        catch (IOException) { }
    }

    public async ValueTask DisposeAsync()
    {
        if (_disposed) return;
        _disposed = true;
        _tabletVerifier.Reset();
        _retiringDisplayHelper?.Dispose();
        _retiringDisplayHelper = null;
        _powerAwake.Dispose();
        _sessionNotice?.Dispose(); _sessionNotice = null;
        await StopPrivacyScreenAsync(CancellationToken.None);
        _networkClient.Dispose();
        _startupProbe.Dispose();
        _probe.Dispose();
        _gate.Dispose();
        _networkGate.Dispose();
        _desiredGate.Dispose();
    }
}
