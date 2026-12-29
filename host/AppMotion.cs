using System.Windows;
using System.Windows.Data;
using System.Windows.Controls.Primitives;
using System.Runtime.CompilerServices;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;

namespace StreamHub.Host;

internal static class AppMotion
{
    internal static readonly TimeSpan Fast = TimeSpan.FromMilliseconds(130);
    internal static readonly TimeSpan Page = TimeSpan.FromMilliseconds(140);
    internal static readonly TimeSpan Subpage = TimeSpan.FromMilliseconds(180);
    internal static readonly TimeSpan Panel = TimeSpan.FromMilliseconds(200);
    internal static readonly TimeSpan Expand = TimeSpan.FromMilliseconds(160);
    internal static readonly TimeSpan Theme = TimeSpan.FromMilliseconds(180);

    internal static bool IsEnabled(bool userReduced) =>
        !userReduced && !SystemParameters.HighContrast && SystemParameters.ClientAreaAnimation && SystemParameters.MenuAnimation;

    internal static CubicEase EaseOut() => new() { EasingMode = EasingMode.EaseOut };
    internal static EasingFunctionBase Spring() => new DampedSpring { EasingMode = EasingMode.EaseIn };

    private sealed class DampedSpring : EasingFunctionBase
    {
        protected override double EaseInCore(double t) => t >= 1 ? 1 :
            1 - Math.Exp(-6.5 * t) * (Math.Cos(9 * t) + 6.5 / 9 * Math.Sin(9 * t));
        protected override Freezable CreateInstanceCore() => new DampedSpring();
    }

    internal static void AnimateEntry(FrameworkElement element, bool userReduced, double y = 8, double x = 0, double scaleFrom = 0.98)
    {
        element.BeginAnimation(UIElement.OpacityProperty, null);
        element.RenderTransform = Transform.Identity;
        if (!IsEnabled(userReduced)) return;
        var scale = new ScaleTransform();
        var offset = new TranslateTransform();
        element.RenderTransformOrigin = new System.Windows.Point(0.5, 0.5);
        element.RenderTransform = new TransformGroup { Children = new TransformCollection { scale, offset } };
        element.BeginAnimation(UIElement.OpacityProperty, Transition(0.88, 1, Panel, false));
        scale.BeginAnimation(ScaleTransform.ScaleXProperty, Transition(scaleFrom, 1, Panel));
        scale.BeginAnimation(ScaleTransform.ScaleYProperty, Transition(scaleFrom, 1, Panel));
        offset.BeginAnimation(TranslateTransform.XProperty, Transition(x, 0, Panel));
        offset.BeginAnimation(TranslateTransform.YProperty, Transition(y, 0, Panel));
    }

    internal static DoubleAnimation Transition(double from, double to, TimeSpan duration, bool spring = true) =>
        new(from, to, duration) { EasingFunction = spring ? Spring() : EaseOut(), FillBehavior = FillBehavior.Stop };

    private static readonly DependencyProperty ObservePopupOpenProperty = DependencyProperty.RegisterAttached(
        "ObservePopupOpen", typeof(bool), typeof(AppMotion), new PropertyMetadata(false, OnPopupOpenChanged));

    internal static void AnimatePopup(Popup popup, FrameworkElement element, bool userReduced)
    {
        var owner = (Window.GetWindow(popup.PlacementTarget ?? popup) ?? System.Windows.Application.Current?.MainWindow) as MainWindow;
        var aurora = owner?.FindName("Aurora") as AuroraBackdrop;
        aurora?.Reveal.PopupChanged(element, true);
        popup.Closed += ClearPopup;
        void ClearPopup(object? sender, EventArgs args)
        {
            popup.Closed -= ClearPopup;
            aurora?.Reveal.PopupChanged(element, false);
            // WPF measures the next anchor before Opened. Do not carry the exit scale into placement.
            element.ClearValue(UIElement.RenderTransformProperty);
        }
        bool animate = IsEnabled(userReduced);
        popup.PopupAnimation = animate ? PopupAnimation.Fade : PopupAnimation.None;
        element.RenderTransformOrigin = new System.Windows.Point(0.5, 0);
        var scale = new ScaleTransform();
        element.RenderTransform = scale;
        element.BeginAnimation(UIElement.OpacityProperty, null);
        if (!animate) return;

        // The popup owns focus and fading. The content transform can be replaced on reopen.
        if (BindingOperations.GetBinding(element, ObservePopupOpenProperty)?.Source != popup)
            BindingOperations.SetBinding(element, ObservePopupOpenProperty,
                new System.Windows.Data.Binding(nameof(Popup.IsOpen)) { Source = popup, Mode = BindingMode.OneWay });
        element.BeginAnimation(UIElement.OpacityProperty, Transition(0, 1, Fast, false));
        ScalePopup(scale, 0.96, 1, Panel, true);
    }

