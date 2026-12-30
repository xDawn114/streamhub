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

internal sealed partial class HostRuntime
{
    private async Task ListenAsync(CancellationToken cancellationToken)
    {
        var security = new PipeSecurity();
        security.SetAccessRuleProtection(isProtected: true, preserveInheritance: false);
        security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.NetworkSid, null), PipeAccessRights.FullControl, AccessControlType.Deny));
        security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null), PipeAccessRights.FullControl, AccessControlType.Allow));
        security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null), PipeAccessRights.FullControl, AccessControlType.Allow));
        security.AddAccessRule(new PipeAccessRule(_ownerSid ?? throw new InvalidOperationException("产品所有者尚未登记，请修复安装。"),
            PipeAccessRights.ReadWrite, AccessControlType.Allow));
        await ListenOnPipeAsync(RuntimeProtocol.PipeName, security, cancellationToken);
    }

    private sealed class PipeSlot
    {
        public Task Handler = Task.CompletedTask;
        public volatile string Category = "reading";
    }

    internal async Task ListenOnPipeAsync(string pipeName, PipeSecurity security, CancellationToken cancellationToken)
    {
        const int capacity = 8;
        var slots = Enumerable.Range(0, capacity).Select(_ => new PipeSlot()).ToArray();
        while (!cancellationToken.IsCancellationRequested)
        {
            // A connected instance counts against the Windows limit until its handler disposes it.
            var slot = Array.Find(slots, item => item.Handler.IsCompleted);
            if (slot is null)
            {
                var started = Stopwatch.GetTimestamp();
                var freed = await Task.WhenAny(slots.Select(item => item.Handler)).WaitAsync(cancellationToken);
                var elapsed = (long)Stopwatch.GetElapsedTime(started).TotalMilliseconds;
                slot = slots.First(item => item.Handler == freed);
                if (elapsed >= 100)
                    Log($"[pipe-wait] elapsedMs={elapsed} slots={string.Join(",", slots.Select(item => item.Category))}");
            }
            var pipe = NamedPipeServerStreamAcl.Create(pipeName, PipeDirection.InOut, capacity, PipeTransmissionMode.Byte,
                PipeOptions.Asynchronous, 16384, 65536, security);
            try { await pipe.WaitForConnectionAsync(cancellationToken); }
            catch { pipe.Dispose(); throw; }
            slot.Category = "reading";
            slot.Handler = ServeClientAsync(pipe, slot, cancellationToken);
        }
    }

    private async Task ServeClientAsync(NamedPipeServerStream pipe, PipeSlot slot, CancellationToken cancellationToken)
    {
        await using (pipe)
        {
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
            timeout.CancelAfter(TimeSpan.FromSeconds(65));
            try
            {
                var authorized = false;
                pipe.RunAsClient(() =>
                {
                    using var identity = WindowsIdentity.GetCurrent();
                    authorized = identity.User is not null && (_ownerSid?.Equals(identity.User) == true ||
                        identity.User.IsWellKnown(WellKnownSidType.LocalSystemSid) ||
                        new WindowsPrincipal(identity).IsInRole(WindowsBuiltInRole.Administrator));
                });
                using var reader = new StreamReader(pipe, new UTF8Encoding(false), leaveOpen: true);
                await using var writer = new StreamWriter(pipe, new UTF8Encoding(false), leaveOpen: true) { AutoFlush = true };
                var requestText = await ReadBoundedLineAsync(reader, ClipboardPolicy.MaximumEnvelopeBytes, timeout.Token);
                var request = JsonSerializer.Deserialize<RuntimeRequest>(requestText, RuntimeProtocol.JsonOptions);
                // Never include arbitrary command text, IDs or payloads in the saturation report.
                slot.Category = !authorized ? "other" : request?.Command switch
                {
                    "remote-desktop" when request.ClipboardAction == "status" => "desktop-status",
                    "status" or "receiver-list" or "remote-heartbeat" or "tablet-heartbeat" or
                    "remote-prepare" or "remote-release" or "tablet-prepare" or "tablet-release" or
                    "media-identity" or "host-policy-status" or "files-status" => request.Command,
                    _ => "other"
                };
                RuntimeResponse response;
                if (authorized && request?.Command == "files-stage")
                {
                    FileStream? selected = null;
                    IDisposable? operation = null;
                    try
                    {
                        operation = _maintenance.Enter();
                        if (_files is null || request.FilePath is not { Length: > 0 and <= 4096 } || request.ClientId is null) throw new IOException("请选择接收设备和文件。");
                        // Open with the authenticated caller's permissions. Never
                        // let a service path request read files as LocalSystem.
                        pipe.RunAsClient(() => selected = new FileStream(request.FilePath, FileMode.Open, FileAccess.Read, FileShare.Read, FileTransferVault.ChunkBytes, true));
                        var item = _files.QueueOutgoing(request.ClientId, Path.GetFileName(request.FilePath), selected!.Length);
                        var owned = selected; selected = null; var ownedOperation = operation; operation = null;
                        _ = Task.Run(async () => { using (ownedOperation) await using (owned) { try { await _files.StageOutgoingAsync(item.Id, owned, cancellationToken); } catch { Log("文件暂存未完成，请在文件页面重试。"); } } });
                        response = new(true, "文件已加入暂存队列，完成后平板可接收。");
                    }
                    catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or InvalidOperationException) { response = new(false, "文件未加入队列：" + ex.Message); }
                    finally { selected?.Dispose(); operation?.Dispose(); }
                }
                else if (authorized && request?.Command is "file-shortcut-claim" or "file-shortcut-confirm" or "file-shortcut-complete")
                    response = await HandleShortcutAgentAsync(pipe, request, timeout.Token);
                else if (authorized && request?.Command == "clipboard-poll")
                    response = new(true, "", PayloadJson: JsonSerializer.Serialize(_clipboard.Take(), ClipboardPolicy.WireJsonOptions));
                else if (authorized && request?.Command == "clipboard-take")
                    response = new(true, "", PayloadJson: JsonSerializer.Serialize(
                        ClipboardAgentIdValid(request.RequestId) ? _clipboard.Take(request.RequestId) : null, ClipboardPolicy.WireJsonOptions));
                else if (authorized && request?.Command == "clipboard-complete")
                {
                    var payload = request.ClipboardFormat is not null && request.ClipboardData is not null
                        ? new ClipboardPayload(request.ClipboardFormat, request.ClipboardData) : null;
                    _clipboard.Complete(request.RequestId, request.ClipboardSuccess == true, payload, request.ClipboardError);
                    response = new(true, "");
                }
                else if (authorized && request?.Command is "files-status" or "files-configure" or "files-grant" or "files-remove" or "files-cancel" or "files-clear" or "files-root-add" or "files-root-remove" or "files-permissions")
                    response = await HandleFilesAsync(request, timeout.Token);
                else if (authorized && request?.Command is "status" or "receiver-list" or "network-start" or "network-takeover" or "network-login")
                    response = await HandleCancellableRequestAsync(request, reader, timeout.Token, queueOnly: false);
                else if (authorized && request is { Command: "remote-prepare" or "remote-reconfigure" or "tablet-prepare" or "tablet-heartbeat" }
                    or { Command: "remote-desktop", ClipboardAction: "status" })
                    response = await HandleCancellableRequestAsync(request, reader, timeout.Token, queueOnly: true);
                else response = !authorized ? new RuntimeResponse(false, "此 Windows 账号未获授权管理InPalm。请使用安装者账号，或以管理员身份打开。") :
                    request is null ? new RuntimeResponse(false, "操作请求无效。") : await HandleAsync(request, timeout.Token);
                var options = request?.Command?.StartsWith("clipboard-", StringComparison.Ordinal) == true
                    ? ClipboardPolicy.WireJsonOptions : RuntimeProtocol.JsonOptions;
                await writer.WriteLineAsync(JsonSerializer.Serialize(response, options).AsMemory(), timeout.Token);
            }
            catch (Exception ex) when (ex is IOException or OperationCanceledException or JsonException or UnauthorizedAccessException)
            { /* A disconnected or malformed caller cannot stop the host. */ }
        }
    }

    private async Task<RuntimeResponse> HandleCancellableRequestAsync(RuntimeRequest request, StreamReader reader, CancellationToken stopping, bool queueOnly)
    {
        using var operation = CancellationTokenSource.CreateLinkedTokenSource(stopping);
        // This pipe carries one request. EOF means the caller is no longer waiting.
        var disconnected = reader.ReadAsync(new char[1].AsMemory(), operation.Token).AsTask();
        // Once admitted, lease, display and sign-in changes must finish even if the caller leaves.
        var result = DispatchAsync(request, queueOnly ? stopping : operation.Token, operation.Token);
        try
        {
            if (await Task.WhenAny(result, disconnected) == disconnected) operation.Cancel();
            return await result;
        }
        finally
        {
            operation.Cancel();
            try { await disconnected; }
            catch (Exception error) when (error is IOException or OperationCanceledException) { }
        }
    }

    private SecurityIdentifier ReadOwnerSid()
    {
        var path = Path.Combine(_data, "owner.sid");
        if (!File.Exists(path)) throw new InvalidOperationException("产品所有者尚未登记，请重新运行InPalm安装程序修复。");
        try
        {
            return new SecurityIdentifier(File.ReadAllText(path).Trim());
        }
        catch (ArgumentException ex)
        {
            throw new InvalidOperationException("产品所有者记录无效，请重新运行InPalm安装程序修复。", ex);
        }
    }

    private Task<RuntimeResponse> HandleAsync(RuntimeRequest request, CancellationToken cancellationToken) =>
        DispatchAsync(request, cancellationToken, cancellationToken);

    private async Task<RuntimeResponse> DispatchAsync(RuntimeRequest request, CancellationToken cancellationToken,
        CancellationToken queueToken)
    {
        var networkCommand = request.Command?.ToLowerInvariant();
        if (request.EndBackend is not null && (networkCommand != "remote-release" || request.Profile != "remote"))
            return new(false, "endBackend 仅适用于远控会话结束请求。", ErrorStatus: 400);
        if (networkCommand == "network-access-status")
        {
            var access = ReadNetworkAccessState();
            return new(true, access.Message, PayloadJson: JsonSerializer.Serialize(access, RuntimeProtocol.JsonOptions));
        }
        if (networkCommand == "network-access-save")
            return request.AllowPublicLan is bool allowPublicLan ? await SaveNetworkAccessAsync(allowPublicLan, cancellationToken)
                : new(false, "请选择公共网络局域网访问策略。");
        if (networkCommand == "network-access-refresh") return await RefreshNetworkAccessAsync(cancellationToken);
        if (networkCommand?.StartsWith("network-", StringComparison.Ordinal) == true && networkCommand != "network-provider")
            return await HandleNetworkAsync(request, cancellationToken);
        if (networkCommand == "remote-heartbeat")
        {
            // Independent from display preparation, health probes and UI status.
            // LiveSessionState serializes identity/expiry; only that generation
            // may refresh its private overlay. A retired event is never reused.
            try
            {
                if (string.IsNullOrWhiteSpace(request.LeaseId) || string.IsNullOrWhiteSpace(request.ClientId))
                    throw new InvalidOperationException("会话或接收设备标识缺失。");
                var principal = ValidateController(request);
                var lifetime = Volatile.Read(ref _privacyScreenStop);
                var videoEngine = _remote?.Process;
                var generation = _remoteSession.Heartbeat(request.LeaseId, request.ClientId, request.StreamReady == true,
                    DateTimeOffset.UtcNow, request.FastPrivacyHeartbeat == true, request.BoundedPrivacyHeartbeat == true,
                    lifetime?.Generation == _remoteSession.Generation);
                if (request.StreamReady == true && videoEngine is not null && _remoteVideo?.Generation != generation)
                    _remoteVideo = new(generation, videoEngine);
                if (principal is not null) _remoteController = Controller(request, principal);
                if (request.StreamReady == true && lifetime?.Generation == generation) lifetime.Heartbeat(_remoteSession.PrivacyTimeoutMs);
                return new(true, "会话状态已更新。");
            }
            catch (UnauthorizedAccessException) { return new(false, "设备接口授权已撤销或权限不足。", ErrorStatus: 403); }
            catch (InvalidOperationException ex) { return new(false, ex.Message, ErrorStatus: 409); }
        }
        var mediaIdentity = string.Equals(request.Command, "media-identity", StringComparison.OrdinalIgnoreCase);
        var providerChange = string.Equals(request.Command, "network-provider", StringComparison.OrdinalIgnoreCase);
        using var mediaBudget = mediaIdentity || providerChange ? CancellationTokenSource.CreateLinkedTokenSource(cancellationToken) : null;
        if (mediaBudget is not null) mediaBudget.CancelAfter(BackendApi.MediaIdentityTimeout);
        var requestToken = mediaBudget?.Token ?? cancellationToken;
        if (mediaIdentity)
        {
            // Background display cleanup releases the gate while its helper runs.
            // Share the existing one-probe allowance across both waits.
            using var admission = CancellationTokenSource.CreateLinkedTokenSource(requestToken);
            admission.CancelAfter(EngineProbeTimeoutMs + 200);
            try { await EnterRuntimeAsync(admission.Token); }
            catch (OperationCanceledException) when (admission.IsCancellationRequested && !requestToken.IsCancellationRequested)
            {
                return new(false, "电脑正在处理其他操作，请稍后重试。", ErrorStatus: 409);
            }
        }
        else if (providerChange)
        {
            if (!await _gate.WaitAsync(0, requestToken))
                return new(false, "电脑正在处理其他操作，请稍后重试。", ErrorStatus: 409);
        }
        else if (networkCommand is "status" or "receiver-list" or "remote-release") await _gate.WaitAsync(queueToken);
        else await EnterRuntimeAsync(queueToken);
        try
        {
            queueToken.ThrowIfCancellationRequested();
            if (providerChange && _displayWait is not null)
                return new(false, "电脑正在处理其他操作，请稍后重试。", ErrorStatus: 409);
            var command = request.Command?.ToLowerInvariant();
            var controllerPrincipal = ValidateController(request);
            if (command?.StartsWith("assistance-", StringComparison.Ordinal) == true)
                return await AssistanceCommandAsync(request, cancellationToken);
            if (AssistanceReserved && command is "remote-prepare" or "tablet-prepare" or "start" or "restart" or "pair" or "tablet-request" or "remote-reconfigure" or "tablet-configure" or "configure" or "repair" or "network-provider")
                throw new InvalidOperationException("临时协助期间不接受信任设备串流，请先结束协助。");
            if (_maintenance.Active && command is "remote-prepare" or "tablet-prepare" or "start" or "restart" or "pair" or "tablet-request" or "remote-reconfigure" or "tablet-configure" or "configure")
                throw new InvalidOperationException("电脑正在安装更新，请稍后重试。");
            string message;
            string? payload = null;
            Dictionary<string, long>? timings = null;
            if (command?.StartsWith("host-policy-", StringComparison.Ordinal) == true)
                return await HandleHostPolicyAsync(request, cancellationToken);
            if (_connectionsPaused && command is "remote-prepare" or "tablet-prepare" or "start" or "restart" or "pair" or "tablet-request" or "media-identity")
                throw new InvalidOperationException("电脑已暂停接受连接，请在电脑顶栏恢复后重试。");
            if (command is "tablet-prepare" or "tablet-configure" or "configure" ||
                request.Profile == "tablet" && command is ("start" or "restart"))
            {
                if (_retiringDisplayHelper is not null)
                    return new(false, "上次副屏显示操作仍在退出，正在等待回收桌面。", ErrorStatus: 409);
                if (PrivacyDisplayBusy())
                    throw new InvalidOperationException("锁屏隐私正在使用虚拟显示输出，请结束远控并等待本机屏幕恢复。");
            }
            if (command is "connections-pause" or "connections-resume")
            {
                bool pause = command == "connections-pause";
                bool previous = _connectionsPaused;
                _connectionsPaused = pause;
                try { await SaveDesiredAsync(cancellationToken); }
                catch { _connectionsPaused = previous; throw; }
                if (pause)
                {
                    _assistance?.End("connections-paused");
                    await ReconcileAssistanceAsync(cancellationToken);
                    _remote.Desired = false;
                    ResetRemoteSession();
                    if (_controlApi is not null)
                    {
                        var snapshot = JsonSerializer.Deserialize<ReceiverSnapshot>(_controlApi.ReceiverCommand("receiver-list", new("receiver-list")), RuntimeProtocol.JsonOptions);
                        if (snapshot?.Request is { } pending && TabletRequestRegistry.Active(pending.State))
                            _controlApi.ReceiverCommand("tablet-request-cancel", new("tablet-request-cancel", RequestId: pending.Id));
                    }
                    await ReconcilePrivacyScreenAsync(cancellationToken);
                    await EndTabletSessionAsync("电脑已暂停接受连接。", cancellationToken, allowWarm: false);
                    await StopEngineAsync(_remote, cancellationToken);
                }
                else { _remote.Desired = true; await TryStartEngineAsync(_remote, cancellationToken); }
                await SaveDesiredAsync(cancellationToken);
                message = pause ? "已暂停接受连接，并断开主屏和副屏；异地网络设置保留。" : "已恢复接受连接。";
            }
            else if (command is "control-device-list" or "control-device-revoke" or "control-device-scope" or "control-device-rename" or "control-device-delete-history" or "control-legacy-policy")
            {
                payload = await DeviceCommandAsync(request, cancellationToken);
                message = command == "control-device-delete-history" ? "历史设备已删除。" : "控制接口设备授权已更新。";
            }
            else if (command == "session-disconnect")
            {
                _assistance?.End("owner-disconnected");
                await ReconcileAssistanceAsync(cancellationToken);
                await DisconnectRemoteAsync(cancellationToken);
                await EndTabletSessionAsync("本机已断开远控连接。", cancellationToken, allowWarm: false);
                message = "已断开当前远控连接。";
            }
            else if (command == "status") message = "状态已更新。";
            else if (command == "lan-discovery-status")
                return new(true, "附近发现状态已读取。", PayloadJson: JsonSerializer.Serialize(_controlApi?.DiscoveryStatus, RuntimeProtocol.JsonOptions));
            else if (command == "maintenance-begin")
            {
                if (AssistanceReserved) throw new InvalidOperationException("请先结束临时协助，再安装更新。");
                _maintenance.Begin(request.RequestId ?? "", _remoteSession.HasLease(DateTimeOffset.UtcNow) ||
                    _tabletLeaseId is not null ||
                    _remoteSession.IsStreaming(DateTimeOffset.UtcNow) || _privacyScreen is not null ||
                    _files?.Snapshot().Items.Any(item => item.State is not ("completed" or "failed" or "cancelled")) == true);
                message = "已暂停新连接，准备安装更新。";
            }
            else if (command == "maintenance-end") { _maintenance.End(request.RequestId ?? ""); message = "维护已结束。"; }
            else if (command is "control-info" or "control-import")
            {
                if (command == "control-import" && !File.Exists(ControlApiIdentity.PathFor(ControlIdentityDirectory)))
                {
                    if (request.ControlIdentity is not { Length: > 0 and <= 24000 })
                        throw new InvalidOperationException("设备绑定身份格式无效。");
                    byte[] plain;
                    try { plain = Convert.FromBase64String(request.ControlIdentity); }
                    catch (FormatException) { throw new InvalidOperationException("设备绑定身份格式无效。"); }
                    try
                    {
                        var identity = ControlApiIdentity.Decode(plain);
                        try { identity.WriteNew(ControlIdentityDirectory, DataProtectionScope.LocalMachine); }
                        finally { identity.Clear(); }
                    }
                    finally { CryptographicOperations.ZeroMemory(plain); }
                    _controlApiRetryAt = default;
                }
                await EnsureControlApiAsync(cancellationToken);
                var running = _controlApi?.IsRunning == true;
                payload = JsonSerializer.Serialize(new ControlApiStatus(running,
                    File.Exists(ControlApiIdentity.PathFor(ControlIdentityDirectory)),
                    running && _controlApi!.LegacyBindingAllowed ? _controlApi.GetInvitation() : null,
                    running ? null : _controlApiError ?? "请先用安装者账号打开一次InPalm，完成设备绑定接口初始化。"), RuntimeProtocol.JsonOptions);
                message = running ? "后台设备接口已就绪，退出电脑界面后仍可连接。" : "设备绑定接口正在等待初始化。";
            }
            else if (command is "binding-start" or "binding-status" or "binding-approve" or "binding-reject" or "binding-cancel")
            {
                await EnsureControlApiAsync(cancellationToken);
                if (_controlApi?.IsRunning != true) throw new InvalidOperationException("设备绑定接口尚未启动。");
                payload = _controlApi.BindingCommand(request);
                message = "设备确认状态已更新。";
            }
            else if (command is "receiver-list" or "tablet-request" or "tablet-request-status" or "tablet-request-cancel")
            {
                // Receiver discovery/request state belongs to the API, but the
                // owner UI reaches it through this same authenticated local pipe.
                // Do not make an HTTP self-call while holding the runtime gate.
                await EnsureControlApiAsync(cancellationToken);
                if (_controlApi?.IsRunning != true)
                    throw new InvalidOperationException("设备连接接口尚未就绪，请稍后重试。");
                payload = _controlApi.ReceiverCommand(command, request);
                message = command == "tablet-request" ? "副屏邀请已发送，正在等待设备接受。" : "副屏设备状态已更新。";
            }
            else if (command is "remote-prepare" or "remote-release")
            {
                if (string.IsNullOrWhiteSpace(request.LeaseId) || string.IsNullOrWhiteSpace(request.ClientId))
                    throw new InvalidOperationException("会话或接收设备标识缺失。");
                if (command == "remote-prepare")
                {
                    _remoteBackendRelease.EnsureCanPrepare(request.LeaseId, request.ClientId);
                    if (!await StopExpiredPrivacyStreamAsync(cancellationToken))
                        throw new InvalidOperationException("正在安全结束上一条隐私保护连接，请稍后重试。");
                    if (PrivacyDisplayBusy())
                    {
                        if (_privacyUsesVirtualOutput && _privacyScreenStop is { IsReady: true, IsStopping: false } && _privacyScreen?.Running == true &&
                            _privacyScreen.SessionId == SessionLauncher.ActiveSession &&
                            _remoteSession.OwnsLease(request.LeaseId, request.ClientId, DateTimeOffset.UtcNow))
                            return new(true, "当前会话的锁屏隐私已准备。");
                        throw new InvalidOperationException("正在使用或恢复本机隐私屏，请稍后重试。");
                    }
                    // The experimental display switch cannot verify coverage on the secure desktop.
                    // Keep desktop privacy on its authenticated ready-heartbeat path.
                    _remoteSession.Prepare(request.LeaseId, request.ClientId, DateTimeOffset.UtcNow);
                    await PrepareEncoderProbeAsync(_remote, request.EncoderProbe, cancellationToken);
                    _remoteController = Controller(request, controllerPrincipal);
                    if (_privacySuppressedLease != request.LeaseId) _privacySuppressedLease = null;
                    _loginInputUsed.RemoveWhere(lease => lease != request.LeaseId);
                }
                else {
                    bool matching=_remoteSession.IsStreaming(request.LeaseId,request.ClientId,DateTimeOffset.UtcNow);
                    bool shouldLock=SessionExitPolicy.ShouldLock(matching,request.ExitReason,_lockOnExitEnabled);
                    if (request.EndBackend == true)
                    {
                        var released = await ReleaseRemoteBackendAsync(request, shouldLock, cancellationToken);
                        shouldLock = released.ShouldLock;
                        payload = JsonSerializer.Serialize(new { leaseId = request.LeaseId, clientId = request.ClientId,
                            completed = !released.Obsolete, obsolete = released.Obsolete,
                            alreadyCompleted = released.AlreadyCompleted }, RuntimeProtocol.JsonOptions);
                        if (released.Obsolete)
                            return new(true, "此旧会话请求已失效，未更改当前串流状态。", PayloadJson: payload);
                        if (released.AlreadyCompleted)
                            return new(true, "此会话的结束已确认。", PayloadJson: payload);
                    }
                    else
                    {
                        // Legacy release and preparation cancellation cannot
                        // erase an ambiguous backend mutation's engine fence.
                        _remoteBackendRelease.EnsureCanPrepareOrRelease();
                        // A cancelled prepare job has no controller or exit reason. It may be
                        // a resume of a previously live stream, not a new unused reservation.
                        if (request.ControllerCredentialId is null && request.ExitReason is null && request.EndBackend is null &&
                            _remoteVideo?.Generation == _remoteSession.Generation &&
                            _remoteSession.OwnsLeaseForCleanup(request.LeaseId, request.ClientId))
                            return new(true, "已取消准备，原串流仍由原设备结束或超时回收。");
                        _remoteSession.End(request.LeaseId,request.ClientId);
                    }
                    await ReconcilePrivacyScreenAsync(cancellationToken);
                    if(shouldLock)await LockDesktopAsync(cancellationToken);
                }
                await ReconcilePrivacyScreenAsync(cancellationToken);
                message = command == "remote-release" ? "会话已停止，电脑保持待机。" : "会话状态已更新。";
                if (request.EndBackend == true)
                {
                    // The caller consumes only the receipt. FREE was already confirmed under this gate.
                    ReconcilePowerAwake();
                    return new(true, message, PayloadJson: payload);
                }
            }
            else if (command is "clipboard-authorize" or "clipboard-claim")
            {
                var job = command == "clipboard-claim" ? _clipboard.Claim(request.RequestId) : null;
                if (command == "clipboard-claim" && job is null) throw new InvalidOperationException("剪贴板请求已结束或超时。");
                var profile = job?.Mode ?? request.Profile;
                var lease = job?.LeaseId ?? request.LeaseId;
                var client = job?.ClientId ?? request.ClientId;
                var now = DateTimeOffset.UtcNow;
                bool allowed = profile == "remote"
                    ? _remoteSession.IsStreaming(lease ?? "", client ?? "", now)
                    : profile == "tablet" && _tabletStreamingSeen && !TabletLeaseExpired(now) &&
                      _tabletLeaseId == lease && _tabletClientId == client && _tabletLeaseId is not null;
                if (!allowed)
                {
                    if (job is not null) _clipboard.Complete(job.Id, false, null, "当前会话已结束，无法访问剪贴板。");
                    throw new InvalidOperationException("当前会话已结束或尚未连接，无法访问剪贴板。");
                }
                message = "会话已核实。";
            }
            else if (command == "tablet-prepare")
            {
                var prepared = await PrepareTabletSessionAsync(request, cancellationToken);
                _tabletController = Controller(request, controllerPrincipal);
                payload = JsonSerializer.Serialize(new { prepared.Mode.Width, prepared.Mode.Height, prepared.Mode.RefreshRate,
                    prepared.Mode.Orientation, prepared.Mode.Degraded, prepared.SupportedModes }, RuntimeProtocol.JsonOptions);
                timings = prepared.TimingsMs;
                _tablet.BeginCapture();
                message = prepared.Mode.Degraded ? "副屏已准备，已选择设备支持的显示模式。" : "副屏已准备，正在等待设备连接。";
            }
            else if (command == "tablet-heartbeat")
            {
                ValidateTabletLease(request);
                if (_tabletEncoderProbeFailed || _tabletTargetVerified == false)
                    throw new InvalidOperationException("副屏采集目标已不可用，请重新准备连接。");
                if (TabletLeaseExpired(DateTimeOffset.UtcNow))
                    throw new InvalidOperationException("副屏连接租约已过期，请重新连接。");
                _tabletHeartbeatExpiresAt = DateTimeOffset.UtcNow + TabletHeartbeatGrace;
                if (controllerPrincipal is not null) _tabletController = Controller(request, controllerPrincipal);
                // The client budgets 1500 ms for a receipt. Two sequential engine probes can consume 1800 ms.
                return new(true, "副屏连接已保持。");
            }
            else if (command == "tablet-release")
            {
                RememberTabletLeaseRelease(request);
                if (_tabletLeaseId is not null)
                {
                    ValidateTabletLease(request);
                    await EndTabletSessionAsync("副屏连接已结束。", cancellationToken, allowWarm: true);
                }
                message = _displayCleanupDone ? "副屏已断开，桌面已回收。" : "副屏已断开，正在回收桌面。";
                // The client only needs a receipt. Probing both engines after detach can exhaust its 8 s budget.
                ReconcilePowerAwake();
                return new(true, message);
            }
            else if (command == "media-identity")
            {
                _ = MediaIdentityPolicy.ParseCertificate(request.Profile, request.ClientCertificate);
                var engine = GetEngine(request.Profile);
                if (engine.Process?.Running != true)
                    throw new MediaIdentityException(409, "请先准备所选串流模式，再检查媒体身份。");
                var result = await _backend.GetMediaIdentityAsync(engine.Profile, request.ClientCertificate,
                    token => CanDeduplicateMediaIdentityAsync(engine, token), requestToken);
                requestToken.ThrowIfCancellationRequested();
                // No unrelated profile probe or lifecycle/state update is needed.
                return new(true, "媒体身份预检已完成。", PayloadJson: JsonSerializer.Serialize(result, RuntimeProtocol.JsonOptions));
            }
            else if (command is "start" or "stop" or "restart" or "pair")
            {
                var engine = GetEngine(request.Profile);
                if (command == "pair")
                {
                    if (engine.Process?.Running != true) throw new InvalidOperationException("请先启动所选模式，再配对设备。");
                    var pairing = controllerPrincipal is { Legacy: false }
                        ? new DeviceMediaPairing(_controlDevices!, _profiles) : null;
                    if (pairing is not null) await pairing.BeginAsync(controllerPrincipal!.Id, engine.Profile, cancellationToken);
                    try
                    {
                        await _backend.PairAsync(engine.Profile, request.Pin, request.Name, cancellationToken);
                        if (pairing is not null) await pairing.CompleteAsync(engine.Profile, cancellationToken);
                    }
                    catch when (pairing is not null)
                    {
                        // Even a lost/cancelled /pin response may have granted media trust.
                        // Stop before editing its store. A persisted fence survives failures.
                        using var cleanup = new CancellationTokenSource(TimeSpan.FromSeconds(15));
                        try
                        {
                            if (engine == _remote) await DisconnectRemoteAsync(cleanup.Token);
                            else await EndTabletSessionAsync("媒体配对未完成，副屏已安全断开。", cleanup.Token, allowWarm: false);
                            if (engine.Process?.Running == true) throw new IOException("串流引擎尚未停止。");
                            await pairing.RecoverAsync(engine.Profile, cleanup.Token);
                        }
                        catch { Log("媒体配对回收尚未完成，已保留恢复记录；再次启动前将重试。"); }
                        throw;
                    }
                    message = "已确认配对，请在安卓设备上等待连接完成。";
                }
                else
                {
                    if (engine == _tablet && command == "stop")
                    {
                        await EndTabletSessionAsync("副屏已停止。", cancellationToken);
                        return new(true, _displayCleanupDone ? "副屏已停止，桌面已回收。" : "副屏已停止，正在回收桌面。",
                            await SnapshotAsync(cancellationToken));
                    }
                    engine.Desired = command != "stop";
                    if (engine == _remote && command is "stop" or "restart") ResetRemoteSession();
                    if (engine == _remote && command is "stop" or "restart") await ReconcilePrivacyScreenAsync(cancellationToken);
                    if (engine == _tablet && engine.Desired)
                    {
                        _displayCleanupDone = false;
                        // Preserve the preparation lease supplied by the new
                        // receiver. Older clients have only the handshake grace
                        // and the existing BUSY/IDLE disconnect check.
                        if (_tabletLeaseId is null && !_tabletStreamingSeen)
                            _tabletPreparationExpiresAt = DateTimeOffset.UtcNow + TabletPreparationGrace;
                    }
                    await SaveDesiredAsync(cancellationToken);
                    if (command is "stop" or "restart") await StopEngineAsync(engine, cancellationToken);
                    if (engine.Desired)
                    {
                        await TryStartEngineAsync(engine, cancellationToken);
                        if (engine.Process?.Running != true) throw new InvalidOperationException(engine.Message);
                        if (command == "start" && engine == _remote) engine.BeginCapture();
                    }
                    message = command == "stop" ? "所选串流模式已停止。" : "串流模式已启动，正在检查就绪状态。";
                }
            }
            else if (command == "power-settings")
            {
                if (!PowerAwakePolicy.IsValid(request.PreventSleepMode))
                    throw new InvalidOperationException("请选择有效的防休眠策略。");
                var previousMode = _preventSleepMode;
                _preventSleepMode = request.PreventSleepMode!;
                try { await SaveDesiredAsync(cancellationToken); }
                catch { _preventSleepMode = previousMode; throw; }
                ReconcilePowerAwake();
                message = "防休眠设置已保存。";
            }
            else if (command == "remote-reconfigure")
            {
                if (request.Profile != "remote" || !_remoteSession.IsStreaming(request.LeaseId ?? "", request.ClientId ?? "", DateTimeOffset.UtcNow))
                    throw new InvalidOperationException("原远控会话已结束，请重新连接。");
                message = "当前设备可以重连调整画面参数。";
            }
            else if(command=="remote-desktop")
            {
                if(request.Profile != "remote" || !_remoteSession.IsStreaming(request.LeaseId??"",request.ClientId??"",DateTimeOffset.UtcNow))
                    throw new InvalidOperationException("当前远控会话已结束。");
                if(request.ClipboardAction=="configure") {
                    message="隐私屏、退出锁屏和自动填密已改为由电脑设置统一管理。";
                } else if(request.ClipboardAction=="lock") {
                    await LockDesktopAsync(cancellationToken);message="已请求锁定电脑。";
                } else if(request.ClipboardAction is "status" or "login-fill") {
                    bool fill=request.ClipboardAction=="login-fill";
                    if(request.LoginSecret is not null || request.LoginSubmit == true)
                        throw new InvalidOperationException("密码只能在电脑本机配置；不接收控制端保存的密码。");
                    var observed = await ReadHostDesktopAsync(request.LeaseId!, request.ClientId!, fill, cancellationToken);
                    var login = observed.Login;
                    payload=JsonSerializer.Serialize(new {desktop=_desktopInputState,login,
                        lockOnExit=_lockOnExitEnabled,policy=HostPolicy()},RuntimeProtocol.JsonOptions);
                    var detail = !fill ? "桌面输入状态已读取。" : login.State switch
                    {
                        "not-configured" => "未填写凭据：请在电脑上保存 Windows 密码或 PIN。",
                        "disabled-on-host" => "未填写凭据：电脑未开启自动填写。",
                        _ => login.Filled ? "凭据已填写，请确认电脑登录结果。" : "未填写凭据；请点选 Windows 登录输入框，或改为手动输入。"
                    };
                    return new(true, detail, PayloadJson: payload);
                } else message=_lockOnExitEnabled?"退出锁屏已开启":"退出锁屏已关闭";
            }
            else if (command is "remote-privacy" or "remote-privacy-recover")
            {
                if (request.Profile != "remote" || !_remoteSession.IsStreaming(request.LeaseId ?? "", request.ClientId ?? "", DateTimeOffset.UtcNow))
                    throw new InvalidOperationException("请先连接主屏远控，再调整隐私保护。");
                if (command == "remote-privacy-recover")
                {
                    var wasVirtual = _privacyUsesVirtualOutput;
                    _privacySuppressedLease = request.LeaseId;
                    await ReconcilePrivacyScreenAsync(cancellationToken);
                    if (wasVirtual)
                        return new(true, ReadPrivacyCoverageMessage(), await SnapshotAsync(cancellationToken));
                }
                else if (request.PrivacyEnabled is not null)
                    throw new InvalidOperationException("隐私屏策略只能在电脑设置中修改。");
                message = command == "remote-privacy-recover" ? "本次远控已恢复本机屏幕；电脑隐私策略未更改。" : ReadPrivacyCoverageMessage();
            }
            else if (command == "privacy-set")
            {
                if (request.PrivacyEnabled is not bool enabled)
                    throw new InvalidOperationException("隐私保护设置无效。");
                _privacyScreenEnabled = enabled;
                _privacySuppressedLease = null;
                _privacyScreenFailures = 0;
                _privacyScreenRetryAt = default;
                await SaveDesiredAsync(cancellationToken);
                await ReconcilePrivacyScreenAsync(cancellationToken);
                message = enabled
                    ? ReadPrivacyCoverageMessage()
                    : "远控隐私保护已关闭。";
            }
            else if (command == "privacy-recover")
            {
                _privacyScreenEnabled = false;
                _privacyScreenFailures = 0;
                _privacyScreenRetryAt = default;
                await StopPrivacyScreenAsync(cancellationToken);
                await SaveDesiredAsync(cancellationToken);
                if (_privacyUsesVirtualOutput) return new(true, ReadPrivacyCoverageMessage(), await SnapshotAsync(cancellationToken));
                _privacyScreenMessage = "本机屏幕已恢复，远控隐私保护已关闭";
                message = "本机屏幕已恢复，远控隐私保护已关闭。";
            }
            else if (command is "tablet-configure" or "configure")
            {
                var current = await GetEngineStatusAsync(_tablet, cancellationToken);
                if (current.Streaming) throw new InvalidOperationException("副屏正在串流，请先在安卓端退出会话，再更改显示配置。");
                await StopEngineAsync(_tablet, cancellationToken);
                await _profiles.ConfigureTabletAsync(request.Orientation, request.AutoOrientation, request.DisplayOutput, cancellationToken,
                    request.Width, request.Height, request.RefreshRate);
                ClearTabletDisplay();
                if (_tablet.Desired) await TryStartEngineAsync(_tablet, cancellationToken);
                message = "副屏配置已保存。";
            }
            else if (command == "stop-all")
            {
                _assistance?.End("services-stopped");
                await ReconcileAssistanceAsync(cancellationToken);
                _remote.Desired = false;
                ResetRemoteSession();
                await ReconcilePrivacyScreenAsync(cancellationToken);
                await EndTabletSessionAsync("远程服务已停止。", cancellationToken);
                await SaveDesiredAsync(cancellationToken);
                await StopEngineAsync(_remote, cancellationToken);
                await _networkGate.WaitAsync(cancellationToken);
                try { _networkDesired = false; await SaveDesiredAsync(cancellationToken); await StopNetworkProcessAsync(cancellationToken); }
                finally { PublishNetworkStatus(); _networkGate.Release(); }
                message = "远程服务已停止，后台管理仍在运行。";
            }
            else if (command == "repair")
            {
                foreach (var engine in new[] { _remote, _tablet })
                {
                    if ((await GetEngineStatusAsync(engine, cancellationToken)).Streaming)
                        throw new InvalidOperationException("请先结束正在进行的串流，再修复组件。");
                }
                foreach (var engine in new[] { _remote, _tablet })
                {
                    await StopEngineAsync(engine, cancellationToken);
                    await _profiles.EnsureAsync(engine.Profile, cancellationToken);
                    engine.Failures = 0;
                    if (engine.Desired) await TryStartEngineAsync(engine, cancellationToken);
                }
                message = "配置已检查并按当前设置重新启动。";
            }
            else if (command == "network-provider")
            {
                if (!await _networkGate.WaitAsync(0, requestToken))
                    return new(false, "组网操作正在进行，请稍后重试。", ErrorStatus: 409);
                try
                {
                        if (_remoteSession.HasLease(DateTimeOffset.UtcNow) || _tabletLeaseId is not null ||
                            _files?.Snapshot().Items.Any(item => item.State is not ("completed" or "failed" or "cancelled")) == true)
                            return new(false, "请先结束串流和未完成的文件任务，再切换通道。", ErrorStatus: 409);
                        var selected = new TransportSettings(request.Provider ?? "", request.ServerUrl ?? "", request.ManualAddresses ?? "").Validate();
                        if (_network is { Running: true } ownedNetwork)
                        {
                            // A Windows background profile with no user SID cannot accept a user-scoped pause.
                            // Local transports only need our private network process to be stopped.
                            if (!selected.Transport.UsesAccount && await _networkClient.HasUnassignedProfileAsync(requestToken))
                            {
                                await _networkClient.RequireBackgroundDisconnectAllowedAsync(requestToken);
                                requestToken.ThrowIfCancellationRequested();
                                await TerminateOwnedNetworkAsync(ownedNetwork);
                                await ReleaseNetworkAsync(ownedNetwork);
                            }
                            else
                                await _networkClient.ConfigureAsync(selected, requestToken,
                                    detail => Log($"network-provider target={selected.Provider} {detail}"));
                        }
                        _networkDesired = false;
                        await SaveDesiredAsync(requestToken);
                        requestToken.ThrowIfCancellationRequested();
                        _transportSettings.Save(selected);
                        payload = JsonSerializer.Serialize(selected, RuntimeProtocol.JsonOptions);
                        message = "已保存连接通道；异地连接已暂停，账号与电脑绑定保留。选择异地通道后可启用并登录。";
                        return new(true, message, PayloadJson: payload);
                }
                finally { PublishNetworkStatus(); _networkGate.Release(); }
            }
            else throw new ArgumentException("无法识别此操作，请更新InPalm。");
            if (command is "clipboard-authorize" or "clipboard-claim") return new(true, message);
            return new(true, message, await SnapshotAsync(cancellationToken), payload, TimingsMs: timings);
        }
        catch (OperationCanceledException) when (providerChange && !cancellationToken.IsCancellationRequested)
        {
            return new(false, "通道应用超时，请重新读取设置后重试；连接可能已暂停。", ErrorStatus: 504);
        }
        catch (OperationCanceledException) when (mediaIdentity && !cancellationToken.IsCancellationRequested)
        {
            // The backend may already have sent an exact-UUID deletion. Recheck on retry.
            return new(false, "媒体身份预检超时，请重新核验；重复记录可能已部分清理。", ErrorStatus: 504);
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            if (ex is BackendReleaseException releaseError)
                return new(false, releaseError.Message, ErrorStatus: releaseError.Status);
            if (string.Equals(request.Command, "media-identity", StringComparison.OrdinalIgnoreCase))
                // Do not log certificate material, upstream bodies, credentials or filesystem paths.
                return new(false, ex is MediaIdentityException identityError ? identityError.Message : "媒体身份预检未完成，请检查所选模式和公开证书后重试。",
                    ErrorStatus: ex is MediaIdentityException mediaError ? mediaError.Status : ex is ArgumentException ? 400 : 503);
            if (request.Command is "clipboard-authorize" or "clipboard-claim") return new(false, ex.Message);
            if (request.Command?.StartsWith("host-policy-", StringComparison.Ordinal) == true)
                return new(false, "电脑设置未能保存，请重新读取后重试；密码不会返回或写入日志。");
            if (request.Command is "remote-privacy" or "remote-privacy-recover" or "remote-reconfigure" or "remote-desktop") return new(false, ex.Message, ErrorStatus: 409);
            Log($"操作 {request.Command} 失败：{ex.Message}");
            if (networkCommand == "tablet-release") ReconcilePowerAwake();
            if (networkCommand is "tablet-heartbeat" or "tablet-release") return new(false, ex.Message);
            return new(false, ex.Message, await SnapshotAsync(cancellationToken));
        }
        finally { _gate.Release(); }
    }

    private static async Task<string> ReadBoundedLineAsync(StreamReader reader, int limit, CancellationToken cancellationToken)
    {
        var text = new StringBuilder();
        var buffer = new char[8192];
        while (true)
        {
            var count = await reader.ReadAsync(buffer.AsMemory(), cancellationToken);
            if (count == 0) return text.ToString();
            var newline = Array.IndexOf(buffer, '\n', 0, count);
            var length = newline >= 0 ? newline : count;
            if (text.Length + length > limit) throw new IOException("操作请求过长。");
            text.Append(buffer, 0, length);
            if (newline >= 0) return text.ToString().TrimEnd('\r');
        }
    }
}
