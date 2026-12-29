using System.Diagnostics;
using System.Net.Http;
using System.Text.Json;
using StreamHub.Host.Networking;
using StreamHub.Host.Runtime;

namespace StreamHub.Service;

internal sealed partial class HostRuntime
{
    private void PublishNetworkStatus(bool periodic = false)
    {
        var running = _network?.Running == true;
        var next = new NetworkEngineStatus(running, _networkDesired, running ? _network!.Process.Id : null, _networkMessage);
        // A no-op supervisor tick must not invalidate a slow status read. Commands always do.
        if (!periodic || next != Volatile.Read(ref _networkSnapshot))
            Volatile.Write(ref _networkSnapshot, next);
    }

    private void PublishObservedNetworkMessage(NetworkEngineStatus snapshot, string message)
    {
        if (!_networkGate.Wait(0)) return;
        try
        {
            // A command or a newer observation may have finished while LocalAPI was responding.
            if (!ReferenceEquals(snapshot, Volatile.Read(ref _networkSnapshot))) return;
            _networkMessage = message;
            Volatile.Write(ref _networkSnapshot, snapshot with { Message = message });
        }
        finally { _networkGate.Release(); }
    }

    internal static bool LegacyNetworkConflict(Func<bool> isRunning)
    {
        try { return isRunning(); }
        catch (InvalidOperationException ex) when (ex.InnerException is System.ComponentModel.Win32Exception { NativeErrorCode: 1115 })
        {
            // SCM can close before OnShutdown cancels the supervisor. Retry next tick if shutdown is aborted.
            return false;
        }
    }

    private async Task SuperviseNetworkAsync(CancellationToken cancellationToken)
    {
        while (!cancellationToken.IsCancellationRequested)
        {
            if (!await _networkGate.WaitAsync(0, cancellationToken))
            {
                await Task.Delay(TimeSpan.FromSeconds(1), cancellationToken);
                continue;
            }
            try
            {
                if (_network?.Running == true && LegacyNetworkConflict(NetworkHandover.IsLegacyRunning))
                {
                    await StopNetworkProcessAsync(cancellationToken);
                    _networkDesired = false;
                    await SaveDesiredAsync(cancellationToken);
                    _networkMessage = "检测到原组网服务正在运行，已暂停内置组网以避免冲突。";
                }
                if (_networkDesired && _network?.Running != true && DateTimeOffset.UtcNow >= _networkRetryAt)
                {
                    try { await StartNetworkProcessAsync(cancellationToken); }
                    catch (Exception ex) when (ex is not OperationCanceledException)
                    {
                        _networkMessage = ex.Message;
                        _networkRetryAt = DateTimeOffset.UtcNow.AddSeconds(30);
                        Log("组网启动失败：" + ex.Message);
                    }
                }
            }
            finally { PublishNetworkStatus(periodic: true); _networkGate.Release(); }
            await Task.Delay(TimeSpan.FromSeconds(1), cancellationToken);
        }
    }

    private async Task<RuntimeResponse> HandleNetworkAsync(RuntimeRequest request, CancellationToken cancellationToken)
    {
        var command = request.Command?.ToLowerInvariant();
        if (command == "network-config")
        {
            try { return new(true, "连接通道设置已读取。", PayloadJson: JsonSerializer.Serialize(_transportSettings.Load(), RuntimeProtocol.JsonOptions)); }
            catch (Exception error) when (error is InvalidOperationException or IOException or UnauthorizedAccessException)
            { return new(false, error.Message); }
        }
        if (command is "network-status" or "network-diagnose")
        {
            // Read-only LocalAPI calls must not wait behind startup or browser authorization.
            try
            {
                var snapshot = Volatile.Read(ref _networkSnapshot);
                var config = _transportSettings.Load();
                if (command == "network-status")
                {
                    var observed = !config.Transport.UsesAccount || snapshot.Running
                        ? await _networkClient.GetStatusQuickAsync(cancellationToken, config) : null;
                    if (config.Transport.UsesAccount && observed is { Available: true })
                        PublishObservedNetworkMessage(snapshot, observed.StateText);
                    return new(true, observed?.StateText ?? snapshot.Message, PayloadJson: observed is null ? null :
                        JsonSerializer.Serialize(observed, RuntimeProtocol.JsonOptions));
                }
                var diagnostics = await _networkClient.DiagnoseAsync(cancellationToken, config);
                return new(true, "异地连接诊断已完成。", PayloadJson: JsonSerializer.Serialize(diagnostics, RuntimeProtocol.JsonOptions));
            }
            catch (Exception error) when (error is not OperationCanceledException) { return new(false, error.Message); }
        }
        await _networkGate.WaitAsync(cancellationToken);
        try
        {
            string message;
            string? payload = null;
            switch (command)
            {
                case "network-takeover":
                    if (!_transportSettings.Load().Transport.UsesAccount) throw new InvalidOperationException("当前通道无需启用异地连接。");
                    await _handover.TakeOverAsync(StartNetworkProcessAsync, StopNetworkProcessAsync, cancellationToken);
                    _networkDesired = true;
                    await SaveDesiredAsync(cancellationToken);
                    message = "内置异地连接已接管，请登录账号。";
                    break;
                case "network-start":
                    await StartNetworkProcessAsync(cancellationToken);
                    _networkDesired = true;
                    await SaveDesiredAsync(cancellationToken);
                    message = "内置异地连接已启用。";
                    break;
                case "network-stop":
                    _networkDesired = false;
                    await SaveDesiredAsync(cancellationToken);
                    await StopNetworkProcessAsync(cancellationToken);
                    message = "异地连接已暂停，登录状态已保留。";
                    break;
                case "network-login":
                    payload = JsonSerializer.Serialize(await _networkClient.BeginLoginAsync(cancellationToken, _transportSettings.Load()), RuntimeProtocol.JsonOptions);
                    message = "请在浏览器完成账号授权。";
                    break;
                case "network-logout":
                    await _networkClient.LogoutAsync(cancellationToken);
                    message = "内置账号已退出。";
                    break;
                case "network-restore":
                case "network-rollback":
                    _networkDesired = false;
                    await SaveDesiredAsync(cancellationToken);
                    await _handover.RollbackAsync(StopNetworkProcessAsync, cancellationToken);
                    message = "已恢复接管前的组网服务。";
                    break;
                default: throw new ArgumentException("无法识别此组网操作。");
            }
            return new(true, message, PayloadJson: payload);
        }
        catch (Exception error) when (error is not OperationCanceledException)
        {
            _networkMessage = error.Message;
            return new(false, error.Message);
        }
        finally { PublishNetworkStatus(); _networkGate.Release(); }
    }

