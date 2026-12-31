using System.Diagnostics;
using System.Text.RegularExpressions;
using StreamHub.Host.Display;
using StreamHub.Host.Runtime;

namespace StreamHub.Service;

internal sealed partial class HostRuntime
{
    // Keep topology changes and new sessions behind the display helper. Queries and
    // remote release still take the gate, but cannot wait out a 25s display timeout.
    private async Task EnterRuntimeAsync(CancellationToken token)
    {
        while (true)
        {
            await _gate.WaitAsync(token);
            if (_displayWait is not { } pending) return;
            _gate.Release();
            await pending.Task.WaitAsync(token);
        }
    }

    private async Task WaitForDisplayAsync(Task operation)
    {
        if (operation.IsCompleted) { await operation; return; }
        var pending = _displayWait = new(TaskCreationOptions.RunContinuationsAsynchronously);
        _gate.Release();
        try { await operation; }
        finally
        {
            await _gate.WaitAsync(CancellationToken.None);
            _displayWait = null;
            pending.SetResult();
        }
    }

    private void ClearTabletDisplay()
    {
        _tabletDisplay = null;
        _tabletRequestedMode = null;
    }

    private async Task<TabletPreparationResult> PrepareTabletSessionAsync(RuntimeRequest request, CancellationToken cancellationToken)
    {
        if (request.LeaseId is null || !Regex.IsMatch(request.LeaseId, "^[A-Za-z0-9_-]{8,128}$"))
            throw new InvalidOperationException("副屏连接标识无效，请更新安卓端后重试。");
        if (request.ClientId is { Length: > 128 } || request.ClientId?.Any(char.IsControl) == true)
            throw new InvalidOperationException("副屏设备标识无效。");
        if (request.Width is not (>= 320 and <= 7680) || request.Height is not (>= 320 and <= 7680) ||
            request.RefreshRate is not (>= 24 and <= 240) || request.Orientation is not (0 or 90 or 180 or 270))
            throw new InvalidOperationException("副屏分辨率、刷新率或方向无效，请重新选择显示设置。");
        var timings = new Dictionary<string, long>();
        static void AddTiming(Dictionary<string, long> target, string key, long milliseconds)
        {
            target[key] = target.GetValueOrDefault(key) + Math.Max(0, milliseconds);
        }
        async Task StopTabletEngineWithTimingAsync()
        {
            var watch = Stopwatch.StartNew();
            await StopEngineAsync(_tablet, cancellationToken);
            AddTiming(timings, "stop-engine", watch.ElapsedMilliseconds);
        }
        void RejectReleasedLease()
        {
            if (_releasedTabletLeases.ContainsKey((request.ClientId, request.LeaseId)))
                throw new InvalidOperationException("本次副屏连接已取消，请重新发起连接。");
        }
        PruneReleasedTabletLeases();
        RejectReleasedLease();

        var now = DateTimeOffset.UtcNow;
        if (_tablet.Desired && TabletLeaseExpired(now))
        {
            await EndTabletSessionAsync("上次副屏连接已超时。", cancellationToken);
            // This prepare may itself be a late rotation of the lease just retired.
            RejectReleasedLease();
        }
        if (_retiringDisplayHelper is not null)
            throw new InvalidOperationException("上次副屏显示操作仍在退出，正在等待回收桌面。");
        var current = await GetEngineStatusAsync(_tablet, cancellationToken);
        var warmReconnect = TabletWarmActive(DateTimeOffset.UtcNow) && _displayCleanupDone &&
            current.Healthy && !current.BackendBusy;
        if (_tabletWarmExpiresAt != default && !warmReconnect)
        {
            await StopTabletEngineWithTimingAsync();
            ClearTabletDisplay();
            current = await GetEngineStatusAsync(_tablet, cancellationToken);
        }
        // Rotation reconnects reuse the authenticated lease while Sunshine can
        // still report BUSY for the old video socket. Treat that short overlap
        // as the same session so the dynamic display path can run immediately;
        // a different lease must still be rejected as a concurrent session.
        var reusingLease = _tabletLeaseId is not null &&
            _tabletLeaseId == request.LeaseId && _tabletClientId == request.ClientId;
        if (current.Streaming && !reusingLease)
            throw new InvalidOperationException("副屏正在使用，请先断开当前会话。");
        if (_tabletLeaseId is not null && !reusingLease)
            throw new InvalidOperationException("已有设备正在连接副屏，请取消或等待本次连接结束。");

        if (!reusingLease) await PrepareEncoderProbeAsync(_tablet, request.EncoderProbe, cancellationToken);

        var requested = new TabletDisplayMode(request.Width.Value, request.Height.Value,
            request.RefreshRate.Value, request.Orientation.Value);
        // An idempotent prepare reuses the selected fallback too; comparing only
        // the effective mode would restart an unchanged degraded connection.
        // During a rotation Android closes the old video socket before the
        // replacement activity asks for prepare again.  Sunshine can briefly
        // stop answering /serverinfo in that gap even though its process and
        // the virtual display are still alive.  Reusing the exact lease must
        // therefore prefer the hot display update; requiring a fresh healthy
        // probe here turns every rotation into a cold engine restart.
        // Never reuse a cached capture target when cleanup saw a clone. Recheck it in the console helper.
        var healthyEngine = !current.TabletDisplayCloned && _tabletDisplay is not null && _tablet.Process?.Running == true && !current.TabletCaptureUnavailable &&
            (current.Healthy || reusingLease);
        // A normal exit detached the display even while the encoder stayed warm.
        // Always re-apply and verify the negotiated mode before reusing it.
        var reuse = healthyEngine && _tabletRequestedMode == requested && !warmReconnect &&
            _tabletDisplay!.Output == _tabletEngineOutput;
        void CheckRequestedOutput(Guid output)
        {
            if (request.DisplayOutput is { } supplied && !string.Equals(supplied, output.ToString("B"), StringComparison.OrdinalIgnoreCase))
                throw new InvalidOperationException("指定的采集目标与当前虚拟副屏不一致。");
        }
        if (reuse) CheckRequestedOutput(_tabletEngineOutput);
        // A direction change used to stop Sunshine, detach the virtual display,
        // and start the engine again.  That path can spend more than a minute
        // waiting for the encoder and health endpoint.  The display helper can
        // apply a new negotiated mode in the active console session while the
        // engine is idle, so keep the healthy process and only update its
        // capture profile.  If the helper cannot apply the change, fall back to
        // the old full restart path below.
        var hotReconfigure = healthyEngine && !reuse;
        _tabletWarmExpiresAt = default;
        _tabletLeaseId = request.LeaseId;
        _tabletClientId = request.ClientId;
        _tabletStreamingSeen = false;
        _tabletPreparationExpiresAt = now + TabletPreparationGrace;
        _tabletHeartbeatExpiresAt = now + TabletHeartbeatGrace;
        _displayCleanupDone = false;
        try
        {
            if (!reuse)
            {
                var displayWatch = new Stopwatch();
                async Task<TabletDisplayNegotiation> ConfigureModeAsync()
                {
                    displayWatch.Start();
                    var configuration = _configureTabletMode(
                        new TabletDisplayRequest(requested.Width, requested.Height, requested.RefreshRate, requested.Orientation), cancellationToken);
                    await WaitForDisplayAsync(configuration);
                    if (_retiringDisplayHelper is not null)
                        throw new InvalidOperationException("副屏配置助手仍在退出，正在等待回收桌面。");
                    return await configuration;
                }
                TabletDisplayNegotiation? negotiation = null;
                for (var attempt = 1; hotReconfigure && attempt <= 3; attempt++)
                {
                    try
                    {
                        _tablet.Message = "正在切换副屏显示模式";
                        negotiation = await ConfigureModeAsync();
                        break;
                    }
                    // A lost reply or timeout leaves the topology unknown. Never replay that change.
                    catch (TabletDisplayRejectedException ex) when (_retiringDisplayHelper is null)
                    {
                        if (attempt == 3)
                        {
                            Log("副屏显示模式热切换重试失败，回退到完整重启：" + ex.Message);
                            break;
                        }
                        Log($"副屏显示模式热切换第 {attempt} 次失败，正在短暂重试：{ex.Message}");
                        await Task.Delay(TimeSpan.FromMilliseconds(500), cancellationToken);
                    }
                }
                var reusedEngine = negotiation is not null;
                if (negotiation is null)
                {
                    // Keep rejected attempts and backoff in display time, but count engine shutdown separately.
                    displayWatch.Stop();
                    await StopTabletEngineWithTimingAsync();
                    if (_tablet.Process?.Running == true)
                        throw new InvalidOperationException("副屏引擎仍在退出，请稍后重新连接。");
                    _tablet.Message = "正在准备副屏显示模式";
                    negotiation = await ConfigureModeAsync();
                }
                AddTiming(timings, "virtual-screen", displayWatch.ElapsedMilliseconds);
                CheckRequestedOutput(negotiation.Output);
                // The encoder reads output_name only at startup. Never replay a successful display change.
                if (reusedEngine && _tabletEngineOutput != negotiation.Output)
                {
                    await StopTabletEngineWithTimingAsync();
                    if (_tablet.Process?.Running == true)
                        throw new InvalidOperationException("旧副屏引擎仍在退出，请稍后重新连接。");
                    reusedEngine = false;
                    Log("副屏采集目标已更换，已停用旧引擎，保留协商后的显示模式。");
                }
                var outputWatch = Stopwatch.StartNew();
                var mode = negotiation.Mode;
                await _profiles.ConfigureTabletAsync(mode.Orientation, request.AutoOrientation, negotiation.Output.ToString("B"),
                    cancellationToken, mode.Width, mode.Height, mode.RefreshRate);
                _tabletDisplay = negotiation;
                _tabletRequestedMode = requested;
                AddTiming(timings, "virtual-output", outputWatch.ElapsedMilliseconds);
                if (reusedEngine)
                    Log(warmReconnect ? "副屏在20秒保留期内重新连接，显示模式已重新配置，复用现有引擎。"
                        : $"副屏复用现有引擎，仅更新显示模式（{requested.Orientation}°）。");
            }
            _tablet.Desired = true;
            _tabletTargetVerified = null;
            _tabletTargetVerifyAfter = default;
            await SaveDesiredAsync(cancellationToken);
            await TryStartEngineAsync(_tablet, cancellationToken, timings);
            if (_tablet.Process?.Running != true) throw new InvalidOperationException(_tablet.Message);
            if (!healthyEngine && !cancellationToken.IsCancellationRequested)
                _tabletVerifier.Prestart(_tabletEngineOutput);
            // Display configuration and an encoder start may take several
            // seconds. The receiver gets the full grace period after this work.
            _tabletPreparationExpiresAt = DateTimeOffset.UtcNow + TabletPreparationGrace;
            return new TabletPreparationResult(_tabletDisplay!.Mode, timings, _tabletDisplay.SupportedModes);
        }
        catch
        {
            // API cancellation and helper errors must not leave a display path
            // attached. Cleanup has its own bounded token and is retried later.
            using var cleanup = new CancellationTokenSource(TimeSpan.FromSeconds(35));
            try { await EndTabletSessionAsync("副屏准备未完成，正在回收桌面。", cleanup.Token); }
            catch (Exception ex) { Log("副屏准备失败后的清理将继续重试：" + ex.Message); }
            throw;
        }
    }

