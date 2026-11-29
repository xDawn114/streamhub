using System.Windows;
using System.Windows.Automation;
using System.Windows.Input;
using Wpf = System.Windows.Controls;

namespace StreamHub.Host;

public partial class MainWindow
{
    private Task<bool> ConfirmGlassAsync(string title, string message, string action) =>
        ShowGlassDialogAsync(title, new Wpf.TextBlock { Text = message, TextWrapping = TextWrapping.Wrap }, action, true);

    private Task<bool> ShowGlassDialogAsync(string title, FrameworkElement content, string action,
        bool destructive = false, Func<bool>? valid = null)
    {
        var done = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var previous = Keyboard.FocusedElement;
        var overlay = new Wpf.Grid { Visibility = Visibility.Collapsed };
        overlay.SetResourceReference(Wpf.Panel.BackgroundProperty, "ModalScrim");
        Wpf.Grid.SetRowSpan(overlay, 2);
        Wpf.Grid.SetColumnSpan(overlay, 2);
        Wpf.Panel.SetZIndex(overlay, 90);
        MotionState.SetModal(overlay, true);
        KeyboardNavigation.SetTabNavigation(overlay, KeyboardNavigationMode.Cycle);
        AutomationProperties.SetName(overlay, title);
        var body = new Wpf.StackPanel();
        var heading = new Wpf.TextBlock { Text = title, Margin = new(0, 0, 0, 14) };
        heading.SetResourceReference(StyleProperty, "Heading");
        body.Children.Add(heading);
        body.Children.Add(content);
        var actions = new Wpf.WrapPanel { HorizontalAlignment = System.Windows.HorizontalAlignment.Right, Margin = new(0, 18, 0, 0) };
        var cancel = new Wpf.Button { Content = "取消", Margin = new(0, 0, 8, 0) };
        var confirm = new Wpf.Button { Content = action };
        confirm.SetResourceReference(StyleProperty, destructive ? "DangerAction" : "Primary");
        actions.Children.Add(cancel);
        actions.Children.Add(confirm);
        body.Children.Add(actions);
        var card = new OpticalGlass { Width = 450, Padding = new(22), Child = body, VerticalAlignment = VerticalAlignment.Center };
        card.SetResourceReference(StyleProperty, "PopoverFrame");
        overlay.Children.Add(card);
        cancel.Click += (_, _) => Finish(false);
        confirm.Click += (_, _) => { if (valid?.Invoke() != false) Finish(true); };
        overlay.PreviewKeyDown += (_, e) =>
        {
            if (e.Key != Key.Escape) return;
            e.Handled = true;
            Finish(false);
        };
        overlay.IsVisibleChanged += RemoveWhenHidden;
        IsVisibleChanged += CancelWhenHidden;
        WindowSurface.Children.Add(overlay);
        AppMotion.SetModalOpen(overlay, true, _uiPreferences.ReduceMotion);
        cancel.Focus();
        return done.Task;

        void Finish(bool result)
        {
            if (!done.TrySetResult(result)) return;
            IsVisibleChanged -= CancelWhenHidden;
            AppMotion.SetModalOpen(overlay, false, _uiPreferences.ReduceMotion);
        }

        void CancelWhenHidden(object sender, DependencyPropertyChangedEventArgs e)
        {
            if (!(bool)e.NewValue) Finish(false);
        }

        void RemoveWhenHidden(object sender, DependencyPropertyChangedEventArgs e)
        {
            if ((bool)e.NewValue || !done.Task.IsCompleted) return;
            overlay.IsVisibleChanged -= RemoveWhenHidden;
            WindowSurface.Children.Remove(overlay);
            if (IsVisible && previous is UIElement { IsVisible: true, IsEnabled: true }) Keyboard.Focus(previous);
        }
    }
}
