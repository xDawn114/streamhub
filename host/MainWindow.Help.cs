using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using Button = System.Windows.Controls.Button;

namespace StreamHub.Host;

public partial class MainWindow
{
    private void OpenHelp_Click(object sender, RoutedEventArgs e)
    {
        CloseTransientPopovers();
        if (HelpContent.Children.Count == 0)
        {
            foreach (var (title, body) in new[] {
                ("配对电脑", "电脑点「绑定设备」。在手机或平板上点「添加电脑」，选择附近的电脑，输入 6 位短码。核对两端校验码后，在电脑上确认。"),
                ("远程桌面", "在手机或平板上选择这台电脑，点「远程桌面」。外出前，先在两端设置异地连接并试连一次。"),
                ("无线副屏", "在移动设备上点「用作副屏」。也可以开启接收副屏请求，在电脑的设备卡片上点「连接副屏」，再到移动设备上确认。"),
                ("文件与传图", "在电脑的「文件与传图」页选择设备，拖入文件或图片。要从手机或平板浏览电脑文件，请在「设备权限」里开启浏览并添加目录。上传和删除权限单独设置。"),
                ("常用快捷键", "Ctrl+Alt+F12　恢复本机画面，关闭 InPalm 隐私保护\nAlt+Tab　切换窗口\nWin+Tab　打开任务视图\nWin+D　显示桌面\nCtrl+C / V / X　复制、粘贴、剪切\nCtrl+Z　撤销\nEsc　取消当前操作"),
                ("移动设备键盘", "Ctrl+Alt+Tab 切换电脑窗口。需要 Alt+Tab 或 Win+Tab 时，在移动设备的输入设置中手动启用可选辅助功能。"),
                ("暂停与断开", "“断开本次连接”结束当前主屏和副屏，电脑仍接受连接。“暂停接受连接”会阻止重连，重启后仍保持；有活动会话时入口显示“断开并暂停连接”，并先确认。暂停后可在同一入口恢复。"),
                ("找不到电脑", "先让两端连到可互访的同一网络，在电脑打开「绑定设备」后再查找。若只能输入地址，请先更新两端，或点「手动方式」填写电脑显示的 IPv4 和短码。"),
                ("退出与重开", "关闭窗口只收起到托盘。「退出界面」保留服务；「完全退出」会中断连接和传输，停止 InPalm 后台。重新打开时确认启动，或右键托盘点「启动后台服务」。") })
            {
                HelpContent.Children.Add(new TextBlock { Text = title, FontSize = 16, FontWeight = FontWeights.SemiBold, Margin = new Thickness(0, 12, 0, 6) });
                HelpContent.Children.Add(new TextBlock { Text = body, TextWrapping = TextWrapping.Wrap });
            }
        }
        AppMotion.SetModalOpen(HelpDialog, true, _uiPreferences.ReduceMotion);
        UpdateHelpContentWidth();
        HelpScroller.ScrollToTop();
        Dispatcher.BeginInvoke(System.Windows.Threading.DispatcherPriority.Input, new Action(() => HelpCloseButton.Focus()));
    }
    private void HelpScroller_SizeChanged(object sender, SizeChangedEventArgs e) => UpdateHelpContentWidth();
    private void UpdateHelpContentWidth()
    {
        if (HelpScroller is null || HelpContent is null || HelpScroller.ViewportWidth <= 0) return;
        double width = Math.Max(0, HelpScroller.ViewportWidth - 8);
        HelpContent.Width = width;
        foreach (var text in HelpContent.Children.OfType<TextBlock>()) text.MaxWidth = width;
    }
    private void CloseHelp_Click(object sender, RoutedEventArgs e)
    {
        AppMotion.SetModalOpen(HelpDialog, false, _uiPreferences.ReduceMotion);
        HeaderMenuButton.Focus();
    }
    private void HelpDialog_KeyDown(object sender, System.Windows.Input.KeyEventArgs e)
    {
        if (e.Key == Key.Escape) { CloseHelp_Click(sender, e); e.Handled = true; }
    }
    private void OpenReadinessReason_Click(object sender, RoutedEventArgs e)
    {
        System.Windows.MessageBox.Show(this, "远程桌面在 45 秒内未能启动。\n" + (_status?.Remote.Message ?? "后台服务未连接"), "连接未就绪");
        OpenDiagnostics_Click(sender, e);
    }
    private void ShowDevicePermissionsDialog(bool selectDevice = false)
    {
        // Keep both sections in the tree, but put the requested section first in visual and Tab order.
        Grid.SetRow(ControlDeviceCard, selectDevice ? 0 : 1);
        Grid.SetRow(FileAccessSettingsCard, selectDevice ? 1 : 0);
        KeyboardNavigation.SetTabIndex(ControlDeviceCard, Grid.GetRow(ControlDeviceCard));
        KeyboardNavigation.SetTabIndex(FileAccessSettingsCard, Grid.GetRow(FileAccessSettingsCard));
        AppMotion.SetModalOpen(DevicePermissionsDialog, true, _uiPreferences.ReduceMotion);
        Dispatcher.BeginInvoke(System.Windows.Threading.DispatcherPriority.Input, new Action(() =>
        {
            if (selectDevice) ControlDeviceBox.Focus();
            else DevicePermissionsDialog.MoveFocus(new TraversalRequest(FocusNavigationDirection.First));
            DevicePermissionsScroller.ScrollToTop();
        }));
    }
    private void CloseDevicePermissions_Click(object sender, RoutedEventArgs e) {
        AppMotion.SetModalOpen(DevicePermissionsDialog, false, _uiPreferences.ReduceMotion);
        if (Pages.SelectedItem == FilesPage) FileDeviceBox.Focus();
        else if (ManageSecurityDevices.IsVisible) ManageSecurityDevices.Focus();
        else HomeNavigation.Focus();
    }
    private void DevicePermissions_KeyDown(object sender, System.Windows.Input.KeyEventArgs e)
    { if (e.Key == Key.Escape) { CloseDevicePermissions_Click(sender,e); e.Handled = true; } }
}