    private bool TabletLeaseExpired(DateTimeOffset now) => _tabletStreamingSeen
        ? _tabletLeaseId is not null && now >= _tabletHeartbeatExpiresAt
        : _tabletPreparationExpiresAt != default && now >= _tabletPreparationExpiresAt;

    private void ValidateTabletLease(RuntimeRequest request)
    {
        if (_tabletLeaseId is null || !string.Equals(_tabletLeaseId, request.LeaseId, StringComparison.Ordinal) ||
            !string.Equals(_tabletClientId, request.ClientId, StringComparison.Ordinal))
            throw new InvalidOperationException("副屏连接标识已失效，请重新连接。");
    }

    private void PruneReleasedTabletLeases()
    {
        var now = DateTimeOffset.UtcNow;
        foreach (var key in _releasedTabletLeases.Where(x => x.Value <= now).Select(x => x.Key).ToArray())
            _releasedTabletLeases.Remove(key);
    }

    private void RememberTabletLeaseRelease(RuntimeRequest request)
    {
        // Cancellation uses a separate pipe from preparation. It can arrive
        // first even after the other pipe has read its request. Remember the
        // exact cancelled identity so a late prepare cannot resurrect it.
        // Administrative stop commands do not supply a lease and stay separate.
        if (string.IsNullOrEmpty(request.LeaseId)) return;
        if (!Regex.IsMatch(request.LeaseId, "^[A-Za-z0-9_-]{8,128}$") ||
            request.ClientId is { Length: > 128 } || request.ClientId?.Any(char.IsControl) == true)
            throw new InvalidOperationException("副屏连接标识无效。");
        PruneReleasedTabletLeases();
        _releasedTabletLeases[(request.ClientId, request.LeaseId)] = DateTimeOffset.UtcNow.AddMinutes(5);
        while (_releasedTabletLeases.Count > 256)
            _releasedTabletLeases.Remove(_releasedTabletLeases.MinBy(x => x.Value).Key);
    }