    private static void OnPopupOpenChanged(DependencyObject target, DependencyPropertyChangedEventArgs args)
    {
        if ((bool)args.NewValue || target is not FrameworkElement { RenderTransform: ScaleTransform scale } element ||
            BindingOperations.GetBinding(element, ObservePopupOpenProperty)?.Source is not Popup popup ||
            popup.PopupAnimation != PopupAnimation.Fade || !IsEnabled(ScrollActivity.GetReduceMotion(element))) return;
        ScalePopup(scale, scale.ScaleX, 0.96, Fast, false);
    }

    private static void ScalePopup(ScaleTransform scale, double from, double to, TimeSpan duration, bool entering)
    {
        var timeline = Transition(from, to, duration, entering);
        if (!entering) timeline.FillBehavior = FillBehavior.HoldEnd;
        scale.BeginAnimation(ScaleTransform.ScaleXProperty, timeline);
        scale.BeginAnimation(ScaleTransform.ScaleYProperty, timeline);
    }

    internal static void SwitchContent(System.Windows.Controls.ContentPresenter incoming, FrameworkElement? outgoing,
        bool userReduced, double x, double y)
    {
        if (VisualTreeHelper.GetParent(incoming) is not System.Windows.Controls.Grid viewport) return;
        if (viewport.Children.Count > 1) viewport.Children.RemoveAt(1);
        incoming.BeginAnimation(UIElement.OpacityProperty, null);
        incoming.RenderTransform = Transform.Identity;
        if (!IsEnabled(userReduced) || !MotionState.CanAnimate(incoming)) return;

        if (outgoing is { IsVisible: true, ActualWidth: > 0, ActualHeight: > 0 } && viewport.IsAncestorOf(outgoing))
        {
            double factor = Math.Min(1, 1280 / Math.Max(outgoing.ActualWidth, outgoing.ActualHeight));
            var image = new RenderTargetBitmap((int)Math.Ceiling(outgoing.ActualWidth * factor),
                (int)Math.Ceiling(outgoing.ActualHeight * factor), 96 * factor, 96 * factor, PixelFormats.Pbgra32);
            image.Render(outgoing);
            image.Freeze();
            var previous = new System.Windows.Controls.Image { Source = image, Stretch = Stretch.Fill,
                Width = outgoing.ActualWidth, Height = outgoing.ActualHeight,
                HorizontalAlignment = System.Windows.HorizontalAlignment.Left, VerticalAlignment = VerticalAlignment.Top,
                IsHitTestVisible = false };
            var shift = new TranslateTransform();
            previous.RenderTransform = shift;
            viewport.Children.Add(previous);
            var fade = Transition(1, 0, Fast, false);
            fade.FillBehavior = FillBehavior.HoldEnd;
            fade.Completed += (_, _) => viewport.Children.Remove(previous);
            previous.BeginAnimation(UIElement.OpacityProperty, fade);
            shift.BeginAnimation(TranslateTransform.XProperty, Transition(0, -x / 2, Fast, false));
            shift.BeginAnimation(TranslateTransform.YProperty, Transition(0, -y / 2, Fast, false));
        }
        var offset = new TranslateTransform();
        incoming.RenderTransform = offset;
        incoming.BeginAnimation(UIElement.OpacityProperty, Transition(0.5, 1, Panel, false));
        offset.BeginAnimation(TranslateTransform.XProperty, Transition(x, 0, Panel));
        offset.BeginAnimation(TranslateTransform.YProperty, Transition(y, 0, Panel));
    }

