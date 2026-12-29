using System.Text.Json;
using System.Windows;
using System.Windows.Threading;
using StreamHub.Host.Networking;
using StreamHub.Host.Runtime;

namespace StreamHub.Host;

public partial class MainWindow
{
    private readonly DispatcherTimer _networkLoginTimer = new() { Interval = TimeSpan.FromMilliseconds(1500) };
    private CancellationTokenSource? _networkOperation;
    private DateTimeOffset _awaitingBrowserUntil;
    private bool _networkCardReading;
    private int _networkCardGeneration;

    private async Task RunNetworkOperationAsync(string progress, Func<CancellationToken, Task> action)
    {
        if (_busy || _networkOperation is not null || _networkLoginTimer.IsEnabled) return;
        using var operation = CancellationTokenSource.CreateLinkedTokenSource(_closing.Token);
        _networkOperation = operation;
        ++_networkCardGeneration;
        ClearLoginUrl();
        SetNetworkLoginProgress(progress);
        try { await action(operation.Token); }
        catch (OperationCanceledException) when (operation.IsCancellationRequested)
        {
            if (!_closing.IsCancellationRequested) SetNetworkLoginProgress("已取消等待，可重新发起连接。");
        }
        catch (Exception error) { SetNetworkLoginProgress("连接操作未完成：" + error.Message, error: true); }
        finally { _networkOperation = null; RefreshNetworkLoginButton(); }
    }

    private Task RunNetworkCommandAsync(string command) => RunNetworkOperationAsync("正在更新连接…", async token =>
    {
        var result = await _runtime.SendAsync(new(command), token);
        token.ThrowIfCancellationRequested();
        SetNetworkLoginProgress(result.Message, error: !result.Success);
    });

    private void StopBrowserWait() => _networkLoginTimer.Stop();

    private void NetworkCancel_Click(object sender, RoutedEventArgs args)
    {
        if (_networkOperation is not null)
        {
            _networkOperation.Cancel();
            return;
        }
        ++_networkCardGeneration;
        StopBrowserWait();
        ClearLoginUrl();
        SetNetworkLoginProgress("已取消等待。已完成的授权仍然有效；如未授权，可重新登录。");
    }

    private async Task RefreshNetworkCardAsync()
    {
        if (_networkCardReading || _networkOperation is not null || _status is null ||
            _transportConfig is null || _closing.IsCancellationRequested || !IsVisible) return;
        _networkCardReading = true;
        var settings = _transportConfig;
        var generation = _networkCardGeneration;
        try
        {
            var response = await _runtime.SendAsync(new("network-status"), _closing.Token);
            if (generation != _networkCardGeneration || settings != _transportConfig || _status is null) return;
            _network = !string.IsNullOrEmpty(response.PayloadJson)
                ? JsonSerializer.Deserialize<NetworkStatus>(response.PayloadJson, RuntimeProtocol.JsonOptions) : null;
            bool expired = _networkLoginTimer.IsEnabled && DateTimeOffset.UtcNow >= _awaitingBrowserUntil;
            if (expired || (_network?.LoggedIn == true && _network.State == "Running")) StopBrowserWait();
            RenderNetwork(response);
            if (expired && _network?.State != "Running") SetNetworkLoginProgress("等待授权超时，请重新登录获取新链接。");
        }
        catch (OperationCanceledException) when (_closing.IsCancellationRequested) { }
        catch (JsonException) { NetworkDetailText.Text = "后台组网状态不可读取。"; }
        finally { _networkCardReading = false; }
    }
}
