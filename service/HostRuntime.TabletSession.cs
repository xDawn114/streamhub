using System.Diagnostics;
using System.Net.Http;
using System.Text.RegularExpressions;
using StreamHub.Host.Runtime;

namespace StreamHub.Service;

internal sealed partial class HostRuntime
{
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
        PruneReleasedTabletLeases();
        if (_releasedTabletLeases.ContainsKey((request.ClientId, request.LeaseId)))
            throw new InvalidOperationException("本次副屏连接已取消，请重新发起连接。");

        var now = DateTimeOffset.UtcNow;
        if (_tablet.Desired && TabletLeaseExpired(now))
            await EndTabletSessionAsync("上次副屏连接已超时。", cancellationToken);
        var current = await GetEngineStatusAsync(_tablet, cancellationToken);
        var warmReconnect = TabletWarmActive(DateTimeOffset.UtcNow) && _displayCleanupDone &&
            current.Healthy && !current.BackendBusy;
        if (_tabletWarmExpiresAt != default && !warmReconnect)
        {
            await StopTabletEngineWithTimingAsync();
            _tabletMode = _tabletRequestedMode = null;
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
        var healthyEngine = _tabletMode is not null && _tablet.Process?.Running == true &&
            (current.Healthy || reusingLease);
        // A normal exit detached the display even while the encoder stayed warm.
        // Always re-apply and verify the negotiated mode before reusing it.
        var reuse = healthyEngine && _tabletRequestedMode == requested && !warmReconnect;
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
            async Task ConfigureAndPersistModeAsync()
            {
                _tablet.Message = "正在准备副屏显示模式";
                var displayWatch = Stopwatch.StartNew();
                var negotiation = await _configureTabletMode(
                    new TabletDisplayRequest(requested.Width, requested.Height, requested.RefreshRate, requested.Orientation), cancellationToken);
                _tabletMode = negotiation.Mode;
                _tabletSupportedModes = negotiation.SupportedModes;
                _tabletRequestedMode = requested;
                await _profiles.ConfigureTabletAsync(_tabletMode.Orientation, request.AutoOrientation, request.DisplayOutput,
                    cancellationToken, _tabletMode.Width, _tabletMode.Height, _tabletMode.RefreshRate);
                AddTiming(timings, "virtual-screen", displayWatch.ElapsedMilliseconds);
                var outputWatch = Stopwatch.StartNew();
                if (!_profiles.HasTabletOutput())
                    await EnsureTabletOutputAsync(cancellationToken);
                AddTiming(timings, "virtual-output", outputWatch.ElapsedMilliseconds);
            }
            if (hotReconfigure)
            {
                Exception? lastHotError = null;
                for (var attempt = 1; attempt <= 3; attempt++)
                {
                    try
                    {
                        _tablet.Message = "正在切换副屏显示模式";
                        await ConfigureAndPersistModeAsync();
                        Log(warmReconnect ? "副屏在20秒保留期内重新连接，显示模式已重新配置，复用现有引擎。"
                            : $"副屏复用现有引擎，仅更新显示模式（{requested.Orientation}°）。");
                        lastHotError = null;
                        break;
                    }
                    catch (Exception ex) when (ex is not OperationCanceledException)
                    {
                        lastHotError = ex;
                        // A helper timeout already consumed its bounded
                        // 15-second budget. Retrying that same blocked driver
                        // call would turn a quick rotation into 30-45 seconds;
                        // reserve retries for immediate topology races.
                        var timedOut = ex.Message.Contains("超时", StringComparison.OrdinalIgnoreCase) ||
                            ex.Message.Contains("timeout", StringComparison.OrdinalIgnoreCase);
                        if (attempt < 3 && !timedOut)
                        {
                            Log($"副屏显示模式热切换第 {attempt} 次失败，正在短暂重试：{ex.Message}");
                            await Task.Delay(TimeSpan.FromMilliseconds(500), cancellationToken);
                        }
                        else if (timedOut) break;
                    }
                }
                if (lastHotError is not null)
                {
                    // A driver/console transition can reject a hot update.  A
                    // complete restart remains the compatibility path, but only
                    // after the short retries above have all failed.
                    Log("副屏显示模式热切换重试失败，回退到完整重启：" + lastHotError.Message);
                    await StopTabletEngineWithTimingAsync();
                    if (_tablet.Process?.Running == true)
                        throw new InvalidOperationException("副屏引擎仍在退出，请稍后重新连接。");
                    await ConfigureAndPersistModeAsync();
                }
            }
            else if (!reuse)
            {
                await StopTabletEngineWithTimingAsync();
                if (_tablet.Process?.Running == true)
                    throw new InvalidOperationException("副屏引擎仍在退出，请稍后重新连接。");
                await ConfigureAndPersistModeAsync();
            }
            _tablet.Desired = true;
            await SaveDesiredAsync(cancellationToken);
            await TryStartEngineAsync(_tablet, cancellationToken, timings);
            if (_tablet.Process?.Running != true) throw new InvalidOperationException(_tablet.Message);
            // Display configuration and an encoder start may take several
            // seconds. The receiver gets the full grace period after this work.
            _tabletPreparationExpiresAt = DateTimeOffset.UtcNow + TabletPreparationGrace;
            return new TabletPreparationResult(_tabletMode!, timings, _tabletSupportedModes);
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

    private async Task EnsureTabletOutputAsync(CancellationToken cancellationToken)
    {
        // Sunshine's stable capture identifier comes from its own hardware
        // enumeration. Only initialize the remote engine when this first-run
        // identifier is missing; an existing healthy engine is never restarted.
        var remote = await GetEngineStatusAsync(_remote, cancellationToken);
        if (!remote.Healthy)
        {
            _remote.Desired = true;
            if (_remote.Process?.Running != true) await TryStartEngineAsync(_remote, cancellationToken);
            if (_remote.Process?.Running != true) throw new InvalidOperationException(_remote.Message);
        }
        var deadline = DateTimeOffset.UtcNow.AddSeconds(10);
        do
        {
            var output = DetectTabletOutput();
            if (output is not null && (remote.Healthy || (await GetEngineStatusAsync(_remote, cancellationToken)).Healthy))
            {
                await _profiles.ConfigureTabletAsync(null, null, output, cancellationToken);
                return;
            }
            await Task.Delay(250, cancellationToken);
        } while (DateTimeOffset.UtcNow < deadline);
        throw new InvalidOperationException("未能识别唯一的虚拟副屏，请确认显示驱动已安装且实体屏已打开，再重试连接。");
    }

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
        if (allowWarm && _tabletStreamingSeen && _tabletMode is not null && _tabletRequestedMode is not null &&
            _tablet.Process?.Running == true && (_interactive || _tablet.Process.SessionId == SessionLauncher.ActiveSession))
        {
            var status = await GetEngineStatusAsync(_tablet, cancellationToken);
            keepWarm = status.Healthy && !status.BackendBusy;
        }
        if (_tabletLeaseId is not null)
            RememberTabletLeaseRelease(new("tablet-release", LeaseId: _tabletLeaseId, ClientId: _tabletClientId));
        _tablet.Desired = false;
        _tabletStreamingSeen = false;
        _tabletStreamLostAt = default;
        _tabletLeaseId = _tabletClientId = null;
        _tabletPreparationExpiresAt = _tabletHeartbeatExpiresAt = default;
        _tabletWarmExpiresAt = keepWarm ? DateTimeOffset.UtcNow + TabletWarmGrace : default;
        if (!keepWarm) _tabletMode = _tabletRequestedMode = null;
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
                await StopEngineAsync(_tablet, cancellationToken);
                _tabletMode = _tabletRequestedMode = null;
                await TryCleanupDisplayAsync(cancellationToken);
            }
        }
    }

    private async Task TryCleanupDisplayAsync(CancellationToken cancellationToken)
    {
        if (PrivacyDisplayBusy()) return;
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
                _displayCleanupRetryAt = DateTimeOffset.UtcNow.AddSeconds(5);
                return;
            }
        }
        try
        {
            await DisableDisplayAsync(cancellationToken);
            _displayCleanupDone = true;
            _displayCleanupRetryAt = DateTimeOffset.UtcNow.AddSeconds(10);
        }
        catch (Exception ex) when (ex is not OperationCanceledException || !cancellationToken.IsCancellationRequested)
        {
            _displayCleanupDone = false;
            _displayCleanupRetryAt = DateTimeOffset.UtcNow.AddSeconds(5);
            _tablet.Message = "副屏桌面尚未回收，后台正在重试。";
            Log("副屏显示区域未能回收，后台将重试：" + ex.Message);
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
        try { await helper.Process.WaitForExitAsync(timeout.Token); }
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

    private async Task DisableDisplayAsync(CancellationToken cancellationToken)
    {
        var executable = Environment.ProcessPath ?? throw new InvalidOperationException("未能找到后台显示助手。\n");
        using var helper = SessionLauncher.Start(executable, ["--display-disable"], _root, _interactive);
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeout.CancelAfter(TimeSpan.FromSeconds(25));
        try { await helper.Process.WaitForExitAsync(timeout.Token); }
        catch
        {
            if (helper.Running) helper.Process.Kill(entireProcessTree: true);
            throw;
        }
        if (helper.ExitCode != 0)
            throw new InvalidOperationException("副屏显示助手未能停用虚拟显示器，请确认电脑已登录且实体屏处于打开状态。");
        if (!_interactive && helper.SessionId != SessionLauncher.ActiveSession)
            throw new InvalidOperationException("电脑登录会话已切换，请重新停用副屏连接。");
    }

    private string? DetectTabletOutput()
    {
        var path = Path.Combine(_data, "logs", "remote.log");
        if (!File.Exists(path)) return null;
        using var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
        if (stream.Length > 4 * 1024 * 1024) stream.Seek(-4 * 1024 * 1024, SeekOrigin.End);
        using var reader = new StreamReader(stream);
        var text = reader.ReadToEnd();
        var matches = Regex.Matches(text, "\\\"device_id\\\"\\s*:\\s*\\\"(?<id>\\{[0-9a-fA-F-]{36}\\})\\\"(?<body>.*?)(?=\\\"device_id\\\"|\\z)", RegexOptions.Singleline);
        var candidates = matches.Cast<Match>().Where(m => Regex.IsMatch(m.Groups["body"].Value, "\\\"manufacturer_id\\\"\\s*:\\s*\\\"MTT\\\"") &&
            Regex.IsMatch(m.Groups["body"].Value, "\\\"product_code\\\"\\s*:\\s*\\\"1337\\\""))
            .Select(m => m.Groups["id"].Value).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
        return candidates.Length == 1 ? candidates[0] : null;
    }
}
