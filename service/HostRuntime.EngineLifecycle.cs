using System.Diagnostics;
using System.Net.Http;
using System.Xml.Linq;
using StreamHub.Host.Runtime;

namespace StreamHub.Service;

internal sealed partial class HostRuntime
{
    private async Task SuperviseAsync(CancellationToken cancellationToken)
    {
        while (!cancellationToken.IsCancellationRequested)
        {
            await _gate.WaitAsync(cancellationToken);
            try
            {
                await StopExpiredPrivacyStreamAsync(cancellationToken);
                await EnsureControlApiAsync(cancellationToken);
                try { await ReconcileDeviceGrantsAsync(cancellationToken); }
                catch (Exception ex) when (ex is not OperationCanceledException)
                { Log("设备媒体撤权尚未完成，将自动重试；相关引擎启动前仍会核对授权。"); }
                var now = DateTimeOffset.UtcNow;
                if (_tablet.Desired && TabletLeaseExpired(now))
                    await EndTabletSessionAsync("副屏连接已超时，已回收桌面。", cancellationToken);
                foreach (var engine in new[] { _remote, _tablet })
                {
                    ObserveExitedEngine(engine);
                    if (engine == _remote) _remoteBackendRelease.ObserveEngineExit();
                    if (!engine.Desired && engine.Process?.Running == true &&
                        (engine != _tablet || !TabletWarmActive(now)) && (engine != _remote || !_privacyUsesVirtualOutput))
                        await StopEngineAsync(engine, cancellationToken);
                    if (engine.Process?.Running == true && now - engine.ProcessStartedAt >= TimeSpan.FromSeconds(30))
                        engine.Failures = 0;
                    if (engine.Process?.Running == true && !_interactive && engine.Process.SessionId != SessionLauncher.ActiveSession)
                    {
                        if (engine == _tablet)
                            await EndTabletSessionAsync("电脑登录会话已切换，请重新连接副屏。", cancellationToken);
                        else await StopEngineAsync(engine, cancellationToken);
                    }
                    if (engine == _tablet && _tabletStreamingSeen && engine.Process?.Running != true)
                        await EndTabletSessionAsync("副屏引擎已退出，已回收桌面。", cancellationToken);
                    if (engine.Desired && engine.Process?.Running != true && now >= engine.RetryAt)
                        await TryStartEngineAsync(engine, cancellationToken);
                }
                await ReconcileAssistanceAsync(cancellationToken);
                if (!AssistanceReserved && now >= _remoteHealthNextCheck)
                {
                    _remoteHealthNextCheck = now.AddSeconds(5);
                    var running = _remote.Process?.Running == true;
                    var healthy = running && (await GetEngineStatusAsync(_remote, cancellationToken)).Healthy;
                    if (healthy) _remoteWarmupFailures = 0;
                    if (_remoteWarmup.ShouldRestart(now, _remote.ProcessStartedAt, _remote.Desired, running,
                        healthy, _remoteSession.HasLease(now) || _remoteBackendRelease.Pending))
                    {
                        Log("主屏引擎持续不健康且没有活动会话，正在恢复。");
                        await StopEngineAsync(_remote, cancellationToken);
                        _remoteWarmupFailures = Math.Min(_remoteWarmupFailures + 1, 5);
                        _remote.RetryAt = DateTimeOffset.UtcNow.AddSeconds(Math.Min(30, Math.Pow(2, _remoteWarmupFailures)));
                        _remote.Message = "主屏引擎无响应，正在恢复";
                    }
                }
                var tabletStatus = await GetEngineStatusAsync(_tablet, cancellationToken);
                if (_tablet.Desired && tabletStatus.Healthy && tabletStatus.Streaming)
                {
                    if (!_tabletStreamingSeen)
                        _tabletHeartbeatExpiresAt = DateTimeOffset.UtcNow + TabletHeartbeatGrace;
                    _tabletStreamingSeen = true;
                    _tabletStreamLostAt = default;
                }
                else if (_tablet.Desired && tabletStatus.Healthy && !tabletStatus.Streaming && _tabletStreamingSeen)
                {
                    if (_tabletStreamLostAt == default) _tabletStreamLostAt = now;
                    // A rotation reconnect intentionally creates this BUSY to
                    // READY transition. Give it time to prepare the new mode
                    // while the Android lease heartbeat remains valid.
                    // A rotation can leave Sunshine READY briefly while the
                    // Android activity is recreated. Keep the display lease
                    // alive as long as its heartbeat is still valid; only a
                    // genuinely expired lease may trigger cleanup here.
                    if (now - _tabletStreamLostAt >= TimeSpan.FromSeconds(15) && TabletLeaseExpired(now))
                        await EndTabletSessionAsync("副屏连接已结束，已回收桌面。", cancellationToken);
                }
                await ReconcilePrivacyScreenAsync(cancellationToken);
                // Retry a failed detach even after stop/release has completed.
                // The helper only removes this product's MTT display path.
                // A successful detach is an observation, not a permanent state.
                // Windows/device recovery can reattach a saved MTT path later.
                // Reconcile idle desktops periodically through the same strictly
                // scoped helper, including after startup, resume and logon changes.
                if (!_tablet.Desired && !PrivacyDisplayBusy() && DateTimeOffset.UtcNow >= _displayCleanupRetryAt)
                    await TryCleanupDisplayAsync(cancellationToken);

                ReconcilePowerAwake();
                ReconcileSessionNotice();

            }
            finally { _gate.Release(); }
            await Task.Delay(TimeSpan.FromSeconds(1), cancellationToken);
        }
    }

