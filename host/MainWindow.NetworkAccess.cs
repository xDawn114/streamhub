using System.Text.Json;
using System.Windows;
using StreamHub.Host.Networking;
using StreamHub.Host.Runtime;

namespace StreamHub.Host;

public partial class MainWindow
{
    private NetworkAccessState? _networkAccess;
    private bool _savingNetworkAccess, _readingNetworkAccess;
    private int _networkAccessRequest;

    private async void NetworkAccess_Loaded(object sender, RoutedEventArgs args) => await ReadNetworkAccessAsync();
    private async void NetworkAccess_Changed(object sender, RoutedEventArgs args)
    {
        if (_savingNetworkAccess || _networkAccess is null) return;
        bool requested = PublicLanAccessCheck.IsChecked == true;
        RenderNetworkAccess(_networkAccess);
        string prompt = requested
            ? "允许公用网络上的局域网设备访问 InPalm？此设置适用于所有公用网络，设备仍需绑定。若只信任当前网络，请取消并将它设为专用网络。"
            : "关闭公共网络上的局域网访问？电脑正在使用公共网络时，局域网直连会中断。";
        if (System.Windows.MessageBox.Show(this, prompt, requested ? "开启公共网络访问" : "关闭公共网络访问",
                MessageBoxButton.YesNo, MessageBoxImage.Warning) != MessageBoxResult.Yes) return;
        await ApplyNetworkAccessAsync(requested);
    }

    private void RenderNetworkAccess(NetworkAccessState access)
    {
        _networkAccess = access;
        PublicLanAccessCheck.IsChecked = access.AllowPublicLan && access.ConfigurationValid && access.FirewallApplied;
        PublicLanAccessCheck.IsEnabled = !_savingNetworkAccess && access.ConfigurationValid && access.FirewallApplied;
        SetNetworkAccessStatus(access.LastError is { Length: > 0 } error ? error :
            !access.ConfigurationValid ? "网络策略无法读取，请重试" :
            !access.FirewallApplied ? "网络规则尚未生效，请重试" :
            null,
            warning: access.LastError is { Length: > 0 } || !access.ConfigurationValid || !access.FirewallApplied);
    }

    private void SetNetworkAccessStatus(string? message, bool warning = false)
    {
        NetworkAccessStateText.Text = message ?? "";
        NetworkAccessStateText.Visibility = string.IsNullOrWhiteSpace(message) ? Visibility.Collapsed : Visibility.Visible;
        NetworkAccessStateText.SetResourceReference(System.Windows.Controls.TextBlock.ForegroundProperty, warning ? "WarningText" : "Muted");
    }

    private static int ReadActiveProfiles()
    {
        try
        {
            using var firewall = new WindowsProductFirewallAdapter();
            return firewall.CurrentProfileTypes;
        }
        catch (Exception ex) when (ex is System.Runtime.InteropServices.COMException or UnauthorizedAccessException
            or System.IO.IOException or TypeLoadException or System.Reflection.TargetInvocationException)
        {
            return 0;
        }
    }

    private bool ShowFirstNetworkCheck => FirstDeviceGuide.IsVisible && !BindingDialog.IsVisible;

    private void PairingSurface_IsVisibleChanged(object sender, DependencyPropertyChangedEventArgs args)
    {
        FirstNetworkNotice.Visibility = Visibility.Collapsed;
        if (ShowFirstNetworkCheck && !_closing.IsCancellationRequested) _ = ReadNetworkAccessAsync();
    }

    private void RenderPairingNetworkHints(NetworkAccessState? access, int profiles)
    {
        const int publicProfile = 4;
        // Active profiles cover all adapters, not necessarily the one used for discovery.
        string? warning = access switch
        {
            null => "暂时无法读取 InPalm 网络访问状态。",
            { ConfigurationValid: false } => "无法读取网络访问配置，请检查网络设置。",
            { FirewallApplied: false } => "InPalm 防火墙规则未完整应用，请检查网络设置。",
            _ when profiles is <= 0 or > NetworkAccessPolicy.AllProfiles => "暂时无法确定 Windows 网络类型。",
            { AllowPublicLan: false } when profiles == publicProfile =>
                "当前为公用网络，局域网连接仅允许专用和域网络。\n请换用可信的专用网络，或检查「允许公共网络局域网连接」。",
            { AllowPublicLan: false } when (profiles & publicProfile) != 0 =>
                "检测到多种网络类型，公用网络的局域网访问未开启。\n若绑定使用公用网络，请换用可信的专用网络，或检查「允许公共网络局域网连接」。",
            _ => null
        };
        if (ShowFirstNetworkCheck)
        {
            FirstNetworkText.Text = warning ?? "";
            FirstNetworkNotice.Visibility = warning is null ? Visibility.Collapsed : Visibility.Visible;
        }
        if (!BindingEntryPanel.IsVisible) return;
        string network = profiles switch { 1 => "域网络", 2 => "专用网络", publicProfile => "公用网络", _ => "多种网络类型" };
        string text = warning ?? $"{network} · InPalm 防火墙规则已应用";
        if (BindingNetworkText.Text != text) BindingNetworkText.Text = text;
        BindingNetworkText.SetResourceReference(System.Windows.Controls.TextBlock.ForegroundProperty, warning is null ? "Muted" : "WarningText");
        BindingNetworkButton.Visibility = warning is null ? Visibility.Collapsed : Visibility.Visible;
    }

