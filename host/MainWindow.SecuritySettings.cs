using System.Text.Json;
using System.Windows;
using StreamHub.Host.Runtime;
using Wpf = System.Windows.Controls;

namespace StreamHub.Host;

public partial class MainWindow
{
    private Wpf.StackPanel? _hostPolicyPanel;
    private Wpf.CheckBox? _hostPolicyLock, _hostPolicyLogin, _hostPolicySubmit;
    private Wpf.TextBlock? _hostPolicyCredentialStatus;
    private Wpf.PasswordBox? _hostPolicyPassword;
    private Wpf.TextBox? _visibleHostPassword;
    private HostPolicySnapshot? _hostPolicySnapshot;
    private bool _renderingHostPolicy, _savingHostPolicy;

    private async void HostPolicySettings_Loaded(object sender, RoutedEventArgs args)
    {
        if (sender is Wpf.ContentControl target && target.Content is null)
            target.Content = BuildHostPolicySettingsPanel();
        await ReadHostPolicySettingsAsync();
    }

    internal FrameworkElement BuildHostPolicySettingsPanel()
    {
        if (_hostPolicyPanel is not null) return _hostPolicyPanel;
        var panel = _hostPolicyPanel = new Wpf.StackPanel();
        Wpf.CheckBox Choice(string text, string description, string icon, Func<bool, RuntimeRequest> change)
        {
            var choice = new Wpf.CheckBox { MinHeight = 40 };
            System.Windows.Automation.AutomationProperties.SetName(choice, text);
            System.Windows.Automation.AutomationProperties.SetHelpText(choice, description);
            choice.Click += async (_, _) =>
            {
                if (!_renderingHostPolicy && !_savingHostPolicy)
                    await SaveHostPolicySettingsAsync(change(choice.IsChecked == true));
            };
            panel.Children.Add(new SettingRow { Header = text, Tag = icon, Content = choice }); return choice;
        }

        _hostPolicyLock = Choice("退出远程桌面后锁屏", "主动退出时锁定；旋转和内部重连不触发", "\uE72E",
            value => new("host-policy-save", LockOnExit: value));

        _hostPolicyLogin = Choice("连接后自动填写凭据", "仅使用本机加密保存的 Windows 密码或 PIN", "\uE8D7",
            value => new("host-policy-save", AutomaticLoginEnabled: value));
        _hostPolicySubmit = Choice("填写后自动确认登录", "自动按 Enter 提交；仅限受信任设备", "\uE73E",
            value => new("host-policy-save", LoginSubmit: value));
        panel.Children.Add(new Wpf.TextBlock { Text = "Windows 密码或 PIN", Margin = new Thickness(0, 12, 0, 4) });
        _hostPolicyCredentialStatus = new Wpf.TextBlock { Text = "正在读取凭据状态…", TextWrapping = TextWrapping.Wrap };
        panel.Children.Add(_hostPolicyCredentialStatus);
        const string passwordHelp = "请填写与 Windows 锁屏当前选中的登录方式一致的密码或 PIN。只在本机加密保存。";
        _hostPolicyPassword = new Wpf.PasswordBox { MaxLength = 256, MinHeight = 40, Width = 320, HorizontalAlignment = System.Windows.HorizontalAlignment.Left,
            Margin = new Thickness(0, 4, 0, 12) };
        System.Windows.Automation.AutomationProperties.SetName(_hostPolicyPassword, "在电脑本机设置 Windows 密码或 PIN");
        System.Windows.Automation.AutomationProperties.SetHelpText(_hostPolicyPassword, passwordHelp);
        var password = new Wpf.Grid { Width = 320, HorizontalAlignment = System.Windows.HorizontalAlignment.Left };
        password.Children.Add(_hostPolicyPassword);
        _visibleHostPassword = new Wpf.TextBox { MaxLength = 256, MinHeight = 40, Margin = _hostPolicyPassword.Margin, Visibility = Visibility.Collapsed };
        System.Windows.Automation.AutomationProperties.SetName(_visibleHostPassword, "新 Windows 密码或 PIN，当前显示明文");
        System.Windows.Automation.AutomationProperties.SetHelpText(_visibleHostPassword, passwordHelp);
        password.Children.Add(_visibleHostPassword); panel.Children.Add(password);
        var reveal = new Wpf.CheckBox { Content = "显示本次输入的密码", MinHeight = 36 };
        reveal.Checked += (_, _) => { _visibleHostPassword.Text = _hostPolicyPassword.Password; _hostPolicyPassword.Clear(); _hostPolicyPassword.Visibility = Visibility.Collapsed; _visibleHostPassword.Visibility = Visibility.Visible; };
        reveal.Unchecked += (_, _) => { _hostPolicyPassword.Password = _visibleHostPassword.Text; _visibleHostPassword.Clear(); _visibleHostPassword.Visibility = Visibility.Collapsed; _hostPolicyPassword.Visibility = Visibility.Visible; };
        panel.Children.Add(reveal);
        var buttons = new Wpf.WrapPanel { Margin = new Thickness(0, 0, 0, 8) };
        void Action(string text, Func<Task> action)
        {
            var button = new Wpf.Button { Content = text, MinHeight = 40, Margin = new Thickness(0, 0, 8, 8) };
            if (text.StartsWith("删除")) button.SetResourceReference(Wpf.Button.StyleProperty,"DangerAction");
            button.Click += async (_, _) => await action(); buttons.Children.Add(button);
        }
        Action("保存密码", SaveHostPasswordAsync); Action("删除保存的密码", ClearHostPasswordAsync);


        panel.Children.Add(buttons);
        if (_status?.HostPolicy is {} policy) RefreshHostPolicySettings(policy);
        return panel;
    }