    private async Task PrepareEncoderProbeAsync(Engine engine, string? hint, CancellationToken token)
    {
        if (engine == _remote) _remoteBackendRelease.EnsureCanPrepareOrRelease();
        string requested = EncoderProbePlan.Validate(hint);
        string current = await _profiles.ReadEncoderProbeAsync(engine.Profile, token);
        // Preserve a compatible on-disk plan even after an engine restart. A
        // narrower receiver hint must not rewrite the cache identity needlessly.
        if (EncoderProbePlan.Covers(current, requested)) return;
        if (engine.Process?.Running == true)
        {
            var state = await GetEngineStatusAsync(engine, token);
            if (state.Streaming || state.BackendBusy)
                throw new InvalidOperationException("串流尚未结束，未更改编码设置，请稍后重新连接。");
            await StopEngineAsync(engine, token);
            if (engine.Process?.Running == true) throw new InvalidOperationException("编码引擎仍在退出，请稍后重试。");
        }
        await _profiles.ConfigureEncoderProbeAsync(engine.Profile, requested, token);
    }

    private async Task TryStartEngineAsync(Engine engine, CancellationToken cancellationToken,
        IDictionary<string, long>? timings = null)
    {
        if (AssistanceReserved) return;
        if (engine.Process?.Running == true) return;
        if (PrivacyDisplayBusy()) return;
        ObserveExitedEngine(engine);
        engine.Process?.Dispose();
        engine.Process = null;
        engine.ReadinessWatch = null;
        try
        {
            engine.Message = "正在初始化内置串流配置";
            Log($"{engine.Profile} 引擎正在初始化。");
            await _profiles.EnsureAsync(engine.Profile, cancellationToken);
            _controlDevices ??= ControlDeviceStore.Open(_data);
            await new DeviceMediaPairing(_controlDevices, _profiles).RecoverAsync(engine.Profile, cancellationToken);
            await _profiles.RemoveMediaTrustAsync(engine.Profile, _controlDevices.BlockedMedia(engine.Profile), cancellationToken);
            if (engine.Profile == "tablet" && !_profiles.HasTabletOutput())
            {
                var output = DetectTabletOutput();
                if (output is null) throw new InvalidOperationException("尚未检测到唯一的虚拟副屏。请确认显示驱动已安装，并先启动远程主屏完成硬件检测。");
                await _profiles.ConfigureTabletAsync(null, null, output, cancellationToken);
            }
            var executable = _profiles.ExecutableFor(engine.Profile);
            await _profiles.PrepareEncoderCacheAsync(engine.Profile, cancellationToken);
            var processWatch = Stopwatch.StartNew();
            engine.Process = SessionLauncher.Start(executable, new[] { _profiles.ConfigFor(engine.Profile) },
                Path.GetDirectoryName(executable)!, _interactive);
            if (timings is not null) timings["engine-start"] = processWatch.ElapsedMilliseconds;
            engine.ProcessStartedAt = DateTimeOffset.UtcNow;
            engine.ReadinessWatch = Stopwatch.StartNew();
            engine.Message = "串流引擎正在准备";
            Log($"{engine.Profile} 引擎已启动，进程 {engine.Process.Process.Id}。");
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            engine.Failures++;
            engine.RetryAt = DateTimeOffset.UtcNow.AddSeconds(Math.Min(30, Math.Pow(2, Math.Min(engine.Failures, 5))));
            engine.Message = ex.Message;
            Log($"{engine.Profile} 引擎启动失败：{ex.Message}");
        }
    }