    private async void BindingNetwork_Click(object sender, RoutedEventArgs args)
    {
        if (!BindingEntryPanel.IsVisible || !BindingNetworkButton.IsEnabled) return;
        BindingNetworkButton.IsEnabled = false;
        bool closed = await CloseBindingAsync();
        BindingNetworkButton.IsEnabled = true;
        if (!closed || _closing.IsCancellationRequested) return;
        await ShowNetworkAccessAsync(sender, args);
    }

    private async void FirstNetwork_Click(object sender, RoutedEventArgs args)
    {
        if (!FirstNetworkButton.IsVisible || BindingDialog.IsVisible) return;
        await ShowNetworkAccessAsync(sender, args);
    }

    private async Task ShowNetworkAccessAsync(object sender, RoutedEventArgs args)
    {
        OpenAccount_Click(sender, args);
        await Dispatcher.InvokeAsync(() => NetworkAccessCard.BringIntoView(), System.Windows.Threading.DispatcherPriority.Loaded);
    }

    private async Task ReadNetworkAccessAsync()
    {
        if (_savingNetworkAccess || _readingNetworkAccess) return;
        _readingNetworkAccess = true;
        int generation = ++_networkAccessRequest;
        try
        {
            var response = await _runtime.SendAsync(new("network-access-status"), _closing.Token);
            if (generation != _networkAccessRequest) return;
            if (response.Success && response.PayloadJson is not null &&
                JsonSerializer.Deserialize<NetworkAccessState>(response.PayloadJson, RuntimeProtocol.JsonOptions) is {} access)
            {
                RenderNetworkAccess(access);
                if (!BindingEntryPanel.IsVisible && !ShowFirstNetworkCheck) return;
                int profiles = await Task.Run(ReadActiveProfiles, _closing.Token);
                if (generation == _networkAccessRequest && !_closing.IsCancellationRequested)
                    RenderPairingNetworkHints(access, profiles);
            }
            else
            {
                PublicLanAccessCheck.IsEnabled = false;
                SetNetworkAccessStatus(response.Message, warning: true);
                RenderPairingNetworkHints(null, 0);
            }
        }
        catch (OperationCanceledException) { }
        catch (Exception error)
        {
            if (generation != _networkAccessRequest) return;
            PublicLanAccessCheck.IsEnabled = false;
            SetNetworkAccessStatus("网络访问状态读取失败：" + error.Message, warning: true);
            RenderPairingNetworkHints(null, 0);
        }
        finally { _readingNetworkAccess = false; }
    }

    private async void RetryNetworkAccess_Click(object sender, RoutedEventArgs args) => await ReadNetworkAccessAsync();
    private async Task ApplyNetworkAccessAsync(bool enabled)
    {
        if (_savingNetworkAccess) return;
        _savingNetworkAccess = true; ++_networkAccessRequest; PublicLanAccessCheck.IsEnabled = false;
        SetNetworkAccessStatus("正在应用网络设置…");
        try
        {
            var response = await _runtime.SendAsync(new("network-access-save", AllowPublicLan: enabled), _closing.Token);
            if (response.PayloadJson is not null &&
                JsonSerializer.Deserialize<NetworkAccessState>(response.PayloadJson, RuntimeProtocol.JsonOptions) is {} access)
                _networkAccess = access;
            ShowFeedback(response.Message, error: !response.Success);
        }
        catch (OperationCanceledException) { }
        catch (Exception error) { ShowFeedback("网络设置未确认：" + error.Message, error: true); }
        finally
        {
            _savingNetworkAccess = false;
            if (_networkAccess is {} confirmed) RenderNetworkAccess(confirmed);
            await ReadNetworkAccessAsync();
        }
    }
}