    private sealed class ExitState
    {
        internal int Version;
        internal bool Closing;
        internal bool DisabledForExit;
    }
    private static readonly ConditionalWeakTable<FrameworkElement, ExitState> Exits = new();

    internal static void CancelExit(FrameworkElement surface)
    {
        if (!Exits.TryGetValue(surface, out var state)) return;
        state.Version++;
        state.Closing = false;
        surface.BeginAnimation(UIElement.OpacityProperty, null);
        surface.ClearValue(UIElement.IsHitTestVisibleProperty);
        if (state.DisabledForExit)
        {
            state.DisabledForExit = false;
            surface.BeginAnimation(UIElement.IsEnabledProperty, null);
        }
    }

    internal static void SetRevealed(FrameworkElement element, bool visible)
    {
        bool closing = Exits.TryGetValue(element, out var state) && state.Closing;
        if (visible)
        {
            if (closing)
            {
                double opacity = element.Opacity;
                CancelExit(element);
                element.RenderTransform = Transform.Identity;
                if (MotionState.CanAnimate(element))
                    element.BeginAnimation(UIElement.OpacityProperty, Transition(opacity, 1, Fast, false));
            }
            element.Visibility = Visibility.Visible;
        }
        else if (!MotionState.CanAnimate(element))
        {
            element.Visibility = Visibility.Collapsed;
            if (closing)
            {
                CancelExit(element);
                element.RenderTransform = Transform.Identity;
            }
        }
        else if (!closing)
            AnimateExit(element, element, false, false, disableInput: true);
    }

    internal static void AnimateExit(FrameworkElement surface, FrameworkElement card, bool userReduced, bool modal,
        bool disableInput = false)
    {
        if (surface.Visibility != Visibility.Visible) return;
        if (!MotionState.CanAnimate(surface) || !IsEnabled(userReduced))
        {
            surface.Visibility = Visibility.Collapsed;
            return;
        }
        var state = Exits.GetOrCreateValue(surface);
        if (state.Closing) return;
        int version = ++state.Version;
        state.Closing = true;
        surface.IsHitTestVisible = false;
        if (disableInput)
        {
            var disabled = new BooleanAnimationUsingKeyFrames();
            disabled.KeyFrames.Add(new DiscreteBooleanKeyFrame(false, KeyTime.FromTimeSpan(TimeSpan.Zero)));
            state.DisabledForExit = true;
            surface.BeginAnimation(UIElement.IsEnabledProperty, disabled);
        }
        if (modal && surface.IsKeyboardFocusWithin) System.Windows.Input.Keyboard.ClearFocus();
        var fade = Transition(surface.Opacity, 0, Fast, false);
        fade.FillBehavior = FillBehavior.HoldEnd;
        fade.Completed += (_, _) =>
        {
            if (version != state.Version) return;
            surface.Visibility = Visibility.Collapsed;
            CancelExit(surface);
            card.RenderTransform = Transform.Identity;
        };
        var group = new TransformGroup();
        var scale = new ScaleTransform();
        var offset = new TranslateTransform();
        group.Children.Add(scale); group.Children.Add(offset);
        card.RenderTransformOrigin = new System.Windows.Point(0.5, 0.5);
        card.RenderTransform = group;
        scale.BeginAnimation(ScaleTransform.ScaleXProperty, Transition(1, modal ? 0.96 : 0.99, Fast, false));
        scale.BeginAnimation(ScaleTransform.ScaleYProperty, Transition(1, modal ? 0.96 : 0.99, Fast, false));
        offset.BeginAnimation(TranslateTransform.YProperty, Transition(0, 6, Fast, false));
        surface.BeginAnimation(UIElement.OpacityProperty, fade);
    }

    internal static void SetModalOpen(System.Windows.Controls.Grid dialog, bool open, bool userReduced)
    {
        if (open)
        {
            bool reversing = !dialog.IsHitTestVisible && dialog.Visibility == Visibility.Visible;
            if (reversing) CancelExit(dialog);
            dialog.Visibility = Visibility.Visible;
            if (reversing) MotionState.AnimateModalEntry(dialog);
        }
        else if (dialog.Children[0] is FrameworkElement card) AnimateExit(dialog, card, userReduced, true);
    }