    private async Task StartNetworkProcessAsync(CancellationToken cancellationToken)
    {
        if (NetworkHandover.IsLegacyRunning()) throw new InvalidOperationException("原组网服务正在运行。请使用“接管异地连接”，以便保存并恢复原状态。");
        var settings = _transportSettings.Load();
        if (!settings.Transport.UsesAccount) throw new InvalidOperationException("当前通道无需启用异地连接。");
        if (_network?.Running == true)
        {
            await _networkClient.ResumeAsync(settings, _ownerSid?.Value, cancellationToken);
            return;
        }
        _network?.Dispose();
        _network = null;
        var start = _networkConfiguration.CreateStartInfo();
        var process = Process.Start(start) ?? throw new InvalidOperationException("未能启动内置组网组件。");
        _network = SessionLauncher.OwnLocalProcess(process);
        _networkMessage = "网络内核启动中";
        PublishNetworkStatus();
        // Keep draining for the process lifetime, not the short-lived IPC request.
        // Do not retain output: it can grow indefinitely and contain authorization URLs.
        _networkDrains = [DiscardOutputAsync(process.StandardOutput), DiscardOutputAsync(process.StandardError)];
        var callerToken = cancellationToken;
        using var startup = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        // Recreating the Windows tunnel adapter can take just over 20 seconds after a restart.
        startup.CancelAfter(TimeSpan.FromSeconds(30));
        cancellationToken = startup.Token;
        try
        {
            // Keep the embedded tunnel draining when video encoding saturates the CPU.
            process.PriorityClass = ProcessPriorityClass.AboveNormal;
            for (var attempt = 0; attempt < 16; attempt++)
            {
                if (!_network.Running) throw new InvalidOperationException("内置组网组件提前退出，请修复安装或恢复原组网。");
                NetworkStatus status;
                try
                {
                    using var probe = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
                    probe.CancelAfter(TimeSpan.FromSeconds(3));
                    await _networkClient.ResumeAsync(settings, _ownerSid?.Value, probe.Token);
                    status = await _networkClient.GetStatusAsync(probe.Token, settings);
                }
                catch (Exception error) when (error is HttpRequestException or IOException) { await Task.Delay(500, cancellationToken); continue; }
                catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested) { continue; }
                if (status.Available)
                {
                    _networkMessage = status.LoggedIn ? status.StateText : "组网已启动，等待账号登录；已保存账号不会被清除";
                    Log("内置组网组件已启动。");
                    return;
                }
                await Task.Delay(500, cancellationToken);
            }
            throw new InvalidOperationException("内置组网启动后没有响应，请重试或恢复原组网。");
        }
        catch (OperationCanceledException) when (!callerToken.IsCancellationRequested)
        {
            await StopNetworkProcessAsync(CancellationToken.None);
            throw new TimeoutException("内置组网启动超时，账号记录已保留，可稍后重试。");
        }
        catch
        {
            await StopNetworkProcessAsync(CancellationToken.None);
            throw;
        }
    }

    private async Task StopNetworkProcessAsync(CancellationToken cancellationToken)
    {
        if (_network is not { } owned) return;
        try
        {
            if (owned.Running)
            {
                using var pause = new CancellationTokenSource(TimeSpan.FromSeconds(3));
                try { await _networkClient.SetRunningAsync(false, pause.Token); }
                catch (Exception ex) when (ex is HttpRequestException or OperationCanceledException or IOException) { }
            }
            await TerminateOwnedNetworkAsync(owned);
        }
        catch (OperationCanceledException) { }
        catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
        { Log("组网组件停止提示：" + ex.Message); }
        finally { await ReleaseNetworkAsync(owned); }
    }

    private static async Task TerminateOwnedNetworkAsync(OwnedProcess owned)
    {
        if (!owned.Running) return;
        owned.Process.Kill(entireProcessTree: true);
        using var exited = new CancellationTokenSource(TimeSpan.FromSeconds(3));
        await owned.WaitForExitAsync(exited.Token);
    }

    private async Task ReleaseNetworkAsync(OwnedProcess owned)
    {
        _network = null;
        var drains = _networkDrains;
        _networkDrains = [];
        owned.Dispose();
        try { await Task.WhenAll(drains).WaitAsync(TimeSpan.FromSeconds(2)); } catch (TimeoutException) { }
        _networkMessage = "异地连接已停止，授权状态已保留";
    }

    private static async Task DiscardOutputAsync(StreamReader reader)
    {
        var buffer = new char[4096];
        try { while (await reader.ReadAsync(buffer.AsMemory()) != 0) { } }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException) { }
    }

}