    private void ObserveExitedEngine(Engine engine)
    {
        var owned = engine.Process;
        if (owned is null || owned.Running) return;
        engine.Process = null;
        engine.ReadinessWatch = null;
        var exitDescription = "无法读取";
        var processId = "未知";
        try
        {
            processId = owned.Process.Id.ToString();
            var exitCode = owned.ExitCode;
            exitDescription = $"{exitCode} / 0x{unchecked((uint)exitCode):X8}";
        }
        catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
        { exitDescription = "无法读取：" + ex.Message; }
        finally { owned.Dispose(); }
        engine.Failures++;
        var retrySeconds = Math.Min(30, Math.Pow(2, Math.Min(engine.Failures, 5)));
        engine.RetryAt = DateTimeOffset.UtcNow.AddSeconds(retrySeconds);
        engine.Message = $"串流引擎意外退出（{exitDescription}），{retrySeconds:0} 秒后重试";
        Log($"{engine.Profile} 引擎意外退出，进程 {processId}，退出码 {exitDescription}，{retrySeconds:0} 秒后重试。");
    }

    private async Task StopEngineAsync(Engine engine, CancellationToken cancellationToken)
    {
        if (engine == _tablet) _tabletWarmExpiresAt = default;
        var owned = engine.Process;
        var readinessWatch = engine.ReadinessWatch;
        engine.Process = null;
        engine.ReadinessWatch = null;
        if (owned is null) return;
        try
        {
            if (owned.Running)
            {
                var executable = Environment.ProcessPath;
                if (File.Exists(executable))
                {
                    using var signal = SessionLauncher.Start(executable, new[] { "--signal", owned.Process.Id.ToString() }, _root, _interactive);
                    using var signalTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(2));
                    try { await signal.Process.WaitForExitAsync(signalTimeout.Token); } catch (OperationCanceledException) { }
                    Log($"{engine.Profile} 引擎停止信号，进程 {owned.Process.Id}，" +
                        (signal.Running ? "信号助手超时。" : signal.ExitCode == 0 ? "Ctrl+C 已发送。" : "未能发送 Ctrl+C。"));
                    using var grace = new CancellationTokenSource(TimeSpan.FromSeconds(5));
                    try { await owned.Process.WaitForExitAsync(grace.Token); } catch (OperationCanceledException) { }
                }
                if (owned.Running)
                {
                    Log($"{engine.Profile} 引擎未在宽限期退出，强制结束进程 {owned.Process.Id}。");
                    owned.Process.Kill(entireProcessTree: true);
                    // Sunshine can restore its previous display state while
                    // exiting. Wait until it is actually gone before detaching
                    // MTT, otherwise that late restoration can attach it again.
                    using var killed = new CancellationTokenSource(TimeSpan.FromSeconds(3));
                    try { await owned.Process.WaitForExitAsync(killed.Token); }
                    catch (OperationCanceledException) { Log($"{engine.Profile} 引擎结束仍在等待，副屏清理将由监督任务继续检查。"); }
                }
                else Log($"{engine.Profile} 引擎已优雅退出，进程 {owned.Process.Id}。");
            }
        }
        catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
        { Log($"{engine.Profile} 引擎停止提示：{ex.Message}"); }
        finally
        {
            if (owned.Running)
            {
                // Retain ownership so a failed/slow termination remains visible
                // and can be retried. Do not declare a cleaned display while an
                // old engine could still restore its topology on exit.
                engine.Process = owned;
                engine.ReadinessWatch = readinessWatch;
                engine.Message = "正在停止串流引擎";
            }
            else
            {
                if (engine == _remote) _remoteBackendRelease?.ObserveEngineExit();
                owned.Dispose(); engine.Message = "已停止";
            }
        }
    }

    private async Task<EngineStatus> GetEngineStatusAsync(Engine engine, CancellationToken cancellationToken)
    {
        var owned = engine.Process;
        var running = owned?.Running == true;
        var healthy = false;
        var streaming = false;
        var busy = false;
        var encoderCacheState = "unknown";
        if (running)
        {
            try
            {
                var xml = await _probe.GetStringAsync($"http://127.0.0.1:{ProfileStore.Port(engine.Profile)}/serverinfo", cancellationToken);
                var document = XDocument.Parse(xml);
                healthy = document.Root?.Attribute("status_code")?.Value == "200";
                var cacheState = document.Root?.Element("streamhub_probe_cache")?.Value;
                if (cacheState is "ready" or "disabled" or "not-applicable" or "unavailable")
                    encoderCacheState = cacheState;
                var readinessWatch = engine.ReadinessWatch;
                if (healthy && readinessWatch is not null && ReferenceEquals(owned, engine.Process) &&
                    ReferenceEquals(Interlocked.CompareExchange(ref engine.ReadinessWatch, null, readinessWatch), readinessWatch))
                    Log($"{engine.Profile} 引擎首次检测到就绪，进程 {owned!.Process.Id}，启动后 {readinessWatch.ElapsedMilliseconds} 毫秒（检测时间）。");
                busy = document.Descendants("state").Any(x => x.Value.Contains("BUSY", StringComparison.OrdinalIgnoreCase));
                var now = DateTimeOffset.UtcNow;
                streaming = healthy && busy && (engine == _remote ? _remoteSession.IsStreaming(now)
                    : _tabletLeaseId is not null && now < _tabletHeartbeatExpiresAt);
            }
            catch (Exception ex) when (ex is HttpRequestException or TaskCanceledException or System.Xml.XmlException) { }
        }
        var cleanupPending = engine == _tablet && !engine.Desired && !_displayCleanupDone;
        var releasePending = engine == _remote && _remoteBackendRelease.Pending;
        return new(engine.Profile, running, engine.Desired, running ? engine.Process!.Process.Id : null, ProfileStore.Port(engine.Profile),
            healthy, releasePending ? "正在确认远控已结束，暂不接受新连接" : cleanupPending ? "副屏桌面尚未回收，正在重试" : TabletWarmActive(DateTimeOffset.UtcNow) && engine == _tablet
                ? "已停止，可快速重连" : healthy ? streaming ? "正在串流" : "已就绪，等待设备连接" : engine.Message, streaming,
            SessionVerified: true, BackendBusy: busy, DesktopCleanupPending: cleanupPending, BackendReleasePending: releasePending,
            EncoderCacheState: encoderCacheState);
    }
}