    internal static void AnimateExpander(FrameworkElement body, bool expanded, bool userReduced)
    {
        double oldHeight = body.ActualHeight;
        bool reversing = body.HasAnimatedProperties;
        body.BeginAnimation(FrameworkElement.MaxHeightProperty, null);
        body.BeginAnimation(UIElement.OpacityProperty, null);
        body.ClearValue(UIElement.VisibilityProperty);
        body.ClearValue(UIElement.IsEnabledProperty);
        body.ClearValue(UIElement.IsHitTestVisibleProperty);
        if (!body.IsLoaded || !IsEnabled(userReduced)) return;
        body.ClipToBounds = true;
        if (expanded)
        {
            double width = (body.Parent as FrameworkElement)?.ActualWidth ?? body.ActualWidth;
            body.Measure(new System.Windows.Size(width > 0 ? width : double.PositiveInfinity, double.PositiveInfinity));
            body.BeginAnimation(FrameworkElement.MaxHeightProperty, Transition(reversing ? oldHeight : 0, body.DesiredSize.Height, Expand, false));
            body.BeginAnimation(UIElement.OpacityProperty, Transition(reversing ? 0.6 : 0.2, 1, Expand, false));
        }
        else if (oldHeight > 0)
        {
            body.Visibility = Visibility.Visible;
            body.IsEnabled = false;
            body.IsHitTestVisible = false;
            var shrink = Transition(oldHeight, 0, Expand, false);
            shrink.FillBehavior = FillBehavior.HoldEnd;
            var clock = shrink.CreateClock();
            clock.Completed += (_, _) =>
            {
                if (body.IsHitTestVisible) return;
                body.ClearValue(UIElement.VisibilityProperty);
                body.ClearValue(UIElement.IsEnabledProperty);
                body.ClearValue(UIElement.IsHitTestVisibleProperty);
                body.BeginAnimation(FrameworkElement.MaxHeightProperty, null);
            };
            body.ApplyAnimationClock(FrameworkElement.MaxHeightProperty, clock);
            body.BeginAnimation(UIElement.OpacityProperty, Transition(1, 0, Expand, false));
        }
    }

    internal static void AnimateThemeSurface(FrameworkElement element, bool userReduced)
    {
        element.BeginAnimation(UIElement.OpacityProperty, null);
        element.Opacity = 1;
        if (!IsEnabled(userReduced)) return;
        element.BeginAnimation(UIElement.OpacityProperty, new DoubleAnimation(0.92, 1, Theme)
        {
            EasingFunction = EaseOut(),
            FillBehavior = FillBehavior.Stop
        });
    }
}

public static class MotionState
{
    public static readonly DependencyProperty PopupEntryProperty = DependencyProperty.RegisterAttached("PopupEntry", typeof(bool),
        typeof(MotionState), new FrameworkPropertyMetadata(false, PopupEntryChanged));
    public static void SetPopupEntry(DependencyObject target, bool value) => target.SetValue(PopupEntryProperty, value);
    public static bool GetPopupEntry(DependencyObject target) => (bool)target.GetValue(PopupEntryProperty);
    public static readonly DependencyProperty RevealProperty = DependencyProperty.RegisterAttached("Reveal", typeof(bool),
        typeof(MotionState), new FrameworkPropertyMetadata(false, RevealChanged));
    public static void SetReveal(DependencyObject target, bool value) => target.SetValue(RevealProperty, value);
    public static bool GetReveal(DependencyObject target) => (bool)target.GetValue(RevealProperty);

    private static void PopupEntryChanged(DependencyObject target, DependencyPropertyChangedEventArgs e)
    {
        if (target is not System.Windows.Controls.ContextMenu menu) return;
        if ((bool)e.NewValue) menu.Opened += OpenMenu;
        else menu.Opened -= OpenMenu;
    }

    private static void OpenMenu(object sender, RoutedEventArgs e)
    {
        var menu = (System.Windows.Controls.ContextMenu)sender;
        if (LogicalTreeHelper.GetParent(menu) is Popup popup &&
            menu.Template.FindName("MenuSurface", menu) is FrameworkElement content)
            AppMotion.AnimatePopup(popup, content, ScrollActivity.GetReduceMotion(menu));
    }