    private void RefreshHostPolicySettings(HostPolicySnapshot? policy)
    {
        if (_hostPolicyPanel is null || policy is null || _savingHostPolicy) return;
        _hostPolicySnapshot = policy; _renderingHostPolicy = true;
        try
        {
            _hostPolicyLock!.IsChecked = policy.LockOnExit;
            _hostPolicyLogin!.IsChecked = policy.AutomaticLoginEnabled;
            _hostPolicySubmit!.IsChecked = policy.AutomaticLoginEnabled && policy.AutomaticLoginSubmit;
            _hostPolicyCredentialStatus!.Text = !policy.AutomaticLoginAvailable ? "需要已安装的 Windows 后台服务。" :
                !policy.PasswordConfigured ? "未保存凭据。请先在这台电脑保存密码或 PIN，再开启自动填写。" :
                policy.AutomaticLoginEnabled ? "本机已保存凭据，自动填写已开启。" : "本机已保存凭据，自动填写未开启。";
            _hostPolicyPassword!.IsEnabled = policy.AutomaticLoginAvailable;
            _hostPolicyLogin.IsEnabled = policy.AutomaticLoginAvailable && policy.PasswordConfigured;
            _hostPolicySubmit.IsEnabled = _hostPolicyLogin.IsEnabled && policy.AutomaticLoginEnabled;
            if (_visibleHostPassword is not null) _visibleHostPassword.IsEnabled = policy.AutomaticLoginAvailable;
        }
        finally { _renderingHostPolicy = false; }
    }

    private async Task ReadHostPolicySettingsAsync()
    {
        try
        {
            var result = await _runtime.SendAsync(new("host-policy-status"), _closing.Token);
            if (result.Success && result.PayloadJson is not null)
                RefreshHostPolicySettings(JsonSerializer.Deserialize<HostPolicySnapshot>(result.PayloadJson, RuntimeProtocol.JsonOptions));
            else ShowFeedback(result.Message, error: true);
        }
        catch (OperationCanceledException) { }
        catch (Exception error) { ShowFeedback("电脑设置状态读取失败：" + error.Message, error: true); }
    }

    private async Task SendHostPolicySettingsAsync(RuntimeRequest request)
    {
        if (_savingHostPolicy || _hostPolicySnapshot is null) return;
        _savingHostPolicy = true;
        if (_hostPolicyPanel is not null) _hostPolicyPanel.IsEnabled = false;
        try
        {
            var result = await _runtime.SendAsync(request with { PolicyRevision = _hostPolicySnapshot.Revision }, _closing.Token);
            if (result.PayloadJson is not null)
            {
                var policy = JsonSerializer.Deserialize<HostPolicySnapshot>(result.PayloadJson, RuntimeProtocol.JsonOptions);
                if (policy is not null) _hostPolicySnapshot = policy;
            }
            ShowFeedback(result.Message, error: !result.Success);
        }
        catch (OperationCanceledException) { }
        catch (Exception error) { ShowFeedback("设置未确认：" + error.Message, error: true); }
        finally { _savingHostPolicy = false; if (_hostPolicyPanel is not null) _hostPolicyPanel.IsEnabled = true; if (_hostPolicySnapshot is {} confirmed) RefreshHostPolicySettings(confirmed); await ReadHostPolicySettingsAsync(); }
    }

    private async Task SaveHostPolicySettingsAsync(RuntimeRequest request)
    {
        if (request.AutomaticLoginEnabled == true && _hostPolicySnapshot?.AutomaticLoginEnabled != true &&
            System.Windows.MessageBox.Show(this, "允许已获远程桌面权限的设备在连接锁屏时，使用这台电脑保存的密码或 PIN 自动填写 Windows 登录框？请仅授权你信任的设备。",
                "开启自动填写？", MessageBoxButton.YesNo, MessageBoxImage.Warning) != MessageBoxResult.Yes) { RefreshHostPolicySettings(_hostPolicySnapshot); return; }
        await SendHostPolicySettingsAsync(request);
    }

    private async Task SaveHostPasswordAsync()
    {
        if (_hostPolicyPassword is null) return;
        string password = _visibleHostPassword?.Visibility == Visibility.Visible ? _visibleHostPassword.Text : _hostPolicyPassword.Password; _hostPolicyPassword.Clear(); _visibleHostPassword?.Clear();
        try { DesktopInputPolicy.ValidatePassword(password); }
        catch (ArgumentException error) { ShowFeedback(error.Message, error: true); return; }
        await SendHostPolicySettingsAsync(new("host-policy-password-save", LoginSecret: password));
    }

    private async Task ClearHostPasswordAsync()
    {
        _hostPolicyPassword?.Clear(); _visibleHostPassword?.Clear();
        if (System.Windows.MessageBox.Show(this, "删除这台电脑保存的 Windows 密码或 PIN，并关闭自动填写？",
            "删除保存的密码", MessageBoxButton.YesNo, MessageBoxImage.Question) != MessageBoxResult.Yes) return;
        await SendHostPolicySettingsAsync(new("host-policy-password-clear"));
    }
}
