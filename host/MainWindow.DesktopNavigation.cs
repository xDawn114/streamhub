using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using StreamHub.Host.Runtime;
using Button = System.Windows.Controls.Button;
using KeyEventArgs = System.Windows.Input.KeyEventArgs;
using Point = System.Windows.Point;

namespace StreamHub.Host;

public partial class MainWindow
{
    private void SidebarNavigation_SizeChanged(object sender, SizeChangedEventArgs e) => MoveSidebarIndicator(false);

    private void MoveSidebarIndicator(bool animate)
    {
        if (SidebarIndicator is null || SidebarNavigation is null) return;
        var selected = Pages.SelectedItem == SettingsPage ? SettingsNavigation :
            Pages.SelectedItem == FilesPage ? FilesNavigation : Pages.SelectedItem == HomePage ? HomeNavigation : null;
        if (selected is null || selected.ActualHeight <= 0)
        {
            SidebarIndicator.Visibility = Visibility.Hidden;
            return;
        }
        double destination = selected.TranslatePoint(new Point(0, selected.ActualHeight / 2), SidebarNavigation).Y - 10;
        double previous = SidebarIndicator.RenderTransform is TransformGroup group && group.Children[1] is TranslateTransform prior
            ? prior.Y : destination;
        var stretch = new ScaleTransform();
        var position = new TranslateTransform(0, destination);
        bool slide = animate && MotionState.CanAnimate(SidebarIndicator) && Math.Abs(previous - destination) > 1;
        SidebarIndicator.RenderTransformOrigin = new Point(0.5, 0.5);
        SidebarIndicator.RenderTransform = new TransformGroup { Children = new TransformCollection { stretch, position } };
        SidebarIndicator.Visibility = Visibility.Visible;
        if (!slide) return;
        position.BeginAnimation(TranslateTransform.YProperty, AppMotion.Transition(previous, destination, AppMotion.Panel));
        stretch.BeginAnimation(ScaleTransform.ScaleYProperty, AppMotion.Transition(1.28, 1, AppMotion.Panel));
    }

    private void CloseTransientPopovers()
    {
        if (DeviceDetailsPopover is null) return;
        DeviceDetailsPopover.IsOpen = FeedbackHistoryPopover.IsOpen = false;
        if (AccountPopover is not null) AccountPopover.IsOpen = AcceptancePopover.IsOpen = false;
        if (BoundDeviceDetailsPopover is not null) BoundDeviceDetailsPopover.IsOpen = false;
    }
    private async void OpenDeviceCards_Click(object sender, RoutedEventArgs args)
    {
        CloseTransientPopovers(); Pages.SelectedItem = HomePage;
        await RefreshDeviceCardsAsync();
    }
    private void OpenDeviceDetails_Click(object sender, RoutedEventArgs args)
    {
        bool open = !DeviceDetailsPopover.IsOpen;
        CloseTransientPopovers(); DeviceDetailsPopover.IsOpen = open;
    }
    private void OpenAccount_Click(object sender, RoutedEventArgs args)
    {
        CloseTransientPopovers(); Pages.SelectedItem = SettingsPage;
        SettingsCategories.SelectedItem = NetworkSettingsCategory;
    }
    internal void OpenAssistance() { CloseTransientPopovers(); Pages.SelectedItem = HomePage; }
    private void AssistanceNetwork_Click(object sender, RoutedEventArgs args)
    {
        OpenAccount_Click(sender, args);
        NetworkStateText.BringIntoView();
    }
    private async void OpenDevices_Click(object sender, RoutedEventArgs args) => await OpenBindingAsync();
    private void OpenDiagnostics_Click(object sender, RoutedEventArgs args) { CloseTransientPopovers(); Pages.SelectedItem = DiagnosticsPage; }
    private void OpenUpdates_Click(object sender, RoutedEventArgs args)
    {
        CloseTransientPopovers(); Pages.SelectedItem = SettingsPage; SettingsCategories.SelectedItem = MaintenanceSettingsCategory;
        CheckUpdate_Click(sender, args);
    }
    private void OpenHeaderMenu_Click(object sender, RoutedEventArgs args) => OpenMenu((Button)sender);
    private void OpenBindingMenu_Click(object sender, RoutedEventArgs args) => OpenMenu((Button)sender);
    private void ChoicePopup_Opened(object? sender, EventArgs args)
    {
        if (sender is Popup { Child: FrameworkElement content } popup)
        {
            Aurora.NoteActivity();
            ScrollActivity.SetReduceMotion(content, !AppMotion.IsEnabled(_uiPreferences.ReduceMotion));
            AppMotion.AnimatePopup(popup, content, _uiPreferences.ReduceMotion);
        }
    }