    private static void RevealChanged(DependencyObject target, DependencyPropertyChangedEventArgs e)
    {
        if (target is not FrameworkElement element) return;
        if ((bool)e.NewValue) element.IsVisibleChanged += RevealElement;
        else element.IsVisibleChanged -= RevealElement;
    }

    private static void RevealElement(object sender, DependencyPropertyChangedEventArgs e)
    {
        var element = (FrameworkElement)sender;
        if (!(bool)e.NewValue || !CanAnimate(element)) return;
        var offset = new TranslateTransform();
        element.RenderTransform = offset;
        element.BeginAnimation(UIElement.OpacityProperty, AppMotion.Transition(0.35, 1, AppMotion.Page, false));
        offset.BeginAnimation(TranslateTransform.YProperty, AppMotion.Transition(4, 0, AppMotion.Page, false));
    }

    public static readonly DependencyProperty ModalProperty = DependencyProperty.RegisterAttached("Modal", typeof(bool),
        typeof(MotionState), new FrameworkPropertyMetadata(false, ModalChanged));
    public static readonly DependencyProperty AngleProperty = DependencyProperty.RegisterAttached("Angle", typeof(double),
        typeof(MotionState), new FrameworkPropertyMetadata(0d, AngleChanged));
    public static readonly DependencyProperty OffsetXProperty = DependencyProperty.RegisterAttached("OffsetX", typeof(double),
        typeof(MotionState), new FrameworkPropertyMetadata(0d, OffsetChanged));
    public static readonly DependencyProperty AmountProperty = DependencyProperty.RegisterAttached("Amount", typeof(double),
        typeof(MotionState), new FrameworkPropertyMetadata(double.NaN, AmountChanged));
    public static readonly DependencyProperty InkThicknessProperty = DependencyProperty.RegisterAttached("InkThickness", typeof(double),
        typeof(MotionState), new FrameworkPropertyMetadata(0d, InkChanged));
    public static readonly DependencyProperty ProgressProperty = DependencyProperty.RegisterAttached("Progress", typeof(double),
        typeof(MotionState), new FrameworkPropertyMetadata(double.NaN, ProgressChanged));
    public static double GetAngle(DependencyObject target) => (double)target.GetValue(AngleProperty);
    public static void SetAngle(DependencyObject target, double value) => target.SetValue(AngleProperty, value);
    public static double GetOffsetX(DependencyObject target) => (double)target.GetValue(OffsetXProperty);
    public static void SetOffsetX(DependencyObject target, double value) => target.SetValue(OffsetXProperty, value);
    public static double GetAmount(DependencyObject target) => (double)target.GetValue(AmountProperty);
    public static void SetAmount(DependencyObject target, double value) => target.SetValue(AmountProperty, value);
    public static double GetInkThickness(DependencyObject target) => (double)target.GetValue(InkThicknessProperty);
    public static void SetInkThickness(DependencyObject target, double value) => target.SetValue(InkThicknessProperty, value);
    public static double GetProgress(DependencyObject target) => (double)target.GetValue(ProgressProperty);
    public static void SetProgress(DependencyObject target, double value) => target.SetValue(ProgressProperty, value);
    public static bool GetModal(DependencyObject target) => (bool)target.GetValue(ModalProperty);
    public static void SetModal(DependencyObject target, bool value) => target.SetValue(ModalProperty, value);

    private static void ModalChanged(DependencyObject target, DependencyPropertyChangedEventArgs e)
    {
        if (target is not System.Windows.Controls.Grid grid) return;
        if ((bool)e.NewValue) grid.IsVisibleChanged += ShowModal;
        else grid.IsVisibleChanged -= ShowModal;
    }

    private static void ShowModal(object sender, DependencyPropertyChangedEventArgs e)
    {
        var grid = (System.Windows.Controls.Grid)sender;
        if (Window.GetWindow(grid) is MainWindow window && window.FindName("Aurora") is AuroraBackdrop aurora)
            aurora.Reveal.Clear();
        if ((bool)e.NewValue) AnimateModalEntry(grid);
    }