    private bool TabletWarmActive(DateTimeOffset now) => !_tablet.Desired &&
        _tabletWarmExpiresAt > now && _tablet.Process?.Running == true &&
        (_interactive || _tablet.Process.SessionId == SessionLauncher.ActiveSession);

    private async Task EndTabletSessionAsync(string message, CancellationToken cancellationToken, bool allowWarm = false)
    {
        // Once release has been accepted, client cancellation must not abandon
        // the desktop. Bound cleanup independently and retain retry state on failure.
        using var cleanup = new CancellationTokenSource(TimeSpan.FromSeconds(35));
        cancellationToken = cleanup.Token;
        // Only an authenticated normal end of a fully connected, now-idle
        // backend is eligible. Expiry, cancellation, explicit stop and failures
        // continue to use the existing complete shutdown path.
        var keepWarm = false;
        if (allowWarm && _tabletStreamingSeen && _tabletDisplay is not null && _tabletRequestedMode is not null &&
            _tablet.Process?.Running == true && (_interactive || _tablet.Process.SessionId == SessionLauncher.ActiveSession))
        {
            var status = await GetEngineStatusAsync(_tablet, cancellationToken);
            keepWarm = status.Healthy && !status.BackendBusy;
        }
        if (_tabletLeaseId is not null)
            RememberTabletLeaseRelease(new("tablet-release", LeaseId: _tabletLeaseId, ClientId: _tabletClientId));
        _tablet.Desired = false;
        _tabletVerifier.Reset();
        _tabletTargetVerified = null;
        _tabletEncoderProbeFailed = false;
        _tabletTargetVerifyAfter = default;
        _tabletStreamingSeen = false;
        _tabletStreamLostAt = default;
        _tabletLeaseId = _tabletClientId = null;
        _tabletPreparationExpiresAt = _tabletHeartbeatExpiresAt = default;
        _tabletWarmExpiresAt = keepWarm ? DateTimeOffset.UtcNow + TabletWarmGrace : default;
        if (!keepWarm) ClearTabletDisplay();
        _displayCleanupDone = false;
        _displayCleanupRetryAt = DateTimeOffset.UtcNow;
        try { await SaveDesiredAsync(cancellationToken); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        { Log("副屏停止状态未能保存；本次连接仍会立即清理：" + ex.Message); }
        finally
        {
            if (!keepWarm) await StopEngineAsync(_tablet, cancellationToken);
            _tablet.Message = message;
            await TryCleanupDisplayAsync(cancellationToken);
            if (keepWarm && _displayCleanupDone && TabletWarmActive(DateTimeOffset.UtcNow))
            {
                _tabletWarmExpiresAt = DateTimeOffset.UtcNow + TabletWarmGrace;
                _tablet.Message = "已停止，可快速重连";
                Log("副屏显示已回收，仅保留空闲引擎20秒供重新连接。");
            }
            else if (keepWarm)
            {
                ClearTabletDisplay();
                // A failed idle recheck already stopped the engine and completed or scheduled cleanup.
                if (_tabletWarmExpiresAt != default)
                {
                    await StopEngineAsync(_tablet, cancellationToken);
                    // Engine exit can restore a detached display. A failed detach already has a scheduled retry.
                    if (_displayCleanupDone) await TryCleanupDisplayAsync(cancellationToken);
                }
            }
        }
    }

    private void FinishDisplayHelper(OwnedProcess helper)
    {
        // Kill can return while a driver call still owns the old topology change.
        _retiringDisplayHelper = helper;
        DisplayModeProbe.StopHelper(helper);
        if (!ReleaseExitedDisplayHelper())
            Log("副屏显示助手尚未退出，将等待原进程结束后再回收桌面。");
    }

    private bool ReleaseExitedDisplayHelper()
    {
        if (_retiringDisplayHelper is not { } helper) return true;
        if (helper.Running) return false;
        _retiringDisplayHelper = null;
        helper.Dispose();
        return true;
    }

    private async Task TryCleanupDisplayAsync(CancellationToken cancellationToken)
    {
        if (PrivacyDisplayBusy()) return;
        if (!ReleaseExitedDisplayHelper())
        {
            _displayCleanupDone = false;
            _displayCleanupRetryAt = DateTimeOffset.UtcNow.AddSeconds(5);
            _displayCleanupFailure = default;
            _tablet.Message = "正在等待副屏显示助手退出并回收桌面。";
            return;
        }
        if (_tablet.Process?.Running == true)
        {
            var idleWarm = TabletWarmActive(DateTimeOffset.UtcNow);
            if (idleWarm)
            {
                var status = await GetEngineStatusAsync(_tablet, cancellationToken);
                idleWarm = status.Healthy && !status.BackendBusy;
                if (!idleWarm) await StopEngineAsync(_tablet, cancellationToken);
            }
            if (_tablet.Process?.Running == true && !idleWarm)
            {
                _displayCleanupDone = false;
                _displayCleanupFailure = default;
                _displayCleanupRetryAt = DateTimeOffset.UtcNow.AddSeconds(5);
                return;
            }
        }
        try
        {
            await WaitForDisplayAsync(_disableDisplay(cancellationToken));
            if (_retiringDisplayHelper is not null)
                throw new InvalidOperationException("副屏回收助手仍在退出。");
            if (_displayCleanupFailure.Error is not null) _tablet.Message = "副屏桌面已回收。";
            _displayCleanupFailure = default;
            _displayCleanupDone = true;
            _displayCleanupRetryAt = DateTimeOffset.UtcNow.AddSeconds(10);
        }
        catch (Exception ex) when (ex is not OperationCanceledException || !cancellationToken.IsCancellationRequested)
        {
            _displayCleanupDone = false;
            _displayCleanupRetryAt = DateTimeOffset.UtcNow.AddSeconds(5);
            var failure = (ex is TabletDisplayClonedException, ex.Message);
            if (_displayCleanupFailure != failure) Log("副屏显示区域未能回收，后台将重试：" + ex.Message);
            _displayCleanupFailure = failure;
        }
    }

    private async Task ConfigureDisplayAsync(int orientation, bool verify, CancellationToken cancellationToken)
    {
        if (orientation is not (0 or 90 or 180 or 270)) throw new InvalidOperationException("副屏方向无效。");
        var executable = Environment.ProcessPath ?? throw new InvalidOperationException("未能找到后台显示助手。");
        using var helper = SessionLauncher.Start(executable,
            ["--display-helper", orientation.ToString(System.Globalization.CultureInfo.InvariantCulture), verify ? "verify" : "prepare"],
            _root, _interactive);
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeout.CancelAfter(TimeSpan.FromSeconds(25));
        try { await helper.WaitForExitAsync(timeout.Token); }
        catch
        {
            if (helper.Running) helper.Process.Kill(entireProcessTree: true);
            throw;
        }
        if (helper.ExitCode != 0)
            throw new InvalidOperationException("副屏显示助手未能完成配置，请确认电脑已登录、实体屏已打开，且虚拟屏处于扩展布局。");
        if (!_interactive && helper.SessionId != SessionLauncher.ActiveSession)
            throw new InvalidOperationException("电脑登录会话已切换，请重新准备副屏连接。");
    }

    internal static void CheckDisplayDisableExit(int exitCode)
    {
        if (exitCode == TabletDisplayClonedException.ExitCode) throw new TabletDisplayClonedException();
        if (exitCode != 0)
            throw new InvalidOperationException("副屏显示助手未能停用虚拟显示器，请确认电脑已登录且实体屏处于打开状态。");
    }

    private async Task DisableDisplayAsync(CancellationToken cancellationToken)
    {
        var executable = Environment.ProcessPath ?? throw new InvalidOperationException("未能找到后台显示助手。\n");
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeout.CancelAfter(TimeSpan.FromSeconds(25));
        var helper = SessionLauncher.Start(executable, ["--display-disable"], _root, _interactive);
        try
        {
            await helper.WaitForExitAsync(timeout.Token);
            if (!_interactive && helper.SessionId != SessionLauncher.ActiveSession)
                throw new InvalidOperationException("电脑登录会话已切换，请重新停用副屏连接。");
            CheckDisplayDisableExit(helper.ExitCode);
        }
        finally { FinishDisplayHelper(helper); }
    }
}