    private void TransientPopover_Opened(object? sender, EventArgs args)
    {
        if (sender is Popup { Child: FrameworkElement content } popup)
        {
            Aurora.NoteActivity();
            ScrollActivity.SetReduceMotion(content, !AppMotion.IsEnabled(_uiPreferences.ReduceMotion));
            AppMotion.AnimatePopup(popup, content, _uiPreferences.ReduceMotion);
            FocusInput.SetKeyboardMode(content, FocusInput.GetKeyboardMode(this));
            if (!content.MoveFocus(new TraversalRequest(FocusNavigationDirection.First))) content.Focus();
        }
    }
    private void TransientPopover_KeyDown(object sender, KeyEventArgs args)
    {
        if (args.Key != Key.Escape || sender is not Popup popup) return;
        popup.IsOpen = false;
        popup.PlacementTarget?.Focus();
        args.Handled = true;
    }
    private static void OpenMenu(Button button)
    {
        if (button.ContextMenu is not { } menu) return;
        FocusInput.SetKeyboardMode(menu, FocusInput.GetKeyboardMode(button));
        menu.PlacementTarget = button;
        if (Window.GetWindow(button) is { } owner)
        {
            menu.MaxWidth = Math.Max(1, owner.ActualWidth - 16);
            menu.MaxHeight = Math.Max(1, owner.ActualHeight - 16);
            menu.Placement = PlacementMode.Custom;
            menu.CustomPopupPlacementCallback = (size, target, offset) =>
            {
                // WPF supplies the visible menu size in pixels but positions the transparent outer window.
                var dpi = VisualTreeHelper.GetDpi(button);
                var origin = owner.TranslatePoint(new Point(), button);
                double left = (origin.X + 8) * dpi.DpiScaleX, top = (origin.Y + 8) * dpi.DpiScaleY;
                double right = (origin.X + owner.ActualWidth - 8) * dpi.DpiScaleX - size.Width;
                double bottom = (origin.Y + owner.ActualHeight - 8) * dpi.DpiScaleY - size.Height;
                double x = Math.Clamp(target.Width - size.Width, left, Math.Max(left, right));
                double gap = 8 * dpi.DpiScaleY;
                double y = target.Height + gap;
                if (y > bottom) y = -size.Height - gap;
                y = Math.Clamp(y, top, Math.Max(top, bottom));
                var position = new Point(x - menu.Margin.Left * dpi.DpiScaleX, y - menu.Margin.Top * dpi.DpiScaleY);
                return [new CustomPopupPlacement(position, PopupPrimaryAxis.None)];
            };
        }
        menu.IsOpen = true;
    }
    private void OpenLegacyPairing_Click(object sender, RoutedEventArgs args)
    {
        AppMotion.SetModalOpen(BindingDialog, true, _uiPreferences.ReduceMotion);
        ManualBinding.IsExpanded = LegacyPairingDetails.IsExpanded = true;
        Dispatcher.BeginInvoke(DispatcherPriority.Loaded, new Action(() => LegacyPairingDetails.BringIntoView()));
    }

    private void RefreshServiceControls()
    {
        if (HomeSummaryText is null) return;
        RefreshUnifiedStatus();
        RenderUnifiedDevices();
        RenderFilesInlineState();
    }
    private async void BoundDevicesPage_Loaded(object sender, RoutedEventArgs args) => await ReadControlDevicesAsync();
    private void RenderBoundDevicesSummary() => RenderUnifiedDevices();
    private void OpenDevicePermissions_Click(object sender, RoutedEventArgs args)
    {
        ShowDevicePermissionsDialog(selectDevice: true);
        if (sender is FrameworkElement { Tag: string id }) {
            ControlDeviceBox.SelectedValue = id;
            var device = _controlDeviceList?.Devices.FirstOrDefault(d => d.Id == id);
            if (device is not null) FileDeviceBox.SelectedValue = device.ClientId;
        }

    }
}