    internal static void AnimateModalEntry(System.Windows.Controls.Grid grid)
    {
        grid.BeginAnimation(UIElement.OpacityProperty, null);
        if (!CanAnimate(grid)) return;
        grid.BeginAnimation(UIElement.OpacityProperty, AppMotion.Transition(0, 1, AppMotion.Panel, false));
        if (grid.Children.Count > 0 && grid.Children[0] is FrameworkElement card)
            AppMotion.AnimateEntry(card, false, 5, scaleFrom: 0.94);
    }

    private static void AngleChanged(DependencyObject target, DependencyPropertyChangedEventArgs e) =>
        Move(target, e, new RotateTransform(), RotateTransform.AngleProperty);

    private static void OffsetChanged(DependencyObject target, DependencyPropertyChangedEventArgs e) =>
        Move(target, e, new TranslateTransform(), TranslateTransform.XProperty);

    private static void AmountChanged(DependencyObject target, DependencyPropertyChangedEventArgs e)
    {
        if (target is not FrameworkElement element || e.NewValue is not double amount || double.IsNaN(amount)) return;
        AnimateValue(element, UIElement.OpacityProperty, (double)e.OldValue, amount, AmountProperty);
    }

    private static void InkChanged(DependencyObject target, DependencyPropertyChangedEventArgs e)
    {
        if (target is not FrameworkElement ink || !CanAnimate(ink) ||
            (double)e.OldValue <= 0 || (double)e.NewValue <= 0) return;
        bool horizontal = ink.HorizontalAlignment == System.Windows.HorizontalAlignment.Stretch;
        var property = horizontal ? ScaleTransform.ScaleYProperty : ScaleTransform.ScaleXProperty;
        double previousScale = ink.RenderTransform is ScaleTransform previous ? (double)previous.GetValue(property) : 1;
        var scale = new ScaleTransform(1, 1);
        ink.RenderTransform = scale;
        ink.RenderTransformOrigin = new System.Windows.Point(0.5, 0.5);
        scale.BeginAnimation(property, AppMotion.Transition(previousScale * (double)e.OldValue / (double)e.NewValue,
            1d, AppMotion.Fast, false));
    }

    private static void ProgressChanged(DependencyObject target, DependencyPropertyChangedEventArgs e)
    {
        if (target is not System.Windows.Controls.ProgressBar progress || e.NewValue is not double value || double.IsNaN(value)) return;
        AnimateValue(progress, System.Windows.Controls.Primitives.RangeBase.ValueProperty,
            (double)e.OldValue, value, ProgressProperty);
    }

    private static void AnimateValue(FrameworkElement element, DependencyProperty property, double oldValue,
        double destination, DependencyProperty targetProperty)
    {
        double current = (double)element.GetValue(property);
        if (double.IsNaN(oldValue) || !CanAnimate(element))
        {
            element.BeginAnimation(property, null);
            CommitDestination(element, property, destination);
            return;
        }
        var animation = AppMotion.Transition(current, destination, AppMotion.Fast, false);
        animation.FillBehavior = FillBehavior.HoldEnd;
        var clock = animation.CreateClock();
        clock.Completed += (_, _) =>
        {
            if (!Equals(element.GetValue(targetProperty), destination)) return;
            CommitDestination(element, property, destination);
            element.ApplyAnimationClock(property, null);
        };
        element.ApplyAnimationClock(property, clock);
    }

    private static void CommitDestination(DependencyObject element, DependencyProperty property, double value)
    {
        // A stopped animation must reveal a committed value, not the template default.
        if (BindingOperations.IsDataBound(element, property)) element.SetCurrentValue(property, value);
        else element.SetValue(property, value);
    }

    private static void Move(DependencyObject target, DependencyPropertyChangedEventArgs e, Transform transform, DependencyProperty property)
    {
        if (target is not FrameworkElement element) return;
        var old = element.RenderTransform;
        double from = old.GetType() == transform.GetType() ? (double)old.GetValue(property) : (double)e.OldValue;
        transform.SetValue(property, e.NewValue);
        element.RenderTransform = transform;
        if (CanAnimate(element))
            transform.BeginAnimation(property, AppMotion.Transition(from, (double)e.NewValue, AppMotion.Expand));
    }

    internal static bool CanAnimate(FrameworkElement element) => element.IsLoaded && element.IsVisible &&
        Window.GetWindow(element)?.IsActive != false && AppMotion.IsEnabled(ScrollActivity.GetReduceMotion(element));
}
