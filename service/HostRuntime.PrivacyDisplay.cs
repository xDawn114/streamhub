using System.Diagnostics;
using System.Globalization;

namespace StreamHub.Service;

internal sealed partial class HostRuntime
{
    private bool _privacyUsesVirtualOutput;

    private bool PrivacyDisplayBusy() => _privacyUsesVirtualOutput || !_interactive && PrivacyDisplayRecovery.IsHeld();

    private async Task PreparePrivacyDisplayAsync(CancellationToken token)
    {
        if (PrivacyDisplayBusy() || _retiringDisplayHelper is not null || _privacyScreen is not null || _tablet.Desired || _tabletLeaseId is not null)
            throw new InvalidOperationException("请先结束副屏或等待上一次隐私屏恢复，再连接远控。");
        if (_tablet.Process?.Running == true)
        {
            var tablet = await GetEngineStatusAsync(_tablet, token);
            if (!tablet.Healthy || tablet.BackendBusy || tablet.Streaming)
                throw new InvalidOperationException("无法确认副屏已空闲，未切换隐私显示输出。");
            await StopEngineAsync(_tablet, token);
            if (_tablet.Process?.Running == true) throw new InvalidOperationException("副屏引擎仍在退出，请稍后重试。");
        }
        if (_remote.Process?.Running == true)
        {
            var remote = await GetEngineStatusAsync(_remote, token);
            if (!remote.Healthy || remote.BackendBusy || remote.Streaming)
                throw new InvalidOperationException("无法确认主屏串流已空闲，未切换隐私显示输出。");
        }
        else await TryStartEngineAsync(_remote, token);
        if (_remote.Process is not { Running: true } engine)
            throw new InvalidOperationException("主屏引擎尚未就绪，未切换隐私显示输出。");
        if (await _profiles.HasPinnedRemoteOutputAsync(token))
            throw new InvalidOperationException("锁屏隐私需要使用默认主屏；当前串流配置指定了显示器，未切换显示输出。");

        var executable = Environment.ProcessPath ?? throw new InvalidOperationException("未找到隐私屏恢复助手。");
        var lifetime = PrivacyScreenLifetime.Create(_remoteSession.Generation);
        try
        {
            lifetime.EnableNegotiatedHeartbeat();
            using var owner = Process.GetCurrentProcess();
            var stream = engine.Process;
            _privacyScreen = SessionLauncher.StartDisplayRecovery(executable, _root, [lifetime.Name,
                Number(stream.Id), Number(stream.StartTime.ToFileTimeUtc()),
                Number(owner.Id), Number(owner.StartTime.ToFileTimeUtc())]);
        }
        catch { lifetime.Dispose(); throw; }
        _privacyScreenStop = lifetime;
        _privacyUsesVirtualOutput = true;
        _privacyScreenMessage = "正在确认本机显示输出已关闭";
        try
        {
            var wait = Stopwatch.StartNew();
            while (!lifetime.IsReady && _privacyScreen.Running && wait.ElapsedMilliseconds < 4500)
                await Task.Delay(50, token);
            if (!lifetime.IsReady || !_privacyScreen.Running || _privacyScreen.SessionId != SessionLauncher.ActiveSession)
                throw new InvalidOperationException("锁屏隐私未能确认本机输出已关闭；未启动远程画面。请确认 MTT 虚拟显示器可用后重试。");
            Log("已核对仅 MTT 虚拟显示输出，允许启动主屏远控。");
        }
        catch
        {
            await StopPrivacyDisplayAsync(CancellationToken.None);
            throw;
        }

        static string Number(long value) => value.ToString(CultureInfo.InvariantCulture);
    }

    private async Task ReconcilePrivacyDisplayAsync(CancellationToken token)
    {
        var now = DateTimeOffset.UtcNow;
        var exactLease = _privacyScreenStop?.Generation == _remoteSession.Generation;
        if (_privacyScreen?.Running != true || !_privacyScreenEnabled || !exactLease ||
            !_remoteSession.HasLease(now) || _remoteSession.PrivacyHeartbeatExpired(now) ||
            _privacySuppressedLease is not null || _privacyScreen.SessionId != SessionLauncher.ActiveSession)
            await StopPrivacyDisplayAsync(token);
    }

    private async Task StopPrivacyDisplayAsync(CancellationToken token)
    {
        if (!_privacyUsesVirtualOutput || _privacyScreen is not { } helper) return;
        var lifetime = _privacyScreenStop!;
        _privacyScreenMessage = "正在安全结束远控并恢复本机屏幕";
        lifetime.RequestStop();
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
        timeout.CancelAfter(TimeSpan.FromSeconds(3));
        try { await helper.WaitForExitAsync(timeout.Token); }
        catch (OperationCanceledException) when (!token.IsCancellationRequested) { return; }

        var exitCode = helper.TryGetExitCode(out var code) ? code : PrivacyDisplayRecovery.StartupFailed;
        var successful = exitCode is 0 or PrivacyScreenGuard.Recovered;
        if (!successful && _remote.Process?.Running == true)
        {
            // An unexpected helper exit is not proof that the engine was stopped or the screen restored.
            await StopEngineAsync(_remote, token);
            if (_remote.Process?.Running == true)
            {
                _privacyScreenMessage = "隐私屏助手异常退出，正在安全停止远控；未确认本机屏幕恢复";
                return;
            }
        }
        if (lifetime.Generation == _remoteSession.Generation) ResetRemoteSession();
        _privacyScreen = null;
        _privacyScreenStop = null;
        _privacyUsesVirtualOutput = false;
        helper.Dispose();
        lifetime.Dispose();
        _privacyScreenMessage = successful ? "本机显示布局已恢复，隐私保护设置未更改" :
            "锁屏隐私没有完成，请检查本机显示状态后重试；隐私保护设置未更改";
        Log(_privacyScreenMessage);
    }
}
